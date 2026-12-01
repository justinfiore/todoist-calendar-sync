package todoistcaldavsync.planner.observability

import spock.lang.Specification

import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Consumer
import java.util.logging.Level
import java.util.logging.Logger

class RunDiagnosticsSpec extends Specification {
    ScheduledExecutorService timer

    def cleanup() { timer?.shutdownNow() }

    def "start and end emit partial totals and restore a nested scope when the sink fails"() {
        given:
        List<Map> events = new CopyOnWriteArrayList<>()
        AtomicLong nanos = new AtomicLong(0)
        RunDiagnostics diagnostics = new RunDiagnostics(clock: { Instant.parse('2026-11-30T18:05:34Z') },
            nanoClock: nanos, timer: false, buildRevision: 'test-build',
            sink: ({ Map event ->
                if (events.size() > 12) throw new IllegalStateException('sink token secret-task@example.test')
                events << new LinkedHashMap(event)
            } as Consumer<Map>))
        Logger logger = Logger.getLogger(RunDiagnostics.name)
        Level previous = logger.level
        logger.level = Level.INFO

        when:
        RunDiagnostics.Scope outer = diagnostics.open(kind: 'proposal', trigger: 'scheduled', workId: 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee')
        nanos.addAndGet(1_000_000L)
        RunDiagnostics.Scope inner = diagnostics.open(kind: 'sync', trigger: 'manual', inherit: true,
            workId: '11111111-2222-3333-4444-555555555555')
        inner.phase('sync_read') {
            nanos.addAndGet(2_000_000L)
            inner.observeDispatch(provider: 'google_calendar', operation: 'events_range_list').complete('success', 200, null, 2L)
        }
        Map innerSummary = inner.end('failed', 'transport', 'sync_read')
        RunDiagnostics.Scope restored = RunDiagnostics.current()
        Map outerSummary = outer.end('success')

        then:
        restored.is(outer)
        events*.event.containsAll(['run_start', 'phase_start', 'attempt_summary'])
        innerSummary.providers.google_calendar.http_attempts == 1
        innerSummary.providers.todoist.http_attempts == 0
        innerSummary.elapsed_ms == 2
        innerSummary.coverage == 'partial'
        outerSummary.run_id != innerSummary.run_id
        !events.toString().contains('secret-task@example.test')
        !events.toString().contains('sink token')

        cleanup:
        logger.level = previous
        diagnostics.shutdown()
    }

    def "heartbeat reports blocked work without claiming the check completed and retires on shutdown"() {
        given:
        timer = Executors.newSingleThreadScheduledExecutor()
        AtomicLong nanos = new AtomicLong(0)
        List<Map> events = new CopyOnWriteArrayList<>()
        RunDiagnostics diagnostics = new RunDiagnostics(clock: { Instant.parse('2026-11-30T18:13:28Z') },
            nanoClock: { nanos.get() }, timer: false, buildRevision: 'test-build',
            sink: ({ Map event -> events << event } as Consumer<Map>))

        when:
        RunDiagnostics.Scope scope = diagnostics.open(kind: 'proposal', trigger: 'calendar',
            workId: 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee')
        scope.progress(12, 40)
        scope.observeDispatch(provider: 'google_calendar', operation: 'identity_icaluid_list', pageKind: 'initial')
        nanos.addAndGet(10_000_000_000L)
        scope.heartbeatIfDue()
        Map live = diagnostics.liveSnapshot(scope.runId)

        then:
        live.checked == 12
        live.total == 40
        live.providers.google_calendar.in_flight == 1
        live.providers.google_calendar.successful == 0
        events.findAll { it.event == 'progress' && it.heartbeat == true }.size() >= 1

        when:
        scope.progress(0, 0)
        scope.end('interrupted', 'interrupted', 'projection_verification')
        diagnostics.shutdown()

        then:
        diagnostics.liveSnapshot(scope.runId) == null
        diagnostics.lastSummary() == null
        scope.snapshot(true).total == 0
        scope.snapshot(true).checked == 0
    }

    def "overlapping child requests stay inside the parent phase and unknown restart gaps stay unknown"() {
        given:
        AtomicLong nanos = new AtomicLong(1_000_000_000L)
        RunDiagnostics diagnostics = new RunDiagnostics(clock: { Instant.parse('2026-11-30T18:00:00Z') },
            nanoClock: nanos, timer: false, buildRevision: 'abc123')
        RunDiagnostics.Scope scope = diagnostics.open(kind: 'proposal', trigger: 'scheduled', horizon: 'PT8H')

        when:
        scope.phase('projection_verification') {
            nanos.addAndGet(100_000_000L)
            def first = scope.observeDispatch(provider: 'google_calendar', operation: 'identity_icaluid_list')
            def second = scope.observeDispatch(provider: 'google_calendar', operation: 'identity_planneruid_list')
            first.complete('success', 200, null, 100L)
            second.complete('success', 200, null, 100L)
            nanos.addAndGet(100_000_000L)
        }
        Map summary = scope.end('success')
        Map phase = summary.phases.find { it.phase == 'projection_verification' }

        then:
        phase.inclusive_ms == 200
        phase.exclusive_ms == 200
        summary.providers.google_calendar.http_attempts == 2
        summary.providers.google_calendar.request_time_sum_ms == 200
        summary.elapsed_ms == 200
        summary.elapsed_ms != phase.inclusive_ms + summary.providers.google_calendar.request_time_sum_ms
        RunDiagnostics.formatDuration(200L) == '0.200 s'

        when:
        Map skipped = RunDiagnostics.summaryView(summary + [elapsed_ms: null, coverage: 'unknown'], 'work_summary', false, false)

        then:
        skipped.elapsed_ms == null
        skipped.coverage == 'unknown'
        !skipped.human.contains('0.000 s elapsed')
        skipped.human.contains('unknown')
    }

    def "human and JSON reports share one snapshot and label request time as nonadditive"() {
        given:
        Map snapshot = [
            schema_version: 1, run_id: 'run-1', work_id: 'work-1', attempt: 2, outcome: 'failed',
            elapsed_ms: 1_614_208L, coverage: 'partial', failed_phase: 'projection_verification',
            failure_class: 'rate_limit', retry_pending: true, work_terminal: false,
            phases: [[phase: 'projection_verification', inclusive_ms: 90_000L, exclusive_ms: 12_000L, coverage: 'measured']],
            waits: [queue_ms: 1500L, lock_ms: 0L, http_backoff_ms: 7000L, application_retry_ms: null, unattributed_ms: 40L],
            providers: [
                [provider: 'google_calendar', http_attempts: 252, successful: 240, failed: 12, in_flight: 0,
                 request_time_sum_ms: 48_000L, rate_limit_responses: 12, backoff_elapsed_ms: 7000L],
                [provider: 'todoist', http_attempts: 0, successful: 0, failed: 0, in_flight: 0,
                 request_time_sum_ms: 0L, rate_limit_responses: 0, backoff_elapsed_ms: 0L]
            ]
        ]

        when:
        Map rendered = RunDiagnostics.summaryView(snapshot, 'attempt_summary', false, true)

        then:
        rendered.schema_version == 1
        rendered.event == 'attempt_summary'
        rendered.elapsed_ms instanceof Number
        rendered.phases[0].inclusive_ms instanceof Number
        rendered.retry_pending == true
        rendered.work_terminal == false
        rendered.human.contains('26m 54.208 s')
        rendered.human.contains('Google Calendar: 252 HTTP attempts (240 successful, 12 failed)')
        rendered.human.contains('summed request time: 48.000 s (nonadditive to wall time)')
        rendered.human.contains('Todoist: 0 HTTP attempts')
        rendered.human.contains('retry_pending=true')
        rendered.human.contains('same_snapshot=true')
        rendered.same_snapshot == true
        !rendered.human.contains('task-name')
    }
}

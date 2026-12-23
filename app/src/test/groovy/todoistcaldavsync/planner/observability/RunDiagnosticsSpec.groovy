package todoistcaldavsync.planner.observability

import spock.lang.Specification

import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Consumer
import org.apache.log4j.Level
import org.apache.log4j.Logger

class RunDiagnosticsSpec extends Specification {
    ScheduledExecutorService timer

    def cleanup() { timer?.shutdownNow() }

    def 'DEBUG appender receives cycle request and lock diagnostics without a JUL handler'() {
        given:
        def logger = Logger.getLogger(RunDiagnostics.name)
        def previousLevel = logger.level
        logger.level = Level.DEBUG
        def output = new StringWriter()
        def appender = new org.apache.log4j.WriterAppender(new org.apache.log4j.PatternLayout('%p %m%n'), output)
        logger.addAppender(appender)
        def jul = java.util.logging.Logger.getLogger(RunDiagnostics.name)
        def previousJulLevel = jul.level
        jul.level = java.util.logging.Level.OFF
        def diagnostics = new RunDiagnostics(timer: false)

        when:
        def scope = diagnostics.open(kind: 'proposal', trigger: 'manual')
        scope.observeDispatch(provider: 'todoist', operation: 'tasks_list').complete('success', 200, null, 3L)
        diagnostics.recordLock(event: 'lock_rejected', operation: 'ai_confirmation', outcome: 'rejected')
        scope.end('success')

        then:
        new spock.util.concurrent.PollingConditions(timeout: 3).eventually {
            def rows = output.toString().readLines().findAll { it.contains('{') }.collect { line ->
                [level: line.substring(0, line.indexOf(' ')),
                 data: new groovy.json.JsonSlurper().parseText(line.substring(line.indexOf('{')))]
            }
            assert rows.any { it.level == 'DEBUG' && it.data.event == 'request_start' && it.data.operation == 'tasks_list' }
            assert rows.any { it.level == 'DEBUG' && it.data.event == 'request_end' && it.data.status == 200 }
            assert rows.any { it.data.event == 'lock_rejected' && it.data.operation == 'ai_confirmation' }
            assert rows.any { it.data.event == 'attempt_summary' }
        }

        cleanup:
        diagnostics?.shutdown()
        logger.removeAppender(appender)
        logger.level = previousLevel
        jul.level = previousJulLevel
        appender.close()
    }

    def 'process heartbeat observes actual journal ownership after the startup scope ends'() {
        given:
        def tick = new java.util.concurrent.atomic.AtomicReference<Runnable>()
        timer = new java.util.concurrent.ScheduledThreadPoolExecutor(1) {
            @Override java.util.concurrent.ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long first,
                                                                                   long period, TimeUnit unit) {
                tick.compareAndSet(null, command)
                super.schedule({ } as Runnable, 1, TimeUnit.DAYS)
            }
        }
        def events = new java.util.concurrent.LinkedBlockingQueue<Map>()
        def nanos = new AtomicLong()
        def diagnostics = new RunDiagnostics(timer: timer, nanoClock: nanos, sink: ({ Map event ->
            if (event.scope == 'process' || event.lock_name == 'calendar_journal_owner') events.offer(event)
        } as Consumer<Map>))
        def scope = diagnostics.open(kind: 'connectivity', trigger: 'startup')
        def journal = new todoistcaldavsync.planner.state.CalendarRunJournal(
            java.nio.file.Files.createTempDirectory('diagnostic-journal-'))
        scope.finishWork(false)
        Map acquired = events.poll(2, TimeUnit.SECONDS)

        when:
        nanos.set(TimeUnit.SECONDS.toNanos(10))
        tick.get().run()
        Map heartbeat = events.poll(2, TimeUnit.SECONDS)

        then:
        diagnostics.liveSnapshot().isEmpty()
        heartbeat.heartbeat
        heartbeat.held_locks*.lock_name == ['calendar_journal_owner']
        heartbeat.held_locks*.acquisition_id == [acquired.acquisition_id]
        heartbeat.held_locks*.held_ms == [10_000L]

        when:
        journal.close()
        Map released = events.poll(2, TimeUnit.SECONDS)

        then:
        released.event == 'lock_released'
        released.acquisition_id == acquired.acquisition_id
        diagnostics.lockSnapshot().held_locks.empty

        cleanup:
        journal?.close()
        diagnostics?.shutdown()
    }

    def 'executor handoff attributes nested lock events and clears context on a reused worker'() {
        given:
        List<Map> events = new CopyOnWriteArrayList<>()
        def diagnostics = new RunDiagnostics(timer: false, sink: ({ events << it } as Consumer<Map>))
        def worker = Executors.newSingleThreadExecutor()
        String id = RunDiagnostics.admissionId()
        Object monitor = new Object()

        when:
        worker.submit({
            RunDiagnostics.admitted(id) {
                def scope = diagnostics.open(kind: 'proposal')
                try {
                    RunDiagnostics.withMonitor('fixture_monitor', monitor, 'fixture') {
                        RunDiagnostics.withMonitor('fixture_monitor', monitor, 'fixture') {
                            throw new IllegalArgumentException('fixture failure')
                        }
                    }
                } catch (IllegalArgumentException expected) {
                    assert expected.message == 'fixture failure'
                } finally { scope.finishWork(false) }
            }
            def next = diagnostics.open(kind: 'sync')
            try { assert next.workId != id } finally { next.finishWork(false) }
        } as Runnable).get(2, TimeUnit.SECONDS)

        then:
        new spock.util.concurrent.PollingConditions(timeout: 2).eventually {
            List<Map> locks = events.findAll { it.lock_name == 'fixture_monitor' }
            assert locks.findAll { it.event == 'lock_acquired' }*.depth == [1, 2]
            assert locks.findAll { it.event == 'lock_released' }*.depth == [1, 0]
            assert locks*.work_id.toSet() == [id] as Set
            assert locks.findAll { it.acquisition_id }*.acquisition_id.toSet().size() == 1
        }
        diagnostics.lockSnapshot().held_locks.empty

        cleanup:
        worker?.shutdownNow()
        diagnostics?.shutdown()
    }

    def 'lock release on a different thread preserves original owner and separate monotonic intervals'() {
        given:
        AtomicLong nanos = new AtomicLong(0)
        def released = new java.util.concurrent.LinkedBlockingQueue<Map>()
        long requester = Thread.currentThread().id
        def diagnostics = new RunDiagnostics(nanoClock: nanos, timer: false, sink: ({ Map event ->
            if (event.event == 'lock_released') released.offer(event)
        } as Consumer<Map>))
        def attempt = diagnostics.beginLock('fixture_lock', new Object(), 'file', 'blocking', 'fixture')
        nanos.set(137_000_000L)

        expect:
        diagnostics.lockSnapshot().waiting_locks*.wait_ms == [137]

        when:
        attempt.acquired()
        nanos.set(608_000_000L)
        Map live = diagnostics.lockSnapshot()
        Thread closer = Thread.start { attempt.released() }
        closer.join(1_000L)
        Map terminal = released.poll(2, java.util.concurrent.TimeUnit.SECONDS)

        then:
        live.held_locks*.held_ms == [471]
        live.waiting_locks.empty
        terminal.owner_thread_id == requester
        terminal.owner_thread_id != closer.id
        live.held_locks*.acquisition_id == [terminal.acquisition_id]
        terminal.wait_ms == 137
        terminal.held_ms == 471
        terminal.depth == 0
        diagnostics.lockSnapshot().held_locks.empty
    }

    def 'interrupted waiting and uncertain release do not fabricate a successful unlock'() {
        given:
        List<Map> events = new CopyOnWriteArrayList<>()
        def diagnostics = new RunDiagnostics(timer: false, sink: ({ events << it } as Consumer<Map>))
        def path = java.nio.file.Path.of('/fixture/private-account/state.lock')
        def holder = diagnostics.beginLock('fixture_file', path, 'file', 'try', 'fixture')
        holder.acquired()
        def waiter = diagnostics.beginLock('fixture_file', path, 'file', 'blocking', 'fixture')

        when:
        waiter.failed(new java.nio.channels.FileLockInterruptionException())
        holder.releaseFailed()

        then:
        diagnostics.lockSnapshot().waiting_locks.empty
        diagnostics.lockSnapshot().held_locks*.release_unknown == [true]
        diagnostics.lockSnapshot().lock_coverage == 'incomplete'
        new spock.util.concurrent.PollingConditions(timeout: 2).eventually {
            assert events*.event == ['lock_acquired', 'lock_wait_start', 'lock_wait_end', 'lock_release_failed']
        }
        events[2].outcome == 'interrupted'
        events[2].owner_id == null && events[2].held_ms == null
        events[3].acquisition_id == events[0].acquisition_id
        !events.toString().contains('private-account')

        cleanup:
        holder?.released()
        diagnostics?.shutdown()
    }

    def 'a stalled diagnostic sink cannot delay writer release and bounded evidence reports loss'() {
        given:
        def entered = new CountDownLatch(1)
        def unblock = new CountDownLatch(1)
        def state = new todoistcaldavsync.planner.state.ApplicationStateStore(
            java.nio.file.Files.createTempDirectory('diagnostic-lease-'))
        def nanos = new AtomicLong()
        def diagnostics = new RunDiagnostics(timer: false, nanoClock: nanos, sink: ({ Map event ->
            entered.countDown()
            unblock.await(10, TimeUnit.SECONDS)
            throw new IllegalStateException('fixture sink unavailable')
        } as Consumer<Map>))
        def pool = Executors.newSingleThreadExecutor()

        when:
        def writer = pool.submit({
            def scope = diagnostics.open(kind: 'sync')
            try {
                assert entered.await(2, TimeUnit.SECONDS)
                state.withMutationLock {
                    scope.phase('sync_write') {
                        // Overload both registries while the first existing run event is still in the sink.
                        def attempts = (1..260).collect {
                            diagnostics.beginLock('fixture_waiter', new Object(), 'file', 'blocking', 'fixture')
                        }
                        assert diagnostics.lockSnapshot().waiting_locks.size() <= 256
                        long beforeHeartbeat = diagnostics.lockSnapshot().diagnostic_events_dropped
                        nanos.set(TimeUnit.SECONDS.toNanos(10))
                        assert scope.heartbeatIfDue()
                        assert diagnostics.lockSnapshot().diagnostic_events_dropped == beforeHeartbeat + 1
                        attempts.each { it.rejected() }
                    }
                }
            } finally { scope.finishWork(false) }
        } as Runnable)
        writer.get(3, TimeUnit.SECONDS)
        Map snapshot = diagnostics.lockSnapshot()
        def lease = state.tryMutationLease()
        if (lease.present) lease.get().call()

        then:
        unblock.count == 1
        lease.present
        diagnostics.lastSummary().outcome == 'success'
        snapshot.held_locks.empty && snapshot.waiting_locks.empty
        snapshot.lock_registry_overflow > 0
        snapshot.lock_events_dropped > 0
        snapshot.diagnostic_events_dropped > snapshot.lock_events_dropped
        snapshot.lock_coverage == 'incomplete'

        when:
        unblock.countDown()

        then:
        new spock.util.concurrent.PollingConditions(timeout: 2).eventually {
            assert diagnostics.lockSnapshot().diagnostic_sink_failures > 0
        }

        cleanup:
        unblock?.countDown()
        pool?.shutdownNow()
        diagnostics?.shutdown()
    }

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
        new spock.util.concurrent.PollingConditions(timeout: 2).eventually {
            assert events*.event.containsAll(['run_start', 'phase_start', 'attempt_summary'])
        }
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

    def "lock records keep wait separate from hold and retain the original acquisition"() {
        given:
        AtomicLong nanos = new AtomicLong(0)
        List<Map> events = new CopyOnWriteArrayList<>()
        RunDiagnostics diagnostics = new RunDiagnostics(clock: { Instant.parse('2026-12-01T12:00:00Z') },
            nanoClock: nanos, timer: false, sink: ({ Map event -> events << new LinkedHashMap(event) } as Consumer<Map>))

        when:
        nanos.addAndGet(5_000_000L)
        diagnostics.recordLock([event: 'lock_wait_start', lock_name: 'daemon_mutation', lock_id: 'lock-1',
            lock_attempt_id: 'attempt-1', acquisition_mode: 'blocking', wait_ms: null, held_ms: null,
            owner_thread_name: 'smartplanner-daemon'])
        nanos.addAndGet(7_000_000L)
        diagnostics.recordLock([event: 'lock_acquired', lock_name: 'daemon_mutation', lock_id: 'lock-1',
            lock_attempt_id: 'attempt-1', acquisition_id: 'acq-1', wait_ms: 5L, held_ms: null,
            owner_thread_name: 'smartplanner-daemon'])
        nanos.addAndGet(11_000_000L)
        diagnostics.recordLock([event: 'lock_released', lock_name: 'daemon_mutation', lock_id: 'lock-1',
            lock_attempt_id: 'attempt-1', acquisition_id: 'acq-1', wait_ms: 5L, held_ms: 11L,
            owner_thread_name: 'smartplanner-daemon'])

        then:
        new spock.util.concurrent.PollingConditions(timeout: 2).eventually {
            assert events*.event.containsAll(['lock_wait_start', 'lock_acquired', 'lock_released'])
        }
        events*.event == ['lock_wait_start', 'lock_acquired', 'lock_released']
        events.every { it.lock_schema_version == RunDiagnostics.LOCK_SCHEMA_VERSION && it.process_instance_id }
        events[1].wait_ms == 5L
        events[1].held_ms == null
        events[2].held_ms == 11L
        events[2].acquisition_id == events[1].acquisition_id
        events[2].wait_ms != events[2].held_ms

        cleanup:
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
        new spock.util.concurrent.PollingConditions(timeout: 2).eventually {
            assert events.any { it.event == 'progress' && it.heartbeat == true }
        }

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

    def 'a publication-only export preserves the attempt total and the issuing phase delta'() {
        given:
        def nanos = new AtomicLong(1_000_000_000L)
        def events = new java.util.concurrent.LinkedBlockingQueue<Map>()
        def diagnostics = new RunDiagnostics(timer: false, nanoClock: nanos,
            sink: ({ Map event -> if (event.event in ['phase_start', 'phase_end']) events.offer(event) } as Consumer<Map>))
        def scope = diagnostics.open(kind: 'proposal', trigger: 'manual')
        Closure dispatch = { String operation ->
            scope.observeDispatch(provider: 'google_calendar', operation: operation).complete('success', 200, null, 5L)
            nanos.addAndGet(5_000_000L)
        }

        when:
        scope.phase('calendar_input_read') {
            dispatch('events_range_list')
            scope.phase('projection_identity_census') { 2.times { dispatch('proposal_identity_census') } }
            nanos.addAndGet(7_000_000L)
        }
        scope.phase('projection_exact_reads') { dispatch('event_get') }
        scope.phase('publish') { nanos.addAndGet(13_000_000L) }
        def phases = (1..8).collect { events.poll(2, TimeUnit.SECONDS) }
        def census = phases.findAll { it.phase == 'projection_identity_census' }
        Map publication = phases.last()

        then:
        publication.event == 'phase_end'
        publication.phase == 'publish'
        publication.providers.google_calendar.http_attempts == 4
        publication.elapsed_ms == 40
        census.last().elapsed_ms - census.first().elapsed_ms == 10
        census.last().providers.google_calendar.http_attempts - census.first().providers.google_calendar.http_attempts == 2

        cleanup:
        scope?.close()
        diagnostics?.shutdown()
    }

    def 'a recaptured proposal keeps dispatch totals and reports the innermost failing phase'() {
        given:
        def diagnostics = new RunDiagnostics(timer: false)
        def scope = diagnostics.open(kind: 'proposal', trigger: 'manual')
        scope.notePreparationPass()
        scope.setTotal(2)
        scope.markChecked()
        scope.observeDispatch(provider: 'google_calendar', operation: 'proposal_identity_census').complete('success', 200, null, 5L)

        when:
        scope.resetProgress()
        scope.notePreparationPass()
        scope.phase('calendar_input_read') {
            scope.phase('projection_exact_reads') {
                scope.observeDispatch(provider: 'google_calendar', operation: 'event_get').complete('success', 200, null, 5L)
                throw new IllegalStateException('missing exact resource')
            }
        }

        then:
        thrown(IllegalStateException)
        def result = scope.finishWork(true)
        result.failed_phase == 'projection_exact_reads'
        result.checked == 0
        result.total == null
        result.workload.preparation_passes == 2
        result.providers.google_calendar.http_attempts == 2

        cleanup:
        scope?.close()
        diagnostics?.shutdown()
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

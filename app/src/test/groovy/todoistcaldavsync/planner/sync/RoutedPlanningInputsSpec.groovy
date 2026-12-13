package todoistcaldavsync.planner.sync

import com.github.tomakehurst.wiremock.WireMockServer
import groovy.json.JsonOutput
import spock.lang.Specification
import spock.lang.TempDir
import todoistcaldavsync.planner.CalendarProviderConfig
import todoistcaldavsync.planner.adapters.GoogleCalendarApiGateway
import todoistcaldavsync.planner.adapters.ProjectionCalendarGateway
import todoistcaldavsync.planner.config.PlannerConfig
import todoistcaldavsync.planner.domain.*
import todoistcaldavsync.planner.scheduling.AvailabilityCalculator
import todoistcaldavsync.planner.scheduling.DeterministicScheduler
import todoistcaldavsync.planner.state.ApplicationStateStore

import java.nio.file.Path
import java.time.Instant

import static com.github.tomakehurst.wiremock.client.WireMock.*
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options

class RoutedPlanningInputsSpec extends Specification {
    @TempDir Path directory
    Instant now = Instant.parse('2026-11-20T09:00:00Z')
    Instant start = Instant.parse('2026-11-24T00:00:00Z')
    Instant end = start.plusSeconds(86400)
    List<CalendarEvent> events = []
    ProjectionCalendarGateway calendar = Stub() {
        projectionResourceId(_, _) >> { destination, uid -> uid }
        projectionTitle(_, _) >> { destination, title -> title }
        findEventByUid(_) >> { String uid -> events.find { it.uid == uid } }
    }

    PlannerConfig config(Map stability = [:], String manualLabel = 'manual') {
        PlannerConfig.fromMap(planner: [timezone: 'UTC',
            routing: [mode: 'legacy_rules', labelsToInclude: ['work'], rules: [[rule: 'work', calendarName: 'Work']]],
            tasks: [manual_label: manualLabel], batching: [enabled: false],
            stability: [minimum_buffer_between_blocks_minutes: 0] + stability,
            availability: [working_windows: [weekday: ['09:00-11:00']]]])
    }

    Task task(PlannerConfig cfg, String id, String due = '2026-11-24T09:00:00Z', List labels = ['work']) {
        Task.fromTodoistMap([id: id, content: id, labels: labels,
            due: due == null ? null : [date: due], duration: [amount: 60, unit: 'minute']],
            cfg.durationResolver, cfg.manualLabel, cfg.timezone)
    }

    CalendarEvent project(PlannerConfig cfg, Task task) {
        CalendarEvent event = new RoutedProjections(cfg, calendar).fromTask(task)
        event = ProjectionMetadata.eventFromMap(ProjectionMetadata.eventMap(event) + [etag: 'version-1'])
        events << event
        event
    }

    def 'Google proposal requires exact reads and one full census before it accepts live projections (#change)'() {
        given:
        def cfg = config()
        def tasks = [task(cfg, 'inside'), task(cfg, 'outside', '2026-11-25T09:00:00Z')]
        def inside = project(cfg, tasks[0])
        def outside = project(cfg, tasks[1])
        def store = new ApplicationStateStore(directory)
        store.commitProjections([outside])
        def server = new WireMockServer(options().dynamicPort())
        server.start()
        def googleConfig = new CalendarProviderConfig.GoogleCalendarApiConfig(
            directory.resolve('client'), directory.resolve('token'), directory.resolve('qa-token'),
            'owner@example.test', 8787, [[name: 'Work', id: 'work', role: 'hard_blocker', managed_destination: true],
                [name: 'Personal', id: 'personal', role: 'hard_blocker']])
        def google = new GoogleCalendarApiGateway(config: googleConfig, managedCalendarNames: ['Work'],
            baseUrl: "http://localhost:${server.port()}/calendar/v3", allowInsecureHttp: true,
            accessTokenSupplier: { 'test-token' })
        def workPath = urlPathEqualTo('/calendar/v3/calendars/work/events')
        def personalPath = urlPathEqualTo('/calendar/v3/calendars/personal/events')
        def exactPath = urlPathEqualTo("/calendar/v3/calendars/work/events/${URLEncoder.encode(outside.id, 'UTF-8')}")
        def exact = googleRow(outside, cfg)
        if (change in ['exact title', 'stale disk']) exact += [summary: 'Cosmetic edit', etag: 'updated']
        if (change == 'cancelled exact') exact = [id: outside.id, status: 'cancelled']
        server.stubFor(get(exactPath).willReturn(change == 'missing exact' ? notFound() : okJson(JsonOutput.toJson(exact))))
        def fromCensus = googleRow(inside, cfg) + drift
        server.stubFor(get(workPath).withQueryParam('fields', containing('iCalUID'))
            .willReturn(okJson(JsonOutput.toJson([items: [fromCensus, change == 'stale disk' ? exact : googleRow(outside, cfg)], nextSyncToken: 'work']))))
        server.stubFor(get(personalPath).withQueryParam('fields', containing('iCalUID'))
            .willReturn(okJson('{"nextSyncToken":"personal"}')))
        def inputs = new RoutedPlanningInputs(cfg, store, google)
        Map prepared = null
        IllegalStateException failure = null

        when:
        try {
            prepared = inputs.prepare(tasks, [inside], start, end, now)
        } catch (IllegalStateException e) {
            failure = e
        }

        then:
        failure?.message == expected
        if (expected == null) assert prepared.source.projections*.uid.toSet() == [inside.uid, outside.uid] as Set
        server.verify(1, getRequestedFor(exactPath))
        server.verify(censusCalls, getRequestedFor(urlPathMatching('/calendar/v3/calendars/.*/events'))
            .withQueryParam('fields', containing('iCalUID')))
        server.allServeEvents.size() == 1 + censusCalls

        and: 'apply independently reads the live source and refuses an edit after preparation'
        if (change == 'unchanged') {
            server.stubFor(get(workPath).withQueryParam('timeMin', equalTo(start.toString()))
                .willReturn(okJson(JsonOutput.toJson([items: [googleRow(inside, cfg)]]))))
            server.stubFor(get(personalPath).withQueryParam('timeMin', equalTo(start.toString()))
                .willReturn(okJson('{"items":[]}')))
            [workPath, personalPath].each { path ->
                server.stubFor(get(path).withQueryParam('iCalUID', equalTo(inside.uid)).willReturn(okJson('{"items":[]}')))
                def rows = path == workPath ? [googleRow(inside, cfg) + [etag: 'after-proposal']] : []
                server.stubFor(get(path).withQueryParam('privateExtendedProperty', equalTo("plannerUid=${inside.uid}"))
                    .willReturn(okJson(JsonOutput.toJson([items: rows]))))
            }
            def approved = Plan.builder().id('approved').createdAt(now).tasks(tasks)
                .metrics([routedSource: prepared.source]).build()
            try {
                inputs.requireSource(approved, tasks)
                assert false: 'apply must reject the edited projection'
            } catch (IllegalStateException edited) {
                assert edited.message == 'projection resource changed; reconciliation required'
            }
            server.verify(2, getRequestedFor(urlPathMatching('/calendar/v3/calendars/.*/events'))
                .withQueryParam('iCalUID', equalTo(inside.uid)))
            server.verify(2, getRequestedFor(urlPathMatching('/calendar/v3/calendars/.*/events'))
                .withQueryParam('privateExtendedProperty', equalTo("plannerUid=${inside.uid}")))
        }

        cleanup:
        server?.stop()

        where:
        change            | drift                                            | censusCalls | expected
        'unchanged'       | [:]                                              | 2           | null
        'census etag'     | [etag: 'later']                                   | 2           | 'projection resource changed; reconciliation required'
        'census fields'   | [summary: 'Edited']                               | 2           | 'projection resource changed; reconciliation required'
        'description'     | [description: 'Edited']                           | 2           | 'projection resource changed; reconciliation required'
        'transparency'    | [transparency: 'transparent']                     | 2           | 'projection resource changed; reconciliation required'
        'schedule'        | [start: [dateTime: '2026-11-24T09:15:00Z']]       | 2           | 'projection resource changed; reconciliation required'
        'exact title'     | [:]                                              | 2           | 'projection resource changed; reconciliation required'
        'stale disk'      | [:]                                              | 2           | null
        'missing exact'   | [:]                                              | 0           | 'missing current projection; reconcile cancellation before planning'
        'cancelled exact' | [:]                                              | 0           | 'missing current projection; reconcile cancellation before planning'
    }

    private static Map googleRow(CalendarEvent event, PlannerConfig cfg) {
        GoogleCalendarApiGateway.toGoogleEvent(event, cfg.timezone) +
            [id: event.id, iCalUID: event.id + '@google.test', etag: event.etag]
    }

    def 'ordinary overlapping current placements move with either hand-move protection setting'() {
        given:
        def cfg = config([keep_manual_moves: keep])
        def tasks = [task(cfg, 'a'), task(cfg, 'z')]
        tasks.each { project(cfg, it) }
        def inputs = new RoutedPlanningInputs(cfg, new ApplicationStateStore(directory), calendar)

        when:
        Map prepared = inputs.prepare(tasks, events, start, end, now)
        def slots = new AvailabilityCalculator(cfg).calculate(start, end, prepared.events).slots
        Plan plan = new DeterministicScheduler(cfg).propose(prepared.tasks, slots, start, end, now, prepared.previous)

        then:
        prepared.retained.empty
        prepared.previous.scheduledBlocks.every { !it.manualOverride }
        plan.scheduledBlocks*.start.toSet().size() == 2
        plan.changes.find { it.type == 'move' }.with {
            previousStart == Instant.parse('2026-11-24T09:00:00Z') &&
                newStart == Instant.parse('2026-11-24T10:00:00Z') && metadata.approvalRequired
        }

        where:
        keep << [true, false]
    }

    def 'freeze window and explicit freezing are independent of hand-move protection'() {
        given:
        def cfg = config([keep_manual_moves: keep, freeze_within: window])
        def candidate = task(cfg, 'a')
        project(cfg, candidate)

        when:
        Map prepared = new RoutedPlanningInputs(cfg, new ApplicationStateStore(directory), calendar)
            .prepare([candidate], events, start, end, clock, explicit ? ['a'] as Set : [] as Set)

        then:
        prepared.retained.size() == (protectedPlacement ? 1 : 0)
        prepared.previous.scheduledBlocks.size() == (protectedPlacement ? 0 : 1)

        where:
        keep  | window  | clock                                  | explicit || protectedPlacement
        true  | 'PT48H' | Instant.parse('2026-11-22T09:00:00Z')   | false    || true
        false | 'PT48H' | Instant.parse('2026-11-22T09:00:00Z')   | false    || true
        false | 'PT48H' | Instant.parse('2026-11-22T08:59:59Z')   | false    || false
        true  | 'PT0S'  | Instant.parse('2026-11-24T09:00:00Z')   | false    || false
        false | 'PT0S'  | Instant.parse('2026-11-24T09:00:00Z')   | true     || true
        true  | 'PT0S'  | Instant.parse('2026-11-20T09:00:00Z')   | true     || true
    }

    def 'applied calendar baseline distinguishes hand moves from inherited or planner-written times'() {
        given:
        def cfg = config([keep_manual_moves: keep])
        def candidate = task(cfg, 'a')
        CalendarEvent live = project(cfg, candidate)
        def store = new ApplicationStateStore(directory)
        store.putMapping(AppliedMapping.builder().taskId('a').eventUid(live.uid)
            .planId('applied-plan').blockId('applied-block')
            .slotStart(live.start.minusSeconds(moved ? 3600 : 0)).slotEnd(live.end.minusSeconds(moved ? 3600 : 0))
            .appliedAt(now).calendarStatus(ApplyItemStatus.APPLIED).todoistStatus(ApplyItemStatus.APPLIED).build())

        when:
        Map prepared = new RoutedPlanningInputs(cfg, store, calendar).prepare([candidate], events, start, end, now)

        then:
        (prepared.retained + prepared.previous.scheduledBlocks)[0].manualOverride == moved
        prepared.retained.size() == (moved && keep ? 1 : 0)

        where:
        moved | keep
        true  | true
        true  | false
        false | true
        false | false
    }

    def 'latest verified planner write supersedes old applied times but reverse sync does not'() {
        given:
        def cfg = config()
        def store = new ApplicationStateStore(directory)
        def old = project(cfg, task(cfg, 'a', '2026-11-24T08:00:00Z'))
        def candidate = task(cfg, 'a')
        def live = project(cfg, candidate)
        def metadata = new ProjectionMetadata(ProjectionMetadata.read(live).value + [revision: 2])
        live = ProjectionMetadata.eventFromMap(ProjectionMetadata.eventMap(live) +
            [description: metadata.description('a', live.uid, 'sync')])
        events = [live]
        [old, live].eachWithIndex { CalendarEvent event, int index ->
            String id = 'write-' + index
            String key = ProjectionReplacementService.key(event)
            store.beginSyncOperation(id, [type: index == 0 ? 'routed-plan' : writer,
                taskIds: ['a'], resources: [(key): [action: 'update', event: ProjectionMetadata.eventMap(event)]]])
            store.checkpointSyncResource(id, key, 'verified', [event: ProjectionMetadata.eventMap(event)])
            store.commitSyncProjections(id)
        }

        when:
        Map prepared = new RoutedPlanningInputs(cfg, store, calendar).prepare([candidate], events, start, end, now)

        then:
        prepared.retained.size() == (writer == 'schedule-transform' ? 1 : 0)
        (prepared.retained + prepared.previous.scheduledBlocks)[0].manualOverride == (writer == 'schedule-transform')

        where:
        writer << ['routed-plan', 'schedule-forward', 'schedule-transform']
    }

    def 'configured manual label blocks timed work but unscheduled manual work reserves nothing'() {
        given:
        def cfg = config([keep_manual_moves: false, freeze_within: 'PT0S'], label)
        def fixed = task(cfg, 'fixed', '2026-11-24T09:00:00Z', ['work', label])
        def unscheduled = task(cfg, 'unscheduled', null, ['work', label])
        def urgent = Task.fromTodoistMap([id: 'urgent', content: 'Hard commitment', priority: 4,
            labels: ['work', 'hard'], deadline: [date: '2026-11-24'], duration: [amount: 120, unit: 'minute']],
            cfg.durationResolver, cfg.manualLabel, cfg.timezone)
        project(cfg, fixed)

        when:
        Map prepared = new RoutedPlanningInputs(cfg, new ApplicationStateStore(directory), calendar)
            .prepare([fixed, unscheduled, urgent], events, start, end, now)
        def slots = new AvailabilityCalculator(cfg).calculate(start, end, prepared.events).slots
        Plan plan = new DeterministicScheduler(cfg).propose(prepared.tasks, slots, start, end, now, prepared.previous)

        then:
        prepared.tasks*.id == ['urgent']
        prepared.previous.scheduledBlocks.empty
        prepared.events.size() == 1
        prepared.events[0].role == EventRole.HARD_BLOCKER
        slots*.start == [Instant.parse('2026-11-24T10:00:00Z')]
        plan.scheduledBlocks.empty
        plan.unscheduled*.task*.id == ['urgent']
        plan.unscheduled[0].code == 'deadline_infeasible'

        where:
        label << ['manual', 'fixed-by-me']
    }
}

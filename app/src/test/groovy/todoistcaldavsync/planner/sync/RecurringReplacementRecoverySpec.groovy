package todoistcaldavsync.planner.sync

import spock.lang.Specification
import spock.lang.TempDir
import todoistcaldavsync.planner.adapters.ProjectionCalendarGateway
import todoistcaldavsync.planner.config.PlannerConfig
import todoistcaldavsync.planner.domain.CalendarEvent
import todoistcaldavsync.planner.domain.ProjectionMetadata
import todoistcaldavsync.planner.domain.Task
import todoistcaldavsync.planner.state.ApplicationStateStore
import todoistcaldavsync.planner.state.ProjectionReplacementPermit

import java.nio.file.Path

class RecurringReplacementRecoverySpec extends Specification {
    @TempDir Path directory

    def 'resume adopts a committed schedule-forward successor from #initial state and verifies retirement'() {
        given:
        def fixture = fixture('schedule-forward', true, initial)
        def store = fixture.store
        CalendarEvent source = fixture.source, target = fixture.target, successor = fixture.successor
        boolean retired = false
        int preflights = 0
        int validations = 0
        ProjectionCalendarGateway gateway = Mock()
        def service = new ProjectionReplacementService(store, gateway, { Map evidence ->
            assert evidence.taskBaselines == [recurring: [version: 'fresh']]
            preflights++
        })

        when:
        Map result = service.resume('replacement')

        then:
        _ * gateway.readResource('Work', _) >> { String calendar, String id ->
            if (id == source.id) return retired ? null : source
            if (id == successor.id) return successor
            null
        }
        _ * gateway.verifyReplacement(_, _) >> { CalendarEvent requested, ProjectionReplacementPermit permit ->
            validations++
            permit.validate(requested, retired ? [successor] : [source, successor])
            successor
        }
        0 * gateway.createReplacement(_, _)
        1 * gateway.retireProjection({ it.id == source.id }) >> { retired = true }
        result.status == 'verified'
        preflights > 0
        validations > 0
        store.loadSyncOperations().replacement.outcomes[ProjectionReplacementService.key(target)].evidence.event.id == successor.id
        store.loadSyncOperations().replacement.outcomes[ProjectionReplacementService.key(source)].evidence.absent == true
        store.loadProjections()[ApplicationStateStore.projectionKey(source)].status == 'retired'
        store.loadProjections()[ApplicationStateStore.projectionKey(successor)].status == 'current'

        where:
        initial << ['pending', 'unknown']
    }

    def 'resume refuses a collision without qualifying committed successor evidence: #caseName'() {
        given:
        def fixture = fixture(writer, committed)
        def store = fixture.store
        CalendarEvent source = fixture.source, target = fixture.target, successor = fixture.successor
        CalendarEvent collision = changed ? copy(successor, [title: 'human edit']) : successor
        CalendarEvent foreign = copy(successor, [id: 'foreign'])
        int preflights = 0
        ProjectionCalendarGateway gateway = Mock()
        def service = new ProjectionReplacementService(store, gateway, { Map ignored -> preflights++ })

        when:
        service.resume('replacement')

        then:
        _ * gateway.readResource('Work', _) >> { String calendar, String id ->
            id == source.id ? source : id == collision.id ? collision : null
        }
        _ * gateway.verifyReplacement(_, _) >> { CalendarEvent requested, ProjectionReplacementPermit permit ->
            permit.validate(requested, extraCollision ? [source, collision, foreign] : [source, collision])
            collision
        }
        _ * gateway.createReplacement(_, _) >> { CalendarEvent requested, ProjectionReplacementPermit permit ->
            permit.validate(requested, [source, collision])
            throw new IllegalStateException('unexpected creation')
        }
        0 * gateway.retireProjection(_)
        thrown(IllegalStateException)
        preflights > 0
        store.loadSyncOperations().replacement.status == 'pending'

        where:
        caseName                    | writer             | committed | changed | extraCollision
        'different writer'          | 'routed-plan'      | true      | false   | false
        'verified but uncommitted'  | 'schedule-forward' | false     | false   | false
        'edited successor'          | 'schedule-forward' | true      | true    | false
        'additional unrelated copy' | 'schedule-forward' | true      | false   | true
    }

    def 'stale task preflight prevents adoption and retirement'() {
        given:
        def fixture = fixture('schedule-forward', true)
        ProjectionCalendarGateway gateway = Mock()
        def service = new ProjectionReplacementService(fixture.store, gateway, { Map ignored ->
            throw new IllegalStateException('task changed')
        })

        when:
        service.resume('replacement')

        then:
        def failure = thrown(IllegalStateException)
        failure.message == 'task changed'
        0 * gateway.createReplacement(_, _)
        0 * gateway.verifyReplacement(_, _)
        0 * gateway.retireProjection(_)
        fixture.store.loadSyncOperations().replacement.status == 'pending'
    }

    def 'restart revalidates an adopted successor before retrying retirement'() {
        given:
        def fixture = fixture('schedule-forward', true)
        CalendarEvent source = fixture.source, successor = fixture.successor
        boolean retired = false
        boolean failRetirement = true
        ProjectionCalendarGateway gateway = Mock()
        def service = new ProjectionReplacementService(fixture.store, gateway, { Map ignored -> })

        when:
        String error = null
        try { service.resume('replacement') } catch (IllegalStateException e) { error = e.message }
        String checkpoint = fixture.store.loadSyncOperations().replacement.outcomes[ProjectionReplacementService.key(fixture.target)].state
        failRetirement = false
        Map result = service.resume('replacement')

        then:
        _ * gateway.readResource('Work', _) >> { String calendar, String id ->
            id == source.id ? (retired ? null : source) : id == successor.id ? successor : null
        }
        _ * gateway.verifyReplacement(_, _) >> { CalendarEvent requested, ProjectionReplacementPermit permit ->
            permit.validate(requested, retired ? [successor] : [source, successor])
            successor
        }
        _ * gateway.retireProjection(_) >> {
            if (failRetirement) throw new IllegalStateException('interrupted')
            retired = true
        }
        0 * gateway.createReplacement(_, _)
        error == 'interrupted'
        checkpoint == 'verified'
        result.status == 'verified'
        retired
    }

    def 'verified uncommitted recovery checks fresh evidence: #change'() {
        given:
        def f = fixture('schedule-forward', true)
        CalendarEvent source = f.source, target = f.target, successor = f.successor
        f.store.checkpointSyncResource('replacement', ProjectionReplacementService.key(target), 'verified',
            [event: ProjectionMetadata.eventMap(successor)])
        f.store.checkpointSyncResource('replacement', ProjectionReplacementService.key(source), 'verified',
            [absent: true, id: source.id])
        CalendarEvent live = change == 'event' ? copy(successor, [etag: 'changed']) : successor
        CalendarEvent foreign = copy(successor, [id: 'foreign'])
        ProjectionCalendarGateway gateway = Mock()
        def service = new ProjectionReplacementService(f.store, gateway, { Map ignored ->
            if (change == 'task') throw new IllegalStateException('task changed')
        })

        when:
        Exception failure = null
        try { service.resume('replacement') } catch (Exception e) { failure = e }

        then:
        _ * gateway.readResource('Work', _) >> { String calendar, String id ->
            id == source.id ? (change == 'source' ? source : null) : id == successor.id ? live : null
        }
        _ * gateway.verifyReplacement(_, _) >> { CalendarEvent requested, ProjectionReplacementPermit permit ->
            permit.validate(requested, change == 'collision' ? [live, foreign] : [live])
            live
        }
        0 * gateway.retireProjection(_)
        (failure == null) == (change == 'none')
        failure == null || failure instanceof IllegalStateException
        f.store.syncProjectionsCommitted('replacement') == (change == 'none')

        where:
        change << ['none', 'task', 'event', 'source', 'collision']
    }

    private Map fixture(String writer, boolean committed, String initial = 'unknown') {
        def cfg = PlannerConfig.fromMap(planner: [timezone: 'UTC',
            routing: [mode: 'legacy_rules', labelsToInclude: ['work'], rules: [[rule: 'work', calendarName: 'Work']]],
            batching: [enabled: false], availability: [working_windows: [weekday: ['09:00-11:00']]]])
        ProjectionCalendarGateway builderGateway = Stub() {
            projectionResourceId(_, _) >> { destination, uid -> uid }
            projectionTitle(_, _) >> { destination, title -> title }
        }
        def projections = new RoutedProjections(cfg, builderGateway)
        def task = { String due -> Task.fromTodoistMap([id: 'recurring', content: 'Recurring', labels: ['work'],
            due: [date: due, is_recurring: true, string: 'every day', lang: 'en', timezone: 'UTC'],
            duration: [amount: 60, unit: 'minute']],
            cfg.durationResolver, cfg.manualLabel, cfg.timezone) }
        CalendarEvent source = copy(projections.fromTask(task('2026-11-23T09:00:00Z')), [id: 'old', etag: 'old-version'])
        CalendarEvent target = copy(projections.fromTask(task('2026-11-24T09:00:00Z')), [id: 'requested'])
        CalendarEvent successor = copy(target, [id: 'successor', etag: 'successor-version'])
        def store = new ApplicationStateStore(directory)
        String successorKey = ProjectionReplacementService.key(successor)
        store.beginSyncOperation('forward', [type: writer, taskIds: ['recurring'],
            routingFingerprint: cfg.routing.fingerprint,
            resources: [(successorKey): [action: 'create', event: ProjectionMetadata.eventMap(successor)]]])
        store.checkpointSyncResource('forward', successorKey, 'verified', [event: ProjectionMetadata.eventMap(successor)])
        if (committed) store.commitSyncProjections('forward')
        store.beginSyncOperation('replacement', [type: 'projection-replacement', taskIds: ['recurring'],
            routingFingerprint: cfg.routing.fingerprint, departureEvidence: [taskBaselines: [recurring: [version: 'fresh']],
                reports: [recurring: 'advanced_projected']],
            resources: [(ProjectionReplacementService.key(target)): [action: 'create', event: ProjectionMetadata.eventMap(target)],
                        (ProjectionReplacementService.key(source)): [action: 'retire', event: ProjectionMetadata.eventMap(source)]]])
        if (initial == 'unknown') {
            store.checkpointSyncResource('replacement', ProjectionReplacementService.key(target), 'unknown', [attempted: true])
        }
        [store: store, source: source, target: target, successor: successor]
    }

    private static CalendarEvent copy(CalendarEvent event, Map changes) {
        ProjectionMetadata.eventFromMap(ProjectionMetadata.eventMap(event) + changes)
    }
}

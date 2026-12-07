package todoistcaldavsync.planner.state

import todoistcaldavsync.planner.domain.CalendarEvent
import todoistcaldavsync.planner.domain.ProjectionMetadata

/** A live journal capability, not a general bypass for duplicate identities. */
final class ProjectionReplacementPermit {
    private final ApplicationStateStore store
    final String operationId

    ProjectionReplacementPermit(ApplicationStateStore store, String operationId) {
        if (store == null || !operationId) throw new IllegalArgumentException('durable replacement operation required')
        this.store = store
        this.operationId = operationId
        operation()
    }

    void validate(CalendarEvent target, Collection<CalendarEvent> collisions) {
        Map op = operation()
        List<Map> resources = op.intent.resources.values().toList()
        Map targetIntent = resources.find { it.action == 'create' && it.event == ProjectionMetadata.eventMap(target) }
        if (targetIntent == null) {
            targetIntent = resources.find { Map resource ->
                if (resource.action != 'create') return false
                CalendarEvent adopted = adoptableTarget(ProjectionMetadata.eventFromMap(resource.event as Map))
                adopted != null && ProjectionMetadata.eventMap(adopted) == ProjectionMetadata.eventMap(target)
            }
        }
        if (targetIntent == null || !resources.any { it.action == 'retire' }) {
            throw new IllegalStateException('target is not bound to the pending replacement journal')
        }
        ProjectionMetadata.read(target)
        Set<String> seen = [] as Set
        collisions.each { CalendarEvent live ->
            String key = live.calendarName + '\u0000' + live.id
            if (!seen.add(key)) throw new IllegalStateException('duplicate replacement resource')
            if (live.id == target.id && live.calendarName == target.calendarName && live.uid == target.uid) {
                Map intended = new LinkedHashMap(ProjectionMetadata.eventMap(target))
                Map observed = new LinkedHashMap(ProjectionMetadata.eventMap(live))
                intended.remove('etag'); intended.remove('lastModified')
                observed.remove('etag'); observed.remove('lastModified')
                if (intended != observed || !live.etag) {
                    throw new IllegalStateException('replacement target changed; reconciliation required')
                }
                return
            }
            Map source = resources.find { it.action == 'retire' && it.event.id == live.id &&
                it.event.calendarName == live.calendarName && it.event.uid == live.uid }
            if (source == null) throw new IllegalStateException('unrelated identity collision; replacement refused')
            ProjectionMetadata.requireUnchanged(ProjectionMetadata.eventFromMap(source.event as Map), live)
        }
    }

    /** Recover only an independently committed successor of the exact intended occurrence. */
    CalendarEvent adoptableTarget(CalendarEvent target) {
        Map op = operation()
        Map evidence = op.intent.departureEvidence as Map
        ProjectionMetadata metadata = ProjectionMetadata.read(target)
        if (!(evidence?.taskBaselines instanceof Map) || !evidence.taskBaselines ||
            !(evidence.reports instanceof Map) || metadata.value.historical || metadata.value.members.size() != 1) return null
        String taskId = metadata.value.members[0].taskId
        if (evidence.reports[taskId] != 'advanced_projected' || !evidence.taskBaselines.containsKey(taskId)) return null
        Map wanted = comparable(ProjectionMetadata.eventMap(target))
        List<Map> candidates = store.loadProjections().values().findAll { Map record ->
            if (record.status != 'current' || !(record.event instanceof Map) ||
                record.event.id == target.id || comparable(record.event as Map) != wanted) return false
            Map prior = store.loadSyncOperations()[record.operationId]
            prior?.status == 'verified' && prior.intent.type == 'schedule-forward' &&
                store.syncProjectionsCommitted(record.operationId as String) &&
                prior.outcomes.values().any { it.state == 'verified' && it.evidence?.event == record.event }
        }.toList()
        if (candidates.size() > 1) throw new IllegalStateException('multiple verified successors require reconciliation')
        candidates ? ProjectionMetadata.eventFromMap(candidates[0].event as Map) : null
    }

    private static Map comparable(Map event) {
        Map result = new LinkedHashMap(event)
        result.remove('id'); result.remove('etag'); result.remove('lastModified')
        result
    }

    private Map operation() {
        Map op = store.loadSyncOperations()[operationId]
        if (op == null || !(op.status in ['pending', 'verified']) ||
            (op.status == 'verified' && store.syncProjectionsCommitted(operationId)) ||
            op.intent.type != 'projection-replacement' ||
            op.outcomes.values().any { it.state == 'conflict' } ||
            op.intent.resources.values().any { !(it instanceof Map) || !(it.action in ['create', 'retire']) ||
                !(it.event instanceof Map) }) {
            throw new IllegalStateException('pending exact-resource replacement journal required')
        }
        op
    }
}

package todoistcaldavsync.planner.recurrence

import todoistcaldavsync.planner.adapters.LifecycleMutation
import todoistcaldavsync.planner.adapters.TodoistCommandState
import todoistcaldavsync.planner.adapters.TodoistLifecycleGateway
import todoistcaldavsync.planner.config.PlannerConfig
import todoistcaldavsync.planner.domain.ProjectionMetadata
import todoistcaldavsync.planner.domain.Task
import todoistcaldavsync.planner.state.ApplicationStateStore
import todoistcaldavsync.planner.state.PlanStore

/** Adopt only after journal/projection reconciliation, without rewriting native user fields. */
final class NativeEditAdoption {
    private final PlannerConfig config
    private final ApplicationStateStore store
    private final TodoistLifecycleGateway gateway

    NativeEditAdoption(PlannerConfig config, ApplicationStateStore store, TodoistLifecycleGateway gateway) {
        this.config = config; this.store = store; this.gateway = gateway
    }

    Task adopt(Task observed) {
        if (!config.recurrence.enabled || config.mode == 'preview') return null
        store.withMutationLock {
            Map pending = store.loadSyncOperations().values().find {
                (it.status != 'verified' || !store.syncProjectionsCommitted(it.id.toString())) && it.intent.taskIds.contains(observed.id)
            }
            if (pending != null) {
                if (pending.intent.type != 'native-edit-adoption') throw new IllegalStateException('overlapping write must reconcile before native-edit adoption')
                return resume(pending.id.toString())
            }
            Task live = read(observed.id)
            if (fields(live) != fields(observed) || live.description != observed.description || live.updatedAt != observed.updatedAt) {
                throw new IllegalStateException('native edit changed before adoption')
            }
            LifecycleMarker previous = live.lifecycleMarker
            if (previous == null || previous.taskId != live.id || live.completedCount != previous.completedCount ||
                !live.todoistDue?.completeRecurrenceTuple() ||
                (previous.deadlineMode != 'legacy' && !live.labels.any { it.equalsIgnoreCase(config.recurrence.seenLabel) })) {
                throw new IllegalStateException('native-edit adoption lacks intact occurrence authority')
            }
            store.loadProjections().values().findAll { it.status == 'current' }.each { Map record ->
                Map membership = ProjectionMetadata.read(ProjectionMetadata.eventFromMap(record.event as Map)).value
                membership.members.findAll { it.taskId == live.id }.each { Map member ->
                    if (member.occurrenceKey != live.occurrenceIdentity().occurrenceKey() || member.due != live.todoistDue.snapshotMap()) {
                        throw new IllegalStateException('projection must reconcile before native-edit adoption')
                    }
                }
            }
            List operations = store.loadSyncOperations().values().findAll { it.intent.taskIds.contains(live.id) }
            Map preference = DuePreferenceCodec.read(live.description)
            boolean echo = operations.any { operation -> operation.status == 'verified' &&
                operation.intent.type in ['routed-plan', 'schedule-transform'] &&
                new LifecycleMarkerCodec().read(operation.intent.tasks?.get(live.id)?.description?.toString())
                    .marker?.canonicalMap() == previous.canonicalMap() &&
                operation.outcomes.any { key, outcome -> operation.intent.resources[key].action == 'due' &&
                    outcome.evidence?.task instanceof Map && outcome.evidence.task.id == live.id &&
                    outcome.evidence.task.completedCount == live.completedCount && outcome.evidence.task.todoistDue == live.todoistDue.snapshotMap()
            } }
            boolean dueChanged = live.todoistDue.date != previous.lastVerifiedDue && live.todoistDue.date != previous.lastPlannerDue
            String id = 'native-edit-' + UUID.randomUUID().toString()
            LifecycleMarker next = new LifecycleMarker(taskId: live.id, completedCount: live.completedCount,
                deadlineMode: previous.deadlineMode, deadlineSource: previous.deadlineSource,
                deadlineDate: live.deadlineDate,
                pendingLegacySourceDate: previous.deadlineMode == 'legacy' && dueChanged && !echo ?
                    live.todoistDue.localDate(config.timezone) : previous.pendingLegacySourceDate,
                lastVerifiedDue: live.todoistDue.date, recurrenceFingerprint: LifecycleSupport.fingerprint(live.todoistDue),
                lastPlannerDue: echo ? live.todoistDue.date : dueChanged ? null : previous.lastPlannerDue,
                markerGeneration: previous.markerGeneration + 1L, lastCommandId: id)
            String description = live.description
            if (preference != null && dueChanged && !echo) {
                // Retain a civil preference only for a fresh date-only user edit; timed edits are protected placements.
                description = DuePreferenceCodec.remove(description)
            }
            description = new LifecycleMarkerCodec().merge(description, next)
            store.beginSyncOperation(id, [type: 'native-edit-adoption', taskIds: [live.id],
                resources: [('task:' + live.id): [action: 'native-edit-adoption', before: PlanStore.taskToMap(live),
                    description: description, commandId: UUID.randomUUID().toString()]]])
            resume(id)
        }
    }

    Task resume(String id) {
        if (!config.recurrence.enabled || config.mode == 'preview') throw new IllegalStateException('native adoption mutation authority is disabled')
        Map op = store.loadSyncOperations()[id]
        if (op?.intent?.type != 'native-edit-adoption') throw new IllegalArgumentException('native adoption operation required')
        String key = op.intent.resources.keySet().first()
        Map step = op.intent.resources[key]
        Task before = PlanStore.taskFromMap(step.before as Map), live = read(before.id)
        Map beforeFields = fields(before), liveFields = fields(live)
        if (beforeFields != liveFields) throw new IllegalStateException('native fields changed during adoption; preserve edits and review')
        if (live.description == step.description) {
            if (op.outcomes[key].state != 'verified') store.checkpointSyncResource(id, key, 'verified', [task: PlanStore.taskToMap(live)])
            store.commitSyncProjections(id)
            return live
        }
        if (op.outcomes[key].state in ['unknown', 'verified'] || live.description != before.description) {
            throw new IllegalStateException('unknown or competing provenance write requires review')
        }
        store.checkpointSyncResource(id, key, 'unknown', [attempted: true])
        def result = gateway.updateLifecycleFields(LifecycleMutation.validated(before.id, step.commandId.toString(), null, null, step.description.toString()))
        if (result == null || result.state == TodoistCommandState.REJECTED) throw new IllegalStateException('native adoption command rejected')
        live = read(before.id)
        if (fields(live) != beforeFields || live.description != step.description) throw new IllegalStateException('native adoption postconditions require reconciliation')
        store.checkpointSyncResource(id, key, 'verified', [task: PlanStore.taskToMap(live)])
        store.commitSyncProjections(id)
        live
    }

    private Task read(String id) {
        Map raw = gateway.fetchTask(id)
        if (raw == null || raw.checked in [true, 1] || raw.is_deleted in [true, 1] || raw.completed_at != null) {
            throw new IllegalStateException('active native task required for adoption')
        }
        Task.fromTodoistMap(raw, config.durationResolver, config.manualLabel, config.timezone)
    }

    private static Map fields(Task task) {
        Map value = PlanStore.taskToMap(task)
        ['description', 'updatedAt', 'projectName'].each { value.remove(it) }
        value
    }
}

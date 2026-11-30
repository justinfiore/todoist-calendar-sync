package todoistcaldavsync.planner.sync

import todoistcaldavsync.planner.adapters.TodoistCommandState
import todoistcaldavsync.planner.adapters.TodoistScheduleGateway
import todoistcaldavsync.planner.adapters.LifecycleMutation
import todoistcaldavsync.planner.config.PlannerConfig
import todoistcaldavsync.planner.domain.Task
import todoistcaldavsync.planner.recurrence.GuardedRecurringDueUpdate
import todoistcaldavsync.planner.recurrence.DuePreferenceCodec
import todoistcaldavsync.planner.state.PlanStore

import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter

/** Independently verified steps. The caller journals each step before using this write port. */
final class GuardedScheduleUpdate {
    private final TodoistScheduleGateway gateway
    private final PlannerConfig config

    GuardedScheduleUpdate(TodoistScheduleGateway gateway, PlannerConfig config) {
        this.gateway = gateway
        this.config = config
    }

    Task due(Task expected, Instant target, String commandId, boolean allowNewDue = false, Map conversion = null) {
        Task live = preflight(expected)
        if (target == null || (live.allDayDue && (conversion == null ||
            conversion != DuePreferenceCodec.conversion(live, config.timezone, dueValue(live, target)) ||
            DuePreferenceCodec.read(live.description) != conversion)) || (live.todoistDue == null && !allowNewDue)) {
            throw new IllegalStateException('Timed schedule required; date-only conversion is not authorized')
        }
        if (!live.allDayDue && live.dueTime == target) return live
        Task verified
        if (live.todoistDue?.recurring) {
            // A floating recurrence stays floating in the configured account timezone, including DST.
            String replacement = dueValue(live, target)
            verified = GuardedRecurringDueUpdate.update(gateway, config, live.id, replacement, commandId, live)
        } else {
            gateway.updateTaskDue(live.id, target.toString())
            verified = readActive(live.id)
        }
        if (verified.dueTime != target || verified.allDayDue ||
            verified.nativeDuration != live.nativeDuration || !unchanged(live, verified)) {
            throw new IllegalStateException('Due write postconditions failed; reconciliation required')
        }
        verified
    }

    String dueValue(Task task, Instant target) {
        task.todoistDue?.recurring && task.todoistDue.timezone == null ?
            DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(target.atZone(config.timezone).toLocalDateTime()) : target.toString()
    }

    Task preference(Task expected, Map intended, String commandId) {
        Task live = preflight(expected)
        String description = intended == null ? DuePreferenceCodec.remove(live.description) : DuePreferenceCodec.merge(live.description, intended)
        def outcome = gateway.updateLifecycleFields(LifecycleMutation.validated(live.id, commandId, null, null, description))
        if (outcome == null || outcome.state == TodoistCommandState.REJECTED) {
            throw new IllegalStateException('preference provenance write rejected')
        }
        Task verified = readActive(live.id)
        if (!intendedPreference(live, verified, intended)) {
            throw new IllegalStateException('preference provenance write requires reconciliation')
        }
        verified
    }

    static boolean intendedPreference(Task before, Task live, Map intended) {
        String description = intended == null ? DuePreferenceCodec.remove(before.description) : DuePreferenceCodec.merge(before.description, intended)
        if (live.description != description) return false
        Map a = PlanStore.taskToMap(before), b = PlanStore.taskToMap(live)
        ['description', 'updatedAt', 'projectName'].each { a.remove(it); b.remove(it) }
        a == b
    }

    Task duration(Task expected, long minutes, String commandId) {
        if (minutes < 1 || minutes > Integer.MAX_VALUE) {
            throw new IllegalArgumentException('Native duration must be positive representable whole minutes')
        }
        Task live = preflight(expected)
        if (live.todoistDue == null || live.allDayDue) {
            throw new IllegalStateException('Native-duration write requires an active timed schedule')
        }
        Duration target = Duration.ofMinutes(minutes)
        if (live.nativeDuration == target) return live
        def result = gateway.updateTaskDuration(live.id, (int) minutes, commandId)
        if (result == null || result.state == TodoistCommandState.REJECTED) {
            throw new IllegalStateException('Native-duration command rejected; reconciliation required')
        }
        // Ambiguous commands are never replayed: a fresh observation may prove this step instead.
        Task verified = readActive(live.id)
        if (verified.nativeDuration != target || verified.todoistDue.snapshotMap() != live.todoistDue.snapshotMap() ||
            !unchanged(live, verified)) {
            throw new IllegalStateException('Native-duration postconditions failed; reconciliation required')
        }
        verified
    }

    Task preflight(Task expected) {
        if (expected == null) throw new IllegalArgumentException('Verified task baseline required')
        Task live = readActive(expected.id)
        if (!unchanged(expected, live) || live.nativeDuration != expected.nativeDuration ||
            live.effectiveDuration != expected.effectiveDuration ||
            live.todoistDue?.snapshotMap() != expected.todoistDue?.snapshotMap() ||
            live.updatedAt != expected.updatedAt) {
            throw new IllegalStateException('Task changed since verified baseline; reconciliation required')
        }
        live
    }

    Task readActive(String id) {
        Map raw = gateway.fetchTask(id)
        if (raw == null || raw.checked == true || raw.checked == 1 || raw.is_completed == true ||
            raw.is_deleted == true || raw.is_deleted == 1 || raw.completed_at != null) {
            throw new IllegalStateException('Task unavailable or no longer active; reconcile lifecycle first')
        }
        Task task = Task.fromTodoistMap(raw, config.durationResolver, config.manualLabel, config.timezone)
        if (task.id != id) throw new IllegalStateException('Task read returned a different identity')
        task
    }

    private static boolean unchanged(Task before, Task after) {
        before.id == after.id && before.content == after.content && before.projectId == after.projectId &&
            before.deadline == after.deadline && before.deadlineDate == after.deadlineDate &&
            before.labels.toSet() == after.labels.toSet() && before.priority == after.priority &&
            before.description == after.description && before.completedCount == after.completedCount &&
            (before.todoistDue?.recurrenceFingerprintInput() ?: '') == (after.todoistDue?.recurrenceFingerprintInput() ?: '')
    }
}

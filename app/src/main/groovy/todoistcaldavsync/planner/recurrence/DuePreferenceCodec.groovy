package todoistcaldavsync.planner.recurrence

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import todoistcaldavsync.planner.domain.Task

import java.time.LocalDate
import java.time.ZoneId

/** Scheduling provenance is independent of recurring Deadline onboarding. */
final class DuePreferenceCodec {
    static final String WARNING = '**SmartPlanner date preference — do not edit**'
    static final String PREFIX = '\n\n---\n\n' + WARNING + '\n\n```json\n'
    static final String SUFFIX = '\n```'

    static Map read(String description) {
        def lifecycle = new LifecycleMarkerCodec().read(description)
        if (lifecycle.status in [MarkerStatus.UNSAFE, MarkerStatus.UNSUPPORTED]) {
            throw new IllegalStateException('unsafe lifecycle provenance; reconciliation required')
        }
        String text = lifecycle.humanPrefix ?: ''
        int index = text.indexOf(PREFIX)
        if (index < 0) {
            if (text.contains(WARNING)) throw new IllegalStateException('malformed date preference provenance')
            return null
        }
        if (!text.endsWith(SUFFIX) || text.indexOf(PREFIX, index + PREFIX.length()) >= 0) {
            throw new IllegalStateException('date preference must be one recognized suffix')
        }
        try {
            String json = text.substring(index + PREFIX.length(), text.length() - SUFFIX.length())
            Map value = new JsonSlurper().parseText(json) as Map
            if (value.schemaVersion != 1 || !value.taskId || !(value.completedCount instanceof Number) ||
                value.completedCount < 0 || value.completedCount != value.completedCount.longValue() ||
                !value.plannerDue || !value.preferredDate || !value.timezone ||
                JsonOutput.toJson(value) != json) throw new IllegalArgumentException('unsupported preference')
            LocalDate.parse(value.preferredDate.toString())
            ZoneId.of(value.timezone.toString())
            Collections.unmodifiableMap(value)
        } catch (Exception e) {
            throw new IllegalStateException('unsupported or damaged date preference; reconciliation required', e)
        }
    }

    static String merge(String description, Map intended) {
        read(description)
        def codec = new LifecycleMarkerCodec()
        def lifecycle = codec.read(description)
        String prefix = lifecycle.humanPrefix ?: ''
        int index = prefix.indexOf(PREFIX)
        if (index >= 0) prefix = prefix.substring(0, index)
        String merged = prefix + PREFIX + JsonOutput.toJson(intended) + SUFFIX
        if (lifecycle.status == MarkerStatus.VALID) merged = codec.merge(merged, lifecycle.marker)
        read(merged)
        merged
    }

    static String remove(String description) {
        read(description)
        def codec = new LifecycleMarkerCodec()
        def lifecycle = codec.read(description)
        String prefix = lifecycle.humanPrefix ?: ''
        int index = prefix.indexOf(PREFIX)
        if (index >= 0) prefix = prefix.substring(0, index)
        lifecycle.status == MarkerStatus.VALID ? codec.merge(prefix, lifecycle.marker) : prefix
    }

    static LocalDate preferredDate(Task task, ZoneId zone) {
        Map value = read(task.description)
        if (value != null && value.taskId != task.id) throw new IllegalStateException('preference task identity mismatch')
        if (value != null && value.completedCount > task.completedCount) throw new IllegalStateException('preference count regression')
        if (task.allDayDue) return task.todoistDue?.localDate(zone) ?: task.dueTime?.atZone(zone)?.toLocalDate()
        if (value == null || value.completedCount < task.completedCount) return null
        if (value.timezone != zone.id) throw new IllegalStateException('date preference timezone changed; reconciliation required')
        if (value.plannerDue != task.todoistDue?.date) {
            // Routed source reconciliation/journals gate mutation. A fresh ordinary native timed
            // placement is not an instruction to resurrect the old civil preference on replanning.
            if (task.todoistDue?.recurring != true) return null
            throw new IllegalStateException('date preference requires native-edit reconciliation')
        }
        LocalDate.parse(value.preferredDate.toString())
    }

    static Map conversion(Task task, ZoneId zone, String plannerDue) {
        LocalDate date = preferredDate(task, zone)
        if (date == null) return null
        [schemaVersion: 1, taskId: task.id, completedCount: task.completedCount,
            preferredDate: date.toString(), timezone: zone.id, plannerDue: plannerDue]
    }
}

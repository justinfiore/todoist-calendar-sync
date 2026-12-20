package todoistcaldavsync.planner.scheduling

import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/** Candidate-local hard placement bounds, never source due dates or Deadline edits. */
final class TaskTimeConstraints {
    final Map<String, Map> byTask
    final ZoneId zone

    TaskTimeConstraints(Map<String, Map> values, ZoneId zone) {
        this.zone = zone
        this.byTask = Collections.unmodifiableMap((values ?: [:]).collectEntries { id, bounds ->
            Map copy = new LinkedHashMap(bounds)
            copy.each { type, value -> validateValue(type.toString(), value.toString()) }
            if (copy.not_before && copy.not_after &&
                !Instant.parse(copy.not_after).isAfter(Instant.parse(copy.not_before)))
                throw new IllegalArgumentException('Temporary not-after must be later than not-before')
            [(id.toString()): Collections.unmodifiableMap(copy)]
        })
    }

    static void validateValue(String type, String value) {
        if (type in ['not_before', 'not_after']) {
            Instant.parse(value)
        } else if (type == 'daily_window') {
            if (!(value ==~ /\d{2}:\d{2}-\d{2}:\d{2}/))
                throw new IllegalArgumentException('Daily window must be HH:mm-HH:mm')
            LocalTime start = LocalTime.parse(value.substring(0, 5))
            LocalTime end = LocalTime.parse(value.substring(6))
            if (!end.isAfter(start)) throw new IllegalArgumentException('Daily window must end after it starts on the same day')
        } else throw new IllegalArgumentException('Unsupported temporary time constraint')
    }

    boolean allows(String taskId, Instant start, Instant end) {
        Map bounds = byTask[taskId]
        if (!bounds) return true
        if (bounds.not_before && start.isBefore(Instant.parse(bounds.not_before))) return false
        if (bounds.not_after && end.isAfter(Instant.parse(bounds.not_after))) return false
        if (bounds.daily_window) {
            String window = bounds.daily_window
            def day = start.atZone(zone).toLocalDate()
            Instant from = day.atTime(LocalTime.parse(window.substring(0, 5))).atZone(zone).toInstant()
            Instant until = day.atTime(LocalTime.parse(window.substring(6))).atZone(zone).toInstant()
            if (start.isBefore(from) || end.isAfter(until)) return false
        }
        true
    }

    /** Include constraint boundaries; checking only the free slot's start can miss a feasible interior. */
    List<Instant> starts(String taskId, Instant from, Instant until, Duration duration) {
        Map bounds = byTask[taskId]
        if (!bounds) return []
        List<Instant> result = []
        if (bounds.not_before) result << Instant.parse(bounds.not_before)
        if (bounds.not_after) result << Instant.parse(bounds.not_after).minus(duration)
        if (bounds.daily_window) {
            String window = bounds.daily_window
            def day = from.atZone(zone).toLocalDate()
            def last = until.atZone(zone).toLocalDate()
            while (!day.isAfter(last)) {
                result << day.atTime(LocalTime.parse(window.substring(0, 5))).atZone(zone).toInstant()
                day = day.plusDays(1)
            }
        }
        result
    }
}

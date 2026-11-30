package todoistcaldavsync.planner

import java.time.*
import java.time.temporal.TemporalAdjusters
import java.security.MessageDigest
import groovy.json.JsonOutput

/** Weekly civil trigger, deliberately independent of summary windows and elapsed horizons. */
final class CalendarPlanningSchedule {
    static Map canonical(Map run, String destination) {
        [name: run.name.toString(), horizon: run.horizon.toString(), destination: destination,
         calendar: [dayOfWeek: run.calendar.dayOfWeek.toString(),
                    localTime: run.calendar.localTime.toString(), timezone: run.calendar.timezone.toString()]]
    }

    static String revision(Map canonical) {
        List fields = [canonical.name, canonical.horizon, canonical.destination,
            canonical.calendar.dayOfWeek, canonical.calendar.localTime, canonical.calendar.timezone]
        MessageDigest.getInstance('SHA-256').digest(JsonOutput.toJson(fields).getBytes('UTF-8'))
            .encodeHex().toString()
    }

    static Map occurrence(Map calendar, LocalDate date) {
        ZoneId zone = ZoneId.of(calendar.timezone.toString())
        LocalTime time = LocalTime.parse(calendar.localTime.toString())
        LocalDateTime nominal = date.atTime(time)
        // ZoneRules gives the first valid civil time after a gap, including date-line gaps.
        def offsets = zone.rules.getValidOffsets(nominal)
        ZonedDateTime resolved = offsets.empty
            ? zone.rules.getTransition(nominal).dateTimeAfter.atZone(zone)
            : ZonedDateTime.ofLocal(nominal, zone, offsets[0])
        [label: nominal.toString(), instant: resolved.toInstant().toString(),
         local: resolved.toString(), offset: resolved.offset.toString()]
    }

    static Map newest(Map calendar, Instant now) {
        ZoneId zone = ZoneId.of(calendar.timezone.toString())
        DayOfWeek day = DayOfWeek.valueOf(calendar.dayOfWeek.toString())
        LocalDate date = now.atZone(zone).toLocalDate().with(TemporalAdjusters.previousOrSame(day))
        Map result = occurrence(calendar, date)
        if (Instant.parse(result.instant).isAfter(now)) result = occurrence(calendar, date.minusWeeks(1))
        result
    }

    static Map next(Map calendar, Instant now) {
        Map prior = newest(calendar, now)
        occurrence(calendar, LocalDateTime.parse(prior.label).toLocalDate().plusWeeks(1))
    }
}

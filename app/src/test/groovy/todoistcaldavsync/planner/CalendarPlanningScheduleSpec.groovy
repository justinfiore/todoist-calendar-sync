package todoistcaldavsync.planner

import spock.lang.Specification
import java.time.*

class CalendarPlanningScheduleSpec extends Specification {
    def 'weekly civil anchors cross DST independently of host timezone'() {
        given:
        TimeZone host = TimeZone.default
        TimeZone.default = TimeZone.getTimeZone('Asia/Tokyo')
        Map calendar = [dayOfWeek: 'SUNDAY', localTime: '05:00', timezone: 'America/New_York']

        expect:
        CalendarPlanningSchedule.occurrence(calendar, LocalDate.parse(date)).instant == instant
        Duration.between(Instant.parse(instant), Instant.parse(CalendarPlanningSchedule.next(calendar, Instant.parse(instant)).instant)).toHours() == hours

        cleanup:
        TimeZone.default = host

        where:
        date         | instant                | hours
        '2027-03-07' | '2027-03-07T10:00:00Z' | 167
        '2027-10-31' | '2027-10-31T09:00:00Z' | 169
    }

    def 'gap resolves to first valid time and fold retains nominal identity once'() {
        given:
        Map calendar = [dayOfWeek: 'SUNDAY', localTime: time, timezone: 'America/New_York']

        expect:
        CalendarPlanningSchedule.occurrence(calendar, LocalDate.parse(date)).instant == instant
        CalendarPlanningSchedule.occurrence(calendar, LocalDate.parse(date)).label == "${date}T${time}"
        CalendarPlanningSchedule.newest(calendar, Instant.parse(later)).label == "${date}T${time}"
        CalendarPlanningSchedule.next(calendar, Instant.parse(later)).label == "${nextDate}T${time}"

        where:
        date         | time    | instant                | later                  | nextDate
        '2027-03-14' | '02:30' | '2027-03-14T07:00:00Z' | '2027-03-14T07:30:00Z' | '2027-03-21'
        '2027-11-07' | '01:30' | '2027-11-07T05:30:00Z' | '2027-11-07T06:30:00Z' | '2027-11-14'
    }

    def 'arbitrary Wednesday schedule includes equality but not one nanosecond before it'() {
        given:
        Map calendar = [dayOfWeek: 'WEDNESDAY', localTime: '19:45', timezone: 'Asia/Kathmandu']
        Instant due = Instant.parse('2027-03-10T14:00:00Z')

        expect:
        CalendarPlanningSchedule.newest(calendar, due).label == '2027-03-10T19:45'
        CalendarPlanningSchedule.newest(calendar, due.minusNanos(1)).label == '2027-03-03T19:45'
        CalendarPlanningSchedule.next(calendar, due).instant == '2027-03-17T14:00:00Z'
    }
}

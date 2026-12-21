package todoistcaldavsync.planner.state

import spock.lang.Specification
import todoistcaldavsync.planner.CalendarPlanningSchedule
import java.nio.file.*
import java.time.*
import java.util.concurrent.TimeUnit

class CalendarRunJournalSpec extends Specification {
    @spock.lang.TempDir Path directory
    CalendarRunJournal journal
    Map run = [name: 'eight-day', horizon: Duration.ofDays(8), calendar:
        [dayOfWeek: DayOfWeek.SUNDAY, localTime: LocalTime.of(5, 0), timezone: ZoneId.of('America/New_York')]]

    void cleanup() { journal?.close() }
    String id(Map value = run) { CalendarPlanningSchedule.revision(CalendarPlanningSchedule.canonical(value, 'C123')) }

    def 'first activation catches newest without an age limit before and after Sunday morning'() {
        given:
        journal = new CalendarRunJournal(directory)
        Instant now = Instant.parse(start)

        when:
        journal.activate([run], 'C123', now)
        journal.admit([id()] as Set, now)

        then:
        journal.snapshot().revisions[id()].inFlight.occurrence.label == label
        journal.snapshot().revisions[id()].skippedCount == 0

        where:
        start                  | label
        '2027-03-07T09:00:00Z' | '2027-02-28T05:00'
        '2027-03-07T11:00:00Z' | '2027-03-07T05:00'
        '2027-03-07T10:00:00Z' | '2027-03-07T05:00'
        '2027-03-13T22:00:00Z' | '2027-03-07T05:00'
    }

    def 'reopen keeps in-flight work one newest successor and compact terminal watermark'() {
        given:
        Instant first = Instant.parse('2027-03-07T10:00:00Z')
        Instant later = Instant.parse('2027-03-29T12:00:00Z')
        journal = new CalendarRunJournal(directory)
        journal.activate([run], 'C123', first)
        journal.admit([id()] as Set, first)
        journal.close()
        journal = new CalendarRunJournal(directory)

        when:
        3.times { journal.admit([id()] as Set, later) }

        then:
        journal.snapshot().revisions[id()].inFlight.occurrence.label == '2027-03-07T05:00'
        journal.snapshot().revisions[id()].pending.label == '2027-03-28T05:00'

        when: 'published data compacts to a terminal watermark'
        journal.edit { state ->
            def revision = state.revisions[id()]
            revision.terminal = revision.inFlight.occurrence.label
            revision.inFlight = null
        }
        journal.admit([id()] as Set, later)

        then:
        journal.snapshot().revisions[id()].inFlight.occurrence.label == '2027-03-28T05:00'
        journal.snapshot().revisions[id()].skippedCount == 2
        journal.snapshot().revisions[id()].skippedRange == [from: '2027-03-14T05:00', to: '2027-03-21T05:00', count: 2]

        when:
        journal.edit { state ->
            state.revisions[id()].terminal = '2027-03-28T05:00'
            state.revisions[id()].inFlight = null
        }
        journal.close()
        journal = new CalendarRunJournal(directory)
        journal.admit([id()] as Set, later)
        journal.admit([id()] as Set, first) // backwards jump

        then:
        journal.snapshot().revisions[id()].inFlight == null
        journal.snapshot().revisions[id()].terminal == '2027-03-28T05:00'
    }

    def 'reorder retains identity while edits wait for unresolved old revisions even after removal'() {
        given:
        Instant now = Instant.parse('2027-03-07T10:00:00Z')
        Map other = run + [name: 'thirty-day', horizon: Duration.ofDays(30)]
        Map edited = run + edit
        journal = new CalendarRunJournal(directory)
        journal.activate([run, other], 'C123', now)
        journal.admit([id(), id(other)] as Set, now)

        when:
        journal.activate([other, run], 'C123', now.plusSeconds(1))
        journal.activate([edited, other], 'C123', now.plusSeconds(2))
        journal.admit([id(edited)] as Set, now.plusSeconds(2))

        then:
        journal.snapshot().revisions.size() == 3
        journal.snapshot().revisions[id()].activatedAt == now.toString()
        journal.snapshot().revisions[id()].inFlight != null
        journal.snapshot().revisions[id(edited)].inFlight == null
        journal.snapshot().revisions[id(edited)].pending.label == '2027-03-07T05:00'

        when:
        journal.edit { state ->
            state.revisions[id()].terminal = '2027-03-07T05:00'
            state.revisions[id()].inFlight = null
        }
        journal.admit([id(edited)] as Set, now.plusSeconds(3))

        then:
        journal.snapshot().revisions[id(edited)].inFlight.occurrence.label == '2027-03-07T05:00'
        journal.snapshot().revisions[id(other)].inFlight != null

        where:
        edit << [[horizon: Duration.ofDays(9)], [name: 'renamed-run']]
    }

    def 'restoring a historical revision still waits for unresolved renamed work'() {
        given:
        Instant first = Instant.parse('2027-03-07T10:00:00Z')
        Instant later = Instant.parse('2027-03-14T09:00:00Z')
        Map renamed = run + [name: 'renamed-run']
        journal = new CalendarRunJournal(directory)
        journal.activate([run], 'C123', first)
        journal.admit([id()] as Set, first)
        journal.edit { state ->
            state.revisions[id()].terminal = '2027-03-07T05:00'
            state.revisions[id()].inFlight = null
        }
        journal.activate([renamed], 'C123', first)
        journal.admit([id(renamed)] as Set, first)

        when:
        journal.activate([run], 'C123', later)
        journal.admit([id()] as Set, later)

        then:
        journal.snapshot().revisions[id()].terminal == '2027-03-07T05:00'
        journal.snapshot().revisions[id()].inFlight == null
        journal.snapshot().revisions[id()].pending.label == '2027-03-14T05:00'

        when:
        journal.edit { state ->
            state.revisions[id(renamed)].terminal = '2027-03-07T05:00'
            state.revisions[id(renamed)].inFlight = null
        }
        journal.admit([id()] as Set, later)

        then:
        journal.snapshot().revisions[id()].inFlight.occurrence.label == '2027-03-14T05:00'
    }

    def 'a second owner is refused and close releases ownership without deleting state'() {
        given:
        journal = new CalendarRunJournal(directory)

        when:
        new CalendarRunJournal(directory)

        then:
        thrown(IllegalStateException)

        when:
        journal.close()
        journal = new CalendarRunJournal(directory)

        then:
        journal.snapshot().schemaVersion == 1
    }

    def 'OS ownership is released when a separate JVM is forcibly killed'() {
        given:
        String cp = [CalendarRunJournal, groovy.ui.GroovyMain, groovy.json.JsonOutput,
                     org.slf4j.LoggerFactory, org.slf4j.reload4j.Reload4jLoggerFactory, org.apache.log4j.Logger].collect {
            Path.of(it.protectionDomain.codeSource.location.toURI()).toString()
        }.unique().join(File.pathSeparator)
        String source = '''
            def journal = new todoistcaldavsync.planner.state.CalendarRunJournal(java.nio.file.Path.of(args[0]))
            println 'OWNED'
            System.out.flush()
            Thread.sleep(300000)
        '''
        Process child = new ProcessBuilder(Path.of(System.getProperty('java.home'), 'bin', 'java').toString(),
            '-cp', cp, 'groovy.ui.GroovyMain', '-e', source, directory.toString()).redirectErrorStream(true).start()
        def output = child.inputStream.newReader()
        String line
        while ((line = output.readLine()) != null && line != 'OWNED') { }
        assert line == 'OWNED'

        when:
        new CalendarRunJournal(directory)

        then:
        thrown(IllegalStateException)

        when:
        child.destroyForcibly()
        assert child.waitFor(10, TimeUnit.SECONDS)
        journal = new CalendarRunJournal(directory)

        then:
        journal.snapshot().schemaVersion == 1

        cleanup:
        child?.destroyForcibly()
    }

    def 'corrupt or unsupported state fails closed and releases the failed owner'() {
        given:
        Files.writeString(directory.resolve('calendar-runs.json'), content)

        when:
        new CalendarRunJournal(directory)

        then:
        thrown(IllegalStateException)
        Files.readString(directory.resolve('calendar-runs.json')) == content

        when:
        Files.delete(directory.resolve('calendar-runs.json'))
        journal = new CalendarRunJournal(directory)

        then:
        journal.snapshot().schemaVersion == 1

        where:
        content << ['{', '{"schemaVersion":2,"revisions":{}}', '{"schemaVersion":1}']
    }
}

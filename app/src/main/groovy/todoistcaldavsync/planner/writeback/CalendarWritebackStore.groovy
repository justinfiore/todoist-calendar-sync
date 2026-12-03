package todoistcaldavsync.planner.writeback

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.nio.file.*
import java.time.Instant
import todoistcaldavsync.planner.domain.CalendarEvent
import todoistcaldavsync.planner.observability.RunDiagnostics

/** Separate from both Todoist cursors. Callers save a feed state only after classification. */
final class CalendarWritebackStore {
    static final String FILENAME = 'calendar-writeback.json'
    final Path path

    CalendarWritebackStore(Path directory) { path = directory.resolve(FILENAME) }

    Map load() {
        withStoreMonitor { Files.exists(path) ? new JsonSlurper().parse(path.toFile()) as Map : [calendars: [:], echoes: [:]] }
    }

    Map calendar(String name) { withStoreMonitor { new LinkedHashMap(load().calendars[name] ?: [:]) } }

    Map echo(String calendar, String uid) { withStoreMonitor { load().echoes[calendar + '\n' + uid] as Map ?: [:] } }

    void saveCalendar(String name, Map state) {
        withStoreMonitor {
            Map all = load()
            all.calendars[name] = state
            save(all)
        }
    }

    void recordWrite(CalendarEvent event, Instant at) {
        withStoreMonitor {
            Map all = load()
            all.echoes[event.calendarName + '\n' + event.uid] = [etag: event.etag,
                start: event.start?.toString(), end: event.end?.toString(), writtenAt: at.toString(), writeId: UUID.randomUUID().toString()]
            save(all)
        }
    }

    private <T> T withStoreMonitor(Closure<T> action) {
        RunDiagnostics.withMonitor('calendar_writeback_monitor', this, 'state_access', action)
    }

    private void save(Map all) {
        Files.createDirectories(path.parent)
        Path temporary = Files.createTempFile(path.parent, '.calendar-writeback-', '.tmp')
        try {
            Files.writeString(temporary, JsonOutput.prettyPrint(JsonOutput.toJson(all)))
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(temporary) }
    }
}

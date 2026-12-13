package todoistcaldavsync.planner.state

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import todoistcaldavsync.planner.CalendarPlanningSchedule
import todoistcaldavsync.planner.domain.Message
import todoistcaldavsync.planner.observability.RunDiagnostics
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.*
import java.time.*
import java.time.temporal.ChronoUnit

/** One OS owner for a persistent deliveries directory. Every edit is force+atomic-move. */
final class CalendarRunJournal implements AutoCloseable {
    private final Path directory
    private final FileChannel channel
    private final FileLock owner
    private final RunDiagnostics.LockObservation ownerObservation
    private Map root

    CalendarRunJournal(Path directory) {
        this.directory = directory
        Files.createDirectories(directory)
        Path ownerPath = directory.resolve('.daemon-owner.lock')
        channel = FileChannel.open(ownerPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        ownerObservation = RunDiagnostics.observeLock('calendar_journal_owner', ownerPath, 'file', 'try', 'journal_open')
        FileLock acquired
        try {
            try { acquired = channel.tryLock() }
            catch (java.nio.channels.OverlappingFileLockException busy) { ownerObservation.rejected(); throw busy }
            catch (Exception failure) { ownerObservation.failed(failure); throw failure }
            if (acquired == null) {
                ownerObservation.rejected()
                throw new IllegalStateException('Another daemon owns the deliveries state directory')
            }
            ownerObservation.acquired()
        } catch (Exception e) {
            channel.close()
            throw new IllegalStateException('Cannot acquire exclusive daemon deliveries state ownership', e)
        }
        owner = acquired
        try {
            root = Files.exists(path()) ? new JsonSlurper().parseText(Files.readString(path())) as Map
                : [schemaVersion: 1, revisions: [:]]
            validate(root)
            edit { } // Verify writable persistence before recovery, connectivity probes or sends.
        } catch (Throwable failure) {
            close()
            throw new IllegalStateException('Cannot safely open calendar-run journal; preserve state and repair it before restart', failure)
        }
    }

    private Path path() { directory.resolve('calendar-runs.json') }

    Map snapshot() { RunDiagnostics.withMonitor('calendar_journal_monitor', this, 'snapshot') { copy(root) } }

    void edit(Closure change) {
        RunDiagnostics.withMonitor('calendar_journal_monitor', this, 'edit') { editUnderMonitor(change) }
    }

    private void editUnderMonitor(Closure change) {
        if (!owner.valid) throw new IllegalStateException('Daemon state ownership is closed')
        Map next = copy(root)
        change.call(next)
        validate(next)
        Path temp = Files.createTempFile(directory, '.calendar-runs-', '.tmp')
        try {
            Files.writeString(temp, JsonOutput.prettyPrint(JsonOutput.toJson(next)))
            try (FileChannel data = FileChannel.open(temp, StandardOpenOption.WRITE)) { data.force(true) }
            Files.move(temp, path(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            root = next
        } finally { Files.deleteIfExists(temp) }
    }

    void activate(List<Map> runs, String destination, Instant now) {
        edit { state ->
            Map configured = runs.findAll { it.calendar }.collectEntries { run ->
                Map value = CalendarPlanningSchedule.canonical(run, destination)
                [(CalendarPlanningSchedule.revision(value)): value]
            }
            List removedWork = state.revisions.findAll { id, revision ->
                !configured.containsKey(id) && revision.inFlight != null
            }.keySet().toList()
            configured.each { id, canonical ->
                if (!state.revisions.containsKey(id)) {
                    state.revisions[id] = [config: canonical, activatedAt: now.toString(),
                        terminal: null, skippedCount: 0, inFlight: null, pending: null,
                        predecessors: removedWork]
                } else {
                    state.revisions[id].predecessors = ((state.revisions[id].predecessors ?: []) + removedWork).unique()
                }
            }
        }
    }

    /** Admit newest only. Existing work survives edits/removals and blocks same-name successors. */
    void admit(Set<String> activeRevisions, Instant now) {
        edit { state ->
            activeRevisions.each { id ->
                Map revision = state.revisions[id] as Map
                Map newest = CalendarPlanningSchedule.newest(revision.config.calendar as Map, now)
                String watermark = revision.inFlight?.occurrence?.label ?: revision.terminal
                if (watermark != null && newest.label.toString() <= watermark) return
                revision.pending = newest
                boolean unresolved = state.revisions.any { otherId, other ->
                    (other.config.name == revision.config.name || otherId in revision.predecessors) && other.inFlight != null
                }
                if (unresolved) return
                if (revision.terminal) {
                    LocalDateTime prior = LocalDateTime.parse(revision.terminal.toString())
                    LocalDateTime latest = LocalDateTime.parse(newest.label.toString())
                    long skipped = ChronoUnit.WEEKS.between(prior, latest) - 1
                    if (skipped > 0) {
                        revision.skippedCount = (revision.skippedCount as long) + skipped
                        revision.skippedRange = [from: prior.plusWeeks(1).toString(), to: latest.minusWeeks(1).toString(), count: skipped]
                    }
                }
                revision.inFlight = [occurrence: newest, state: 'ADMITTED', attempt: 0,
                    deliveryKey: "calendar:${id}:${newest.label}"]
                revision.pending = null
            }
        }
    }

    private static void validate(Map state) {
        if (state.schemaVersion != 1 || !(state.revisions instanceof Map)) {
            throw new IllegalStateException('Unsupported or malformed calendar-run journal')
        }
        state.revisions.each { id, revision ->
            if (!(revision instanceof Map) || !(revision.config instanceof Map) ||
                CalendarPlanningSchedule.revision(revision.config as Map) != id ||
                !(revision.skippedCount instanceof Number) || revision.skippedCount < 0 || !revision.activatedAt) {
                throw new IllegalStateException('Malformed calendar schedule revision')
            }
            Instant.parse(revision.activatedAt.toString())
            Duration.parse(revision.config.horizon.toString())
            DayOfWeek.valueOf(revision.config.calendar.dayOfWeek.toString())
            LocalTime.parse(revision.config.calendar.localTime.toString())
            ZoneId.of(revision.config.calendar.timezone.toString())
            if (revision.terminal) LocalDateTime.parse(revision.terminal.toString())
            if (revision.inFlight != null) {
                Map work = revision.inFlight as Map
                LocalDateTime.parse(work.occurrence.label.toString())
                Instant.parse(work.occurrence.instant.toString())
                if (work.deliveryKey != "calendar:${id}:${work.occurrence.label}" ||
                    !(work.state in ['ADMITTED', 'PREPARING', 'PREPARED', 'PUBLISHING', 'RETRYING']) ||
                    !(work.attempt instanceof Number)) throw new IllegalStateException('Malformed calendar occurrence')
                if (!(work.state in ['ADMITTED', 'PREPARING']) && (!(work.message instanceof Map) || !(work.conversation instanceof Map))) {
                    throw new IllegalStateException('Prepared calendar occurrence has no bound publication')
                }
                if (work.message) {
                    Message message = Message.fromMap(work.message as Map)
                    Map conversation = work.conversation as Map
                    if (message.payloadHash() != work.payloadHash || message.idempotencyKey != work.deliveryKey ||
                        message.destination != revision.config.destination || conversation.runName != revision.config.name ||
                        conversation.planId != message.planId || conversation.planVersion != message.planVersion ||
                        conversation.planHash != message.planHash || conversation.proposalId != message.proposalId) {
                        throw new IllegalStateException('Prepared calendar publication binding changed')
                    }
                }
            }
        }
    }

    private static Map copy(Map value) { new JsonSlurper().parseText(JsonOutput.toJson(value)) as Map }

    @Override void close() {
        RunDiagnostics.withMonitor('calendar_journal_monitor', this, 'close') {
            try {
                if (this.@owner?.valid) {
                    try { this.@owner.release() }
                    catch (Throwable failure) { ownerObservation.releaseFailed(); throw failure }
                    ownerObservation.released()
                }
            } finally {
                try { channel.close() }
                finally { if (!this.@owner?.valid) ownerObservation.retireUncertainRelease() }
            }
        }
    }
}

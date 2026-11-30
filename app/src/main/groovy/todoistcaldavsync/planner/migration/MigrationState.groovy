package todoistcaldavsync.planner.migration

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

/** Private, atomic handoff evidence. Absence preserves installations not using migration. */
final class MigrationState {
    final Path directory
    MigrationState(Path applicationDirectory, String name = 'migration') { directory = applicationDirectory.resolve(name) }

    Map read() {
        Path file = directory.resolve('state.json')
        if (!Files.exists(file)) {
            if (Files.exists(directory)) throw new IllegalStateException('migration directory lacks its state; retain exports and reconcile before writes')
            return null
        }
        Map state = readJson(file)
        Map content = new LinkedHashMap(state)
        content.remove('checksum')
        if (state.version != 1 || !(state.stage in ['INVENTORIED', 'DELETION_APPROVED', 'LEGACY_DELETED',
            'RECONSTRUCTING', 'VERIFIED', 'PLANNING_RELEASED', 'ROLLING_BACK', 'ROLLED_BACK']) ||
            state.checksum != hash(content) ||
            !(state.manifest instanceof Map) || state.manifestHash != hash(state.manifest) ||
            !(state.deletions instanceof Map) || !(state.created instanceof Map)) {
            throw new IllegalStateException('corrupt migration evidence; restore/reconcile, never reset')
        }
        Path journalPath = directory.resolve('deletions.json')
        if (Files.exists(journalPath, LinkOption.NOFOLLOW_LINKS)) {
            Map journal = readJson(journalPath)
            Set validKeys = state.manifest.candidates.collect { it.resource.destination + ':' + it.resource.id } as Set
            if (journal.manifestHash != state.manifestHash || !(journal.deletions instanceof Map) ||
                !journal.deletions.keySet().every { validKeys.contains(it) } ||
                !journal.deletions.values().every { it in ['unknown', 'absent'] } ||
                !state.deletions.every { key, value -> journal.deletions.containsKey(key) &&
                    (value != 'absent' || journal.deletions[key] == 'absent') }) {
                throw new IllegalStateException('invalid deletion journal; retain and reconcile evidence')
            }
            state.deletions = journal.deletions
        }
        state
    }

    void recordDeletion(Map current, String identity, String outcome) {
        if (!identity || !(outcome in ['unknown', 'absent'])) throw new IllegalArgumentException('invalid deletion outcome')
        Map next = new LinkedHashMap(current.deletions as Map)
        next[identity] = outcome
        writeJson(directory.resolve('deletions.json'), [manifestHash: current.manifestHash, deletions: next])
        current.deletions = next
    }

    void save(Map state) {
        Map content = new LinkedHashMap(state)
        content.remove('checksum')
        writeJson(directory.resolve('state.json'), content + [checksum: hash(content)])
    }

    void requireAuthority(String authority) {
        if (directory.fileName.toString() == 'migration') {
            new MigrationState(directory.parent, 'date-marker-upgrade').requireAuthority(authority)
        }
        Map state = read()
        if (state == null) return
        if (state.stage == 'PLANNING_RELEASED' ||
            (authority == 'sync' && state.stage == 'VERIFIED' && state.syncReleased == true)) return
        throw new IllegalStateException("migration ${state.stage} holds ${authority}; explicit verified release required")
    }

    static Map readJson(Path path) {
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path)) throw new IllegalStateException('regular evidence file required')
        def value = new JsonSlurper().parseText(Files.readString(path))
        if (!(value instanceof Map)) throw new IllegalStateException('object evidence required')
        value as Map
    }

    static void writeJson(Path file, Map value) {
        Files.createDirectories(file.parent)
        Files.setPosixFilePermissions(file.parent, PosixFilePermissions.fromString('rwx------'))
        Path temporary = Files.createTempFile(file.parent, '.migration-', '.json')
        try {
            Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString('rw-------'))
            Files.writeString(temporary, JsonOutput.prettyPrint(JsonOutput.toJson(value)))
            try { Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            catch (AtomicMoveNotSupportedException ignored) { Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING) }
        } finally { Files.deleteIfExists(temporary) }
    }

    static String hash(Object value) {
        MessageDigest.getInstance('SHA-256').digest(JsonOutput.toJson(canonical(value)).getBytes('UTF-8')).encodeHex().toString()
    }

    private static Object canonical(Object value) {
        if (value instanceof Map) return new TreeMap((value as Map).collectEntries { k, v -> [(k.toString()): canonical(v)] })
        if (value instanceof Collection) return value.collect { canonical(it) }
        value
    }
}

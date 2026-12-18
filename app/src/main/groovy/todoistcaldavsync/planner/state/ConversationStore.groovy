package todoistcaldavsync.planner.state

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import todoistcaldavsync.planner.observability.RunDiagnostics

import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** Restart-safe Slack conversation correlation and inbound event deduplication. */
final class ConversationStore {
    static final int SCHEMA_VERSION = 1
    private static final ConcurrentHashMap<String, Object> PROCESS_LOCKS = new ConcurrentHashMap<>()
    private final Path directory
    private final String eventOwnerId
    private final Closure beforeWrite

    ConversationStore(Path directory, Closure beforeWrite = null, String eventOwnerId = UUID.randomUUID().toString()) {
        if (directory == null) throw new IllegalArgumentException('conversation directory is required')
        this.directory = directory.toAbsolutePath().normalize()
        this.beforeWrite = beforeWrite
        this.eventOwnerId = eventOwnerId
    }

    ConversationRecord save(ConversationRecord record) {
        if (record == null) throw new IllegalArgumentException('conversation is required')
        withLock {
            Map root = loadUnlocked()
            Map conversations = root.conversations instanceof Map ? new LinkedHashMap(root.conversations as Map) : [:]
            conversations[key(record.channelId, record.threadTs)] = record.toMap()
            root.conversations = conversations
            // Activation and publication binding commit together. Prepared/uncertain sends are never browsable.
            (root.reviews ?: [:]).values().findAll { it.message.planId == record.planId &&
                it.message.planHash == record.planHash && it.message.proposalId == record.proposalId }.each {
                it.channelId = record.channelId
                it.threadTs = record.threadTs
                it.activated = true
            }
            writeUnlocked(root)
            record
        }
    }

    /** Immutable publication evidence. The random reference conveys identity, never write authority. */
    Map retainReview(Map message, String previousProposalId = null) {
        withLock {
            Map root = loadUnlocked()
            if (!(root.reviews instanceof Map)) root.reviews = [:]
            Map existing = root.reviews.values().find { it.message.idempotencyKey == message.idempotencyKey } as Map
            if (existing) {
                if (existing.message.planHash != message.planHash) throw new IllegalStateException('review publication identity changed')
                return existing
            }
            String reference = UUID.randomUUID().toString()
            Map retained = [reference: reference, message: message, previousProposalId: previousProposalId,
                channelId: message.destination, threadTs: message.metadata?.threadTs, activated: false]
            root.reviews[reference] = retained
            writeUnlocked(root)
            retained
        }
    }

    Map review(String reference) {
        withLock { loadUnlocked().reviews?.get(reference) as Map }
    }

    Map reviewPredecessor(Map review) {
        withLock {
            (loadUnlocked().reviews ?: [:]).values().find { it.activated &&
                it.channelId == review.channelId && it.threadTs == review.threadTs &&
                it.message.proposalId == review.previousProposalId } as Map
        }
    }

    Map reviewWork(String eventId, Map changes = null) {
        withLock {
            Map root = loadUnlocked()
            if (!(root.reviewWork instanceof Map)) root.reviewWork = [:]
            Map existing = root.reviewWork[eventId] instanceof Map ? root.reviewWork[eventId] as Map : [:]
            if (changes != null) {
                existing = new LinkedHashMap(existing) + changes
                root.reviewWork[eventId] = existing
                writeUnlocked(root)
            }
            existing
        }
    }

    void reserveRevision(ConversationRecord prior, ConversationRecord next, Map message, String eventId) {
        withLock {
            Map root = loadUnlocked()
            String k = key(prior.channelId, prior.threadTs)
            Map current = root.conversations[k] as Map
            if (current?.status != 'ACTIVE' || current.planHash != prior.planHash ||
                current.proposalId != prior.proposalId || current.pendingConfirmation != prior.pendingConfirmation)
                throw new IllegalStateException('predecessor changed before publication; successor discarded')
            if (!(root.reviewWork instanceof Map)) root.reviewWork = [:]
            root.reviewWork[eventId] = [state: 'PREPARED', prior: prior.toMap(), next: next.toMap(), message: message]
            root.conversations[k] = prior.withStatus('PUBLISHING_REVISION').toMap()
            writeUnlocked(root)
            null
        }
    }

    Map reviewByCandidate(String channel, String thread, String proposal, String hashPrefix) {
        if (!hashPrefix || hashPrefix.length() < 12) return null
        withLock {
            (loadUnlocked().reviews ?: [:]).values().find { it.activated && it.channelId == channel &&
                it.threadTs == thread && it.message.proposalId == proposal &&
                it.message.planHash?.startsWith(hashPrefix) } as Map
        }
    }

    ConversationRecord find(String channelId, String threadTs) {
        if (!channelId || !threadTs) return null
        withLock {
            def raw = loadUnlocked().conversations?.get(key(channelId, threadTs))
            raw instanceof Map ? ConversationRecord.fromMap(raw as Map) : null
        }
    }

    boolean claimEvent(String eventId, String channelId, String messageTs, Instant at = Instant.now(),
                       Map payload = [:]) {
        String id = eventId ?: (channelId && messageTs ? "${channelId}:${messageTs}" : null)
        if (!id) return false
        withLock {
            Map root = loadUnlocked()
            Map events = root.events instanceof Map ? new LinkedHashMap(root.events as Map) : [:]
            Map existing = events[id] instanceof Map ? events[id] as Map : null
            String status = existing?.status?.toString() ?: (existing == null ? null : 'COMPLETED')
            if (status == 'COMPLETED' || (status == 'PROCESSING' && existing.ownerId == eventOwnerId)) return false
            // A PROCESSING event owned by another store instance is an interrupted
            // prior-daemon claim and is intentionally reclaimable after restart.
            Map retainedPayload = payload ? new LinkedHashMap(payload) :
                (existing?.payload instanceof Map ? new LinkedHashMap(existing.payload as Map) : [:])
            events[id] = [status: 'PROCESSING', ownerId: eventOwnerId,
                claimedAt: (at ?: Instant.now()).toString(), channelId: channelId, messageTs: messageTs,
                payload: retainedPayload]
            // Never discard an event that still carries recoverable work.
            while (events.size() > 10_000) {
                def completedId = events.find { key, value -> value instanceof Map && value.status == 'COMPLETED' }?.key
                if (completedId == null) break
                events.remove(completedId)
            }
            root.events = events
            writeUnlocked(root)
            true
        }
    }

    void completeEvent(String eventId, Instant at = Instant.now()) {
        updateClaim(eventId, true, at)
    }

    void releaseEvent(String eventId, Long retryGeneration = null, String waitingRun = null) {
        updateClaim(eventId, false, null, retryGeneration, waitingRun)
    }

    private void updateClaim(String eventId, boolean completed, Instant at, Long retryGeneration = null, String waitingRun = null) {
        if (!eventId) return
        withLock {
            Map root = loadUnlocked()
            Map events = root.events instanceof Map ? new LinkedHashMap(root.events as Map) : [:]
            Map existing = events[eventId] instanceof Map ? events[eventId] as Map : null
            if (existing?.status == 'PROCESSING' && existing.ownerId == eventOwnerId) {
                if (completed) {
                    Map terminal = new LinkedHashMap(existing)
                    terminal.remove('payload')
                    terminal.remove('ownerId')
                    events[eventId] = terminal + [status: 'COMPLETED', completedAt: (at ?: Instant.now()).toString()]
                } else {
                    Map pending = new LinkedHashMap(existing)
                    pending.remove('ownerId')
                    if (retryGeneration != null) pending.putAll([retryOwner: eventOwnerId, retryGeneration: retryGeneration])
                    if (waitingRun != null) pending.waitingRun = waitingRun
                    events[eventId] = pending + [status: 'PENDING', failedAt: Instant.now().toString()]
                }
                root.events = events
                writeUnlocked(root)
            }
            null
        }
    }

    List<Map> recoverableEventPayloads(int limit = Integer.MAX_VALUE, Long generation = null,
                                       Set<String> waitingRuns = Collections.emptySet(), Closure eligible = null) {
        withLock {
            Map root = loadUnlocked()
            Map events = root.events instanceof Map ? root.events as Map : [:]
            List<Map> payloads = []
            for (def value : events.values()) {
                if (payloads.size() >= limit) break
                if (value instanceof Map && value.payload instanceof Map &&
                    (generation == null || value.retryOwner != eventOwnerId || value.retryGeneration != generation) &&
                    !waitingRuns.contains(value.waitingRun) &&
                    (value.status == 'PENDING' || (value.status == 'PROCESSING' && value.ownerId != eventOwnerId)) &&
                    (eligible == null || eligible.call(value.payload))) {
                    payloads.add(new LinkedHashMap(value.payload as Map))
                }
            }
            payloads
        }
    }

    List<ConversationRecord> list() {
        withLock {
            Map values = loadUnlocked().conversations instanceof Map ? loadUnlocked().conversations as Map : [:]
            values.values().findAll { it instanceof Map }.collect { ConversationRecord.fromMap(it as Map) }
        }
    }

    private static String key(String channelId, String threadTs) { "${channelId}|${threadTs}" }
    private Path statePath() { directory.resolve('conversations.json') }
    private Path lockPath() { directory.resolve('.conversations.lock') }

    private Map loadUnlocked() {
        Path p = statePath()
        if (!Files.exists(p)) return [schemaVersion: SCHEMA_VERSION, conversations: [:], events: [:]]
        try {
            def parsed = new JsonSlurper().parseText(Files.readString(p, StandardCharsets.UTF_8))
            if (!(parsed instanceof Map)) throw new IllegalArgumentException('root must be an object')
            Map root = parsed as Map
            if (!(root.conversations instanceof Map)) root.conversations = [:]
            if (!(root.events instanceof Map)) root.events = [:]
            return root
        } catch (Exception e) {
            throw new PlanStoreException("Malformed conversation state: ${e.message}", p.toString(), 'parse', e)
        }
    }

    private void writeUnlocked(Map root) {
        Files.createDirectories(directory)
        root.schemaVersion = SCHEMA_VERSION
        Path temp = Files.createTempFile(directory, '.conversations.', '.tmp')
        try {
            Files.writeString(temp, JsonOutput.prettyPrint(JsonOutput.toJson(root)), StandardCharsets.UTF_8,
                StandardOpenOption.TRUNCATE_EXISTING)
            try (def ch = Files.newByteChannel(temp, StandardOpenOption.WRITE)) { ch.force(true) }
            beforeWrite?.call(root)
            try { Files.move(temp, statePath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                Files.move(temp, statePath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            try { Files.deleteIfExists(temp) } catch (Exception ignored) {}
        }
    }

    private <T> T withLock(Closure<T> action) {
        Files.createDirectories(directory)
        String k = lockPath().toString()
        Object monitor = PROCESS_LOCKS.computeIfAbsent(k) { new Object() }
        RunDiagnostics.withMonitor('conversation_monitor', monitor, 'state_access') {
            try (FileChannel channel = FileChannel.open(lockPath(), StandardOpenOption.CREATE,
                StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                return RunDiagnostics.withFileLock('conversation_file', lockPath(), channel, action)
            }
        }
    }
}

final class ConversationRecord {
    final String channelId
    final String threadTs
    final String runName
    final String planId
    final int planVersion
    final String planHash
    final String proposalId
    final int iteration
    final String previousPlanId
    final String previousProposalId
    final Instant createdAt
    final Instant updatedAt
    final String status
    final Map overrides
    final Map pendingConfirmation
    final Map resolvedAiConfirmation

    ConversationRecord(Map values) {
        this.channelId = values.channelId?.toString()
        this.threadTs = values.threadTs?.toString()
        this.runName = values.runName?.toString()
        this.planId = values.planId?.toString()
        this.planVersion = values.planVersion as int
        this.planHash = values.planHash?.toString()
        this.proposalId = values.proposalId?.toString()
        this.iteration = values.iteration == null ? 1 : values.iteration as int
        this.previousPlanId = values.previousPlanId?.toString()
        this.previousProposalId = values.previousProposalId?.toString()
        this.createdAt = values.createdAt instanceof Instant ? values.createdAt as Instant : Instant.parse(values.createdAt.toString())
        this.updatedAt = values.updatedAt instanceof Instant ? values.updatedAt as Instant : Instant.parse(values.updatedAt.toString())
        this.status = values.status?.toString() ?: 'ACTIVE'
        this.overrides = Collections.unmodifiableMap(new LinkedHashMap(values.overrides instanceof Map ? values.overrides as Map : [:]))
        this.pendingConfirmation = Collections.unmodifiableMap(new LinkedHashMap(
            values.pendingConfirmation instanceof Map ? values.pendingConfirmation as Map : [:]))
        this.resolvedAiConfirmation = Collections.unmodifiableMap(new LinkedHashMap(
            values.resolvedAiConfirmation instanceof Map ? values.resolvedAiConfirmation as Map : [:]))
        if (!channelId || !threadTs || !runName || !planId || planVersion < 1 || !planHash || !proposalId) {
            throw new IllegalArgumentException('conversation requires channel/thread/run and exact plan/proposal identity')
        }
    }

    ConversationRecord next(Map values) {
        new ConversationRecord([
            channelId: channelId, threadTs: threadTs, runName: runName,
            planId: values.planId, planVersion: values.planVersion, planHash: values.planHash,
            proposalId: values.proposalId, iteration: iteration + 1,
            previousPlanId: planId, previousProposalId: proposalId,
            createdAt: createdAt, updatedAt: values.updatedAt ?: Instant.now(),
            status: values.status ?: 'ACTIVE', overrides: values.overrides ?: [:], pendingConfirmation: [:],
            resolvedAiConfirmation: pendingConfirmation.successorPlanId == values.planId
                ? pendingConfirmation : [:]
        ])
    }

    ConversationRecord withStatus(String value, Instant at = Instant.now()) {
        new ConversationRecord(toMap() + [status: value, updatedAt: (at ?: Instant.now()).toString()])
    }

    ConversationRecord withPendingConfirmation(Map value, Instant at = Instant.now()) {
        new ConversationRecord(toMap() + [pendingConfirmation: value ?: [:], updatedAt: (at ?: Instant.now()).toString()])
    }

    Map toMap() {
        [channelId: channelId, threadTs: threadTs, runName: runName,
         planId: planId, planVersion: planVersion, planHash: planHash, proposalId: proposalId,
         iteration: iteration, previousPlanId: previousPlanId, previousProposalId: previousProposalId,
         createdAt: createdAt.toString(), updatedAt: updatedAt.toString(), status: status,
         overrides: overrides, pendingConfirmation: pendingConfirmation, resolvedAiConfirmation: resolvedAiConfirmation]
    }

    static ConversationRecord fromMap(Map map) { new ConversationRecord(map) }
}

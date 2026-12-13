package todoistcaldavsync.planner.observability

import groovy.json.JsonOutput

import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Consumer
import java.util.function.LongSupplier
import java.util.function.Supplier
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Bounded, privacy-safe SmartPlanner run diagnostics.
 *
 * <p>Counts are application HTTP dispatches observed at the gateway send seam, not
 * provider quota units, socket transmissions, or confirmed server receipt. Wall
 * elapsed time includes network and lock waits and is not CPU time. Nested and
 * overlapping spans are not additive elapsed totals: phase elapsed is inclusive
 * wall time, and {@code request_time_sum_ms} is a labeled sum of request durations.
 *
 * <p>Comparisons require matching schema, build, run kind, horizon, outcome and
 * enabled-stage coverage. Elapsed-per-item and elapsed-per-request values name
 * their denominator and are undefined when that denominator is zero or unknown.
 * A single fast fixture is not an optimization claim.
 */
final class RunDiagnostics {
    static final int SCHEMA_VERSION = 1
    static final String TIMING_SCHEMA_VERSION = '1'
    static final long HEARTBEAT_INTERVAL_MS = 10_000L
    static final int MAX_RETAINED_SUMMARIES = 32
    static final List<String> PROVIDERS = ['google_calendar', 'todoist'].asImmutable()

    static final Set<String> RUN_KINDS = [
        'proposal', 'sync', 'lifecycle', 'apply', 'feedback', 'capacity',
        'connectivity', 'migration', 'backup', 'qa_provisioning', 'unscoped'
    ] as Set
    static final Set<String> PHASES = [
        'pre_plan_reconciliation', 'todoist_input_read', 'calendar_input_read',
        'projection_exact_reads', 'projection_identity_census', 'projection_verification', 'availability_weather',
        'plan_build', 'plan_persist', 'render', 'publish', 'publication_finalize',
        'sync_read', 'sync_reconcile', 'sync_write', 'items_poll', 'maintenance',
        'queue_wait', 'lock_wait', 'application_retry_wait', 'slack_delivery'
    ] as Set
    static final Set<String> OPERATIONS = [
        'events_range_list', 'events_changes_list', 'identity_icaluid_list',
        'identity_planneruid_list', 'proposal_identity_census', 'event_get', 'event_create', 'event_update',
        'event_delete', 'event_import', 'calendar_list', 'calendar_create',
        'tasks_list', 'projects_list', 'task_get', 'account_get', 'items_sync',
        'task_due_update', 'item_update'
    ] as Set
    static final Set<String> EVENTS = [
        'run_start', 'phase_start', 'progress', 'phase_end', 'retry', 'retry_recovery',
        'attempt_summary', 'work_summary', 'request_start', 'request_end',
        'lock_wait_start', 'lock_acquired', 'lock_rejected', 'lock_wait_end', 'lock_released', 'lock_release_failed'
    ] as Set
    static final String LOCK_SCHEMA_VERSION = '1'
    static final Set<String> TRIGGERS = [
        'scheduled', 'calendar', 'manual', 'startup', 'retry', 'items_poll',
        'operator', 'unknown'
    ] as Set
    static final Set<String> PAGE_KINDS = ['initial', 'continuation', 'none'] as Set
    static final Set<String> ATTEMPT_KINDS = ['initial', 'retry'] as Set
    static final Set<String> RETRY_OWNERS = ['http', 'application', 'reconciliation'] as Set
    static final Set<String> HINT_STATES = [
        'delta', 'http_date', 'past', 'clamped', 'overflow', 'malformed', 'absent', 'unavailable'
    ] as Set
    static final Set<String> COVERAGE = ['measured', 'unknown', 'partial', 'skipped', 'incomplete'] as Set
    static final Set<String> FAILURE_CLASSES = [
        'rate_limit', 'http_status', 'timeout', 'transport', 'interrupted',
        'response_processing', 'authentication', 'authorization', 'pre_dispatch',
        'rejected_command', 'ambiguous_command', 'content', 'unknown'
    ] as Set
    static final Set<String> RATE_LIMIT_REASONS = [
        'http_429', 'rateLimitExceeded', 'userRateLimitExceeded'
    ] as Set
    static final Set<String> LOCK_KINDS = ['daemon_monitor', 'state_monitor', 'file_lock'] as Set
    static final Set<String> COMMAND_OUTCOMES = ['committed', 'rejected', 'ambiguous'] as Set

    private static final Logger LOG = Logger.getLogger(RunDiagnostics.name)
    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>()
    private static final RunDiagnostics SHARED = new RunDiagnostics()

    private final Supplier<Instant> clock
    private final LongSupplier nanoClock
    private final boolean virtualClock
    private final Object optionsClock
    private final String buildRevision
    private final boolean debugDispatches
    private final ScheduledExecutorService timer
    private final boolean ownsTimer
    private final Consumer<Map> sink
    private final ArrayBlockingQueue<Map> diagnosticQueue = new ArrayBlockingQueue<>(256)
    private final AtomicInteger diagnosticDrops = new AtomicInteger()
    private final AtomicInteger lockDrops = new AtomicInteger()
    private final AtomicInteger lockOverflow = new AtomicInteger()
    private final AtomicInteger lockReleaseFailures = new AtomicInteger()
    private final AtomicInteger sinkFailures = new AtomicInteger()
    private final AtomicInteger lockSlots = new AtomicInteger()
    private final AtomicBoolean lockOutput = new AtomicBoolean(Boolean.getBoolean('smartplanner.diagnostics.locks'))
    private final ConcurrentHashMap<String, LockObservation> liveLocks = new ConcurrentHashMap<>()
    private static final AtomicLong LOCK_SEQUENCE = new AtomicLong()
    private final AtomicBoolean sinkFailed = new AtomicBoolean(false)
    private final boolean continueAfterSinkFailure
    private final ConcurrentHashMap<String, Scope> active = new ConcurrentHashMap<>()
    private final ConcurrentHashMap<String, Map> retained = new ConcurrentHashMap<>()
    private final AtomicInteger retainedOrder = new AtomicInteger()

    RunDiagnostics() {
        this([:])
    }

    RunDiagnostics(Map options) {
        this.clock = options.clock instanceof Supplier ? options.clock as Supplier<Instant> : { Instant.now() }
        this.optionsClock = options.nanoClock
        Object suppliedClock = options.nanoClock
        if (suppliedClock instanceof AtomicLong) {
            AtomicLong ticks = suppliedClock as AtomicLong
            this.nanoClock = { ticks.get() } as LongSupplier
            this.virtualClock = true
        } else if (suppliedClock instanceof LongSupplier) {
            this.nanoClock = suppliedClock as LongSupplier
            this.virtualClock = true
        } else {
            this.nanoClock = { System.nanoTime() } as LongSupplier
            this.virtualClock = false
        }
        this.buildRevision = (options.buildRevision ?: System.getProperty('smartplanner.build', 'unknown')).toString()
        this.debugDispatches = options.debugDispatches == true ||
            Boolean.parseBoolean(System.getProperty('smartplanner.diagnostics.debug', 'false'))
        if (options.timer instanceof ScheduledExecutorService) {
            this.timer = options.timer as ScheduledExecutorService
            this.ownsTimer = false
        } else if (options.timer == false) {
            this.timer = null
            this.ownsTimer = false
        } else {
            this.timer = Executors.newSingleThreadScheduledExecutor(daemonFactory('smartplanner-diagnostics'))
            this.ownsTimer = true
        }
        this.sink = options.sink instanceof Consumer ? options.sink as Consumer<Map> : null
        if (this.sink != null) lockOutput.set(true)
        this.continueAfterSinkFailure = options.continueAfterSinkFailure != false
        Thread dispatch = new Thread({ drainDiagnostics() } as Runnable, 'smartplanner-diagnostic-dispatch')
        dispatch.daemon = true
        dispatch.start()
        timer?.scheduleAtFixedRate({
            if (lockOutput.get() && (!liveLocks.isEmpty() || diagnosticDrops.get() || lockOverflow.get() || sinkFailures.get())) {
                emit([event: 'progress', scope: 'process', heartbeat: true, schema_version: SCHEMA_VERSION,
                    process_instance_id: PROCESS_INSTANCE, timestamp: clock.get().toString()] + lockSnapshot())
            }
        } as Runnable, HEARTBEAT_INTERVAL_MS, HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    static RunDiagnostics shared() { SHARED }

    static RunDiagnostics boundOrShared() { current()?.owner ?: SHARED }

    void enableLockOutput() { lockOutput.set(true) }

    static Scope current() { CURRENT.get() }

    private static final ThreadLocal<String> ADMITTED_WORK = new ThreadLocal<>()

    static String admissionId() { UUID.randomUUID().toString() }

    /** Carry only opaque work identity, not an open scope or thread ownership, to a worker. */
    static <T> T admitted(String workId, Closure<T> action) {
        String prior = ADMITTED_WORK.get()
        ADMITTED_WORK.set(workId)
        try { action.call() }
        finally {
            if (prior == null) ADMITTED_WORK.remove()
            else ADMITTED_WORK.set(prior)
        }
    }

    Scope open(Map options) {
        String kind = requireEnum(options.kind ?: 'unscoped', RUN_KINDS, 'run kind')
        String workId = opaque(options.workId ?: ADMITTED_WORK.get())
        String runId = opaque(options.runId)
        int attempt = options.attempt != null ? (options.attempt as int) : 1
        if (attempt < 1) throw new IllegalArgumentException('attempt must be positive')
        Scope parent = options.inherit == true ? CURRENT.get() : null
        Scope scope = new Scope(this, parent, kind, workId, runId, attempt,
            requireEnum(options.trigger ?: 'unknown', TRIGGERS, 'trigger'),
            options.horizon ?: null, options.context instanceof Map ? new LinkedHashMap(options.context as Map) : [:])
        active[scope.runId] = scope
        scope.emit('run_start', scope.baseEvent() + [phase: null])
        scope.scheduleHeartbeat()
        scope
    }

    /** Bind an already-opened scope on a worker that did not inherit thread-locals. */
    static <T> T bind(Scope scope, Closure<T> action) {
        if (scope == null) return action.call()
        Scope previous = CURRENT.get()
        CURRENT.set(scope)
        try {
            return action.call()
        } finally {
            if (previous == null) CURRENT.remove()
            else CURRENT.set(previous)
        }
    }

    Map liveSnapshot(String runId = null) {
        if (runId != null) {
            Scope scope = active[runId]
            return scope == null ? null : scope.snapshot(false)
        }
        Map rows = [:]
        active.each { String id, Scope scope -> rows[id] = scope.snapshot(false) }
        Collections.unmodifiableMap(rows)
    }

    Map lastSummary(String workId = null) {
        if (workId != null) return retained[workId]
        if (retained.isEmpty()) return null
        retained.values().max { (it.order as int) }
    }

    void shutdown() {
        active.values().each { Scope scope ->
            try { scope.interrupt('shutdown') } catch (Throwable ignored) {}
        }
        if (ownsTimer) timer.shutdownNow()
    }

    /**
     * Record one lock boundary. Timing is captured by the caller at the boundary;
     * this method only copies the immutable payload. A stalled sink must not be
     * required for the caller to unlock.
     */
    void recordLock(Map payload) {
        if (!lockOutput.get()) return
        Map event = new LinkedHashMap(payload ?: [:])
        event.event = event.event ?: 'lock_acquired'
        event.lock_schema_version = LOCK_SCHEMA_VERSION
        event.process_instance_id = PROCESS_INSTANCE
        event.timestamp = clock.get().toString()
        event.lock_sequence = LOCK_SEQUENCE.incrementAndGet()
        event.schema_version = SCHEMA_VERSION
        event.build_revision = buildRevision
        emit(event)
    }

    private static final String PROCESS_INSTANCE = UUID.randomUUID().toString()

    int droppedDiagnostics() { diagnosticDrops.get() }

    Map lockSnapshot() {
        lockSnapshotForRun(null)
    }

    private Map lockSnapshotForRun(String runId) {
        long now = nanoClock.getAsLong()
        List held = [], waiting = []
        liveLocks.values().each { LockObservation observation ->
            Map row = observation.live(now)
            if (row != null && (runId == null || row.run_id == runId)) (row.outcome == 'acquired' ? held : waiting).add(row)
        }
        [held_locks: held, waiting_locks: waiting, lock_events_dropped: lockDrops.get(),
            lock_registry_overflow: lockOverflow.get(), lock_release_failures: lockReleaseFailures.get(),
            diagnostic_events_dropped: diagnosticDrops.get(),
            diagnostic_sink_failures: sinkFailures.get(),
            lock_coverage: lockDrops.get() || lockOverflow.get() || sinkFailures.get() || lockReleaseFailures.get() ? 'incomplete' : 'measured']
    }

    static LockObservation observeLock(String family, Object identity, String type, String mode, String operation) {
        Scope scope = current()
        (scope?.owner ?: shared()).beginLock(family, identity, type, mode, operation, scope)
    }

    LockObservation beginLock(String family, Object identity, String type, String mode, String operation, Scope scope = null) {
        String localKey = identity instanceof java.nio.file.Path ? identity.toAbsolutePath().normalize().toString() :
            Integer.toString(System.identityHashCode(identity))
        Thread thread = Thread.currentThread()
        Map context = scope == null ? [kind: 'unscoped', work_id: ADMITTED_WORK.get()] : scope.baseEvent()
        String lockId = UUID.nameUUIDFromBytes((PROCESS_INSTANCE + '|' + family + '|' + localKey).getBytes('UTF-8')).toString()
        String ownerId = UUID.nameUUIDFromBytes((PROCESS_INSTANCE + '|' + thread.id).getBytes('UTF-8')).toString()
        def observation = new LockObservation(this, scope, nanoClock.getAsLong(), context + [
            lock_name: family, lock_id: lockId, lock_type: type, acquisition_mode: mode, operation: operation,
            lock_attempt_id: UUID.randomUUID().toString(), requester_id: ownerId, requester_thread_id: thread.id,
            requester_thread_name: thread.name in ['smartplanner-daemon', 'smartplanner-proposal', 'smartplanner-slack-events',
                'smartplanner-slack-info', 'smartplanner-calendar-clock', 'smartplanner-work'] ? thread.name : 'other'])
        if (lockSlots.incrementAndGet() <= 256) liveLocks[observation.id] = observation
        else { lockSlots.decrementAndGet(); lockOverflow.incrementAndGet() }
        if (mode == 'blocking') observation.emit('lock_wait_start', [outcome: 'waiting'])
        observation
    }

    static <T> T withMonitor(String family, Object monitor, String operation, Closure<T> body) {
        LockObservation observation = observeLock(family, monitor, 'monitor', 'blocking', operation)
        try {
            synchronized (monitor) {
                observation.acquired()
                return body.call()
            }
        } finally { observation.released() }
    }

    static <T> T withFileLock(String family, java.nio.file.Path path, java.nio.channels.FileChannel channel, Closure<T> body) {
        LockObservation observation = observeLock(family, path, 'file', 'blocking', 'state_access')
        java.nio.channels.FileLock lock
        try { lock = channel.lock() }
        catch (Throwable failure) { observation.failed(failure); throw failure }
        try (lock) {
            observation.acquired()
            return body.call()
        } catch (Throwable failure) {
            if (lock.valid) {
                observation.releaseFailed()
                // All callers scope the channel to this one acquisition. Close it now
                // so a confirmed cleanup does not leave a stale live owner.
                try { channel.close() }
                catch (Throwable closeFailure) { failure.addSuppressed(closeFailure) }
                finally { if (!lock.valid) observation.retireUncertainRelease() }
            }
            throw failure
        } finally {
            if (!lock.valid) observation.released()
        }
    }

    static final class LockObservation {
        private final RunDiagnostics diagnostics
        private final Scope scope
        private final long started
        private final Map binding
        private volatile Map ownership
        private volatile long acquiredAt
        private volatile boolean done
        private volatile boolean uncertainRelease

        private LockObservation(RunDiagnostics diagnostics, Scope scope, long started, Map binding) {
            this.diagnostics = diagnostics
            this.scope = scope
            this.started = started
            this.binding = binding
        }

        String getId() { binding.lock_attempt_id }

        void acquired() {
            acquiredAt = diagnostics.nanoClock.getAsLong()
            Map outer = diagnostics.liveLocks.values().findAll { other ->
                !other.is(this) && !other.done && other.binding.lock_id == binding.lock_id &&
                    other.binding.requester_id == binding.requester_id && other.ownership != null
            }.collect { it.ownership }.max { it.depth }
            ownership = [acquisition_id: outer?.acquisition_id ?: id, owner_id: binding.requester_id,
                owner_thread_id: binding.requester_thread_id, owner_thread_name: binding.requester_thread_name,
                acquired_at: diagnostics.clock.get().toString(),
                wait_ms: elapsed(started, acquiredAt), depth: ((outer?.depth ?: 0) as int) + 1]
            emit('lock_acquired', ownership + [outcome: 'acquired'])
        }

        void rejected() { finish('lock_rejected', 'busy') }
        void failed(Throwable error) {
            finish('lock_wait_end', error instanceof InterruptedException ||
                error instanceof java.nio.channels.FileLockInterruptionException ||
                error instanceof java.nio.channels.ClosedByInterruptException ? 'interrupted' : 'failed')
        }

        void released() {
            if (ownership == null || done) return
            long end = diagnostics.nanoClock.getAsLong()
            remove()
            emit('lock_released', ownership + [outcome: 'released', released_at: diagnostics.clock.get().toString(),
                depth: (ownership.depth as int) - 1, held_ms: elapsed(acquiredAt, end)])
        }

        void releaseFailed() {
            uncertainRelease = true
            diagnostics.lockReleaseFailures.incrementAndGet()
            emit('lock_release_failed', (ownership ?: [:]) + [outcome: 'failed'])
        }

        /** Channel cleanup confirmed ownership ended, but did not establish a release boundary. */
        void retireUncertainRelease() { if (uncertainRelease) remove() }

        private void finish(String event, String outcome) {
            long end = diagnostics.nanoClock.getAsLong()
            remove()
            emit(event, [outcome: outcome, wait_ms: elapsed(started, end)])
        }

        private void remove() {
            done = true
            if (diagnostics.liveLocks.remove(id, this)) diagnostics.lockSlots.decrementAndGet()
        }

        private void emit(String event, Map fields) { diagnostics.recordLock(binding + fields + [event: event]) }

        private Map live(long now) {
            if (done) return null
            Map held = ownership
            Map context = scope == null ? binding : binding + [phase: scope.phase]
            held == null ? context + [outcome: 'waiting', wait_ms: elapsed(started, now)] :
                context + held + [outcome: 'acquired', held_ms: elapsed(acquiredAt, now), release_unknown: uncertainRelease]
        }

        private static long elapsed(long from, long to) { TimeUnit.NANOSECONDS.toMillis(Math.max(0L, to - from)) }
    }

    private void drainDiagnostics() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Map event = diagnosticQueue.take()
                deliver(event)
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    private void deliver(Map event) {
        if (sinkFailed.get() && !continueAfterSinkFailure) {
            countDrop(event)
            return
        }
        try {
            String human = event.remove('_human') as String
            if (sink != null) sink.accept(Collections.unmodifiableMap(event))
            String line = JsonOutput.toJson(event)
            Level level = event.event in ['request_start', 'request_end'] ? Level.FINE : Level.INFO
            if (level == Level.FINE && !LOG.isLoggable(Level.FINE) && !debugDispatches) return
            LOG.log(level, line)
            if (human != null) LOG.info(human)
        } catch (Throwable failure) {
            countDrop(event)
            sinkFailures.incrementAndGet()
            if (sinkFailed.compareAndSet(false, true)) {
                try { LOG.log(Level.WARNING, 'smartplanner diagnostic sink failed; diagnostic coverage is incomplete') }
                catch (Throwable ignored) {}
            }
        }
    }

    private void emit(Map event) {
        Map copy = new LinkedHashMap(event)
        if (!diagnosticQueue.offer(copy)) countDrop(copy)
    }

    private void countDrop(Map event) {
        diagnosticDrops.incrementAndGet()
        if (event.lock_schema_version != null) lockDrops.incrementAndGet()
    }

    private long advance(long millis) {
        if (!virtualClock) return nanoClock.getAsLong()
        if (millis == 0L) return nanoClock.getAsLong()
        Object source = this.@optionsClock
        if (source instanceof AtomicLong) return (source as AtomicLong).addAndGet(TimeUnit.MILLISECONDS.toNanos(millis))
        nanoClock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(millis)
    }

    private void retain(String workId, Map summary) {
        int order = retainedOrder.incrementAndGet()
        retained[workId] = summary + [order: order]
        while (retained.size() > MAX_RETAINED_SUMMARIES) {
            String oldest = retained.min { (it.value.order as int) }?.key
            if (oldest == null || oldest == workId) break
            retained.remove(oldest)
        }
    }

    private static String opaque(Object supplied) {
        if (supplied == null) return UUID.randomUUID().toString()
        String value = supplied.toString()
        if (!(value ==~ /[0-9a-fA-F-]{8,64}/)) {
            throw new IllegalArgumentException('diagnostic correlation must be an opaque token')
        }
        value
    }

    private static String requireEnum(Object value, Set<String> allowed, String name) {
        String text = value?.toString()
        if (!allowed.contains(text)) throw new IllegalArgumentException("unknown ${name}: ${text}")
        text
    }

    private static ThreadFactory daemonFactory(String name) {
        { Runnable runnable ->
            Thread thread = new Thread(runnable, name)
            thread.daemon = true
            thread
        } as ThreadFactory
    }

    static String formatDuration(Long millis) {
        if (millis == null) return 'unknown'
        boolean negative = millis < 0
        long abs = Math.abs(millis)
        long minutes = abs.intdiv(60_000L)
        long remainder = abs % 60_000L
        long seconds = remainder.intdiv(1_000L)
        long fraction = remainder % 1_000L
        String body = minutes == 0 ? String.format('%d.%03d s', seconds, fraction) :
            String.format('%dm %02d.%03d s', minutes, seconds, fraction)
        (negative ? '-' : '') + body
    }

    static String renderHuman(Map summary) {
        StringBuilder out = new StringBuilder()
        out.append(summary.event).append(' ').append(summary.run_id)
        if (summary.work_id) out.append(' work ').append(summary.work_id)
        out.append(' attempt ').append(summary.attempt ?: '-')
        out.append('\n')
        out.append('outcome ').append(summary.outcome)
        out.append(' elapsed ').append(formatDuration(summary.elapsed_ms as Long))
        out.append(' coverage ').append(summary.coverage ?: 'measured')
        if (summary.failed_phase) out.append(' failed_phase ').append(summary.failed_phase)
        if (summary.failure_class) out.append(' failure ').append(summary.failure_class)
        out.append('\n')
        out.append('retry_pending=').append(summary.retry_pending == true)
        out.append(' work_terminal=').append(summary.work_terminal == true)
        out.append('\n')
        (summary.phases instanceof List ? summary.phases : []).each { Map phase ->
            out.append('phase ').append(phase.phase)
            out.append(' inclusive ').append(formatDuration(phase.inclusive_ms as Long))
            out.append(' exclusive ').append(formatDuration(phase.exclusive_ms as Long))
            out.append(' coverage ').append(phase.coverage ?: 'measured')
            out.append('\n')
        }
        Map waits = summary.waits instanceof Map ? summary.waits as Map : [:]
        Long queue = (waits.queue_ms ?: waits.queue_wait) as Long
        Long lock = (waits.lock_ms ?: waits.lock_wait) as Long
        Long backoff = (waits.http_backoff_ms ?: waits.http_backoff) as Long
        Long application = (waits.application_retry_ms ?: waits.application_retry_wait ?: waits.application_retry_scheduled_ms) as Long
        out.append('waits queue ').append(formatDuration(queue))
        out.append(' lock ').append(formatDuration(lock))
        out.append(' http_backoff ').append(formatDuration(backoff))
        out.append(' application_retry ').append(formatDuration(application))
        out.append(' unattributed ').append(formatDuration(waits.unattributed_ms as Long))
        out.append('\n')
        Collection providerRows = summary.providers instanceof Map ? ((Map) summary.providers).values() :
            (summary.providers instanceof Collection ? summary.providers as Collection : [])
        providerRows.each { provider ->
            String label = provider.provider == 'google_calendar' ? 'Google Calendar' :
                provider.provider == 'todoist' ? 'Todoist' : provider.provider
            out.append(label).append(': ').append(provider.http_attempts).append(' HTTP attempts (')
            out.append(provider.successful).append(' successful, ').append(provider.failed).append(' failed)')
            out.append('; summed request time: ').append(formatDuration(provider.request_time_sum_ms as Long))
            out.append(' (nonadditive to wall time)')
            out.append('; rate limits: ').append(provider.rate_limit_responses)
            out.append('; actual backoff: ').append(formatDuration(provider.backoff_elapsed_ms as Long))
            out.append('\n')
        }
        out.append('same_snapshot=true schema=').append(summary.schema_version)
        out.toString().trim()
    }

    /** Immutable view used by both JSON and human renderings. */
    static Map summaryView(Map snapshot, String event, boolean workTerminal, boolean retryPending) {
        Map view = new LinkedHashMap(snapshot)
        view.schema_version = SCHEMA_VERSION
        view.event = event
        view.work_terminal = workTerminal
        view.retry_pending = retryPending
        view.human = renderHuman(view)
        view.same_snapshot = true
        Collections.unmodifiableMap(view)
    }

    final class Scope implements AutoCloseable {
        final RunDiagnostics owner
        final Scope parent
        final String kind
        final String workId
        final String runId
        final int attempt
        final String trigger
        final String horizon
        final Map context
        final long openedNanos
        final String openedAt
        final String processSegment
        private final AtomicBoolean closed = new AtomicBoolean(false)
        private final AtomicLong checked = new AtomicLong(0)
        private final AtomicLong total = new AtomicLong(-1)
        private final AtomicLong heartbeatGate = new AtomicLong(0)
        private final AtomicInteger spanSeq = new AtomicInteger(0)
        private final Deque<Span> spans = new ArrayDeque<>()
        private final List<Map> completedPhases = Collections.synchronizedList([])
        private final Map<String, ProviderTotals> providers = new ConcurrentHashMap<>()
        private final Map<String, ActiveRequest> requests = new ConcurrentHashMap<>()
        private final Set<String> seenLogical = Collections.newSetFromMap(new ConcurrentHashMap<>())
        private final Map<String, Long> waits = new ConcurrentHashMap<>()
        private final List<Map> episodes = Collections.synchronizedList([])
        private volatile String phase = null
        private volatile String outcome = 'running'
        private volatile String failedPhase = null
        private volatile String failureClass = null
        String getFailureClass() { failureClass }
        boolean isClosed() { closed.get() }
        private volatile String coverage = 'measured'
        private volatile boolean interrupted = false
        private volatile Long closedElapsed = null
        private ScheduledFuture<?> heartbeat
        private final Map workload = new ConcurrentHashMap<>()

        private Scope(RunDiagnostics owner, Scope parent, String kind, String workId, String runId,
                      int attempt, String trigger, Object horizon, Map context) {
            this.owner = owner
            this.parent = parent
            this.kind = kind
            this.workId = workId
            this.runId = runId
            this.attempt = attempt
            this.trigger = trigger
            this.horizon = horizon?.toString()
            this.context = context
            this.openedNanos = owner.nanoClock.getAsLong()
            this.openedAt = owner.clock.get().toString()
            this.processSegment = (context.process_segment ?: UUID.randomUUID().toString()).toString()
            PROVIDERS.each { providers[it] = new ProviderTotals(it) }
            CURRENT.set(this)
        }

        long elapsedMs() {
            long nanos = owner.nanoClock.getAsLong() - openedNanos
            nanos < 0 ? 0L : TimeUnit.NANOSECONDS.toMillis(nanos)
        }

        void phase(String name, Closure action) {
            String phaseName = requireEnum(name, PHASES, 'phase')
            if (spans.isEmpty()) failedPhase = null
            long opened = owner.nanoClock.getAsLong()
            Span span = new Span(phaseName, spanSeq.incrementAndGet(), opened, currentSpan())
            String previous = this.phase
            this.phase = phaseName
            spans.addLast(span)
            emit('phase_start', baseEvent() + [phase: phaseName, span: span.sequence] + providerSnapshot())
            Throwable failure = null
            try {
                action.call()
            } catch (Throwable thrown) {
                failure = thrown
                if (failedPhase == null) failedPhase = phaseName
                throw thrown
            } finally {
                long closedAt = owner.nanoClock.getAsLong()
                if (span.parent != null) span.parent.noteChild(span.openedNanos, closedAt)
                span.close(closedAt, failure == null ? 'completed' : classify(failure))
                completedPhases << span.toMap()
                spans.removeLast()
                this.phase = spans.isEmpty() ? previous : spans.peekLast().name
                emit('phase_end', baseEvent() + span.toMap() + providerSnapshot() +
                    [checked: checked.get(), total: total.get() < 0 ? null : total.get(), workload: new LinkedHashMap(workload)])
            }
        }

        void waitFor(String category, Closure action) {
            String key = requireEnum(category, ['queue_wait', 'lock_wait', 'http_backoff', 'application_retry_wait'] as Set, 'wait')
            long start = owner.nanoClock.getAsLong()
            try {
                action.call()
            } finally {
                long elapsed = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(owner.nanoClock.getAsLong() - start))
                waits.merge(key, elapsed, Long::sum)
            }
        }

        void noteRejection(String lockKind) {
            requireEnum(lockKind, LOCK_KINDS, 'lock kind')
            workload.merge('lock_rejections', 1L, Long::sum)
            emit('progress', snapshot(false) + [lock_rejection: lockKind])
        }

        /** Emit the shared ten-second heartbeat when the injected clock has advanced. */
        boolean heartbeatIfDue() {
            if (closed.get()) return false
            long now = owner.nanoClock.getAsLong()
            long previous = heartbeatGate.get()
            if (previous != 0 && now - previous < java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(HEARTBEAT_INTERVAL_MS)) return false
            if (!heartbeatGate.compareAndSet(previous, now)) return false
            emit('progress', snapshot(false) + owner.lockSnapshotForRun(runId) + [event: 'progress', heartbeat: true])
            true
        }

        void progress(Integer checkedValue, Integer totalValue) {
            if (checkedValue != null) checked.set(checkedValue)
            if (totalValue != null) total.set(totalValue)
            emit('progress', snapshot(false))
        }

        void markChecked() { checked.incrementAndGet() }

        void setTotal(Integer value) { total.set(value == null ? -1L : value) }

        void resetProgress() {
            checked.set(0)
            total.set(-1L)
        }

        void notePreparationPass() { workload.merge('preparation_passes', 1L, Long::sum) }

        void workload(String key, Number value) {
            if (!(key ==~ /[a-z0-9_]{1,40}/)) throw new IllegalArgumentException('workload key must be a fixed token')
            workload[key] = value
        }

        Dispatch observeDispatch(Map options) {
            String provider = requireEnum(options.provider, ['google_calendar', 'todoist', 'oauth', 'caldav'] as Set, 'provider')
            String operation = options.operation == null ? 'unspecified' : requireEnum(options.operation, OPERATIONS, 'operation')
            String pageKind = requireEnum(options.pageKind ?: 'none', PAGE_KINDS, 'page kind')
            boolean retry = options.retry == true
            String token = options.logicalToken?.toString() ?: UUID.randomUUID().toString()
            ProviderTotals totals = providers.computeIfAbsent(provider, { new ProviderTotals(it) })
            boolean known = !seenLogical.add(token)
            ActiveRequest request = requests.computeIfAbsent(token, {
                new ActiveRequest(token, provider, operation, pageKind, owner.nanoClock.getAsLong())
            })
            if (!known) {
                totals.logical.incrementAndGet()
                if (pageKind == 'continuation') totals.continuation.incrementAndGet()
            }
            int ordinal = request.attempts.incrementAndGet()
            if (retry || ordinal > 1) totals.retries.incrementAndGet()
            totals.attempts.incrementAndGet()
            totals.inFlight.incrementAndGet()
            long started = owner.nanoClock.getAsLong()
            if (owner.debugDispatches) {
                emit('request_start', [
                    schema_version: SCHEMA_VERSION, event: 'request_start', run_id: runId, work_id: workId,
                    attempt: attempt, logical_token: token, ordinal: ordinal, provider: provider,
                    operation: operation, phase: phase, page_kind: pageKind,
                    timestamp: owner.clock.get().toString()
                ])
            }
            new Dispatch(this, request, totals, ordinal, started, pageKind)
        }

        void notePreDispatchFailure(String provider) {
            requireEnum(provider, ['google_calendar', 'todoist', 'oauth'] as Set, 'provider')
            providers.computeIfAbsent(provider, { new ProviderTotals(it) }).preDispatch.incrementAndGet()
        }

        void noteCommand(String outcome) {
            requireEnum(outcome, COMMAND_OUTCOMES, 'command outcome')
            providers.computeIfAbsent('todoist', { new ProviderTotals(it) }).commands.merge(outcome, 1L, Long::sum)
        }

        void noteOutsideCoverage(String bucket) {
            if (!(bucket in ['caldav', 'oauth', 'weather', 'llm', 'slack'])) {
                throw new IllegalArgumentException('unknown coverage exclusion')
            }
            workload['outside_coverage_' + bucket] = true
        }

        void applicationRetry(long scheduledMs) {
            waits.merge('application_retry_scheduled_ms', Math.max(0L, scheduledMs), Long::sum)
            emit('retry', baseEvent() + [retry_owner: 'application', scheduled_ms: scheduledMs, phase: phase])
        }

        Map snapshot(boolean terminal) {
            long elapsed = closedElapsed != null ? closedElapsed : elapsedMs()
            List phases = completedPhases.collect { new LinkedHashMap(it) }
            spans.each { Span span -> phases << span.toMap(owner.nanoClock.getAsLong()) }
            Map providerRows = [:]
            providers.values().each { ProviderTotals row -> providerRows[row.name] = row.toMap() }
            Map view = [
                schema_version: SCHEMA_VERSION,
                timing_schema_version: TIMING_SCHEMA_VERSION,
                build: owner.buildRevision,
                process_segment: processSegment,
                run_id: runId,
                work_id: workId,
                kind: kind,
                trigger: trigger,
                horizon: horizon,
                attempt: attempt,
                phase: phase,
                outcome: outcome,
                failed_phase: failedPhase,
                failure_class: failureClass,
                coverage: interrupted ? 'incomplete' : coverage,
                elapsed_ms: elapsed,
                checked: checked.get(),
                total: total.get() < 0 ? null : total.get(),
                timestamp: owner.clock.get().atOffset(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                phases: phases,
                providers: providerRows,
                waits: new LinkedHashMap(waits),
                in_flight: requests.values().count { !it.closed },
                workload: new LinkedHashMap(workload),
                context: new LinkedHashMap(context),
                episodes: episodes.collect { new LinkedHashMap(it) },
                terminal: terminal
            ]
            view
        }

        Map end(String terminalOutcome, String failure = null, String failed = null) {
            if (!closed.compareAndSet(false, true)) return snapshot(true)
            outcome = requireEnum(terminalOutcome, ['success', 'failed', 'interrupted', 'rejected'] as Set, 'outcome')
            failureClass = failure
            failedPhase = outcome == 'success' ? null : (failed ?: failedPhase ?: phase)
            if (outcome != 'success') coverage = 'partial'
            closedElapsed = elapsedMs()
            heartbeat?.cancel(false)
            requests.values().findAll { !it.closed }.each { ActiveRequest request ->
                finishRequest(request, 'interrupted', null, 'interrupted', 0L)
            }
            Map view = snapshot(true)
            emit('phase_end', view + [event: 'phase_end', closing: true])
            Map summary = summaryView(view, 'attempt_summary', false, false)
            emit('attempt_summary', summary.findAll { it.key != 'human' } + [_human: summary.human.toString()])
            active.remove(runId)
            if (CURRENT.get()?.is(this)) {
                if (parent == null) CURRENT.remove()
                else CURRENT.set(parent)
            }
            summary
        }

        Map finishWork(boolean retryPending) {
            Map attemptSummary = closed.get() ? snapshot(true) : end(retryPending ? 'failed' : 'success')
            Map work = summaryView(attemptSummary, 'work_summary', !retryPending, retryPending)
            emit('work_summary', work.findAll { it.key != 'human' } + [_human: work.human.toString()])
            owner.retain(workId, work)
            work
        }

        void interrupt(String reason) {
            interrupted = true
            coverage = 'incomplete'
            end('interrupted', 'interrupted', phase)
        }

        @Override
        void close() {
            if (!closed.get()) end('success')
        }

        private void scheduleHeartbeat() {
            if (owner.timer == null) return
            heartbeatGate.set(owner.nanoClock.getAsLong())
            heartbeat = owner.timer.scheduleAtFixedRate({
                try { heartbeatIfDue() } catch (Throwable ignored) {}
            }, HEARTBEAT_INTERVAL_MS, HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS)
        }

        private Span currentSpan() { spans.isEmpty() ? null : spans.peekLast() }

        private Map baseEvent() {
            [
                schema_version: SCHEMA_VERSION, run_id: runId, work_id: workId, kind: kind,
                attempt: attempt, trigger: trigger, phase: phase,
                timestamp: owner.clock.get().toString(), elapsed_ms: elapsedMs()
            ]
        }

        private void emit(String event, Map payload) {
            owner.emit([event: event] + payload)
        }

        private Map providerSnapshot() {
            [providers: providers.values().collectEntries { [(it.name): it.toMap()] }]
        }

        private void finishRequest(ActiveRequest request, String terminal, Integer status, String failure,
                                   long requestMs) {
            if (request.closed) return
            request.closed = true
            request.terminal = terminal
            ProviderTotals totals = providers[request.provider]
            totals.inFlight.decrementAndGet()
            totals.requestTime.addAndGet(requestMs)
            totals.maxRequest.updateAndGet { Math.max(it, requestMs) }
            if (terminal == 'success') totals.success.incrementAndGet()
            else totals.failed.incrementAndGet()
            if (failure) totals.failures.merge(failure, 1L, Long::sum)
            if (status != null) totals.statuses.merge(status.toString(), 1L, Long::sum)
            if (request.rateLimits.get() > 0) {
                long logicalElapsed = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(owner.nanoClock.getAsLong() - request.firstDispatchNanos))
                Long recovery = request.firstQuotaNanos <= 0L ? null :
                    Math.max(0L, TimeUnit.NANOSECONDS.toMillis(owner.nanoClock.getAsLong() - request.firstQuotaNanos))
                Map episode = [
                    event: 'retry_recovery', schema_version: SCHEMA_VERSION, logical_token: request.token,
                    provider: request.provider, operation: request.operation, phase: phase,
                    run_id: runId, attempt: attempt, http_attempts: request.attempts.get(),
                    rate_limit_responses: request.rateLimits.get(), request_time_sum_ms: request.requestTime.get(),
                    backoff_scheduled_ms: request.scheduledBackoff.get(), backoff_elapsed_ms: request.elapsedBackoff.get(),
                    logical_elapsed_ms: logicalElapsed, recovery_elapsed_ms: recovery,
                    outcome: terminal, status: status, failure_class: failure,
                    exhausted: request.exhausted
                ]
                episodes << episode
                emit('retry_recovery', episode)
                if (terminal == 'success') totals.recovered.incrementAndGet()
                if (request.exhausted) totals.exhausted.incrementAndGet()
            }
            requests.remove(request.token)
            while (seenLogical.size() > 64) {
                String stale = seenLogical.find { token -> !requests.containsKey(token) }
                if (stale == null) break
                seenLogical.remove(stale)
            }
        }
    }

    final class Dispatch {
        private final Scope scope
        private final ActiveRequest request
        private final ProviderTotals totals
        final int ordinal
        private final long startedNanos
        final String pageKind
        private boolean finished = false

        private Dispatch(Scope scope, ActiveRequest request, ProviderTotals totals, int ordinal,
                         long startedNanos, String pageKind) {
            this.scope = scope
            this.request = request
            this.totals = totals
            this.ordinal = ordinal
            this.startedNanos = startedNanos
            this.pageKind = pageKind
        }

        String getLogicalToken() { request.token }

        void status(int code, String reason = null) {
            totals.statuses.merge(code.toString(), 0L, Long::sum)
            boolean recognized = code == 429 || reason in RATE_LIMIT_REASONS
            if (recognized && request.rateLimits.get() > 0 && request.terminal != null) return
            if (recognized) {
                totals.rateLimits.incrementAndGet()
                request.rateLimits.incrementAndGet()
                if (request.firstQuotaNanos < 0L) request.firstQuotaNanos = scope.owner.nanoClock.getAsLong()
                String bucket = code == 429 ? 'http_429' : reason
                if (RATE_LIMIT_REASONS.contains(bucket)) totals.rateReasons.merge(bucket, 1L, Long::sum)
            }
        }

        void hint(String state, Long retryAfterMs) {
            requireEnum(state, HINT_STATES, 'hint state')
            totals.hints.merge(state, 1L, Long::sum)
            if (retryAfterMs != null) request.lastHintMs = retryAfterMs
        }

        void backoff(String ownerName, long scheduledMs, long elapsedMs) {
            requireEnum(ownerName, RETRY_OWNERS, 'retry owner')
            totals.backoffScheduled.addAndGet(Math.max(0L, scheduledMs))
            totals.backoffElapsed.addAndGet(Math.max(0L, elapsedMs))
            request.scheduledBackoff.addAndGet(Math.max(0L, scheduledMs))
            request.elapsedBackoff.addAndGet(Math.max(0L, elapsedMs))
            scope.waits.merge('http_backoff', Math.max(0L, elapsedMs), Long::sum)
            scope.emit('retry', scope.baseEvent() + [
                retry_owner: ownerName, scheduled_ms: scheduledMs, elapsed_ms: elapsedMs,
                logical_token: request.token, hint_ms: request.lastHintMs, honored: false
            ])
        }

        void complete(String terminal, Integer status = null, String failure = null, Long elapsedOverride = null) {
            if (finished) return
            finished = true
            long requestMs = elapsedOverride != null ? elapsedOverride :
                Math.max(0L, TimeUnit.NANOSECONDS.toMillis(scope.owner.nanoClock.getAsLong() - startedNanos))
            request.requestTime.addAndGet(requestMs)
            if (failure == 'timeout') totals.timeouts.incrementAndGet()
            else if (failure == 'transport') totals.transport.incrementAndGet()
            else if (failure == 'interrupted') totals.interruptions.incrementAndGet()
            else if (failure == 'response_processing') totals.processing.incrementAndGet()
            scope.finishRequest(request, terminal, status, failure, requestMs)
            if (scope.owner.debugDispatches) {
                scope.emit('request_end', [
                    schema_version: SCHEMA_VERSION, event: 'request_end', run_id: scope.runId,
                    logical_token: request.token, ordinal: ordinal, provider: request.provider,
                    operation: request.operation, phase: scope.phase, page_kind: pageKind,
                    elapsed_ms: requestMs, status: status, outcome: terminal, failure_class: failure
                ])
            }
        }

        void exhaust() { request.exhausted = true }
    }

    private static final class Span {
        final String name
        final int sequence
        final long openedNanos
        final Span parent
        private long closedNanos = -1
        private String outcome = 'running'
        private final List<long[]> children = Collections.synchronizedList([])

        Span(String name, int sequence, long openedNanos, Span parent) {
            this.name = name
            this.sequence = sequence
            this.openedNanos = openedNanos
            this.parent = parent
        }

        void close(long nanos, String outcome) {
            this.closedNanos = nanos
            this.outcome = outcome
        }

        void noteChild(long start, long end) {
            children << ([start, end] as long[])
        }

        Map toMap(long now = closedNanos) {
            long end = closedNanos < 0 ? now : closedNanos
            long inclusive = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(end - openedNanos))
            List<long[]> nested
            synchronized (children) { nested = new ArrayList<>(children) }
            long child = unionMillis(nested)
            [
                phase: name, span: sequence, outcome: outcome,
                inclusive_ms: inclusive, exclusive_ms: Math.max(0L, inclusive - child),
                coverage: closedNanos < 0 ? 'partial' : 'measured'
            ]
        }
    }

    private static final class ProviderTotals {
        final String name
        final AtomicLong logical = new AtomicLong()
        final AtomicLong continuation = new AtomicLong()
        final AtomicLong attempts = new AtomicLong()
        final AtomicLong retries = new AtomicLong()
        final AtomicLong success = new AtomicLong()
        final AtomicLong failed = new AtomicLong()
        final AtomicLong inFlight = new AtomicLong()
        final AtomicLong timeouts = new AtomicLong()
        final AtomicLong transport = new AtomicLong()
        final AtomicLong interruptions = new AtomicLong()
        final AtomicLong processing = new AtomicLong()
        final AtomicLong rateLimits = new AtomicLong()
        final AtomicLong exhausted = new AtomicLong()
        final AtomicLong recovered = new AtomicLong()
        final AtomicLong preDispatch = new AtomicLong()
        final AtomicLong requestTime = new AtomicLong()
        final AtomicLong maxRequest = new AtomicLong()
        final AtomicLong backoffScheduled = new AtomicLong()
        final AtomicLong backoffElapsed = new AtomicLong()
        final Map<String, Long> statuses = new ConcurrentHashMap<>()
        final Map<String, Long> failures = new ConcurrentHashMap<>()
        final Map<String, Long> rateReasons = new ConcurrentHashMap<>()
        final Map<String, Long> hints = new ConcurrentHashMap<>()
        final Map<String, Long> commands = new ConcurrentHashMap<>()

        ProviderTotals(String name) { this.name = name }

        Map toMap() {
            [
                provider: name,
                logical_requests: logical.get(),
                continuation_requests: continuation.get(),
                http_attempts: attempts.get(),
                retry_attempts: retries.get(),
                successful: success.get(),
                failed: failed.get(),
                in_flight: inFlight.get(),
                timeouts: timeouts.get(),
                transport_failures: transport.get(),
                interruptions: interruptions.get(),
                response_processing_failures: processing.get(),
                rate_limit_responses: rateLimits.get(),
                exhausted_logical_requests: exhausted.get(),
                recovered_logical_requests: recovered.get(),
                pre_dispatch_failures: preDispatch.get(),
                request_time_sum_ms: requestTime.get(),
                max_request_ms: attempts.get() == 0 ? null : maxRequest.get(),
                backoff_scheduled_ms: backoffScheduled.get(),
                backoff_elapsed_ms: backoffElapsed.get(),
                responses_by_status: new LinkedHashMap(statuses),
                failures: new LinkedHashMap(failures),
                rate_limit_reasons: new LinkedHashMap(rateReasons),
                retry_after: new LinkedHashMap(hints),
                command_outcomes: new LinkedHashMap(commands)
            ]
        }
    }

    private static final class ActiveRequest {
        final String token
        final String provider
        final String operation
        final String pageKind
        final long openedNanos
        final AtomicInteger attempts = new AtomicInteger()
        final AtomicLong rateLimits = new AtomicLong()
        final AtomicLong requestTime = new AtomicLong()
        final AtomicLong scheduledBackoff = new AtomicLong()
        final AtomicLong elapsedBackoff = new AtomicLong()
        volatile long firstDispatchNanos
        volatile long firstQuotaNanos = -1L
        volatile Long lastHintMs = null
        volatile boolean exhausted = false
        volatile boolean closed = false
        volatile String terminal = null

        ActiveRequest(String token, String provider, String operation, String pageKind, long openedNanos) {
            this.token = token
            this.provider = provider
            this.operation = operation
            this.pageKind = pageKind
            this.openedNanos = openedNanos
            this.firstDispatchNanos = openedNanos
        }
    }

    private static long unionMillis(List<long[]> ranges) {
        if (!ranges) return 0L
        List<long[]> ordered = ranges.collect { [it[0], it[1]] as long[] }.sort { it[0] }
        long cursor = ordered[0][0]
        long end = ordered[0][1]
        long nanos = 0L
        ordered.each { long[] range ->
            if (range[0] > end) {
                nanos += Math.max(0L, end - cursor)
                cursor = range[0]
                end = range[1]
            } else {
                end = Math.max(end, range[1])
            }
        }
        nanos += Math.max(0L, end - cursor)
        TimeUnit.NANOSECONDS.toMillis(nanos)
    }

    private static String classify(Throwable failure) {
        String classification = failure?.hasProperty('classification') ? failure.classification?.toString() : null
        if (classification == 'RATE_LIMIT') return 'rate_limit'
        if (classification == 'TIMEOUT') return 'timeout'
        if (classification == 'TRANSPORT') return 'transport'
        if (classification == 'INTERRUPTED' || failure instanceof InterruptedException) return 'interrupted'
        if (classification == 'AUTHENTICATION') return 'authentication'
        if (classification in ['CONTENT', 'SCHEMA', 'MALFORMED_RESPONSE']) return 'response_processing'
        'unknown'
    }
}

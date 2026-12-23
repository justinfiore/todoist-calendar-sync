package todoistcaldavsync.planner

import groovy.json.JsonOutput
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import todoistcaldavsync.planner.domain.*
import todoistcaldavsync.planner.ai.AssistanceResult
import todoistcaldavsync.planner.ai.LlmError
import todoistcaldavsync.planner.ai.LlmErrorClass
import todoistcaldavsync.planner.feedback.DeadlineRiskReplyHandler
import todoistcaldavsync.planner.feedback.DeadlineRiskReplyWiring
import todoistcaldavsync.planner.feedback.RegexFeedbackEngine
import todoistcaldavsync.planner.messaging.*
import todoistcaldavsync.planner.recurrence.TodoistItemsPoller
import todoistcaldavsync.planner.state.ConversationRecord
import todoistcaldavsync.planner.state.ConversationStore
import todoistcaldavsync.planner.observability.RunDiagnostics
import todoistcaldavsync.planner.state.CalendarRunJournal
import todoistcaldavsync.planner.state.DeliveryLedger

import java.time.Duration
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import java.util.function.Supplier

/** Long-running multi-horizon planning and feedback lifecycle. */
final class SmartPlannerDaemon implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(SmartPlannerDaemon)
    private final ProductionPlannerOrchestrator orchestrator
    private final ProductionIntegrationConfig config
    private final MessagingSurface surface
    private final ConversationStore conversations
    private final RegexFeedbackEngine regexFeedback
    private final Supplier<Instant> clock
    private final ScheduledExecutorService scheduler
    private final ScheduledExecutorService calendarTimer
    private final ExecutorService proposalWorkers
    private final boolean ownsProposalWorkers
    private final Map<String, AtomicBoolean> running = new ConcurrentHashMap<>()
    private final Map<String, AtomicBoolean> pending = new ConcurrentHashMap<>()
    private final Map<String, Integer> retryAttempts = new ConcurrentHashMap<>()
    private final Map<String, Map> runtimeStatus = new ConcurrentHashMap<>()
    private final AtomicBoolean started = new AtomicBoolean(false)
    private final AtomicBoolean closed = new AtomicBoolean(false)
    private final Set<Thread> activeAiRequests = ConcurrentHashMap.newKeySet()
    private final Set<Thread> activeEvents = ConcurrentHashMap.newKeySet()
    private final Set<Thread> activeProposals = ConcurrentHashMap.newKeySet()
    private final Set<String> scheduledRetries = ConcurrentHashMap.newKeySet()
    private volatile Throwable fatalFailure
    private final ReentrantLock mutationLock = new ReentrantLock()
    private final Set<String> allowedActors
    private DeadlineRiskReplyHandler deadlineRiskHandler
    private CalendarRunJournal calendarJournal

    SmartPlannerDaemon(ProductionPlannerOrchestrator orchestrator,
                       MessagingSurface surface,
                       Supplier<Instant> clock = { Instant.now() },
                       ScheduledExecutorService scheduler = null,
                       ConversationStore conversationStore = null,
                       ExecutorService proposalExecutor = null) {
        if (orchestrator == null || surface == null) throw new IllegalArgumentException('orchestrator and messaging surface are required')
        this.orchestrator = orchestrator
        this.config = orchestrator.integrationConfig
        this.surface = surface
        this.clock = clock ?: ({ Instant.now() } as Supplier<Instant>)
        this.scheduler = scheduler ?: Executors.newScheduledThreadPool(
            Math.max(2, config.planningRuns().size())) { Runnable r ->
            Thread t = new Thread(r, 'smartplanner-daemon')
            t.daemon = false
            t
        }
        // Keep wall-clock admission live even when provider workers wait for the mutation lock.
        this.calendarTimer = scheduler ?: Executors.newSingleThreadScheduledExecutor { Runnable r ->
            new Thread(r, 'smartplanner-calendar-clock')
        }
        int proposalQueue = Math.max(1, config.planningRuns().size())
        if (proposalExecutor != null) {
            this.proposalWorkers = proposalExecutor
            this.ownsProposalWorkers = false
        } else {
            this.proposalWorkers = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(proposalQueue), { Runnable r ->
                    Thread t = new Thread(r, 'smartplanner-proposal')
                    t.daemon = false
                    t
                } as java.util.concurrent.ThreadFactory, new ThreadPoolExecutor.AbortPolicy())
            this.ownsProposalWorkers = true
        }
        this.conversations = conversationStore ?: new ConversationStore(config.deliveriesDir.resolve('conversations'))
        this.fallbackWorkLane = surface instanceof SlackSocketModeMessagingSurface ? null : new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(Math.max(1, config.slack.eventQueueCapacity as int)),
            { Runnable r -> new Thread(r, 'smartplanner-work') } as java.util.concurrent.ThreadFactory,
            new ThreadPoolExecutor.AbortPolicy())
        this.regexFeedback = new RegexFeedbackEngine(config.feedbackRules())
        this.allowedActors = Collections.unmodifiableSet(config.feedbackActors().collect { it.toString() } as Set)
        this.deadlineRiskHandler = DeadlineRiskReplyWiring.wire(orchestrator, config, { String thread, String text, String key ->
            safeReply(config.slack.channel, thread, text, key)
        }, { event, prior ->
            blockDeadlineRevision(deadlineReceipt(event.eventId), event.channelId, event.threadTs)
        }, { event, prior, Closure batch ->
            AtomicBoolean guard = running.get(prior.runName)
            String busy = 'A proposal is in progress; review the current proposal and send a new reply. No task was changed.'
            if (!guard.compareAndSet(false, true)) return [refusal: busy]
            try {
                withWriter {
                    if (calendarWorkPending(prior.runName)) return [refusal: busy]
                    if (closed.get() || !started.get() || !activeProposal(prior) || deadlineReceipt(event.eventId).deadlineConversation) {
                        return [refusal: 'The proposal changed; request a fresh review. No task was changed.']
                    }
                    def lease = orchestrator.applicationState.tryMutationLease()
                    if (!lease.present) return [refusal: 'Another write is in progress; review the current proposal and send a new reply. No task was changed.']
                    try { batch.call() }
                    finally { lease.get().call() }
                }
            } finally {
                guard.set(false)
                schedulePending(findRun(prior.runName))
            }
        })
        config.planningRuns().each {
            running[it.name.toString()] = new AtomicBoolean(false)
            pending[it.name.toString()] = new AtomicBoolean(false)
        }
    }

    void start() {
        RunDiagnostics.shared().enableLockOutput()
        RunDiagnostics.withMonitor('daemon_lifecycle_monitor', this, 'start') { startUnderMonitor() }
    }

    private void startUnderMonitor() {
        if (closed.get()) throw new IllegalStateException('daemon is closed')
        if (!started.compareAndSet(false, true)) return
        try {
            calendarJournal = new CalendarRunJournal(config.deliveriesDir)
            calendarJournal.activate(config.planningRuns(), config.slack.channel.toString(), clock.get())
            if (config.daemon.startupConnectivityCheck == true) {
                // Deliberately uncaught: configuration/authentication/provider startup failures fail fast.
                orchestrator.verifyConnectivity(clock.get())
            }
            if (surface instanceof SlackSocketModeMessagingSurface) {
                ((SlackSocketModeMessagingSurface) surface).onWorkCompletion(this.&signalRecoveryDrain as Runnable)
                ((SlackSocketModeMessagingSurface) surface).configureReview(this.&resolveReview)
            }
            surface.start(this.&handleEvent)
            calendarJournal.snapshot().revisions.each { id, revision ->
                if (revision.inFlight?.message) {
                    try { recoverCalendarReceipt(id.toString(), revision as Map) }
                    catch (ProposalRetryable deferred) { /* Recover the retained Deadline event first. */ }
                }
            }
            signalRecoveryDrain()
            config.planningRuns().each { Map run ->
                if (run.calendar) return
                long initialMillis = run.runOnStartup == true ? 0L : (run.initialDelay as Duration).toMillis()
                long intervalMillis = (run.interval as Duration).toMillis()
                runtimeStatus[run.name.toString()] = [state: 'SCHEDULED',
                    nextRunAt: clock.get().plusMillis(initialMillis).toString()]
                scheduler.scheduleWithFixedDelay({ safeScheduledRun(run) } as Runnable,
                    initialMillis, intervalMillis, TimeUnit.MILLISECONDS)
            }
            if (config.planningRuns().any { it.calendar } || calendarJournal.snapshot().revisions.any { id, revision -> revision.inFlight }) {
                scheduleCalendarCheck(0L)
            }
            if (config.sync.enabled == true) {
                runtimeStatus['sync'] = [state: 'SCHEDULED', nextRunAt: clock.get().toString()]
                scheduler.scheduleWithFixedDelay({ safeSyncPoll() } as Runnable, 0L,
                    (config.sync.interval as Duration).toMillis(), TimeUnit.MILLISECONDS)
            }
            if (orchestrator.plannerConfig.recurrence.enabled) {
                runtimeStatus['todoist-items'] = [state: 'SCHEDULED', nextRunAt: clock.get().toString()]
                scheduler.scheduleWithFixedDelay({ safeItemsPoll() } as Runnable, 0L,
                    TodoistItemsPoller.POLL_INTERVAL.toMillis(), TimeUnit.MILLISECONDS)
            }
        } catch (Throwable failure) {
            try { close() } catch (Throwable cleanupFailure) { failure.addSuppressed(cleanupFailure) }
            throw failure
        }
    }

    /** Test/operator seam for a named run. Overlap is coalesced to one pending trigger. */
    ConversationRecord runNow(String runName, Map overrides = [:]) {
        Map run = findRun(runName)
        if (calendarWorkPending(runName)) {
            pending.computeIfAbsent(runName) { new AtomicBoolean(false) }.set(true)
            return null
        }
        AtomicBoolean guard = running.computeIfAbsent(run.name.toString()) { new AtomicBoolean(false) }
        if (!guard.compareAndSet(false, true)) {
            pending.computeIfAbsent(run.name.toString()) { new AtomicBoolean(false) }.set(true)
            runtimeStatus[run.name.toString()] = [state: 'COALESCED', at: clock.get().toString()]
            return null
        }
        try {
            if (calendarWorkPending(runName)) {
                pending[runName].set(true)
                return null
            }
            return inProposalWorker { planAndPublish(run, latestForRun(runName), overrides ?: [:], 'manual') }
        } catch (Throwable failure) {
            runtimeStatus[run.name.toString()] = [state: 'FAILED', at: clock.get().toString(), error: safeError(failure)]
            throw failure
        } finally {
            guard.set(false)
            schedulePending(run)
        }
    }

    Map statusSnapshot() {
        Map copy = [:]
        config.planningRuns().each { run ->
            String name = run.name.toString()
            copy[name] = new LinkedHashMap(runtimeStatus[name] ?: [state: 'WAITING'])
            copy[name].active = running[name]?.get() == true
            copy[name].pending = pending[name]?.get() == true
            if (run.calendar && calendarJournal != null) {
                String revisionId = CalendarPlanningSchedule.revision(CalendarPlanningSchedule.canonical(run, config.slack.channel.toString()))
                Map revision = calendarJournal.snapshot().revisions[revisionId] as Map
                Instant anchor = clock.get()
                String admittedAt = (revision?.inFlight?.occurrence ?: revision?.last?.occurrence)?.instant
                if (admittedAt && Instant.parse(admittedAt).isAfter(anchor)) anchor = Instant.parse(admittedAt)
                Map next = CalendarPlanningSchedule.next(run.calendar as Map, anchor)
                copy[name].putAll([trigger: 'calendar', timezone: run.calendar.timezone.toString(),
                    nextCalendarRunAt: next.instant, nextCalendarLocal: next.local, nextCalendarOffset: next.offset,
                    lastOccurrence: revision?.last, skippedCount: revision?.skippedCount ?: 0,
                    skippedRange: revision?.skippedRange, pendingOccurrence: revision?.pending,
                    occurrence: revision?.inFlight?.occurrence, retryAt: revision?.inFlight?.retryAt,
                    retryAttempt: revision?.inFlight?.attempt ?: 0,
                    possibleDuplicate: (revision?.inFlight ?: revision?.last)?.possibleDuplicate ?: false,
                    uncertainAttempt: (revision?.inFlight ?: revision?.last)?.uncertainAttempt,
                    deliveryKey: (revision?.inFlight ?: revision?.last)?.deliveryKey])
                if (revision?.inFlight) copy[name].state = revision.inFlight.state
            }
        }
        if (calendarJournal != null) copy.calendarRecovery = calendarJournal.snapshot().revisions.findAll { id, revision -> revision.inFlight }
            .collectEntries { id, revision -> [(id): [runName: revision.config.name,
                occurrence: revision.inFlight.occurrence, state: revision.inFlight.state,
                retryAt: revision.inFlight.retryAt, attempt: revision.inFlight.attempt,
                possibleDuplicate: revision.inFlight.possibleDuplicate ?: false,
                uncertainAttempt: revision.inFlight.uncertainAttempt, deliveryKey: revision.inFlight.deliveryKey]] }
        if(runtimeStatus.ai!=null)copy.ai=new LinkedHashMap(runtimeStatus.ai)
        ['sync', 'todoist-items', 'calendar'].each { if (runtimeStatus[it] != null) copy[it] = new LinkedHashMap(runtimeStatus[it]) }
        copy.slackRecovery = [retainedRequests: conversations.recoverableEventPayloads().size(),
            retryTimerScheduled: recoveryTimerScheduled.get()]
        Map live = RunDiagnostics.shared().liveSnapshot()
        if (live) copy.diagnostics = live.collect { id, row ->
            [run_id: row.run_id, phase: row.phase, elapsed_ms: row.elapsed_ms, checked: row.checked,
             total: row.total, coverage: row.coverage,
             google_in_flight: row.providers?.google_calendar?.in_flight ?: 0,
             todoist_in_flight: row.providers?.todoist?.in_flight ?: 0]
        }
        copy.authorities = [forwardSync: config.sync.enabled == true,
            reverseSync: config.sync.enabled == true && orchestrator.plannerConfig.calendarWritebackEnabled,
            lifecycle: orchestrator.plannerConfig.recurrence.enabled, planningRuns: config.planningRuns().size(),
            planMode: orchestrator.plannerConfig.mode]
        Collections.unmodifiableMap(copy)
    }

    void handleEvent(MessagingEvent event) {
        processEvent(event, !(surface instanceof SlackSocketModeMessagingSurface))
    }

    private void processEvent(MessagingEvent event, boolean signalOnExit) {
        if (!started.get() || closed.get()) return
        Thread current = Thread.currentThread()
        boolean outermost = activeEvents.add(current)
        try {
            if (SlackSocketModeMessagingSurface.informationalCommand(event)) handleOwnedEvent(event)
            else withScope('feedback', 'manual', 1) { handleOwnedEvent(event) }
        }
        finally {
            if (outermost) {
                activeEvents.remove(current)
                if (signalOnExit) signalRecoveryDrain()
            }
        }
    }

    private void handleOwnedEvent(MessagingEvent event) {
        if (!started.get() || closed.get() || event == null || event.bot || !event.channelId || event.channelId != config.slack.channel) return
        if (event.review.intent == 'preview') {
            // Interpretation grants no authority. Retain only the validated interpretation, never the raw prompt.
            previewReviewFeedback(event)
            return
        }
        Map payload = [eventId: event.eventId, type: event.type, actorId: event.actorId,
            channelId: event.channelId, messageTs: event.messageTs, threadTs: event.threadTs,
            text: event.text, bot: event.bot, review: event.review]
        if (!conversations.claimEvent(event.eventId, event.channelId, event.messageTs, clock.get(), payload)) return
        boolean completed = false
        String waitingRun = null
        try {
            if (!allowedActors.contains(event.actorId)) {
                if (event.rootThreadTs()) safeReply(event.channelId, event.rootThreadTs(), 'You are not authorized to control SmartPlanner.', "unauthorized:${event.eventId}")
                completed = true
                return
            }
            if (event.isCommand()) {
                List<String> tokens = (event.text ?: '').trim().split(/\s+/) as List<String>
                if (tokens.size() > 1 && tokens[0].equalsIgnoreCase('replan') && calendarWorkPending(tokens[1])) {
                    waitingRun = tokens[1]
                    return // Retain the inbound payload as PENDING until scheduled publication finishes.
                }
                handleCommand(event)
                completed = true
                return
            }
            if (!event.threadTs) {
                completed = true
                return // feedback is thread-only
            }
            ConversationRecord conversation = conversations.find(event.channelId, event.threadTs)
            if (event.review) {
                handleReviewIntent(event, conversation)
                completed = true
                return
            }
            if (event.text.trim().toLowerCase(Locale.ROOT).startsWith('details ')) {
                List<String> parts = event.text.trim().split(/\s+/) as List<String>
                Map retained = parts.size() == 3 ? conversations.reviewByCandidate(event.channelId, event.threadTs, parts[1], parts[2]) : null
                if (retained && resolveReview(retained.reference.toString(), event.actorId, event.channelId, event.threadTs)) {
                    deliverReviewText(event, retained)
                } else safeReply(event.channelId, event.threadTs, 'Candidate detail is unavailable or its identity does not match.', "details-refused:${event.eventId}")
                completed = true
                return
            }
            Map deadlineReceipt = deadlineReceipt(event.eventId)
            if (deadlineReceipt.refusal) {
                if (deadlineReceipt.actorId != event.actorId || deadlineReceipt.channelId != event.channelId ||
                    deadlineReceipt.threadTs != event.threadTs) {
                    throw new IllegalStateException('Deadline refusal binding is missing or changed')
                }
                PublishedMessage result = surface.reply(event.channelId, event.threadTs, deadlineReceipt.refusal.toString(),
                    "deadline-result:${event.eventId}")
                if (result == null || !result.delivered()) throw new IllegalStateException('Deadline refusal delivery failed')
                completed = true
                return
            }
            if (deadlineReceipt.deadlineConversation instanceof Map) {
                ConversationRecord original = ConversationRecord.fromMap(deadlineReceipt.deadlineConversation as Map)
                if (deadlineReceipt.actorId != event.actorId || original.channelId != event.channelId ||
                    original.threadTs != event.threadTs) {
                    throw new IllegalStateException('Deadline result binding is missing or changed')
                }
                withWriter {
                    blockDeadlineRevision(deadlineReceipt, event.channelId, event.threadTs)
                }
                PublishedMessage result = surface.reply(event.channelId, event.threadTs,
                    DeadlineRiskReplyHandler.outcomeText(
                        (deadlineReceipt.outcomes ?: []) as List, '', deadlineReceipt.plannedFields as Integer),
                    "deadline-result:${event.eventId}")
                if (result == null || !result.delivered()) throw new IllegalStateException('Deadline result delivery failed')
                publishDeadlineSuccessor(event, original)
                completed = true
                return
            }
            if (conversation == null || conversation.status != 'ACTIVE') {
                completed = true
                return
            }
            if (calendarWorkPending(conversation.runName) && regexFeedback.match(event.text)?.action == 'replan') {
                waitingRun = conversation.runName
                return
            }
            handleFeedback(event, conversation)
            completed = true
        } catch (PlanningRunBusy deferred) {
            waitingRun = deferred.runName
        } catch (ProposalRetryable deferred) {
            // A Deadline post-write receipt must remain recoverable. Requeue only
            // through the backed-off drain, not the SDK's immediate handler retry.
        } catch (IllegalArgumentException refused) {
            if (!event.review) throw refused
            reviewReceipt(event, "Review request refused: ${safeError(refused)}. No new authority was granted.", "review-refused:${event.eventId}")
            completed = true
        } catch (Throwable failure) {
            revisionReviewStatus(event, 'recovering',
                'Revision work did not finish. Its retained request will be reconciled; check the proposal thread for recovery or a result. Nothing applied by this request.')
            if (event.review) safeReply(event.channelId, event.threadTs,
                'Review work did not finish. Its retained intent will be reconciled; no successful revision or application is implied. Use status or reopen review.',
                "review-interrupted:${event.eventId}")
            throw failure
        } finally {
            if (completed) conversations.completeEvent(event.eventId, clock.get())
            else {
                if (waitingRun) conversations.releaseEvent(event.eventId, null, waitingRun)
                else {
                    conversations.releaseEvent(event.eventId, recoveryGeneration.get())
                    scheduleRecoveryRetry()
                }
            }
        }
    }

    private Message reviewDelivery(Message complete, ConversationRecord previous = null) {
        if (!(surface instanceof SlackSocketModeMessagingSurface) || !complete.metadata.reviewFacts) return complete
        Map retained = conversations.retainReview(complete.toMap(), previous?.proposalId)
        SlackReviewViews.brief(Message.fromMap(retained.message as Map), retained.reference.toString())
    }

    /** Retained snapshots only. No writer guard, provider reads, inference or scheduling on this path. */
    Map resolveReview(String reference, String actor, String channel, String thread) {
        if (!allowedActors.contains(actor) || channel != config.slack.channel) return null
        Map retained = conversations.review(reference)
        if (!retained?.activated || retained.channelId != channel || retained.threadTs != thread) return null
        Message message = Message.fromMap(retained.message as Map)
        Plan plan = orchestrator.planStore.load(message.planId)
        if (!plan || plan.version != message.planVersion || PlanHash.compute(plan) != message.planHash ||
            Proposal.fromPlan(plan).id != message.proposalId) return null
        ConversationRecord current = conversations.find(channel, thread)
        String status = current?.planHash == message.planHash && current?.proposalId == message.proposalId ? current.status : 'SUPERSEDED'
        Map predecessor = conversations.reviewPredecessor(retained)
        Map comparison = [available: false]
        if (predecessor) {
            Plan old = orchestrator.planStore.load(predecessor.message.planId.toString())
            if (old && old.version == predecessor.message.planVersion && PlanHash.compute(old) == predecessor.message.planHash &&
                Proposal.fromPlan(old).id == predecessor.message.proposalId)
                comparison = ReviewComparison.compare(predecessor.message.metadata.reviewFacts as Map, message.metadata.reviewFacts as Map)
        }
        ConversationRecord latestConversation = current ? latestForRun(current.runName) : null
        Map latest = latestConversation ? conversations.reviewByCandidate(latestConversation.channelId, latestConversation.threadTs,
            latestConversation.proposalId, latestConversation.planHash) : null
        new LinkedHashMap(retained) + [status: status, comparison: comparison,
            latestReference: latest?.reference != reference ? latest?.reference : null,
            latestChannel: latest?.channelId, latestThread: latest?.threadTs]
    }

    private void deliverReviewText(MessagingEvent event, Map retained) {
        String key = "review-details:${retained.reference}"
        Map delivered = conversations.reviewWork(key)
        if (delivered.messageTs) {
            safeReply(event.channelId, event.threadTs,
                "Complete text for `${retained.message.proposalId}` is already in this thread: https://slack.com/archives/${event.channelId}/p${delivered.messageTs.toString().replace('.', '')}",
                "details-reference:${event.eventId}")
            return
        }
        Message complete = Message.fromMap(retained.message as Map).withDeliveryKey(key, [threadTs: event.threadTs])
        PublishedMessage sent = surface.publishProposal(complete)
        if (!sent?.delivered() || sent.channelId != event.channelId || sent.threadTs != event.threadTs)
            throw new IllegalStateException('Full-text delivery incomplete; retry resumes the same candidate pages')
        conversations.reviewWork(key, [messageTs: sent.messageTs])
    }

    private void previewReviewFeedback(MessagingEvent event) {
        if (!(surface instanceof SlackSocketModeMessagingSurface)) return
        Map retained = resolveReview(event.review.reference?.toString(), event.actorId, event.channelId, event.threadTs)
        if (!retained || retained.status != 'ACTIVE') return
        ConversationRecord conversation = conversations.find(event.channelId, event.threadTs)
        previewTemporaryFeedback(event, conversation)
    }

    /** Both command and popup feedback preview the same exact-candidate interpretation. */
    private void previewTemporaryFeedback(MessagingEvent event, ConversationRecord conversation) {
        def socket = event.review.intent == 'preview' && surface instanceof SlackSocketModeMessagingSurface
            ? (SlackSocketModeMessagingSurface) surface : null
        String correlation = "review-${event.eventId}"
        String workKey = "review-interpretation:${event.eventId}"
        String stage = 'INTERPRETING'
        String refusalReason
        try {
            withWriter('review_interpretation_start') {
                ConversationRecord current = conversations.find(event.channelId, event.threadTs)
                if (!activeProposal(conversation)) throw new IllegalArgumentException('The proposal changed; request fresh review')
                if (current.pendingConfirmation.confirmedAt) throw new IllegalArgumentException('A confirmed revision is already running')
                // A failed replacement must not leave an older interpretation available for accidental confirmation.
                if (current.pendingConfirmation) conversations.save(current.withPendingConfirmation([:], clock.get()))
            }
            def match = regexFeedback.match(event.text)
            Map pending
            String interpretation
            if (match?.action == 'replan' && (match.overrides || !match.captures.feedback)) {
                Plan plan = orchestrator.planStore.load(conversation.planId)
                Map normalized = validateOverrides(plan, match.overrides ?: [:])
                String contentHash = java.security.MessageDigest.getInstance('SHA-256')
                    .digest(JsonOutput.toJson([conversation.planHash, normalized, event.eventId]).getBytes('UTF-8')).encodeHex().toString()
                pending = [kind: 'deterministic_review', action: 'replan', actor: event.actorId,
                    planId: conversation.planId, planHash: conversation.planHash, contentHash: contentHash,
                    overrides: normalized, expiresAt: clock.get().plusSeconds(900).toString()]
                interpretation = "Supported deterministic replan. Temporary overrides: ${JsonOutput.toJson(match.overrides)}.\n\n" +
                    "Scope: this planning run's next candidate only.\n\n" +
                    "Confirmation expires: ${SlackReviewViews.formatTime(pending.expiresAt, orchestrator.plannerConfig.timezone.id)}.\n" +
                    "Timezone: ${orchestrator.plannerConfig.timezone.id}.\n\nAcceptance may have no schedule effect."
            } else {
                if (!orchestrator.plannerConfig.ai.enabled) throw new IllegalArgumentException('AI is disabled; that request has no supported deterministic interpretation')
                def suggestion = aiSuggestion(conversation.planId, 'temporary_planning_overrides', correlation, event.text)
                Map audit = suggestion instanceof AssistanceResult ? (suggestion.audit?.toMap() ?: [:]) : [:]
                // Retain only the existing metadata receipt, never model text, prompts or credentials.
                audit = audit.findAll { k, v -> !(k in ['promptTokens', 'completionTokens']) }
                def error = suggestion?.error
                conversations.reviewWork(workKey, [correlationId: correlation, audit: audit,
                    errorClass: error?.errorClass?.name(), reasonCode: error?.reasonCode,
                    statusCode: error?.statusCode,
                    outcome: !suggestion?.accepted ? 'REJECTED' : (!suggestion.bundle?.suggestions ? 'EMPTY' : 'ACCEPTED')])
                LOG.info('smartplanner feedback_interpretation ' + JsonOutput.toJson([
                    correlationId: correlation, eventId: event.eventId, planId: conversation.planId,
                    accepted: suggestion?.accepted == true, suggestionCount: suggestion?.bundle?.suggestions?.size() ?: 0,
                    audit: audit, errorClass: error?.errorClass?.name(), reasonCode: error?.reasonCode]))
                if (!suggestion?.accepted) {
                    refusalReason = temporaryFeedbackError(error)
                    throw new IllegalArgumentException('interpretation rejected')
                }
                if (!suggestion.bundle?.suggestions) {
                    refusalReason = 'The AI returned a valid response with no temporary changes to confirm; try a specific task and duration, context, date bound or same-day time window'
                    throw new IllegalArgumentException('empty interpretation')
                }
                stage = 'PREPARING'
                pending = orchestrator.prepareAiPending(suggestion.bundle, conversation, event.eventId)
                Plan plan = orchestrator.planStore.load(conversation.planId)
                interpretation = SlackReviewViews.feedbackInterpretation(plan, suggestion.bundle.suggestions, pending,
                    orchestrator.plannerConfig.timezone.id)
                Map included = conversation.overrides.findAll { k, v -> k in ['priority_overrides', 'exclude_task_ids', 'freeze_task_ids', 'horizon'] }
                if (included) interpretation += "\nExisting deterministic settings explicitly included in this confirmation: ${JsonOutput.toJson(included)}"
            }
            stage = 'SAVING'
            withWriter('review_interpretation') {
                if (!activeProposal(conversation) || conversations.find(event.channelId, event.threadTs).pendingConfirmation.confirmedAt)
                    throw new IllegalArgumentException('The proposal changed; request fresh review')
                conversations.save(conversation.withPendingConfirmation(pending, clock.get()))
            }
            LOG.info('smartplanner feedback_confirmation_ready ' + JsonOutput.toJson([
                correlationId: correlation, eventId: event.eventId, planId: conversation.planId,
                kind: pending.kind, expiresAt: pending.expiresAt]))
            String confirmation = socket ? 'Confirm Generate revision in this popup; reopening requires a fresh interpretation.' :
                "Reply with a configured replan phrase in this proposal thread, or run `${config.slack.command ?: '/smartplanner'} replan ${conversation.runName}` without feedback, to confirm this interpretation."
            safeReply(event.channelId, event.threadTs, interpretation + '\nNothing applied. ' + confirmation,
                "review-interpretation:${event.eventId}")
            socket?.reviewResult(event, [screen: 'confirm_feedback', interpretation: interpretation, confirmationHash: pending.contentHash])
        } catch (Throwable failure) {
            String reasonCode = 'interpretation_failed'
            if (!refusalReason) {
                switch (failure.message) {
                    case 'AI is disabled; that request has no supported deterministic interpretation':
                        refusalReason = 'AI is disabled; that request has no supported deterministic interpretation'
                        reasonCode = 'disabled'; break
                    case 'A confirmed revision is already running':
                        refusalReason = 'A confirmed revision is already running'; reasonCode = 'revision_running'; break
                    case 'stale suggestion plan or range':
                        refusalReason = 'The candidate or planning range is stale; open the latest candidate and request fresh review'
                        reasonCode = 'stale_plan_or_range'; break
                    case 'override must cover the exact reviewed planning range':
                        refusalReason = 'The suggested changes do not cover the exact reviewed planning range; request fresh review'
                        reasonCode = 'range_mismatch'; break
                    case 'no validated task override is ready':
                        refusalReason = 'The interpretation is no longer valid or has expired; request fresh review'
                        reasonCode = 'invalid_or_expired'; break
                    case 'The proposal changed; request fresh review':
                        refusalReason = 'The candidate changed; open the latest candidate and request fresh review'
                        reasonCode = 'candidate_changed'; break
                    case 'Temporary not-after must be later than not-before':
                        refusalReason = 'The interpreted date bounds conflict: the latest end must be later than the earliest start'
                        reasonCode = 'conflicting_date_bounds'; break
                    default:
                        refusalReason = stage == 'PREPARING' ? 'The interpretation could not be bound to this candidate and planning range; request fresh review' :
                            'Temporary feedback could not be prepared safely; request fresh review'
                }
                conversations.reviewWork(workKey, [outcome: 'REFUSED', reasonCode: reasonCode])
            }
            conversations.reviewWork(workKey, [correlationId: correlation, stage: stage])
            LOG.warn('smartplanner feedback_preview_refused ' + JsonOutput.toJson([
                correlationId: correlation, eventId: event.eventId, planId: conversation.planId,
                stage: stage, reasonCode: reasonCode]))
            String refusal = "Temporary feedback was not accepted: ${refusalReason}. Reference: ${correlation}. No source fields or Calendar entries changed."
            safeReply(event.channelId, event.threadTs, refusal, "review-refused:${event.eventId}")
            socket?.reviewResult(event, [screen: 'feedback', notice: refusal])
        }
    }

    private String temporaryFeedbackError(LlmError error) {
        if (error?.reasonCode == 'response_incomplete') {
            return 'The AI stopped before completing your feedback interpretation. Your feedback is still here; select Preview interpretation to try again'
        }
        if (error?.reasonCode == 'stream_interrupted_before_completion') {
            return 'The connection to the AI ended before the interpretation finished. Your feedback is still here; select Preview interpretation to try again'
        }
        if (error?.reasonCode == 'response_stream_too_large') {
            return "The AI response stream exceeded its ${orchestrator.plannerConfig.ai.maxStreamBytes}-byte transport limit, including stream metadata; " +
                'the feedback JSON was not validated; no automatic retry was made'
        }
        if (error?.reasonCode == 'structured_response_too_large') {
            return "The AI feedback JSON exceeded its ${orchestrator.plannerConfig.ai.maxResponseBytes}-byte limit; no automatic retry was made"
        }
        switch (error?.errorClass) {
            case LlmErrorClass.AUTHENTICATION: return 'AI authentication failed; check the configured credentials'
            case LlmErrorClass.ENTITLEMENT: return 'The AI account does not have the required access'
            case LlmErrorClass.RATE_LIMITED: return 'The AI provider rate or usage limit was reached; no automatic retry was made'
            case LlmErrorClass.TIMEOUT: return 'The AI request timed out; no automatic retry was made'
            case LlmErrorClass.CONFIGURATION: return 'The AI configuration does not support this request'
            case LlmErrorClass.DISABLED: return 'AI is disabled'
            case LlmErrorClass.REQUEST_TOO_LARGE: return 'The planning context exceeds the AI request size limit'
            case LlmErrorClass.RESPONSE_TOO_LARGE: return 'The AI response exceeds the supported size limit'
            case LlmErrorClass.SCHEMA_REJECTED: return 'The AI response failed schema or semantic validation'
            case LlmErrorClass.MALFORMED_JSON: return 'The AI response was not valid structured JSON'
            case LlmErrorClass.CORRELATION_MISMATCH: return 'The AI response did not match this request'
            case LlmErrorClass.UNSAFE_OUTPUT: return 'The AI response contained unsupported or unsafe actions'
            case LlmErrorClass.COMPATIBILITY: return 'The AI provider is incompatible with this request'
            case LlmErrorClass.TRANSPORT: return 'The AI provider could not be reached reliably'
            case LlmErrorClass.HTTP_STATUS: return 'The AI provider rejected the request'
            default: return 'The AI request failed without a supported interpretation'
        }
    }

    private void handleReviewIntent(MessagingEvent event, ConversationRecord current) {
        Map retained = resolveReview(event.review.reference?.toString(), event.actorId, event.channelId, event.threadTs)
        if (!retained) return
        if (event.review.intent in ['details', 'full_text']) { deliverReviewText(event, retained); return }
        Map work = conversations.reviewWork(event.eventId)
        if (work.result) {
            if (work.resultingStatus && retained.status == 'ACTIVE') withWriter {
                if (activeProposal(current)) conversations.save(current.withStatus(work.resultingStatus.toString(), clock.get()))
            }
            reviewReceipt(event, work.result.toString(), "review-result:${event.eventId}", 'complete')
            refreshReviewRoot(conversations.find(event.channelId, event.threadTs))
            return
        }
        if (work.next && work.prior) {
            finishRevision(event, ConversationRecord.fromMap(work.prior as Map), work)
            return
        }
        if (retained.status != 'ACTIVE') {
            reviewReceipt(event, 'This candidate is no longer active. No action was taken; open the latest candidate explicitly.', "review-stale:${event.eventId}")
            return
        }
        if (event.review.intent == 'apply') { applyReview(event, current); return }
        if (event.review.intent != 'generate') return
        Map pending = current.pendingConfirmation
        if (!pending.contentHash || pending.contentHash != event.review.confirmationHash ||
            !Instant.parse(pending.expiresAt.toString()).isAfter(clock.get())) {
            if (pending.contentHash == event.review.confirmationHash && pending.expiresAt &&
                !Instant.parse(pending.expiresAt.toString()).isAfter(clock.get())) withWriter {
                ConversationRecord fresh = conversations.find(event.channelId, event.threadTs)
                if (activeProposal(current) && fresh.pendingConfirmation.contentHash == pending.contentHash)
                    conversations.save(fresh.withPendingConfirmation([:], clock.get()))
            }
            reviewReceipt(event, 'That interpretation expired or changed. Request and confirm a fresh interpretation.', "review-expired:${event.eventId}")
            return
        }
        if (pending.kind == 'deterministic_review' && pending.actor != event.actorId)
            throw new IllegalArgumentException('That interpretation belongs to another reviewer; request your own interpretation')
        reviewReceipt(event, 'Revision request accepted. Generating a candidate; nothing applied. Closing review does not cancel this request.',
            "review-accepted:${event.eventId}", 'generating')
        if (pending.kind == 'deterministic_review') {
            replanInThread(event, current, pending.overrides as Map)
        } else {
            // Existing exact AI confirmation and retained successor identity; never reuse predecessor authority.
            MessagingEvent confirm = new MessagingEvent(eventId: event.eventId, type: event.type, actorId: event.actorId,
                channelId: event.channelId, threadTs: event.threadTs, text: '', review: event.review)
            handleFeedback(confirm, current)
        }
    }

    private void applyReview(MessagingEvent event, ConversationRecord candidate) {
        String result = withWriter {
            requireOpenPublication()
            if (!activeProposal(candidate)) throw new IllegalArgumentException('The proposal changed before confirmation')
            if (candidate.overrides.deadlinePolicyIdentity != todoistcaldavsync.planner.scheduling.DeadlinePolicy.from(orchestrator.plannerConfig).identity())
                throw new IllegalArgumentException('Deadline policy changed; request a fresh proposal')
            Map work = conversations.reviewWork(event.eventId)
            def decisions = new todoistcaldavsync.planner.state.DecisionStore(config.decisionsDir)
            def decision = decisions.listForCorrelation(event.eventId).find { it.status == 'ACCEPTED' && it.action == 'APPROVE' &&
                it.actorId == event.actorId && it.planId == candidate.planId && it.planHash == candidate.planHash }
            if (!decision) {
                def parsed = orchestrator.feedback(candidate.planId, "approve ${candidate.proposalId} ${candidate.planHash}", event.actorId, event.eventId)
                if (!parsed.accepted || !parsed.approval) throw new IllegalArgumentException(parsed.message ?: 'Approval refused')
                decision = parsed.decision
            }
            String outcome
            def applicationReceipt
            if (work.state == 'APPLYING') {
                applicationReceipt = new todoistcaldavsync.planner.state.ApplicationStateStore(config.applicationsDir).listReceipts().find {
                    it.planHash == candidate.planHash && it.approvalId == decision.toApproval().id }
                outcome = applicationReceipt ? MessagingService.ApplyDecisionResult.fromReceipt(applicationReceipt, decision).status.name() : 'UNKNOWN'
            } else {
                conversations.reviewWork(event.eventId, [state: 'APPLYING', decisionId: decision.id])
                def applied = orchestrator.applyDecision(candidate.planId, decision.id)
                outcome = applied.status.name()
                applicationReceipt = applied.receipt
            }
            String text = "Application outcome: `${outcome}` for revision ${candidate.iteration}. " +
                "${(candidate.overrides.deadlineRisks ?: []).size()} unresolved Deadline risks remain. " +
                (outcome == 'APPLIED' ? 'Application does not resolve these risks.' : 'Application is incomplete or unverified; no automatic retry is authorized. Inspect the application receipt.')
            if (applicationReceipt) {
                text += "\nReceipt `${applicationReceipt.id}`: Calendar item outcomes ${applicationReceipt.items.countBy { it.calendarStatus?.wire ?: 'unavailable' }}; " +
                    "Todoist item outcomes ${applicationReceipt.items.countBy { it.todoistStatus?.wire ?: 'unavailable' }}."
                if (applicationReceipt.errors) text += "\n${safeError(new IllegalStateException(applicationReceipt.errors.join('; ')))}"
            } else text += '\nNo verified application receipt is available.'
            String status = outcome == 'APPLIED' ? 'APPLIED' : 'APPLY_' + outcome
            conversations.reviewWork(event.eventId, [state: 'COMPLETE', result: text, resultingStatus: status])
            conversations.save(candidate.withStatus(status, clock.get()))
            text
        }
        reviewReceipt(event, result, "review-result:${event.eventId}")
        refreshReviewRoot(conversations.find(event.channelId, event.threadTs))
    }

    private void reviewReceipt(MessagingEvent event, String text, String key, String revisionPhase = 'refused') {
        PublishedMessage sent = surface.reply(event.channelId, event.threadTs, text, key)
        if (!sent?.delivered() || sent.channelId != event.channelId || sent.threadTs != event.threadTs)
            throw new IllegalStateException('Shared review receipt is incomplete; retain the intent for recovery')
        revisionReviewStatus(event, revisionPhase, text)
    }

    private void revisionReviewStatus(MessagingEvent event, String phase, String text) {
        if (event.review.intent != 'generate' || !(surface instanceof SlackSocketModeMessagingSurface)) return
        try {
            ((SlackSocketModeMessagingSurface) surface).reviewResult(event,
                [screen: 'revision_status', revisionPhase: phase, revisionMessage: text])
        } catch (Throwable ignored) { /* presentation cannot change durable revision work */ }
    }

    private void refreshReviewRoot(ConversationRecord current) {
        if (!(surface instanceof SlackSocketModeMessagingSurface)) return
        Map retained = conversations.reviewByCandidate(current.channelId, current.threadTs, current.proposalId, current.planHash)
        if (!retained) return
        try { ((SlackSocketModeMessagingSurface) surface).refreshReview(Message.fromMap(retained.message as Map),
            retained.reference.toString(), current.channelId, current.threadTs, current.status) }
        catch (Throwable ignored) { /* confirmed successor and outcome receipts remain reachable */ }
    }

    private void handleCommand(MessagingEvent event) {
        List<String> tokens = (event.text ?: '').trim().split(/\s+/).findAll { it } as List<String>
        String verb = tokens ? tokens[0].toLowerCase(Locale.ROOT) : 'help'
        String requestThread = event.rootThreadTs()
        boolean informational = SlackSocketModeMessagingSurface.informationalCommand(event)
        if (!requestThread) {
            PublishedMessage receipt = safeReply(event.channelId, null,
                "${config.slack.appName} is handling your request.", "command-root:${event.eventId}")
            requestThread = receipt?.threadTs
        }
        // Optional working-status I/O can stall before a usable reply. Informational
        // commands skip it; the substantive reply is the result.
        if (requestThread && !informational) safeStatus(event.channelId, requestThread)
        try {
            switch (verb) {
                case 'plan':
                    List<String> requested = tokens.size() > 1
                        ? [tokens[1]] : config.planningRuns()*.name.collect { it.toString() }
                    List<ConversationRecord> results = requested.collect { runNow(it) }.findAll { it != null }
                    safeReply(event.channelId, requestThread,
                        results ? "Published ${results.size()} proposal(s): ${results.collect { "`${it.runName}` `${it.proposalId}`" }.join(', ')}."
                            : 'Requested planning work was already active; duplicate trigger coalesced.',
                        "command-result:${event.eventId}")
                    break
                case 'replan':
                    if (tokens.size() < 2) throw new IllegalArgumentException('Usage: replan RUN_NAME [feedback]')
                    String replanName = tokens[1]
                    ConversationRecord active = latestForRun(replanName)
                    if (active == null || active.status != 'ACTIVE') {
                        throw new IllegalArgumentException("No active proposal for planning run '${replanName}'")
                    }
                    String feedback = tokens.size() > 2 ? tokens.subList(2, tokens.size()).join(' ') : ''
                    MessagingEvent synthetic = new MessagingEvent(eventId: "${event.eventId}:replan", type: 'thread_reply',
                        actorId: event.actorId, channelId: active.channelId, messageTs: event.messageTs,
                        threadTs: active.threadTs, text: feedback ?: 'replan')
                    if (feedback) {
                        previewTemporaryFeedback(synthetic, active)
                        safeReply(event.channelId, requestThread,
                            "Feedback review posted in the `${replanName}` proposal thread. No revision generated; follow its interpretation or refusal instructions.",
                            "command-replan:${event.eventId}")
                    } else {
                        if (active.pendingConfirmation) handleFeedback(synthetic, active, true)
                        else replanInThread(synthetic, active, [:])
                        safeReply(event.channelId, requestThread, active.pendingConfirmation ?
                            "Confirmation processed in the `${replanName}` proposal thread; check its revision or refusal receipt." :
                            "Replanned `${replanName}` in its proposal thread.", "command-replan:${event.eventId}")
                    }
                    break
                case 'status':
                    safeReply(event.channelId, requestThread, formatStatus(), "command-status:${event.eventId}")
                    break
                case 'help':
                    safeReply(event.channelId, requestThread,
                        "Commands: `plan [run-name]`, `replan run-name [feedback]`, `status`, `help`. Reply in a proposal thread to approve, reject, acknowledge, apply safe changes, or request replanning.",
                        "command-help:${event.eventId}")
                    break
                default:
                    safeReply(event.channelId, requestThread, "Unknown command `${verb}`. Try `help`.", "command-unknown:${event.eventId}")
            }
        } catch (Throwable t) {
            if (t instanceof PlanningRunBusy) throw t
            safeReply(event.channelId, requestThread, "Request failed safely: ${safeError(t)}", "command-error:${event.eventId}")
            // Busy writers and changed baselines are deferred work, not completed commands.
            // Let the owning event handler retain them for the existing recovery drain.
            if (!(t instanceof IllegalArgumentException)) throw t
        } finally {
            if (requestThread && !informational) safeClearStatus(event.channelId, requestThread)
        }
    }

    private void handleFeedback(MessagingEvent event, ConversationRecord conversation, boolean confirmReplan = false) {
        safeStatus(event.channelId, event.threadTs)
        try {
            RegexFeedbackEngine.FeedbackMatch match = regexFeedback.match(event.text)
            String action = confirmReplan || event.review.intent == 'generate' ? 'replan' : match?.action
            Map overrides = new LinkedHashMap(conversation.overrides ?: [:])
            if (match?.overrides) overrides.putAll(match.overrides)
            String structuredCommand = null

            if (conversation.pendingConfirmation.confirmedAt && action != 'replan') {
                safeReply(event.channelId, event.threadTs,
                    'An exact AI confirmation is already in progress. Resolve that intent before requesting another action.',
                    "feedback-confirm-in-progress:${event.eventId}")
                return
            }
            if (action != null && conversation.pendingConfirmation) {
                Map pending = conversation.pendingConfirmation
                if (action == 'replan' && pending.action == 'replan') {
                    if (pending.kind == 'deterministic_review') {
                        if (pending.actor != event.actorId || pending.planId != conversation.planId ||
                            pending.planHash != conversation.planHash || !Instant.parse(pending.expiresAt.toString()).isAfter(clock.get()))
                            throw new IllegalArgumentException('That interpretation belongs to another reviewer, changed or expired; request fresh review')
                        replanInThread(event, conversation, pending.overrides as Map)
                        return
                    }
                    ConversationRecord confirmed = withImmediateWriter('ai_confirmation') {
                        ConversationRecord current = conversations.find(event.channelId, event.threadTs)
                        if (!sameProposal(current, conversation, 'ACTIVE') ||
                            current.pendingConfirmation.contentHash != pending.contentHash) return null
                        ConversationRecord accepted = current.withPendingConfirmation(
                            orchestrator.confirmAiIntent(current, event.actorId), clock.get())
                        conversations.save(accepted)
                    }
                    if (confirmed == null) {
                        safeReply(event.channelId, event.threadTs,
                            'That confirmation has already resolved or its proposal changed; no additional revision was created.',
                            "feedback-confirm-resolved:${event.eventId}")
                        return
                    }
                    replanInThread(event, confirmed, confirmed.overrides, {
                        if (orchestrator.plannerConfig.routing == null) return orchestrator.previewConfirmedAi(confirmed, event.actorId)
                        prepareFromCurrentBaseline { Map baseline, Closure validate ->
                            orchestrator.previewConfirmedAi(confirmed, event.actorId, baseline, validate)
                        }
                    })
                    return
                }
                Instant expiresAt = Instant.parse(pending.expiresAt.toString())
                if (clock.get().isAfter(expiresAt) || pending.planId != conversation.planId ||
                    pending.planHash != conversation.planHash || pending.action != action) {
                    safeReply(event.channelId, event.threadTs,
                        'The pending AI suggestion is stale, expired, or does not match this confirmation; no action was taken.',
                        "feedback-confirm-stale:${event.eventId}")
                    return
                }
                withWriter('feedback_confirmation') {
                    if (!activeProposal(conversation)) throw new IllegalArgumentException('The proposal changed; request a fresh review')
                    conversation = conversation.withPendingConfirmation([:], clock.get())
                    conversations.save(conversation)
                }
            }

            if (action == null) {
                if (handleDeadlineRiskReply(event, conversation)) return
            }
            if (action == null && orchestrator.plannerConfig.ai.enabled) {
                def interpreted = aiSuggestion(conversation.planId,
                    'conversational_feedback_interpretation', event.eventId ?: "feedback-${event.messageTs}", event.text)
                if(!interpreted?.accepted && interpreted?.error?.errorClass==LlmErrorClass.AUTHENTICATION) {
                    runtimeStatus.ai=[state:'REAUTHENTICATION_REQUIRED',at:clock.get().toString()]
                    safeReply(event.channelId,event.threadTs,
                        'AI subscription authentication must be renewed with the configured ai-auth-login operation; no action was taken.',
                        "feedback-ai-auth:${event.eventId}")
                    return
                }
                if (interpreted?.accepted && interpreted.bundle?.suggestions) {
                    runtimeStatus.remove('ai')
                    def suggestion = interpreted.bundle.suggestions[0]
                    String proposedAction = normalizeAiAction(suggestion.action?.toString())
                    if (proposedAction == 'replan') {
                        previewTemporaryFeedback(event, conversation)
                        return
                    }
                    if (proposedAction != null) {
                        Map pending = [action: proposedAction,
                            sourceEventId: event.eventId, planId: conversation.planId, planHash: conversation.planHash,
                            expiresAt: clock.get().plus(Duration.ofMinutes(15)).toString()]
                        withWriter('ai_suggestion') {
                            if (!activeProposal(conversation)) throw new IllegalArgumentException('The proposal changed; request a fresh review')
                            conversations.save(conversation.withPendingConfirmation(pending, clock.get()))
                        }
                        safeReply(event.channelId, event.threadTs,
                            "AI suggests `${proposedAction}`. Confirm with a configured `${proposedAction}` phrase within 15 minutes. No plan or provider changes have occurred.",
                            "feedback-ai-confirm:${event.eventId}")
                        return
                    }
                }
            }
            if (action == null) {
                safeReply(event.channelId, event.threadTs,
                    'I could not classify that feedback. Use a configured confirmation/rejection/replan phrase, or enable LLM feedback interpretation.',
                    "feedback-unmatched:${event.eventId}")
                return
            }

            Plan plan = orchestrator.planStore.load(conversation.planId)
            if (plan == null || PlanHash.compute(plan) != conversation.planHash || plan.version != conversation.planVersion) {
                safeReply(event.channelId, event.threadTs, 'This proposal is stale or its stored identity no longer matches; no changes were applied.',
                    "feedback-stale:${event.eventId}")
                return
            }
            if (action in ['approve', 'apply_safe'] && conversation.overrides?.deadlinePolicyIdentity !=
                todoistcaldavsync.planner.scheduling.DeadlinePolicy.from(orchestrator.plannerConfig).identity()) {
                safeReply(event.channelId, event.threadTs, 'Deadline policy changed or is unavailable; request a fresh proposal. No changes were applied.',
                    "feedback-policy-stale:${event.eventId}")
                return
            }
            switch (action) {
                case 'acknowledge':
                    withWriter('feedback_acknowledge') {
                        if (!activeProposal(conversation)) throw new IllegalArgumentException('The proposal changed; request a fresh review')
                        conversations.save(conversation.withStatus('ACKNOWLEDGED', clock.get()))
                    }
                    safeReply(event.channelId, event.threadTs, 'Acknowledged. No Todoist or calendar changes were made.', "feedback-ack:${event.eventId}")
                    break
                case 'reject':
                    withWriter('feedback_reject') {
                        if (!activeProposal(conversation)) throw new IllegalArgumentException('The proposal changed; request a fresh review')
                        String command = structuredCommand ?: "reject ${conversation.proposalId} ${conversation.planHash} ${match?.captures?.reason ?: event.text}"
                        orchestrator.feedback(conversation.planId, command, event.actorId, event.eventId, event.messageTs)
                        conversations.save(conversation.withStatus('REJECTED', clock.get()))
                    }
                    safeReply(event.channelId, event.threadTs, 'Proposal rejected. No Todoist or calendar changes were made.', "feedback-reject:${event.eventId}")
                    break
                case 'approve':
                    String approvalReply = withWriter {
                        requireOpenPublication()
                        if (!activeProposal(conversation)) throw new IllegalArgumentException('The proposal changed; request a fresh review')
                        String command = structuredCommand ?: "approve ${conversation.proposalId} ${conversation.planHash}"
                        def parsed = orchestrator.feedback(conversation.planId, command, event.actorId, event.eventId, event.messageTs)
                        if (!parsed.accepted || parsed.approval == null) throw new IllegalStateException(parsed.message ?: 'approval rejected')
                        def applied = orchestrator.applyDecision(conversation.planId, parsed.decision.id)
                        String result = applied.status.name()
                        if (result == 'APPLIED') {
                            conversations.save(conversation.withStatus('APPLIED', clock.get()))
                            return "Approved plan applied with status `${applied.status}`.".toString()
                        } else {
                            conversations.save(conversation.withStatus('APPLY_' + result, clock.get()))
                            String reason = safeError(new IllegalStateException(applied.reason ?: 'Inspect the application receipt'))
                            return "Approval did not complete: `${result}`. ${reason}. Request a fresh proposal if inputs changed.".toString()
                        }
                    }
                    safeReply(event.channelId, event.threadTs, approvalReply +
                        " ${(conversation.overrides.deadlineRisks ?: []).size()} unresolved Deadline risks remain; application does not resolve them.", "feedback-approve:${event.eventId}")
                    break
                case 'apply_safe':
                    def receipt = withWriter {
                        requireOpenPublication()
                        if (!activeProposal(conversation)) throw new IllegalArgumentException('The proposal changed; request a fresh review')
                        def applied = orchestrator.applySafe(conversation.planId)
                        conversations.save(conversation.withStatus('SAFE_CHANGES_APPLIED', clock.get()))
                        applied
                    }
                    safeReply(event.channelId, event.threadTs, "Safe changes processed with status `${receipt.overallStatus.wire}`; protected changes remain withheld. " +
                        "${(conversation.overrides.deadlineRisks ?: []).size()} unresolved Deadline risks remain.", "feedback-safe:${event.eventId}")
                    break
                case 'replan':
                    replanInThread(event, conversation, validateOverrides(plan, overrides))
                    break
                case 'status':
                    safeReply(event.channelId, event.threadTs,
                        "Proposal `${conversation.proposalId}` iteration ${conversation.iteration} is `${conversation.status}`.",
                        "feedback-status:${event.eventId}")
                    break
                case 'help':
                    safeReply(event.channelId, event.threadTs,
                        'Reply with a configured approve, reject, acknowledge, apply-safe, or replan phrase.',
                        "feedback-help:${event.eventId}")
                    break
                default:
                    throw new IllegalArgumentException("Unsupported feedback action: ${action}")
            }
            if (action in ['acknowledge', 'reject', 'approve', 'apply_safe'])
                refreshReviewRoot(conversations.find(event.channelId, event.threadTs))
        } catch (Throwable t) {
            if (t instanceof IllegalArgumentException &&
                t.message?.startsWith('Feedback targets are no longer eligible or present: ')) {
                withWriter('temporary_constraint_refusal') {
                    ConversationRecord current = conversations.find(event.channelId, event.threadTs)
                    if (sameProposal(current, conversation, 'ACTIVE') &&
                        current.pendingConfirmation.contentHash == conversation.pendingConfirmation.contentHash)
                        conversations.save(current.withPendingConfirmation([:], clock.get()))
                }
            }
            String failureText = "Feedback failed safely: ${safeError(t)}"
            LOG.warn('smartplanner feedback_failed ' + JsonOutput.toJson([
                eventId: event.eventId, planId: conversation.planId, errorClass: t.class.simpleName,
                reason: todoistcaldavsync.planner.ai.AiRedactor.redactText(safeError(t), 240).text]))
            revisionReviewStatus(event, t instanceof IllegalArgumentException ? 'refused' : 'recovering', failureText)
            safeReply(event.channelId, event.threadTs, failureText, "feedback-error:${event.eventId}")
            if (t instanceof ProposalRetryable && !deadlineReceipt(event.eventId).deadlineConversation) {
                throw t
            }
            if (!(t instanceof IllegalArgumentException) &&
                (!(t instanceof ProposalRetryable) || deadlineReceipt(event.eventId).deadlineConversation)) throw t
        } finally {
            safeClearStatus(event.channelId, event.threadTs)
        }
    }

    /**
     * Numbered Deadline replies are a separate contract from temporary AI overrides.
     * A clarification writes nothing. A complete authorized result is itself the write authority.
     */
    private boolean handleDeadlineRiskReply(MessagingEvent event, ConversationRecord conversation) {
        def risks = conversation.overrides?.deadlineRisks
        if (!(risks instanceof List) || risks.isEmpty() || deadlineRiskHandler == null) return false
        boolean pendingClarification = pendingDeadlineClarification(conversation, event)
        if (!(event.text =~ /\d/) && !pendingClarification) return false
        MessagingEvent boundEvent = event
        if (conversation.iteration > 1) {
            String prefix = "proposal ${conversation.proposalId}\n"
            if (!event.text.startsWith(prefix)) {
                safeReply(event.channelId, event.threadTs,
                    "To identify the revised proposal, begin your reply with `proposal ${conversation.proposalId}` on its own line. No task was changed.",
                    "deadline-proposal-binding:${event.eventId}")
                return true
            }
            boundEvent = new MessagingEvent(eventId: event.eventId, type: event.type, actorId: event.actorId,
                channelId: event.channelId, messageTs: event.messageTs, threadTs: event.threadTs,
                text: event.text.substring(prefix.length()), bot: event.bot)
        }
        if (deadlineRiskHandler.handle(boundEvent, conversation, risks as List)) {
            publishDeadlineSuccessor(event, conversation)
        }
        return true
    }

    private boolean pendingDeadlineClarification(ConversationRecord conversation, MessagingEvent event) {
        def record = todoistcaldavsync.planner.feedback.DeadlineRiskReceipts.handle(
            config.applicationsDir.resolve('deadline-risk'), 'load-record',
            "clarify:${conversation.proposalId}:${event.threadTs}")
        record instanceof Map && record.pending == true
    }

    private Map deadlineReceipt(String eventId) {
        def record = todoistcaldavsync.planner.feedback.DeadlineRiskReceipts.handle(
            config.applicationsDir.resolve('deadline-risk'), 'load-record', eventId)
        record instanceof Map ? record as Map : [:]
    }

    private boolean activeProposal(ConversationRecord proposal) {
        ConversationRecord current = conversations.find(proposal.channelId, proposal.threadTs)
        sameProposal(current, proposal, 'ACTIVE')
    }

    private void blockDeadlineRevision(Map receipt, String channel, String thread) {
        Map prior = receipt.deadlineConversation instanceof Map ? receipt.deadlineConversation as Map : null
        ConversationRecord current = conversations.find(channel, thread)
        Map next = receipt.deadlineRevision instanceof Map ? receipt.deadlineRevision.next as Map : null
        if (next && current?.status == 'ACTIVE' && current.planId == next.planId &&
            current.proposalId == next.proposalId && current.iteration == next.iteration) return
        if (!prior || current == null || current.planId != prior.planId || current.proposalId != prior.proposalId ||
            !(current.status in ['ACTIVE', 'PUBLISHING_DEADLINE_REVISION'])) {
            throw new IllegalStateException('Deadline revision conversation changed before result delivery')
        }
        if (current.status == 'ACTIVE') conversations.save(current.withStatus('PUBLISHING_DEADLINE_REVISION', clock.get()))
    }

    private void publishDeadlineSuccessor(MessagingEvent event, ConversationRecord conversation) {
        AtomicBoolean guard = running.get(conversation.runName)
        if (!guard.compareAndSet(false, true)) throw new ProposalRetryable('Planning run is already active; retry shortly')
        try {
            publishReservedDeadlineSuccessor(event, conversation)
        } finally {
            guard.set(false)
            schedulePending(findRun(conversation.runName))
        }
    }

    private void publishReservedDeadlineSuccessor(MessagingEvent event, ConversationRecord conversation) {
        Map record = deadlineReceipt(event.eventId)
        Map prior = record.deadlineConversation instanceof Map ? record.deadlineConversation as Map : null
        if (!prior || record.actorId != event.actorId || prior.channelId != event.channelId ||
            prior.threadTs != event.threadTs || prior.planId != conversation.planId ||
            prior.proposalId != conversation.proposalId) {
            throw new IllegalStateException('Deadline revision binding is missing or changed')
        }
        ConversationRecord current = conversations.find(event.channelId, event.threadTs)
        Map revision = record.deadlineRevision instanceof Map ? record.deadlineRevision as Map : null
        if (revision && current?.status == 'ACTIVE' && current.planId == revision.next?.planId &&
            current.proposalId == revision.next?.proposalId && current.iteration == revision.next?.iteration) return
        if (current == null || current.planId != conversation.planId ||
            current.proposalId != conversation.proposalId || !(current.status in ['ACTIVE', 'PUBLISHING_DEADLINE_REVISION'])) {
            throw new IllegalStateException('Deadline revision conversation changed; manual review required')
        }
        if (current.status != 'PUBLISHING_DEADLINE_REVISION') throw new IllegalStateException('Deadline publication barrier missing')
        if (!revision) {
            Instant now = clock.get()
            Map run = findRun(conversation.runName)
            Duration horizon = overrideHorizon(run.horizon as Duration, conversation.overrides)
            Plan plan = prepareProposal(now, now.plus(horizon), conversation.planId, conversation.overrides)
            Proposal proposal = Proposal.fromPlan(plan)
            Message rendered = renderer().renderProposal(plan, now, conversation.runName, horizon, null,
                conversation.iteration + 1)
            Map message = rendered.toMap()
            message.destination = event.channelId
            message.idempotencyKey = "replan:${event.eventId}:${proposal.id}"
            message.metadata = new LinkedHashMap(rendered.metadata ?: [:])
            message.metadata.threadTs = event.threadTs
            Map nextOverrides = new LinkedHashMap(conversation.overrides ?: [:])
            nextOverrides.deadlineRisks = rendered.metadata?.deadlineRisks ?: []
            if (rendered.metadata?.deadlinePolicyIdentity != null) {
                nextOverrides.deadlinePolicyIdentity = rendered.metadata.deadlinePolicyIdentity
            }
            ConversationRecord next = conversation.next(planId: plan.id, planVersion: plan.version,
                planHash: proposal.planHash, proposalId: proposal.id, updatedAt: now,
                overrides: nextOverrides, status: 'ACTIVE')
            revision = [message: message, next: next.toMap()]
            withWriter {
                requireOpenPublication()
                if (!sameProposal(conversations.find(event.channelId, event.threadTs), conversation, 'PUBLISHING_DEADLINE_REVISION')) {
                    throw new IllegalStateException('Deadline publishing predecessor changed; successor discarded')
                }
                todoistcaldavsync.planner.feedback.DeadlineRiskReceipts.handle(
                    config.applicationsDir.resolve('deadline-risk'), 'merge-record', event.eventId,
                    [[deadlineRevision: revision]])
            }
        }
        Message message = Message.fromMap(revision.message as Map)
        ConversationRecord next = ConversationRecord.fromMap(revision.next as Map)
        Plan retained = orchestrator.planStore.load(next.planId)
        if (message.destination != event.channelId || message.metadata.threadTs != event.threadTs ||
            message.planId != next.planId || message.proposalId != next.proposalId ||
            message.planHash != next.planHash || message.idempotencyKey != "replan:${event.eventId}:${next.proposalId}" ||
            next.channelId != event.channelId || next.threadTs != event.threadTs ||
            next.previousPlanId != conversation.planId || next.previousProposalId != conversation.proposalId ||
            retained == null || Proposal.fromPlan(retained).id != next.proposalId ||
            PlanHash.compute(retained) != next.planHash) {
            throw new IllegalStateException('Deadline revision state is invalid; manual review required')
        }
        requireOpenPublication()
        PublishedMessage sent = surface.publishProposal(reviewDelivery(message, conversation))
        if (sent == null || !sent.delivered() || sent.channelId != event.channelId || sent.threadTs != event.threadTs) {
            throw new IllegalStateException('Deadline successor delivery failed or did not match the proposal thread')
        }
        withWriter {
            requireOpenPublication()
            if (!sameProposal(conversations.find(event.channelId, event.threadTs), conversation, 'PUBLISHING_DEADLINE_REVISION')) {
                throw new IllegalStateException('Deadline publishing predecessor changed; successor not activated')
            }
            conversations.save(next)
        }
        refreshReviewRoot(next)
    }

    private def aiSuggestion(String planId,String type,String correlationId,String feedback) {
        if(closed.get())throw new IllegalStateException('daemon is shutting down; AI request refused')
        Thread current=Thread.currentThread()
        activeAiRequests.add(current)
        if(closed.get()) {
            activeAiRequests.remove(current)
            throw new IllegalStateException('daemon is shutting down; AI request refused')
        }
        try {
            def result=orchestrator.aiSuggestions(planId,type,correlationId,feedback)
            if(closed.get())throw new IllegalStateException('daemon shut down before AI result acceptance')
            result
        } finally {
            activeAiRequests.remove(current)
        }
    }

    private void replanInThread(MessagingEvent event, ConversationRecord prior, Map overrides, Closure<Plan> confirmedPreview = null) {
        AtomicBoolean guard = running.get(prior.runName)
        if (!guard.compareAndSet(false, true)) {
            if (event.review) throw new IllegalStateException('Planning run is active; the retained interactive intent will retry')
            if (confirmedPreview != null) {
                safeReply(event.channelId, event.threadTs,
                    'That confirmation is already resolving or already resolved; no additional revision was created.',
                    "feedback-confirm-resolved:${event.eventId}")
                return
            }
            throw new PlanningRunBusy(prior.runName)
        }
        try {
        Map recovered = conversations.reviewWork(event.eventId)
        if (recovered.next && recovered.prior) {
            finishRevision(event, ConversationRecord.fromMap(recovered.prior as Map), recovered)
            return
        }
        if (calendarWorkPending(prior.runName)) throw new IllegalArgumentException('Scheduled publication is retrying; request replanning after it completes')
        if (!activeProposal(prior)) throw new IllegalArgumentException('The proposal changed; request a fresh review')
        Map run = findRun(prior.runName)
        Instant now = clock.get()
        Duration horizon = overrideHorizon(run.horizon as Duration, overrides)
        Plan plan = confirmedPreview == null ? prepareProposal(now, now.plus(horizon), prior.planId, overrides) : confirmedPreview.call()
        Proposal proposal = Proposal.fromPlan(plan)
        Instant rangeStart = confirmedPreview == null ? now : Instant.parse(prior.pendingConfirmation.rangeStart.toString())
        Duration reviewedHorizon = confirmedPreview == null ? horizon : Duration.between(rangeStart, Instant.parse(prior.pendingConfirmation.rangeEnd.toString()))
        Message message = renderer().renderProposal(plan, rangeStart, prior.runName, reviewedHorizon, null, prior.iteration + 1)
        Map revised = message.toMap()
        revised.destination = event.channelId
        revised.idempotencyKey = "replan:${event.eventId}:${proposal.id}"
        revised.metadata = new LinkedHashMap(message.metadata ?: [:])
        revised.metadata.threadTs = event.threadTs
        Map nextOverrides = new LinkedHashMap(overrides ?: [:])
        nextOverrides.deadlineRisks = message.metadata?.deadlineRisks ?: []
        if (message.metadata?.deadlinePolicyIdentity != null) {
            nextOverrides.deadlinePolicyIdentity = message.metadata.deadlinePolicyIdentity
        }
        ConversationRecord next = prior.next(planId: plan.id, planVersion: plan.version,
            planHash: proposal.planHash, proposalId: proposal.id, updatedAt: now,
            overrides: nextOverrides, status: 'ACTIVE')
        withWriter {
            requireOpenPublication()
            if (confirmedPreview != null && !Instant.parse(prior.pendingConfirmation.expiresAt.toString()).isAfter(clock.get()))
                throw new IllegalArgumentException('Confirmation expired before publication')
            Message outgoing = reviewDelivery(Message.fromMap(revised), prior)
            conversations.reserveRevision(prior, next, outgoing.toMap(), event.eventId)
        }
        finishRevision(event, prior, conversations.reviewWork(event.eventId))
        } finally {
            guard.set(false)
            schedulePending(findRun(prior.runName))
        }
    }

    private void finishRevision(MessagingEvent event, ConversationRecord prior, Map work) {
        ConversationRecord next = ConversationRecord.fromMap(work.next as Map)
        ConversationRecord current = conversations.find(prior.channelId, prior.threadTs)
        if (!sameProposal(current, next, 'ACTIVE')) {
            if (!sameProposal(current, prior, 'PUBLISHING_REVISION')) throw new IllegalArgumentException('Revision predecessor changed; no successor activated')
            requireOpenPublication()
            Message outgoing = Message.fromMap(work.message as Map)
            Plan stored = orchestrator.planStore.load(next.planId)
            if (!stored || PlanHash.compute(stored) != next.planHash || outgoing.planHash != next.planHash ||
                outgoing.destination != prior.channelId || outgoing.metadata.threadTs != prior.threadTs)
                throw new IllegalStateException('Retained revision identity is invalid')
            PublishedMessage sent = surface.publishProposal(outgoing)
            if (!sent?.delivered() || sent.channelId != prior.channelId || sent.threadTs != prior.threadTs)
                throw new IllegalStateException('Revision delivery is incomplete or uncertain; activation withheld')
            withWriter {
                requireOpenPublication()
                if (!sameProposal(conversations.find(prior.channelId, prior.threadTs), prior, 'PUBLISHING_REVISION'))
                    throw new IllegalStateException('Publishing predecessor changed; successor not activated')
                conversations.save(next)
            }
        }
        Map retained = conversations.reviewByCandidate(next.channelId, next.threadTs, next.proposalId, next.planHash)
        Map comparison = retained ? resolveReview(retained.reference.toString(), event.actorId, next.channelId, next.threadTs)?.comparison as Map : null
        String observed = comparison?.available ? (comparison.entries ? "${comparison.entries.size()} comparison entries; inspect placement/risk effects and range-only context separately." :
            'Request accepted; no placement or risk inventory changed.') : 'Comparison unavailable; inspect the new candidate.'
        int conflicts = (work.message?.metadata?.reviewFacts?.feedbackConflicts ?: []).size()
        String conflictNotice = conflicts ? " Feedback not satisfied for ${conflicts} protected ${conflicts == 1 ? 'task' : 'tasks'}; inspect Feedback not satisfied." : ''
        String result = "Revision ${next.iteration} published. ${observed}${conflictNotice} ${(next.overrides.deadlineRisks ?: []).size()} unresolved Deadline risks. Nothing applied. Review the exact successor above."
        conversations.reviewWork(event.eventId, [state: 'COMPLETE', result: result])
        reviewReceipt(event, result, "review-result:${event.eventId}", 'complete')
        refreshReviewRoot(next)
    }

    private ConversationRecord planAndPublish(Map run, ConversationRecord previous, Map overrides, String trigger, int attempt = 1) {
        withScope('proposal', trigger, attempt) {
        Instant startedAt = clock.get()
        String name = run.name.toString()
        if (conversations.list().any { it.runName == name && it.status == 'PUBLISHING_DEADLINE_REVISION' }) {
            throw new IllegalStateException("Planning run '${name}' has an unresolved proposal revision")
        }
        runtimeStatus[name] = [state: 'RUNNING', startedAt: startedAt.toString()]
        Duration horizon = overrideHorizon(run.horizon as Duration, overrides)
        Plan plan = prepareProposal(startedAt, startedAt.plus(horizon), previous?.planId, overrides, true)
        Proposal proposal = Proposal.fromPlan(plan)
        Message rendered = inPhase(RunDiagnostics.current(), 'render') { renderer().renderProposal(plan, startedAt, name, horizon) }
            .withDeliveryKey("daemon:${name}:${proposal.id}", [planningRun: name, horizon: horizon.toString()])
        rendered = reviewDelivery(rendered)
        requireOpenPublication()
        PublishedMessage published = inPhase(RunDiagnostics.current(), 'publish') {
            PublishedMessage result = surface.publishProposal(rendered)
            if (result == null || !result.delivered() || result.channelId != rendered.destination ||
                result.messageTs != result.threadTs) {
                throw new IllegalStateException(result?.error ?: 'proposal delivery failed or did not match the parent destination')
            }
            if (surface instanceof SlackSocketModeMessagingSurface) RunDiagnostics.current()?.workload('slack_delivery_confirmed', 1)
            result
        }
        Map publishedOverrides = new LinkedHashMap(overrides ?: [:])
        if (rendered.metadata?.deadlineRisks) publishedOverrides.deadlineRisks = rendered.metadata.deadlineRisks
        if (rendered.metadata?.deadlinePolicyIdentity != null) {
            publishedOverrides.deadlinePolicyIdentity = rendered.metadata.deadlinePolicyIdentity
        }
        ConversationRecord record = new ConversationRecord(channelId: published.channelId,
            threadTs: published.threadTs, runName: name, planId: plan.id, planVersion: plan.version,
            planHash: proposal.planHash, proposalId: proposal.id, iteration: 1,
            previousPlanId: previous?.planId, previousProposalId: previous?.proposalId,
            createdAt: startedAt, updatedAt: clock.get(), status: 'ACTIVE', overrides: publishedOverrides)
        withWriter {
            requireOpenPublication()
            ConversationRecord current = previous == null ? null : conversations.find(previous.channelId, previous.threadTs)
            if (current?.status == 'PUBLISHING_DEADLINE_REVISION') {
                throw new IllegalStateException('predecessor revision in progress; new proposal not activated')
            }
            ConversationRecord existing = conversations.find(record.channelId, record.threadTs)
            if (existing != null && !sameProposal(existing, record, 'ACTIVE')) {
                throw new IllegalStateException('proposal delivery resolved to a different conversation; new proposal not activated')
            }
            if (current != null && (current.channelId != record.channelId || current.threadTs != record.threadTs) &&
                    (sameProposal(current, previous, 'ACTIVE') ||
                        (previous.status == 'PUBLISHING_REVISION' && sameProposal(current, previous, 'PUBLISHING_REVISION')))) {
                conversations.save(current.withStatus('SUPERSEDED', clock.get()))
            }
            if (existing == null) conversations.save(record)
        }
        publishCopyablePlanReference(record)
        runtimeStatus[name] = [state: 'WAITING_FOR_FEEDBACK', completedAt: clock.get().toString(),
            proposalId: proposal.id, threadTs: published.threadTs,
            nextRunAt: run.interval ? clock.get().plus(run.interval as Duration).toString() : null]
        record
        }
    }

    private boolean calendarWorkPending(String name) {
        pendingCalendarRuns().contains(name)
    }

    private Set<String> pendingCalendarRuns() {
        Map revisions = calendarJournal?.snapshot()?.revisions as Map ?: [:]
        revisions.values().findAll { revision -> revision.inFlight != null ||
            revision.predecessors?.any { revisions[it]?.inFlight != null }
        }.collect { it.config.name.toString() } as Set<String>
    }

    private void requireOpenPublication() {
        if (closed.get() || fatalFailure != null) throw new IllegalStateException('daemon shut down before proposal publication completed')
    }

    private static boolean sameProposal(ConversationRecord current, ConversationRecord expected, String status) {
        current?.status == status && current.planId == expected.planId && current.planVersion == expected.planVersion &&
            current.planHash == expected.planHash && current.proposalId == expected.proposalId && current.iteration == expected.iteration
    }

    private Set<String> activeCalendarRevisions() {
        config.planningRuns().findAll { it.calendar }.collect {
            CalendarPlanningSchedule.revision(CalendarPlanningSchedule.canonical(it, config.slack.channel.toString()))
        } as Set<String>
    }

    private void scheduleCalendarCheck(long delay) {
        if (!started.get() || scheduler.isShutdown()) return
        calendarTimer.schedule({
            try { evaluateCalendarRuns() }
            catch (Throwable failure) {
                runtimeStatus['calendar'] = [state: 'STATE_FAILURE', error: safeError(failure)]
            } finally {
                if (started.get()) {
                    Instant now = clock.get()
                    List<Instant> wakeups = config.planningRuns().findAll { it.calendar }.collect {
                        Instant.parse(CalendarPlanningSchedule.next(it.calendar as Map, now).instant.toString())
                    }
                    calendarJournal.snapshot().revisions.each { id, revision ->
                        if (revision.inFlight?.retryAt) wakeups << Instant.parse(revision.inFlight.retryAt.toString())
                    }
                    long next = wakeups.findAll { it.isAfter(now) }.collect { Duration.between(now, it).toMillis() }.min() ?: 60_000L
                    scheduleCalendarCheck(Math.min(60_000L, Math.max(1L, next)))
                }
            }
        } as Runnable, delay, TimeUnit.MILLISECONDS)
    }

    /** Deterministic wall-clock reevaluation seam; planning itself runs on the work executor. */
    void evaluateCalendarRuns() {
        if (!started.get()) return
        calendarJournal.admit(activeCalendarRevisions(), clock.get())
        calendarJournal.snapshot().revisions.each { id, revision ->
            Map work = revision.inFlight as Map
            if (work == null || (work.retryAt && Instant.parse(work.retryAt.toString()).isAfter(clock.get()))) return
            String name = revision.config.name.toString()
            AtomicBoolean guard = running.computeIfAbsent(name) { new AtomicBoolean(false) }
            if (!guard.compareAndSet(false, true)) return // Calendar duplicates never queue manual work.
            try {
                scheduler.schedule({
                    try {
                        if (!dispatchScheduledProposal(name, RunDiagnostics.admissionId(), {
                            boolean[] retryPending = [false]
                            withScope('proposal', 'calendar', 1, { executeCalendarWork(id.toString(), retryPending) }, retryPending)
                        })) {
                            guard.set(false)
                            pending.computeIfAbsent(name) { new AtomicBoolean(false) }.set(true)
                        }
                    } catch (Throwable failure) {
                        guard.set(false)
                        throw failure
                    }
                } as Runnable, 0L, TimeUnit.MILLISECONDS)
            } catch (Throwable failure) {
                guard.set(false)
                throw failure
            }
        }
    }

    private void executeCalendarWork(String id, boolean[] retryPending = null) {
        Map revision = calendarJournal.snapshot().revisions[id] as Map
        Map work = revision.inFlight as Map
        String name = revision.config.name.toString()
        try {
            if (!work.message) {
                if (conversations.list().any { it.runName == name && it.status == 'PUBLISHING_DEADLINE_REVISION' }) {
                    throw new IllegalStateException('Planning run has an unresolved Deadline revision')
                }
                Instant now = clock.get()
                Duration horizon = Duration.parse(revision.config.horizon.toString())
                calendarJournal.edit { state -> state.revisions[id].inFlight.putAll(
                    [state: 'PREPARING', startedAt: now.toString()]) }
                ConversationRecord previous = latestForRun(name)
                Plan plan = prepareProposal(now, now.plus(horizon), previous?.planId, [:], true)
                Proposal proposal = Proposal.fromPlan(plan)
                Map message = inPhase(RunDiagnostics.current(), 'render') {
                    renderer().renderProposal(plan, now, name, horizon)
                }.withDeliveryKey(work.deliveryKey.toString(),
                    [planningRun: name, horizon: horizon.toString()]).toMap()
                message.destination = revision.config.destination
                message = reviewDelivery(Message.fromMap(message)).toMap()
                Map overrides = [deadlineRisks: message.metadata.deadlineRisks ?: []]
                if (message.metadata.deadlinePolicyIdentity != null) overrides.deadlinePolicyIdentity = message.metadata.deadlinePolicyIdentity
                Map conversation = [runName: name, planId: plan.id, planVersion: plan.version,
                    planHash: proposal.planHash, proposalId: proposal.id, iteration: 1,
                    previousPlanId: previous?.planId, previousProposalId: previous?.proposalId,
                    createdAt: now.toString(), updatedAt: now.toString(), status: 'ACTIVE', overrides: overrides]
                requireOpenPublication()
                calendarJournal.edit { state -> state.revisions[id].inFlight.putAll(
                    [state: 'PREPARED', message: message, payloadHash: Message.fromMap(message).payloadHash(), conversation: conversation]) }
                revision = calendarJournal.snapshot().revisions[id] as Map
                work = revision.inFlight as Map
            }
            requireOpenPublication()
            if (recoverCalendarReceipt(id, revision)) {
                RunDiagnostics.current()?.workload('delivery_receipt_recovered', 1)
                if (surface instanceof SlackSocketModeMessagingSurface) {
                    RunDiagnostics.current()?.workload('slack_delivery_confirmed', 1)
                }
                return
            }
            validateCalendarPublication(work)
            calendarJournal.edit { state ->
                Map current = state.revisions[id].inFlight
                current.possibleDuplicate = current.possibleDuplicate == true || current.state == 'PUBLISHING'
                current.state = 'PUBLISHING'
                current.attempt = (current.attempt as int) + 1
                current.remove('retryAt')
            }
            PublishedMessage receipt = inPhase(RunDiagnostics.current(), 'publish') {
                requireOpenPublication()
                PublishedMessage result = surface.publishScheduledProposal(Message.fromMap(work.message as Map))
                if (result == null || !result.delivered()) throw new IllegalStateException(result?.error ?: 'Calendar proposal delivery failed')
                if (surface instanceof SlackSocketModeMessagingSurface && result.channelId == work.message.destination) {
                    RunDiagnostics.current()?.workload('slack_delivery_confirmed', 1)
                }
                result
            }
            // Slack persists its receipt before returning. Retain it here too for provider-neutral recovery.
            calendarJournal.edit { state -> state.revisions[id].inFlight.receipt =
                [channelId: receipt.channelId, messageTs: receipt.messageTs, threadTs: receipt.threadTs] }
            recoverCalendarReceipt(id, calendarJournal.snapshot().revisions[id] as Map)
        } catch (Throwable failure) {
            if (closed.get()) return
            if (isFatalRequiredProviderAuth(failure)) {
                runtimeStatus[name] = [state: 'FATAL_REQUIRED_PROVIDER_AUTH', error: safeError(failure)]
                requestFatalShutdown(failure)
                if (retryPending != null) retryPending[0] = false
                return
            }
            Map retained = calendarJournal.snapshot().revisions[id].inFlight as Map
            if (retained == null) return
            DeliveryReceipt outcome = new DeliveryLedger(config.deliveriesDir).findLatest(retained.deliveryKey.toString())
            boolean uncertain = outcome == null ? (retained.attempt as int) > 0 :
                (outcome.status in ['PENDING', 'ATTEMPT', 'UNKNOWN', 'NEEDS_RECONCILIATION'] ||
                    (outcome.status == 'FAILED' && outcome.errorClassification in ['TRANSPORT', 'TIMEOUT', 'UNKNOWN', 'INTERRUPTED']))
            int failures = (retained.failures ?: 0) as int
            long delay = proposalRetryDelay(failures)
            calendarJournal.edit { state ->
                Map current = state.revisions[id].inFlight
                current.state = current.message ? 'RETRYING' : 'ADMITTED'
                current.failures = failures + 1
                current.retryAt = clock.get().plusMillis(delay).toString()
                current.error = safeError(failure)
                current.possibleDuplicate = current.possibleDuplicate == true || uncertain
                if (uncertain) current.uncertainAttempt = [deliveryKey: current.deliveryKey, attempt: current.attempt,
                    receiptId: outcome?.id, status: outcome?.status ?: 'UNCONFIRMED']
            }
            runtimeStatus[name] = [state: 'RETRYING', error: safeError(failure)]
            if (retryPending != null) retryPending[0] = true
        }
    }

    private void validateCalendarPublication(Map work) {
        Message message = Message.fromMap(work.message as Map)
        Plan plan = orchestrator.planStore.load(message.planId)
        if (message.payloadHash() != work.payloadHash || message.idempotencyKey != work.deliveryKey || plan == null || PlanHash.compute(plan) != message.planHash ||
            plan.version != message.planVersion || Proposal.fromPlan(plan).id != message.proposalId ||
            work.conversation.planId != message.planId || work.conversation.proposalId != message.proposalId ||
            work.conversation.planHash != message.planHash) throw new IllegalStateException('Calendar publication binding is invalid')
    }

    private boolean recoverCalendarReceipt(String id, Map revision) {
        Map work = revision.inFlight as Map
        if (!work?.message) return false
        Map receipt = work.receipt as Map
        if (receipt == null) {
            DeliveryReceipt delivered = new DeliveryLedger(config.deliveriesDir).findDelivered(work.deliveryKey.toString())
            if (delivered == null) return false
            if (delivered.planId != work.message.planId || delivered.planVersion != work.message.planVersion ||
                delivered.planHash != work.message.planHash || delivered.proposalId != work.message.proposalId) {
                throw new IllegalStateException('Durable calendar receipt identity does not match prepared publication')
            }
            receipt = [channelId: delivered.channelId ?: delivered.destination,
                messageTs: delivered.providerMessageId, threadTs: delivered.threadId ?: delivered.providerMessageId]
            calendarJournal.edit { state -> state.revisions[id].inFlight.receipt = receipt }
        }
        validateCalendarPublication(work)
        if (!receipt.channelId || !receipt.messageTs || !receipt.threadTs || receipt.channelId != work.message.destination) {
            throw new IllegalStateException('Calendar receipt has no confirmed destination/thread')
        }
        ConversationRecord record = new ConversationRecord((work.conversation as Map) + receipt)
        boolean activated = withWriter {
            requireOpenPublication()
            Map reserved = calendarJournal.snapshot().revisions[id]?.inFlight as Map
            if (reserved?.deliveryKey != work.deliveryKey || reserved?.payloadHash != work.payloadHash) {
                throw new IllegalStateException('Calendar publication reservation changed')
            }
            ConversationRecord existing = conversations.find(record.channelId, record.threadTs)
            if (existing != null && !sameProposal(existing, record, existing.status)) {
                throw new IllegalStateException('Calendar receipt belongs to a different conversation')
            }
            List<ConversationRecord> sameRun = conversations.list().findAll { it.runName == record.runName &&
                (it.channelId != record.channelId || it.threadTs != record.threadTs) }
            if (sameRun.any { it.status == 'PUBLISHING_DEADLINE_REVISION' }) {
                throw new ProposalRetryable('Deadline revision in progress; calendar proposal not activated')
            }
            def live = sameRun.findAll { it.status in ['ACTIVE', 'PUBLISHING_REVISION'] }
            def predecessors = live.findAll { it.planId == record.previousPlanId && it.proposalId == record.previousProposalId }
            boolean obsolete = live.size() != predecessors.size() && existing?.status != 'ACTIVE'
            if (!obsolete) {
                predecessors.each { conversations.save(it.withStatus('SUPERSEDED', clock.get())) }
            }
            if (existing == null) conversations.save(obsolete ? record.withStatus('SUPERSEDED', clock.get()) : record)
            calendarJournal.edit { state ->
                Map current = state.revisions[id]
                current.terminal = work.occurrence.label
                current.last = [occurrence: work.occurrence, outcome: 'PUBLISHED', deliveryKey: work.deliveryKey,
                    attempt: work.attempt, possibleDuplicate: work.possibleDuplicate ?: false,
                    uncertainAttempt: work.uncertainAttempt, receipt: receipt]
                current.inFlight = null
            }
            !obsolete && (existing == null || existing.status == 'ACTIVE')
        }
        if (activated) {
            publishCopyablePlanReference(record)
            runtimeStatus[record.runName] = [state: 'WAITING_FOR_FEEDBACK', completedAt: clock.get().toString(),
                proposalId: record.proposalId, threadTs: record.threadTs]
        }
        true
    }

    private void publishCopyablePlanReference(ConversationRecord record) {
        if (!(surface instanceof SlackSocketModeMessagingSurface)) return
        String key = "plan-reference:${record.channelId}:${record.threadTs}"
        safeReply(record.channelId, record.threadTs, 'Plan ID:', "${key}:label")
        safeReply(record.channelId, record.threadTs, record.planId, "${key}:id")
        safeReply(record.channelId, record.threadTs,
            'Copy the next message to request a revision. This command targets the latest active proposal for this planning run, not the plan ID above.',
            "${key}:command-label")
        safeReply(record.channelId, record.threadTs,
            "${config.slack.command ?: '/smartplanner'} replan ${record.runName}", "${key}:command")
    }

    private long proposalRetryDelay(int failures) {
        long initial = (config.daemon.retryInitialDelay as Duration).toMillis()
        long maximum = (config.daemon.proposalRetryMaxDelay as Duration).toMillis()
        long ceiling = Math.min(maximum,
            (long) (initial * Math.pow(config.daemon.retryMultiplier as double, Math.min(failures, 30))))
        // Equal jitter still spreads retries at the cap, without going below the initial delay.
        long floor = Math.max(initial, ceiling.intdiv(2) as long)
        ThreadLocalRandom.current().nextLong(floor, ceiling + 1L)
    }

    private final AtomicBoolean recoveryDrainPending = new AtomicBoolean(false)
    private final AtomicBoolean recoveryFollowUp = new AtomicBoolean(false)
    private final AtomicBoolean recoveryTimerScheduled = new AtomicBoolean(false)
    private final java.util.concurrent.atomic.AtomicLong recoveryGeneration = new java.util.concurrent.atomic.AtomicLong()
    private final Set<String> recoveryReserved = ConcurrentHashMap.newKeySet()

    /**
     * Admission only. A signal during an in-flight drain is remembered and
     * coalesced into one follow-up, so an early drain cannot drop a later payload.
     */
    private void signalRecoveryDrain() {
        if (!started.get() || closed.get()) return
        recoveryFollowUp.set(true)
        if (!recoveryDrainPending.compareAndSet(false, true)) return
        recoveryFollowUp.set(false)
        if (!dispatchRecoveredEvents()) {
            recoveryDrainPending.set(false)
            scheduleRecoveryRetry()
        }
    }

    private void scheduleRecoveryRetry() {
        if (!started.get() || closed.get()) return
        if (!recoveryTimerScheduled.compareAndSet(false, true)) return
        long delay = (config.daemon.retryInitialDelay as Duration).toMillis()
        try {
            scheduler.schedule({
                recoveryTimerScheduled.set(false)
                recoveryGeneration.incrementAndGet()
                signalRecoveryDrain()
            } as Runnable, Math.max(1L, delay), TimeUnit.MILLISECONDS)
        } catch (RejectedExecutionException ignored) {
            recoveryTimerScheduled.set(false)
        }
    }

    private boolean dispatchRecoveredEvents() {
        ExecutorService lane = workLane()
        try {
            lane.submit({
                try { admitRecoveredEvents() }
                finally {
                    recoveryDrainPending.set(false)
                    if (recoveryFollowUp.compareAndSet(true, false)) signalRecoveryDrain()
                }
            } as Runnable)
            return true
        } catch (RejectedExecutionException ignored) {
            return false
        }
    }

    private ExecutorService workLane() {
        if (surface instanceof SlackSocketModeMessagingSurface) {
            return ((SlackSocketModeMessagingSurface) surface).workLane()
        }
        fallbackWorkLane
    }

    private final ExecutorService fallbackWorkLane

    private void admitRecoveredEvents() {
        if (!started.get() || closed.get()) return
        int capacity = Math.max(1, config.slack.eventQueueCapacity as int)
        Closure eligible = { Map payload ->
            payload.bot != true && payload.channelId == config.slack.channel &&
                (payload.text ?: '').toString().length() <= (config.slack.maxEventTextChars ?: 4000)
        }
        Set<String> waitingRuns = pendingCalendarRuns()
        waitingRuns.addAll(running.findAll { name, guard -> guard.get() }.keySet())
        for (Map payload : conversations.recoverableEventPayloads(capacity, recoveryGeneration.get(), waitingRuns, eligible)) {
            String id = payload.eventId?.toString()
            MessagingEvent event = new MessagingEvent(payload)
            if (surface instanceof SlackSocketModeMessagingSurface) {
                if (!((SlackSocketModeMessagingSurface) surface).enqueueRecovered(event)) {
                    scheduleRecoveryRetry()
                    break
                }
                continue
            }
            if (id && !recoveryReserved.add(id)) continue
            ExecutorService lane = workLane()
            String workId = RunDiagnostics.admissionId()
            try {
                lane.submit({
                    try { RunDiagnostics.admitted(workId) { processEvent(event, false) } }
                    finally {
                        if (id) recoveryReserved.remove(id)
                        signalRecoveryDrain()
                    }
                } as Runnable)
            } catch (RejectedExecutionException ignored) {
                if (id) recoveryReserved.remove(id)
                scheduleRecoveryRetry()
                break
            }
        }
    }

    /** Scheduler callbacks only reserve and enqueue. They never gather, compute, or send. */
    private boolean dispatchScheduledProposal(String name, String workId, Closure action) {
        if (!started.get() || closed.get()) return false
        try {
            proposalWorkers.submit({
                try {
                    if (!closed.get() && started.get()) RunDiagnostics.admitted(workId) { inProposalWorker(action) }
                } finally {
                    AtomicBoolean guard = running.computeIfAbsent(name) { new AtomicBoolean(false) }
                    guard.set(false)
                    Map configured = config.planningRuns().find { it.name == name }
                    if (configured) schedulePending(configured)
                }
            } as Runnable)
            return true
        } catch (RejectedExecutionException ignored) {
            return false
        }
    }

    private void safeScheduledRun(Map run, String workId = RunDiagnostics.admissionId()) {
        String name = run.name.toString()
        if (!started.get() || scheduledRetries.contains(name)) return
        AtomicBoolean guard = running.computeIfAbsent(name) { new AtomicBoolean(false) }
        if (!guard.compareAndSet(false, true)) {
            pending.computeIfAbsent(name) { new AtomicBoolean(false) }.set(true)
            runtimeStatus[name] = [state: 'COALESCED', at: clock.get().toString()]
            return
        }
        if (calendarWorkPending(name)) {
            pending.computeIfAbsent(name) { new AtomicBoolean(false) }.set(true)
            guard.set(false)
            return
        }
        if (!dispatchScheduledProposal(name, workId, {
            try {
                int attempt = (retryAttempts[name] ?: 0) + 1
                planAndPublish(run, latestForRun(name), [:], attempt == 1 ? 'scheduled' : 'retry', attempt)
                retryAttempts.remove(name)
            } catch (Throwable t) {
                if (isFatalRequiredProviderAuth(t)) {
                    runtimeStatus[name] = [state: 'FATAL_REQUIRED_PROVIDER_AUTH', at: clock.get().toString(), error: safeError(t)]
                    requestFatalShutdown(t)
                    return
                }
                int attempt = (retryAttempts[name] ?: 0) + 1
                retryAttempts[name] = attempt
                long delay = proposalRetryDelay(attempt - 1)
                runtimeStatus[name] = [state: 'RETRYABLE_FAILURE', at: clock.get().toString(),
                    error: safeError(t), retryAttempt: attempt, retryIn: Duration.ofMillis(delay).toString(),
                    nextRunAt: clock.get().plusMillis(delay).toString()]
                LOG.warn("SmartPlanner run ${name} failed; retry ${attempt} in ${delay}ms: ${safeError(t)}".toString())
                if (started.get() && !scheduler.isShutdown() && scheduledRetries.add(name)) {
                    try {
                        scheduler.schedule({
                            scheduledRetries.remove(name)
                            safeScheduledRun(run, workId)
                        } as Runnable, delay, TimeUnit.MILLISECONDS)
                    } catch (RejectedExecutionException ignored) { scheduledRetries.remove(name) }
                }
            }
        })) {
            guard.set(false)
            pending.computeIfAbsent(name) { new AtomicBoolean(false) }.set(true)
            runtimeStatus[name] = [state: 'COALESCED', at: clock.get().toString()]
        }
    }

    /** Independent cadence; no proposal or Slack delivery is generated by this operation. */
    Map syncNow() {
        withScope('sync', 'scheduled', 1) {
            withWriter('sync') {
                Instant now = clock.get()
                orchestrator.syncSchedules(now, now.plus(Duration.ofDays(90)))
            }
        }
    }

    private void safeSyncPoll() {
        String retryAt = runtimeStatus['sync']?.nextRunAt
        if (retryAt && Instant.parse(retryAt).isAfter(clock.get())) return
        try {
            Map result = syncNow()
            retryAttempts.remove('sync')
            runtimeStatus['sync'] = [state: result.status.toString().toUpperCase(Locale.ROOT),
                completedAt: clock.get().toString(), lastSuccessAt: result.status == 'synchronized' ? clock.get().toString() : runtimeStatus['sync']?.lastSuccessAt,
                conflicts: result.results.count { it.status == 'conflict' },
                pendingOperations: result.pendingOperations,
                nextRunAt: clock.get().plus(config.sync.interval as Duration).toString()]
        } catch (Throwable failure) {
            int attempt = (retryAttempts['sync'] ?: 0) + 1
            retryAttempts['sync'] = attempt
            long delay = Math.min((config.daemon.retryMaxDelay as Duration).toMillis(),
                (long) ((config.daemon.retryInitialDelay as Duration).toMillis() *
                    Math.pow(config.daemon.retryMultiplier as double, Math.min(attempt - 1, 30))))
            runtimeStatus['sync'] = [state: 'RETRYABLE_FAILURE', error: safeError(failure),
                at: clock.get().toString(), lastSuccessAt: runtimeStatus['sync']?.lastSuccessAt,
                retryAttempt: attempt, nextRunAt: clock.get().plusMillis(delay).toString()]
            // Exception messages may contain task content, identities or raw provider responses.
            // Only bounded code locations and exception types cross the logging boundary.
            List<Map> causes = []
            Throwable cause = failure
            while (cause != null && causes.size() < 8) {
                causes << [type: cause.class.name, frames: cause.stackTrace.findAll {
                    it.className.startsWith('todoistcaldavsync.')
                }.take(16).collect { [class: it.className, method: it.methodName, line: it.lineNumber] }]
                cause = cause.cause
            }
            LOG.error('SmartPlanner sync failure ' + JsonOutput.toJson([
                event: 'sync_failure', retry_attempt: attempt, retry_delay_ms: delay, causes: causes]))
            if (isFatalRequiredProviderAuth(failure)) requestFatalShutdown(failure)
        }
    }

    private void safeItemsPoll() {
        try {
            def result = withScope('lifecycle', 'items_poll', 1) {
                withWriter('items_poll') { orchestrator.pollTodoistItems() }
            }
            runtimeStatus['todoist-items'] = [state: result.status.toUpperCase(Locale.ROOT),
                completedAt: clock.get().toString(), processed: result.processed,
                nextRunAt: clock.get().plus(TodoistItemsPoller.POLL_INTERVAL).toString()]
        } catch (Throwable t) {
            runtimeStatus['todoist-items'] = [state: 'RETRYABLE_FAILURE', at: clock.get().toString(),
                error: safeError(t), nextRunAt: clock.get().plus(TodoistItemsPoller.POLL_INTERVAL).toString()]
            if (isFatalRequiredProviderAuth(t)) requestFatalShutdown(t)
            else LOG.warn("SmartPlanner Todoist items poll failed: ${safeError(t)}".toString())
        }
    }

    private void schedulePending(Map run) {
        // Callers have released the run guard. Wake retained replans before scheduling
        // a coalesced manual publication; clearing the calendar receipt alone is too early.
        signalRecoveryDrain()
        String name = run.name.toString()
        AtomicBoolean flag = pending.computeIfAbsent(name) { new AtomicBoolean(false) }
        if (scheduledRetries.contains(name) || calendarWorkPending(name)) return
        if (!flag.compareAndSet(true, false) || !started.get() || scheduler.isShutdown()) return
        try { scheduler.schedule({ safeScheduledRun(run) } as Runnable, 0L, TimeUnit.MILLISECONDS) }
        catch (java.util.concurrent.RejectedExecutionException ignored) { flag.set(true) }
    }

    private Map findRun(String runName) {
        Map run = config.planningRuns().find { it.name == runName }
        if (run == null) throw new IllegalArgumentException("Unknown planning run '${runName}'. Configured: ${config.planningRuns()*.name.join(', ')}")
        run
    }

    private ConversationRecord latestForRun(String runName) {
        conversations.list().findAll { it.runName == runName }
            .max { a, b -> ((a.status != 'SUPERSEDED') <=> (b.status != 'SUPERSEDED')) ?:
                (a.updatedAt <=> b.updatedAt) }
    }

    private static Map validateOverrides(Plan plan, Map raw) {
        if (plan == null) throw new IllegalArgumentException('current plan is required for override validation')
        Map value = new LinkedHashMap(raw ?: [:])
        Set<String> known = plan.tasks*.id.collect { it.toString() } as Set
        ['exclude_task_ids', 'freeze_task_ids'].each { key ->
            Collection ids = value[key] instanceof Collection ? value[key] as Collection : []
            if (ids.size() > 100) throw new IllegalArgumentException("${key} supports at most 100 task ids")
            ids.each { if (!known.contains(it.toString())) throw new IllegalArgumentException("${key} references unknown task ${it}") }
        }
        if (value.priority_overrides instanceof Map) {
            if ((value.priority_overrides as Map).size() > 100) throw new IllegalArgumentException('priority_overrides supports at most 100 tasks')
            (value.priority_overrides as Map).each { id, priority ->
                if (!known.contains(id.toString())) throw new IllegalArgumentException("priority_overrides references unknown task ${id}")
                int p = Integer.parseInt(priority.toString())
                if (p < 1 || p > 4) throw new IllegalArgumentException("priority override for ${id} must be 1..4")
            }
        }
        if (value.criteria != null && value.criteria.toString().length() > 1000) {
            throw new IllegalArgumentException('criteria must be at most 1000 characters')
        }
        value
    }

    private static boolean isFatalRequiredProviderAuth(Throwable failure) {
        Throwable current = failure
        while (current != null) {
            String classification = current.metaClass.hasProperty(current, 'classification') ? current.classification?.toString() : null
            String message = current.message ?: ''
            boolean requiredGateway = current.class.name.contains('Todoist') || current.class.name.contains('CalDav')
            if (classification == 'AUTHENTICATION' || (requiredGateway && message ==~ /(?s).*HTTP (401|403).*/)) return true
            current = current.cause
        }
        false
    }

    private void requestFatalShutdown(Throwable failure) {
        LOG.error("SmartPlanner fatal required-provider authentication failure: ${safeError(failure)}".toString())
        fatalFailure = failure
        started.set(false)
        scheduler.shutdown()
        calendarTimer.shutdown()
        if (ownsProposalWorkers) proposalWorkers.shutdown()
        try { surface.close() } catch (Throwable ignored) {}
    }

    private MessageRenderer renderer() {
        new MessageRenderer(orchestrator.plannerConfig.messaging.timezone ?: orchestrator.plannerConfig.timezone,
            config.slack.channel, orchestrator.plannerConfig.messaging.riskDeadlineDays,
            todoistcaldavsync.planner.scheduling.DeadlinePolicy.from(orchestrator.plannerConfig))
    }

    private static Duration overrideHorizon(Duration configured, Map overrides) {
        def raw = overrides.horizon
        if (raw == null) return configured
        Duration value = raw instanceof Duration ? raw as Duration : Duration.parse(raw.toString())
        if (value < Duration.ofMinutes(5) || value > Duration.ofDays(90)) throw new IllegalArgumentException('feedback horizon override must be PT5M..P90D')
        value
    }

    private static String normalizeAiAction(String action) {
        switch (action?.toUpperCase(Locale.ROOT)) {
            case 'APPROVE': return 'approve'
            case 'APPLY_SAFE': return 'apply_safe'
            case 'REJECT': return 'reject'
            case 'REQUEST_CHANGES': return 'replan'
            default: return null
        }
    }

    private PublishedMessage safeReply(String channel, String thread, String text, String key) {
        try { surface.reply(channel, thread, text, key) }
        catch (Throwable t) { LOG.warn("SmartPlanner reply failed: ${safeError(t)}".toString()); null }
    }

    private void safeStatus(String channel, String thread) {
        try { surface.setWorkingStatus(channel, thread, config.slack.workingStatus.toString(), config.slack.loadingMessages as List<String>) }
        catch (Throwable t) { LOG.warn("SmartPlanner status update failed non-fatally: ${safeError(t)}".toString()) }
    }

    private void safeClearStatus(String channel, String thread) {
        try { surface.clearWorkingStatus(channel, thread) }
        catch (Throwable t) { LOG.warn("SmartPlanner status clear failed non-fatally: ${safeError(t)}".toString()) }
    }

    private String formatStatus() {
        String header = "Readiness: `${started.get() ? 'ready' : 'stopped'}`; Socket Mode: `${surface.isConnected() ? 'connected' : 'disconnected'}`."
        Map snapshot = statusSnapshot()
        List<String> runs = config.planningRuns().collect { Map run ->
            String name = run.name.toString()
            Map status = snapshot[name] as Map
            String last = status.completedAt ?: status.at ?: 'never'
            String next = status.nextRunAt ?: 'not scheduled'
            if (run.calendar) return "• `${name}`: `${status.state}`; next calendar `${status.nextCalendarLocal}` (${status.nextCalendarRunAt}); occurrence `${status.occurrence ?: status.lastOccurrence}`; retry `${status.retryAt ?: 'none'}` attempt `${status.retryAttempt}`; skipped `${status.skippedCount}` `${status.skippedRange ?: ''}`; possible duplicate `${status.possibleDuplicate}` key `${status.deliveryKey ?: 'none'}`"
            "• `${name}`: `${status.state}`; active `${running[name]?.get() == true}`; pending `${pending[name]?.get() == true}`; last `${last}`; next `${next}`"
        }
        Map authorities = snapshot.authorities
        String authority = "Authorities: forward sync `${authorities.forwardSync}`, reverse sync `${authorities.reverseSync}`, lifecycle `${authorities.lifecycle}`, plan mode `${authorities.planMode}`."
        String sync = "Sync: `${runtimeStatus['sync']?.state ?: 'DISABLED'}`; last success `${runtimeStatus['sync']?.lastSuccessAt ?: 'never'}`; next `${runtimeStatus['sync']?.nextRunAt ?: 'not scheduled'}`."
        Map recovery = snapshot.slackRecovery
        String slackRecovery = "Slack recovery: retained requests `${recovery.retainedRequests}`; retry timer scheduled `${recovery.retryTimerScheduled}`."
        String diagnostics = ''
        Map live = RunDiagnostics.shared().liveSnapshot()
        if (live) {
            diagnostics = live.values().collect { row ->
                "Progress: phase `${row.phase ?: 'waiting'}` checked `${row.checked}/${row.total ?: 'unknown'}` elapsed `${row.elapsed_ms} ms`."
            }.join('\n')
        }
        ([header, authority, sync, slackRecovery, diagnostics] + (runs ?: ['No planning runs configured.'])).findAll { it }.join('\n')
    }

    private static <T> T inPhase(RunDiagnostics.Scope scope, String phase, Closure<T> action) {
        if (scope == null) return action.call()
        T value = null
        scope.phase(phase) { value = action.call() }
        value
    }

    private <T> T withScope(String kind, String trigger, int attempt, Closure<T> action, boolean[] retryPending = null) {
        RunDiagnostics.Scope scope = RunDiagnostics.boundOrShared().open(kind: kind, trigger: trigger, attempt: attempt, inherit: true)
        if (kind == 'proposal') scope.workload('slack_delivery_confirmed', 0)
        try {
            T value = action.call()
            scope.finishWork(retryPending != null && retryPending[0])
            value
        } catch (Throwable failure) {
            scope.end('failed', 'unknown')
            scope.finishWork(true)
            throw failure
        }
    }



    private Map captureProposalBaseline(String operation) {
        withImmediateWriter(operation) {
            Optional lease = orchestrator.applicationState.tryMutationLease()
            if (!lease.present) throw new ProposalRetryable('proposal writer is busy; retry shortly')
            try { orchestrator.applicationState.capturePlanningState() }
            finally { (lease.get() as Closure).call() }
        }
    }

    private <T> T withImmediateWriter(String operation, Closure<T> action) {
        def observation = RunDiagnostics.observeLock('daemon_mutation', mutationLock, 'reentrant', 'try', operation)
        if (mutationLock.isHeldByCurrentThread() || !mutationLock.tryLock()) {
            observation.rejected()
            throw new ProposalRetryable('proposal writer is busy; retry shortly')
        }
        try {
            observation.acquired()
            action.call()
        } finally {
            releaseWriter(observation)
        }
    }

    private Plan prepareProposal(Instant start, Instant end, String predecessor, Map overrides, boolean prePlanWriteback = false) {
        if (orchestrator.plannerConfig.routing == null) {
            if (prePlanWriteback) withWriter {
                inPhase(RunDiagnostics.current(), 'pre_plan_reconciliation') {
                    orchestrator.pollCalendarWriteback(start, end)
                }
            }
            return orchestrator.preview(start, end, predecessor, overrides)
        }
        prepareFromCurrentBaseline { Map baseline, Closure validate ->
            orchestrator.preview(start, end, predecessor, overrides, baseline, validate)
        }
    }

    private static class ProposalRetryable extends IllegalStateException {
        ProposalRetryable(String message) { super(message) }
    }

    private static final class PlanningRunBusy extends ProposalRetryable {
        final String runName
        PlanningRunBusy(String runName) {
            super('Planning run is already active; retry shortly')
            this.runName = runName
        }
    }

    private static final class ChangedProposalBaseline extends ProposalRetryable {
        ChangedProposalBaseline() { super('planning baseline changed; retry shortly') }
    }

    private Plan prepareFromCurrentBaseline(Closure<Plan> prepare) {
        for (int attempt = 0; ; attempt++) {
            Map baseline = captureProposalBaseline('proposal_capture')
            if (todoistcaldavsync.planner.state.ApplicationStateStore.hasPendingPlanningOperations(baseline)) {
                throw new ProposalRetryable('pending routed operation blocks planning; reconcile first')
            }
            try {
                return prepare.call(baseline, {
                    if (baseline != captureProposalBaseline('proposal_validation')) throw new ChangedProposalBaseline()
                })
            } catch (ChangedProposalBaseline changed) {
                if (attempt == 1) throw changed
            }
        }
    }

    private <T> T withWriter(Closure<T> action) {
        withWriter('writer_transition', action)
    }

    private <T> T withWriter(String operation, Closure<T> action) {
        def observation = RunDiagnostics.observeLock('daemon_mutation', mutationLock, 'reentrant', 'blocking', operation)
        try { mutationLock.lock() }
        catch (Throwable failure) { observation.failed(failure); throw failure }
        try {
            observation.acquired()
            action.call()
        } finally { releaseWriter(observation) }
    }

    private void releaseWriter(RunDiagnostics.LockObservation observation) {
        try { mutationLock.unlock() }
        catch (Throwable failure) { observation.releaseFailed(); throw failure }
        observation.released()
    }

    private <T> T inProposalWorker(Closure<T> action) {
        Thread current = Thread.currentThread()
        boolean entered = activeProposals.add(current)
        try {
            requireOpenPublication()
            action.call()
        } finally { if (entered) activeProposals.remove(current) }
    }

    private static String safeError(Throwable t) {
        String message = t?.message?.replaceAll(/[\r\n]+/, ' ') ?: t?.class?.simpleName ?: 'unknown error'
        message.length() > 240 ? message.substring(0, 240) + '…' : message
    }

    void awaitTermination() {
        while (started.get() && !Thread.currentThread().isInterrupted()) {
            try { Thread.sleep(1000) } catch (InterruptedException e) { Thread.currentThread().interrupt(); break }
        }
        if (fatalFailure != null) {
            throw new IllegalStateException("SmartPlanner terminated after fatal required-provider authentication failure: ${safeError(fatalFailure)}",
                fatalFailure)
        }
    }

    @Override
    void close() {
        if (!closed.compareAndSet(false, true)) return
        if (surface instanceof SlackSocketModeMessagingSurface) ((SlackSocketModeMessagingSurface) surface).stopAdmission()
        ExecutorService fallback = RunDiagnostics.withMonitor('daemon_lifecycle_monitor', this, 'close') {
            started.set(false)
            activeAiRequests.each { it.interrupt() }
            calendarTimer.shutdownNow()
            if (ownsProposalWorkers) proposalWorkers.shutdownNow()
            fallbackWorkLane?.shutdownNow()
            scheduler.shutdownNow()
            fallbackWorkLane
        }
        // Wait outside the daemon monitor. A worker blocked entering a synchronized
        // method cannot finish, and therefore cannot release journal ownership, while
        // close() holds that monitor.
        long budget = (config.daemon.shutdownTimeout as Duration).toMillis()
        Thread current = Thread.currentThread()
        boolean enteredWorker = activeEvents.contains(current) || activeProposals.contains(current)
        if (!enteredWorker) {
            try { scheduler.awaitTermination(budget, TimeUnit.MILLISECONDS) }
            catch (InterruptedException e) { Thread.currentThread().interrupt() }
            if (ownsProposalWorkers) {
                try { proposalWorkers.awaitTermination(budget, TimeUnit.MILLISECONDS) }
                catch (InterruptedException e) { Thread.currentThread().interrupt() }
            }
            if (fallback != null) {
                try { fallback.awaitTermination(budget, TimeUnit.MILLISECONDS) }
                catch (InterruptedException e) { Thread.currentThread().interrupt() }
            }
        }
        try { surface.close() } finally {
            try { orchestrator.close() } finally {
                boolean lanesDone = scheduler.isTerminated() && calendarTimer.isTerminated() &&
                    (!ownsProposalWorkers || proposalWorkers.isTerminated()) &&
                    (fallback == null || fallback.isTerminated()) && activeEvents.empty && activeProposals.empty
                if (lanesDone) calendarJournal?.close()
                else {
                    Thread release = new Thread({
                        while (!scheduler.awaitTermination(1, TimeUnit.DAYS)) { }
                        if (!calendarTimer.is(scheduler)) while (!calendarTimer.awaitTermination(1, TimeUnit.DAYS)) { }
                        if (ownsProposalWorkers) while (!proposalWorkers.awaitTermination(1, TimeUnit.DAYS)) { }
                        if (fallback != null) while (!fallback.awaitTermination(1, TimeUnit.DAYS)) { }
                        while (!activeEvents.empty || !activeProposals.empty) Thread.sleep(100)
                        calendarJournal?.close()
                    } as Runnable, 'smartplanner-state-release')
                    release.daemon = false
                    release.start()
                    if (!enteredWorker) {
                        try { release.join(budget) } catch (InterruptedException e) { Thread.currentThread().interrupt() }
                    }
                }
            }
        }
    }
}

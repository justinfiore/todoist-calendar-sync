package todoistcaldavsync.planner.messaging

import com.slack.api.bolt.App
import com.slack.api.bolt.AppConfig
import com.slack.api.bolt.response.Response
import com.slack.api.model.event.AppMentionEvent
import com.slack.api.model.event.MessageEvent
import com.slack.api.socket_mode.SocketModeClient
import com.slack.api.socket_mode.SocketModeClient.Backend
import com.slack.api.bolt.socket_mode.SocketModeApp
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import todoistcaldavsync.planner.adapters.SlackMessagePages
import todoistcaldavsync.planner.adapters.SlackMessagingGateway
import todoistcaldavsync.planner.domain.DeliveryReceipt
import todoistcaldavsync.planner.domain.Message
import todoistcaldavsync.planner.state.DeliveryLedger

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.function.Consumer

/** Slack Socket Mode inbound events plus channel/thread Web API delivery. */
final class SlackSocketModeMessagingSurface implements MessagingSurface {
    private static final Logger LOG = LoggerFactory.getLogger(SlackSocketModeMessagingSurface)
    private static enum Admission { ACCEPTED, INVALID, BUSY }
    private final Map config
    private final Closure<String> envLookup
    private final Closure<Map> apiTransport
    private final ExecutorService callbacks
    private final ExecutorService informationalCallbacks
    private final boolean ownsInformationalCallbacks
    private final DeliveryLedger deliveryLedger
    private final Closure<Boolean> connectionProbe
    private volatile Consumer<MessagingEvent> handler
    private volatile boolean connected
    private volatile boolean admissionClosed
    private volatile SocketModeApp socketModeApp
    private SlackMessagingGateway outbound
    private String botToken
    private String teamId
    private Closure<Map> reviewResolver
    private final ExecutorService reviewCallbacks = boundedLane(16, 'smartplanner-slack-review')
    private final Map<String, Map> reviewSessions = new java.util.concurrent.ConcurrentHashMap<>()

    void configureReview(Closure<Map> resolver) { reviewResolver = resolver }

    SlackSocketModeMessagingSurface(Map config,
                                    Closure<String> envLookup = { String name -> System.getenv(name) },
                                    Closure<Map> apiTransport = null,
                                    ExecutorService callbackExecutor = null,
                                    DeliveryLedger deliveryLedger = null,
                                    Closure<Boolean> connectionProbe = null,
                                    ExecutorService informationalExecutor = null) {
        this.config = Collections.unmodifiableMap(new LinkedHashMap(config ?: [:]))
        this.envLookup = envLookup ?: ({ String name -> System.getenv(name) })
        this.apiTransport = apiTransport
        this.deliveryLedger = deliveryLedger
        this.connectionProbe = connectionProbe
        int queueCapacity = (config?.eventQueueCapacity ?: 100) as int
        this.callbacks = callbackExecutor ?: boundedLane(queueCapacity, 'smartplanner-slack-events')
        if (informationalExecutor != null) {
            this.informationalCallbacks = informationalExecutor
            this.ownsInformationalCallbacks = false
        } else {
            this.informationalCallbacks = boundedLane(queueCapacity, 'smartplanner-slack-info')
            this.ownsInformationalCallbacks = true
        }
    }

    private static ThreadPoolExecutor boundedLane(int queueCapacity, String threadName) {
        new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(queueCapacity), { Runnable r ->
                Thread t = new Thread(r, threadName)
                t.daemon = false
                t
            } as java.util.concurrent.ThreadFactory, new ThreadPoolExecutor.AbortPolicy())
    }

    /**
     * Informational commands share handleCommand's first-token rules: status, help,
     * and empty command text. Classification selects capacity, never authority.
     */
    static boolean informationalCommand(MessagingEvent event) {
        if (event == null || !event.isCommand()) return false
        String trimmed = (event.text ?: '').trim()
        if (!trimmed) return true
        int space = 0
        while (space < trimmed.length() && Character.isWhitespace(trimmed.charAt(space))) space++
        int end = space
        while (end < trimmed.length() && !Character.isWhitespace(trimmed.charAt(end))) end++
        String verb = trimmed.substring(space, end).toLowerCase(Locale.ROOT)
        verb == 'status' || verb == 'help'
    }

    @Override
    void start(Consumer<MessagingEvent> eventHandler) {
        todoistcaldavsync.planner.observability.RunDiagnostics.withMonitor('slack_lifecycle_monitor', this, 'start') {
            startUnderMonitor(eventHandler)
        }
    }

    private void startUnderMonitor(Consumer<MessagingEvent> eventHandler) {
        if (connected) return
        if (eventHandler == null) throw new IllegalArgumentException('event handler is required')
        this.handler = eventHandler
        this.botToken = requireSecret(config.botTokenEnv?.toString(), 'Slack bot token')
        String appToken = requireSecret(config.appTokenEnv?.toString(), 'Slack app-level token')
        Map outboundOptions = [mode: 'chat_api', botTokenOverride: botToken,
            destination: config.channel?.toString(), timeout: Duration.ofSeconds(10),
            maxRequestBytes: 32_768L, maxResponseBytes: 1_048_576L]
        if (apiTransport != null) {
            outboundOptions.transport = { SlackMessagingGateway.HttpCall call ->
                Map payload = new JsonSlurper().parseText(call.body) as Map
                Map result = new LinkedHashMap(apiTransport.call('chat.postMessage', payload, botToken) as Map ?: [:])
                def statusRaw = result.remove('_httpStatus')
                int status = statusRaw == null ? 200 : statusRaw as int
                new SlackMessagingGateway.HttpResult(status, JsonOutput.toJson(result))
            }
        }
        this.outbound = new SlackMessagingGateway(outboundOptions)
        this.teamId = callApi('auth.test', [:]).team_id?.toString()
        if (!teamId) throw new SlackSurfaceException('Slack workspace identity is unavailable')

        this.socketModeApp = new SocketModeApp(appToken, Backend.JavaWebSocket, createSlackApp())
        this.socketModeApp.startAsync()
        this.connected = true
    }

    /** SDK handler wiring is independent of opening the outbound socket. */
    App createSlackApp() {
        App app = new App(AppConfig.builder().singleTeamBotToken(botToken).build())
        String command = config.command?.toString() ?: '/smartplanner'
        app.command(command) { req, ctx ->
            def p = req.payload
            Admission admission = admit(new MessagingEvent(
                eventId: firstNonblank(p.triggerId, "command:${p.channelId}:${p.userId}:${System.nanoTime()}"),
                type: 'command', actorId: p.userId, channelId: p.channelId,
                messageTs: null, threadTs: null, text: p.text ?: '', bot: false))
            String appName = config.appName ?: 'SmartPlanner'
            return ctx.ack(admission == Admission.ACCEPTED
                ? "${appName} accepted the request."
                : admission == Admission.INVALID
                    ? "${appName} rejected the request because it exceeds the configured event-size limit."
                    : "${appName} is busy and did not accept the request; retry shortly.")
        }
        app.event(AppMentionEvent) { req, ctx ->
            AppMentionEvent e = req.event
            Admission admission = admit(new MessagingEvent(eventId: req.eventId ?: "mention:${e.channel}:${e.ts}",
                type: 'app_mention', actorId: e.user, channelId: e.channel,
                messageTs: e.ts, threadTs: e.threadTs, text: stripLeadingMention(e.text), bot: false))
            return admission == Admission.BUSY ? busyResponse() : ctx.ack()
        }
        app.event(MessageEvent) { req, ctx ->
            MessageEvent e = req.event
            Admission admission = admit(new MessagingEvent(eventId: req.eventId ?: "message:${e.channel}:${e.ts}",
                type: 'thread_reply', actorId: e.user, channelId: e.channel,
                messageTs: e.ts, threadTs: e.threadTs, text: e.text ?: '',
                bot: e.botId != null || e.subtype == 'bot_message'))
            return admission == Admission.BUSY ? busyResponse() : ctx.ack()
        }
        app.blockAction(java.util.regex.Pattern.compile('review_.*')) { req, ctx ->
            boolean accepted = enqueueReview(sdkPayload(req.payload))
            accepted ? ctx.ack() : busyResponse()
        }
        app.viewSubmission('review_feedback') { req, ctx ->
            boolean accepted = enqueueReview(sdkPayload(req.payload))
            // Keep the form open while interpretation runs. No slow inference in Slack's ack deadline.
            Response.json(200, [response_action: 'errors',
                errors: [feedback: accepted ? '⏳ Interpreting your feedback… The popup will show progress and the result.' :
                    'Busy; nothing accepted. Try again.']])
        }
        app
    }

    private static Map sdkPayload(Object payload) {
        new JsonSlurper().parseText(com.slack.api.util.json.GsonFactory.createSnakeCase().toJson(payload)) as Map
    }

    private boolean enqueueReview(Map payload) {
        long admittedAt = System.nanoTime()
        payload.reviewDeadline = admittedAt + 2_000_000_000L
        try {
            reviewCallbacks.execute({
                try {
                    if (payload.trigger_id && !payload.view && System.nanoTime() - admittedAt > 2_000_000_000L) {
                        reviewFallback(payload, 'Review trigger expired. Click Review again, or request full text.')
                    } else handleReview(payload)
                } catch (Throwable ignored) {
                    reviewFallback(payload, 'Review could not open or update. Click Review again, or request full text.')
                }
            } as Runnable)
            true
        } catch (java.util.concurrent.RejectedExecutionException ignored) { false }
    }

    /** Local-only read lane. Resolver authorizes retained data; all side effects enter the daemon work lane. */
    void handleReview(Map payload) {
        if (!teamId || payload.team?.id != teamId || !reviewResolver) return
        reviewSessions.entrySet().removeIf { it.value.expiresAt < System.currentTimeMillis() }
        String actor = payload.user?.id
        Map action = payload.actions ? payload.actions[0] as Map : [:]
        String name = payload.type == 'view_submission' ? 'preview' : action.action_id?.toString()?.replaceFirst('^review_', '')
        String oldToken = payload.view?.private_metadata
        Map prior = oldToken ? reviewSessions[oldToken] : null
        if (oldToken && (!prior || prior.actor != actor || prior.team != teamId || prior.viewId != payload.view?.id)) {
            reviewFallback(payload, 'This private review expired. Reopen the candidate from its shared brief.')
            return
        }
        Map session = prior ? new LinkedHashMap(prior) : [actor: actor, team: teamId,
            reference: action.value, channel: payload.channel?.id, thread: payload.message?.thread_ts ?: payload.message?.ts,
            state: [:]]
        session.state = new LinkedHashMap(session.state as Map)
        Map review = reviewResolver.call(session.reference, actor, session.channel, session.thread)
        if (!review) {
            reviewFallback(payload, 'This candidate is unavailable or access was denied. No action was taken.')
            return
        }
        if (name == 'latest') {
            if (!review.latestReference) return
            session.reference = review.latestReference
            session.channel = review.latestChannel ?: session.channel
            session.thread = review.latestThread ?: session.thread
            review = reviewResolver.call(session.reference, actor, session.channel, session.thread)
            if (!review) return
            session.state = [:]
        }
        Map state = session.state
        state.remove('notice')
        if (name == 'details' || name == 'full_text' || name in ['preview', 'generate', 'apply']) {
            if (name == 'apply' && state.screen != 'apply') return
            if (name == 'generate' && state.screen != 'confirm_feedback') return
            if (name == 'preview' && state.screen != 'feedback') return
            String feedback = name == 'preview' ? payload.view?.state?.values?.feedback?.request?.value?.toString() : ''
            if (name == 'preview') state.feedbackText = feedback ?: ''
            String token = oldToken ?: "${session.reference}:details"
            MessagingEvent intent = new MessagingEvent(eventId: "review:${actor}:${token}:${name}", type: 'review_intent',
                actorId: actor, channelId: session.channel, threadTs: session.thread,
                text: feedback, review: [reference: session.reference, intent: name, workspace: teamId,
                    confirmationHash: state.confirmationHash, sessionToken: oldToken])
            boolean queued = enqueue(intent)
            if (!queued) {
                state.notice = 'Busy; no request accepted. Try again.'
            } else {
                state.notice = name in ['preview', 'generate'] ? null :
                    'Request queued. The shared thread will report accepted work and its actual outcome. Closing does not cancel work.'
                if (name == 'preview') state.screen = 'interpreting'
                if (name == 'generate') state.putAll([screen: 'revision_status', revisionPhase: 'queued', revisionMessage: null])
                if (name == 'apply') state.screen = 'plan'
            }
            if (!oldToken) return
            // Keep the same token while asynchronous interpretation/generation updates this view.
            if (name in ['preview', 'generate']) {
                showReview(review, session, null, payload.view?.id?.toString(), payload.view?.hash?.toString(), oldToken, queued)
                return
            }
        } else if (name == 'section') {
            String selected = action.selected_option?.value
            if (!SlackReviewViews.SECTIONS.containsKey(selected)) return
            state.putAll([section: selected, page: 0, screen: 'plan'])
        } else if (name == 'date') {
            String date = action.selected_date
            def f = review.message.metadata.reviewFacts
            def day = java.time.LocalDate.parse(date)
            def zone = java.time.ZoneId.of(f.zone)
            if (day < Instant.parse(f.rangeStart).atZone(zone).toLocalDate() || day > Instant.parse(f.rangeEnd).atZone(zone).toLocalDate()) {
                state.notice = 'Choose a date within the reviewed range.'
            } else state.putAll([date: date, page: 0])
        } else if (name == 'next' || name == 'previous') state.page = ((state.page ?: 0) as int) + (name == 'next' ? 1 : -1)
        else if (name == 'detail_next' || name == 'detail_previous') state.detailPage = ((state.detailPage ?: 0) as int) + (name == 'detail_next' ? 1 : -1)
        else if (name?.startsWith('task_')) {
            int index = Integer.parseInt(name.substring(5))
            if (index < 0 || index >= (state.visible ?: []).size()) return
            state.putAll([entry: state.visible[index], screen: 'detail', detailPage: 0])
        } else if (name in ['risks', 'feedback_conflicts']) state.putAll([section: name, page: 0, screen: 'plan'])
        else if (name == 'unchanged') { state.includeUnchanged = !state.includeUnchanged; state.page = 0 }
        else if (name == 'reasoning') { state.detailedReasoning = !state.detailedReasoning; state.page = 0 }
        else if (name == 'back') state.screen = 'plan'
        else if (name == 'confirm_apply') state.screen = 'apply'
        else if (name == 'feedback') state.putAll([screen: 'feedback', detailPage: 0])
        else if (!(name in ['open', 'latest'])) return
        if (!payload.view && payload.reviewDeadline && System.nanoTime() > (payload.reviewDeadline as long)) {
            reviewFallback(payload, 'Review trigger expired. Click Review again, or request full text.')
            return
        }
        showReview(review, session, payload.trigger_id?.toString(), payload.view?.id?.toString(), payload.view?.hash?.toString(), oldToken)
    }

    private void showReview(Map review, Map session, String trigger, String viewId, String hash, String oldToken,
                            boolean preserveToken = false) {
        if (reviewSessions.size() >= 256 && !oldToken) throw new SlackSurfaceException('Review session capacity reached')
        String token = preserveToken && oldToken ? oldToken : UUID.randomUUID().toString()
        Map view = SlackReviewViews.view(review, session.state as Map, token)
        Map request = viewId ? [view_id: viewId, view: view] : [trigger_id: trigger, view: view]
        if (hash) request.hash = hash
        Map result = callApi(viewId ? 'views.update' : 'views.open', request)
        if (result.ok != true) throw new SlackSurfaceException('Slack review unavailable; use candidate-bound full text')
        session.viewId = result.view?.id ?: viewId
        session.viewHash = result.view?.hash
        session.expiresAt = System.currentTimeMillis() + 30 * 60_000L
        reviewSessions[token] = session
        if (oldToken && oldToken != token) reviewSessions.remove(oldToken)
    }

    /** Cosmetic only; accepted work never depends on a live browsing session or a successful view update. */
    void reviewResult(MessagingEvent event, Map result) {
        // Serialize with loading/navigation updates so a fast result cannot be overwritten by loading.
        try {
            reviewCallbacks.execute({
                String token = event.review.sessionToken
                if (!token) return
                Map prior = reviewSessions[token]
                if (!prior || prior.actor != event.actorId) return
                Map review = reviewResolver.call(prior.reference, prior.actor, prior.channel, prior.thread)
                if (!review) return
                Map session = new LinkedHashMap(prior)
                session.state = new LinkedHashMap(prior.state as Map) + result
                try { showReview(review, session, null, prior.viewId?.toString(), prior.viewHash?.toString(), token,
                    result.screen == 'revision_status') }
                catch (Throwable ignored) { /* shared receipts and fallback remain authoritative */ }
            } as Runnable)
        } catch (java.util.concurrent.RejectedExecutionException ignored) { /* shared receipt remains authoritative */ }
    }

    void refreshReview(Message complete, String reference, String channel, String rootTs, String status) {
        Message brief = SlackReviewViews.brief(complete, reference, status)
        Map payload = new JsonSlurper().parseText(outbound.buildPayload(brief, channel)) as Map
        payload.ts = rootTs
        payload.remove('thread_ts')
        Map result = callApi('chat.update', payload)
        if (result.ok != true) throw new SlackSurfaceException('Shared brief refresh failed; use successor receipt')
    }

    private void reviewFallback(Map payload, String explanation) {
        String channel = payload.channel?.id
        String user = payload.user?.id
        String text = explanation + ' Use the exact `details <proposal-id> <hash-prefix>` command shown in the proposal brief.'
        try {
            if (payload.view?.id) {
                callApi('views.update', [view_id: payload.view.id, hash: payload.view.hash,
                    view: [type: 'modal', title: SlackReviewViews.plain('Review unavailable'), close: SlackReviewViews.plain('Close'),
                        blocks: [SlackReviewViews.section(SlackReviewViews.escape(text))]]])
            } else if (channel && user) callApi('chat.postEphemeral', [channel: channel, user: user, text: text])
        }
        catch (Throwable ignored) { }
    }

    @Override
    PublishedMessage publishProposal(Message message) {
        requireConnected()
        return fromReceipt(publish(message))
    }

    @Override
    PublishedMessage publishScheduledProposal(Message message) {
        requireConnected()
        if (deliveryLedger == null) throw new IllegalStateException('Calendar publication requires a durable delivery ledger')
        fromReceipt(publish(message, true))
    }

    @Override
    PublishedMessage reply(String channelId, String threadTs, String text, String idempotencyKey) {
        requireConnected()
        Message message = Message.builder()
            .kind('approval_status')
            .subject(null)
            .body(text ?: '')
            .destination(channelId ?: config.channel?.toString())
            .idempotencyKey(idempotencyKey)
            .createdAt(Instant.now())
            .metadata([threadTs: threadTs])
            .build()
        return fromReceipt(publish(message))
    }

    @Override
    void setWorkingStatus(String channelId, String threadTs, String status, List<String> loadingMessages) {
        if (!channelId || !threadTs) return
        Map payload = [channel_id: channelId, thread_ts: threadTs, status: status ?: '']
        if (loadingMessages) payload.loading_messages = loadingMessages
        Map result = callApi('assistant.threads.setStatus', payload)
        if (result.ok != true) {
            throw new SlackSurfaceException(result.error?.toString() ?: 'Slack status API rejected request')
        }
    }

    @Override
    void clearWorkingStatus(String channelId, String threadTs) {
        setWorkingStatus(channelId, threadTs, '', [])
    }

    @Override
    boolean isConnected() {
        if (!connected) return false
        if (connectionProbe != null) {
            try { return connectionProbe.call() == true }
            catch (Throwable ignored) { return false }
        }
        SocketModeApp app = socketModeApp
        if (app == null) return true // injected outbound-only test seam
        try {
            return !app.isClientStopped() && app.client != null && app.client.verifyConnection()
        } catch (Throwable ignored) {
            return false
        }
    }

    @Override
    void close() {
        stopAdmission()
        todoistcaldavsync.planner.observability.RunDiagnostics.withMonitor('slack_lifecycle_monitor', this, 'close') {
            connected = false
            if (socketModeApp != null) {
                try { socketModeApp.stop() } catch (Exception ignored) {}
                socketModeApp = null
            }
            callbacks.shutdown()
            reviewCallbacks.shutdown()
            reviewSessions.clear()
            if (ownsInformationalCallbacks) informationalCallbacks.shutdown()
        }
        if (enteredCallbacks.contains(Thread.currentThread())) return
        try { callbacks.awaitTermination(5, TimeUnit.SECONDS) } catch (InterruptedException e) { Thread.currentThread().interrupt() }
        if (ownsInformationalCallbacks) {
            try { informationalCallbacks.awaitTermination(5, TimeUnit.SECONDS) } catch (InterruptedException e) { Thread.currentThread().interrupt() }
        }
    }

    private final Object admission = new Object()

    void stopAdmission() { synchronized (admission) { admissionClosed = true } }

    private final Set<Thread> enteredCallbacks = java.util.concurrent.ConcurrentHashMap.newKeySet()

    boolean enqueue(MessagingEvent event) {
        admit(event) == Admission.ACCEPTED
    }

    /** Work-lane seam for recovery admission. Not the proposal executor. */
    ExecutorService workLane() { callbacks }

    private final Set<String> queuedWork = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private volatile Runnable workCompletion

    void onWorkCompletion(Runnable completion) { workCompletion = completion }

    boolean enqueueRecovered(MessagingEvent event) {
        admit(event, true) == Admission.ACCEPTED
    }

    private Admission admit(MessagingEvent event) {
        admit(event, false)
    }

    private Admission admit(MessagingEvent event, boolean recovering) {
        if (event == null) return Admission.INVALID
        int maxChars = (config.maxEventTextChars ?: 4000) as int
        if ((event.text ?: '').length() > maxChars) {
            LOG.warn("SmartPlanner ignored oversized Slack event ${event.eventId ?: 'unknown'}".toString())
            return Admission.INVALID
        }
        ExecutorService lane = !recovering && informationalCommand(event) ? informationalCallbacks : callbacks
        // A retained informational event re-enters on the work lane; reserve its
        // identity against live intake there and on the informational lane.
        String reserved = event.eventId
        String workId = todoistcaldavsync.planner.observability.RunDiagnostics.admissionId()
        Runnable task = {
            Thread callback = Thread.currentThread()
            enteredCallbacks.add(callback)
            try {
                for (int attempt = 1; attempt <= 3; attempt++) {
                    try {
                        todoistcaldavsync.planner.observability.RunDiagnostics.admitted(workId) { handler?.accept(event) }
                        return
                    } catch (Throwable t) {
                        LOG.warn("SmartPlanner Slack event attempt ${attempt} failed: ${t.class.simpleName}".toString())
                        if (recovering || attempt == 3) return
                        try { Thread.sleep(100L * attempt) }
                        catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt()
                            return
                        }
                    }
                }
            } finally {
                enteredCallbacks.remove(callback)
                if (reserved) queuedWork.remove(reserved)
                // A live informational duplicate can temporarily cover a retained work item.
                workCompletion?.run()
            }
        } as Runnable
        synchronized (admission) {
            if (admissionClosed) return Admission.BUSY
            if (reserved && !queuedWork.add(reserved)) return Admission.ACCEPTED
            try {
                lane.execute(task)
                return Admission.ACCEPTED
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
                if (reserved) queuedWork.remove(reserved)
            }
        }
        return Admission.BUSY
    }

    private static Response busyResponse() {
        Response.builder().statusCode(503).body('SmartPlanner callback queue is full; retry this event.').build()
    }

    /**
     * Delivers the message. One that exceeds a Slack message goes out page by page, the later
     * pages as replies in the first page's thread. Each page has its own ledger entry, so a retry
     * resumes after the last delivered page instead of reposting the channel message, and the
     * message's own key is DELIVERED only once every page is.
     */
    private DeliveryReceipt publish(Message message, boolean calendarPublication = false) {
        // Without a ledger there is nothing to resume from; the gateway posts the pages itself.
        List<Message> pages = deliveryLedger == null ? [message]
            : SlackMessagePages.split(message, SlackMessagingGateway.SLACK_TEXT_LIMIT)
        if (pages.size() == 1) return durableSend(message, calendarPublication) { outbound.send(message) }
        durableSend(message, calendarPublication) {
            DeliveryReceipt first = null
            for (Message unsent : pages) {
                Message page = SlackMessagePages.inThread(unsent, first)
                DeliveryReceipt sent = durableSend(page, calendarPublication) { outbound.send(page) }
                if (sent.status != 'DELIVERED') return pageFailure(message, page, sent)
                first = first ?: sent
            }
            SlackMessagingGateway.wholeReceipt(message, first, pages.size())
        }
    }

    private static DeliveryReceipt pageFailure(Message message, Message page, DeliveryReceipt sent) {
        DeliveryReceipt.builder().id("failed-${UUID.randomUUID()}").idempotencyKey(message.idempotencyKey)
            .kind(message.kind).destination(message.destination).planId(message.planId)
            .planVersion(message.planVersion).planHash(message.planHash).proposalId(message.proposalId)
            .status('FAILED').attemptedAt(sent.attemptedAt ?: Instant.now()).completedAt(Instant.now())
            // A page whose outcome is unknown leaves the whole message unknown, not retryable.
            .errorClassification(sent.status == 'UNKNOWN' ? 'UNKNOWN' : (sent.errorClassification ?: 'PROVIDER'))
            .errorMessage("page ${page.metadata.page.index} of ${page.metadata.page.count}: ${sent.errorMessage ?: 'Slack delivery failed'}")
            .metadata([transport: 'slack_socket_mode', failedPageKey: page.idempotencyKey]).build()
    }

    private DeliveryReceipt durableSend(Message message, boolean calendarPublication,
                                        Closure<DeliveryReceipt> deliver) {
        if (deliveryLedger == null) return deliver.call()
        Instant attempted = Instant.now()
        Map metadata = [transport: 'slack_socket_mode']
        if (calendarPublication) metadata.payloadHash = message.payloadHash()
        DeliveryReceipt pending = DeliveryReceipt.builder()
            .id("pending-${UUID.randomUUID()}").idempotencyKey(message.idempotencyKey)
            .kind(message.kind).destination(message.destination).planId(message.planId)
            .planVersion(message.planVersion).planHash(message.planHash).proposalId(message.proposalId)
            .status('PENDING').attemptedAt(attempted).metadata(metadata)
            .build()
        def claim = calendarPublication ? deliveryLedger.tryClaimCalendarPublication(pending)
            : deliveryLedger.tryClaimPending(message.idempotencyKey, pending)
        if (!claim.claimed) {
            if (claim.existing?.status == 'DELIVERED') return claim.existing
            throw new SlackSurfaceException("Delivery ${message.idempotencyKey} is not safely resendable: ${claim.reason}")
        }
        try {
            DeliveryReceipt result = deliver.call()
            if (result.status == 'DELIVERED') {
                try {
                    return deliveryLedger.recordDelivered(result)
                } catch (Throwable ledgerFailure) {
                    DeliveryReceipt unknown = copyReceipt(result, 'UNKNOWN', 'LEDGER_FINALIZATION',
                        'Provider accepted message but durable finalization failed; reconciliation required')
                    try { deliveryLedger.transition(message.idempotencyKey, ['PENDING', 'ATTEMPT'] as Set, unknown) }
                    catch (Throwable ignored) {}
                    throw new SlackSurfaceException('Slack delivery succeeded but ledger finalization is unknown; refusing blind resend', ledgerFailure)
                }
            }
            Set<String> ambiguous = ['TIMEOUT', 'TRANSPORT', 'UNKNOWN', 'INTERRUPTED'] as Set
            DeliveryReceipt failed = ambiguous.contains(result.errorClassification)
                ? copyReceipt(result, 'UNKNOWN', 'AMBIGUOUS_DELIVERY',
                    'Slack delivery outcome is unknown; reconcile the channel before retrying')
                : (result.status == 'FAILED' ? result : copyReceipt(result, 'FAILED',
                    result.errorClassification ?: 'PROVIDER', result.errorMessage ?: 'Slack delivery failed'))
            deliveryLedger.transition(message.idempotencyKey, ['PENDING', 'ATTEMPT'] as Set, failed)
            return failed
        } catch (SlackSurfaceException e) {
            throw e
        } catch (Throwable t) {
            DeliveryReceipt failed = DeliveryReceipt.builder()
                .id("failed-${UUID.randomUUID()}").idempotencyKey(message.idempotencyKey)
                .kind(message.kind).destination(message.destination).planId(message.planId)
                .planVersion(message.planVersion).planHash(message.planHash).proposalId(message.proposalId)
                .status('FAILED').attemptedAt(attempted).completedAt(Instant.now())
                .errorClassification('TRANSPORT').errorMessage(t.message ?: t.class.simpleName).build()
            try { deliveryLedger.transition(message.idempotencyKey, ['PENDING', 'ATTEMPT'] as Set, failed) }
            catch (Throwable ignored) {}
            throw new SlackSurfaceException('Slack delivery failed', t)
        }
    }

    private static DeliveryReceipt copyReceipt(DeliveryReceipt source, String status,
                                               String classification, String error) {
        DeliveryReceipt.builder().id("${status.toLowerCase(Locale.ROOT)}-${UUID.randomUUID()}")
            .idempotencyKey(source.idempotencyKey).kind(source.kind).destination(source.destination)
            .planId(source.planId).planVersion(source.planVersion).planHash(source.planHash)
            .proposalId(source.proposalId).status(status).providerMessageId(source.providerMessageId)
            .threadId(source.threadId).channelId(source.channelId).attemptedAt(source.attemptedAt ?: Instant.now())
            .completedAt(Instant.now()).errorClassification(classification).errorMessage(error)
            .metadata(source.metadata).build()
    }

    private Map callApi(String method, Map payload) {
        if (apiTransport != null) return apiTransport.call(method, payload, botToken) as Map
        byte[] body = JsonOutput.toJson(payload).getBytes(StandardCharsets.UTF_8)
        Duration timeout = Duration.ofSeconds(method == 'views.open' ? 1 : 10)
        HttpRequest request = HttpRequest.newBuilder(URI.create("https://slack.com/api/${method}"))
            .timeout(timeout)
            .header('Authorization', "Bearer ${botToken}")
            .header('Content-Type', 'application/json; charset=utf-8')
            .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
        HttpResponse<InputStream> response = HttpClient.newBuilder().connectTimeout(timeout).build()
            .send(request, HttpResponse.BodyHandlers.ofInputStream())
        byte[] responseBody = readBounded(response.body(), 1_048_576L)
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new SlackSurfaceException("Slack API returned HTTP ${response.statusCode()}")
        }
        def parsed = new JsonSlurper().parseText(new String(responseBody, StandardCharsets.UTF_8))
        if (!(parsed instanceof Map)) throw new SlackSurfaceException('Slack API returned a non-object response')
        parsed as Map
    }

    private static byte[] readBounded(InputStream stream, long maximum) {
        if (stream == null) return new byte[0]
        try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192]
            long total = 0
            int count
            while ((count = input.read(buffer)) != -1) {
                total += count
                if (total > maximum) throw new SlackSurfaceException('Slack API response exceeded size limit')
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }

    private static PublishedMessage fromReceipt(DeliveryReceipt receipt) {
        new PublishedMessage(channelId: receipt.channelId ?: receipt.destination,
            messageTs: receipt.providerMessageId, threadTs: receipt.threadId ?: receipt.providerMessageId,
            status: receipt.status, error: receipt.errorMessage)
    }

    private String requireSecret(String envName, String label) {
        if (!envName) throw new SlackSurfaceException("${label} environment-variable name is required")
        String value = envLookup.call(envName)
        if (!value?.trim()) throw new SlackSurfaceException("${label} environment variable ${envName} is missing or blank")
        value.trim()
    }

    private void requireConnected() {
        if (!isConnected() || outbound == null) throw new IllegalStateException('Slack Socket Mode surface is not connected')
    }

    private static String stripLeadingMention(String text) {
        (text ?: '').replaceFirst(/(?i)^\s*<@[A-Z0-9]+>\s*/, '').trim()
    }

    private static String firstNonblank(String first, String fallback) { first?.trim() ? first : fallback }

    static final class SlackSurfaceException extends RuntimeException {
        SlackSurfaceException(String message, Throwable cause = null) { super(message, cause) }
    }
}

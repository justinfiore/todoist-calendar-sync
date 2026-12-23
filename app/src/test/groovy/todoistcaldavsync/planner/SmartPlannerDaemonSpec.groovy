package todoistcaldavsync.planner

import groovy.json.JsonSlurper
import groovy.json.JsonOutput

import spock.lang.Specification
import todoistcaldavsync.planner.adapters.InMemoryCalendarGateway
import todoistcaldavsync.planner.adapters.InMemoryTodoistGateway
import todoistcaldavsync.planner.adapters.CalendarChangeGateway
import todoistcaldavsync.planner.adapters.LifecycleMutation
import todoistcaldavsync.planner.adapters.SlackMessagingGateway
import todoistcaldavsync.planner.adapters.TodoistCommandResult
import todoistcaldavsync.planner.adapters.TodoistCommandState
import todoistcaldavsync.planner.adapters.TodoistLifecycleGateway
import todoistcaldavsync.planner.adapters.TodoistReadGateway
import todoistcaldavsync.planner.adapters.TodoistWriteGateway
import todoistcaldavsync.planner.adapters.TodoistRestGateway
import todoistcaldavsync.planner.adapters.TodoistSyncPage
import todoistcaldavsync.planner.config.PlannerConfig
import todoistcaldavsync.planner.domain.Message
import todoistcaldavsync.planner.domain.AppliedMapping
import todoistcaldavsync.planner.domain.ApplyItemStatus
import todoistcaldavsync.planner.domain.CalendarEvent
import todoistcaldavsync.planner.domain.EventRole
import todoistcaldavsync.planner.domain.ManagedEventIds
import todoistcaldavsync.planner.ai.LlmErrorClass
import todoistcaldavsync.planner.ai.*
import todoistcaldavsync.planner.domain.PlanHash
import todoistcaldavsync.planner.domain.Proposal
import todoistcaldavsync.planner.messaging.InMemoryMessagingSurface
import todoistcaldavsync.planner.messaging.MessagingEvent
import todoistcaldavsync.planner.messaging.MessagingSurface
import todoistcaldavsync.planner.messaging.PublishedMessage
import todoistcaldavsync.planner.messaging.SlackSocketModeMessagingSurface
import todoistcaldavsync.planner.recurrence.TodoistDue
import todoistcaldavsync.planner.state.ConversationStore
import todoistcaldavsync.planner.state.ApplicationStateStore

import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class SmartPlannerDaemonSpec extends Specification {
    Instant initial = Instant.parse('2026-08-16T13:00:00Z')

    /** Historical clock tests drive one admitted proposal at a time. */
    private static final class SteppedProposals extends java.util.concurrent.AbstractExecutorService {
        @Override void execute(Runnable command) { command.run() }
        @Override void shutdown() { }
        @Override List<Runnable> shutdownNow() { [] }
        @Override boolean isShutdown() { false }
        @Override boolean isTerminated() { false }
        @Override boolean awaitTermination(long time, TimeUnit unit) { false }
    }

    private static final class ManualScheduler extends ScheduledThreadPoolExecutor {
        final List<Runnable> fixed = []
        final List<Long> fixedDelayMillis = []
        final List<Map> oneShot = []

        ManualScheduler() { super(1) }

        @Override
        ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
            fixed << command
            fixedDelayMillis << TimeUnit.MILLISECONDS.convert(delay, unit)
            super.schedule({ } as Runnable, 1L, TimeUnit.DAYS)
        }

        @Override
        ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            oneShot << [command: command, delayMillis: TimeUnit.MILLISECONDS.convert(delay, unit)]
            super.schedule({ } as Runnable, 1L, TimeUnit.DAYS)
        }
    }

    private static final class UpdatingSyncClient extends java.net.http.HttpClient {
        private final java.net.http.HttpClient delegate = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(5)).build()
        private final com.github.tomakehurst.wiremock.WireMockServer server
        private final String commandId
        UpdatingSyncClient(com.github.tomakehurst.wiremock.WireMockServer server, String commandId) {
            this.server = server
            this.commandId = commandId
        }
        java.util.Optional<java.net.CookieHandler> cookieHandler() { delegate.cookieHandler() }
        java.util.Optional<java.time.Duration> connectTimeout() { delegate.connectTimeout() }
        java.net.http.HttpClient.Redirect followRedirects() { delegate.followRedirects() }
        java.util.Optional<java.net.ProxySelector> proxy() { delegate.proxy() }
        javax.net.ssl.SSLContext sslContext() { delegate.sslContext() }
        javax.net.ssl.SSLParameters sslParameters() { delegate.sslParameters() }
        java.util.Optional<java.net.Authenticator> authenticator() { delegate.authenticator() }
        java.net.http.HttpClient.Version version() { delegate.version() }
        java.util.Optional<java.util.concurrent.Executor> executor() { delegate.executor() }
        <T> java.net.http.HttpResponse<T> send(java.net.http.HttpRequest request, java.net.http.HttpResponse.BodyHandler<T> handler) {
            if (request.method() == 'POST' && request.uri().path.endsWith('/sync')) {
                server.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(
                    com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo('/api/v1/sync')).willReturn(
                    com.github.tomakehurst.wiremock.client.WireMock.okJson(
                        groovy.json.JsonOutput.toJson([sync_status: [(commandId): 'ok'], sync_token: 'next']))))
            }
            def response = delegate.send(request, handler)
            if (request.method() == 'POST' && request.uri().path.endsWith('/sync')) {
                def posted = server.findAll(com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(
                    com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo('/api/v1/sync')))
                def command = new groovy.json.JsonSlurper().parseText(URLDecoder.decode(posted[-1].bodyAsString.split('commands=')[1], 'UTF-8'))[0]
                if (command.uuid == commandId && command.args.id == 't1' && command.args.priority == 3 &&
                    command.args.deadline == null && command.args.due == null) {
                    String updated = groovy.json.JsonOutput.toJson([id: 't1', content: 'Write report', labels: ['schedule'],
                        priority: 3, deadline: [date: '2026-08-07'], project_id: 'inbox'])
                    server.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(
                        com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo('/api/v1/tasks')).atPriority(1).willReturn(
                        com.github.tomakehurst.wiremock.client.WireMock.okJson("{\"results\":[${updated}]}")))
                    server.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(
                        com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo('/api/v1/tasks/t1')).atPriority(1).willReturn(
                        com.github.tomakehurst.wiremock.client.WireMock.okJson(updated)))
                }
            }
            response
        }
        <T> java.util.concurrent.CompletableFuture<java.net.http.HttpResponse<T>> sendAsync(java.net.http.HttpRequest request, java.net.http.HttpResponse.BodyHandler<T> handler) {
            delegate.sendAsync(request, handler)
        }
        <T> java.util.concurrent.CompletableFuture<java.net.http.HttpResponse<T>> sendAsync(java.net.http.HttpRequest request, java.net.http.HttpResponse.BodyHandler<T> handler, java.net.http.HttpResponse.PushPromiseHandler<T> push) {
            delegate.sendAsync(request, handler, push)
        }
    }

    private static final class LifecycleGateway extends InMemoryTodoistGateway implements TodoistLifecycleGateway {
        final List<String> syncTokens = []

        LifecycleGateway(List<Map> tasks = []) { super(tasks) }

        @Override Map fetchTask(String taskId) { getTask(taskId) }
        @Override TodoistCommandResult updateRecurringDue(String taskId, TodoistDue liveDue,
                                                           String replacementDate, String commandId) {
            new TodoistCommandResult(TodoistCommandState.COMMITTED, commandId)
        }
        @Override TodoistCommandResult updateLifecycleFields(LifecycleMutation mutation) {
            new TodoistCommandResult(TodoistCommandState.COMMITTED, mutation.commandId)
        }
        @Override TodoistSyncPage syncItems(String syncToken) {
            syncTokens << syncToken
            syncToken == '*'
                ? new TodoistSyncPage('bootstrap-token', true, '2026-08-16T13:00:00Z', [])
                : new TodoistSyncPage('caught-up-token', false, null, [])
        }
    }

    private static final class ChangeCalendar extends InMemoryCalendarGateway implements CalendarChangeGateway {
        final CalendarEvent changed
        int changeReads

        ChangeCalendar(CalendarEvent changed) {
            super('Planned', true, [changed])
            this.changed = changed
        }

        @Override Map readChanges(String calendarName, Map state, Set<String> candidateUids,
                                  Instant rangeStart, Instant rangeEnd) {
            changeReads++
            [events: candidateUids.contains(changed.uid) ? [changed] : [], deleted: [],
             state: [cursor: "cursor-${changeReads}"]]
        }
    }

    private static final class FlakySurface implements MessagingSurface {
        Closure beforeProposal
        final InMemoryMessagingSurface delegate = new InMemoryMessagingSurface()
        int remainingProposalFailures
        int remainingDeadlineResultFailures
        Throwable proposalFailure

        @Override void start(java.util.function.Consumer<MessagingEvent> handler) { delegate.start(handler) }
        @Override PublishedMessage publishProposal(Message message) {
            beforeProposal?.call(message)
            if (remainingProposalFailures-- > 0) {
                if (proposalFailure != null) throw proposalFailure
                return new PublishedMessage(channelId: message.destination, status: 'FAILED', error: 'injected failure')
            }
            delegate.publishProposal(message)
        }
        @Override PublishedMessage reply(String channel, String thread, String text, String key) {
            if (key?.startsWith('deadline-result:') && remainingDeadlineResultFailures-- > 0) {
                return new PublishedMessage(channelId: channel, status: 'FAILED', error: 'injected failure')
            }
            delegate.reply(channel, thread, text, key)
        }
        @Override void setWorkingStatus(String channel, String thread, String status, List<String> loading) {
            delegate.setWorkingStatus(channel, thread, status, loading)
        }
        @Override void clearWorkingStatus(String channel, String thread) { delegate.clearWorkingStatus(channel, thread) }
        @Override boolean isConnected() { delegate.connected }
        @Override void close() { delegate.close() }
    }

    private Map config(File stateRoot, Map extra = [:]) {
        Map root = [planner: [mode: 'approval_required', timezone: 'UTC', output_calendar: 'Planned',
            availability: [working_windows: [weekday: ['09:00-17:00']],
                calendars: [[calendar: 'Planned', default_role: 'managed_output']]],
            tasks: [scheduling_eligible_labels: ['schedule'], default_duration_minutes: 30],
            stability: [freeze_within: 'PT2H', require_approval_for_move_within: 'P1D'],
            daemon: [enabled: true, startup_connectivity_check: true, shutdown_timeout: 'PT1S',
                retry: [initial_delay: 'PT5S', max_delay: 'PT1M', multiplier: 2],
                planning_runs: [
                    [name: 'daily', horizon: 'P1D', interval: 'PT10S', initial_delay: 'P30D', run_on_startup: false],
                    [name: 'weekly', horizon: 'P7D', interval: 'P1D', initial_delay: 'P30D', run_on_startup: false]
                ]],
            messaging: [enabled: true, provider: 'slack', slack_mode: 'socket_mode', destination: 'C123',
                bot_token_env: 'SLACK_BOT_TOKEN', app_token_env: 'SLACK_APP_TOKEN', app_name: 'SmartPlanner',
                command: '/smartplanner-qa', loading_messages: ['is planning…']],
            ai: [enabled: false],
            integration: [
                todoist: [base_url: 'https://api.todoist.com/api/v1', token_env: 'TEST_TOKEN'],
                calendar: [provider: 'caldav'],
                caldav: [calendars: [[name: 'Planned', url: 'https://calendar.example.test/planned', auth: [type: 'none']]]],
                feedback: [allowed_actors: ['U1'], rules: [
                    [name: 'approve', pattern: '(?i)^\\s*(yes|approve)\\s*$', action: 'approve'],
                    [name: 'reject', pattern: '(?i)^\\s*(no|reject)(?:\\s+(?<reason>.*))?$', action: 'reject'],
                    [name: 'replan', pattern: '(?i)^\\s*try again\\s*$', action: 'replan',
                        overrides: [priority_overrides: [t1: 4]]],
                    [name: 'ack', pattern: '(?i)^\\s*(ok|ack)\\s*$', action: 'acknowledge']
                ]],
                state: [plans_dir: new File(stateRoot, 'plans').path,
                    applications_dir: new File(stateRoot, 'applications').path,
                    decisions_dir: new File(stateRoot, 'decisions').path,
                    deliveries_dir: new File(stateRoot, 'deliveries').path]
            ]]]
        if (extra) root.planner.putAll(extra)
        root
    }

    private List build(File stateRoot, AtomicReference<Instant> now,
                       MessagingSurface surface = new InMemoryMessagingSurface(), Closure aiProvider = null,
                       TodoistReadGateway todoistRead = null, TodoistWriteGateway todoistWrite = null,
                       ScheduledThreadPoolExecutor scheduler = null, ConversationStore conversationStore = null,
                       Map configExtra = [:], InMemoryCalendarGateway calendarGateway = null,
                       Closure aiGatewayFactory = null) {
        Map root = config(stateRoot, configExtra.findAll { it.key != 'integration' })
        if (configExtra.integration instanceof Map) {
            configExtra.integration.each { key, value ->
                if (root.planner.integration[key] instanceof Map && value instanceof Map) root.planner.integration[key].putAll(value)
                else root.planner.integration[key] = value
            }
        }
        if (aiProvider != null) {
            root.planner.ai = [enabled: true, provider: 'fixture', model: 'fixture-model',
                allowed_suggestion_types: ['conversational_feedback_interpretation', 'temporary_planning_overrides']]
        }
        PlannerConfig planner = PlannerConfig.fromMap(root)
        ProductionIntegrationConfig integration = ProductionIntegrationConfig.fromMap(root, Path.of('.').toAbsolutePath())
        def todoist = new InMemoryTodoistGateway([[id: 't1', content: 'Write report', labels: ['schedule'], priority: 2,
            duration: [amount: 30, unit: 'minute']]])
        TodoistReadGateway readGateway = todoistRead ?: todoist
        TodoistWriteGateway writeGateway = todoistWrite ?: todoist
        def calendar = calendarGateway ?: new InMemoryCalendarGateway('Planned', true, [])
        def orchestrator = new ProductionPlannerOrchestrator(planner, integration, readGateway, writeGateway, calendar, calendar,
            { now.get() }, null, aiProvider, aiGatewayFactory)
        def daemon = new SmartPlannerDaemon(orchestrator, surface, { now.get() },
            scheduler ?: Executors.newSingleThreadScheduledExecutor(), conversationStore,
            scheduler instanceof ManualScheduler ? new SteppedProposals() : null)
        [daemon, orchestrator, writeGateway, calendar, surface, integration]
    }

    def 'an ambiguous deadline checkpoint blocks the old plan and recovers without a write'() {
        given:
        File state = Files.createTempDirectory('smartplanner-unknown-').toFile()
        def now = new AtomicReference<>(initial)
        def surface = new FlakySurface()
        def parts = build(state, now, surface)
        def daemon = parts[0]
        daemon.start()
        def original = daemon.runNow('daily')
        def receipts = todoistcaldavsync.planner.feedback.DeadlineRiskReceipts
        def dir = parts[5].applicationsDir.resolve('deadline-risk')
        receipts.handle(dir, 'merge-record', 'unknown-event', [[deadlineConversation: original.toMap(),
            actorId: 'U1', plannedFields: 1, outcomes: [[taskId: 't1', field: 'priority',
                state: 'unknown', detail: 'write may have started']]]])
        surface.remainingDeadlineResultFailures = 1
        def event = new MessagingEvent(eventId: 'unknown-event', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '1000.71', threadTs: original.threadTs, text: '1 P2')

        when:
        try { daemon.handleEvent(event) } catch (IllegalStateException ignored) { }
        def blocked = new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).find('C123', original.threadTs)
        def proposalCount = surface.delegate.proposals.size()
        Throwable planningFailure = null
        try { daemon.runNow('daily') } catch (IllegalStateException failure) { planningFailure = failure }
        daemon.handleEvent(new MessagingEvent(eventId: 'approve-old', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '1000.72', threadTs: original.threadTs, text: 'yes'))
        daemon.handleEvent(event)
        new spock.util.concurrent.PollingConditions(timeout: 3).eventually {
            assert new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).find('C123', original.threadTs).status == 'ACTIVE'
        }
        def revised = new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).find('C123', original.threadTs)

        then:
        blocked.status == 'PUBLISHING_DEADLINE_REVISION'
        planningFailure?.message?.contains('unresolved proposal revision')
        surface.delegate.proposals.size() == proposalCount
        revised.status == 'ACTIVE'
        revised.iteration == original.iteration + 1
        parts[2].dueUpdates.empty
        parts[3].upserts.empty
        surface.delegate.replies.any { it.text.contains('unknown') }

        cleanup:
        daemon?.close()
    }

    def 'changed deadline policy refuses #action after restart'() {
        given:
        File state = Files.createTempDirectory('smartplanner-policy-').toFile()
        def now = new AtomicReference<>(initial)
        def parts = build(state, now)
        def daemon = parts[0]
        daemon.start()
        def original = daemon.runNow('daily')
        daemon.close()
        def rules = [[name: 'approve', pattern: '(?i)^yes$', action: 'approve'],
                     [name: 'safe', pattern: '(?i)^safe$', action: 'apply_safe']]
        def restarted = build(state, now, new InMemoryMessagingSurface(), null, null, null, null, null,
            [tasks: [scheduling_eligible_labels: ['schedule'], default_duration_minutes: 30, default_deadline_mode: 'soft'],
             integration: [feedback: [allowed_actors: ['U1'], rules: rules]]])
        restarted[0].start()

        when:
        restarted[4].emit(new MessagingEvent(eventId: "policy-${action}", type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '1000.73', threadTs: original.threadTs, text: action))

        then:
        restarted[4].replies.any { it.text.contains('Deadline policy changed') }
        new ConversationStore(restarted[5].deliveriesDir.resolve('conversations')).find('C123', original.threadTs).status == 'ACTIVE'
        restarted[2].dueUpdates.empty
        restarted[3].upserts.empty

        cleanup:
        daemon?.close()
        restarted[0]?.close()

        where:
        action << ['yes', 'safe']
    }

    def 'numbered deadline reply recovers from #failure delivery failure without another sync write'() {
        given:
        def llm = new com.github.tomakehurst.wiremock.WireMockServer(com.github.tomakehurst.wiremock.core.WireMockConfiguration.options().dynamicPort())
        def todoist = new com.github.tomakehurst.wiremock.WireMockServer(com.github.tomakehurst.wiremock.core.WireMockConfiguration.options().dynamicPort())
        llm.start(); todoist.start()
        llm.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(
            com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo('/v1/chat/completions')).willReturn(
            com.github.tomakehurst.wiremock.client.WireMock.okJson('{"choices":[{"message":{"role":"assistant","content":"pending"}}]}')))
        todoist.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(
            com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo('/api/v1/tasks')).willReturn(
            com.github.tomakehurst.wiremock.client.WireMock.okJson(groovy.json.JsonOutput.toJson([
                results: [[id: 't1', content: 'Write report', labels: ['schedule'], priority: 4,
                    deadline: [date: '2026-08-07'], project_id: 'inbox']]]))))
        todoist.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(
            com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo('/api/v1/projects')).willReturn(
            com.github.tomakehurst.wiremock.client.WireMock.okJson('{"results":[{"id":"inbox","name":"Inbox"}]}')))
        todoist.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(
            com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo('/api/v1/tasks/t1')).willReturn(
            com.github.tomakehurst.wiremock.client.WireMock.okJson(groovy.json.JsonOutput.toJson(
                [id: 't1', content: 'Write report', labels: ['schedule'], priority: 4,
                    deadline: [date: '2026-08-07'], project_id: 'inbox']))))
        String commandId = UUID.nameUUIDFromBytes(JsonOutput.toJson(['deadline-risk', 'e-deadline', 't1', 'priority']).getBytes('UTF-8')).toString()
        def syncClient = new UpdatingSyncClient(todoist, commandId)
        File state = Files.createTempDirectory('smartplanner-deadline-route-').toFile()
        def now = new AtomicReference<>(initial)
        def surface = new FlakySurface()
        def stalled = new CountDownLatch(1)
        def resume = new CountDownLatch(1)
        boolean holdInference = failure == 'result'
        Closure stall = {
            stalled.countDown()
            assert resume.await(10, TimeUnit.SECONDS)
        }
        def factory = { cfg ->
            new todoistcaldavsync.planner.ai.OpenAiCompatibleLlmGateway(cfg, { req ->
                if (holdInference) stall.call()
                def sent = new groovy.json.JsonSlurper().parse(req.body)
                String correlation = new groovy.json.JsonSlurper().parseText(sent.messages[1].content).correlationId
                String answer = groovy.json.JsonOutput.toJson([schemaVersion: 1, suggestionType: 'deadline_risk_mitigation',
                    correlationId: correlation, outcome: 'actions', suggestions: [[suggestionId: 's1', number: 1, priority: 'P2']]])
                llm.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(
                    com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo('/v1/chat/completions')).willReturn(
                    com.github.tomakehurst.wiremock.client.WireMock.okJson(groovy.json.JsonOutput.toJson([
                        choices: [[message: [role: 'assistant', content: answer]]]]))))
                def response = java.net.http.HttpClient.newHttpClient().send(
                    java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:${llm.port()}/v1/chat/completions"))
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(req.body)).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofByteArray())
                new todoistcaldavsync.planner.ai.LlmTransportResponse(response.statusCode(), response.headers().map(), response.body())
            } as todoistcaldavsync.planner.ai.LlmHttpTransport, { 'fixture-key' })
        }
        def read = new todoistcaldavsync.planner.adapters.TodoistRestGateway(
            baseUrl: "http://127.0.0.1:${todoist.port()}/api/v1", tokenOverride: 'fixture', allowInsecureHttp: true,
            httpClient: syncClient)
        def interruptedCompletion = new java.util.concurrent.atomic.AtomicBoolean(false)
        def eventStore = new ConversationStore(state.toPath().resolve('deliveries/conversations'), { Map root ->
            if (root.events?.get('busy-deadline')?.status == 'COMPLETED' && interruptedCompletion.compareAndSet(true, false)) {
                throw new IOException('injected shutdown before event completion')
            }
        })
        def parts = build(state, now, surface, null, read, null, null, eventStore, [
            ai: [enabled: true, provider: 'openai_compatible', endpoint: 'https://api.openai.com/v1/chat/completions',
                model: 'gpt-fixture', secret_env: 'LLM_FIXTURE_KEY', allowed_hosts: ['api.openai.com'],
                allowed_suggestion_types: ['deadline_risk_mitigation']],
            integration: [todoist: [base_url: "http://127.0.0.1:${todoist.port()}/api/v1", token_env: 'TEST_TOKEN',
                allow_insecure_http: true, secret_resolver: { 'fixture-token' }, http_client: syncClient]]
        ], null, factory)
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def conversation = daemon.runNow('daily')
        assert conversation.overrides.deadlineRisks*.taskId == ['t1']
        if (failure == 'successor') {
            def reservation = daemon.@running[conversation.runName]
            assert reservation.compareAndSet(false, true)
            def busyEvent = new MessagingEvent(eventId: 'busy-deadline', type: 'thread_reply', actorId: 'U1',
                channelId: 'C123', messageTs: '2.1', threadTs: conversation.threadTs, text: '1 elevate to P2')
            try {
                interruptedCompletion.set(true)
                try {
                    daemon.handleEvent(busyEvent)
                    assert false: 'completion should have been interrupted'
                } catch (IOException expected) {
                    assert expected.message.contains('injected shutdown')
                }
                assert surface.delegate.replies.any { it.text.contains('send a new reply. No task was changed.') }
                assert daemon.@conversations.find('C123', conversation.threadTs).status == 'ACTIVE'
            } finally { reservation.set(false) }
            // A fresh owner sees the interrupted claim just as startup would.
            def restartedInbox = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
            assert restartedInbox.recoverableEventPayloads()*.eventId == ['busy-deadline']
            assert restartedInbox.claimEvent('busy-deadline', 'C123', '2.1', now.get())
            restartedInbox.releaseEvent('busy-deadline')
            daemon.handleEvent(busyEvent)
            assert surface.delegate.replies.findAll { it.idempotencyKey == 'deadline-result:busy-deadline' }.size() == 2
            assert restartedInbox.recoverableEventPayloads().empty
            def competingWriter = new ApplicationStateStore(parts[5].applicationsDir)
            competingWriter.withMutationLock {
                daemon.handleEvent(new MessagingEvent(eventId: 'busy-writer', type: 'thread_reply', actorId: 'U1',
                    channelId: 'C123', messageTs: '2.15', threadTs: conversation.threadTs, text: '1 elevate to P2'))
                assert surface.delegate.replies.any { it.idempotencyKey == 'deadline-result:busy-writer' &&
                    it.text.contains('Another write is in progress') }
                assert restartedInbox.recoverableEventPayloads().empty
            }
            assert todoist.findAll(com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(
                com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo('/api/v1/sync'))).empty
        }
        if (failure == 'successor') {
            surface.remainingProposalFailures = 1
            surface.beforeProposal = { Message ignored -> stall.call() }
        }
        if (failure == 'result') surface.remainingDeadlineResultFailures = 1

        when: 'the first successor delivery fails after the real Todoist write'
        def firstAttempt = new java.util.concurrent.FutureTask({ try {
            daemon.handleEvent(new MessagingEvent([eventId: 'e-deadline', type: 'thread_reply', actorId: 'U1',
                channelId: 'C123', messageTs: '2.2', threadTs: conversation.threadTs, text: '1 elevate to P2']))
        } catch (IllegalStateException ignored) { } } as Runnable, null)
        Thread.start { firstAttempt.run() }
        assert stalled.await(3, TimeUnit.SECONDS)
        assert daemon.@mutationLock.tryLock()
        try {
            def lease = new ApplicationStateStore(parts[5].applicationsDir).tryMutationLease()
            assert lease.present
            lease.get().call()
        } finally { daemon.@mutationLock.unlock() }
        assert !firstAttempt.done
        resume.countDown()
        firstAttempt.get(5, TimeUnit.SECONDS)
        def blocked = new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).find('C123', conversation.threadTs)
        def receipt = todoistcaldavsync.planner.feedback.DeadlineRiskReceipts.handle(
            parts[5].applicationsDir.resolve('deadline-risk'), 'load-record', 'e-deadline')
        daemon.close()
        def restartedSurface = new FlakySurface()
        def restarted = build(state, now, restartedSurface, null, read, null, null, null, [
            ai: [enabled: true, provider: 'openai_compatible', endpoint: 'https://api.openai.com/v1/chat/completions',
                model: 'gpt-fixture', secret_env: 'LLM_FIXTURE_KEY', allowed_hosts: ['api.openai.com'],
                allowed_suggestion_types: ['deadline_risk_mitigation']],
            integration: [todoist: [base_url: "http://127.0.0.1:${todoist.port()}/api/v1", token_env: 'TEST_TOKEN',
                allow_insecure_http: true, secret_resolver: { 'fixture-token' }, http_client: syncClient]]
        ], null, factory)
        SmartPlannerDaemon recoveredDaemon = restarted[0]
        recoveredDaemon.start()
        new spock.util.concurrent.PollingConditions(timeout: 3).eventually {
            assert restartedSurface.delegate.replies.any { it.text?.contains('Revised proposal — iteration 2') }
        }
        def posts = todoist.findAll(com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(
            com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo('/api/v1/sync')))
        def stored = new ConversationStore(restarted[5].deliveriesDir.resolve('conversations')).find('C123', conversation.threadTs)
        def successor = restarted[1].planStore.load(stored.planId)
        def outbound = restartedSurface.delegate

        then:
        blocked.status == 'PUBLISHING_DEADLINE_REVISION'
        if (failure == 'successor') assert receipt.deadlineRevision.next.planId == stored.planId
        posts.size() == 1
        def command = new groovy.json.JsonSlurper().parseText(URLDecoder.decode(posts[0].bodyAsString.split('commands=')[1], 'UTF-8'))[0]
        command.uuid == commandId
        command.args.id == 't1'
        command.args.priority == 3
        command.args.deadline == null
        command.args.due == null
        successor.tasks.find { it.id == 't1' }.priority == 3
        successor.tasks.find { it.id == 't1' }.deadlineDate.toString() == '2026-08-07'
        stored.planId != conversation.planId
        stored.iteration == conversation.iteration + 1
        outbound.replies.any { it.text?.contains('Revised proposal — iteration 2') && it.text?.contains('Write report') }
        def revised = outbound.replies.find { it.text?.contains('Revised proposal — iteration 2') }
        revised.threadTs == conversation.threadTs
        revised.metadata.deadlineRisks == stored.overrides.deadlineRisks
        !outbound.replies.any { it.text?.toLowerCase()?.contains('calendar applied') }

        when: 'an unbound reply meant for the previous table arrives after the revision'
        recoveredDaemon.handleEvent(new MessagingEvent([eventId: 'e-stale-row', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '2.3', threadTs: conversation.threadTs, text: '1 elevate to P2']))

        then:
        todoist.findAll(com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(
            com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo('/api/v1/sync'))).size() == 1
        outbound.replies.last().text.contains("proposal ${stored.proposalId}")
        outbound.replies.last().text.contains('No task was changed')
        cleanup:
        resume?.countDown()
        daemon?.close()
        recoveredDaemon?.close()
        llm.stop(); todoist.stop(); state.deleteDir()

        where:
        failure << ['result', 'successor']
    }

    def 'malformed model output writes no sync command and posts no successor'() {
        given:
        def llm = new com.github.tomakehurst.wiremock.WireMockServer(com.github.tomakehurst.wiremock.core.WireMockConfiguration.options().dynamicPort())
        def todoist = new com.github.tomakehurst.wiremock.WireMockServer(com.github.tomakehurst.wiremock.core.WireMockConfiguration.options().dynamicPort())
        llm.start(); todoist.start()
        llm.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(
            com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo('/v1/chat/completions')).willReturn(
            com.github.tomakehurst.wiremock.client.WireMock.okJson('{"choices":[{"message":{"role":"assistant","content":"not-json"}}]}')))
        todoist.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(
            com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo('/api/v1/tasks')).willReturn(
            com.github.tomakehurst.wiremock.client.WireMock.okJson(groovy.json.JsonOutput.toJson([
                results: [[id: 't1', content: 'Write report', labels: ['schedule'], priority: 4,
                    deadline: [date: '2026-08-07'], project_id: 'inbox']]]))))
        todoist.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(
            com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo('/api/v1/projects')).willReturn(
            com.github.tomakehurst.wiremock.client.WireMock.okJson('{"results":[{"id":"inbox","name":"Inbox"}]}')))
        File state = Files.createTempDirectory('smartplanner-deadline-malformed-').toFile()
        def surface = new InMemoryMessagingSurface()
        def factory = { cfg ->
            new todoistcaldavsync.planner.ai.OpenAiCompatibleLlmGateway(cfg, { req ->
                def response = java.net.http.HttpClient.newHttpClient().send(
                    java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:${llm.port()}/v1/chat/completions"))
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(req.body)).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofByteArray())
                new todoistcaldavsync.planner.ai.LlmTransportResponse(response.statusCode(), response.headers().map(), response.body())
            } as todoistcaldavsync.planner.ai.LlmHttpTransport, { 'fixture-key' })
        }
        def read = new todoistcaldavsync.planner.adapters.TodoistRestGateway(
            baseUrl: "http://127.0.0.1:${todoist.port()}/api/v1", tokenOverride: 'fixture', allowInsecureHttp: true)
        def parts = build(state, new AtomicReference<>(initial), surface, null, read, null, null, null, [
            ai: [enabled: true, provider: 'openai_compatible', endpoint: 'https://api.openai.com/v1/chat/completions',
                model: 'gpt-fixture', secret_env: 'LLM_FIXTURE_KEY', allowed_hosts: ['api.openai.com'],
                allowed_suggestion_types: ['deadline_risk_mitigation']],
            integration: [todoist: [base_url: "http://127.0.0.1:${todoist.port()}/api/v1", token_env: 'TEST_TOKEN',
                allow_insecure_http: true, secret_resolver: { 'fixture-token' }]]
        ], null, factory)
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def conversation = daemon.runNow('daily')

        when:
        daemon.handleEvent(new MessagingEvent([eventId: 'e-bad', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '3.3', threadTs: conversation.threadTs, text: '1 elevate to P2']))
        def stored = new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).find('C123', conversation.threadTs)

        then:
        todoist.findAll(com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(
            com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo('/api/v1/sync'))).isEmpty()
        stored.proposalId == conversation.proposalId
        !surface.replies.any { it.text?.contains('Revised proposal') }
        surface.replies.any { it.text?.toLowerCase()?.contains('not strict json') }
        cleanup:
        llm.stop(); todoist.stop(); state.deleteDir()
    }

    def 'daemon adopts a newer owned move before planning and never previews the old slot back'() {
        given:
        File state = Files.createTempDirectory('smartplanner-writeback-').toFile()
        def now = new AtomicReference<>(initial)
        Instant oldDue = Instant.parse('2026-08-17T11:00:00Z')
        Instant moved = Instant.parse('2026-08-17T10:00:00Z')
        String uid = ManagedEventIds.uidForBlock('old-block')
        CalendarEvent event = CalendarEvent.builder()
            .id(uid).uid(uid).title('Owned task')
            .description(ManagedEventIds.buildDescription('old-block', 'old-plan'))
            .calendarName('Planned').start(moved).end(moved.plusSeconds(1800))
            .lastModified(Instant.parse('2026-08-16T12:00:00Z'))
            .role(EventRole.MANAGED_OUTPUT).build()
        def calendar = new ChangeCalendar(event)
        def todoist = new InMemoryTodoistGateway([[id: 't1', content: 'Write report', labels: ['schedule'], priority: 2,
            duration: [amount: 30, unit: 'minute'], due: [date: oldDue.toString()],
            updated_at: '2026-08-16T11:00:00Z']])
        def parts = build(state, now, new InMemoryMessagingSurface(), null, todoist, todoist,
            null, null, [calendarWriteback: [enabled: true]], calendar)
        new ApplicationStateStore(parts[5].applicationsDir).putMapping(AppliedMapping.builder()
            .taskId('t1').blockId('old-block').eventUid(uid).slotStart(oldDue).slotEnd(oldDue.plusSeconds(1800))
            .planId('old-plan').planVersion(1).planHash('old-hash').appliedAt(initial.minusSeconds(3600))
            .calendarStatus(ApplyItemStatus.APPLIED).todoistStatus(ApplyItemStatus.APPLIED).build())
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()

        when:
        def conversation = daemon.runNow('daily')
        def planned = parts[1].planStore.load(conversation.planId)

        then:
        calendar.changeReads == 1
        todoist.dueUpdates*.dueDateTimeIso == [moved.toString()]
        planned.tasks.find { it.id == 't1' }.dueTime == moved
        !planned.scheduledBlocks.any { it.start == oldDue }
        calendar.upserts.isEmpty()
        todoist.deadlineUpdates.isEmpty()

        cleanup:
        daemon?.close()
    }

    def 'publishes configured horizons, replans in the same thread, and applies exact approval after restart'() {
        given:
        File state = Files.createTempDirectory('smartplanner-daemon-').toFile()
        def now = new AtomicReference<>(initial)
        def parts = build(state, now)
        SmartPlannerDaemon daemon = parts[0]
        def todoist = parts[2]
        def calendar = parts[3]
        InMemoryMessagingSurface surface = parts[4]
        daemon.start()

        when: 'each named horizon can be initiated without exiting'
        def daily = daemon.runNow('daily')
        now.set(initial.plusSeconds(60))
        def weekly = daemon.runNow('weekly')

        then:
        daily.runName == 'daily'
        weekly.runName == 'weekly'
        surface.proposals.size() == 2
        surface.proposals[0].metadata.horizon == 'PT24H'
        surface.proposals[1].metadata.horizon == 'PT168H'
        todoist.dueUpdates.empty
        calendar.upserts.empty

        when: 'thread feedback requests a deterministic revised proposal with configured overrides'
        now.set(initial.plusSeconds(120))
        surface.emit(new MessagingEvent(eventId: 'Ev-replan', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '1000.900001', threadTs: daily.threadTs, text: 'try again'))
        def revised = new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).find('C123', daily.threadTs)

        then:
        revised.iteration == 2
        revised.previousProposalId == daily.proposalId
        revised.overrides.priority_overrides.t1 == 4
        surface.replies.any { it.threadTs == daily.threadTs && it.text.contains('Revised proposal') }
        todoist.dueUpdates.empty
        calendar.upserts.empty

        when: 'the process restarts and an authorized exact thread confirmation arrives'
        daemon.close()
        def restartedParts = build(state, now, new InMemoryMessagingSurface())
        SmartPlannerDaemon restarted = restartedParts[0]
        InMemoryMessagingSurface restartedSurface = restartedParts[4]
        restarted.start()
        restartedSurface.emit(new MessagingEvent(eventId: 'Ev-approve', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '1000.900002', threadTs: daily.threadTs, text: 'yes'))
        def finalConversation = new ConversationStore(restartedParts[5].deliveriesDir.resolve('conversations'))
            .find('C123', daily.threadTs)

        then:
        restartedSurface.replies*.text.find { it.contains('Approved plan applied') }
        finalConversation.status == 'APPLIED'
        restartedParts[2].dueUpdates*.taskId == ['t1']
        restartedParts[3].upserts.size() == 1

        cleanup:
        try { daemon?.close() } catch (Exception ignored) {}
        try { restarted?.close() } catch (Exception ignored) {}
    }

    def 'ignores bots unrelated channels root feedback and duplicate or unauthorized events'() {
        given:
        File state = Files.createTempDirectory('smartplanner-events-').toFile()
        def now = new AtomicReference<>(initial)
        def parts = build(state, now)
        SmartPlannerDaemon daemon = parts[0]
        InMemoryMessagingSurface surface = parts[4]
        daemon.start()
        def proposal = daemon.runNow('daily')
        int baselineReplies = surface.replies.size()

        when:
        surface.emit(new MessagingEvent(eventId: 'bot', type: 'thread_reply', actorId: 'U1', channelId: 'C123',
            messageTs: '1', threadTs: proposal.threadTs, text: 'yes', bot: true))
        surface.emit(new MessagingEvent(eventId: 'other', type: 'thread_reply', actorId: 'U1', channelId: 'C999',
            messageTs: '2', threadTs: proposal.threadTs, text: 'yes'))
        surface.emit(new MessagingEvent(eventId: 'root', type: 'thread_reply', actorId: 'U1', channelId: 'C123',
            messageTs: '3', text: 'yes'))
        surface.emit(new MessagingEvent(eventId: 'deny', type: 'thread_reply', actorId: 'U2', channelId: 'C123',
            messageTs: '4', threadTs: proposal.threadTs, text: 'yes'))
        surface.emit(new MessagingEvent(eventId: 'deny', type: 'thread_reply', actorId: 'U2', channelId: 'C123',
            messageTs: '4', threadTs: proposal.threadTs, text: 'yes'))

        then:
        parts[2].dueUpdates.empty
        parts[3].upserts.empty
        surface.replies.size() == baselineReplies + 1
        surface.replies.last().text.contains('not authorized')

        cleanup:
        daemon?.close()
    }

    def 'status API sends channel thread status and loading messages without exposing token'() {
        given:
        List calls = []
        def surface = new SlackSocketModeMessagingSurface([
            channel: 'C123', botTokenEnv: 'BOT', appTokenEnv: 'APP', appName: 'SmartPlanner'
        ], { 'secret' }, { String method, Map payload, String token ->
            calls << [method: method, payload: payload, token: token]
            [ok: true]
        })
        surface.@botToken = 'secret'

        when:
        surface.setWorkingStatus('C123', '123.456', 'is planning…', ['is checking capacity…'])
        surface.clearWorkingStatus('C123', '123.456')

        then:
        calls*.method == ['assistant.threads.setStatus', 'assistant.threads.setStatus']
        calls[0].payload == [channel_id: 'C123', thread_ts: '123.456', status: 'is planning…',
            loading_messages: ['is checking capacity…']]
        calls[1].payload.status == ''
        !calls.toString().contains('xoxb-')

        cleanup:
        surface.close()
    }

    def 'Socket Mode SDK payloads deliver mentions and thread replies with stable event identities'() {
        given:
        def received = new java.util.concurrent.LinkedBlockingQueue<MessagingEvent>()
        def surface = new SlackSocketModeMessagingSurface([
            channel: 'C123', botTokenEnv: 'BOT', appTokenEnv: 'APP'
        ], { 'synthetic-token' })
        surface.@handler = { received.add(it) } as java.util.function.Consumer<MessagingEvent>
        def app = surface.createSlackApp()
        def context = new com.slack.api.bolt.context.builtin.EventContext()
        def eventRequest = new com.slack.api.bolt.request.builtin.EventRequest(
            groovy.json.JsonOutput.toJson([type: 'event_callback', event_id: eventId,
                event: [type: type, user: 'U1', channel: 'C123', ts: '5000.2',
                    thread_ts: '5000.1', text: text]]), new com.slack.api.bolt.request.RequestHeaders([:]))
        def payload = com.slack.api.bolt.util.EventsApiPayloadParser.buildEventPayload(eventRequest)
        def handlers = app.@eventHandlers[type]

        when:
        def response = handlers.first().apply(payload, context)
        def delivered = received.poll(2, TimeUnit.SECONDS)

        then:
        response.statusCode == 200
        delivered != null
        delivered.eventId == eventId
        delivered.type == expectedType
        delivered.text == expectedText
        delivered.actorId == 'U1'
        delivered.channelId == 'C123'
        delivered.messageTs == '5000.2'
        delivered.threadTs == '5000.1'

        cleanup:
        surface?.close()

        where:
        type          | eventId       | text                 | expectedType   | expectedText
        'message'     | 'Ev-reply'    | 'replan mornings'    | 'thread_reply' | 'replan mornings'
        'app_mention' | 'Ev-mention'  | '<@UBOT> plan daily' | 'app_mention'  | 'plan daily'
    }

    def 'Socket Mode surface publishes channel parents and replies with the original thread identity'() {
        given:
        List<Map> payloads = []
        def gateway = new SlackMessagingGateway(mode: 'chat_api', botTokenOverride: 'test-token', destination: 'C123',
            transport: { SlackMessagingGateway.HttpCall call ->
                Map payload = new JsonSlurper().parseText(call.body) as Map
                payloads << payload
                String ts = payload.thread_ts ? '5000.2' : '5000.1'
                new SlackMessagingGateway.HttpResult(200, "{\"ok\":true,\"ts\":\"${ts}\",\"channel\":\"C123\"}")
            }, clock: { initial })
        def surface = new SlackSocketModeMessagingSurface([channel: 'C123'])
        surface.@outbound = gateway
        surface.@connected = true
        Message proposal = Message.builder().kind('proposal_summary').subject('Plan').body('Proposal')
            .destination('C123').planId('p1').planVersion(1).planHash('a' * 64).proposalId('prop1')
            .idempotencyKey('proposal-key').createdAt(initial).build()

        when:
        def parent = surface.publishProposal(proposal)
        def reply = surface.reply('C123', parent.threadTs, 'Iteration 2', 'reply-key')

        then:
        parent.threadTs == '5000.1'
        reply.messageTs == '5000.2'
        !payloads[0].containsKey('thread_ts')
        payloads[1].thread_ts == '5000.1'
        payloads*.channel == ['C123', 'C123']

        cleanup:
        surface.close()
    }

    def 'Slack commands plan every horizon by default and replan a named run in its proposal thread'() {
        given:
        File state = Files.createTempDirectory('smartplanner-commands-').toFile()
        def now = new AtomicReference<>(initial)
        def parts = build(state, now)
        SmartPlannerDaemon daemon = parts[0]
        InMemoryMessagingSurface surface = parts[4]
        daemon.start()

        when: 'plan without a run name requests every configured horizon'
        surface.emit(new MessagingEvent(eventId: 'cmd-plan-all', type: 'command', actorId: 'U1',
            channelId: 'C123', messageTs: '2000.1', text: 'plan'))

        then:
        surface.proposals*.metadata*.planningRun as Set == ['daily', 'weekly'] as Set
        surface.replies.any { it.text.contains('Published 2 proposal(s)') }

        when: 'status reports readiness, Socket Mode state, queue activity, and next-run information'
        surface.emit(new MessagingEvent(eventId: 'cmd-status', type: 'command', actorId: 'U1',
            channelId: 'C123', messageTs: '2000.15', text: 'status'))
        String statusText = surface.replies.last().text

        then:
        statusText.contains('Readiness: `ready`')
        statusText.contains('Socket Mode: `connected`')
        statusText.contains('active `false`; pending `false`')
        statusText.contains('next `')

        when: 'a named command creates a linked iteration in the existing proposal thread'
        now.set(initial.plusSeconds(60))
        surface.emit(new MessagingEvent(eventId: 'cmd-replan', type: 'command', actorId: 'U1',
            channelId: 'C123', messageTs: '2000.2', text: 'replan daily'))
        def daily = new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).list()
            .findAll { it.runName == 'daily' }.max { a, b -> a.updatedAt <=> b.updatedAt }

        then:
        daily.iteration == 2
        !daily.overrides.criteria
        surface.replies.any { it.threadTs == daily.threadTs && it.text.contains('Revised proposal') }
        parts[2].dueUpdates.empty
        parts[3].upserts.empty

        when: 'a later run supersedes the older proposal thread'
        String supersededThread = daily.threadTs
        now.set(initial.plusSeconds(120))
        def replacement = daemon.runNow('daily')
        surface.emit(new MessagingEvent(eventId: 'stale-old-thread', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '2000.3', threadTs: supersededThread, text: 'yes'))
        def old = new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).find('C123', supersededThread)

        then:
        replacement.threadTs != supersededThread
        old.status == 'SUPERSEDED'
        parts[2].dueUpdates.empty
        parts[3].upserts.empty

        cleanup:
        daemon?.close()
    }

    private Closure validatedOverrides(AtomicReference<Instant> now, List<String> requestedTypes = [],
                                       Closure adjust = { List rows -> rows }) {
        { plan, String type, String correlationId, String feedback ->
            requestedTypes << type
            def request = new LlmRequest(correlationId: correlationId, suggestionType: type,
                planId: plan.id, planVersion: plan.version, planHash: PlanHash.compute(plan),
                planningInputHash: PlanningInputHash.compute(plan), allowedTaskIds: plan.tasks*.id,
                expectedProposalId: Proposal.fromPlan(plan).id, allowedFeedbackActions: ['REQUEST_CHANGES'],
                planningRangeStart: plan.slots*.start.min(), planningRangeEnd: plan.slots*.end.max())
            Map row = type == 'conversational_feedback_interpretation'
                ? [suggestionId: 'feedback-1', proposalId: request.expectedProposalId, planId: plan.id,
                   planVersion: plan.version, planHash: request.planHash, action: 'REQUEST_CHANGES', reason: 'adjust estimate']
                : [suggestionId: 'duration-1', planId: plan.id, planVersion: plan.version,
                   planHash: request.planHash, planningInputHash: request.planningInputHash,
                   taskIds: ['t1'], overrideType: 'duration_minutes', value: 45,
                   rangeStart: request.planningRangeStart.toString(), rangeEnd: request.planningRangeEnd.toString(),
                   expiresAt: request.planningRangeEnd.toString(), confidence: 0.95, rationale: 'adjust estimate']
            List rows = [row]
            if (type == 'temporary_planning_overrides') rows << (row + [suggestionId: 'context-1',
                overrideType: 'context_label', value: 'deep-focus'])
            if (type == 'temporary_planning_overrides') rows = adjust.call(rows)
            new LlmSchemaValidator().validate(request, JsonOutput.prettyPrint(JsonOutput.toJson([schemaVersion: 1,
                suggestionType: type, correlationId: correlationId, suggestions: rows])), now.get())
        }
    }

    /** Real daemon/SDK gateway with an offline transport. No Slack connection or provider installation. */
    private SlackSocketModeMessagingSurface reviewSocket(File state, List<Map> calls, Map faults = [:],
                                                        java.util.concurrent.ExecutorService callbacks = null) {
        Closure api = { String method, Map payload, String token ->
            calls << [method: method, payload: payload]
            if (method == 'chat.postMessage' && faults.proposalOnce && !payload.thread_ts) {
                faults.proposalOnce = false
                return [ok: false, error: 'ratelimited']
            }
            if (method == 'chat.update' && faults.rootUpdate) return [ok: false, error: 'message_not_found']
            if (method == 'chat.postMessage' && faults.resultOnce && payload.text.startsWith('Revision ')) {
                faults.resultOnce = false
                return [ok: false, error: 'ratelimited']
            }
            [ok: true, channel: 'C123', ts: "7000.${calls.count { it.method == 'chat.postMessage' }}",
                message: [thread_ts: payload.thread_ts], view: [id: 'V1', hash: 'H1']]
        }
        def socket = new SlackSocketModeMessagingSurface([channel: 'C123'], { 'fixture' }, api, callbacks,
            new todoistcaldavsync.planner.state.DeliveryLedger(state.toPath().resolve('deliveries')))
        socket.@botToken = 'fixture'
        socket.@teamId = 'T1'
        socket.@outbound = new SlackMessagingGateway(mode: 'chat_api', destination: 'C123', botTokenOverride: 'fixture', transport: { call ->
            new SlackMessagingGateway.HttpResult(200, JsonOutput.toJson(api.call('chat.postMessage', new JsonSlurper().parseText(call.body), 'fixture')))
        })
        socket.metaClass.start = { java.util.function.Consumer<MessagingEvent> handler ->
            socket.@handler = handler
            socket.@connected = true
        }
        socket
    }

    def 'popup AI #outcome retains safe refusal metadata without confirmation or writes'() {
        given:
        File state = Files.createTempDirectory('smartplanner-popup-ai-refusal-').toFile()
        def now = new AtomicReference<>(initial)
        List<Map> calls = [], modalResults = []
        def socket = reviewSocket(state, calls)
        socket.metaClass.reviewResult = { MessagingEvent event, Map result -> modalResults << result }
        int requests = 0
        String privateText = 'PRIVATE feedback and model text must not be retained'
        Closure factory = { ai ->
            { LlmRequest request ->
                requests++
                if (errorClass) return LlmGatewayResult.failure(new LlmError(errorClass, privateText, httpStatus,
                    null, false, [reasonCode:outcome]))
                Map response = [schemaVersion: 1, suggestionType: request.suggestionType,
                    correlationId: request.correlationId, suggestions: []]
                if (outcome == 'schema') response.unexpected = privateText
                String json = JsonOutput.toJson(response)
                LlmGatewayResult.success(new LlmResponse(request.correlationId, request.suggestionType, 1,
                    json, json.bytes.length, 123, 456))
            } as LlmGateway
        }
        def parts = build(state, now, socket, null, null, null, new ManualScheduler(), null,
            [ai: [enabled: true, provider: 'fixture', model: 'fixture-model',
                allowed_suggestion_types: ['temporary_planning_overrides']]], null, factory)
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def first = daemon.runNow('daily')
        def store = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
        Map retained = store.reviewByCandidate('C123', first.threadTs, first.proposalId, first.planHash)

        when:
        daemon.handleEvent(new MessagingEvent(eventId: 'refusal-preview', type: 'review_intent', actorId: 'U1',
            channelId: 'C123', threadTs: first.threadTs, text: privateText,
            review: [reference: retained.reference, intent: 'preview', workspace: 'T1']))
        Map durable = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
            .reviewWork('review-interpretation:refusal-preview')
        String receipt = calls.findAll { it.method == 'chat.postMessage' }.last().payload.text

        then:
        requests == 1
        receipt.contains(description)
        receipt.contains('Reference: review-refusal-preview')
        receipt.contains('No source fields or Calendar entries changed')
        modalResults.last().screen == 'feedback'
        modalResults.last().notice == receipt
        durable.correlationId == 'review-refusal-preview'
        durable.outcome == (outcome == 'empty' ? 'EMPTY' : 'REJECTED')
        durable.errorClass == (outcome == 'schema' ? 'SCHEMA_REJECTED' : errorClass?.name())
        durable.statusCode == httpStatus
        durable.audit.correlationId == durable.correlationId
        durable.audit.planHash == first.planHash
        durable.audit.errorClass == durable.errorClass
        durable.audit.requestBytes > 0
        durable.audit.maxResponseBytes == 65536
        if (errorClass == LlmErrorClass.RESPONSE_TOO_LARGE) {
            assert durable.reasonCode == outcome
            assert durable.audit.reasonCode == outcome
            assert receipt.contains('no automatic retry was made')
        }
        !durable.audit.containsKey('promptTokens')
        !durable.audit.containsKey('completionTokens')
        !JsonOutput.toJson(durable).contains(privateText)
        !JsonOutput.toJson(durable).contains('Write report')
        !receipt.contains(privateText)
        store.reviewWork('refusal-preview').isEmpty()
        store.find('C123', first.threadTs).pendingConfirmation.isEmpty()
        store.find('C123', first.threadTs).iteration == 1
        parts[1].planStore.listPlanIds().size() == 1
        parts[2].dueUpdates.empty
        parts[2].priorityUpdates.empty
        parts[2].deadlineUpdates.empty
        parts[3].upserts.empty
        !Files.exists(parts[5].decisionsDir.resolve('ai-suggestion-decisions.json'))

        cleanup:
        daemon?.close()

        where:
        outcome     | errorClass                       | httpStatus | description
        'schema'    | null                             | null       | 'failed schema or semantic validation'
        'empty'     | null                             | null       | 'valid response with no temporary changes'
        'provider'  | LlmErrorClass.HTTP_STATUS         | 503        | 'provider rejected the request'
        'auth'      | LlmErrorClass.AUTHENTICATION      | 401        | 'authentication failed'
        'rate'      | LlmErrorClass.RATE_LIMITED        | 429        | 'rate or usage limit'
        'timeout'   | LlmErrorClass.TIMEOUT             | null       | 'timed out'
        'config'    | LlmErrorClass.CONFIGURATION       | null       | 'configuration does not support'
        'context'   | LlmErrorClass.REQUEST_TOO_LARGE   | null       | 'context exceeds'
        'response_stream_too_large'   | LlmErrorClass.RESPONSE_TOO_LARGE | 200 | '4194304-byte transport limit, including stream metadata'
        'structured_response_too_large' | LlmErrorClass.RESPONSE_TOO_LARGE | 200 | 'feedback JSON exceeded its 65536-byte limit'
        'response_incomplete' | LlmErrorClass.SCHEMA_REJECTED | 200 | 'AI stopped before completing your feedback interpretation'
        'stream_interrupted_before_completion' | LlmErrorClass.TRANSPORT | 200 | 'connection to the AI ended before the interpretation finished'
    }

    def 'slash feedback refuses unsupported input and cannot accidentally confirm a replaced deterministic interpretation'() {
        given:
        File state = Files.createTempDirectory('smartplanner-command-interpretation-').toFile()
        def now = new AtomicReference<>(initial)
        def parts = build(state, now, new InMemoryMessagingSurface(), null, null, null, new ManualScheduler())
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def first = daemon.runNow('daily')
        def store = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
        Closure command = { String id, String text ->
            daemon.handleEvent(new MessagingEvent(eventId: id, type: 'command', actorId: 'U1',
                channelId: 'C123', messageTs: "${id}.1", text: "replan daily ${text}"))
        }

        when:
        command('deterministic-preview', 'try again')

        then:
        store.find('C123', first.threadTs).iteration == 1
        store.find('C123', first.threadTs).pendingConfirmation.kind == 'deterministic_review'
        parts[2].fetchTasks()[0].priority == 2

        when:
        command('unsupported-replacement', 'prefer mornings')

        then:
        store.find('C123', first.threadTs).pendingConfirmation.isEmpty()
        store.find('C123', first.threadTs).iteration == 1
        parts[4].replies.any { it.threadTs == first.threadTs && it.text.contains('AI is disabled') }
        !store.find('C123', first.threadTs).overrides.criteria

        when:
        command('new-deterministic-preview', 'try again')
        command('confirm-deterministic', '')
        def revised = store.find('C123', first.threadTs)

        then:
        revised.iteration == 2
        parts[1].planStore.load(revised.planId).tasks[0].priority == 4
        parts[2].fetchTasks()[0].priority == 2
        parts[2].priorityUpdates.empty
        parts[3].upserts.empty

        cleanup:
        daemon?.close()
    }

    def 'a writer-busy revision confirmation stays pending for recovery'() {
        given:
        File state = Files.createTempDirectory('smartplanner-busy-confirmation-').toFile()
        def now = new AtomicReference<>(initial)
        def parts = build(state, now, reviewSocket(state, []), validatedOverrides(now), null, null, new ManualScheduler())
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def first = daemon.runNow('daily')
        def store = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
        Map retained = store.reviewByCandidate('C123', first.threadTs, first.proposalId, first.planHash)
        daemon.handleEvent(new MessagingEvent(eventId: 'busy-preview', type: 'review_intent', actorId: 'U1',
            channelId: 'C123', threadTs: first.threadTs, text: 'Give Target report 45 minutes',
            review: [reference: retained.reference, intent: 'preview', workspace: 'T1']))
        Map pending = store.find('C123', first.threadTs).pendingConfirmation
        daemon.@mutationLock.lock()

        when:
        try {
            daemon.handleEvent(new MessagingEvent(eventId: 'busy-generate', type: 'review_intent', actorId: 'U1',
                channelId: 'C123', threadTs: first.threadTs,
                review: [reference: retained.reference, intent: 'generate', workspace: 'T1', confirmationHash: pending.contentHash]))
        } finally {
            daemon.@mutationLock.unlock()
        }

        then:
        store.find('C123', first.threadTs).pendingConfirmation.contentHash == pending.contentHash
        store.find('C123', first.threadTs).pendingConfirmation.confirmedAt == null
        parts[1].planStore.listPlanIds().size() == 1
        store.recoverableEventPayloads()*.eventId.contains('busy-generate')

        cleanup:
        daemon?.close()
    }

    def 'conflicting interpreted date bounds refuse both feedback entry points without a pending confirmation'() {
        given:
        File state = Files.createTempDirectory('smartplanner-conflicting-time-').toFile()
        def now = new AtomicReference<>(initial)
        List<Map> calls = [], modalResults = []
        def socket = reviewSocket(state, calls)
        socket.metaClass.reviewResult = { MessagingEvent event, Map result -> modalResults << result }
        def parts = build(state, now, socket, validatedOverrides(now, [], { rows ->
            [rows[0] + [suggestionId: 'earliest', overrideType: 'not_before', value: '2026-08-17T11:00:00Z'],
             rows[0] + [suggestionId: 'latest', overrideType: 'not_after', value: '2026-08-17T10:00:00Z']]
        }), null, null, new ManualScheduler())
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def first = daemon.runNow('daily')
        def store = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
        Map retained = store.reviewByCandidate('C123', first.threadTs, first.proposalId, first.planHash)

        when:
        daemon.handleEvent(new MessagingEvent(eventId: 'conflict-popup', type: 'review_intent', actorId: 'U1',
            channelId: 'C123', threadTs: first.threadTs, text: 'Conflicting date request',
            review: [reference: retained.reference, intent: 'preview', workspace: 'T1']))
        daemon.handleEvent(new MessagingEvent(eventId: 'conflict-slash', type: 'command', actorId: 'U1',
            channelId: 'C123', messageTs: 'command.1', text: 'replan daily Conflicting date request'))

        then:
        store.find('C123', first.threadTs).pendingConfirmation.isEmpty()
        store.find('C123', first.threadTs).iteration == 1
        modalResults.last().notice.contains('interpreted date bounds conflict')
        calls.count { it.method == 'chat.postMessage' && it.payload.text.contains('interpreted date bounds conflict') } == 2
        parts[2].dueUpdates.empty
        parts[3].upserts.empty

        cleanup:
        daemon?.close()
    }

    def '#entry generation refreshes task inventory and calendar while preserving confirmed task identity'() {
        given:
        File state = Files.createTempDirectory('smartplanner-popup-drift-').toFile()
        def now = new AtomicReference<>(initial)
        List<Map> calls = [], modalResults = []
        def socket = reviewSocket(state, calls)
        socket.metaClass.reviewResult = { MessagingEvent event, Map result -> modalResults << result }
        List<Map> rows = ['t1', 't2', 't3'].collect { [id: it, content: 'Same title', labels: ['schedule'],
            priority: 2, duration: [amount: 30, unit: 'minute']] }
        TodoistReadGateway reader = { -> rows } as TodoistReadGateway
        def parts = build(state, now, socket, validatedOverrides(now), reader, null, new ManualScheduler(), null,
            [availability: [working_windows: [weekday: ['09:00-17:00']], calendars: [
                [calendar: 'Planned', default_role: 'managed_output'], [calendar: 'Work', default_role: 'hard_blocker']]]])
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def first = daemon.runNow('daily')
        def store = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
        Map retained = store.reviewByCandidate('C123', first.threadTs, first.proposalId, first.planHash)
        daemon.handleEvent(entry == 'popup' ? new MessagingEvent(eventId: 'drift-preview', type: 'review_intent', actorId: 'U1',
            channelId: 'C123', threadTs: first.threadTs, text: 'Give Target report 45 minutes',
            review: [reference: retained.reference, intent: 'preview', workspace: 'T1']) :
            new MessagingEvent(eventId: 'drift-preview', type: 'command', actorId: 'U1', channelId: 'C123',
                messageTs: 'command.1', text: 'replan daily Give Target report 45 minutes'))
        Map pending = store.find('C123', first.threadTs).pendingConfirmation
        def original = parts[1].planStore.load(first.planId)
        rows[0].putAll([content: 'Renamed target', description: 'Edited in Todoist', priority: 4,
            due: [date: '2026-08-17'], deadline: [date: '2026-08-17'], duration: [amount: 60, unit: 'minute']])
        rows[1].duration = [amount: 20, unit: 'minute']
        rows.removeAll { it.id == 't3' }
        rows << [id: 't4', content: 'Same title', labels: ['schedule'], priority: 3, duration: [amount: 25, unit: 'minute']]
        def busy = CalendarEvent.builder().id('new-meeting').uid('new-meeting').title('New meeting')
            .calendarName('Work').start(Instant.parse('2026-08-17T09:00:00Z'))
            .end(Instant.parse('2026-08-17T10:00:00Z')).build()
        parts[3].seed(busy)

        when:
        def generate = entry == 'popup' ? new MessagingEvent(eventId: 'drift-generate', type: 'review_intent', actorId: 'U1',
            channelId: 'C123', threadTs: first.threadTs,
            review: [reference: retained.reference, intent: 'generate', workspace: 'T1', confirmationHash: pending.contentHash]) :
            new MessagingEvent(eventId: 'drift-generate', type: 'command', actorId: 'U1', channelId: 'C123',
                messageTs: 'command.2', text: 'replan daily')
        daemon.handleEvent(generate)
        daemon.handleEvent(generate)
        def revised = parts[1].planStore.load(store.find('C123', first.threadTs).planId)

        then:
        entry != 'popup' || modalResults.findAll { it.revisionPhase }*.revisionPhase == ['generating', 'complete']
        store.find('C123', first.threadTs).iteration == 2
        parts[1].planStore.listPlanIds().size() == 2
        revised.tasks*.id.toSet() == ['t1', 't2', 't4'].toSet()
        def target = revised.tasks.find { it.id == 't1' }
        target.content == 'Renamed target'
        target.description == 'Edited in Todoist'
        target.priority == 4
        target.todoistDue.date == '2026-08-17'
        target.deadlineDate.toString() == '2026-08-17'
        target.nativeDuration.toMinutes() == 60
        target.effectiveDuration.toMinutes() == 45
        target.labels.contains('deep-focus')
        revised.tasks.find { it.id == 't2' }.effectiveDuration.toMinutes() == 20
        revised.tasks.find { it.id == 't4' }.effectiveDuration.toMinutes() == 25
        revised.scheduledBlocks
        revised.scheduledBlocks.every { !(it.start < busy.end && it.end > busy.start) }
        original.scheduledBlocks.any { it.start < busy.end && it.end > busy.start }
        PlanHash.compute(parts[1].planStore.load(original.id)) == PlanHash.compute(original)
        rows[0].duration.amount == 60
        rows[0].labels == ['schedule']
        parts[2].dueUpdates.empty
        parts[2].priorityUpdates.empty
        parts[3].upserts.empty

        cleanup:
        daemon?.close()

        where:
        entry << ['popup', 'slash']
    }

    def 'protected feedback publishes a successor without reinterpreting and allows fresh feedback'() {
        given:
        File state = Files.createTempDirectory('smartplanner-protected-time-').toFile()
        def now = new AtomicReference<>(Instant.parse('2026-08-17T08:00:00Z'))
        List<String> requestedTypes = []
        def parts = build(state, now, new InMemoryMessagingSurface(), validatedOverrides(now, requestedTypes, { rows ->
            [rows[0] + [overrideType: 'not_before', value: '2026-08-17T11:00:00Z']]
        }), null, null, new ManualScheduler())
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def first = daemon.runNow('daily')
        def store = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
        Closure command = { String id, String text ->
            daemon.handleEvent(new MessagingEvent(eventId: id, type: 'command', actorId: 'U1',
                channelId: 'C123', messageTs: "${id}.1", text: "replan daily ${text}"))
        }

        when:
        command('preview-protected', 'Defer until 11 today')
        def pending = store.find('C123', first.threadTs).pendingConfirmation
        daemon.close()
        def resumed = build(state, now, parts[4], { a, b, c, d -> throw new AssertionError('Generation must not call AI again') },
            parts[2], parts[2], new ManualScheduler(), null, [:], parts[3])
        daemon = resumed[0]
        daemon.start()
        command('confirm-protected', '')
        command('confirm-protected', '')
        def revised = store.find('C123', first.threadTs)
        def successor = resumed[1].planStore.load(revised.planId)

        then:
        requestedTypes == ['temporary_planning_overrides']
        pending.canonicalJson.contains('2026-08-17T11:00:00Z')
        revised.pendingConfirmation.isEmpty()
        revised.iteration == 2
        resumed[1].planStore.listPlanIds().size() == 2
        successor.scheduledBlocks*.start == [Instant.parse('2026-08-17T09:00:00Z')]
        successor.explanations.find { it.code == 'TEMPORARY_FEEDBACK_PROTECTED_PLACEMENT' }.details.constraints == [not_before: '2026-08-17T11:00:00Z']
        parts[4].replies.any { it.text.contains('Temporary feedback not satisfied') && it.text.contains('Write report') }
        !parts[4].replies.any { it.text.contains('Feedback failed safely') }
        parts[2].dueUpdates.empty
        parts[3].upserts.empty

        when:
        daemon.close()
        daemon = build(state, now, parts[4], validatedOverrides(now), parts[2], parts[2],
            new ManualScheduler(), null, [:], parts[3])[0]
        daemon.start()
        command('fresh-preview', 'Try another interpretation')

        then:
        store.find('C123', first.threadTs).pendingConfirmation.contentHash
        !store.find('C123', first.threadTs).pendingConfirmation.confirmedAt

        cleanup:
        daemon?.close()
    }

    def '#entry temporary date feedback #scenario confirms one exact candidate after restart without source writes'() {
        given:
        File state = Files.createTempDirectory('smartplanner-time-feedback-').toFile()
        def now = new AtomicReference<>(initial)
        List<Map> calls = [], modalResults = []
        def socket = reviewSocket(state, calls)
        socket.metaClass.reviewResult = { MessagingEvent event, Map result -> modalResults << result }
        List<LlmRequest> requests = []
        // Authored interpretation fixture: this proves scheduling/confirmation, not a live model's understanding.
        Closure factory = { ai ->
            { LlmRequest request ->
                requests << request
                List rows = bounds.collect { key, value ->
                    [suggestionId: "time-${key}", planId: request.planId, planVersion: request.planVersion,
                     planHash: request.planHash, planningInputHash: request.planningInputHash, taskIds: ['t1'],
                     overrideType: key, value: value, rangeStart: request.planningRangeStart.toString(),
                     rangeEnd: request.planningRangeEnd.toString(), expiresAt: request.planningRangeEnd.toString(),
                     confidence: 0.9, rationale: 'Concrete candidate-local timing for human review']
                }
                String json = JsonOutput.toJson([schemaVersion: 1, suggestionType: request.suggestionType,
                    correlationId: request.correlationId, suggestions: rows])
                LlmGatewayResult.success(new LlmResponse(request.correlationId, request.suggestionType, 1, json, json.bytes.length))
            } as LlmGateway
        }
        Map aiConfig = [ai: [enabled: true, provider: 'fixture', model: 'fixture-model',
            allowed_suggestion_types: ['temporary_planning_overrides']]]
        def parts = build(state, now, socket, null, null, null, new ManualScheduler(), null, aiConfig, null, factory)
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def first = daemon.runNow('daily')
        def source = parts[2].fetchTasks()
        def store = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
        Map retained = store.reviewByCandidate('C123', first.threadTs, first.proposalId, first.planHash)

        when:
        daemon.handleEvent(entry == 'popup' ? new MessagingEvent(eventId: 'time-preview', type: 'review_intent', actorId: 'U1',
            channelId: 'C123', threadTs: first.threadTs, text: feedback,
            review: [reference: retained.reference, intent: 'preview', workspace: 'T1']) :
            new MessagingEvent(eventId: 'time-preview', type: 'command', actorId: 'U1',
                channelId: 'C123', messageTs: 'command.1', text: "replan daily ${feedback}"))
        def pending = store.find('C123', first.threadTs).pendingConfirmation

        then:
        requests.size() == 1
        requests[0].suggestionType == 'temporary_planning_overrides'
        requests[0].context.feedback == feedback
        requests[0].context.planningTimezone == 'UTC'
        requests[0].context.tasks.find { it.id == 't1' }.ps == '2026-08-17T09:00:00Z'
        pending.contentHash
        !pending.confirmedAt
        new JsonSlurper().parseText(pending.canonicalJson).suggestions.collectEntries { [(it.overrideType): it.value] } == bounds
        store.find('C123', first.threadTs).iteration == 1
        parts[1].planStore.listPlanIds().size() == 1
        calls.any { it.method == 'chat.postMessage' && it.payload.thread_ts == first.threadTs &&
            it.payload.text.contains('Timezone: UTC') && it.payload.text.contains('Nothing applied') &&
            it.payload.text.contains('• ') && it.payload.text.contains('\n\nConfirmation expires:') &&
            !it.payload.text.contains('T09:00:00Z') }
        entry != 'popup' || modalResults.last().screen == 'confirm_feedback'

        when: 'confirmation uses persisted exact data without asking AI again'
        daemon.close()
        def resumed = build(state, now, socket, null, parts[2], parts[2], new ManualScheduler(), null, aiConfig,
            parts[3], { throw new AssertionError('confirmation must not call AI') })
        daemon = resumed[0]
        daemon.start()
        MessagingEvent confirm = entry == 'popup' ? new MessagingEvent(eventId: 'time-confirm', type: 'review_intent', actorId: 'U1',
            channelId: 'C123', threadTs: first.threadTs,
            review: [reference: retained.reference, intent: 'generate', workspace: 'T1', confirmationHash: pending.contentHash]) :
            new MessagingEvent(eventId: 'time-confirm', type: 'command', actorId: 'U1',
                channelId: 'C123', messageTs: 'command.2', text: 'replan daily')
        daemon.handleEvent(confirm)
        daemon.handleEvent(confirm)
        def revised = store.find('C123', first.threadTs)
        def plan = resumed[1].planStore.load(revised.planId)

        then:
        revised.iteration == 2
        plan.scheduledBlocks*.start == (expectedStart ? [Instant.parse(expectedStart)] : [])
        plan.unscheduled*.task*.id == (expectedStart ? [] : ['t1'])
        plan.slots*.end.max() == Instant.parse(pending.rangeEnd)
        plan.explanations.count { it.code == 'AI_CONFIRMED_TEMPORARY_OVERRIDE' } == bounds.size()
        parts[2].fetchTasks() == source
        parts[2].dueUpdates.empty
        parts[2].priorityUpdates.empty
        parts[2].deadlineUpdates.empty
        parts[3].upserts.empty

        cleanup:
        daemon?.close()

        where:
        entry   | scenario          | feedback                                   | bounds                                                                                | expectedStart
        'popup' | 'daytime'         | 'Alarm testing between 10 and 11'          | [daily_window: '10:00-11:00']                                                           | '2026-08-17T10:00:00Z'
        'slash' | 'daytime'         | 'Alarm testing between 10 and 11'          | [daily_window: '10:00-11:00']                                                           | '2026-08-17T10:00:00Z'
        'popup' | 'one-week delay'  | 'Defer training one week'                  | [not_before: '2026-08-24T09:00:00Z']                                                    | null
        'slash' | 'one-week delay'  | 'Defer training one week'                  | [not_before: '2026-08-24T09:00:00Z']                                                    | null
        'popup' | 'named months'    | 'Birthday shopping in January or early February' | [not_before: '2027-01-01T00:00:00Z', not_after: '2027-02-11T00:00:00Z']             | null
        'slash' | 'named months'    | 'Birthday shopping in January or early February' | [not_before: '2027-01-01T00:00:00Z', not_after: '2027-02-11T00:00:00Z']             | null
        'popup' | 'date interval'   | 'Schedule between 10:15 and 11 on Monday'  | [not_before: '2026-08-17T10:15:00Z', not_after: '2026-08-17T11:00:00Z']                   | '2026-08-17T10:15:00Z'
        'slash' | 'date interval'   | 'Schedule between 10:15 and 11 on Monday'  | [not_before: '2026-08-17T10:15:00Z', not_after: '2026-08-17T11:00:00Z']                   | '2026-08-17T10:15:00Z'
    }

    def 'popup revisions use exact validated temporary overrides repeatedly without source edits or old-candidate authority'() {
        given:
        File state = Files.createTempDirectory('smartplanner-popup-loop-').toFile()
        def now = new AtomicReference<>(initial)
        List<Map> calls = [], modalResults = []
        def socket = reviewSocket(state, calls, [rootUpdate: true])
        socket.metaClass.reviewResult = { MessagingEvent event, Map result -> modalResults << result }
        boolean omitDuration = false
        def parts = build(state, now, socket, validatedOverrides(now, [], { rows ->
            omitDuration ? rows.findAll { it.overrideType != 'duration_minutes' } : rows
        }), null, null, new ManualScheduler())
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def first = daemon.runNow('daily')
        def store = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
        Map original = store.reviewByCandidate('C123', first.threadTs, first.proposalId, first.planHash)
        Closure intent = { String eventId, String operation, Map retained, String text = '', String confirmationHash = null ->
            daemon.handleEvent(new MessagingEvent(eventId: eventId, type: 'review_intent', actorId: 'U1', channelId: 'C123',
                threadTs: first.threadTs, text: text, review: [reference: retained.reference, intent: operation, workspace: 'T1', confirmationHash: confirmationHash]))
        }

        expect:
        calls.find { it.method == 'chat.postMessage' }.payload.text.contains('Nothing applied')
        calls.find { it.method == 'chat.postMessage' }.payload.text.length() < 1500
        calls.findAll { it.method == 'chat.postMessage' && it.payload.thread_ts == first.threadTs }
            .take(4)*.payload*.text == ['Plan ID:', first.planId,
                'Copy the next message to request a revision. This command targets the latest active proposal for this planning run, not the plan ID above.',
                "${parts[5].slack.command ?: '/smartplanner'} replan daily"]

        when: 'explicitly re-confirm the temporary duration and context for each successor, including a fourth revision'
        (1..3).each { int n ->
            def current = store.find('C123', first.threadTs)
            Map retained = store.reviewByCandidate('C123', first.threadTs, current.proposalId, current.planHash)
            intent("preview-${n}", 'preview', retained, 'Give Target report 45 minutes and retain planning-only deep-focus for this candidate')
            def pending = store.find('C123', first.threadTs).pendingConfirmation
            assert pending.contentHash
            if (n == 1) {
                def busy = daemon.@running['daily']
                assert busy.compareAndSet(false, true)
                try {
                    try {
                        intent("generate-${n}", 'generate', retained, '', pending.contentHash.toString())
                        assert false: 'busy accepted work must remain recoverable'
                    } catch (IllegalStateException expected) {
                        assert expected.message.contains('retained interactive intent')
                    }
                    assert modalResults.last().revisionPhase == 'recovering'
                    assert store.recoverableEventPayloads()*.eventId == ['generate-1']
                } finally { busy.set(false) }
            }
            intent("generate-${n}", 'generate', retained, '', pending.contentHash.toString())
            assert store.find('C123', first.threadTs).iteration == n + 1
            assert modalResults.findAll { it.revisionPhase }[-2..-1]*.revisionPhase == ['generating', 'complete']
            assert modalResults.last().revisionMessage.startsWith("Revision ${n + 1} published.")
        }
        def latest = store.find('C123', first.threadTs)

        then:
        latest.iteration == 4
        parts[1].planStore.load(latest.planId).tasks.find { it.id == 't1' }.effectiveDuration.toMinutes() == 45
        parts[2].fetchTasks()[0].duration.amount == 30
        !parts[2].fetchTasks()[0].labels.contains('deep-focus')
        parts[2].dueUpdates.empty
        parts[3].upserts.empty
        calls.any { it.method == 'chat.update' }
        daemon.resolveReview(original.reference, 'U1', 'C123', first.threadTs).status == 'SUPERSEDED'
        !daemon.resolveReview(original.reference, 'OTHER', 'C123', first.threadTs)
        calls.any { it.method == 'chat.postMessage' && it.payload.text.contains('no placement or risk inventory changed') }

        when: 'old application intent and old interpretation cannot retarget the successor'
        intent('old-apply', 'apply', original)
        def retainedLatest = store.reviewByCandidate('C123', first.threadTs, latest.proposalId, latest.planHash)
        intent('old-confirmation', 'generate', retainedLatest, '', 'not-the-confirmation')

        then:
        store.find('C123', first.threadTs).iteration == 4
        modalResults.last().revisionPhase == 'refused'
        modalResults.last().revisionMessage.contains('interpretation expired or changed')
        parts[2].dueUpdates.empty
        parts[3].upserts.empty
        new todoistcaldavsync.planner.state.DecisionStore(parts[5].decisionsDir).listIds().empty

        when: 'full text is readable for a superseded candidate and repeated reads reference the same delivery'
        daemon.handleEvent(new MessagingEvent(eventId: 'details-first', type: 'thread_reply', actorId: 'U1', channelId: 'C123',
            threadTs: first.threadTs, text: "details ${first.proposalId} ${first.planHash.take(12)}"))
        int deliveredPages = calls.count { it.method == 'chat.postMessage' && it.payload.text.contains('Structured actions:') }
        daemon.handleEvent(new MessagingEvent(eventId: 'details-repeat', type: 'thread_reply', actorId: 'U1', channelId: 'C123',
            threadTs: first.threadTs, text: "details ${first.proposalId} ${first.planHash.take(12)}"))

        then:
        deliveredPages > 0
        calls.count { it.method == 'chat.postMessage' && it.payload.text.contains('Structured actions:') } == deliveredPages
        calls.last().payload.text.contains('already in this thread')

        when: 'a later context-only request does not silently inherit the previous temporary duration'
        omitDuration = true
        intent('context-preview', 'preview', retainedLatest, 'Only add deep-focus context this time')
        intent('context-generate', 'generate', retainedLatest, '', store.find('C123', first.threadTs).pendingConfirmation.contentHash)
        def reset = store.find('C123', first.threadTs)

        then:
        reset.iteration == 5
        parts[1].planStore.load(reset.planId).tasks[0].effectiveDuration.toMinutes() == 30
        parts[1].planStore.load(reset.planId).tasks[0].labels.contains('deep-focus')
        parts[2].dueUpdates.empty
        parts[3].upserts.empty

        cleanup:
        daemon?.close()
    }

    def 'popup application recovers #checkpoint without a duplicate approval or provider write'() {
        given:
        File state = Files.createTempDirectory('smartplanner-popup-apply-').toFile()
        def now = new AtomicReference<>(initial)
        List<Map> calls = []
        boolean armed = false
        def store = new ConversationStore(state.toPath().resolve('deliveries/conversations'), { Map root ->
            Map work = root.reviewWork?.get('popup-apply') ?: [:]
            boolean fail = checkpoint == 'after_decision' ? work.state == 'APPLYING' :
                checkpoint == 'after_application' ? work.state == 'COMPLETE' :
                checkpoint == 'after_result' ? root.conversations.values().any { it.status == 'APPLIED' } : false
            if (armed && fail) {
                armed = false
                throw new IOException('injected application interruption')
            }
        })
        def parts = build(state, now, reviewSocket(state, calls), null, null, null, new ManualScheduler(), store)
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def first = daemon.runNow('daily')
        Map retained = store.reviewByCandidate('C123', first.threadTs, first.proposalId, first.planHash)
        def event = new MessagingEvent(eventId: 'popup-apply', type: 'review_intent', actorId: 'U1', channelId: 'C123',
            threadTs: first.threadTs, review: [reference: retained.reference, intent: 'apply', workspace: 'T1'])
        armed = true

        when:
        daemon.handleEvent(event)

        then:
        thrown(IOException)

        when: 'restart reclaims the exact retained intent and reconciles already written application receipts'
        daemon.close()
        def restarted = build(state, now, reviewSocket(state, calls), null, parts[2], parts[2], new ManualScheduler(), null, [:], parts[3])
        SmartPlannerDaemon recovered = restarted[0]
        recovered.start()
        recovered.handleEvent(event)
        recovered.handleEvent(event)
        def decisions = new todoistcaldavsync.planner.state.DecisionStore(parts[5].decisionsDir)

        then:
        new spock.util.concurrent.PollingConditions(timeout: 3).eventually {
            assert store.find('C123', first.threadTs).status == 'APPLIED'
            assert calls.any { it.method == 'chat.postMessage' && it.payload.text.contains('Application outcome: `APPLIED`') }
        }
        decisions.listForCorrelation('popup-apply').findAll { it.status == 'ACCEPTED' }.size() == 1
        parts[2].dueUpdates.size() == 1
        parts[3].upserts.size() == 1
        calls.any { it.method == 'chat.postMessage' && it.payload.text.contains('Application outcome: `APPLIED`') && it.payload.text.contains('unresolved Deadline risks remain') }
        recovered.resolveReview(retained.reference, 'U1', 'C123', first.threadTs).status == 'APPLIED'

        cleanup:
        daemon?.close()
        recovered?.close()

        where:
        checkpoint << ['after_decision', 'after_application', 'after_result']
    }

    def 'popup revision recovers #checkpoint with only one published successor and a durable result'() {
        given:
        File state = Files.createTempDirectory('smartplanner-popup-revision-').toFile()
        def now = new AtomicReference<>(initial)
        List<Map> calls = []
        boolean armed = false
        def store = new ConversationStore(state.toPath().resolve('deliveries/conversations'), { Map root ->
            Map work = root.reviewWork?.get('popup-generate') ?: [:]
            boolean fail = checkpoint == 'before_preparation' ? work.state == 'PREPARED' :
                checkpoint == 'after_publication' ? root.conversations.values().any { it.iteration == 2 } :
                checkpoint == 'after_activation' ? work.state == 'COMPLETE' :
                root.events?.get('popup-generate')?.status == 'COMPLETED'
            if (armed && fail) {
                armed = false
                throw new IOException('injected revision interruption')
            }
        })
        def parts = build(state, now, reviewSocket(state, calls), null, null, null, new ManualScheduler(), store)
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def first = daemon.runNow('daily')
        Map retained = store.reviewByCandidate('C123', first.threadTs, first.proposalId, first.planHash)
        daemon.handleEvent(new MessagingEvent(eventId: 'popup-preview', type: 'review_intent', actorId: 'U1', channelId: 'C123',
            threadTs: first.threadTs, text: 'try again', review: [reference: retained.reference, intent: 'preview', workspace: 'T1']))
        def event = new MessagingEvent(eventId: 'popup-generate', type: 'review_intent', actorId: 'U1', channelId: 'C123',
            threadTs: first.threadTs, review: [reference: retained.reference, intent: 'generate', workspace: 'T1',
                confirmationHash: store.find('C123', first.threadTs).pendingConfirmation.contentHash])
        armed = true

        when:
        daemon.handleEvent(event)

        then:
        thrown(IOException)

        when:
        daemon.close()
        def restarted = build(state, now, reviewSocket(state, calls), null, null, null, new ManualScheduler())
        SmartPlannerDaemon recovered = restarted[0]
        recovered.start()
        recovered.handleEvent(event)
        recovered.handleEvent(event)
        new spock.util.concurrent.PollingConditions(timeout: 3).eventually {
            assert store.find('C123', first.threadTs).iteration == 2
            assert store.recoverableEventPayloads().empty
        }
        def next = store.find('C123', first.threadTs)

        then:
        next.status == 'ACTIVE'
        next.iteration == 2
        next.previousProposalId == first.proposalId
        restarted[1].planStore.load(next.planId).tasks[0].priority == 4
        calls.count { it.method == 'chat.postMessage' && it.payload.text.contains('Revision 2 · Awaiting review') } == 1
        calls.count { it.method == 'chat.postMessage' && it.payload.text.startsWith('Revision 2 published.') } == 1
        parts[2].dueUpdates.empty
        parts[3].upserts.empty
        restarted[2].dueUpdates.empty
        restarted[3].upserts.empty
        store.recoverableEventPayloads().empty

        cleanup:
        daemon?.close()
        recovered?.close()

        where:
        checkpoint << ['before_preparation', 'after_publication', 'after_activation', 'after_receipt']
    }

    def 'popup reports #outcome without claiming full success or retrying unknown writes'() {
        given:
        File state = Files.createTempDirectory('smartplanner-popup-incomplete-').toFile()
        def now = new AtomicReference<>(initial)
        List<Map> calls = []
        def parts = build(state, now, reviewSocket(state, calls), null, null, null, new ManualScheduler())
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def first = daemon.runNow('daily')
        def store = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
        Map retained = store.reviewByCandidate('C123', first.threadTs, first.proposalId, first.planHash)
        if (outcome == 'PARTIAL') parts[2].failDueOnCall = 1
        else parts[1].metaClass.applyDecision = { String plan, String decision -> throw new IOException('interrupted after applying checkpoint') }
        def event = new MessagingEvent(eventId: 'incomplete', type: 'review_intent', actorId: 'U1', channelId: 'C123',
            threadTs: first.threadTs, review: [reference: retained.reference, intent: 'apply', workspace: 'T1'])

        when:
        try { daemon.handleEvent(event) } catch (IOException ignored) { }
        daemon.handleEvent(event)
        daemon.handleEvent(new MessagingEvent(eventId: 'new-click', type: 'review_intent', actorId: 'U1', channelId: 'C123',
            threadTs: first.threadTs, review: event.review))

        then:
        store.find('C123', first.threadTs).status == 'APPLY_' + outcome
        calls.any { it.method == 'chat.postMessage' && it.payload.text.contains("Application outcome: `${outcome}`") &&
            it.payload.text.contains('no automatic retry is authorized') }
        parts[3].upserts.size() == (outcome == 'PARTIAL' ? 1 : 0)
        parts[2].dueUpdates.size() == (outcome == 'PARTIAL' ? 1 : 0)
        new todoistcaldavsync.planner.state.DecisionStore(parts[5].decisionsDir).listForCorrelation('new-click').empty

        cleanup:
        daemon?.close()

        where:
        outcome << ['PARTIAL', 'UNKNOWN']
    }

    def 'temporary popup feedback cannot edit numbered source risks and expired or superseded confirmations cannot apply'() {
        given:
        File state = Files.createTempDirectory('smartplanner-popup-refusals-').toFile()
        def now = new AtomicReference<>(initial)
        List<Map> calls = []
        def source = new InMemoryTodoistGateway([[id: 't1', content: 'Deadline task', labels: ['schedule'], priority: 2,
            deadline: [date: '2026-08-07'], duration: [amount: 30, unit: 'minute']]])
        def parts = build(state, now, reviewSocket(state, calls), null, source, source, new ManualScheduler())
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def first = daemon.runNow('daily')
        def store = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
        Map retained = store.reviewByCandidate('C123', first.threadTs, first.proposalId, first.planHash)
        Closure intent = { String id, String operation, String text = '', String hash = null ->
            daemon.handleEvent(new MessagingEvent(eventId: id, type: 'review_intent', actorId: 'U1', channelId: 'C123',
                threadTs: first.threadTs, text: text, review: [reference: retained.reference, intent: operation, workspace: 'T1', confirmationHash: hash]))
        }

        when: 'a numbered source-edit request in the temporary form is refused with AI disabled'
        intent('source-preview', 'preview', '1 elevate to P2')

        then:
        first.overrides.deadlineRisks.size() == 1
        source.priorityUpdates.empty
        source.deadlineUpdates.empty
        source.dueUpdates.empty
        calls.any { it.method == 'chat.postMessage' && it.payload.text.contains('AI is disabled') }
        store.find('C123', first.threadTs).pendingConfirmation.isEmpty()

        when: 'an expired interpretation grants no revision and does not block fresh review'
        intent('valid-preview', 'preview', 'try again')
        String confirmation = store.find('C123', first.threadTs).pendingConfirmation.contentHash
        now.set(initial.plusSeconds(901))
        intent('expired-generate', 'generate', '', confirmation)

        then:
        store.find('C123', first.threadTs).iteration == 1
        store.find('C123', first.threadTs).pendingConfirmation.isEmpty()

        when: 'a newly published same-run parent leaves the old candidate read-only'
        def latest = daemon.runNow('daily')
        intent('superseded-apply', 'apply')
        Map oldReview = daemon.resolveReview(retained.reference, 'U1', 'C123', first.threadTs)

        then:
        oldReview.status == 'SUPERSEDED'
        oldReview.latestThread == latest.threadTs
        oldReview.latestReference != retained.reference
        store.find('C123', latest.threadTs).status == 'ACTIVE'
        source.priorityUpdates.empty
        source.dueUpdates.empty
        parts[3].upserts.empty
        new todoistcaldavsync.planner.state.DecisionStore(parts[5].decisionsDir).listIds().empty

        when: 'changed policy blocks even an exact active-candidate application before persisting approval'
        daemon.close()
        def restarted = build(state, now, reviewSocket(state, calls), null, source, source, new ManualScheduler(), null,
            [tasks: [scheduling_eligible_labels: ['schedule'], default_duration_minutes: 30, default_deadline_mode: 'soft']])
        SmartPlannerDaemon recovered = restarted[0]
        recovered.start()
        Map active = store.reviewByCandidate('C123', latest.threadTs, latest.proposalId, latest.planHash)
        recovered.handleEvent(new MessagingEvent(eventId: 'blocked-policy', type: 'review_intent', actorId: 'U1', channelId: 'C123',
            threadTs: latest.threadTs, review: [reference: active.reference, intent: 'apply', workspace: 'T1']))

        then:
        calls.any { it.method == 'chat.postMessage' && it.payload.text.contains('Deadline policy changed') }
        new todoistcaldavsync.planner.state.DecisionStore(parts[5].decisionsDir).listIds().empty
        source.dueUpdates.empty
        restarted[3].upserts.empty

        cleanup:
        daemon?.close()
        recovered?.close()
    }

    def 'LLM feedback requires deterministic confirmation before a replan and never writes providers'() {
        given:
        File state = Files.createTempDirectory('smartplanner-ai-confirm-').toFile()
        def now = new AtomicReference<>(initial)
        List<String> requestedTypes = []
        Closure provider = validatedOverrides(now, requestedTypes)
        def source = new InMemoryTodoistGateway([
            [id: 't1', content: 'Target report', labels: ['schedule'], priority: 2, duration: [amount: 30, unit: 'minute']],
            [id: 't2', content: 'Control report', labels: ['schedule'], priority: 1, duration: [amount: 30, unit: 'minute']]])
        Map contextConfig = [tasks: [scheduling_eligible_labels: ['schedule'], default_duration_minutes: 30,
            contexts: [focus: [match_labels: ['deep-focus'], preferred_windows: ['weekday 11:00-12:00'],
                preferred_bonus: 10000, avoid_penalty: 10000]]]]
        contextConfig.integration = config(state).planner.integration
        contextConfig.integration.feedback.allowed_actors = ['U12345678']
        def parts = build(state, now, new InMemoryMessagingSurface(), provider, source, source,
            null, null, contextConfig)
        SmartPlannerDaemon daemon = parts[0]
        InMemoryMessagingSurface surface = parts[4]
        daemon.start()
        def proposal = daemon.runNow('daily')

        when: 'unmatched natural-language feedback produces only a pending suggestion'
        surface.emit(new MessagingEvent(eventId: 'ai-feedback', type: 'thread_reply', actorId: 'U12345678',
            channelId: 'C123', messageTs: '2500.1', threadTs: proposal.threadTs,
            text: 'Please make tomorrow less busy'))
        def pending = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
            .find('C123', proposal.threadTs)

        then:
        pending.iteration == 1
        pending.pendingConfirmation.action == 'replan'
        pending.pendingConfirmation.planId == pending.planId
        surface.replies.last().text.contains('45')
        parts[1].planStore.load(pending.planId).tasks*.effectiveDuration*.toMinutes() == [30L, 30L]
        surface.replies.last().text.contains('configured replan phrase')
        parts[2].dueUpdates.empty
        parts[3].upserts.empty

        when: 'a process restart restores the exact canonical suggestions without another LLM call'
        daemon.close()
        parts = build(state, now, new InMemoryMessagingSurface(), provider, source, source,
            null, null, contextConfig)
        daemon = parts[0]
        surface = parts[4]
        daemon.start()

        then:
        requestedTypes.size() == 2

        when: 'the authorized deterministic phrase confirms the exact pending suggestion'
        now.set(initial.plusSeconds(60))
        surface.emit(new MessagingEvent(eventId: 'ai-confirm', type: 'thread_reply', actorId: 'U12345678',
            channelId: 'C123', messageTs: '2500.2', threadTs: proposal.threadTs, text: 'try again'))
        def confirmed = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
            .find('C123', proposal.threadTs)

        then:
        requestedTypes == ['conversational_feedback_interpretation', 'temporary_planning_overrides']
        confirmed.iteration == 2
        confirmed.pendingConfirmation.isEmpty()
        def revised = parts[1].planStore.load(confirmed.planId)
        revised.tasks.find { it.id == 't1' }.effectiveDuration.toMinutes() == 45
        revised.tasks.find { it.id == 't2' }.effectiveDuration.toMinutes() == 30
        revised.tasks.find { it.id == 't1' }.labels.contains('deep-focus')
        def intervals = revised.scheduledBlocks.collectMany { it.memberIntervals }
        java.time.Duration.between(intervals.find { it.taskId == 't1' }.start, intervals.find { it.taskId == 't1' }.end).toMinutes() == 45
        java.time.Duration.between(intervals.find { it.taskId == 't2' }.start, intervals.find { it.taskId == 't2' }.end).toMinutes() == 30
        intervals.find { it.taskId == 't1' }.start == Instant.parse('2026-08-17T11:00:00Z')
        revised.slots*.end.max() <= Instant.parse(pending.pendingConfirmation.rangeEnd)
        revised.explanations.count { it.code == 'AI_CONFIRMED_TEMPORARY_OVERRIDE' } == 2
        source.fetchTasks()*.duration*.amount == [30, 30]
        source.fetchTasks()*.labels == [['schedule'], ['schedule']]
        parts[2].dueUpdates.empty
        parts[3].upserts.empty

        when: 'the exact confirmation envelope is redelivered after another restart'
        daemon.close()
        parts = build(state, now, new InMemoryMessagingSurface(), provider, source, source,
            null, null, contextConfig)
        daemon = parts[0]
        surface = parts[4]
        daemon.start()
        surface.emit(new MessagingEvent(eventId: 'ai-confirm', type: 'thread_reply', actorId: 'U12345678',
            channelId: 'C123', messageTs: '2500.2', threadTs: proposal.threadTs, text: 'try again'))

        then:
        parts[1].planStore.listPlanIds().size() == 2
        surface.replies.empty

        cleanup:
        daemon?.close()
    }

    def 'concurrent exact AI confirmations cannot publish two successor proposals'() {
        given:
        File state = Files.createTempDirectory('smartplanner-ai-concurrent-').toFile()
        def now = new AtomicReference<>(initial)
        def entered = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        boolean holdReads = false
        def source = new InMemoryTodoistGateway([[id: 't1', content: 'Target', labels: ['schedule'],
            priority: 2, duration: [amount: 30, unit: 'minute']]])
        TodoistReadGateway reader = { ->
            if (holdReads) { entered.countDown(); assert release.await(5, TimeUnit.SECONDS) }
            source.fetchTasks()
        } as TodoistReadGateway
        def parts = build(state, now, new InMemoryMessagingSurface(), validatedOverrides(now), reader, source)
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def proposal = daemon.runNow('daily')
        parts[4].emit(new MessagingEvent(eventId: 'suggest', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '2850.1', threadTs: proposal.threadTs, text: 'adjust estimate'))
        holdReads = true
        List<Throwable> failures = new java.util.concurrent.CopyOnWriteArrayList<>()
        Closure confirm = { String id ->
            try { parts[4].emit(new MessagingEvent(eventId: id, type: 'thread_reply', actorId: 'U1',
                channelId: 'C123', messageTs: '2850.' + id, threadTs: proposal.threadTs, text: 'try again')) }
            catch (Throwable failure) { failures.add(failure) }
        }

        when:
        Thread first = Thread.start { confirm('first') }
        assert entered.await(5, TimeUnit.SECONDS)
        assert daemon.@mutationLock.tryLock()
        try {
            def lease = new ApplicationStateStore(parts[5].applicationsDir).tryMutationLease()
            assert lease.present
            lease.get().call()
        } finally { daemon.@mutationLock.unlock() }
        Thread second = Thread.start { confirm('second') }
        new spock.util.concurrent.PollingConditions(timeout: 3).eventually {
            assert failures.empty
            assert parts[4].replies.count { it.text.contains('Revised proposal') } == 0
        }
        release.countDown()
        first.join(5000)
        second.join(5000)

        then:
        !first.alive && !second.alive
        failures.empty
        new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
            .find('C123', proposal.threadTs).iteration == 2
        parts[1].planStore.listPlanIds().size() == 2
        parts[4].replies.count { it.text.contains('Revised proposal') } == 1
        parts[4].replies.any { it.text.contains('already resolved') }
        source.dueUpdates.empty
        parts[3].upserts.empty

        cleanup:
        release.countDown()
        daemon?.close()
    }

    def 'interrupted AI generation reuses its durable intent and exact saved successor after restart'() {
        given:
        File state = Files.createTempDirectory('smartplanner-ai-interrupt-').toFile()
        def now = new AtomicReference<>(initial)
        boolean failPublicationBarrier = true
        def failingStore = new ConversationStore(state.toPath().resolve('deliveries/conversations'), { Map root ->
            if (failPublicationBarrier && root.conversations.values().any { it.status == 'PUBLISHING_REVISION' }) {
                failPublicationBarrier = false
                throw new IOException('injected interruption before publishing barrier')
            }
        })
        def provider = validatedOverrides(now)
        def parts = build(state, now, new InMemoryMessagingSurface(), provider, null, null, null, failingStore)
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def proposal = daemon.runNow('daily')
        parts[4].emit(new MessagingEvent(eventId: 'suggest', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '2900.1', threadTs: proposal.threadTs, text: 'adjust estimate'))

        when:
        parts[4].emit(new MessagingEvent(eventId: 'confirm-interrupted', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '2900.2', threadTs: proposal.threadTs, text: 'try again'))

        then:
        thrown(Exception)
        parts[1].planStore.listPlanIds().size() == 2

        when:
        def intent = failingStore.find('C123', proposal.threadTs).pendingConfirmation
        def successor = parts[1].planStore.load(intent.successorPlanId)
        parts[4].emit(new MessagingEvent(eventId: 'unrelated-feedback', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '2900.3', threadTs: proposal.threadTs, text: 'yes'))

        then: 'another action cannot erase the in-progress confirmation or approve its old plan'
        failingStore.find('C123', proposal.threadTs).pendingConfirmation == intent
        parts[4].replies.last().text.contains('already in progress')
        parts[2].dueUpdates.empty
        parts[3].upserts.empty

        when:
        daemon.close()
        now.set(initial.plusSeconds(120))
        def changedSource = new InMemoryTodoistGateway([[id: 't1', content: 'Changed after generation', labels: ['schedule'],
            priority: 4, duration: [amount: 90, unit: 'minute']]])
        parts = build(state, now, new InMemoryMessagingSurface(), provider, changedSource, changedSource)
        daemon = parts[0]
        daemon.start() // recovers the interrupted confirmation event
        new spock.util.concurrent.PollingConditions(timeout: 3).eventually {
            assert new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).find('C123', proposal.threadTs).iteration == 2
        }
        def resolved = new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).find('C123', proposal.threadTs)

        then:
        resolved.iteration == 2
        resolved.planId == successor.id
        resolved.resolvedAiConfirmation.successorPlanId == successor.id
        parts[1].planStore.listPlanIds().size() == 2
        parts[1].planStore.load(successor.id).createdAt == successor.createdAt
        PlanHash.compute(parts[1].planStore.load(successor.id)) == PlanHash.compute(successor)
        parts[4].replies.count { it.text.contains('Revised proposal') } == 1
        parts[2].dueUpdates.empty
        parts[3].upserts.empty

        cleanup:
        daemon?.close()
    }

    def 'AI confirmation refuses #fault after restart without a successor or provider write'() {
        given:
        File state = Files.createTempDirectory('smartplanner-ai-refusal-').toFile()
        def now = new AtomicReference<>(initial)
        def source = new InMemoryTodoistGateway([[id: 't1', content: 'Target', labels: ['schedule'],
            priority: 2, duration: [amount: 30, unit: 'minute']]])
        boolean targetDeleted = false
        TodoistReadGateway reader = { -> targetDeleted ? [] : source.fetchTasks() } as TodoistReadGateway
        def provider = validatedOverrides(now)
        def parts = build(state, now, new InMemoryMessagingSurface(), provider, reader, source)
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def proposal = daemon.runNow('daily')
        parts[4].emit(new MessagingEvent(eventId: 'suggest', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '2700.1', threadTs: proposal.threadTs, text: 'adjust estimate please'))
        daemon.close()
        def store = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
        def record = store.find('C123', proposal.threadTs)
        Map pending = new LinkedHashMap(record.pendingConfirmation)
        switch (fault) {
            case 'tampered content': pending.canonicalJson = pending.canonicalJson.replace('45', '90'); break
            case 'unknown suggestion': pending.suggestionIds = ['unknown']; break
            case 'legacy pending map': pending = [action: 'replan', overrides: [exclude_task_ids: ['t1']]]; break
            case 'wrong thread binding': pending.threadTs = 'different-thread'; break
            case 'stale plan': pending.planHash = 'f' * 64; break
            case 'feedback target no longer eligible': source.getTask('t1').labels = []; break
            case 'deleted feedback target': targetDeleted = true; break
            case 'expired confirmation': now.set(initial.plusSeconds(901)); break
            case 'missing signing key': Files.delete(parts[5].decisionsDir.resolve('.ai-suggestion-signing-key')); break
            case 'corrupt signing key': Files.write(parts[5].decisionsDir.resolve('.ai-suggestion-signing-key'), new byte[32]); break
        }
        store.save(record.withPendingConfirmation(pending, now.get()))
        parts = build(state, now, new InMemoryMessagingSurface(), provider, reader, source,
            null, null, [:], parts[3])
        daemon = parts[0]
        daemon.start()

        when:
        parts[4].emit(new MessagingEvent(eventId: 'confirm', type: 'thread_reply',
            actorId: fault == 'unauthorized actor' ? 'U2' : 'U1', channelId: 'C123',
            messageTs: '2700.2', threadTs: proposal.threadTs, text: 'try again'))

        then:
        store.find('C123', proposal.threadTs).iteration == 1
        parts[1].planStore.listPlanIds().size() == 1
        parts[4].replies.last().text =~ /(?i)(failed safely|not authorized)/
        source.dueUpdates.empty
        source.deadlineUpdates.empty
        parts[3].upserts.empty
        !Files.exists(parts[5].decisionsDir.resolve('ai-suggestion-decisions.json'))
        !(fault in ['feedback target no longer eligible', 'deleted feedback target']) ||
            (parts[4].replies.last().text.contains('no task was substituted') &&
                store.find('C123', proposal.threadTs).pendingConfirmation.isEmpty())

        cleanup:
        daemon?.close()

        where:
        fault << ['tampered content', 'unknown suggestion', 'legacy pending map', 'wrong thread binding',
            'stale plan', 'feedback target no longer eligible', 'deleted feedback target', 'expired confirmation',
            'missing signing key', 'corrupt signing key', 'unauthorized actor']
    }

    def 'AI #result overrides never become an actionable pending confirmation'() {
        given:
        File state = Files.createTempDirectory('smartplanner-ai-empty-').toFile()
        def now = new AtomicReference<>(initial)
        def provider = validatedOverrides(now, [], { List rows ->
            result == 'empty' ? [] : rows.collect { row -> row + [rangeEnd:
                Instant.parse(row.rangeEnd).minusSeconds(3600).toString()] }
        })
        def parts = build(state, now, new InMemoryMessagingSurface(), provider)
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def proposal = daemon.runNow('daily')

        when:
        parts[4].emit(new MessagingEvent(eventId: 'suggest', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '2800.1', threadTs: proposal.threadTs, text: 'adjust the estimate'))

        then:
        new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
            .find('C123', proposal.threadTs).pendingConfirmation.isEmpty()
        parts[1].planStore.listPlanIds().size() == 1
        parts[4].replies.last().text =~ /(?i)(no temporary changes to confirm|exact reviewed planning range)/
        parts[2].dueUpdates.empty
        parts[3].upserts.empty

        cleanup:
        daemon?.close()

        where:
        result << ['empty', 'narrower-range']
    }

    def 'AI authentication failure becomes daemon state and clears after a fresh successful result'() {
        given:
        File state = Files.createTempDirectory('smartplanner-ai-reauth-').toFile()
        def now = new AtomicReference<>(initial)
        int calls=0
        Closure provider = { plan, String type, String correlationId, String feedback ->
            calls++
            if(calls==1)return [accepted:false,error:[errorClass:LlmErrorClass.AUTHENTICATION]]
            [accepted:true,bundle:[suggestions:[[action:'ACKNOWLEDGE',rationale:'safe']]]]
        }
        def parts=build(state,now,new InMemoryMessagingSurface(),provider)
        SmartPlannerDaemon daemon=parts[0];InMemoryMessagingSurface surface=parts[4]
        daemon.start();def proposal=daemon.runNow('daily')

        when:
        surface.emit(new MessagingEvent(eventId:'auth-failed',type:'thread_reply',actorId:'U1',
            channelId:'C123',messageTs:'2600.1',threadTs:proposal.threadTs,text:'interpret this'))

        then:
        daemon.statusSnapshot().ai.state=='REAUTHENTICATION_REQUIRED'
        surface.replies.last().text.contains('ai-auth-login')
        parts[2].dueUpdates.empty && parts[3].upserts.empty

        when:
        surface.emit(new MessagingEvent(eventId:'auth-recovered',type:'thread_reply',actorId:'U1',
            channelId:'C123',messageTs:'2600.2',threadTs:proposal.threadTs,text:'interpret again'))

        then:
        !daemon.statusSnapshot().containsKey('ai')
        parts[2].dueUpdates.empty && parts[3].upserts.empty

        cleanup:
        daemon?.close()
    }

    def 'daemon shutdown interrupts active AI and rejects its late result'() {
        given:
        File state=Files.createTempDirectory('smartplanner-ai-shutdown-').toFile()
        def now=new AtomicReference<>(initial)
        def entered=new CountDownLatch(1)
        Closure provider={plan,String type,String correlationId,String feedback->
            entered.countDown()
            try { new CountDownLatch(1).await(30,TimeUnit.SECONDS) }
            catch(InterruptedException ignored) { }
            [accepted:true,bundle:[suggestions:[[action:'ACKNOWLEDGE',rationale:'too late']]]]
        }
        def parts=build(state,now,new InMemoryMessagingSurface(),provider)
        SmartPlannerDaemon daemon=parts[0];InMemoryMessagingSurface surface=parts[4]
        daemon.start();def proposal=daemon.runNow('daily')
        Thread request=Thread.start {
            try {
                surface.emit(new MessagingEvent(eventId:'slow-ai',type:'thread_reply',actorId:'U1',
                    channelId:'C123',messageTs:'2700.1',threadTs:proposal.threadTs,text:'interpret slowly'))
            } catch(Throwable ignored) { }
        }
        assert entered.await(5,TimeUnit.SECONDS)

        when:
        daemon.close();request.join(5000)
        def conversation=new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
            .find('C123',proposal.threadTs)

        then:
        !request.alive
        conversation.pendingConfirmation.isEmpty()
        parts[2].dueUpdates.empty && parts[3].upserts.empty

        cleanup:
        try { daemon?.close() } catch(Exception ignored) {}
    }

    def 'legacy untyped AI pending overrides are retained for inspection but confer no authority'() {
        given:
        File state = Files.createTempDirectory('smartplanner-overrides-').toFile()
        def now = new AtomicReference<>(initial)
        def parts = build(state, now)
        SmartPlannerDaemon daemon = parts[0]
        InMemoryMessagingSurface surface = parts[4]
        daemon.start()
        def proposal = daemon.runNow('daily')
        def store = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
        def pending = proposal.withPendingConfirmation([action: 'replan', planId: proposal.planId,
            planHash: proposal.planHash, expiresAt: initial.plusSeconds(60).toString(),
            overrides: [exclude_task_ids: ['missing-task']]], initial)
        store.save(pending)

        when:
        surface.emit(new MessagingEvent(eventId: 'confirm-invalid', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '3000.1', threadTs: proposal.threadTs, text: 'try again'))
        def reloaded = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
            .find('C123', proposal.threadTs)

        then:
        reloaded.pendingConfirmation == pending.pendingConfirmation
        reloaded.iteration == 1
        surface.replies.last().text.contains('pending AI authority is invalid')
        parts[2].dueUpdates.empty
        parts[3].upserts.empty

        cleanup:
        daemon?.close()
    }

    def 'scheduled horizons expose next-run state and duplicate active triggers coalesce exactly once'() {
        given:
        File state = Files.createTempDirectory('smartplanner-schedule-').toFile()
        def now = new AtomicReference<>(initial)
        def scheduler = new ManualScheduler()
        def surface = new InMemoryMessagingSurface()
        def parts = build(state, now, surface, null, null, null, scheduler)
        SmartPlannerDaemon daemon = parts[0]

        when:
        daemon.start()

        then:
        scheduler.fixed.size() == 2
        daemon.statusSnapshot().daily.state == 'SCHEDULED'
        daemon.statusSnapshot().daily.nextRunAt == initial.plusSeconds(30L * 86400L).toString()

        when: 'two triggers arrive while daily is active'
        daemon.@running.daily.set(true)
        daemon.runNow('daily')
        daemon.runNow('daily')

        then:
        daemon.statusSnapshot().daily.state == 'COALESCED'
        scheduler.oneShot.empty

        when: 'the active cycle completes'
        daemon.@running.daily.set(false)
        scheduler.fixed[0].run()

        then: 'one and only one pending cycle is scheduled'
        surface.proposals.size() == 1
        scheduler.oneShot.size() == 1
        scheduler.oneShot[0].delayMillis == 0L

        when:
        scheduler.oneShot[0].command.run()

        then:
        surface.proposals.size() == 2
        daemon.statusSnapshot().daily.state == 'WAITING_FOR_FEEDBACK'
        daemon.statusSnapshot().daily.nextRunAt == initial.plusSeconds(10).toString()

        cleanup:
        daemon?.close()
    }

    def 'recurrence-enabled daemon schedules five-minute item sync and catches up after bootstrap'() {
        given:
        File state = Files.createTempDirectory('smartplanner-recurrence-schedule-').toFile()
        def now = new AtomicReference<>(initial)
        def scheduler = new ManualScheduler()
        def gateway = new LifecycleGateway()
        Map tasks = [scheduling_eligible_labels: ['schedule'], default_duration_minutes: 30,
            recurrence: [enabled: true, rollout_cutoff: '2026-01-01T00:00:00Z']]
        SmartPlannerDaemon daemon = build(state, now, new InMemoryMessagingSurface(), null,
            gateway, gateway, scheduler, null, [tasks: tasks])[0]

        when:
        daemon.start()

        then: 'two planning loops plus the independent item-delta lifecycle loop are registered'
        scheduler.fixed.size() == 3
        scheduler.fixedDelayMillis == [10_000L, 86_400_000L, 300_000L]
        gateway.syncTokens.empty

        when: 'the recurrence loop runs without completion or activity feeds'
        scheduler.fixed[2].run()

        then: 'bootstrap is immediately followed by an incremental empty-state catch-up'
        gateway.syncTokens == ['*', 'bootstrap-token']

        cleanup:
        daemon?.close()
    }

    def 'manual Slack planning survives repeated #failure failures and reports an idle failure honestly'() {
        given:
        File state = Files.createTempDirectory('smartplanner-manual-retry-').toFile()
        def now = new AtomicReference<>(initial)
        def scheduler = new ManualScheduler()
        def surface = new FlakySurface(remainingProposalFailures: failure == 'delivery' ? 4 : 0)
        def parts = build(state, now, surface, null, null, null, scheduler, null,
            [output_calendar: null, routing: [mode: 'legacy_rules', labelsToInclude: ['schedule'],
                rules: [[rule: 'schedule', calendarName: 'Planned']]],
                daemon: [enabled: true, startup_connectivity_check: false,
                    planning_runs: [[name: 'daily', horizon: 'P1D', interval: 'PT10M', run_on_startup: false]]],
                integration: [caldav: [calendars: [[name: 'Planned', url: 'https://calendar.example.test/planned',
                    auth: [type: 'none'], managed_destination: true]]]]])
        SmartPlannerDaemon daemon = parts[0]
        def inbox = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
        def event = new MessagingEvent(eventId: 'manual-retry', type: 'command', actorId: 'U1',
            channelId: 'C123', messageTs: '9.1', text: 'plan daily')
        daemon.start()
        if (failure == 'writer busy') daemon.@mutationLock.lock()

        when:
        try { daemon.handleEvent(event) }
        catch (IllegalStateException expected) { assert failure == 'delivery' }

        then: 'the failed command remains durable rather than being marked complete'
        inbox.recoverableEventPayloads()*.eventId == ['manual-retry']
        daemon.statusSnapshot().daily.state == 'FAILED'
        !daemon.statusSnapshot().daily.active
        daemon.statusSnapshot().slackRecovery == [retainedRequests: 1, retryTimerScheduled: true]

        when: 'status and unrelated completion signals must not bypass the retry timer'
        daemon.handleEvent(new MessagingEvent(eventId: 'manual-status', type: 'command', actorId: 'U1',
            channelId: 'C123', messageTs: '9.2', text: 'status'))

        then:
        surface.delegate.replies.last().text.contains('`FAILED`')
        surface.delegate.replies.last().text.contains('Slack recovery: retained requests `1`; retry timer scheduled `true`')
        inbox.recoverableEventPayloads()*.eventId == ['manual-retry']

        when: 'four failures do not exhaust the retained request'
        (1..3).each { attempt ->
            new spock.util.concurrent.PollingConditions(timeout: 3).eventually {
                assert scheduler.oneShot.size() == attempt
            }
            now.set(initial.plusSeconds(attempt * 5L))
            scheduler.oneShot[attempt - 1].command.run()
            new spock.util.concurrent.PollingConditions(timeout: 3).eventually {
                assert scheduler.oneShot.size() == attempt + 1
                assert inbox.recoverableEventPayloads()*.eventId == ['manual-retry']
                assert daemon.statusSnapshot().daily.state == 'FAILED'
                assert !daemon.statusSnapshot().daily.active
            }
        }
        if (failure == 'writer busy') daemon.@mutationLock.unlock()
        now.set(initial.plusSeconds(20))
        scheduler.oneShot[3].command.run()

        then: 'the same command eventually publishes once and is completed'
        new spock.util.concurrent.PollingConditions(timeout: 3).eventually {
            assert surface.delegate.proposals.size() == 1
            assert inbox.recoverableEventPayloads().empty
            assert daemon.statusSnapshot().daily.state == 'WAITING_FOR_FEEDBACK'
            assert !daemon.statusSnapshot().daily.active
            assert daemon.statusSnapshot().slackRecovery == [retainedRequests: 0, retryTimerScheduled: false]
        }

        cleanup:
        if (daemon?.@mutationLock?.isHeldByCurrentThread()) daemon.@mutationLock.unlock()
        daemon?.close()

        where:
        failure << ['writer busy', 'delivery']
    }

    def 'transient scheduled failure records bounded retry and later succeeds without stopping daemon'() {
        given:
        File state = Files.createTempDirectory('smartplanner-retry-').toFile()
        def now = new AtomicReference<>(initial)
        def scheduler = new ManualScheduler()
        def surface = new FlakySurface(remainingProposalFailures: 1)
        def parts = build(state, now, surface, null, null, null, scheduler)
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()

        when:
        scheduler.fixed[0].run()

        then:
        daemon.statusSnapshot().daily.state == 'RETRYABLE_FAILURE'
        daemon.statusSnapshot().daily.retryAttempt == 1
        daemon.statusSnapshot().daily.retryIn == 'PT5S'
        scheduler.oneShot*.delayMillis == [5000L]
        surface.connected

        when:
        now.set(initial.plusSeconds(5))
        scheduler.oneShot[0].command.run()

        then:
        surface.delegate.proposals.size() == 1
        daemon.statusSnapshot().daily.state == 'WAITING_FOR_FEEDBACK'
        surface.connected

        cleanup:
        daemon?.close()
    }

    def 'proposal retries grow to fifteen minutes with jitter for calendar and interval runs'() {
        given:
        File state = Files.createTempDirectory('proposal-backoff-').toFile()
        def now = new AtomicReference<>(Instant.parse('2027-03-07T10:00:00Z'))
        def scheduler = new ManualScheduler()
        def surface = new FlakySurface(remainingProposalFailures: 100)
        Map overrides = calendar ? [daemon: weeklyDaemon()] : [:]
        def parts = build(state, now, surface, null, null, null, scheduler, null, overrides)
        SmartPlannerDaemon daemon = parts[0]
        String name = calendar ? 'eight-day' : 'daily'
        daemon.start()
        List<Long> delays = []
        List<Long> ceilings = [5000L, 10000L, 20000L, 40000L, 80000L, 160000L,
                               320000L, 640000L, 900000L, 900000L, 900000L]

        when:
        ceilings.eachWithIndex { long ceiling, int index ->
            if (calendar) calendarCycle(daemon, scheduler)
            else if (index == 0) scheduler.fixed[0].run()
            else scheduler.oneShot.last().command.run()
            Map status = daemon.statusSnapshot()[name]
            Instant retryAt = Instant.parse((calendar ? status.retryAt : status.nextRunAt).toString())
            long delay = java.time.Duration.between(now.get(), retryAt).toMillis()
            assert delay >= Math.max(5000L, ceiling.intdiv(2) as long)
            assert delay <= ceiling
            delays << delay
            now.set(retryAt)
        }

        then:
        parts[5].daemon.retryMaxDelay == java.time.Duration.ofMinutes(1)
        parts[5].daemon.proposalRetryMaxDelay == java.time.Duration.ofMinutes(15)
        // All three independent capped draws being exactly the ceiling is vanishingly unlikely.
        delays[-3..-1].any { it < 900000L }

        cleanup:
        daemon?.close()

        where:
        calendar << [false, true]
    }

    def 'startup probe fails before messaging readiness and scheduled fatal auth terminates nonzero path'() {
        given: 'a required provider that fails the startup read probe'
        File startupState = Files.createTempDirectory('smartplanner-startup-fatal-').toFile()
        def now = new AtomicReference<>(initial)
        def startupSurface = new InMemoryMessagingSurface()
        def startupScheduler = new ManualScheduler()
        TodoistReadGateway denied = Stub() {
            fetchTasks() >> { throw new TodoistRestGateway.TodoistGatewayException('HTTP_STATUS', 'Todoist startup failed with HTTP 401') }
        }
        def startupParts = build(startupState, now, startupSurface, null, denied, null, startupScheduler)

        when:
        startupParts[0].start()

        then:
        def startupFailure = thrown(TodoistRestGateway.TodoistGatewayException)
        startupFailure.message.contains('HTTP 401')
        !startupSurface.connected
        startupScheduler.isShutdown()
        startupScheduler.fixed.empty

        when: 'authentication is lost after readiness'
        File runtimeState = Files.createTempDirectory('smartplanner-runtime-fatal-').toFile()
        def runtimeScheduler = new ManualScheduler()
        def runtimeSurface = new FlakySurface(remainingProposalFailures: 1,
            proposalFailure: new TodoistRestGateway.TodoistGatewayException('HTTP_STATUS', 'Todoist runtime failed with HTTP 403'))
        SmartPlannerDaemon runtime = build(runtimeState, now, runtimeSurface, null, null, null, runtimeScheduler)[0]
        runtime.start()
        runtimeScheduler.fixed[0].run()
        runtime.awaitTermination()

        then:
        def fatal = thrown(IllegalStateException)
        fatal.message.contains('fatal required-provider authentication failure')
        runtime.statusSnapshot().daily.state == 'FATAL_REQUIRED_PROVIDER_AUTH'
        runtimeScheduler.isShutdown()
        !runtimeSurface.connected

        cleanup:
        try { startupParts[0]?.close() } catch (Exception ignored) {}
        try { runtime?.close() } catch (Exception ignored) {}
    }

    def 'graceful close stops scheduling and messaging without corrupting persisted conversation state'() {
        given:
        File state = Files.createTempDirectory('smartplanner-shutdown-').toFile()
        def now = new AtomicReference<>(initial)
        def scheduler = new ManualScheduler()
        def surface = new InMemoryMessagingSurface()
        SmartPlannerDaemon daemon = build(state, now, surface, null, null, null, scheduler)[0]
        daemon.start()
        def proposal = daemon.runNow('daily')

        when:
        daemon.close()
        daemon.close()

        then:
        scheduler.isShutdown()
        !surface.connected
        new ConversationStore(daemon.@config.deliveriesDir.resolve('conversations'))
            .find('C123', proposal.threadTs).planId == proposal.planId
    }

    def 'interrupted event claims are reclaimable after restart and completed events remain deduplicated'() {
        given:
        Path directory = Files.createTempDirectory('smartplanner-event-claims-')
        def firstProcess = new ConversationStore(directory, null, 'process-1')
        def restartedProcess = new ConversationStore(directory, null, 'process-2')
        Map payload = [eventId: 'Ev-restart', type: 'command', actorId: 'U1', channelId: 'C123',
            messageTs: '1.1', threadTs: null, text: 'status', bot: false]

        expect: 'the first process owns an in-flight claim and suppresses concurrent duplicates'
        firstProcess.claimEvent('Ev-restart', 'C123', '1.1', initial, payload)
        !firstProcess.claimEvent('Ev-restart', 'C123', '1.1', initial)
        restartedProcess.recoverableEventPayloads() == [payload]

        when: 'the daemon restarts before the event action completes'
        boolean reclaimed = restartedProcess.claimEvent('Ev-restart', 'C123', '1.1', initial.plusSeconds(1))
        restartedProcess.completeEvent('Ev-restart', initial.plusSeconds(2))

        then: 'the interrupted event is retried once and its completed result becomes terminal'
        reclaimed
        !new ConversationStore(directory, null, 'process-3')
            .claimEvent('Ev-restart', 'C123', '1.1', initial.plusSeconds(3))
    }

    def 'failed revised-conversation persistence leaves the old plan blocked from approval (AI: #aiMode)'() {
        given:
        File state = Files.createTempDirectory('smartplanner-revision-barrier-').toFile()
        def now = new AtomicReference<>(initial)
        Path conversationDir = state.toPath().resolve('deliveries/conversations')
        def failingStore = new ConversationStore(conversationDir, { Map root ->
            boolean finalRevision = (root.conversations instanceof Map) &&
                root.conversations.values().any { it instanceof Map && it.iteration == 2 && it.status == 'ACTIVE' }
            if (finalRevision) throw new IOException('injected final conversation persistence failure')
        }, 'daemon-process')
        def provider = aiMode ? validatedOverrides(now) : null
        def parts = build(state, now, new InMemoryMessagingSurface(), provider, null, null, null, failingStore)
        SmartPlannerDaemon daemon = parts[0]
        InMemoryMessagingSurface surface = parts[4]
        daemon.start()
        def original = daemon.runNow('daily')
        if (aiMode) surface.emit(new MessagingEvent(eventId: 'suggest-barrier', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '10.1', threadTs: original.threadTs, text: 'adjust estimate'))

        when: 'the revised Slack message succeeds but the new identity cannot be persisted'
        Throwable failure = null
        try {
            surface.emit(new MessagingEvent(eventId: 'Ev-revision-fail', type: 'thread_reply', actorId: 'U1',
                channelId: 'C123', messageTs: '10.2', threadTs: original.threadTs, text: 'try again'))
        } catch (Throwable t) { failure = t }
        def blocked = new ConversationStore(conversationDir).find('C123', original.threadTs)
        surface.emit(new MessagingEvent(eventId: 'Ev-approve-blocked', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '10.3', threadTs: original.threadTs, text: 'yes'))

        then:
        failure != null
        surface.replies.any { it.text.contains('Revised proposal') }
        surface.replies.any { it.text.contains('Feedback failed safely') }
        blocked.status == 'PUBLISHING_REVISION'
        parts[2].dueUpdates.empty
        parts[3].upserts.empty

        when: 'restart must not blindly republish an uncertain revision'
        daemon.close()
        def restarted = build(state, now, new InMemoryMessagingSurface(), provider)
        daemon = restarted[0]
        daemon.start()

        then:
        restarted[4].replies.empty
        restarted[1].planStore.listPlanIds().size() == 2
        new ConversationStore(conversationDir).find('C123', original.threadTs).status == 'PUBLISHING_REVISION'

        when: 'a fresh planning run recovers without approving the old proposal'
        // The restarted in-memory surface resets its synthetic timestamp sequence.
        restarted[4].reply('C123', original.threadTs, 'fixture', 'fixture-sequence')
        def fresh = daemon.runNow('daily')

        then:
        fresh.status == 'ACTIVE'
        fresh.threadTs != original.threadTs
        new ConversationStore(conversationDir).find('C123', original.threadTs).status == 'SUPERSEDED'
        restarted[2].dueUpdates.empty
        restarted[3].upserts.empty

        cleanup:
        daemon?.close()

        where:
        aiMode << [false, true]
    }

    def 'informational commands answer while an admitted work callback is held'() {
        given:
        def release = new CountDownLatch(1)
        def entered = new CountDownLatch(1)
        def answered = new CountDownLatch(3)
        def infoEntered = new CountDownLatch(1)
        def releaseInfo = new CountDownLatch(1)
        def work = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(1), new ThreadPoolExecutor.AbortPolicy())
        def info = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(4), new ThreadPoolExecutor.AbortPolicy())
        def surface = new SlackSocketModeMessagingSurface([channel: 'C123', eventQueueCapacity: 1,
            maxEventTextChars: 4000], null, null, work, null, null, info)
        List<String> handled = Collections.synchronizedList([])
        surface.@handler = { MessagingEvent event ->
            if (event.eventId == 'work-held') {
                entered.countDown()
                assert release.await(5, TimeUnit.SECONDS)
                handled << event.eventId
            } else if (event.eventId == 'info-held') {
                infoEntered.countDown()
                assert releaseInfo.await(5, TimeUnit.SECONDS)
            } else {
                handled << event.eventId
                answered.countDown()
            }
        } as java.util.function.Consumer<MessagingEvent>
        surface.@connected = true

        when: 'work occupies its lane and informational commands are admitted'
        assert surface.enqueue(new MessagingEvent(eventId: 'work-held', type: 'thread_reply', text: 'approve'))
        assert entered.await(2, TimeUnit.SECONDS)
        assert surface.enqueue(new MessagingEvent(eventId: 'work-queued', type: 'thread_reply', text: 'approve'))
        assert !surface.enqueue(new MessagingEvent(eventId: 'work-refused', type: 'thread_reply', text: 'approve'))
        assert surface.enqueue(new MessagingEvent(eventId: 'info-status', type: 'command', text: '  STATUS  '))
        assert surface.enqueue(new MessagingEvent(eventId: 'info-help', type: 'app_mention', text: 'help extra'))
        assert surface.enqueue(new MessagingEvent(eventId: 'info-empty', type: 'command', text: '   '))

        then: 'informational handlers finish while the work handler is still held'
        assert answered.await(2, TimeUnit.SECONDS)
        handled.containsAll(['info-status', 'info-help', 'info-empty'])
        !handled.contains('work-held')
        !SlackSocketModeMessagingSurface.informationalCommand(
            new MessagingEvent(eventId: 'lookalike', type: 'thread_reply', text: 'status'))

        when: 'both lanes are saturated independently and admission is then stopped'
        assert surface.enqueue(new MessagingEvent(eventId: 'info-held', type: 'command', text: 'status'))
        assert infoEntered.await(2, TimeUnit.SECONDS)
        (1..4).each { n ->
            assert surface.enqueue(new MessagingEvent(eventId: "info-queued-${n}", type: 'command', text: 'status'))
        }
        boolean fullInfo = surface.enqueue(new MessagingEvent(eventId: 'info-refused', type: 'command', text: 'help'))
        surface.stopAdmission()
        releaseInfo.countDown()
        release.countDown()

        then:
        !fullInfo
        !surface.enqueue(new MessagingEvent(eventId: 'closed-work', type: 'thread_reply', text: 'approve'))
        !surface.enqueue(new MessagingEvent(eventId: 'closed-info', type: 'command', text: 'help'))

        cleanup:
        release.countDown()
        releaseInfo.countDown()
        surface?.close()
        info?.shutdownNow()
    }

    private static final class AdmittingSurface implements MessagingSurface {
        final InMemoryMessagingSurface delegate = new InMemoryMessagingSurface()
        final SlackSocketModeMessagingSurface socket
        final List<Map> posts = Collections.synchronizedList([])
        final CountDownLatch approvalEntered
        private volatile java.util.function.Consumer<MessagingEvent> handler
        AdmittingSurface(SlackSocketModeMessagingSurface socket, CountDownLatch approvalEntered) {
            this.socket = socket
            this.approvalEntered = approvalEntered
        }
        @Override void start(java.util.function.Consumer<MessagingEvent> handler) {
            this.handler = handler
            delegate.start(handler)
            socket.@handler = { MessagingEvent event ->
                if (event.eventId == 'waiting-approval') approvalEntered.countDown()
                handler.accept(event)
            }
            socket.@connected = true
        }
        @Override PublishedMessage publishProposal(Message message) { delegate.publishProposal(message) }
        @Override PublishedMessage publishScheduledProposal(Message message) { delegate.publishScheduledProposal(message) }
        @Override PublishedMessage reply(String channelId, String threadTs, String text, String idempotencyKey) {
            posts << [channelId: channelId, threadTs: threadTs, text: text, key: idempotencyKey]
            delegate.reply(channelId, threadTs, text, idempotencyKey)
        }
        @Override void setWorkingStatus(String channel, String thread, String status, List<String> loading) {
            delegate.setWorkingStatus(channel, thread, status, loading)
        }
        @Override void clearWorkingStatus(String channel, String thread) { delegate.clearWorkingStatus(channel, thread) }
        @Override boolean isConnected() { true }
        @Override void close() { delegate.close(); socket.close() }
        void admit(MessagingEvent event) { assert socket.enqueue(event) }
        List getReplies() { delegate.replies }
        List getProposals() { delegate.proposals }
    }

    def 'rejected recovery admission preserves order and durability (close: #closing)'() {
        given:
        File state = Files.createTempDirectory('smartplanner-recovery-full-').toFile()
        def now = new AtomicReference<>(initial)
        def scheduler = new ManualScheduler()
        def release = new CountDownLatch(1)
        def entered = new CountDownLatch(1)
        def recoveryEntered = new CountDownLatch(1)
        def resumeRecovery = new CountDownLatch(1)
        List<Map> posts = Collections.synchronizedList([])
        List<String> recovered = new java.util.concurrent.CopyOnWriteArrayList<>()
        def work = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(1), new ThreadPoolExecutor.AbortPolicy())
        def info = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(2), new ThreadPoolExecutor.AbortPolicy())
        def socket = new SlackSocketModeMessagingSurface([channel: 'C123', eventQueueCapacity: 1, appName: 'SmartPlanner'],
            null, { method, payload, token ->
                posts << [method: method, text: payload.text, key: payload.idempotency_key ?: payload.thread_ts]
                [ok: true, channel: 'C123', ts: "9.${posts.size()}", thread_ts: payload.thread_ts]
            }, work, null, { true }, info)
        socket.@connected = true
        socket.@outbound = new SlackMessagingGateway(mode: 'chat_api', destination: 'C123', botTokenOverride: 'fixture',
            transport: { SlackMessagingGateway.HttpCall call ->
                Map body = new JsonSlurper().parseText(call.body) as Map
                posts << body
                new SlackMessagingGateway.HttpResult(200, JsonOutput.toJson([ok: true, channel: 'C123', ts: "9.${posts.size()}"]))
            })
        def parts = build(state, now, socket, null, null, null, scheduler)
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        assert daemon.workLane().is(work)
        socket.@handler = { MessagingEvent event ->
            if (event.eventId == 'held') {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            } else {
                if (event.eventId.startsWith('retained-')) {
                    recovered << event.eventId
                    recoveryEntered.countDown()
                    assert resumeRecovery.await(5, TimeUnit.SECONDS)
                }
                daemon.handleEvent(event)
            }
        }

        when: 'the selected work executor is full and a retained help command cannot enter'
        assert socket.enqueue(new MessagingEvent(eventId: 'held', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', text: 'approve'))
        assert entered.await(2, TimeUnit.SECONDS)
        new spock.util.concurrent.PollingConditions(timeout: 2).eventually { assert work.activeCount == 1 }
        assert socket.enqueue(new MessagingEvent(eventId: 'queued', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', text: 'approve'))
        assert daemon.@conversations.claimEvent('former-channel', 'COLD', '8.9', now.get(),
            [eventId: 'former-channel', type: 'command', actorId: 'U1', channelId: 'COLD', messageTs: '8.9', text: 'help'])
        daemon.@conversations.releaseEvent('former-channel')
        // An earlier failed callback must not consume the only recovery slot until its timer fires.
        assert daemon.@conversations.claimEvent('deferred-first', 'C123', '9.0', now.get(),
            [eventId: 'deferred-first', type: 'command', actorId: 'U1', channelId: 'C123', messageTs: '9.0', text: 'status'])
        daemon.@conversations.releaseEvent('deferred-first', 0L)
        [1, 2].each { number ->
            String id = "retained-help-${number}"
            String ts = "9.${number}"
            assert daemon.@conversations.claimEvent(id, 'C123', ts, now.get(),
                [eventId: id, type: 'command', actorId: 'U1', channelId: 'C123', messageTs: ts, text: 'help', bot: false])
            daemon.@conversations.releaseEvent(id)
        }
        daemon.signalRecoveryDrain()

        then: 'rejection leaves the authorized command durable'
        daemon.@conversations.recoverableEventPayloads()*.eventId == ['former-channel', 'deferred-first', 'retained-help-1', 'retained-help-2']
        !posts.any { it.body?.contains('Commands:') || it.text?.contains('Commands:') }

        when: 'capacity returns, without running the retry timer or another publication'
        if (closing) socket.stopAdmission()
        release.countDown()
        if (closing) daemon.close()
        else {
            assert recoveryEntered.await(2, TimeUnit.SECONDS)
            assert socket.enqueue(new MessagingEvent(eventId: 'retained-help-1', type: 'command', actorId: 'U1',
                channelId: 'C123', messageTs: '9.1', text: 'help'))
            resumeRecovery.countDown()
            new spock.util.concurrent.PollingConditions(timeout: 3).eventually {
                assert posts.count { (it.body ?: it.text ?: '').contains('Commands:') } == 2
                assert daemon.@conversations.recoverableEventPayloads()*.eventId == ['former-channel', 'deferred-first']
            }
        }

        then:
        recovered == (closing ? [] : ['retained-help-1', 'retained-help-2'])
        !closing || daemon.@conversations.recoverableEventPayloads()*.eventId ==
            ['former-channel', 'deferred-first', 'retained-help-1', 'retained-help-2']

        cleanup:
        release?.countDown()
        resumeRecovery?.countDown()
        daemon?.close()
        info?.shutdownNow()

        where:
        closing << [false, true]
    }

    def 'routed #entry refuses before writer release (owner: #lock, validation: #validate)'() {
        given:
        File state = Files.createTempDirectory('smartplanner-admit-').toFile()
        def now = new AtomicReference<>(initial)
        def gathering = new CountDownLatch(1)
        def gatherRelease = new CountDownLatch(1)
        def reads = new java.util.concurrent.atomic.AtomicInteger()
        def holdGather = new java.util.concurrent.atomic.AtomicBoolean(false)
        InMemoryCalendarGateway calendar = new InMemoryCalendarGateway('Planned') {
            @Override List<CalendarEvent> fetchEvents(Instant start, Instant end) {
                if (reads.incrementAndGet() == 1 && holdGather.get()) {
                    gathering.countDown()
                    assert gatherRelease.await(5, TimeUnit.SECONDS)
                }
                super.fetchEvents(start, end)
            }
        }
        def admissionClock = new ManualScheduler()
        def parts = build(state, now, new InMemoryMessagingSurface(), null, null, null, admissionClock, null,
            [output_calendar: null, routing: [mode: 'legacy_rules', labelsToInclude: ['schedule'],
                rules: [[rule: 'schedule', calendarName: 'Planned']]], daemon: [enabled: true, startup_connectivity_check: false,
                    planning_runs: [[name: 'daily', horizon: 'P1D', interval: 'PT10M', run_on_startup: false]]],
                integration: [caldav: [calendars: [[name: 'Planned', url: 'https://calendar.example.test/planned',
                    auth: [type: 'none'], managed_destination: true]]]]], calendar)
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        boolean revision = entry == 'revision'
        boolean scheduled = entry == 'scheduled'
        boolean stallDiagnostics = !revision && !scheduled && !validate && lock == 'daemon'
        def sinkEntered = new CountDownLatch(1)
        def releaseSink = new CountDownLatch(1)
        def diagnostics = stallDiagnostics ? new todoistcaldavsync.planner.observability.RunDiagnostics(timer: false,
            sink: ({ Map event ->
                if (event.event == 'run_start' && event.kind == 'proposal') {
                    sinkEntered.countDown()
                    releaseSink.await(5, TimeUnit.SECONDS)
                }
            } as java.util.function.Consumer<Map>)) : null
        def predecessor = revision ? daemon.runNow('daily') : null
        int alreadyPublished = revision ? 1 : 0
        reads.set(0)
        holdGather.set(validate)
        Closure request = { String id ->
            if (scheduled) {
                if (id == 'revision-busy') {
                    admissionClock.fixed.first().run()
                    return daemon.statusSnapshot().daily.error
                }
                admissionClock.oneShot.first().command.run()
                assert parts[4].proposals.size() == 1
                return daemon.@conversations.list().first()
            }
            if (revision) {
                parts[4].emit(new MessagingEvent(eventId: id, type: 'command', actorId: 'U1',
                    channelId: 'C123', messageTs: id == 'revision-busy' ? '9.1' : '9.2', text: 'replan daily'))
                return parts[4].replies.last().text.toString()
            }
            try { return daemon.runNow('daily') }
            catch (IllegalStateException failure) { return failure.message }
        }
        def release = new CountDownLatch(1)
        def entered = new CountDownLatch(1)
        def proposal = new java.util.concurrent.FutureTask({
            if (diagnostics == null) return request.call('revision-busy')
            def scope = diagnostics.open(kind: 'unscoped')
            try { request.call('revision-busy') } finally { scope.finishWork(false) }
        } as java.util.concurrent.Callable)
        Thread planner = new Thread(proposal)
        if (validate) {
            planner.start()
            assert gathering.await(2, TimeUnit.SECONDS)
        }
        def other = new todoistcaldavsync.planner.state.ApplicationStateStore(parts[5].applicationsDir)

        when:
        Thread holder = Thread.start {
            Closure hold = {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            if (lock == 'daemon') {
                daemon.@mutationLock.lock()
                try { hold.call() } finally { daemon.@mutationLock.unlock() }
            } else other.withMutationLock(hold)
        }
        assert entered.await(2, TimeUnit.SECONDS)
        if (validate) gatherRelease.countDown()
        else planner.start()
        if (stallDiagnostics) assert sinkEntered.await(2, TimeUnit.SECONDS)
        def refusal = proposal.get(2, TimeUnit.SECONDS)

        then:
        refusal.contains('writer is busy')
        holder.alive
        !stallDiagnostics || releaseSink.count == 1
        reads.get() == (validate ? 1 : 0)
        parts[4].proposals.size() == alreadyPublished
        !parts[4].replies.any { it.idempotencyKey?.startsWith('replan:') }
        !revision || daemon.@conversations.find('C123', predecessor.threadTs).toMap() == predecessor.toMap()
        !scheduled || admissionClock.oneShot*.delayMillis == [5000L]

        when: 'regular ticks while backed off do not start another attempt'
        if (scheduled) 3.times { admissionClock.fixed.first().run() }

        then:
        !scheduled || admissionClock.oneShot*.delayMillis == [5000L]
        reads.get() == (validate ? 1 : 0)

        when:
        release.countDown()
        holder.join(1000)
        def retried = request.call('revision-retry')

        then:
        revision ? retried.contains('Replanned') : retried.status == 'ACTIVE'
        parts[4].proposals.size() == 1
        parts[4].replies.count { it.idempotencyKey?.startsWith('replan:') } == (revision ? 1 : 0)
        !revision || daemon.@conversations.find('C123', predecessor.threadTs).iteration == 2

        cleanup:
        releaseSink?.countDown()
        diagnostics?.shutdown()
        gatherRelease?.countDown()
        release?.countDown()
        holder?.join(1000)
        planner?.join(1000)
        daemon?.close()

        where:
        [entry, lock, validate] << [['proposal', 'revision', 'scheduled'], ['daemon', 'application'], [false, true]].combinations()
    }

    def 'routed preparation recaptures a changed durable baseline only once (#changes changes)'() {
        given:
        File state = Files.createTempDirectory('smartplanner-capture-race-').toFile()
        def reads = new java.util.concurrent.atomic.AtomicInteger()
        def mutate = new AtomicReference<Closure>()
        InMemoryCalendarGateway calendar = new InMemoryCalendarGateway('Planned') {
            @Override List<CalendarEvent> fetchEvents(Instant start, Instant end) {
                mutate.get().call(reads.incrementAndGet())
                super.fetchEvents(start, end)
            }
        }
        def parts = build(state, new AtomicReference<>(initial), new InMemoryMessagingSurface(), null, null, null,
            new ManualScheduler(), null, [output_calendar: null,
                routing: [mode: 'legacy_rules', labelsToInclude: ['schedule'],
                    rules: [[rule: 'schedule', calendarName: 'Planned']]],
                daemon: [enabled: true, startup_connectivity_check: false,
                    planning_runs: [[name: 'daily', horizon: 'P1D', interval: 'PT10M', run_on_startup: false]]],
                integration: [caldav: [calendars: [[name: 'Planned', url: 'https://calendar.example.test/planned',
                    auth: [type: 'none'], managed_destination: true]]]]], calendar)
        SmartPlannerDaemon daemon = parts[0]
        def applications = new todoistcaldavsync.planner.state.ApplicationStateStore(parts[5].applicationsDir)
        def migration = new todoistcaldavsync.planner.migration.MigrationState(parts[5].applicationsDir)
        mutate.set { int read ->
            if (read <= changes) applications.withMutationLock {
                Map manifest = [candidates: []]
                migration.save([version: 1, stage: 'PLANNING_RELEASED', manifest: manifest,
                    manifestHash: migration.hash(manifest), deletions: [:], created: [:], generation: read])
            }
        }
        daemon.start()

        when:
        def result = null
        String refusal = null
        try { result = daemon.runNow('daily') }
        catch (IllegalStateException failure) { refusal = failure.message }

        then:
        reads.get() == 2
        refusal == (changes == 2 ? 'planning baseline changed; retry shortly' : null)
        result?.status == (changes == 2 ? null : 'ACTIVE')
        parts[4].proposals.size() == (changes == 2 ? 0 : 1)

        cleanup:
        daemon?.close()

        where:
        changes << [1, 2]
    }

    def 'daemon status and help reply while an admitted approval waits behind the writer'() {
        given:
        File state = Files.createTempDirectory('smartplanner-info-daemon-').toFile()
        def now = new AtomicReference<>(initial)
        def writerRelease = new CountDownLatch(1)
        def writerEntered = new CountDownLatch(1)
        def approvalEntered = new CountDownLatch(1)
        def work = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(2), new ThreadPoolExecutor.AbortPolicy())
        def info = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(4), new ThreadPoolExecutor.AbortPolicy())
        def socket = new SlackSocketModeMessagingSurface([channel: 'C123', appName: 'SmartPlanner',
            eventQueueCapacity: 4, maxEventTextChars: 4000], null, null, work, null, { true }, info)
        def surface = new AdmittingSurface(socket, approvalEntered)
        def parts = build(state, now, surface)
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def proposal = daemon.runNow('daily')
        Thread writer = Thread.start {
            daemon.@mutationLock.lock()
            try {
                writerEntered.countDown()
                assert writerRelease.await(5, TimeUnit.SECONDS)
            } finally {
                daemon.@mutationLock.unlock()
            }
        }
        assert writerEntered.await(2, TimeUnit.SECONDS)

        when: 'approval is admitted behind the writer and later status/help commands arrive'
        surface.admit(new MessagingEvent(eventId: 'waiting-approval', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', messageTs: '3000.1', threadTs: proposal.threadTs, text: 'approve'))
        assert approvalEntered.await(2, TimeUnit.SECONDS)
        def app = socket.createSlackApp()
        def headers = new com.slack.api.bolt.request.RequestHeaders([:])
        def slash = new com.slack.api.bolt.request.builtin.SlashCommandRequest(
            'command=%2Fsmartplanner&trigger_id=cmd-status&user_id=U1&channel_id=C123&text=status', headers)
        def mention = new com.slack.api.bolt.request.builtin.EventRequest(
            groovy.json.JsonOutput.toJson([type: 'event_callback', event_id: 'mention-help',
                event: [type: 'app_mention', user: 'U1', channel: 'C123', ts: '3000.2', text: '<@UBOT>   HELP  ']]), headers)
        long beforeAck = System.nanoTime()
        def statusAck = app.@slashCommandHandlers.values().first().apply(slash, slash.context)
        def helpAck = app.@eventHandlers['app_mention'].first().apply(
            com.slack.api.bolt.util.EventsApiPayloadParser.buildEventPayload(mention), mention.context)
        long ackMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - beforeAck)
        surface.admit(new MessagingEvent(eventId: 'cmd-empty', type: 'command', actorId: 'U1',
            channelId: 'C123', text: ''))

        then: 'SDK acknowledgement reports admission independently of substantive replies'
        statusAck.statusCode == 200
        statusAck.body.contains('accepted the request')
        helpAck.statusCode == 200
        ackMillis < 3000

        and: 'substantive status and help replies exist before either blocker is released'
        new spock.util.concurrent.PollingConditions(timeout: 2).eventually {
            assert surface.posts.any { it.key == 'command-status:cmd-status' && it.text.contains('Readiness:') && it.channelId == 'C123' }
            assert surface.posts.any { it.key == 'command-help:mention-help' && it.text.contains('Commands:') && it.channelId == 'C123' }
            assert surface.posts.any { it.key == 'command-help:cmd-empty' && it.text.contains('Commands:') }
        }
        writer.isAlive()
        !surface.posts.any { it.key?.startsWith('feedback-approve:') }
        parts[2].dueUpdates.empty
        parts[3].upserts.empty

        cleanup:
        writerRelease.countDown()
        writer.join(2000)
        daemon?.close()
    }

    def '#action result delivery holds neither the daemon writer nor its durable transition'() {
        given:
        File state = Files.createTempDirectory('smartplanner-held-result-').toFile()
        def entered = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        def revisionEntered = new CountDownLatch(1)
        def releaseRevision = new CountDownLatch(1)
        def delegate = new InMemoryMessagingSurface()
        MessagingSurface surface = [start: { handler -> delegate.start(handler) },
            publishProposal: { Message message -> delegate.publishProposal(message) },
            reply: { a, b, c, d ->
                if (d in ['feedback-approve:held-result', 'feedback-safe:held-result']) {
                    entered.countDown()
                    assert release.await(5, TimeUnit.SECONDS)
                }
                delegate.reply(a, b, c, d)
            }, setWorkingStatus: { a, b, c, d -> }, clearWorkingStatus: { a, b -> },
            isConnected: { true }, close: { delegate.close() }] as MessagingSurface
        def todoist = new InMemoryTodoistGateway([[id: 't1', content: 'Write report', labels: ['schedule'], priority: 2,
            duration: [amount: 30, unit: 'minute']]])
        TodoistReadGateway reader = { ->
            if (Thread.currentThread().name == 'fixture-revision') {
                revisionEntered.countDown()
                assert releaseRevision.await(5, TimeUnit.SECONDS)
            }
            todoist.fetchTasks()
        } as TodoistReadGateway
        def parts = build(state, new AtomicReference<>(initial), surface, null, reader, todoist, new ManualScheduler(), null,
            [mode: mode, integration: [feedback: [allowed_actors: ['U1'],
                rules: [[name: action, action: action, pattern: '^go$'],
                    [name: 'replan', action: 'replan', pattern: '^replan$']]]]])
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def proposal = daemon.runNow('daily')
        def revision = new java.util.concurrent.FutureTask({
            delegate.emit(new MessagingEvent(eventId: 'obsolete-revision', type: 'thread_reply', actorId: 'U1',
                channelId: 'C123', messageTs: '3000.4', threadTs: proposal.threadTs, text: 'replan'))
        } as java.util.concurrent.Callable)
        Thread revisionWorker = new Thread(revision, 'fixture-revision')
        revisionWorker.start()
        assert revisionEntered.await(2, TimeUnit.SECONDS)
        assert daemon.@conversations.find('C123', proposal.threadTs).status == 'ACTIVE'
        def callback = new java.util.concurrent.FutureTask({
            delegate.emit(new MessagingEvent(eventId: 'held-result', type: 'thread_reply', actorId: 'U1',
                channelId: 'C123', messageTs: '3000.5', threadTs: proposal.threadTs, text: 'go'))
        } as java.util.concurrent.Callable)
        Thread worker = Thread.start { callback.run() }
        assert entered.await(2, TimeUnit.SECONDS)

        when: 'sync enters the same daemon writer while Slack still holds the result'
        def sync = new java.util.concurrent.FutureTask({
            try { daemon.syncNow() }
            catch (IllegalStateException disabled) { return disabled.message }
        } as java.util.concurrent.Callable)
        Thread.start { sync.run() }
        def syncResult = sync.get(2, TimeUnit.SECONDS)

        then:
        syncResult == 'planner.sync.enabled must be true for planner-sync'
        !callback.done
        delegate.replies.empty
        daemon.@conversations.find('C123', proposal.threadTs).status == persisted

        when: 'the obsolete revision finishes preparation while the result is still held'
        releaseRevision.countDown()
        Throwable refused = null
        try { revision.get(2, TimeUnit.SECONDS) }
        catch (java.util.concurrent.ExecutionException failure) { refused = failure.cause }

        then:
        refused.message.contains('predecessor changed before publication')
        !callback.done
        !delegate.replies.any { it.idempotencyKey?.startsWith('replan:') }
        daemon.@conversations.find('C123', proposal.threadTs).status == persisted

        cleanup:
        release?.countDown()
        releaseRevision?.countDown()
        worker?.join(2000)
        revisionWorker?.join(2000)
        daemon?.close()

        where:
        action       | mode                 | persisted
        'approve'    | 'approval_required'  | 'APPLIED'
        'apply_safe' | 'apply_safe_changes'  | 'SAFE_CHANGES_APPLIED'
    }

    def 'bounded Slack callback admission rejects overload and connection status follows the live client'() {
        given:
        def release = new CountDownLatch(1)
        def entered = new CountDownLatch(1)
        def live = new java.util.concurrent.atomic.AtomicBoolean(true)
        def callbacks = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<Runnable>(1))
        def surface = new SlackSocketModeMessagingSurface([channel: 'C123', maxEventTextChars: 4000],
            null, null, callbacks, null, { live.get() })
        surface.@handler = { MessagingEvent ignored ->
            entered.countDown()
            release.await()
        } as java.util.function.Consumer<MessagingEvent>
        surface.@connected = true

        expect: 'one active callback and one queued callback fill the bounded executor'
        surface.enqueue(new MessagingEvent(eventId: 'Ev-1', text: 'one'))
        entered.await(2, TimeUnit.SECONDS)
        surface.enqueue(new MessagingEvent(eventId: 'Ev-2', text: 'two'))
        !surface.enqueue(new MessagingEvent(eventId: 'Ev-3', text: 'three'))

        and: 'the connection probe initially observes readiness'
        surface.connected

        when: 'the live connection disconnects'
        live.set(false)

        then:
        !surface.connected

        when: 'the live connection reconnects'
        live.set(true)

        then:
        surface.connected

        cleanup:
        release.countDown()
        surface?.close()
    }

    def 'accepted Slack callback retries a released handler failure internally'() {
        given:
        def attempts = new java.util.concurrent.atomic.AtomicInteger()
        def recovered = new CountDownLatch(1)
        def callbacks = Executors.newSingleThreadExecutor()
        def surface = new SlackSocketModeMessagingSurface([channel: 'C123', maxEventTextChars: 4000],
            null, null, callbacks)
        surface.@handler = { MessagingEvent ignored ->
            if (attempts.incrementAndGet() == 1) throw new IOException('injected callback failure')
            recovered.countDown()
        } as java.util.function.Consumer<MessagingEvent>

        expect:
        surface.enqueue(new MessagingEvent(eventId: 'Ev-retry', text: 'status'))
        recovered.await(2, TimeUnit.SECONDS)
        attempts.get() == 2

        cleanup:
        surface?.close()
    }

    private static Map weeklyDaemon(String day = 'SUNDAY', String time = '05:00', String zone = 'America/New_York') {
        [enabled: true, startup_connectivity_check: false, shutdown_timeout: 'PT0.1S',
         retry: [initial_delay: 'PT5S', max_delay: 'PT1M', multiplier: 2],
         planning_runs: [[name: 'eight-day', horizon: 'P8D', calendar: [day_of_week: day, local_time: time, timezone: zone]],
                         [name: 'thirty-day', horizon: 'P30D', calendar: [day_of_week: day, local_time: time, timezone: zone]]]]
    }

    private static void calendarCycle(SmartPlannerDaemon daemon, ManualScheduler scheduler) {
        int before = scheduler.oneShot.size()
        daemon.evaluateCalendarRuns()
        new ArrayList(scheduler.oneShot.drop(before)).each { it.command.run() }
    }

    private static class HermeticSlackSurface implements MessagingSurface {
        final SlackSocketModeMessagingSurface delegate
        final SlackMessagingGateway gateway
        boolean crashAfterReceipt
        HermeticSlackSurface(Path directory, Closure transport) {
            delegate = new SlackSocketModeMessagingSurface([channel: 'C123'], null, null, null,
                new todoistcaldavsync.planner.state.DeliveryLedger(directory))
            gateway = new SlackMessagingGateway(mode: 'chat_api', destination: 'C123', botTokenOverride: 'fixture', transport: transport)
        }
        void start(java.util.function.Consumer<MessagingEvent> handler) {
            delegate.@connected = true
            delegate.@outbound = gateway
        }
        PublishedMessage publishProposal(Message message) { delegate.publishProposal(message) }
        PublishedMessage publishScheduledProposal(Message message) {
            PublishedMessage receipt = delegate.publishScheduledProposal(message)
            if (crashAfterReceipt) throw new IOException('crash after durable provider receipt, before journal receipt')
            receipt
        }
        PublishedMessage reply(String channel, String thread, String text, String key) { delegate.reply(channel, thread, text, key) }
        void setWorkingStatus(String channel, String thread, String status, List<String> loading) { }
        void clearWorkingStatus(String channel, String thread) { }
        boolean isConnected() { delegate.isConnected() }
        void close() { delegate.close() }
    }

    def 'a long proposal is delivered page by page and a retry resumes after the last delivered page'() {
        given: 'a proposal of three Slack messages whose first reply is refused once'
        File state = Files.createTempDirectory('paged-proposal-').toFile()
        List<Map> posts = []
        boolean refuseReply = true
        Closure transport = { SlackMessagingGateway.HttpCall call ->
            Map payload = new JsonSlurper().parseText(call.body) as Map
            if (payload.thread_ts && refuseReply) {
                refuseReply = false
                return new SlackMessagingGateway.HttpResult(500, 'unavailable')
            }
            posts << payload
            new SlackMessagingGateway.HttpResult(200, JsonOutput.toJson([ok: true, channel: 'C123', ts: "5000.${posts.size()}"]))
        }
        def ledger = new todoistcaldavsync.planner.state.DeliveryLedger(state.toPath().resolve('deliveries'))
        def surface = new SlackSocketModeMessagingSurface([channel: 'C123'], null, null, null, ledger)
        // The clock stands still within one attempt: page receipts must stay distinct without help from time.
        def attemptAt = new AtomicReference<>(initial)
        surface.@outbound = new SlackMessagingGateway(mode: 'chat_api', destination: 'C123',
            botTokenOverride: 'fixture', transport: transport, clock: { attemptAt.get() })
        surface.@connected = true
        String body = (1..12).collect { int p -> (1..10).collect { "paragraph ${p} line ${it} " + ('x' * 40) }.join('\n') }.join('\n\n')
        Message proposal = Message.builder().kind('proposal').subject('Proposal prop1').body(body)
            .destination('C123').planId('p1').planVersion(1).planHash('a' * 64).proposalId('prop1')
            .idempotencyKey(key).createdAt(initial).build()
        Closure<PublishedMessage> publish = {
            scheduled ? surface.publishScheduledProposal(proposal) : surface.publishProposal(proposal)
        }

        when:
        def interrupted = publish()

        then: 'the channel message went out, but the proposal is not delivered'
        !interrupted.delivered()
        posts.size() == 1
        ledger.findDelivered(key) == null
        ledger.findLatest(key).status == 'FAILED'
        ledger.findLatest(key).errorMessage.startsWith('page 2 of 3')

        when:
        attemptAt.set(initial.plusSeconds(5))
        def resumed = publish()

        then: 'the channel message is not posted again and the replies join its thread'
        resumed.delivered()
        resumed.messageTs == '5000.1'
        resumed.threadTs == '5000.1'
        posts.size() == 3
        !posts[0].containsKey('thread_ts')
        posts.drop(1)*.thread_ts == ['5000.1', '5000.1']
        posts*.text.join('\n\n').replace('\n\nThis proposal continues in the thread.', '') == body
        ledger.findDelivered(key).providerMessageId == '5000.1'

        when:
        def again = publish()

        then: 'a delivered proposal is never posted twice'
        again.delivered()
        again.threadTs == '5000.1'
        posts.size() == 3

        cleanup:
        surface?.close()

        where:
        scheduled | key
        false     | 'daemon:eight-day:prop-plan-20270307T100000Z-v1-aaaaaaaaaaaa'
        true      | 'calendar:eight-day:2027-03-07T05:00-05:00[America/New_York]'
    }

    def 'uncertain accepted Slack parent is retried exactly and only confirmed selected thread authorizes feedback'() {
        given:
        File state = Files.createTempDirectory('calendar-duplicate-').toFile()
        def now = new AtomicReference<>(Instant.parse('2027-03-07T10:00:00Z'))
        def scheduler = new ManualScheduler()
        Map config = weeklyDaemon()
        config.planning_runs = config.planning_runs.take(1)
        List<Map> accepted = []
        Closure transport = { SlackMessagingGateway.HttpCall call ->
            accepted << (new JsonSlurper().parseText(call.body) as Map)
            if (accepted.size() == 1) throw new IOException('accepted by provider, response lost')
            new SlackMessagingGateway.HttpResult(200, JsonOutput.toJson([ok: true, channel: 'C123', ts: "5000.${accepted.size()}"]))
        }
        def surface = new HermeticSlackSurface(state.toPath().resolve('deliveries'), transport)
        def parts = build(state, now, surface, null, null, null, scheduler, null, [daemon: config])
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()

        when:
        calendarCycle(daemon, scheduler)
        daemon.close()
        scheduler = new ManualScheduler()
        surface = new HermeticSlackSurface(state.toPath().resolve('deliveries'), transport)
        parts = build(state, now, surface, null, null, null, scheduler, null, [daemon: config])
        daemon = parts[0]
        daemon.start()
        now.set(now.get().plusSeconds(5))
        calendarCycle(daemon, scheduler)
        calendarCycle(daemon, scheduler)
        def records = new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).list()

        then:
        accepted.size() == 2
        accepted[0] == accepted[1]
        records.size() == 1
        records[0].threadTs == '5000.2'
        daemon.statusSnapshot()['eight-day'].lastOccurrence.possibleDuplicate
        def ledger = new todoistcaldavsync.planner.state.DeliveryLedger(parts[5].deliveriesDir)
        ledger.listReceiptIds().collect { ledger.loadReceipt(it) }.any { it.metadata.retryAuthorization == 'calendar-at-least-once' && it.metadata.possibleDuplicate }

        when:
        daemon.handleEvent(new MessagingEvent(eventId: 'duplicate-approve', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', threadTs: '5000.1', messageTs: '6000.1', text: 'approve'))

        then:
        parts[3].upserts.empty && parts[2].dueUpdates.empty
        accepted.size() == 2

        when: 'the confirmed thread can acknowledge, but not implicitly apply'
        daemon.handleEvent(new MessagingEvent(eventId: 'selected-ack', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', threadTs: '5000.2', messageTs: '6000.2', text: 'ack'))

        then:
        new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).find('C123', '5000.2').status == 'ACKNOWLEDGED'
        parts[3].upserts.empty && parts[2].dueUpdates.empty

        cleanup:
        daemon?.close()
    }

    def 'durable delivery receipt recovers when return to the calendar journal was interrupted'() {
        given:
        File state = Files.createTempDirectory('calendar-durable-receipt-').toFile()
        def now = new AtomicReference<>(Instant.parse('2027-03-07T10:00:00Z'))
        def scheduler = new ManualScheduler()
        Map config = weeklyDaemon()
        config.planning_runs = config.planning_runs.take(1)
        int sends = 0
        Closure transport = { SlackMessagingGateway.HttpCall call ->
            sends++
            new SlackMessagingGateway.HttpResult(200, '{"ok":true,"channel":"C123","ts":"5000.1"}')
        }
        def surface = new HermeticSlackSurface(state.toPath().resolve('deliveries'), transport)
        surface.crashAfterReceipt = true
        def parts = build(state, now, surface, null, null, null, scheduler, null, [daemon: config])
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()

        when:
        calendarCycle(daemon, scheduler)

        then:
        sends == 1
        new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).list().empty

        when:
        daemon.close()
        scheduler = new ManualScheduler()
        surface = new HermeticSlackSurface(state.toPath().resolve('deliveries'), transport)
        parts = build(state, now, surface, null, null, null, scheduler, null, [daemon: config])
        daemon = parts[0]
        daemon.start() // receipt recovery is not delayed by the retry timestamp
        calendarCycle(daemon, scheduler)

        then:
        sends == 1
        new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).list()*.threadTs == ['5000.1']
        daemon.statusSnapshot()['eight-day'].lastOccurrence.outcome == 'PUBLISHED'

        cleanup:
        daemon?.close()
    }

    private static class RangeCalendar extends InMemoryCalendarGateway {
        List<Map> ranges = []
        RangeCalendar() { super('Planned') }
        @Override List<CalendarEvent> fetchEvents(Instant start, Instant end) {
            ranges << [start: start, end: end]
            super.fetchEvents(start, end)
        }
    }

    def 'calendar multiweek lifecycle keeps separate horizons catches newest and survives restart and DST'() {
        given:
        File state = Files.createTempDirectory('calendar-lifecycle-').toFile()
        def now = new AtomicReference<>(Instant.parse(first))
        def scheduler = new ManualScheduler()
        def surface = new InMemoryMessagingSurface()
        def calendar = new RangeCalendar()
        def parts = build(state, now, surface, null, null, null, scheduler, null, [daemon: weeklyDaemon()], calendar)
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()

        when:
        calendarCycle(daemon, scheduler)

        then:
        surface.proposals.size() == 2
        surface.proposals*.metadata*.planningRun == ['eight-day', 'thirty-day']
        calendar.ranges == [[start: now.get(), end: now.get().plusSeconds(192 * 3600)],
                            [start: now.get(), end: now.get().plusSeconds(720 * 3600)]]
        daemon.statusSnapshot()['eight-day'].nextCalendarRunAt == next
        new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).list()*.status == ['ACTIVE', 'ACTIVE']

        when: 'next week crosses DST, then the wall clock moves backwards'
        now.set(Instant.parse(next))
        calendarCycle(daemon, scheduler)
        now.set(Instant.parse(first))
        calendarCycle(daemon, scheduler)

        then:
        surface.proposals.size() == 4
        daemon.statusSnapshot()['eight-day'].nextCalendarRunAt == Instant.parse(next).plusSeconds(7 * 86400).toString()
        new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).list().count { it.status == 'ACTIVE' } == 2

        when: 'restart after three missed weeks admits only newest, not each missed Sunday'
        daemon.close()
        now.set(Instant.parse(later))
        scheduler = new ManualScheduler()
        parts = build(state, now, surface, null, null, null, scheduler, null, [daemon: weeklyDaemon()], calendar)
        daemon = parts[0]
        daemon.start()
        calendarCycle(daemon, scheduler)
        calendarCycle(daemon, scheduler)

        then:
        surface.proposals.size() == 6
        daemon.statusSnapshot()['eight-day'].skippedCount == 2
        daemon.statusSnapshot()['thirty-day'].skippedCount == 2
        daemon.statusSnapshot()['eight-day'].lastOccurrence.occurrence.label == latestLabel
        calendar.upserts.empty && calendar.deletes.empty
        parts[2].dueUpdates.empty && parts[2].deadlineUpdates.empty && parts[2].priorityUpdates.empty

        cleanup:
        daemon?.close()

        where:
        first                  | next                   | later                  | latestLabel
        '2027-03-07T10:37:00Z' | '2027-03-14T09:00:00Z' | '2027-04-05T12:00:00Z' | '2027-04-04T05:00'
        '2027-10-31T09:37:00Z' | '2027-11-07T10:00:00Z' | '2027-11-29T12:00:00Z' | '2027-11-28T05:00'
    }

    def 'manual plan and thread replan preserve configurable calendar cadence and refuse stale approval'() {
        given:
        File state = Files.createTempDirectory('calendar-manual-').toFile()
        def now = new AtomicReference<>(Instant.parse(start))
        def scheduler = new ManualScheduler()
        def surface = new InMemoryMessagingSurface()
        def parts = build(state, now, surface, null, null, null, scheduler, null,
            [daemon: weeklyDaemon(day, time, zone)])
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        calendarCycle(daemon, scheduler) // initial catch-up of the prior week

        when:
        def manual = daemon.runNow('eight-day')
        daemon.handleEvent(new MessagingEvent(eventId: 'manual-replan', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', threadTs: manual.threadTs, messageTs: '2000.1', text: 'try again'))

        then:
        daemon.statusSnapshot()['eight-day'].nextCalendarRunAt == due
        surface.replies.any { it.text?.contains('Revised proposal') }

        when:
        now.set(Instant.parse(due).minusSeconds(1))
        calendarCycle(daemon, scheduler)

        then:
        surface.proposals.size() == 3

        when:
        now.set(Instant.parse(due))
        calendarCycle(daemon, scheduler)
        daemon.handleEvent(new MessagingEvent(eventId: 'stale-approval', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', threadTs: manual.threadTs, messageTs: '2000.2', text: 'approve'))

        then:
        surface.proposals.size() == 5
        new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).find('C123', manual.threadTs).status == 'SUPERSEDED'
        parts[3].upserts.empty && parts[2].dueUpdates.empty

        cleanup:
        daemon?.close()

        where:
        day         | time    | zone               | start                  | due
        'WEDNESDAY' | '19:45' | 'Asia/Kathmandu'   | '2027-03-09T14:00:00Z' | '2027-03-10T14:00:00Z'
        'SUNDAY'    | '05:00' | 'America/New_York' | '2027-03-13T22:00:00Z' | '2027-03-14T09:00:00Z'
    }

    def 'restart retries exact prepared message with backoff while other run succeeds and manual publication waits'() {
        given:
        File state = Files.createTempDirectory('calendar-retry-').toFile()
        def now = new AtomicReference<>(Instant.parse('2027-03-07T10:00:00Z'))
        def scheduler = new ManualScheduler()
        def surface = new FlakySurface(remainingProposalFailures: 1)
        def parts = build(state, now, surface, null, null, null, scheduler, null, [daemon: weeklyDaemon()])
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()

        when:
        calendarCycle(daemon, scheduler)
        Map failed = daemon.statusSnapshot()['eight-day']
        Map root = new JsonSlurper().parse(parts[5].deliveriesDir.resolve('calendar-runs.json').toFile()) as Map
        Map prepared = root.revisions.values().find { it.config.name == 'eight-day' }.inFlight
        daemon.runNow('eight-day')

        then:
        failed.retryAt == '2027-03-07T10:00:05Z'
        failed.nextCalendarRunAt == '2027-03-14T09:00:00Z'
        surface.delegate.proposals.size() == 1
        surface.delegate.proposals[0].metadata.planningRun == 'thirty-day'

        when:
        daemon.close()
        scheduler = new ManualScheduler()
        parts = build(state, now, surface, null, null, null, scheduler, null, [daemon: weeklyDaemon()])
        daemon = parts[0]
        daemon.start()
        calendarCycle(daemon, scheduler)

        then:
        surface.delegate.proposals.size() == 1

        when:
        now.set(Instant.parse('2027-03-07T10:00:05Z'))
        daemon.runNow('eight-day') // retain one pending manual trigger behind retry
        daemon.handleEvent(new MessagingEvent(eventId: 'queued-command-replan', type: 'command', actorId: 'U1',
            channelId: 'C123', threadTs: 'command.1', messageTs: 'command.2', text: 'replan eight-day'))
        calendarCycle(daemon, scheduler)
        new spock.util.concurrent.PollingConditions(timeout: 3).eventually {
            assert surface.delegate.replies.any { it.idempotencyKey == 'command-replan:queued-command-replan' && it.text?.contains('Replanned') }
        }

        then:
        surface.delegate.proposals.size() == 2
        surface.delegate.proposals.last().toMap() == prepared.message
        surface.delegate.replies.any { it.idempotencyKey == 'command-replan:queued-command-replan' && it.text?.contains('Replanned') }
        scheduler.oneShot.last().delayMillis == 0L

        when:
        scheduler.oneShot.last().command.run()

        then:
        surface.delegate.proposals.size() == 3
        surface.delegate.proposals.last().planId != prepared.message.planId
        parts[3].upserts.empty && parts[2].dueUpdates.empty

        cleanup:
        daemon?.close()
    }

    def 'immediate receipt recovery completes the queued replan before coalesced manual publication'() {
        given:
        File state = Files.createTempDirectory('calendar-immediate-recovery-').toFile()
        def now = new AtomicReference<>(Instant.parse('2027-03-07T10:00:00Z'))
        def scheduler = new ManualScheduler()
        List<Map> calls = []
        Map faults = [proposalOnce: true]
        // Run recovered callbacks inline: receipt recovery cannot rely on winning a thread race.
        def surface = reviewSocket(state, calls, faults, new SteppedProposals())
        def parts = build(state, now, surface, null, null, null, scheduler, null, [daemon: weeklyDaemon()])
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        calendarCycle(daemon, scheduler)
        Map preparedPayload = calls.find { it.method == 'chat.postMessage' && !it.payload.thread_ts }.payload
        daemon.close()
        scheduler = new ManualScheduler()
        surface = reviewSocket(state, calls, faults, new SteppedProposals())
        parts = build(state, now, surface, null, null, null, scheduler, null, [daemon: weeklyDaemon()])
        daemon = parts[0]
        daemon.start()

        when: 'the exact retained publication retries with both a command and a manual run waiting'
        now.set(Instant.parse('2027-03-07T10:00:05Z'))
        daemon.runNow('eight-day')
        daemon.handleEvent(new MessagingEvent(eventId: 'immediate-command-replan', type: 'command', actorId: 'U1',
            channelId: 'C123', threadTs: 'command.1', messageTs: 'command.2', text: 'replan eight-day'))
        calendarCycle(daemon, scheduler)
        List<Map> parents = calls.findAll { it.method == 'chat.postMessage' && !it.payload.thread_ts }
        List<String> commandReplies = calls.findAll { it.method == 'chat.postMessage' && it.payload.thread_ts == 'command.1' }*.payload*.text
        int commandReceipt = calls.findIndexOf { it.method == 'chat.postMessage' && it.payload.text.contains('Replanned `eight-day`') }

        then:
        parents.size() == 3 // failed eight-day, successful thirty-day, exact eight-day retry
        parents.last().payload == preparedPayload
        commandReplies.any { it.contains('Replanned `eight-day`') }
        !calls.any { it.method == 'chat.postMessage' && it.payload.text.contains('Planning run is already active') }
        new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).recoverableEventPayloads().empty
        scheduler.oneShot.last().delayMillis == 0L

        when: 'the coalesced manual run is separately dispatched after the recovered command'
        scheduler.oneShot.last().command.run()
        parents = calls.findAll { it.method == 'chat.postMessage' && !it.payload.thread_ts }

        then:
        parents.size() == 4
        parents.last().payload.text != preparedPayload.text
        calls.indexOf(parents.last()) > commandReceipt
        calls.count { it.method == 'chat.postMessage' && it.payload.text.contains('Replanned `eight-day`') } == 1
        parts[3].upserts.empty && parts[2].dueUpdates.empty

        cleanup:
        daemon?.close()
    }

    def 'a replan racing another publisher remains deferred and wakes on guard release without a retry timer'() {
        given:
        File state = Files.createTempDirectory('calendar-replan-admission-').toFile()
        def now = new AtomicReference<>(initial)
        def surface = new FlakySurface()
        def parts = build(state, now, surface, null, null, null, new ManualScheduler())
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        daemon.runNow('daily')
        def entered = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        surface.beforeProposal = { Message ignored ->
            entered.countDown()
            assert release.await(5, TimeUnit.SECONDS)
        }
        Thread publisher = Thread.start { daemon.runNow('daily') }
        assert entered.await(3, TimeUnit.SECONDS)

        when: 'a replan arrives while publication holds the run guard'
        daemon.handleEvent(new MessagingEvent(eventId: 'publisher-race-replan', type: 'command', actorId: 'U1',
            channelId: 'C123', threadTs: 'command.1', messageTs: 'command.2', text: 'replan daily'))
        def store = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))

        then:
        store.recoverableEventPayloads()*.eventId == ['publisher-race-replan']
        !surface.delegate.replies.any { it.idempotencyKey == 'command-error:publisher-race-replan' }

        when: 'releasing the publisher wakes the retained command without advancing the fake scheduler'
        release.countDown()
        publisher.join(3000)

        then:
        new spock.util.concurrent.PollingConditions(timeout: 3).eventually {
            assert surface.delegate.replies.any { it.idempotencyKey == 'command-replan:publisher-race-replan' && it.text.contains('Replanned') }
            assert store.recoverableEventPayloads().empty
        }
        surface.delegate.proposals.size() == 2 // the recovered revision stays in the second parent's thread
        store.list().find { it.status == 'ACTIVE' }.iteration == 2
        parts[3].upserts.empty && parts[2].dueUpdates.empty

        cleanup:
        release?.countDown()
        publisher?.join(3000)
        daemon?.close()
    }

    def 'calendar receipt recovery completes supersession without another parent after conversation persistence fails'() {
        given:
        File state = Files.createTempDirectory('calendar-receipt-').toFile()
        def now = new AtomicReference<>(Instant.parse('2027-03-07T10:00:00Z'))
        def scheduler = new ManualScheduler()
        def surface = new InMemoryMessagingSurface()
        int writes = 0
        boolean fail = false
        Path journalPath = state.toPath().resolve('deliveries/calendar-runs.json')
        Path backupPath = journalPath.resolveSibling('calendar-runs.backup')
        def store = new ConversationStore(state.toPath().resolve('deliveries/conversations'), { Map root ->
            if (fail && ++writes == (failOnWrite == 3 ? 2 : failOnWrite)) {
                if (failOnWrite != 3) throw new IOException('injected conversation crash boundary')
                Files.move(journalPath, backupPath)
                Files.createDirectory(journalPath) // conversation saves, but occurrence completion cannot persist
            }
        })
        def parts = build(state, now, surface, null, null, null, scheduler, store, [daemon: weeklyDaemon()])
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        calendarCycle(daemon, scheduler)
        now.set(Instant.parse('2027-03-14T09:00:00Z'))
        fail = true

        when:
        try { calendarCycle(daemon, scheduler) } catch (IOException ignored) { }
        if (failOnWrite == 3) {
            Files.delete(journalPath)
            Files.move(backupPath, journalPath)
        }
        daemon.close()
        scheduler = new ManualScheduler()
        parts = build(state, now, surface, null, null, null, scheduler, null, [daemon: weeklyDaemon()])
        daemon = parts[0]
        daemon.start()
        calendarCycle(daemon, scheduler)

        then:
        surface.proposals.size() == 4
        def records = new ConversationStore(parts[5].deliveriesDir.resolve('conversations')).list()
        records.count { it.status == 'ACTIVE' } == 2
        records.findAll { it.status == 'ACTIVE' }*.planId.toSet() == surface.proposals.drop(2)*.planId.toSet()
        daemon.statusSnapshot()['eight-day'].lastOccurrence.outcome == 'PUBLISHED'

        cleanup:
        daemon?.close()

        where:
        failOnWrite << [1, 2, 3]
    }

    def 'long publication permits bounded clock reevaluation and retains only newest successors for both due runs'() {
        given:
        File state = Files.createTempDirectory('calendar-long-').toFile()
        def now = new AtomicReference<>(Instant.parse('2027-03-07T10:00:00Z'))
        def scheduler = new ManualScheduler()
        def entered = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        def delegate = new InMemoryMessagingSurface()
        MessagingSurface surface = [start: { handler -> delegate.start(handler) },
            publishProposal: { Message message ->
                if (message.metadata.planningRun == 'eight-day') {
                    entered.countDown()
                    assert release.await(10, TimeUnit.SECONDS)
                }
                delegate.publishProposal(message)
            }, reply: { a, b, c, d -> delegate.reply(a, b, c, d) },
            setWorkingStatus: { a, b, c, d -> }, clearWorkingStatus: { a, b -> },
            isConnected: { true }, close: { delegate.close() }] as MessagingSurface
        def parts = build(state, now, surface, null, null, null, scheduler, null, [daemon: weeklyDaemon()])
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        daemon.evaluateCalendarRuns()
        Thread worker = new Thread({ scheduler.oneShot[1].command.run() } as Runnable)
        worker.start()
        assert entered.await(5, TimeUnit.SECONDS)

        when: 'suspend-like clock jump is observed while publication is still active'
        now.set(Instant.parse('2027-03-29T12:00:00Z'))
        scheduler.oneShot[0].command.run()

        then:
        scheduler.oneShot.size() == 4 // initial check, two admitted workers, one bounded recheck
        scheduler.oneShot.last().delayMillis == 60_000L
        daemon.statusSnapshot()['eight-day'].occurrence.label == '2027-03-07T05:00'
        daemon.statusSnapshot()['thirty-day'].occurrence.label == '2027-03-07T05:00'
        daemon.statusSnapshot()['eight-day'].pendingOccurrence.label == '2027-03-28T05:00'
        daemon.statusSnapshot()['thirty-day'].pendingOccurrence.label == '2027-03-28T05:00'

        when:
        release.countDown()
        worker.join(5000)
        scheduler.oneShot[2].command.run()
        calendarCycle(daemon, scheduler)

        then:
        !worker.alive
        delegate.proposals.size() == 4
        daemon.statusSnapshot()['eight-day'].skippedCount == 2
        daemon.statusSnapshot()['thirty-day'].skippedCount == 2
        parts[2].dueUpdates.empty && parts[3].upserts.empty

        cleanup:
        release?.countDown()
        worker?.join(5000)
        daemon?.close()
    }

    def 'delayed calendar publication remains current for named replan and manual supersession'() {
        given:
        File state = Files.createTempDirectory('calendar-current-').toFile()
        def now = new AtomicReference<>(Instant.parse('2027-03-07T10:00:00Z'))
        def scheduler = new ManualScheduler()
        def delegate = new InMemoryMessagingSurface()
        MessagingSurface surface = [start: { handler -> delegate.start(handler) },
            publishProposal: { Message message ->
                now.set(now.get().plusSeconds(2))
                delegate.publishProposal(message)
            }, reply: { a, b, c, d -> delegate.reply(a, b, c, d) },
            setWorkingStatus: { a, b, c, d -> }, clearWorkingStatus: { a, b -> },
            isConnected: { true }, close: { delegate.close() }] as MessagingSurface
        def parts = build(state, now, surface, null, null, null, scheduler, null, [daemon: weeklyDaemon()])
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        daemon.runNow('eight-day')
        calendarCycle(daemon, scheduler)
        def store = new ConversationStore(parts[5].deliveriesDir.resolve('conversations'))
        def scheduled = store.list().find { it.runName == 'eight-day' && it.status == 'ACTIVE' }

        when:
        daemon.handleEvent(new MessagingEvent(eventId: 'delayed-replan', type: 'command', actorId: 'U1',
            channelId: 'C123', threadTs: 'command.1', messageTs: 'command.2', text: 'replan eight-day'))

        then:
        delegate.replies.any { it.text?.contains('Replanned `eight-day`') }
        store.find('C123', scheduled.threadTs).planId != scheduled.planId

        when:
        def manual = daemon.runNow('eight-day')
        daemon.handleEvent(new MessagingEvent(eventId: 'delayed-stale-approval', type: 'thread_reply', actorId: 'U1',
            channelId: 'C123', threadTs: scheduled.threadTs, messageTs: '2000.1', text: 'approve'))

        then:
        store.list().findAll { it.runName == 'eight-day' && it.status == 'ACTIVE' }*.threadTs == [manual.threadTs]
        store.find('C123', scheduled.threadTs).status == 'SUPERSEDED'
        parts[3].upserts.empty && parts[2].dueUpdates.empty

        cleanup:
        daemon?.close()
    }

    def 'startup failure retains ownership until an already entered callback finishes'() {
        given:
        File state = Files.createTempDirectory('calendar-startup-callback-').toFile()
        def now = new AtomicReference<>(initial)
        def entered = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        Thread callback
        MessagingSurface surface = [start: { handler ->
            callback = new Thread({ handler.accept(new MessagingEvent(eventId: 'startup-status', type: 'command',
                actorId: 'U1', channelId: 'C123', threadTs: 'command.1', messageTs: 'command.2', text: 'status')) } as Runnable)
            callback.start()
            assert entered.await(5, TimeUnit.SECONDS)
            throw new IllegalStateException('startup fails while a callback is sending')
        }, reply: { a, b, c, d ->
            entered.countDown()
            assert release.await(10, TimeUnit.SECONDS)
            new PublishedMessage(channelId: a, messageTs: '2000.1', threadTs: b)
        }, setWorkingStatus: { a, b, c, d -> }, clearWorkingStatus: { a, b -> }, close: { }] as MessagingSurface
        def parts = build(state, now, surface, null, null, null, new ManualScheduler(), null, [daemon: weeklyDaemon()])
        SmartPlannerDaemon daemon = parts[0]

        when:
        daemon.start()

        then:
        thrown(IllegalStateException)
        callback.alive

        when:
        new todoistcaldavsync.planner.state.CalendarRunJournal(parts[5].deliveriesDir)

        then:
        thrown(IllegalStateException)

        when:
        release.countDown()
        callback.join(5000)

        then:
        !callback.alive
        new spock.util.concurrent.PollingConditions(timeout: 5).eventually {
            def probe = new todoistcaldavsync.planner.state.CalendarRunJournal(parts[5].deliveriesDir)
            try { assert probe.snapshot().schemaVersion == 1 } finally { probe.close() }
        }

        cleanup:
        release?.countDown()
        callback?.join(5000)
        daemon?.close()
    }

    def 'close retains the journal until an entered #trigger proposal sender returns without activating it'() {
        given:
        File state = Files.createTempDirectory('proposal-close-owner-').toFile()
        def entered = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        def interrupted = new CountDownLatch(1)
        def surface = new FlakySurface(beforeProposal: { Message ignored ->
            entered.countDown()
            boolean returned
            try { returned = release.await(10, TimeUnit.SECONDS) }
            catch (InterruptedException stopping) {
                interrupted.countDown()
                returned = release.await(10, TimeUnit.SECONDS)
            }
            assert returned
        })
        boolean scheduled = trigger == 'scheduled'
        def scheduler = new ScheduledThreadPoolExecutor(1)
        def parts = build(state, new AtomicReference<>(initial), surface, null, null, null, scheduler)
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        def publication = new java.util.concurrent.FutureTask({ daemon.runNow('daily') } as java.util.concurrent.Callable)
        Thread sender = null
        if (scheduled) {
            def run = parts[5].planningRuns().find { it.name == 'daily' }
            scheduler.submit({ daemon.safeScheduledRun(run) } as Runnable).get(2, TimeUnit.SECONDS)
        } else sender = Thread.start { publication.run() }
        assert entered.await(2, TimeUnit.SECONDS)

        when:
        daemon.close()
        new todoistcaldavsync.planner.state.CalendarRunJournal(parts[5].deliveriesDir)

        then:
        thrown(IllegalStateException)
        scheduled ? interrupted.count == 0 : sender.alive

        when:
        release.countDown()

        then:
        if (!scheduled) {
            try {
                publication.get(2, TimeUnit.SECONDS)
                assert false: 'late publication should fail'
            } catch (java.util.concurrent.ExecutionException failure) {
                assert failure.cause.message.contains('daemon shut down')
            }
        }
        new spock.util.concurrent.PollingConditions(timeout: 2).eventually {
            def owner = new todoistcaldavsync.planner.state.CalendarRunJournal(parts[5].deliveriesDir)
            owner.close()
        }
        daemon.@conversations.list().empty

        cleanup:
        release?.countDown()
        sender?.join(2000)
        daemon?.close()

        where:
        trigger << ['manual', 'scheduled']
    }

    def 'calendar owner is obtained before provider startup and released on startup failure'() {
        given:
        File state = Files.createTempDirectory('calendar-owner-startup-').toFile()
        def now = new AtomicReference<>(initial)
        def scheduler = new ManualScheduler()
        def firstSurface = new InMemoryMessagingSurface()
        def first = build(state, now, firstSurface, null, null, null, scheduler, null, [daemon: weeklyDaemon()])[0]
        first.start()
        def secondSurface = new InMemoryMessagingSurface()
        def second = build(state, now, secondSurface, null, null, null, new ManualScheduler(), null, [daemon: weeklyDaemon()])[0]

        when:
        second.start()

        then:
        thrown(IllegalStateException)
        !secondSurface.connected

        when:
        first.close()
        MessagingSurface broken = [start: { handler -> throw new IllegalStateException('startup failure') }, close: { }] as MessagingSurface
        def failed = build(state, now, broken, null, null, null, new ManualScheduler(), null, [daemon: weeklyDaemon()])[0]
        failed.start()

        then:
        thrown(IllegalStateException)

        when:
        def finalDaemon = build(state, now, new InMemoryMessagingSurface(), null, null, null, new ManualScheduler(), null, [daemon: weeklyDaemon()])[0]
        finalDaemon.start()
        finalDaemon.close()

        then:
        noExceptionThrown()

        cleanup:
        first?.close()
        second?.close()
        failed?.close()
        finalDaemon?.close()
    }

    def 'failed required preparation persistence publishes no unbound parent'() {
        given:
        File state = Files.createTempDirectory('calendar-prepare-').toFile()
        def now = new AtomicReference<>(Instant.parse('2027-03-07T10:00:00Z'))
        def scheduler = new ManualScheduler()
        def surface = new InMemoryMessagingSurface()
        def parts = build(state, now, surface, null, null, null, scheduler, null, [daemon: weeklyDaemon()])
        SmartPlannerDaemon daemon = parts[0]
        daemon.start()
        int before = scheduler.oneShot.size()
        daemon.evaluateCalendarRuns()
        Path path = parts[5].deliveriesDir.resolve('calendar-runs.json')
        Path backup = path.resolveSibling('calendar-runs.backup')
        Files.move(path, backup)
        Files.createDirectory(path) // required atomic replacement now fails after preview, before send

        when:
        try { scheduler.oneShot[before].command.run() } catch (IOException ignored) { }

        then:
        surface.proposals.empty

        when:
        Files.delete(path)
        Files.move(backup, path)
        daemon.close()
        scheduler = new ManualScheduler()
        parts = build(state, now, surface, null, null, null, scheduler, null, [daemon: weeklyDaemon()])
        daemon = parts[0]
        daemon.start()
        calendarCycle(daemon, scheduler)

        then:
        surface.proposals.size() == 2

        cleanup:
        daemon?.close()
    }

    def 'daemon configuration rejects malformed schedules regex and missing Socket Mode references'() {
        given:
        File state = Files.createTempDirectory('smartplanner-config-').toFile()
        Map root = config(state)
        mutate(root)

        when:
        PlannerConfig.fromMap(root)
        ProductionIntegrationConfig.fromMap(root, Path.of('.').toAbsolutePath())

        then:
        def e = thrown(IllegalArgumentException)
        e.message.contains(expected)

        where:
        mutate << [
            { Map r -> r.planner.daemon.planning_runs[0].interval = 'PT1S' },
            { Map r -> r.planner.daemon.planning_runs[0].initial_delay = 'P31D' },
            { Map r -> r.planner.daemon.retry.max_delay = 'PT1S' },
            { Map r -> r.planner.daemon.retry.proposal_max_delay = 'PT1S' },
            { Map r -> r.planner.daemon.retry.proposal_max_delay = 'P2D' },
            { Map r -> r.planner.integration.feedback.rules[0].pattern = '[' },
            { Map r -> r.planner.integration.feedback.rules[0].overrides = [priority_overrides: [t1: 9]] },
            { Map r -> r.planner.messaging.command = '/Bad Command' },
            { Map r -> r.planner.messaging.max_event_text_chars = 0 },
            { Map r -> r.planner.messaging.remove('app_token_env') }
        ]
        expected << ['interval must be between', 'initial_delay must be between', 'retry delays require',
                     'proposal_max_delay requires', 'proposal_max_delay requires',
                     'pattern invalid', 'priorities 1..4', 'lowercase Slack command', 'max_event_text_chars', 'app_token_env']
    }
}

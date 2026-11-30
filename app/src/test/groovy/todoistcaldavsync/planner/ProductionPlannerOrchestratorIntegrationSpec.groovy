package todoistcaldavsync.planner

import groovy.json.JsonOutput
import spock.lang.Specification
import todoistcaldavsync.planner.adapters.InMemoryCalendarGateway
import todoistcaldavsync.planner.adapters.InMemoryTodoistGateway
import todoistcaldavsync.planner.adapters.LifecycleMutation
import todoistcaldavsync.planner.adapters.OpenMeteoWeatherGateway
import todoistcaldavsync.planner.adapters.TodoistCommandResult
import todoistcaldavsync.planner.adapters.TodoistCommandState
import todoistcaldavsync.planner.adapters.TodoistLifecycleGateway
import todoistcaldavsync.planner.adapters.TodoistSyncPage
import todoistcaldavsync.planner.adapters.WeatherReadGateway
import todoistcaldavsync.planner.config.PlannerConfig
import todoistcaldavsync.planner.domain.*
import todoistcaldavsync.planner.ai.LlmGateway
import todoistcaldavsync.planner.ai.LlmGatewayResult
import todoistcaldavsync.planner.ai.LlmRequest
import todoistcaldavsync.planner.ai.LlmResponse
import todoistcaldavsync.planner.recurrence.LifecycleMarkerCodec
import todoistcaldavsync.planner.state.PlanStore
import todoistcaldavsync.planner.state.ApplicationStateStore

import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

class ProductionPlannerOrchestratorIntegrationSpec extends Specification {
    Instant start = Instant.parse('2026-08-13T09:00:00Z')
    Instant end = Instant.parse('2026-08-13T17:00:00Z')

    private Map root(String mode, File stateRoot) {
        [planner: [mode: mode, timezone: 'UTC', output_calendar: 'Planned',
            availability: [working_windows: [weekday: ['09:00-17:00']],
                calendars: [[calendar: 'Planned', default_role: 'managed_output']]],
            tasks: [scheduling_eligible_labels: ['schedule'], default_duration_minutes: 30],
            stability: [freeze_within: 'PT2H', require_approval_for_move_within: 'P1D'],
            messaging: [enabled: false], ai: [enabled: false],
            integration: [
                todoist: [base_url: 'https://api.todoist.com/api/v1', token_env: 'TEST_TOKEN'],
                calendar: [provider: 'caldav'],
                caldav: [calendars: [[name: 'Planned', url: 'https://calendar.example.test/planned', auth: [type: 'none']]]],
                feedback: [allowed_actors: ['alice']],
                state: [plans_dir: new File(stateRoot, 'plans').path,
                    applications_dir: new File(stateRoot, 'applications').path,
                    decisions_dir: new File(stateRoot, 'decisions').path,
                    deliveries_dir: new File(stateRoot, 'deliveries').path]
            ]
        ]]
    }

    private InMemoryTodoistGateway todoist(List<Map> rows = null) {
        new InMemoryTodoistGateway(rows ?: [[id: 't1', content: 'Write report', project_id: 'p1',
            project_name: 'Work', labels: ['schedule'], priority: 4,
            duration: [amount: 30, unit: 'minute']]])
    }

    private ProductionPlannerOrchestrator orchestrator(Map root, InMemoryTodoistGateway td,
                                                       InMemoryCalendarGateway cal, Instant now = start) {
        def config = PlannerConfig.fromMap(root)
        def integration = ProductionIntegrationConfig.fromMap(root, Path.of('.').toAbsolutePath())
        new ProductionPlannerOrchestrator(config, integration, td, td, cal, cal, { now })
    }

    def "pending sync operations block independent apply and writeback but not read-only capacity"() {
        given:
        File stateRoot = Files.createTempDirectory('phase7-pending-sync-').toFile()
        Map cfg = root('apply_safe_changes', stateRoot)
        def td = todoist()
        def cal = new InMemoryCalendarGateway('Planned', true, [])
        def app = orchestrator(cfg, td, cal, start.minusSeconds(86400))
        Plan plan = app.preview(start, end)
        def store = new ApplicationStateStore(new File(stateRoot, 'applications').toPath())
        store.beginSyncOperation('pending', [taskIds: ['t1'], resources: ['calendar:group': [etag: 'v1']]])

        when:
        app.applySafe(plan.id)

        then:
        thrown(IllegalStateException)

        when:
        app.pollCalendarWriteback(start, end)

        then:
        thrown(IllegalStateException)
        td.dueUpdates.empty
        cal.upserts.empty
        app.capacity(start, end, 'json').contains('"taskDemandMinutes"')
    }

    def "live capacity and persisted deterministic preview preserve previous-plan stability with zero writes"() {
        given:
        File stateRoot = Files.createTempDirectory('phase7-preview-').toFile()
        Map cfg = root('preview', stateRoot)
        def td = todoist()
        def cal = new InMemoryCalendarGateway('Planned', true, [])
        def first = orchestrator(cfg, td, cal, start)

        when:
        String capacity = first.capacity(start, end, 'json')
        Plan plan1 = first.preview(start, end)
        def applyReceipt = first.apply(plan1.id)

        then:
        capacity.contains('"taskDemandMinutes"')
        plan1.scheduledBlocks*.taskIds.flatten() == ['t1']
        PlanStore.toJson(first.planStore.load(plan1.id)) == PlanStore.toJson(plan1)
        applyReceipt.overallStatus.wire == 'skipped_preview'
        td.dueUpdates.empty
        cal.upserts.empty

        when: 'a later crawl automatically uses the latest stored plan as stability baseline'
        def second = orchestrator(cfg, td, cal, start.plusSeconds(1800))
        Plan plan2 = second.preview(start, end)

        then:
        plan2.id != plan1.id
        plan2.scheduledBlocks[0].start == plan1.scheduledBlocks[0].start
        plan2.changes.any { it.taskId == 't1' && it.type == 'keep' }
        PlanStore.toJson(second.planStore.load(plan2.id)) == PlanStore.toJson(plan2)
        td.dueUpdates.empty
        cal.upserts.empty
    }

    def "approval_required binds exact plan hash and only explicit accepted decision applies"() {
        given:
        File stateRoot = Files.createTempDirectory('phase7-approval-').toFile()
        Map cfg = root('approval_required', stateRoot)
        def td = todoist()
        def cal = new InMemoryCalendarGateway('Planned', true, [])
        def app = orchestrator(cfg, td, cal)
        Plan plan = app.preview(start, end)
        String hash = PlanHash.compute(plan)
        String proposal = Proposal.fromPlan(plan).id

        expect: 'missing approval is a durable zero-write refusal'
        app.apply(plan.id).overallStatus.wire == 'skipped_unapproved'
        td.dueUpdates.empty
        cal.upserts.empty

        when: 'tampered approval cannot authorize'
        def bad = Approval.builder().id('bad').planId(plan.id).planVersion(plan.version)
            .planHash('0' * 64).approvedAt(start).approvedBy('alice').build()
        def badReceipt = app.apply(plan.id, bad)

        then:
        badReceipt.overallStatus.wire == 'skipped_unapproved'
        td.dueUpdates.empty
        cal.upserts.empty

        when: 'feedback persists an exact accepted decision but does not auto-apply'
        def feedback = app.feedback(plan.id, "approve ${proposal} ${hash}", 'alice', 'corr-approve')

        then:
        feedback.accepted
        feedback.approval.planHash == hash
        td.dueUpdates.empty
        cal.upserts.empty

        when: 'the explicit decision-apply operation revalidates and applies'
        def result = app.applyDecision(plan.id, feedback.decision.id)

        then:
        result.status.name() == 'APPLIED'
        td.dueUpdates*.taskId == ['t1']
        td.deadlineUpdates.empty
        cal.upserts.size() == 1
        ManagedEventIds.isOwned(cal.upserts[0], 'Planned')
    }

    def "apply_safe_changes applies ordinary blocks while withholding approval-required blocks"() {
        given:
        File stateRoot = Files.createTempDirectory('phase7-safe-').toFile()
        Map cfg = root('apply_safe_changes', stateRoot)
        def rows = [
            [id: 'safe', content: 'Safe', labels: ['schedule'], priority: 4],
            [id: 'protected', content: 'Protected', labels: ['schedule'], priority: 3]
        ]
        def td = todoist(rows)
        def cal = new InMemoryCalendarGateway('Planned', true, [])
        def app = orchestrator(cfg, td, cal)
        Task safeTask = Task.fromTodoistMap(rows[0], app.plannerConfig.durationResolver, 'manual')
        Task protectedTask = Task.fromTodoistMap(rows[1], app.plannerConfig.durationResolver, 'manual')
        def safeBlock = ScheduledBlock.builder().id('block-safe').start(start).end(start.plusSeconds(1800))
            .taskIds(['safe']).title('Safe').build()
        def protectedBlock = ScheduledBlock.builder().id('block-protected').start(start.plusSeconds(3600))
            .end(start.plusSeconds(5400)).taskIds(['protected']).title('Protected')
            .metadata([approvalRequired: true]).build()
        Plan plan = Plan.builder().id('safe-plan').version(1).createdAt(start).mode('apply_safe_changes')
            .tasks([safeTask, protectedTask]).scheduledBlocks([safeBlock, protectedBlock]).build()
        app.planStore.save(plan)

        when:
        def receipt = app.applySafe(plan.id)

        then:
        td.dueUpdates*.taskId == ['safe']
        td.deadlineUpdates.empty
        cal.upserts.size() == 1
        receipt.items.find { it.taskId == 'protected' }.calendarStatus.wire == 'skipped_unapproved'
        receipt.metadata.writeCount == 1
    }

    def "fully_automated remains refused with no Todoist or calendar writes"() {
        given:
        File stateRoot = Files.createTempDirectory('phase7-full-').toFile()
        Map cfg = root('fully_automated', stateRoot)
        def td = todoist()
        def cal = new InMemoryCalendarGateway('Planned', true, [])
        def app = orchestrator(cfg, td, cal)
        Plan plan = app.preview(start, end)

        when:
        def receipt = app.apply(plan.id)
        def safeReceipt = app.applySafe(plan.id)

        then:
        receipt.overallStatus.wire == 'skipped_unapproved'
        safeReceipt.metadata.refused == true
        td.dueUpdates.empty
        td.deadlineUpdates.empty
        cal.upserts.empty
        cal.deletes.empty
    }

    def "incremental lifecycle onboarding uses fresh native Due respects eligibility and excludes tombstones"() {
        given:
        File stateRoot = Files.createTempDirectory('phase7-recurrence-delta-').toFile()
        Map cfg = root('preview', stateRoot)
        cfg.planner.timezone = 'America/New_York'
        cfg.planner.tasks.recurrence = [enabled: true, rollout_cutoff: '2026-10-02T00:00:00Z']
        if (routed) {
            cfg.planner.remove('output_calendar')
            cfg.planner.routing = [mode: 'legacy_rules', projectsToInclude: ['Work'], rules: [[rule: 'p:Work', calendarName: 'Planned']]]
            cfg.planner.integration.caldav.calendars[0].managed_destination = true
        }
        Map active = [id: 'new', content: 'Automatic recurrence', labels: labels, priority: 2,
            project_id: 'p1', project_name: 'Work',
            due: [date: '2026-10-03T09:00:00', string: 'every day @ 09:00',
                is_recurring: true, lang: 'en', timezone: null],
            description: '', added_at: '2026-10-02T12:34:56Z',
            updated_at: '2026-10-02T12:34:56Z', completed_count: 0]
        Map tombstone = [id: 'gone', is_deleted: true]
        List<String> fetchedIds = []
        List<LifecycleMutation> lifecycleWrites = []
        int inventoryFetches = 0
        TodoistLifecycleGateway gateway = [
            fetchTasks: { -> inventoryFetches++; [new LinkedHashMap(active)] },
            fetchTask: { String id -> fetchedIds << id; id == 'new' ? new LinkedHashMap(active) : null },
            updateLifecycleFields: { LifecycleMutation mutation ->
                lifecycleWrites << mutation
                if (mutation.deadlineDate != null) active.deadline = [date: mutation.deadlineDate]
                if (mutation.labels != null) active.labels = new ArrayList(mutation.labels)
                if (mutation.description != null) active.description = mutation.description
                new TodoistCommandResult(TodoistCommandState.COMMITTED, mutation.commandId)
            },
            syncItems: { String token ->
                assert token == '*'
                new TodoistSyncPage('after-delta', false, null, [active + [due: active.due + [date: '2026-10-01']], tombstone])
            },
            updateRecurringDue: { String id, due, String replacement, String commandId ->
                throw new AssertionError('recurring Due write not expected during onboarding')
            },
            updateTaskDue: { String id, String value -> throw new AssertionError('ordinary Due write not expected') },
            updateTaskDeadline: { String id, String value -> throw new AssertionError('ordinary Deadline write not expected') }
        ] as TodoistLifecycleGateway
        def cal = new InMemoryCalendarGateway('Planned', true, [])
        def app = new ProductionPlannerOrchestrator(PlannerConfig.fromMap(cfg),
            ProductionIntegrationConfig.fromMap(cfg, Path.of('.').toAbsolutePath()),
            gateway, gateway, cal, cal, { Instant.parse('2026-10-02T13:00:00Z') })

        when:
        def result = app.pollTodoistItems()

        then:
        result.status == 'processed'
        result.processed == 2
        inventoryFetches == 0
        lifecycleWrites*.taskId == (eligible ? ['new'] : [])
        active.deadline?.date == (eligible ? '2026-10-03' : null)
        active.labels.toSet() == (eligible ? ['schedule', 'smartplanner-seen'] : labels) as Set
        def marker = new LifecycleMarkerCodec().read(active.description).marker
        marker?.deadlineSource == (eligible ? 'initial_user_due' : null)
        marker?.completedCount == (eligible ? 0 : null)
        !fetchedIds.contains('gone')

        where:
        labels                 | eligible | routed
        ['schedule']           | true     | false
        ['schedule', 'manual'] | false    | false
        ['excluded']           | false    | false
        ['schedule']           | true     | true
        ['schedule', 'manual'] | false    | true
        ['excluded']           | false    | true
    }

    def "weather provider failure reaches configured fallback policy through production composition"() {
        given:
        File stateRoot = Files.createTempDirectory('phase7-weather-').toFile()
        Map cfg = root('preview', stateRoot)
        cfg.planner.weather = [enabled: true, provider: 'open_meteo', latitude: 40.7d,
            longitude: -74.0d, max_age: 'PT6H', fallback: fallback,
            task_rules: [[name: 'scheduled-work', match_labels: ['schedule'],
                require: [precipitation_probability_max: 25]]]]
        cfg.planner.integration.weather = [base_url: 'https://api.open-meteo.com/v1/forecast',
            timeout: 'PT1S', max_response_bytes: 65536]
        def td = todoist()
        def cal = new InMemoryCalendarGateway('Planned', true, [])
        def planner = PlannerConfig.fromMap(cfg)
        def integration = ProductionIntegrationConfig.fromMap(cfg, Path.of('.').toAbsolutePath())
        Closure<WeatherReadGateway> failingWeather = {
            [fetchForecast: { Instant from, Instant to ->
                throw new OpenMeteoWeatherGateway.WeatherGatewayException('HTTP_STATUS', 'provider unavailable')
            }] as WeatherReadGateway
        }
        def app = new ProductionPlannerOrchestrator(planner, integration, td, td, cal, cal,
            { start }, failingWeather)

        when:
        Plan plan = app.preview(start, end)

        then:
        plan.scheduledBlocks.size() == expectedScheduled
        td.dueUpdates.empty
        cal.upserts.empty

        where:
        fallback      | expectedScheduled
        'fail_open'   | 1
        'fail_closed' | 0
    }

    def "#provider gateway composition reuses bounded context and has zero mutation authority"() {
        given:
        File stateRoot = Files.createTempDirectory('subscription-orchestration-').toFile()
        Map cfg = root('preview', stateRoot)
        cfg.planner.ai = [enabled:true, provider:provider, model:model,
            subscription:[auth_root:new File(stateRoot,'auth').absolutePath,
                experimental_protocol_acknowledged:true,(profile):[allowed_hosts:[host]]]]
        def planner=PlannerConfig.fromMap(cfg)
        def integration=ProductionIntegrationConfig.fromMap(cfg,Path.of('.').toAbsolutePath())
        def td=todoist();def cal=new InMemoryCalendarGateway('Planned',true,[])
        LlmRequest captured;String selectedProvider
        Closure<LlmGateway> factory={ai->
            selectedProvider=ai.provider
            LlmGateway gateway={LlmRequest request->
                captured=request
                String json=JsonOutput.toJson([schemaVersion:1,suggestionType:'task_suggestions',
                    correlationId:request.correlationId,suggestions:[[suggestionId:'s1',taskId:'t1',kind:'duration',
                    proposedValue:40,confidence:0.8,rationale:'Bounded estimate',evidenceIds:['t1']]]])
                LlmGatewayResult.success(new LlmResponse(request.correlationId,request.suggestionType,1,json,json.bytes.length))
            } as LlmGateway
            gateway
        }
        def app=new ProductionPlannerOrchestrator(planner,integration,td,td,cal,cal,
            {start},null,null,factory)
        Plan plan=app.preview(start,end)

        when:
        def result=app.aiSuggestions(plan.id,'task_suggestions','subscription-corr')

        then:
        selectedProvider==provider
        result.accepted
        captured.provider==provider && captured.model==model
        captured.allowedTaskIds==['t1'] as Set
        !JsonOutput.toJson(captured.context).contains(stateRoot.absolutePath)
        td.dueUpdates.empty && td.deadlineUpdates.empty
        cal.upserts.empty && cal.deletes.empty && cal.rejectedWrites.empty

        when: 'daemon startup readiness checks an enabled subscription before planner provider reads'
        app.verifyConnectivity(start)

        then:
        def authError=thrown(IllegalStateException)
        authError.message.contains("ai-auth-login --ai-provider ${authProvider} --auth-flow ${flow}")
        td.dueUpdates.empty && cal.upserts.empty

        cleanup:
        stateRoot?.deleteDir()

        where:
        provider                  | model      | profile | host             | authProvider | flow
        'codex_subscription'      | 'gpt-test' | 'codex' | 'api.openai.com' | 'codex'      | 'browser'
        'grok_build_subscription' | 'grok-test'| 'grok'  | 'api.x.ai'       | 'grok'       | 'device'
    }
}

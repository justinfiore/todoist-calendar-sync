package todoistcaldavsync.planner

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.yaml.YamlSlurper
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import todoistcaldavsync.planner.adapters.*
import todoistcaldavsync.planner.ai.AiAssistanceService
import todoistcaldavsync.planner.ai.LlmGateway
import todoistcaldavsync.planner.ai.OpenAiCompatibleLlmGateway
import todoistcaldavsync.planner.ai.OpenAiSiwcAdapter
import todoistcaldavsync.planner.ai.SubscriptionCredentialService
import todoistcaldavsync.planner.ai.SubscriptionCredentialStore
import todoistcaldavsync.planner.ai.SubscriptionResponsesLlmGateway
import todoistcaldavsync.planner.ai.SubscriptionProviderAdapter
import todoistcaldavsync.planner.ai.XaiDeviceOAuthAdapter
import todoistcaldavsync.planner.ai.*
import todoistcaldavsync.planner.apply.PlanApplier
import todoistcaldavsync.planner.migration.LegacyCalendarMigration
import todoistcaldavsync.planner.observability.RunDiagnostics
import todoistcaldavsync.planner.migration.MigrationState
import todoistcaldavsync.planner.config.PlannerConfig
import todoistcaldavsync.planner.domain.*
import todoistcaldavsync.planner.feedback.FeedbackParser
import todoistcaldavsync.planner.messaging.MessagingService
import todoistcaldavsync.planner.policy.EventClassifier
import todoistcaldavsync.planner.report.CapacityReportFormatter
import todoistcaldavsync.planner.report.CapacityReportService
import todoistcaldavsync.planner.recurrence.ItemsSyncStateStore
import todoistcaldavsync.planner.recurrence.LifecycleMarkerWriter
import todoistcaldavsync.planner.recurrence.PollResult
import todoistcaldavsync.planner.recurrence.RecurrenceLifecycleManager
import todoistcaldavsync.planner.recurrence.TodoistItemsPoller
import todoistcaldavsync.planner.scheduling.AvailabilityCalculator
import todoistcaldavsync.planner.scheduling.DeterministicScheduler
import todoistcaldavsync.planner.scheduling.PlanDiffFormatter
import todoistcaldavsync.planner.scheduling.TaskTimeConstraints
import todoistcaldavsync.planner.state.*
import todoistcaldavsync.planner.sync.RoutedPlanningInputs
import todoistcaldavsync.planner.sync.RoutedSyncCycle
import todoistcaldavsync.planner.writeback.CalendarWritebackStore
import todoistcaldavsync.planner.writeback.PlannerCalendarWritebackService

import java.time.Instant
import java.util.function.Supplier

/**
 * Phase 7 composition root. It is the only production class that assembles
 * endpoints, state stores, read/write adapters and Phase 1-6 services.
 * Deterministic planning remains separate from all mutation authority.
 */
final class ProductionPlannerOrchestrator implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ProductionPlannerOrchestrator)
    final PlannerConfig plannerConfig
    final ProductionIntegrationConfig integrationConfig
    final PlanStore planStore

    private final TodoistReadGateway todoistRead
    private final TodoistWriteGateway todoistWrite
    private final CalendarReadGateway calendarRead
    private final CalendarWriteGateway calendarWrite
    private final ApplicationStateStore applicationState
    private final DecisionStore decisionStore
    private final DeliveryLedger deliveryLedger
    private final Supplier<Instant> clock
    private final Closure<WeatherReadGateway> weatherGatewayFactory
    private final Closure aiSuggestionProvider
    private final Closure<LlmGateway> aiGatewayFactory
    private final TodoistItemsPoller itemsPoller
    private final PlannerCalendarWritebackService calendarWriteback

    ProductionPlannerOrchestrator(File configFile, Supplier<Instant> clock = { Instant.now() }) {
        this(configFile, clock,
            { Map options -> new CalDavHttpGateway(options) },
            { Map options -> new GoogleCalendarApiGateway(options) })
    }

    /** Provider-factory seam for hermetic composition tests; factories must not perform provider calls. */
    ProductionPlannerOrchestrator(File configFile, Supplier<Instant> clock,
                                  Closure calDavGatewayFactory, Closure googleGatewayFactory) {
        if (configFile == null || !configFile.isFile()) throw new IllegalArgumentException("Config file not found: ${configFile}")
        Map root = new YamlSlurper().parse(configFile) as Map
        this.plannerConfig = PlannerConfig.fromMap(root)
        this.integrationConfig = ProductionIntegrationConfig.fromMap(root, configFile.absoluteFile.parentFile.toPath())
        this.clock = clock ?: ({ Instant.now() } as Supplier<Instant>)
        this.weatherGatewayFactory = null
        this.aiSuggestionProvider = null
        this.aiGatewayFactory = null
        this.planStore = new PlanStore(integrationConfig.plansDir)
        this.applicationState = new ApplicationStateStore(integrationConfig.applicationsDir)
        this.decisionStore = new DecisionStore(integrationConfig.decisionsDir)
        this.deliveryLedger = new DeliveryLedger(integrationConfig.deliveriesDir)
        def todoistGateway = new TodoistRestGateway(integrationConfig.todoist)
        if (calDavGatewayFactory == null || googleGatewayFactory == null) {
            throw new IllegalArgumentException('both calendar provider factories are required')
        }
        def calendarGateway
        if (integrationConfig.calendarProvider.isCalDav()) {
            calendarGateway = calDavGatewayFactory.call([
                calendars          : integrationConfig.calendars,
                managedCalendarName: plannerConfig.outputCalendar,
                *: (plannerConfig.routing == null ? [:] : [managedCalendarNames: plannerConfig.routing.destinations]),
                timezone           : plannerConfig.timezone,
                timeout            : integrationConfig.caldav.timeout,
                maxResponseBytes   : integrationConfig.caldav.maxResponseBytes
            ])
        } else {
            calendarGateway = googleGatewayFactory.call([
                config             : integrationConfig.calendarProvider.googleCalendarApi,
                managedCalendarName: plannerConfig.outputCalendar,
                *: (plannerConfig.routing == null ? [:] : [managedCalendarNames: plannerConfig.routing.destinations]),
                timezone           : plannerConfig.timezone
            ])
        }
        if (!(calendarGateway instanceof CalendarReadGateway) || !(calendarGateway instanceof CalendarWriteGateway)) {
            throw new IllegalArgumentException('selected calendar provider must implement CalendarReadGateway and CalendarWriteGateway')
        }
        this.todoistRead = todoistGateway
        this.todoistWrite = todoistGateway
        this.calendarRead = calendarGateway
        this.calendarWrite = calendarGateway
        this.itemsPoller = createItemsPoller(todoistGateway)
        this.calendarWriteback = createCalendarWriteback()
    }

    /** Dependency-injected composition seam used by hermetic end-to-end tests/embedders. */
    ProductionPlannerOrchestrator(PlannerConfig plannerConfig,
                                  ProductionIntegrationConfig integrationConfig,
                                  TodoistReadGateway todoistRead,
                                  TodoistWriteGateway todoistWrite,
                                  CalendarReadGateway calendarRead,
                                  CalendarWriteGateway calendarWrite,
                                  Supplier<Instant> clock = { Instant.now() },
                                  Closure<WeatherReadGateway> weatherGatewayFactory = null,
                                  Closure aiSuggestionProvider = null,
                                  Closure<LlmGateway> aiGatewayFactory = null) {
        if ([plannerConfig, integrationConfig, todoistRead, todoistWrite, calendarRead, calendarWrite].any { it == null }) {
            throw new IllegalArgumentException('planner/integration config and all read/write gateways are required')
        }
        this.plannerConfig = plannerConfig
        this.integrationConfig = integrationConfig
        this.clock = clock ?: ({ Instant.now() } as Supplier<Instant>)
        this.weatherGatewayFactory = weatherGatewayFactory
        this.aiSuggestionProvider = aiSuggestionProvider
        this.aiGatewayFactory = aiGatewayFactory
        this.planStore = new PlanStore(integrationConfig.plansDir)
        this.applicationState = new ApplicationStateStore(integrationConfig.applicationsDir)
        this.decisionStore = new DecisionStore(integrationConfig.decisionsDir)
        this.deliveryLedger = new DeliveryLedger(integrationConfig.deliveriesDir)
        this.todoistRead = todoistRead
        this.todoistWrite = todoistWrite
        this.calendarRead = calendarRead
        this.calendarWrite = calendarWrite
        this.itemsPoller = createItemsPoller(todoistRead)
        this.calendarWriteback = createCalendarWriteback()
    }

    private PlannerCalendarWritebackService createCalendarWriteback() {
        new PlannerCalendarWritebackService(plannerConfig, calendarRead, todoistRead, todoistWrite,
            applicationState, new CalendarWritebackStore(integrationConfig.applicationsDir), clock)
    }

    private TodoistItemsPoller createItemsPoller(Object gateway) {
        if (!plannerConfig.recurrence.enabled) return null
        if (!(gateway instanceof TodoistLifecycleGateway)) {
            throw new IllegalArgumentException(
                'recurrence lifecycle requires a TodoistLifecycleGateway with Sync support')
        }
        TodoistLifecycleGateway lifecycle = gateway as TodoistLifecycleGateway
        def manager = new RecurrenceLifecycleManager(plannerConfig,
            new LifecycleMarkerWriter(lifecycle, plannerConfig),
            { String message -> LOG.warn("SmartPlanner recurrence: ${message}".toString()) },
            new todoistcaldavsync.planner.recurrence.NativeEditAdoption(plannerConfig, applicationState, lifecycle))
        def state = new ItemsSyncStateStore(integrationConfig.applicationsDir.resolve('recurrence'))
        new TodoistItemsPoller(lifecycle, state, { Map item ->
            if (item.is_deleted == true || item.isDeleted == true) return
            Map resolved = lifecycle.fetchTask((item.id ?: item.task_id).toString())
            if (resolved == null || resolved.checked in [true, 1] || resolved.is_deleted in [true, 1] || resolved.completed_at != null) return
            if (plannerConfig.routing != null && !resolved.project_name) {
                // Sync items have project IDs, not names. Never infer a name or route from an ID.
                Map snapshot = todoistRead.fetchTasks().find { it.id?.toString() == item.id?.toString() }
                if (snapshot == null || snapshot.project_id != resolved.project_id) return
                resolved = new LinkedHashMap(resolved)
                resolved.project_name = snapshot.project_name
            }
            Task task = Task.fromTodoistMap(resolved, plannerConfig.durationResolver,
                plannerConfig.manualLabel, plannerConfig.timezone)
            if (plannerConfig.planningEligible(task, true)) manager.process(task)
        })
    }

    /** Execute one crash-safe incremental Todoist items lifecycle poll. */
    PollResult pollTodoistItems() {
        if (itemsPoller == null) throw new IllegalStateException('recurrence lifecycle is disabled')
        applicationState.withMutationLock {
            new MigrationState(applicationState.directory).requireAuthority('planning')
            applicationState.loadSyncOperations().values().findAll {
                it.intent.type == 'native-edit-adoption' &&
                    (it.status != 'verified' || !applicationState.syncProjectionsCommitted(it.id.toString()))
            }.each { Map pending ->
                new todoistcaldavsync.planner.recurrence.NativeEditAdoption(plannerConfig, applicationState,
                    todoistRead as TodoistLifecycleGateway).resume(pending.id.toString())
            }
            itemsPoller.poll {
                if (plannerConfig.routing != null && integrationConfig.sync.enabled == true) {
                    Map result = syncSchedules(clock.get(), clock.get().plusSeconds(86400))
                    if (result.status != 'synchronized') throw new IllegalStateException('resolve routed sync conflicts before lifecycle mutation')
                }
                // Empty polls need no schedule scan. A nonempty durable batch must pass the
                // existing mutation guard before its processor runs under this same writer lease.
                withReconciledMutation { null }
            }
        }
    }

    LegacyCalendarMigration migration(boolean dateMarkers = false) {
        if (!(calendarRead instanceof ProjectionCalendarGateway) || !(todoistRead instanceof TodoistMigrationGateway)) {
            throw new IllegalStateException('provider lacks full-payload migration/account evidence ports')
        }
        new LegacyCalendarMigration(plannerConfig, integrationConfig, applicationState,
            calendarRead as ProjectionCalendarGateway, todoistRead as TodoistMigrationGateway, clock, dateMarkers)
    }

    /** Explicit independent authority; standalone capacity/preview do not invoke this boundary. */
    Map syncSchedules(Instant rangeStart, Instant rangeEnd, boolean preview = false) {
        if (!preview && integrationConfig.sync.enabled != true) throw new IllegalStateException('planner.sync.enabled must be true for planner-sync')
        if (!(calendarRead instanceof ProjectionCalendarGateway) || !(calendarRead instanceof CalendarChangeGateway) ||
            !(todoistRead instanceof TodoistScheduleGateway)) {
            throw new IllegalStateException('routed sync requires exact-resource calendar/change and guarded Todoist schedule ports')
        }
        new RoutedSyncCycle(plannerConfig, applicationState, calendarRead as ProjectionCalendarGateway,
            calendarRead as CalendarChangeGateway, todoistRead as TodoistScheduleGateway).run(rangeStart, rangeEnd, preview)
    }

    /** Mutating daemon-only pre-plan writeback. Standalone preview/capacity never call this method. */
    List<Map> pollCalendarWriteback(Instant rangeStart, Instant rangeEnd) {
        if (plannerConfig.routing != null) {
            if (integrationConfig.sync.enabled != true) return []
            Map result = syncSchedules(rangeStart, rangeEnd)
            if (result.status != 'synchronized') throw new IllegalStateException('resolve routed sync conflicts before planning')
            return result.results as List<Map>
        }
        withReconciledMutation { calendarWriteback.pollAndApply(rangeStart, rangeEnd) }
    }

    /** Read-only live capacity operation. */
    String capacity(Instant rangeStart, Instant rangeEnd, String format = 'markdown') {
        def report = new CapacityReportService(plannerConfig, todoistRead, calendarRead).generate(rangeStart, rangeEnd)
        format?.toLowerCase(Locale.ROOT) == 'json'
            ? CapacityReportFormatter.toJson(report)
            : CapacityReportFormatter.toMarkdown(report)
    }

    /**
     * Crawl live tasks/events, optionally fetch weather, reuse the previous plan
     * for stability, deterministically propose, and atomically persist the snapshot.
     */
    Plan preview(Instant rangeStart, Instant rangeEnd, String previousPlanId = null) {
        return preview(rangeStart, rangeEnd, previousPlanId, [:])
    }

    /** Deterministic preview with conversation-scoped, non-persisted planning overrides. */
    Plan preview(Instant rangeStart, Instant rangeEnd, String previousPlanId, Map overrides) {
        preview(rangeStart, rangeEnd, previousPlanId, overrides, null, null)
    }

    Plan preview(Instant rangeStart, Instant rangeEnd, String previousPlanId, Map overrides,
                 Map captured, Closure validateCapture) {
        RunDiagnostics.Scope scope = RunDiagnostics.current()
        List<Task> inventory = inPhase(scope, 'todoist_input_read') { normalizedInventory() }
        List<Task> tasks = applyTemporaryOverrides(inventory.findAll { plannerConfig.planningEligible(it) }, overrides ?: [:])
        List<CalendarEvent> events = inPhase(scope, 'calendar_input_read') {
            calendarRead.fetchEvents(rangeStart, rangeEnd)
        }
        propose(tasks, events, rangeStart, rangeEnd, previousPlanId, overrides ?: [:], clock.get(), [],
            null, inventory, captured, validateCapture)
    }

    private static <T> T inPhase(RunDiagnostics.Scope scope, String phase, Closure<T> action) {
        if (scope == null) return action.call()
        T value = null
        scope.phase(phase) { value = action.call() }
        value
    }

    private Plan propose(List<Task> tasks, List<CalendarEvent> events, Instant rangeStart, Instant rangeEnd,
                         String previousPlanId, Map overrides, Instant now, List<PlanningExplanation> explanations,
                         String confirmedPlanId, List<Task> inventory, Map captured = null, Closure validateCapture = null,
                         Map<String, Map> timeConstraints = [:]) {
        if (captured == null) new MigrationState(applicationState.directory).requireAuthority('planning')
        if (LOG.isDebugEnabled()) {
            LOG.debug('smartplanner planning_inputs ' + JsonOutput.toJson([
                runId: RunDiagnostics.current()?.runId, rangeStart: rangeStart.toString(), rangeEnd: rangeEnd.toString(),
                now: now.toString(), timezone: plannerConfig.timezone.id, previousPlanId: previousPlanId,
                inventoryCount: inventory.size(), candidateCount: tasks.size(), eventCount: events.size(),
                bufferMinutes: plannerConfig.stability.minimumBufferBetweenBlocksMinutes,
                freezeWithin: plannerConfig.stability.freezeWithin.toString(),
                keepManualMoves: plannerConfig.stability.keepManualMoves]))
            inventory.each { Task task ->
                Task candidate = tasks.find { it.id == task.id }
                LOG.debug('smartplanner planning_task ' + JsonOutput.toJson([
                    runId: RunDiagnostics.current()?.runId,
                    taskId: task.id, eligible: plannerConfig.planningEligible(task), candidate: candidate != null,
                    priority: task.priority, projectId: task.projectId, manual: task.manual, allDayDue: task.allDayDue,
                    dueTime: task.dueTime?.toString(), deadline: task.deadline?.toString(),
                    sourceDueDate: task.todoistDue?.date,
                    manualEligible: !task.manual || task.allDayDue,
                    routeEligible: plannerConfig.routing == null || plannerConfig.projectionDestination(task) != null,
                    labelEligible: !plannerConfig.schedulingEligibleLabels || task.labels.any { label ->
                        plannerConfig.schedulingEligibleLabels.any { it.equalsIgnoreCase(label) }
                    },
                    durationMinutes: (candidate ?: task).effectiveDuration.toMinutes(),
                    durationSource: (candidate ?: task).durationSource,
                    timeConstraints: timeConstraints[task.id] ?: [:]]))
            }
        }
        List<CalendarEvent> classified = new EventClassifier(plannerConfig).classifyAll(events)
        Plan previous = plannerConfig.routing == null ? loadPrevious(previousPlanId ?: integrationConfig.previousPlanId) : null
        Set<String> frozen = overrides.freeze_task_ids instanceof Collection
            ? (overrides.freeze_task_ids as Collection).collect { it.toString() } as Set : [] as Set
        Map routed = null
        List<Task> proposalTasks = tasks
        if (plannerConfig.routing != null) {
            try {
                routed = new RoutedPlanningInputs(plannerConfig, applicationState, calendarRead)
                    .prepare(inventory, classified, rangeStart, rangeEnd, now, frozen, tasks*.id as Set, captured)
            } catch (IllegalStateException inconsistent) {
                validateCapture?.call()
                throw inconsistent
            }
            Set<String> retained = routed.retained.collectMany { it.taskIds } as Set
            def bounds = new TaskTimeConstraints(timeConstraints, plannerConfig.timezone)
            routed.retained.each { ScheduledBlock block ->
                String protection = block.taskIds.any { frozen.contains(it) } ? 'explicit task freeze' :
                    block.manualOverride && plannerConfig.stability.keepManualMoves ? 'preserved manual move' :
                    !plannerConfig.stability.freezeWithin.isZero() && !block.start.isBefore(now) &&
                        !block.start.isAfter(now.plus(plannerConfig.stability.freezeWithin)) ?
                            "automatic freeze window (${plannerConfig.stability.freezeWithin})" : 'protected group membership'
                if (LOG.isDebugEnabled()) LOG.debug('smartplanner planning_retained ' + JsonOutput.toJson([
                    runId: RunDiagnostics.current()?.runId,
                    taskIds: block.taskIds, start: block.start.atZone(plannerConfig.timezone).toString(),
                    end: block.end.atZone(plannerConfig.timezone).toString(), frozen: block.frozen,
                    manualOverride: block.manualOverride, focusBlock: block.focusBlock,
                    protection: protection, source: routed.source]))
                block.taskIds.each { String id ->
                    def member = block.intervalFor(id)
                    def conflict = bounds.retainedConflict(inventory.find { it.id == id }, member.start, member.end, protection)
                    if (conflict) explanations = explanations + conflict
                }
            }
            tasks = tasks.findAll { !retained.contains(it.id) }
            classified = routed.events as List<CalendarEvent>
            previous = routed.previous as Plan
        }
        validateCapture?.call()
        RunDiagnostics.Scope scope = RunDiagnostics.current()
        def availability = inPhase(scope, 'availability_weather') {
            def calculated = new AvailabilityCalculator(plannerConfig).calculate(rangeStart, rangeEnd, classified)
            calculated
        }
        WeatherForecast forecast = null
        if (plannerConfig.weather.enabled) {
            try {
                forecast = inPhase(scope, 'availability_weather') { weatherGateway().fetchForecast(rangeStart, rangeEnd) }
            } catch (OpenMeteoWeatherGateway.WeatherGatewayException ignored) {
                forecast = null
            }
        }
        Plan plan = inPhase(scope, 'plan_build') {
            new DeterministicScheduler(plannerConfig, new todoistcaldavsync.planner.scheduling.WeatherEvaluator(plannerConfig), timeConstraints).propose(
                tasks, availability.slots, rangeStart, rangeEnd, now, previous, frozen, forecast)
        }
        if (routed != null || explanations) {
            List<ScheduledBlock> retained = routed?.retained ?: []
            List<PlanChange> kept = retained.collectMany { ScheduledBlock block ->
                block.memberIntervals.collect { MemberInterval member ->
                    PlanChange.builder().id('chg-keep-' + member.taskId).type('keep').taskId(member.taskId)
                        .previousStart(member.start).previousEnd(member.end).newStart(member.start).newEnd(member.end)
                        .reason(block.reason).build()
                }
            }
            if (routed != null) {
                Set<String> present = proposalTasks*.id as Set
                proposalTasks = proposalTasks + routed.allTasks.findAll { !present.contains(it.id) }
            }
            def builder = Plan.builder().id(confirmedPlanId ?: plan.id).version(plan.version).createdAt(plan.createdAt).mode(plan.mode)
                .tasks(routed != null ? proposalTasks : plan.tasks).slots(plan.slots)
                .scheduledBlocks((plan.scheduledBlocks + retained).toSorted { it.start })
                .unscheduled(plan.unscheduled).changes(plan.changes + kept)
                .explanations(plan.explanations + explanations)
                .metrics(routed != null ? plan.metrics + [routedSource: routed.source,
                    scheduledTaskCount: plan.metrics.scheduledTaskCount + retained.sum(0) { it.taskIds.size() },
                    scheduledBlockCount: plan.scheduledBlocks.size() + retained.size()] : plan.metrics)
                .humanDiff(plan.humanDiff)
            plan = builder.build()
            if (routed != null) plan = builder.humanDiff(PlanDiffFormatter.toMarkdown(plan, plannerConfig.timezone)).build()
        }
        inPhase(RunDiagnostics.current(), 'plan_persist') { planStore.save(plan) }
        LOG.info('smartplanner planning_result ' + JsonOutput.toJson([
            runId: RunDiagnostics.current()?.runId, planId: plan.id, previousPlanId: previousPlanId,
            rangeStart: rangeStart.toString(), rangeEnd: rangeEnd.toString(), timezone: plannerConfig.timezone.id,
            scheduledTasks: plan.scheduledBlocks.sum(0) { it.taskIds.size() }, unscheduledTasks: plan.unscheduled.size(),
            changes: plan.changes.countBy { it.type }]))
        if (LOG.isDebugEnabled()) {
            plan.changes.each { change ->
                LOG.debug('smartplanner planning_change ' + JsonOutput.toJson([
                    runId: RunDiagnostics.current()?.runId,
                    planId: plan.id, taskId: change.taskId, type: change.type,
                    previousStart: change.previousStart?.atZone(plannerConfig.timezone)?.toString(),
                    previousEnd: change.previousEnd?.atZone(plannerConfig.timezone)?.toString(),
                    newStart: change.newStart?.atZone(plannerConfig.timezone)?.toString(),
                    newEnd: change.newEnd?.atZone(plannerConfig.timezone)?.toString()]))
            }
            plan.unscheduled.each { item ->
                LOG.debug('smartplanner planning_unscheduled ' + JsonOutput.toJson([
                    runId: RunDiagnostics.current()?.runId,
                    planId: plan.id, taskId: item.task.id, code: item.code,
                    requiredMinutes: item.task.effectiveDuration.toMinutes(),
                    timeConstraints: timeConstraints[item.task.id] ?: [:]]))
            }
        }
        plan.explanations.findAll { it.code == TaskTimeConstraints.PROTECTED_CONFLICT }.each { conflict ->
            // Task IDs identify affected work without logging task titles, feedback prose or model input/output.
            LOG.warn('smartplanner temporary_feedback_not_satisfied ' + JsonOutput.toJson([
                planId: plan.id, previousPlanId: previousPlanId, taskId: conflict.subjectId,
                code: conflict.code] + conflict.details))
        }
        return plan
    }

    Map prepareAiPending(AiSuggestionBundle supplied, ConversationRecord conversation, String sourceEvent) {
        if (!plannerConfig.ai.enabled) throw new IllegalArgumentException('AI is disabled')
        Instant now = clock.get()
        def validator = new LlmSchemaValidator()
        def canonical = validator.canonicalize(supplied, now)
        if (!canonical.accepted || canonical.bundle.suggestionType != 'temporary_planning_overrides' ||
            !canonical.bundle.suggestions) throw new IllegalArgumentException('no validated task override is ready')
        AiSuggestionBundle bundle = canonical.bundle
        Plan plan = requirePlan(conversation.planId)
        Instant start = plan.slots*.start.min(), end = plan.slots*.end.max()
        if (!start || !end || !end.isAfter(now) || bundle.planId != plan.id ||
            bundle.planVersion != conversation.planVersion || bundle.planHash != conversation.planHash ||
            bundle.planHash != PlanHash.compute(plan)) throw new IllegalArgumentException('stale suggestion plan or range')
        bundle.suggestions.each { TemporaryPlanningOverride o ->
            if (o.rangeStart != start || o.rangeEnd != end || o.expiresAt.isBefore(end))
                throw new IllegalArgumentException('override must cover the exact reviewed planning range')
        }
        new todoistcaldavsync.planner.scheduling.TaskTimeConstraints(
            ConfirmedOverrideApplier.timeConstraints(bundle), plannerConfig.timezone)
        Instant expiry = ([now.plusSeconds(900)] + bundle.suggestions*.expiresAt).min()
        aiDecisionStore().sealPending([schemaVersion: 1, action: 'replan', sourceEventId: sourceEvent,
            channelId: conversation.channelId, threadTs: conversation.threadTs, planId: plan.id,
            planVersion: plan.version, planHash: bundle.planHash, planningInputHash: bundle.planningInputHash,
            contentHash: bundle.contentHash, correlationId: bundle.correlationId,
            canonicalJson: validator.exportCanonical(bundle), suggestionIds: bundle.suggestions*.suggestionId,
            rangeStart: start.toString(), rangeEnd: end.toString(), expiresAt: expiry.toString()])
    }

    /** Exact human confirmation produces a preview, never an apply approval. */
    Plan previewConfirmedAi(ConversationRecord conversation, String actor) {
        previewConfirmedAi(conversation, actor, null, null)
    }

    Plan previewConfirmedAi(ConversationRecord conversation, String actor, Map captured, Closure validateCapture) {
        Map pending = conversation.pendingConfirmation
        def store = aiDecisionStore()
        Instant now = clock.get()
        if (!plannerConfig.ai.enabled || !integrationConfig.feedback.allowedActors.contains(actor) ||
            pending.schemaVersion != 1 || !store.authenticPending(pending) ||
            pending.channelId != conversation.channelId || pending.threadTs != conversation.threadTs ||
            pending.planId != conversation.planId || pending.planVersion != conversation.planVersion ||
            pending.planHash != conversation.planHash || !Instant.parse(pending.expiresAt.toString()).isAfter(now))
            throw new IllegalArgumentException('pending AI authority is missing, altered, unauthorized or expired; request fresh review')
        Plan plan = requirePlan(conversation.planId)
        Instant start = Instant.parse(pending.rangeStart.toString()), end = Instant.parse(pending.rangeEnd.toString())
        if (!end.isAfter(now) || start != plan.slots*.start.min() || end != plan.slots*.end.max())
            throw new IllegalArgumentException('reviewed planning range is no longer valid')
        if (PlanHash.compute(plan) != pending.planHash)
            throw new IllegalArgumentException('reviewed candidate snapshot changed; request fresh review')
        def validator = new LlmSchemaValidator()
        // The signed pending intent binds the reviewed interpretation, not a veto on future source edits.
        def reviewedRequest = new LlmRequest(correlationId: pending.correlationId.toString(),
            suggestionType: 'temporary_planning_overrides', planId: plan.id, planVersion: plan.version,
            planHash: pending.planHash.toString(), planningInputHash: pending.planningInputHash.toString(),
            allowedTaskIds: plan.tasks*.id, planningRangeStart: start, planningRangeEnd: end, requestedAt: now)
        def restored = validator.validate(reviewedRequest, pending.canonicalJson?.toString(), now)
        if (!restored.accepted || restored.bundle.contentHash != pending.contentHash ||
            restored.bundle.planningInputHash != pending.planningInputHash ||
            restored.bundle.suggestions*.suggestionId != pending.suggestionIds)
            throw new IllegalArgumentException('pending suggestion or planning input changed; request fresh review')
        AiSuggestionBundle bundle = restored.bundle
        // Validate the complete set before recording any authorizing decision.
        bundle.suggestions.each { TemporaryPlanningOverride o ->
            if (o.rangeStart != start || o.rangeEnd != end || o.expiresAt.isBefore(end))
                throw new IllegalArgumentException('override cannot cover reviewed range')
        }
        if (pending.confirmedActor != actor || !pending.confirmedAt || !pending.successorPlanId)
            throw new IllegalArgumentException('durable exact confirmation intent is required')
        Plan retained = planStore.load(pending.successorPlanId.toString())
        if (retained != null) {
            validateCapture?.call()
            return retained
        }
        List<Task> inventory = inPhase(RunDiagnostics.current(), 'todoist_input_read') { normalizedInventory() }
        List<Task> source = applyTemporaryOverrides(inventory.findAll { plannerConfig.planningEligible(it) }, conversation.overrides)
        List<CalendarEvent> events = inPhase(RunDiagnostics.current(), 'calendar_input_read') { calendarRead.fetchEvents(start, end) }
        Set<String> currentIds = source*.id as Set
        List<String> missing = bundle.suggestions.collectMany { it.taskIds }.unique().findAll { !currentIds.contains(it) }
        if (missing) throw new IllegalArgumentException('Feedback targets are no longer eligible or present: ' +
            missing.join(', ') + '. Request a new interpretation; no task was substituted.')
        Plan inputPlan = Plan.builder().id(plan.id).version(plan.version).createdAt(plan.createdAt)
            .mode(plan.mode).tasks(source).slots(plan.slots).build()
        def rebound = validator.rebindTemporaryOverrides(bundle, inputPlan, events, now)
        if (!rebound.accepted) throw new IllegalArgumentException('confirmed constraints cannot be used with the latest inputs; request fresh review')
        bundle = rebound.bundle
        def confirmation = new AiSuggestionConfirmationService(store,
            AiSuggestionConfirmationService.allowlist(integrationConfig.feedback.allowedActors))
        List<String> decisionIds = bundle.suggestions.collect { suggestion ->
            String correlation = 'confirm-' + AiValues.sha256(pending.sourceEventId + '|' + suggestion.suggestionId + '|' + bundle.planningInputHash).substring(0, 32)
            def result = confirmation.decide(bundle, suggestion.suggestionId, inputPlan, events, actor, correlation, 'CONFIRM', now)
            if (result.confirmed) return result.record.decisionId
            if (result.outcome == 'IDEMPOTENT_REPLAY') return result.record.priorDecisionId
            throw new IllegalArgumentException('exact AI decision was refused')
        }
        List<Task> transformed = new ConfirmedOverrideApplier().apply(source, store, decisionIds, bundle, inputPlan, events, start, end, now)
        List<PlanningExplanation> explanations = bundle.suggestions.collect { TemporaryPlanningOverride o ->
            PlanningExplanation.of('AI_CONFIRMED_TEMPORARY_OVERRIDE',
                "Confirmed temporary ${o.overrideType}: ${o.value}", 'task', o.taskIds.join(','),
                [suggestionId: o.suggestionId, rangeStart: start.toString(), rangeEnd: end.toString()])
        }
        // Preserve source identity, not prior temporary authority. Every new transformation starts from fresh source copies.
        explanations << PlanningExplanation.of('AI_SOURCE_TASK_SNAPSHOT', PlanningInputHash.taskSetHash(source), 'plan', null)
        propose(transformed, events, start, end, plan.id, conversation.overrides, now, explanations,
            pending.successorPlanId.toString(), inventory, captured, validateCapture,
            ConfirmedOverrideApplier.timeConstraints(bundle))
    }

    Map confirmAiIntent(ConversationRecord conversation, String actor) {
        Map pending = conversation.pendingConfirmation
        def store = aiDecisionStore()
        if (!integrationConfig.feedbackActors().contains(actor) || pending.schemaVersion != 1 ||
            !store.authenticPending(pending) || pending.planId != conversation.planId ||
            pending.planHash != conversation.planHash || pending.planVersion != conversation.planVersion ||
            pending.channelId != conversation.channelId || pending.threadTs != conversation.threadTs ||
            !Instant.parse(pending.expiresAt.toString()).isAfter(clock.get()) ||
            (pending.confirmedActor != null && pending.confirmedActor != actor))
            throw new IllegalArgumentException('pending AI authority is invalid or expired; request fresh review')
        String confirmedAt = pending.confirmedAt ?: clock.get().toString()
        String successorId = 'ai-preview-' + AiValues.sha256(
            [pending.contentHash, pending.planId, pending.channelId, pending.threadTs, confirmedAt].join('|'))
        store.sealPending(pending + [confirmedActor: actor, confirmedAt: confirmedAt, successorPlanId: successorId])
    }

    private AiSuggestionDecisionStore aiDecisionStore() {
        AiSuggestionDecisionStore.serviceOwned(integrationConfig.decisionsDir)
    }

    /** Startup probe: authenticate and perform bounded Todoist and CalDAV reads without writes. */
    void verifyConnectivity(Instant now = clock.get()) {
        if(plannerConfig.ai.enabled && plannerConfig.ai.provider in ['codex_subscription','grok_build_subscription']) {
            try {
                boolean codex=plannerConfig.ai.provider=='codex_subscription'
                String provider=codex?'codex':'grok'
                SubscriptionProviderAdapter adapter=codex?new OpenAiSiwcAdapter():new XaiDeviceOAuthAdapter()
                String token=new SubscriptionCredentialService(
                    new SubscriptionCredentialStore(plannerConfig.ai.subscription.authRoot,provider),adapter).accessToken()
                token=null
            } catch(Exception failure) {
                String loginFlow=plannerConfig.ai.provider=='codex_subscription'?'browser':'device'
                String provider=plannerConfig.ai.provider=='codex_subscription'?'codex':'grok'
                throw new IllegalStateException(
                    "Subscription authentication is not ready; run ai-auth-login --ai-provider ${provider} --auth-flow ${loginFlow}",
                    failure)
            }
        }
        normalizedEligibleTasks()
        calendarRead.fetchEvents(now, now.plusSeconds(300))
    }

    private static List<Task> applyTemporaryOverrides(List<Task> tasks, Map overrides) {
        Set<String> excluded = overrides.exclude_task_ids instanceof Collection
            ? (overrides.exclude_task_ids as Collection).collect { it.toString() } as Set : [] as Set
        Map priorities = overrides.priority_overrides instanceof Map ? overrides.priority_overrides as Map : [:]
        tasks.findAll { !excluded.contains(it.id) }.collect { Task task ->
            if (!priorities.containsKey(task.id)) return task
            int priority = Integer.parseInt(priorities[task.id].toString())
            if (priority < 1 || priority > 4) throw new IllegalArgumentException("priority override for ${task.id} must be 1..4")
            Task.builder().id(task.id).content(task.content).projectId(task.projectId).projectName(task.projectName)
                .labels(task.labels).priority(priority).deadline(task.deadline).dueTime(task.dueTime)
                .nativeDuration(task.nativeDuration).effectiveDuration(task.effectiveDuration)
                .durationSource(task.durationSource).manual(task.manual).allDayDue(task.allDayDue)
                .todoistDue(task.todoistDue).deadlineDate(task.deadlineDate).description(task.description)
                .createdAt(task.createdAt).updatedAt(task.updatedAt).completedCount(task.completedCount)
                .lifecycleMarker(task.lifecycleMarker).build()
        }
    }

    private WeatherReadGateway weatherGateway() {
        if (weatherGatewayFactory != null) return weatherGatewayFactory.call()
        def wc = plannerConfig.weather
        new OpenMeteoWeatherGateway(
            wc.latitude, wc.longitude, wc.timezone ?: plannerConfig.timezone,
            wc.forecastHorizonDays ?: 7,
            integrationConfig.weather.baseUrl.toString(),
            integrationConfig.weather.timeout as java.time.Duration,
            null, null,
            integrationConfig.weather.maxResponseBytes as long)
    }

    /** Apply a stored plan using its configured mode and exact optional approval. */
    ApplicationReceipt apply(String planId, Approval approval = null) {
        Plan plan = requirePlan(planId)
        withReconciledMutation(PlanHash.compute(plan)) { applier().apply(plan, approval) }
    }

    /** Explicit safe-only entry; protected/frozen/manual items remain withheld. */
    ApplicationReceipt applySafe(String planId) {
        Plan plan = requirePlan(planId)
        withReconciledMutation(PlanHash.compute(plan)) { applier().applySafeChanges(plan) }
    }

    List<DeliveryReceipt> deliver(String planId, String kind = null, Instant now = clock.get()) {
        MessagingService service = messagingService(true)
        return kind ? service.deliverKind(planId, kind, now) : service.deliverDue(planId, now)
    }

    /** Parse and persist feedback only. Never applies as a side effect. */
    FeedbackParser.FeedbackResult feedback(String planId, String command, String actor,
                                           String correlationId = null, String messageId = null) {
        MessagingService service = messagingService(false)
        def ctx = new FeedbackParser.FeedbackContext([
            actorId: actor, correlationId: correlationId, messageId: messageId,
            destination: plannerConfig.messaging.destination
        ])
        return service.handleFeedback(planId, command, ctx)
    }

    /** Explicit second step after feedback; exact accepted decision binding is rechecked. */
    MessagingService.ApplyDecisionResult applyDecision(String planId, String decisionId) {
        def decision = decisionStore.load(decisionId)
        if (decision == null) throw new IllegalArgumentException("Decision not found: ${decisionId}")
        withReconciledMutation(PlanHash.compute(requirePlan(planId))) { messagingService(false).applyDecision(planId, decision) }
    }

    /** AI side service: bounded suggestions/audit only, with no persistence or mutation port. */
    def aiSuggestions(String planId, String type,
                      String correlationId, String feedbackText = null,
                      Collection<Integer> allowedRiskNumbers = [], Map extraContext = [:]) {
        if (!plannerConfig.ai.enabled) throw new IllegalStateException('AI is disabled; set planner.ai.enabled explicitly')
        Plan plan = requirePlan(planId)
        if (aiSuggestionProvider != null) {
            return aiSuggestionProvider.call(plan, type, correlationId, feedbackText)
        }
        Instant start = plan.slots ? plan.slots*.start.min() : plan.createdAt
        Instant end = plan.slots ? plan.slots*.end.max() : plan.createdAt.plusSeconds(86400)
        List<CalendarEvent> events = calendarRead.fetchEvents(start, end)
        def service = AiAssistanceService.create(plannerConfig, {
            if(aiGatewayFactory!=null)return aiGatewayFactory.call(plannerConfig.ai)
            if(plannerConfig.ai.provider in ['codex_subscription','grok_build_subscription']) {
                boolean codex=plannerConfig.ai.provider=='codex_subscription'
                String provider=codex?'codex':'grok'
                SubscriptionProviderAdapter adapter=codex?new OpenAiSiwcAdapter():new XaiDeviceOAuthAdapter()
                return new SubscriptionResponsesLlmGateway(plannerConfig.ai,
                    new SubscriptionCredentialService(
                        new SubscriptionCredentialStore(plannerConfig.ai.subscription.authRoot,provider),adapter))
            }
            new OpenAiCompatibleLlmGateway(plannerConfig.ai)
            } as Supplier,
            clock).orElseThrow()
        service.suggest(type, correlationId, plan, events, feedbackText, allowedRiskNumbers, extraContext,
            plannerConfig.timezone.id)
    }

    String renderPlan(Plan plan) { PlanStore.toJson(plan) }

    static Approval loadApproval(File file) {
        if (file == null || !file.isFile()) throw new IllegalArgumentException("Approval file not found: ${file}")
        def parsed = file.name.toLowerCase(Locale.ROOT).endsWith('.json')
            ? new JsonSlurper().parse(file)
            : new YamlSlurper().parse(file)
        if (!(parsed instanceof Map)) throw new IllegalArgumentException('Approval file must contain an object')
        Approval.fromMap(parsed as Map)
    }

    private List<Task> normalizedEligibleTasks() {
        normalizedInventory().findAll { plannerConfig.planningEligible(it) }
    }

    private List<Task> normalizedInventory() {
        todoistRead.fetchTasks().collect {
            Task.fromTodoistMap(it, plannerConfig.durationResolver, plannerConfig.manualLabel, plannerConfig.timezone)
        }
    }

    private <T> T withReconciledMutation(String approvedPlanHash = null, Closure<T> action) {
        applicationState.withMutationLock {
            new MigrationState(applicationState.directory).requireAuthority('planning')
            if (applicationState.loadSyncOperations().values().any {
                (it.status != 'verified' || !applicationState.syncProjectionsCommitted(it.id.toString())) &&
                    !(approvedPlanHash != null && it.intent.type == 'routed-plan' && it.intent.planHash == approvedPlanHash)
            }) {
                throw new IllegalStateException('pending sync operations must reconcile before lifecycle/apply/writeback')
            }
            action.call()
        }
    }

    private Plan loadPrevious(String explicitId) {
        if (explicitId) {
            Plan found = planStore.load(explicitId)
            if (found == null) throw new IllegalArgumentException("Previous plan not found: ${explicitId}")
            return found
        }
        List<Plan> all = planStore.listPlanIds().collect { planStore.load(it) }.findAll { it != null }
        all ? all.max { a, b -> a.createdAt <=> b.createdAt ?: a.id <=> b.id } : null
    }

    private Plan requirePlan(String planId) {
        if (!planId) throw new IllegalArgumentException('plan id is required')
        Plan plan = planStore.load(planId)
        if (plan == null) throw new IllegalArgumentException("Plan not found: ${planId}")
        plan
    }

    private PlanApplier applier() {
        CalendarWriteGateway managed = new ManagedCalendarWriteGateway(calendarWrite, calendarRead,
            plannerConfig.routing != null ? plannerConfig.routing.destinations : plannerConfig.outputCalendar)
        new PlanApplier(plannerConfig, managed, calendarRead, todoistWrite, todoistRead,
            applicationState, clock, calendarWriteback)
    }

    private MessagingService messagingService(boolean requireDeliveryGateway) {
        MessagingGateway gateway = null
        if (plannerConfig.messaging.enabled && requireDeliveryGateway) {
            if (plannerConfig.messaging.provider != 'slack') {
                throw new IllegalStateException("Messaging provider must be explicitly slack, got ${plannerConfig.messaging.provider}")
            }
            Map opts = [
                // Socket Mode is inbound transport; outbound messages still use chat.postMessage.
                mode         : plannerConfig.messaging.slackMode == 'socket_mode' ? 'chat_api' : plannerConfig.messaging.slackMode,
                destination  : plannerConfig.messaging.destination,
                webhookUrlEnv: plannerConfig.messaging.webhookUrlEnv ?: plannerConfig.messaging.secretEnv,
                botTokenEnv  : plannerConfig.messaging.botTokenEnv ?: plannerConfig.messaging.secretEnv
            ]
            gateway = new SlackMessagingGateway(opts)
        } else if (!plannerConfig.messaging.enabled && requireDeliveryGateway) {
            throw new IllegalStateException('Messaging is disabled; refusing delivery')
        }
        def parser = new FeedbackParser(decisionStore,
            FeedbackParser.allowlist(integrationConfig.feedbackActors()), clock)
        new MessagingService(plannerConfig, planStore, gateway, deliveryLedger,
            decisionStore, parser, applier(), clock)
    }

    @Override
    void close() {
        // JDK HttpClient has no close operation; retained for composition lifecycle symmetry.
    }
}

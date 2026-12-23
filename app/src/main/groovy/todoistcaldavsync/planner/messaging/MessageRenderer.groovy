package todoistcaldavsync.planner.messaging

import todoistcaldavsync.planner.domain.Message
import todoistcaldavsync.planner.domain.Plan
import todoistcaldavsync.planner.domain.PlanChange
import todoistcaldavsync.planner.domain.PlanHash
import todoistcaldavsync.planner.domain.Proposal
import todoistcaldavsync.planner.domain.ScheduledBlock
import todoistcaldavsync.planner.domain.Task
import todoistcaldavsync.planner.domain.UnscheduledTask
import todoistcaldavsync.planner.recurrence.LifecycleSupport
import todoistcaldavsync.planner.scheduling.DeadlinePolicy
import todoistcaldavsync.planner.scheduling.TaskTimeConstraints

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Renders human-facing messages from a stored Plan only (no live scheduler state).
 * Human times: 12-hour AM/PM with messaging timezone. Machine metadata: ISO-8601.
 * Horizon drives summary range/aggregation; riskDeadlineDays filters risk alerts.
 */
class MessageRenderer {
    static final String KIND_DAILY = 'daily_summary'
    static final String KIND_WEEKLY = 'weekly_summary'
    static final String KIND_MEDIUM = 'medium_horizon_summary'
    static final String KIND_RISK = 'capacity_risk_alert'
    static final String KIND_PROPOSAL = 'proposal'

    private static final DateTimeFormatter HUMAN_TIME =
        DateTimeFormatter.ofPattern('h:mm a').withLocale(Locale.US)
    private static final DateTimeFormatter HUMAN_DATE =
        DateTimeFormatter.ofPattern('EEE MMM d').withLocale(Locale.US)
    private static final DateTimeFormatter HUMAN_DATETIME =
        DateTimeFormatter.ofPattern('EEE MMM d, yyyy h:mm a').withLocale(Locale.US)
    private static final DateTimeFormatter WINDOW_DATE =
        DateTimeFormatter.ofPattern('EEE MMM d, yyyy').withLocale(Locale.US)

    private static final String CHANGE_SAFE = 'safe'
    private static final String CHANGE_APPROVAL = 'approval'
    private static final String CHANGE_PROTECTED = 'protected'
    private static final String CHANGE_WEATHER = 'weather'
    private static final Map<String, String> CHANGE_LABELS = [
        (CHANGE_SAFE): 'safe (apply-safe eligible)', (CHANGE_APPROVAL): 'approval required',
        (CHANGE_PROTECTED): 'frozen/manual (protected)', (CHANGE_WEATHER): 'weather-driven']
    private static final Map<String, String> CHANGE_TAGS = [
        (CHANGE_APPROVAL): 'approval-required', (CHANGE_PROTECTED): 'protected', (CHANGE_WEATHER): 'weather']

    private final ZoneId zone
    private final String destination
    private final int riskDeadlineDays
    private final DeadlinePolicy deadlinePolicy

    MessageRenderer(ZoneId zone, String destination = '#planner', int riskDeadlineDays = 5) {
        this(zone, destination, riskDeadlineDays, null)
    }

    MessageRenderer(ZoneId zone, String destination, int riskDeadlineDays, DeadlinePolicy deadlinePolicy) {
        this.zone = zone ?: ZoneId.of('UTC')
        this.destination = destination ?: '#planner'
        this.riskDeadlineDays = riskDeadlineDays >= 0 ? riskDeadlineDays : 5
        this.deadlinePolicy = deadlinePolicy
    }

    ZoneId getZone() { zone }

    int getRiskDeadlineDays() { riskDeadlineDays }

    Message renderDailySummary(Plan plan, Instant now, Duration horizon = Duration.ofDays(1),
                               DeliveryContext delivery = null) {
        requireNow(now)
        renderSummary(plan, KIND_DAILY, 'daily', horizon ?: Duration.ofDays(1), now, delivery)
    }

    Message renderWeeklySummary(Plan plan, Instant now, Duration horizon = Duration.ofDays(7),
                                DeliveryContext delivery = null) {
        requireNow(now)
        renderSummary(plan, KIND_WEEKLY, 'weekly', horizon ?: Duration.ofDays(7), now, delivery)
    }

    Message renderMediumHorizonSummary(Plan plan, Instant now, Duration horizon = Duration.ofDays(14),
                                       DeliveryContext delivery = null) {
        requireNow(now)
        renderSummary(plan, KIND_MEDIUM, 'medium-horizon', horizon ?: Duration.ofDays(14), now, delivery)
    }

    Message renderCapacityRiskAlert(Plan plan, UnscheduledTask risk, Instant now,
                                    DeliveryContext delivery = null) {
        requireNow(now)
        if (plan == null) {
            throw new IllegalArgumentException('plan is required')
        }
        if (risk == null) {
            throw new IllegalArgumentException('risk task is required')
        }
        Proposal proposal = Proposal.fromPlan(plan)
        String hash = proposal.planHash
        Task task = risk.task
        StringBuilder sb = new StringBuilder()
        sb << "Capacity-risk alert\n"
        sb << "Task: ${task.content} (`${task.id}`)\n"
        if (task.deadline != null) {
            sb << "Deadline: ${fmtHuman(task.deadline)} (${task.deadline})\n"
        } else {
            sb << "Deadline: _(none)_\n"
        }
        long mins = task.effectiveDuration != null ? task.effectiveDuration.toMinutes() :
            (task.nativeDuration != null ? task.nativeDuration.toMinutes() : 0L)
        sb << "Estimated duration: ${formatDurationMinutes(mins)}\n"
        sb << "Reason code: ${risk.code ?: 'capacity_risk'}\n"
        sb << "Reason: ${risk.reason}\n"
        List<String> alternatives = extractAlternatives(risk)
        sb << "Alternatives:\n"
        if (!alternatives) {
            sb << "- _(none)_\n"
        } else {
            alternatives.each { sb << "- ${it}\n" }
        }
        sb << "\n"
        appendProposalFooter(sb, plan, proposal, hash, now)
        String contentKey = contentIdentityKey(plan, KIND_RISK, destination, task.id)
        String deliveryKey = deliveryIdempotencyKey(plan, KIND_RISK, destination, null,
            delivery, task.id)
        return Message.builder()
            .kind(KIND_RISK)
            .subject("Capacity risk: ${task.content}")
            .body(sb.toString())
            .destination(destination)
            .planId(plan.id)
            .planVersion(plan.version)
            .planHash(hash)
            .proposalId(proposal.id)
            .idempotencyKey(deliveryKey)
            .createdAt(now)
            .metadata([
                taskId          : task.id,
                reasonCode      : risk.code,
                alternativeCount: alternatives.size(),
                zone            : zone.id,
                riskDeadlineDays: riskDeadlineDays,
                contentKey      : contentKey,
                scheduleId      : delivery?.scheduleId ?: ScheduleOccurrence.MANUAL_SCHEDULE_ID,
                occurrenceKey   : delivery?.occurrenceKey ?: ScheduleOccurrence.MANUAL_OCCURRENCE
            ])
            .build()
    }

    /**
     * Capacity-risk alerts for unscheduled risk tasks whose deadlines fall within
     * the configured risk window relative to {@code now} in the messaging timezone.
     * Overdue (deadline before now) included; beyond window excluded.
     * Tasks without deadline are excluded (no severe capacity-unscheduled policy).
     */
    List<Message> renderCapacityRiskAlerts(Plan plan, Instant now,
                                           DeliveryContext delivery = null) {
        requireNow(now)
        if (plan == null) {
            return []
        }
        return plan.unscheduled.findAll { isRisk(it) && isWithinRiskWindow(it, now) }
            .collect { renderCapacityRiskAlert(plan, it, now, delivery) }
    }

    /**
     * Deadline within [local today - infinity overdue, local today + riskDeadlineDays] inclusive end day.
     * No deadline → excluded.
     */
    boolean isWithinRiskWindow(UnscheduledTask u, Instant now) {
        if (u?.task?.deadline == null) {
            return false
        }
        Instant deadline = u.task.deadline
        // Overdue always included
        if (!deadline.isAfter(now)) {
            return true
        }
        LocalDate today = now.atZone(zone).toLocalDate()
        LocalDate deadlineDay = deadline.atZone(zone).toLocalDate()
        LocalDate windowEnd = today.plusDays(riskDeadlineDays)
        // inclusive of windowEnd day
        return !deadlineDay.isAfter(windowEnd)
    }

    /**
     * Proposal of the planning run {@code runName} for the window that starts at {@code now} and
     * lasts {@code horizon}. It leads with the run and window, then what needs a decision and what
     * would change. Placements the proposal leaves alone are counted, not listed. The message
     * carries its sections in metadata so an adapter can continue a long proposal at section
     * boundaries; the body is their plain text.
     *
     * @param revisionIteration iteration number when this proposal revises an earlier one in its thread
     */
    Message renderProposal(Plan plan, Instant now, String runName, Duration horizon,
                           DeliveryContext delivery = null, Integer revisionIteration = null) {
        requireNow(now)
        if (plan == null) {
            throw new IllegalArgumentException('plan is required')
        }
        Proposal proposal = Proposal.fromPlan(plan)
        String hash = proposal.planHash
        Map<String, Task> tasks = (plan.tasks ?: []).collectEntries { [(it.id): it] }
        List<PlanChange> proposed = (plan.changes ?: []).findAll { !isKeep(it) }
        Set<String> changedIds = proposed*.taskId.findAll { it } as Set
        Set<String> keptIds = (plan.changes ?: []).findAll { isKeep(it) }*.taskId as Set
        // Only a placement every member of which is kept is known to be unchanged.
        def (List<ScheduledBlock> unchanged, List<ScheduledBlock> placed) =
            plan.scheduledBlocks.toSorted { a, b -> a.start <=> b.start }.split { ScheduledBlock b ->
                b.taskIds.every { keptIds.contains(it) && !changedIds.contains(it) }
            }
        List<UnscheduledTask> unsched = plan.unscheduled ?: []
        DeadlineRiskInventory risks = deadlineRisks(plan, now)

        List<String> revision = revisionIteration == null ? [] : [
            "Revised proposal — iteration ${revisionIteration}".toString(),
            "For Deadline changes, begin your reply with `proposal ${proposal.id}` on its own line, followed by your numbered instructions.".toString()
        ]
        List<Map> sections = [MessageSections.text(runLine(runName, now, horizon), revision)]
        if (risks != null) {
            sections.addAll(deadlineRiskSections(risks))
        }
        sections << changesSection(plan, proposed, tasks)
        sections << MessageSections.text(
            placed ? "Proposed schedule: ${countOf(placed.size(), 'placement')}" : 'Proposed schedule: no new or moved placements',
            placed.collect { ScheduledBlock b ->
                List entry = ["- ${fmtRange(b.start, b.end)} — ".toString()]
                entry.addAll(blockSpans(b, tasks))
                if (b.frozen) entry << ' [frozen]'
                if (b.focusBlock) entry << ' [focus]'
                entry
            })
        if (unchanged) {
            sections << MessageSections.text('Already on the calendar, not part of this proposal:',
                ["- ${countOf(unchanged.size(), 'placement')}, not listed here".toString()])
        }
        List<String> notes = noteLines(plan)
        if (notes) {
            sections << MessageSections.text('Notes:', notes)
        }
        sections << MessageSections.text(null, identityLines(plan, proposal, hash, now))
        sections << MessageSections.text('Structured actions:', actionLines(proposal, hash))

        LocalDate windowStart = horizon != null ? now.atZone(zone).toLocalDate() : null
        LocalDate windowEnd = horizon != null ? now.plus(horizon).atZone(zone).toLocalDate() : null
        return Message.builder()
            .kind(KIND_PROPOSAL)
            .subject("Proposal ${proposal.id}")
            .body(MessageSections.plainText(sections))
            .destination(destination)
            .planId(plan.id)
            .planVersion(plan.version)
            .planHash(hash)
            .proposalId(proposal.id)
            .idempotencyKey(deliveryIdempotencyKey(plan, KIND_PROPOSAL, destination, horizon, delivery, null))
            .createdAt(now)
            .metadata([
                (MessageSections.KEY): sections,
                planningRun  : runName,
                horizon      : horizon?.toString(),
                horizonDays  : horizon != null ? horizon.toDays() : null,
                rangeStart   : windowStart?.toString(),
                rangeEnd     : windowEnd?.toString(),
                zone         : zone.id,
                blockCount   : plan.scheduledBlocks.size(),
                unscheduled  : unsched.size(),
                generatedAt  : now.toString(),
                planCreatedAt: plan.createdAt?.toString(),
                contentKey   : contentIdentityKey(plan, KIND_PROPOSAL, destination, horizonLabel(horizon)),
                scheduleId   : delivery?.scheduleId ?: ScheduleOccurrence.MANUAL_SCHEDULE_ID,
                occurrenceKey: delivery?.occurrenceKey ?: ScheduleOccurrence.MANUAL_OCCURRENCE,
                deadlineRisks: risks?.rows?.collect { it.toMap(zone) + [policyIdentity: risks.policyIdentity] } ?: [],
                deadlinePolicyIdentity: risks?.policyIdentity,
                reviewFacts: reviewFacts(plan, proposed, unchanged, risks, now, horizon, revisionIteration ?: 1)
            ])
            .build()
    }

    /** Read projection only. Keep complete titles/reasons here, independently of compact text labels. */
    private Map reviewFacts(Plan plan, List<PlanChange> proposed, List<ScheduledBlock> unchanged,
                            DeadlineRiskInventory risks, Instant start, Duration horizon, int revision) {
        Map tasks = plan.tasks.collectEntries { [(it.id): it] }
        List changes = proposed.collect { PlanChange c ->
            Map row = [id: c.id, taskId: c.taskId, title: tasks[c.taskId]?.content ?: singleTaskBlockTitle(plan, c.taskId) ?: 'Untitled task',
                url: taskSpan(c.taskId, '')?.url, type: c.type, reason: c.reason ?: 'Reason unavailable',
                priority: tasks[c.taskId]?.priority, deadline: tasks[c.taskId]?.deadline?.toString(),
                durationMinutes: tasks[c.taskId]?.effectiveDuration?.toMinutes(), score: c.metadata?.score, scoreParts: c.metadata?.scoreParts,
                scoreTaskId: c.metadata?.scoreTaskId, batchScore: c.metadata?.batchScore,
                previousStart: c.previousStart?.toString(), previousEnd: c.previousEnd?.toString(),
                start: c.newStart?.toString(), end: c.newEnd?.toString(),
                eligibility: CHANGE_LABELS[changeCategory(plan, c)]]
            row.safe = !(row.eligibility in [CHANGE_LABELS[CHANGE_PROTECTED], CHANGE_LABELS[CHANGE_APPROVAL]])
            row
        }
        List agenda = plan.scheduledBlocks.collectMany { ScheduledBlock b ->
            b.taskIds.collect { String id ->
                def interval = b.intervalFor(id)
                Map parts = b.metadata?.scorePartsByTask?.get(id) as Map
                [taskId: id, title: tasks[id]?.content ?: b.title ?: 'Untitled task', url: taskSpan(id, '')?.url,
                 start: interval?.start?.toString(), end: interval?.end?.toString(),
                 unchanged: unchanged.contains(b), reason: b.reason ?: 'Reason unavailable',
                 priority: tasks[id]?.priority, deadline: tasks[id]?.deadline?.toString(),
                 durationMinutes: tasks[id]?.effectiveDuration?.toMinutes(), score: parts?.total, scoreParts: parts,
                 scoreTaskId: parts ? id : null, batchScore: b.taskIds.size() > 1 ? b.metadata?.score : null]
            }
        }
        [revision: revision, rangeStart: start.toString(), rangeEnd: horizon == null ? null : start.plus(horizon).toString(),
         zone: zone.id, changeCount: changes.size(), safeCount: changes.count { it.safe },
         unchangedCount: unchanged.size(), changes: changes, agenda: agenda,
         feedbackConflicts: plan.explanations.findAll { it.code == TaskTimeConstraints.PROTECTED_CONFLICT }.collect { ex ->
             [taskId: ex.subjectId, title: tasks[ex.subjectId]?.content ?: ex.subjectId,
              url: taskSpan(ex.subjectId, '')?.url, type: 'Kept protected placement; feedback not satisfied',
              start: ex.details.start, end: ex.details.end, reason: ex.message]
         },
         risks: risks?.rows?.collect { it.toMap(zone) } ?: []]
    }

    /** First line of a proposal. A run or window that was not supplied is named as missing. */
    private String runLine(String runName, Instant start, Duration horizon) {
        String run = runName?.trim() ? "Planning run ${runName.trim()}" : 'Planning run not recorded'
        String window = horizon == null ? 'window not recorded'
            : "${WINDOW_DATE.format(start.atZone(zone))} – ${WINDOW_DATE.format(start.plus(horizon).atZone(zone))} (${zone.id})"
        "${run} · ${window}"
    }

    /** Row numbers are the inventory's; they are stored with the proposal and never renumbered here. */
    private List<Map> deadlineRiskSections(DeadlineRiskInventory risks) {
        if (!risks.rows) {
            return [MessageSections.text('Deadline risk: none',
                ['No in-window Deadline is unscheduled or finishing late in this proposal.'])]
        }
        List<List> rows = risks.rows.collect { DeadlineRiskInventory.Row row ->
            String conflict = row.classification.conflict ? " (${row.classification.conflict})" : ''
            [row.number.toString(),
             taskSpan(row.task.id, row.task.content),
             bounded(row.task.projectName ?: row.task.projectId ?: 'no project', 60),
             row.deadlineDate?.toString() ?: 'none',
             row.classification.modeLabel(),
             row.displayPriority(),
             "${row.reason}${conflict}".toString()]
        }
        int count = rows.size()
        [MessageSections.table('deadline-risk',
            "Deadline risk: ${count} ${count == 1 ? 'task needs' : 'tasks need'} a decision",
            ['#', 'Task', 'Project', 'Deadline', 'Policy', 'Priority', 'Reason'], rows),
         MessageSections.text(null, [
             'A warning describes this proposal. It is not proof that no feasible plan exists.',
             'Reply in this thread to change a Deadline or raise priority, for example:',
             '1 elevate to P2', 'change deadline to Dec 5 for 2', '3 push back two weeks'])]
    }

    private Map changesSection(Plan plan, List<PlanChange> proposed, Map<String, Task> tasks) {
        if (!proposed) {
            return MessageSections.text('Proposed changes: none', [])
        }
        Map<String, Integer> counts = [:]
        List entries = proposed.collect { PlanChange c ->
            String category = changeCategory(plan, c)
            counts[category] = (counts[category] ?: 0) + 1
            String current = fmtWhen(c.previousStart, c.previousEnd)
            String next = fmtWhen(c.newStart, c.newEnd)
            String times = current && next ? "now ${current} → proposed ${next}"
                : next ? "proposed ${next}" : current ? "now ${current}" : 'no time'
            String tag = CHANGE_TAGS[category] ? " [${CHANGE_TAGS[category]}]" : ''
            ['- ', taskSpan(c.taskId, tasks[c.taskId]?.content ?: singleTaskBlockTitle(plan, c.taskId)),
             " — ${c.type ?: 'change'}: ${times}${c.reason ? ' — ' + c.reason : ''}${tag}".toString()]
        }
        String breakdown = CHANGE_LABELS.findAll { counts[it.key] }.collect { "${counts[it.key]} ${it.value}" }.join(', ')
        MessageSections.text("Proposed changes: ${proposed.size()} — ${breakdown}", entries)
    }

    /** A block is named by its title; each member task is the link. */
    private List blockSpans(ScheduledBlock b, Map<String, Task> tasks) {
        if (b.taskIds.size() == 1) {
            return [taskSpan(b.taskIds[0], b.title)]
        }
        List spans = ["${b.title}: ".toString()]
        b.taskIds.eachWithIndex { String id, int index ->
            if (index > 0) spans << ', '
            spans << taskSpan(id, tasks[id]?.content)
        }
        spans
    }

    private static String singleTaskBlockTitle(Plan plan, String taskId) {
        plan.scheduledBlocks.find { it.taskIds == [taskId] }?.title
    }

    /** The task's title as a link to the task. The task id is never the visible label. */
    private static Map taskSpan(String taskId, String title) {
        String url = null
        try {
            url = taskId ? LifecycleSupport.taskLink(taskId) : null
        } catch (IllegalArgumentException ignored) {
            // An id that cannot form a safe link is shown by title only.
        }
        MessageSections.link(bounded(title?.trim() ?: 'Untitled task', 120), url)
    }

    private static String bounded(String text, int max) {
        text.length() <= max ? text : text.substring(0, max - 1) + '…'
    }

    private static String countOf(int count, String noun) {
        "${count} ${noun}${count == 1 ? '' : 's'}"
    }

    private static boolean isKeep(PlanChange change) {
        change.type == 'keep' || change.type == 'kept'
    }

    private static void requireNow(Instant now) {
        if (now == null) {
            throw new IllegalArgumentException('now Instant is required (no implicit system clock)')
        }
    }

    private Message renderSummary(Plan plan, String kind, String label, Duration horizon, Instant now,
                                  DeliveryContext delivery = null) {
        requireNow(now)
        if (plan == null) {
            throw new IllegalArgumentException('plan is required')
        }
        Proposal proposal = Proposal.fromPlan(plan)
        String hash = proposal.planHash
        LocalDate today = now.atZone(zone).toLocalDate()
        LocalDate horizonEnd = horizon != null ? today.plusDays(Math.max(0L, horizon.toDays())) : null

        List<ScheduledBlock> blocks = plan.scheduledBlocks
        if (horizonEnd != null) {
            blocks = blocks.findAll { b ->
                LocalDate d = b.start.atZone(zone).toLocalDate()
                !d.isBefore(today) && d.isBefore(horizonEnd)
            }
        }

        StringBuilder sb = new StringBuilder()
        if (kind == KIND_DAILY) {
            sb << "Today's feasible plan\n"
        } else if (kind == KIND_WEEKLY) {
            sb << "Weekly plan summary\n"
        } else {
            sb << "Medium-horizon plan summary\n"
        }

        long capacityMinutes = sumBlockMinutes(blocks)
        sb << "Available focus capacity: ${formatDurationMinutes(capacityMinutes)}\n"
        if (horizon != null) {
            sb << "Horizon: ${today} → ${horizonEnd} (${zone.id})\n"
        }
        sb << "Timezone: ${zone.id}\n"
        sb << "\n"

        sb << "Scheduled:\n"
        if (!blocks) {
            sb << "- _(none)_\n"
        } else {
            blocks.toSorted { a, b -> a.start <=> b.start }.each { ScheduledBlock b ->
                sb << "- ${fmtRange(b.start, b.end)} — ${b.title}"
                if (b.frozen) sb << ' [frozen]'
                if (b.manualOverride) sb << ' [manual]'
                if (b.focusBlock) sb << ' [focus]'
                sb << '\n'
            }
        }
        sb << '\n'

        // Unscheduled within view
        List<UnscheduledTask> unsched = plan.unscheduled ?: []
        sb << "Unscheduled: ${unsched.size()}\n"
        unsched.each { UnscheduledTask u ->
            sb << "- ${u.task.content} (`${u.task.id}`): ${u.reason}"
            if (u.code) sb << " [${u.code}]"
            sb << '\n'
        }
        sb << '\n'

        // Changes with safe vs approval-required distinction
        appendChangesSection(sb, plan)

        // Capacity / weather notes from metrics + explanations
        appendNotes(sb, plan)

        // Aggregation for weekly/medium
        if (kind == KIND_WEEKLY || kind == KIND_MEDIUM) {
            appendAggregation(sb, plan, today, horizonEnd)
        }

        DeadlineRiskInventory risks = deadlineRisks(plan, now)
        appendProposalFooter(sb, plan, proposal, hash, now)

        String subject
        if (kind == KIND_DAILY) {
            subject = "Daily plan — ${today.format(DateTimeFormatter.ofPattern('EEE MMM d').withLocale(Locale.US))}"
        } else if (kind == KIND_WEEKLY) {
            subject = "Weekly plan summary"
        } else {
            subject = "Medium-horizon plan summary"
        }

        String contentKey = contentIdentityKey(plan, kind, destination, horizonLabel(horizon))
        String deliveryKey = deliveryIdempotencyKey(plan, kind, destination, horizon, delivery, null)
        return Message.builder()
            .kind(kind)
            .subject(subject)
            .body(sb.toString())
            .destination(destination)
            .planId(plan.id)
            .planVersion(plan.version)
            .planHash(hash)
            .proposalId(proposal.id)
            .idempotencyKey(deliveryKey)
            .createdAt(now)
            .metadata([
                horizon      : horizon?.toString(),
                horizonDays  : horizon != null ? horizon.toDays() : null,
                rangeStart   : today?.toString(),
                rangeEnd     : horizonEnd?.toString(),
                zone         : zone.id,
                blockCount   : blocks.size(),
                unscheduled  : unsched.size(),
                generatedAt  : now.toString(),
                planCreatedAt: plan.createdAt?.toString(),
                contentKey   : contentKey,
                scheduleId   : delivery?.scheduleId ?: ScheduleOccurrence.MANUAL_SCHEDULE_ID,
                occurrenceKey: delivery?.occurrenceKey ?: ScheduleOccurrence.MANUAL_OCCURRENCE,
                deadlineRisks: risks?.rows?.collect { it.toMap(zone) + [policyIdentity: risks.policyIdentity] } ?: [],
                deadlinePolicyIdentity: risks?.policyIdentity
            ])
            .build()
    }

    private DeadlineRiskInventory deadlineRisks(Plan plan, Instant now) {
        if (deadlinePolicy == null || plan == null) return null
        Instant horizonEnd = plan.slots ? plan.slots.collect { it.end }.max() : null
        DeadlineRiskInventory.derive(plan, deadlinePolicy, now, horizonEnd)
    }

    private void appendChangesSection(StringBuilder sb, Plan plan) {
        List<PlanChange> changes = plan.changes ?: []
        List<PlanChange> safe = []
        List<PlanChange> approvalRequired = []
        List<PlanChange> frozenOrManual = []
        List<PlanChange> weatherDriven = []
        changes.each { PlanChange c ->
            String category = changeCategory(plan, c)
            if (category == CHANGE_PROTECTED) {
                frozenOrManual << c
            } else if (category == CHANGE_APPROVAL) {
                approvalRequired << c
            } else if (category == CHANGE_WEATHER) {
                weatherDriven << c
            } else {
                safe << c
            }
        }
        sb << "Changes:\n"
        if (!changes) {
            sb << "- _(none)_\n"
        } else {
            sb << "Safe (apply-safe eligible): ${safe.size()}\n"
            safe.each { sb << "  - ${formatChange(it)}\n" }
            sb << "Approval required: ${approvalRequired.size()}\n"
            approvalRequired.each { sb << "  - ${formatChange(it)} [approval-required]\n" }
            sb << "Frozen/manual (protected): ${frozenOrManual.size()}\n"
            frozenOrManual.each { sb << "  - ${formatChange(it)} [protected]\n" }
            sb << "Weather-driven: ${weatherDriven.size()}\n"
            weatherDriven.each { sb << "  - ${formatChange(it)} [weather]\n" }
        }
        sb << '\n'
    }

    /** Safe versus approval-required distinction shared by summaries and proposals. */
    private static String changeCategory(Plan plan, PlanChange c) {
        List<ScheduledBlock> blocks = plan.scheduledBlocks.findAll {
            (c.taskId && it.taskIds.contains(c.taskId)) || c.metadata?.focusBlockId == it.id
        }
        if (blocks.any { it.frozen || it.manualOverride }) return CHANGE_PROTECTED
        if (blocks.any { it.metadata?.approvalRequired?.toString() == 'true' } ||
            plan.changes.any { other -> other.metadata?.approvalRequired?.toString() == 'true' &&
                (other.id == c.id || (c.taskId && other.taskId == c.taskId) ||
                    blocks.any { it.taskIds.contains(other.taskId) || other.metadata?.focusBlockId == it.id }) }) {
            return CHANGE_APPROVAL
        }
        if (c.metadata?.weather != null || (c.reason ?: '').toLowerCase(Locale.ROOT).contains('weather')) {
            return CHANGE_WEATHER
        }
        return CHANGE_SAFE
    }

    private String formatChange(PlanChange c) {
        String t = c.type ?: 'change'
        String task = c.taskId ?: '?'
        String when = c.newStart != null ? fmtHuman(c.newStart) : ''
        String reason = c.reason ?: ''
        "${t} ${task}${when ? ' @ ' + when : ''}${reason ? ' — ' + reason : ''}"
    }

    private void appendNotes(StringBuilder sb, Plan plan) {
        sb << "Notes:\n"
        List<String> notes = noteLines(plan)
        if (!notes) {
            sb << "- _(none)_\n"
        }
        notes.each { sb << it << '\n' }
        sb << '\n'
    }

    /** Capacity / weather notes from metrics + explanations. */
    private static List<String> noteLines(Plan plan) {
        List<String> notes = []
        if (plan.metrics) {
            def cap = plan.metrics.availableCapacityMinutes ?: plan.metrics.capacityMinutes
            if (cap != null) {
                notes << "- Capacity metric: ${formatDurationMinutes(cap as long)}".toString()
            }
            def weatherTs = plan.metrics.forecastRetrievedAt ?: plan.metrics.weatherRetrievedAt
            if (weatherTs != null) {
                notes << "- Forecast retrieved: ${weatherTs}".toString()
            }
            def issued = plan.metrics.forecastIssuedAt ?: plan.metrics.weatherIssuedAt
            if (issued != null) {
                notes << "- Forecast issued: ${issued}".toString()
            }
        }
        plan.explanations?.each { ex ->
            if (ex.code?.toString()?.toLowerCase(Locale.ROOT)?.contains('weather') ||
                ex.code?.toString()?.toLowerCase(Locale.ROOT)?.contains('capacity') ||
                ex.code?.toString()?.toLowerCase(Locale.ROOT)?.contains('risk') ||
                ex.code == TaskTimeConstraints.PROTECTED_CONFLICT) {
                notes << "- [${ex.code}] ${ex.message}".toString()
            }
        }
        notes
    }

    private void appendAggregation(StringBuilder sb, Plan plan, LocalDate start, LocalDate end) {
        sb << "Demand / capacity by day:\n"
        sb << "Assumptions: working from stored scheduled blocks only; range ${start} → ${end} (${zone.id}).\n"
        Map<LocalDate, Long> byDay = new TreeMap<>()
        plan.scheduledBlocks.each { ScheduledBlock b ->
            LocalDate d = b.start.atZone(zone).toLocalDate()
            if (end != null && (d.isBefore(start) || !d.isBefore(end))) {
                return
            }
            long mins = Duration.between(b.start, b.end).toMinutes()
            byDay[d] = (byDay[d] ?: 0L) + mins
        }
        if (!byDay) {
            sb << "- _(no scheduled demand in range)_\n"
        } else {
            byDay.each { d, mins ->
                sb << "- ${d.format(HUMAN_DATE)}: ${formatDurationMinutes(mins)} scheduled\n"
            }
        }
        // Risk aggregation within risk window
        long riskCount = plan.unscheduled?.count { isRisk(it) && isWithinRiskWindow(it, start.atStartOfDay(zone).toInstant()) } ?: 0L
        sb << "Capacity-risk items: ${riskCount}\n"
        sb << '\n'
    }

    private void appendProposalFooter(StringBuilder sb, Plan plan, Proposal proposal, String hash, Instant now) {
        sb << "---\n"
        identityLines(plan, proposal, hash, now).each { sb << it << '\n' }
        sb << "\nStructured actions:\n"
        actionLines(proposal, hash).each { sb << it << '\n' }
    }

    private List<String> identityLines(Plan plan, Proposal proposal, String hash, Instant now) {
        List<String> lines = [
            "Proposal: ${proposal.id}".toString(),
            "Plan id: ${plan.id}".toString(),
            "Plan version: ${plan.version}".toString(),
            "Plan hash: ${hash}".toString(),
            "Mode: ${plan.mode}".toString(),
            "Plan generated: ${plan.createdAt} (ISO) / ${fmtHuman(plan.createdAt)}".toString(),
            "Message generated: ${now} (ISO) / ${fmtHuman(now)}".toString()
        ]
        if (plan.metrics?.forecastRetrievedAt) {
            lines << "Forecast timestamp: ${plan.metrics.forecastRetrievedAt}".toString()
        }
        lines
    }

    private static List<String> actionLines(Proposal proposal, String hash) {
        String hp = hash.length() >= 12 ? hash.substring(0, 12) : hash
        ["- approve ${proposal.id} ${hp}".toString(),
         "- reject ${proposal.id} ${hp} <reason>".toString(),
         "- apply-safe ${proposal.id} ${hp}".toString()]
    }

    static boolean isRisk(UnscheduledTask u) {
        if (u == null) {
            return false
        }
        String code = (u.code ?: '').toLowerCase(Locale.ROOT)
        String reason = (u.reason ?: '').toLowerCase(Locale.ROOT)
        return code.contains('risk') || code.contains('deadline') || code.contains('capacity') ||
            code.contains('weather') || code.contains('infeasible') ||
            reason.contains('deadline') || reason.contains('capacity') ||
            reason.contains('no slot') || reason.contains('weather') || reason.contains('infeasible')
    }

    static List<String> extractAlternatives(UnscheduledTask risk) {
        List<String> out = []
        def meta = risk?.metadata ?: [:]
        def alts = meta.alternatives ?: meta.alternativeOptions ?: meta.replacements
        if (alts instanceof Collection) {
            alts.each { a ->
                if (a instanceof Map) {
                    String title = a.title ?: a.content ?: a.taskId ?: a.id
                    String when = a.start ?: a.slot ?: a.window
                    String s = title?.toString() ?: 'option'
                    if (when) {
                        s += " @ ${when}"
                    }
                    if (a.reason) {
                        s += " (${a.reason})"
                    }
                    out << s
                } else if (a != null) {
                    out << a.toString()
                }
            }
        }
        def replacement = meta.replacementTaskId ?: meta.replacement
        if (replacement && out.isEmpty()) {
            out << "replacement: ${replacement}"
        }
        return out
    }

    /**
     * Renderer content identity only (plan/kind/destination/extra). Stable across clock ticks.
     * Not sufficient alone for recurring scheduled delivery — use {@link #deliveryIdempotencyKey}.
     */
    static String contentIdentityKey(Plan plan, String kind, String destination, String extra = null) {
        String hash = PlanHash.compute(plan)
        String raw = "${plan.id}|${plan.version}|${hash}|${kind}|${destination}|${extra ?: ''}"
        return "content-${kind}-${sha256Hex(raw).substring(0, 24)}"
    }

    /**
     * @deprecated Use {@link #contentIdentityKey} for content identity or
     * {@link #deliveryIdempotencyKey} for scheduled delivery. Kept as alias of content identity
     * for backward-compatible call sites that do not pass occurrence context.
     */
    static String idempotencyKey(Plan plan, String kind, String destination, String extra = null) {
        // Historical name: content-only key. Scheduled paths must use deliveryIdempotencyKey.
        String hash = PlanHash.compute(plan)
        String raw = "${plan.id}|${plan.version}|${hash}|${kind}|${destination}|${extra ?: ''}"
        return "msg-${kind}-${sha256Hex(raw).substring(0, 24)}"
    }

    /**
     * Full delivery idempotency key: plan semantic identity + kind + destination + horizon +
     * schedule identity + occurrence key (+ optional risk task/alert id).
     * Manual/direct renders (null delivery) use stable manual schedule/occurrence tokens —
     * no silent clock nondeterminism.
     */
    static String deliveryIdempotencyKey(Plan plan, String kind, String destination, Duration horizon,
                                         DeliveryContext delivery, String alertIdentity = null) {
        String hash = PlanHash.compute(plan)
        String sid = delivery?.scheduleId ?: ScheduleOccurrence.MANUAL_SCHEDULE_ID
        String occ = delivery?.occurrenceKey ?: ScheduleOccurrence.MANUAL_OCCURRENCE
        String dest = destination ?: ''
        String hLabel = horizonLabel(horizon)
        String thread = delivery?.threadId ?: ''
        String alert = alertIdentity ?: ''
        String raw = "${plan.id}|${plan.version}|${hash}|${kind}|${dest}|${thread}|${hLabel}|${sid}|${occ}|${alert}"
        return "msg-${kind}-${sha256Hex(raw).substring(0, 24)}"
    }

    private static String sha256Hex(String raw) {
        MessageDigest md = MessageDigest.getInstance('SHA-256')
        byte[] dig = md.digest(raw.getBytes(StandardCharsets.UTF_8))
        return dig.collect { String.format('%02x', it & 0xff) }.join()
    }

    /**
     * Explicit delivery/occurrence context. Separates content identity from occurrence idempotency.
     */
    static final class DeliveryContext {
        final String scheduleId
        final String occurrenceKey
        final String threadId

        DeliveryContext(String scheduleId, String occurrenceKey, String threadId = null) {
            this.scheduleId = scheduleId ?: ScheduleOccurrence.MANUAL_SCHEDULE_ID
            this.occurrenceKey = occurrenceKey ?: ScheduleOccurrence.MANUAL_OCCURRENCE
            this.threadId = threadId
        }

        static DeliveryContext manual(String correlation = null) {
            new DeliveryContext(ScheduleOccurrence.MANUAL_SCHEDULE_ID,
                correlation ?: ScheduleOccurrence.MANUAL_OCCURRENCE, null)
        }
    }

    private static String horizonLabel(Duration horizon) {
        if (horizon == null) {
            return 'all'
        }
        return "P${horizon.toDays()}D"
    }

    private static long sumBlockMinutes(List<ScheduledBlock> blocks) {
        long total = 0L
        blocks?.each { total += Duration.between(it.start, it.end).toMinutes() }
        return total
    }

    private static String formatDurationMinutes(long minutes) {
        if (minutes < 0) {
            minutes = 0
        }
        long h = minutes / 60
        long m = minutes % 60
        if (h > 0 && m > 0) {
            return "${h}h ${m}m"
        }
        if (h > 0) {
            return "${h}h"
        }
        return "${m}m"
    }

    private String fmtHuman(Instant instant) {
        if (instant == null) {
            return ''
        }
        return HUMAN_DATETIME.format(instant.atZone(zone))
    }

    /** Day and time of a placement; a placement without a known end shows its start only. */
    private String fmtWhen(Instant start, Instant end) {
        if (start == null) {
            return ''
        }
        end != null ? fmtRange(start, end)
            : "${HUMAN_DATE.format(start.atZone(zone))} ${HUMAN_TIME.format(start.atZone(zone))}"
    }

    private String fmtRange(Instant start, Instant end) {
        if (start == null) {
            return ''
        }
        String a = HUMAN_TIME.format(start.atZone(zone))
        if (end == null) {
            return a
        }
        String b = HUMAN_TIME.format(end.atZone(zone))
        String day = HUMAN_DATE.format(start.atZone(zone))
        return "${day} ${a}–${b}"
    }
}

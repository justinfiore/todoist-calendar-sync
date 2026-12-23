package todoistcaldavsync.planner.messaging

import spock.lang.Specification
import todoistcaldavsync.planner.domain.Plan
import todoistcaldavsync.planner.domain.PlanChange
import todoistcaldavsync.planner.domain.PlanHash
import todoistcaldavsync.planner.domain.Proposal
import todoistcaldavsync.planner.domain.ScheduledBlock
import todoistcaldavsync.planner.domain.Task
import todoistcaldavsync.planner.domain.UnscheduledTask
import todoistcaldavsync.planner.scheduling.DeadlinePolicy
import todoistcaldavsync.planner.state.PlanStore

import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

class MessageRendererSpec extends Specification {

    ZoneId zone = ZoneId.of('America/New_York')
    Instant now = Instant.parse('2026-08-07T14:00:00Z') // 10:00 AM EDT

    def cleanupDirs = []

    def cleanup() {
        cleanupDirs.each { Files.walk(it).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
    }

    private Task task(String id, String content, Instant deadline = null, long mins = 60) {
        Task.builder()
            .id(id)
            .content(content)
            .priority(1)
            .deadline(deadline)
            .effectiveDuration(Duration.ofMinutes(mins))
            .durationSource('test')
            .build()
    }

    private Plan fixturePlan() {
        def t1 = task('t-scouts', 'Scouts focus block', null, 60)
        def t2 = task('t-phone', 'Phone/admin', null, 20)
        def t3 = task('t-deck', 'Paint the Deck',
            LocalDateTime.of(2026, 8, 12, 17, 0).atZone(zone).toInstant(), 120)
        Instant s1 = LocalDateTime.of(2026, 8, 7, 8, 0).atZone(zone).toInstant()
        Instant s2 = LocalDateTime.of(2026, 8, 7, 12, 15).atZone(zone).toInstant()
        Instant s3 = LocalDateTime.of(2026, 8, 7, 20, 0).atZone(zone).toInstant()
        def b1 = ScheduledBlock.builder().id('b1').start(s1).end(s1 + Duration.ofHours(1))
            .taskIds(['t-scouts']).title('Scouts focus block').reason('deadline').build()
        def b2 = ScheduledBlock.builder().id('b2').start(s2).end(s2 + Duration.ofMinutes(20))
            .taskIds(['t-phone']).title('Phone/admin').reason('context').build()
        def b3 = ScheduledBlock.builder().id('b3').start(s3).end(s3 + Duration.ofMinutes(45))
            .taskIds(['t-ai']).title('AI project review').reason('batch').frozen(true).build()
        def unsched = new UnscheduledTask(t3,
            'Paint the Deck has five days remaining, but no weather-safe slot is currently available.',
            'weather_infeasible',
            [alternatives: [
                [title: 'Sand porch rails', start: '2026-08-08T14:00:00Z', reason: 'indoor'],
                [title: 'Order paint supplies', reason: 'prep']
            ]])
        def changeSafe = PlanChange.builder().id('c1').type('add').taskId('t-phone')
            .newStart(s2).reason('scheduled in preferred window').build()
        def changeAppr = PlanChange.builder().id('c2').type('move').taskId('t-scouts')
            .previousStart(s1 - Duration.ofDays(1)).newStart(s1)
            .reason('moved within approval horizon')
            .metadata([approvalRequired: true, approvalReason: 'within_horizon']).build()
        Plan.builder()
            .id('plan-day-1')
            .version(2)
            .createdAt(Instant.parse('2026-08-07T10:00:00Z'))
            .mode('approval_required')
            .tasks([t1, t2, t3])
            .scheduledBlocks([b1, b2, b3])
            .unscheduled([unsched])
            .changes([changeSafe, changeAppr])
            .metrics([availableCapacityMinutes: 135, forecastRetrievedAt: '2026-08-07T09:00:00Z'])
            .build()
    }

    def 'review eligibility includes every matching protected block and shared block approval flag'() {
        given:
        def at = now.plusSeconds(3600)
        def blocks = [
            ScheduledBlock.builder().id('ordinary').taskIds(['a']).title('Part one').start(at).end(at.plusSeconds(600)).build(),
            ScheduledBlock.builder().id('protected').taskIds(['a']).title('Part two').start(at.plusSeconds(600)).end(at.plusSeconds(1200)).frozen(true).build(),
            ScheduledBlock.builder().id('shared').taskIds(['b']).title('Needs approval').start(at.plusSeconds(1200)).end(at.plusSeconds(1800)).metadata([approvalRequired: true]).build()]
        def changes = ['a', 'b'].collect { id -> PlanChange.builder().id('change-' + id).taskId(id).type('move')
            .newStart(at).newEnd(at.plusSeconds(600)).reason('stored move').build() }
        def plan = Plan.builder().id('eligibility').version(1).createdAt(now).scheduledBlocks(blocks).changes(changes).build()

        when:
        def message = new MessageRenderer(zone, 'C123').renderProposal(plan, now, 'daily', Duration.ofDays(1))

        then:
        message.metadata.reviewFacts.safeCount == 0
        message.metadata.reviewFacts.changes*.eligibility == ['frozen/manual (protected)', 'approval required']
        message.planHash == PlanHash.compute(plan)
    }

    def "daily summary uses 12-hour AM/PM and stored plan fields"() {
        given:
        def plan = fixturePlan()
        def r = new MessageRenderer(zone, '#planner-test')

        when:
        def msg = r.renderDailySummary(plan, now)

        then:
        msg.kind == MessageRenderer.KIND_DAILY
        msg.body.contains("Today's feasible plan")
        msg.body.contains('8:00 AM')
        msg.body.contains('9:00 AM')
        msg.body.contains('12:15 PM')
        msg.body.contains('8:00 PM')
        msg.body.contains('Scouts focus block')
        msg.body.contains('Phone/admin')
        msg.body.contains('AI project review')
        msg.body.contains('[frozen]')
        msg.body.contains('Paint the Deck')
        msg.body.contains('plan-day-1')
        msg.body.contains('Plan version: 2')
        msg.body.contains('approval_required')
        msg.body.contains('Safe (apply-safe eligible)')
        msg.body.contains('Approval required')
        msg.body.contains('[approval-required]')
        msg.body.contains('Frozen/manual')
        msg.planHash == PlanHash.compute(plan)
        msg.proposalId == Proposal.fromPlan(plan).id
        msg.body.contains(msg.proposalId)
        msg.body.contains('approve ')
        msg.body.contains('2026-08-07T10:00:00Z')
        !msg.body.toLowerCase().contains('xoxb-')
        !msg.body.toLowerCase().contains('secret')
        msg.metadata.zone == 'America/New_York'
    }

    def "weekly and medium summaries aggregate demand with assumptions"() {
        given:
        def plan = fixturePlan()
        def r = new MessageRenderer(zone, '#planner-test')

        when:
        def weekly = r.renderWeeklySummary(plan, now)
        def medium = r.renderMediumHorizonSummary(plan, now)

        then:
        weekly.kind == MessageRenderer.KIND_WEEKLY
        weekly.body.contains('Weekly plan summary')
        weekly.body.contains('Demand / capacity by day')
        weekly.body.contains('Assumptions:')
        medium.kind == MessageRenderer.KIND_MEDIUM
        medium.body.contains('Medium-horizon')
        medium.body.contains('Capacity-risk items:')
    }

    def "horizon override changes included blocks and displayed range"() {
        given:
        Instant d0 = LocalDateTime.of(2026, 8, 7, 9, 0).atZone(zone).toInstant()
        Instant d5 = LocalDateTime.of(2026, 8, 12, 9, 0).atZone(zone).toInstant()
        Instant d20 = LocalDateTime.of(2026, 8, 27, 9, 0).atZone(zone).toInstant()
        def plan = Plan.builder().id('p-h').version(1).createdAt(now).mode('preview')
            .scheduledBlocks([
                ScheduledBlock.builder().id('b0').start(d0).end(d0 + Duration.ofHours(1))
                    .taskIds(['a']).title('Near').reason('x').build(),
                ScheduledBlock.builder().id('b5').start(d5).end(d5 + Duration.ofHours(1))
                    .taskIds(['b']).title('Mid').reason('x').build(),
                ScheduledBlock.builder().id('b20').start(d20).end(d20 + Duration.ofHours(1))
                    .taskIds(['c']).title('Far').reason('x').build()
            ]).build()
        def r = new MessageRenderer(zone, '#h')

        when:
        def shortH = r.renderWeeklySummary(plan, now, Duration.ofDays(3))
        def longH = r.renderWeeklySummary(plan, now, Duration.ofDays(30))

        then:
        shortH.body.contains('Near')
        !shortH.body.contains('Mid')
        !shortH.body.contains('Far')
        shortH.metadata.horizonDays == 3L || shortH.body.contains('2026-08-10')
        longH.body.contains('Near')
        longH.body.contains('Mid')
        longH.body.contains('Far')
        longH.metadata.blockCount == 3
        shortH.metadata.blockCount == 1
    }

    def "capacity-risk alert includes task deadline reason alternatives"() {
        given:
        def plan = fixturePlan()
        def r = new MessageRenderer(zone, '#alerts', 14)
        def risk = plan.unscheduled[0]

        when:
        def msg = r.renderCapacityRiskAlert(plan, risk, now)

        then:
        msg.kind == MessageRenderer.KIND_RISK
        msg.body.contains('Capacity-risk alert')
        msg.body.contains('t-deck')
        msg.body.contains('Paint the Deck')
        msg.body.contains('Deadline:')
        msg.body.contains('Estimated duration: 2h')
        msg.body.contains('Reason code: weather_infeasible')
        msg.body.contains('no weather-safe slot')
        msg.body.contains('Alternatives:')
        msg.body.contains('Sand porch rails')
        msg.body.contains('Order paint supplies')
        msg.idempotencyKey.contains('capacity_risk')
    }

    def "riskDeadlineDays boundary overdue beyond and no-deadline"() {
        given:
        // now = 2026-08-07 10:00 ET
        def overdue = task('t-over', 'Overdue', Instant.parse('2026-08-01T12:00:00Z'), 30)
        def boundary = task('t-bound', 'Boundary',
            LocalDateTime.of(2026, 8, 12, 23, 59).atZone(zone).toInstant(), 30) // +5 days local
        def justOutside = task('t-out', 'Outside',
            LocalDateTime.of(2026, 8, 13, 0, 1).atZone(zone).toInstant(), 30) // +6 days
        def noDl = task('t-none', 'No deadline', null, 30)
        def risks = [
            new UnscheduledTask(overdue, 'past deadline', 'deadline_risk', [:]),
            new UnscheduledTask(boundary, 'at window end', 'deadline_risk', [:]),
            new UnscheduledTask(justOutside, 'beyond window', 'deadline_risk', [:]),
            new UnscheduledTask(noDl, 'capacity risk no dl', 'capacity_risk', [:])
        ]
        def plan = Plan.builder().id('p-risk').version(1).createdAt(now).mode('preview')
            .unscheduled(risks).build()
        def r = new MessageRenderer(zone, '#a', 5)

        when:
        def msgs = r.renderCapacityRiskAlerts(plan, now)
        def ids = msgs.collect { it.metadata.taskId }

        then:
        ids.contains('t-over')
        ids.contains('t-bound')
        !ids.contains('t-out')
        !ids.contains('t-none')
        r.isWithinRiskWindow(risks[0], now)
        r.isWithinRiskWindow(risks[1], now)
        !r.isWithinRiskWindow(risks[2], now)
        !r.isWithinRiskWindow(risks[3], now)
    }

    def "capacity-risk alert shows explicit none when no alternatives"() {
        given:
        def t = task('t-x', 'Impossible', Instant.parse('2026-08-10T00:00:00Z'), 30)
        def u = new UnscheduledTask(t, 'no slot before deadline', 'deadline_risk', [:])
        def plan = Plan.builder().id('p').version(1).createdAt(now).mode('preview')
            .unscheduled([u]).build()
        def r = new MessageRenderer(zone)

        when:
        def msg = r.renderCapacityRiskAlert(plan, u, now)

        then:
        msg.body.contains('Alternatives:')
        msg.body.contains('_(none)_')
    }

    /**
     * One task moves, one is added, one cannot be scheduled, and two placements already on the
     * calendar are kept. The moved task now finishes after its Deadline.
     */
    private Plan proposalPlan() {
        Instant reportDeadline = LocalDateTime.of(2026, 8, 10, 17, 0).atZone(zone).toInstant()
        def report = Task.builder().id('8001').content('Write report').projectName('Work').priority(3)
            .deadline(reportDeadline).effectiveDuration(Duration.ofHours(1)).durationSource('test').build()
        def phone = task('8002', 'Phone/admin', null, 20)
        def deck = Task.builder().id('8003').content('Paint the Deck').projectName('Home').priority(1)
            .deadline(LocalDateTime.of(2026, 8, 12, 17, 0).atZone(zone).toInstant())
            .effectiveDuration(Duration.ofHours(2)).durationSource('test').build()
        def gym = task('8004', 'Gym session')
        def reading = task('8005', 'Reading hour')
        Instant reportWas = LocalDateTime.of(2026, 8, 7, 8, 0).atZone(zone).toInstant()
        Instant reportNew = LocalDateTime.of(2026, 8, 11, 14, 0).atZone(zone).toInstant()
        Instant phoneNew = LocalDateTime.of(2026, 8, 7, 12, 15).atZone(zone).toInstant()
        Instant gymAt = LocalDateTime.of(2026, 8, 8, 7, 0).atZone(zone).toInstant()
        Instant readingAt = LocalDateTime.of(2026, 8, 9, 20, 0).atZone(zone).toInstant()
        Closure<ScheduledBlock> block = { String id, String title, Instant start, long mins, boolean current ->
            ScheduledBlock.builder().id("block-${id}").start(start).end(start + Duration.ofMinutes(mins))
                .taskIds([id]).title(title).manualOverride(current)
                .reason(current ? 'Reconciled current schedule; proposal does not authorize a move' : 'scheduled')
                .build()
        }
        Closure<PlanChange> keep = { String id, Instant start ->
            PlanChange.builder().id("chg-keep-${id}").type('keep').taskId(id).previousStart(start)
                .previousEnd(start + Duration.ofHours(1)).newStart(start).newEnd(start + Duration.ofHours(1))
                .reason('Reconciled current schedule; proposal does not authorize a move').build()
        }
        Plan.builder()
            .id('plan-proposal').version(1).createdAt(now).mode('approval_required')
            .tasks([report, phone, deck, gym, reading])
            .scheduledBlocks([
                block('8001', 'Write report', reportNew, 60, false),
                block('8002', 'Phone/admin', phoneNew, 20, false),
                block('8004', 'Gym session', gymAt, 60, true),
                block('8005', 'Reading hour', readingAt, 60, true)
            ])
            .unscheduled([new UnscheduledTask(deck, 'no weather-safe slot is available', 'weather_infeasible', [:])])
            .changes([
                keep('8004', gymAt),
                PlanChange.builder().id('chg-move-8001').type('move').taskId('8001')
                    .previousStart(reportWas).previousEnd(reportWas + Duration.ofHours(1))
                    .newStart(reportNew).newEnd(reportNew + Duration.ofHours(1))
                    .reason('morning is taken').metadata([approvalRequired: true]).build(),
                PlanChange.builder().id('chg-add-8002').type('add').taskId('8002')
                    .newStart(phoneNew).newEnd(phoneNew + Duration.ofMinutes(20))
                    .reason('fits the admin window').build(),
                keep('8005', readingAt)
            ])
            .build()
    }

    private MessageRenderer proposalRenderer() {
        new MessageRenderer(zone, '#planner-test', 5, new DeadlinePolicy('hard', null, null, 7, 7, 7, 7, zone))
    }

    private static List<String> lines(String body) {
        body.readLines()
    }

    def "an eight-day proposal starts with the run name and its window in the messaging timezone"() {
        when:
        def msg = proposalRenderer().renderProposal(proposalPlan(), now, 'eight-day', Duration.ofDays(8))

        then: 'now is Fri Aug 7 10:00 AM in New York, so the window ends on Sat Aug 15'
        lines(msg.body)[0] == 'Planning run eight-day · Fri Aug 7, 2026 – Sat Aug 15, 2026 (America/New_York)'
        msg.metadata.planningRun == 'eight-day'
        msg.metadata.rangeStart == '2026-08-07'
        msg.metadata.rangeEnd == '2026-08-15'

        and: 'the window is stated in the messaging timezone, not UTC'
        def late = Instant.parse('2026-08-08T02:30:00Z') // Fri Aug 7 10:30 PM in New York
        lines(proposalRenderer().renderProposal(proposalPlan(), late, 'eight-day', Duration.ofDays(8)).body)[0]
            .contains('Fri Aug 7, 2026 – Sat Aug 15, 2026')

        and: 'the sum of placed blocks is no longer reported as available capacity'
        !msg.body.contains('Available focus capacity')
    }

    def "a proposal that cannot name its run or window says so on the first line"() {
        expect:
        lines(proposalRenderer().renderProposal(proposalPlan(), now, runName, horizon).body)[0] == firstLine

        where:
        runName     | horizon            || firstLine
        null        | null               || 'Planning run not recorded · window not recorded'
        ' '         | Duration.ofDays(8) || 'Planning run not recorded · Fri Aug 7, 2026 – Sat Aug 15, 2026 (America/New_York)'
        'eight-day' | null               || 'Planning run eight-day · window not recorded'
    }

    def "the deadline-risk table is captioned with its count and gives each row its reason"() {
        given:
        def plan = proposalPlan()
        def renderer = proposalRenderer()

        when:
        def msg = renderer.renderProposal(plan, now, 'eight-day', Duration.ofDays(8))
        def table = msg.metadata.sections.find { it.kind == 'table' }
        def inventory = DeadlineRiskInventory.derive(plan,
            new DeadlinePolicy('hard', null, null, 7, 7, 7, 7, zone), now, null)

        then:
        table.id == 'deadline-risk'
        table.heading == 'Deadline risk: 2 tasks need a decision'
        table.columns == ['#', 'Task', 'Project', 'Deadline', 'Policy', 'Priority', 'Reason']
        table.rows == [
            ['1', [text: 'Write report', url: 'https://app.todoist.com/app/task/8001'], 'Work', '2026-08-10',
             'hard', 'P2', 'scheduled to finish after Deadline'],
            ['2', [text: 'Paint the Deck', url: 'https://app.todoist.com/app/task/8003'], 'Home', '2026-08-12',
             'hard', 'P4', 'unscheduled inside the warning window']
        ]

        and: 'row numbers are the inventory numbers the reply grammar resolves'
        table.rows.collect { [it[0] as int, it[1].url] } == inventory.rows.collect { [it.number, it.taskUrl()] }
        msg.metadata.deadlineRisks.collect { [it.number, it.taskId] } == [[1, '8001'], [2, '8003']]
        msg.body.contains('1 elevate to P2')
    }

    def "proposals omit unscheduled backlog but keep unscheduled deadline risks"() {
        given:
        def original = proposalPlan()
        def backlog = task('8006', 'Sort old photos')
        def plan = Plan.builder().id(original.id).version(original.version).createdAt(now).mode(original.mode)
            .tasks(original.tasks + backlog).scheduledBlocks(original.scheduledBlocks).changes(original.changes)
            .unscheduled(original.unscheduled + new UnscheduledTask(backlog, 'no room in this window', 'no_capacity', [:]))
            .build()

        when:
        def msg = proposalRenderer().renderProposal(plan, now, 'eight-day', Duration.ofDays(8))

        then:
        !msg.body.contains('Unscheduled:')
        !msg.body.contains('Sort old photos')
        !msg.body.contains('no weather-safe slot is available')
        !msg.metadata.sections.any { it.heading?.startsWith('Unscheduled') }
        msg.metadata.sections.find { it.kind == 'table' }.rows*.getAt(1)*.text == ['Write report', 'Paint the Deck']
        msg.metadata.unscheduled == 2
    }

    def "one task at risk is counted in the singular"() {
        given:
        def one = proposalPlan()
        def plan = Plan.builder().id(one.id).version(1).createdAt(now).mode(one.mode)
            .tasks(one.tasks.findAll { it.id != '8003' }).scheduledBlocks(one.scheduledBlocks)
            .changes(one.changes).build()

        expect:
        proposalRenderer().renderProposal(plan, now, 'eight-day', Duration.ofDays(8))
            .metadata.sections.find { it.kind == 'table' }.heading == 'Deadline risk: 1 task needs a decision'
    }

    def "proposed changes come before the schedule with the task title, its link, and both times"() {
        when:
        def msg = proposalRenderer().renderProposal(proposalPlan(), now, 'eight-day', Duration.ofDays(8))
        def body = msg.body
        def headings = msg.metadata.sections*.heading

        then: 'kept placements are not changes'
        body.contains('Proposed changes: 2 — 1 safe (apply-safe eligible), 1 approval required')
        headings.findIndexOf { it?.startsWith('Proposed changes') } <
            headings.findIndexOf { it?.startsWith('Proposed schedule') }
        body.indexOf('Proposed changes') < body.indexOf('Proposed schedule')

        and: 'the moved task shows its current and its proposed time'
        body.contains('- Write report <https://app.todoist.com/app/task/8001> — move: ' +
            'now Fri Aug 7 8:00 AM–9:00 AM → proposed Tue Aug 11 2:00 PM–3:00 PM — morning is taken [approval-required]')
        body.contains('- Phone/admin <https://app.todoist.com/app/task/8002> — add: ' +
            'proposed Fri Aug 7 12:15 PM–12:35 PM — fits the admin window')

        and: 'the schedule lists only what the proposal places'
        msg.metadata.sections.find { it.heading == 'Proposed schedule: 2 placements' }.entries == [
            ['- Fri Aug 7 12:15 PM–12:35 PM — ', [text: 'Phone/admin', url: 'https://app.todoist.com/app/task/8002']],
            ['- Tue Aug 11 2:00 PM–3:00 PM — ', [text: 'Write report', url: 'https://app.todoist.com/app/task/8001']]
        ]
    }

    def "every mention of a task links to it and no task id is a visible label"() {
        when:
        def msg = proposalRenderer().renderProposal(proposalPlan(), now, 'eight-day', Duration.ofDays(8))
        List<Map> links = msg.metadata.sections.collectMany { Map section ->
            (section.kind == 'table' ? section.rows : section.entries).flatten().findAll { it instanceof Map }
        }
        // The plan and proposal identifiers that close the message are not task labels.
        String visible = msg.metadata.sections.dropRight(2).collect { Map section ->
            ([section.heading] + (section.kind == 'table' ? section.rows : section.entries).flatten()
                .collect { it instanceof Map ? it.text : it }).join(' ')
        }.join(' ')

        then: 'the report is in the risk table, the changes, and the schedule, with one link target'
        links.findAll { it.text == 'Write report' }*.url == ['https://app.todoist.com/app/task/8001'] * 3
        links.find { it.text == 'Paint the Deck' }.url == 'https://app.todoist.com/app/task/8003'
        links.every { it.url ==~ 'https://app.todoist.com/app/task/800[1-5]' }

        and:
        ['8001', '8002', '8003', '8004', '8005'].every { !visible.contains(it) }
    }

    def "a task the plan no longer carries is named by its placement, never by its id"() {
        given:
        Instant start = LocalDateTime.of(2026, 8, 7, 9, 0).atZone(zone).toInstant()
        def plan = Plan.builder().id('p-orphan').version(1).createdAt(now).mode('preview')
            .scheduledBlocks([ScheduledBlock.builder().id('b').start(start).end(start + Duration.ofHours(1))
                .taskIds(['9001']).title('Call the bank').reason('x').build()])
            .changes([
                PlanChange.builder().id('c1').type('add').taskId('9001').newStart(start).reason('fits').build(),
                PlanChange.builder().id('c2').type('add').taskId('9002').newStart(start).reason('fits').build()
            ]).build()

        when:
        def changes = new MessageRenderer(zone, '#x').renderProposal(plan, now, 'daily', Duration.ofDays(1))
            .metadata.sections.find { it.heading?.startsWith('Proposed changes') }.entries

        then:
        changes[0][1] == [text: 'Call the bank', url: 'https://app.todoist.com/app/task/9001']
        changes[0][2].contains('add: proposed Fri Aug 7 9:00 AM — fits')
        changes[1][1] == [text: 'Untitled task', url: 'https://app.todoist.com/app/task/9002']
    }

    def "placements the proposal does not change collapse to a count and are not called manual"() {
        when:
        def msg = proposalRenderer().renderProposal(proposalPlan(), now, 'eight-day', Duration.ofDays(8))
        def collapsed = msg.metadata.sections.find { it.heading?.startsWith('Already on the calendar') }

        then:
        collapsed.heading == 'Already on the calendar, not part of this proposal:'
        collapsed.entries == [['- 2 placements, not listed here']]
        !msg.body.contains('Gym session')
        !msg.body.contains('Reading hour')
        !msg.body.toLowerCase().contains('manual')
    }

    def "a proposal with nothing already on the calendar has no such section"() {
        given:
        def all = proposalPlan()
        def plan = Plan.builder().id(all.id).version(1).createdAt(now).mode(all.mode).tasks(all.tasks)
            .scheduledBlocks(all.scheduledBlocks.findAll { !it.manualOverride })
            .changes(all.changes.findAll { it.type != 'keep' }).build()

        expect:
        !proposalRenderer().renderProposal(plan, now, 'eight-day', Duration.ofDays(8)).body
            .contains('Already on the calendar')
    }

    def "a revised proposal still begins with its run and window, then names the iteration"() {
        when:
        def msg = proposalRenderer().renderProposal(proposalPlan(), now, 'eight-day', Duration.ofDays(8), null, 2)

        then:
        lines(msg.body)[0].startsWith('Planning run eight-day · Fri Aug 7, 2026')
        lines(msg.body)[1] == 'Revised proposal — iteration 2'
        lines(msg.body)[2] == "For Deadline changes, begin your reply with `proposal ${msg.proposalId}` on its own line, " +
            'followed by your numbered instructions.'
    }

    def "the approval grammar and the sections survive JSON persistence"() {
        given:
        def msg = proposalRenderer().renderProposal(proposalPlan(), now, 'eight-day', Duration.ofDays(8))
        String hp = msg.planHash.substring(0, 12)

        when:
        def restored = todoistcaldavsync.planner.domain.Message.fromMap(
            new groovy.json.JsonSlurper().parseText(groovy.json.JsonOutput.toJson(msg.toMap())) as Map)

        then:
        msg.body.contains("- approve ${msg.proposalId} ${hp}\n- reject ${msg.proposalId} ${hp} <reason>\n" +
            "- apply-safe ${msg.proposalId} ${hp}\n")
        restored.metadata.sections == msg.metadata.sections
        restored.payloadHash() == msg.payloadHash()
        MessageSections.plainText(restored.metadata.sections) == msg.body
    }

    def "renderer uses messaging zone not UTC for human times when planner would differ"() {
        given:
        // Block at 14:00 UTC = 10:00 AM ET
        Instant start = Instant.parse('2026-08-07T14:00:00Z')
        def plan = Plan.builder().id('p-tz').version(1).createdAt(now).mode('preview')
            .scheduledBlocks([
                ScheduledBlock.builder().id('b').start(start).end(start + Duration.ofHours(1))
                    .taskIds(['t']).title('TZ block').reason('x').build()
            ]).build()
        def ny = new MessageRenderer(ZoneId.of('America/New_York'), '#tz')
        def utc = new MessageRenderer(ZoneId.of('UTC'), '#tz')

        when:
        def nyMsg = ny.renderDailySummary(plan, now)
        def utcMsg = utc.renderDailySummary(plan, now)

        then:
        nyMsg.body.contains('10:00 AM')
        utcMsg.body.contains('2:00 PM')
        nyMsg.metadata.zone == 'America/New_York'
        utcMsg.metadata.zone == 'UTC'
    }

    def "persisted plan round-trip yields identical rendered output"() {
        given:
        def dir = Files.createTempDirectory('plan-msg-rt')
        cleanupDirs << dir
        def store = new PlanStore(dir)
        def plan = fixturePlan()
        store.save(plan)
        def reloaded = store.load(plan.id)
        def r = new MessageRenderer(zone, '#rt', 14)

        when:
        def a = r.renderDailySummary(plan, now)
        def b = r.renderDailySummary(reloaded, now)
        def ra = r.renderCapacityRiskAlert(plan, plan.unscheduled[0], now)
        def rb = r.renderCapacityRiskAlert(reloaded, reloaded.unscheduled[0], now)

        then:
        reloaded != null
        PlanHash.compute(plan) == PlanHash.compute(reloaded)
        a.body == b.body
        a.planHash == b.planHash
        a.proposalId == b.proposalId
        a.idempotencyKey == b.idempotencyKey
        ra.body == rb.body
    }

    def "idempotency key stable for same plan/kind/destination"() {
        given:
        def plan = fixturePlan()

        expect:
        MessageRenderer.idempotencyKey(plan, 'daily_summary', '#x', 'P1D') ==
            MessageRenderer.idempotencyKey(plan, 'daily_summary', '#x', 'P1D')
        MessageRenderer.idempotencyKey(plan, 'daily_summary', '#x', 'P1D') !=
            MessageRenderer.idempotencyKey(plan, 'weekly_summary', '#x', 'P7D')
    }

    def "content identity separate from occurrence delivery key"() {
        given:
        def plan = fixturePlan()
        def r = new MessageRenderer(zone, '#x')
        def ctx1 = new MessageRenderer.DeliveryContext('sid-aaa', 'd|2026-08-10|06:00')
        def ctx2 = new MessageRenderer.DeliveryContext('sid-aaa', 'd|2026-08-11|06:00')

        when:
        def m1 = r.renderDailySummary(plan, now, Duration.ofDays(1), ctx1)
        def m2 = r.renderDailySummary(plan, now, Duration.ofDays(1), ctx2)
        def manual = r.renderDailySummary(plan, now)

        then:
        m1.metadata.contentKey == m2.metadata.contentKey
        m1.idempotencyKey != m2.idempotencyKey
        manual.metadata.scheduleId == ScheduleOccurrence.MANUAL_SCHEDULE_ID
        manual.metadata.occurrenceKey == ScheduleOccurrence.MANUAL_OCCURRENCE
        MessageRenderer.deliveryIdempotencyKey(plan, 'daily_summary', '#x', Duration.ofDays(1), ctx1, null) ==
            m1.idempotencyKey
    }

    def "same plan and now yields identical createdAt content and idempotency; null now rejects"() {
        given:
        def plan = fixturePlan()
        def r = new MessageRenderer(zone, '#det')

        when:
        def a = r.renderDailySummary(plan, now)
        def b = r.renderDailySummary(plan, now)
        def w1 = r.renderWeeklySummary(plan, now)
        def w2 = r.renderWeeklySummary(plan, now)

        then:
        a.createdAt == now
        b.createdAt == now
        a.createdAt == b.createdAt
        a.body == b.body
        a.idempotencyKey == b.idempotencyKey
        w1.body == w2.body
        w1.idempotencyKey == w2.idempotencyKey
        w1.createdAt == now

        when:
        r.renderDailySummary(plan, null)

        then:
        def e = thrown(IllegalArgumentException)
        e.message.toLowerCase().contains('now')

        when:
        r.renderCapacityRiskAlerts(plan, null)

        then:
        thrown(IllegalArgumentException)

        when:
        r.renderProposal(plan, null, 'eight-day', Duration.ofDays(8))

        then:
        thrown(IllegalArgumentException)
    }
}

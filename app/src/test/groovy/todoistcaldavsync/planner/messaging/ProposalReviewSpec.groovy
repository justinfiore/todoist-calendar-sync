package todoistcaldavsync.planner.messaging

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import spock.lang.Specification
import todoistcaldavsync.planner.domain.*
import todoistcaldavsync.planner.scheduling.DeadlinePolicy
import todoistcaldavsync.planner.state.*

import java.nio.file.Files
import java.time.*
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class ProposalReviewSpec extends Specification {
    final Instant start = Instant.parse('2026-12-21T05:00:00Z')
    final ZoneId zone = ZoneId.of('America/New_York')

    /** Authored retained candidates, translated from design/review-popup.html. Never call the scheduler here. */
    private Message candidate(int revision) {
        String html = new File('../openspec/changes/redesign-proposal-review/design/review-popup.html').text
        List titles = new JsonSlurper().parseText((html =~ /const titles=(\[.*?\]);/)[0][1].replace("'", '"'))
        List<Task> tasks = titles.withIndex().collect { String title, int i ->
            Task.builder().id("example-${i + 1}").content(title).priority(3)
                .deadline(i == 1 ? Instant.parse('2026-12-23T04:59:59Z') : null)
                .nativeDuration(Duration.ofMinutes(i == 2 ? 60 : 30))
                .effectiveDuration(Duration.ofMinutes(i == 0 && revision >= 2 ? 90 : i == 2 && revision != 3 ? 60 : 30))
                .durationSource('authored-fixture')
                .build()
        }
        tasks += (0..<32).collect { Task.builder().id("kept-${it}").content("Existing placement ${it + 1}")
            .effectiveDuration(Duration.ofMinutes(30)).durationSource('authored-fixture').build() }
        tasks += ['Prepare quarterly tax estimate', 'Renew parking permit', 'Review insurance options', 'Update portfolio'].withIndex().collect { String title, int i ->
            Task.builder().id("risk-${i}").content(title).priority(4 - i)
                .deadline(Instant.parse('2026-12-25T04:59:59Z')).effectiveDuration(Duration.ofMinutes(30)).durationSource('authored-fixture').build()
        }
        List<ScheduledBlock> blocks = []
        List<PlanChange> changes = []
        tasks.take(56).eachWithIndex { Task task, int i ->
            if (i == 1 && revision == 2) return
            Instant at = i < 24 ? start.plusSeconds(([0, 2, 3, 4][i.intdiv(6)] * 24 + 9 + i % 6) * 3600) : start.plusSeconds((9 + i) * 3600)
            if (i < 3) at = start.plusSeconds((24 + (i == 2 ? 15 : 9)) * 3600 + (i == 1 ? (revision == 3 ? 6 * 3600 + 1800 : 1800) : 0))
            Duration duration = task.effectiveDuration
            blocks << ScheduledBlock.builder().id("b-${i}").taskIds([task.id]).title(task.content).start(at).end(at.plus(duration)).build()
            changes << PlanChange.builder().id("c-${i}").type(i >= 24 ? 'keep' : 'move').taskId(task.id)
                .previousStart(i >= 24 ? at : start.plusSeconds((72 + 10 + i) * 3600)).previousEnd(i >= 24 ? at.plus(duration) : start.plusSeconds((72 + 10 + i) * 3600 + 1800))
                .newStart(at).newEnd(at.plus(duration)).reason('Authored retained fixture; not scheduler output').build()
        }
        Plan plan = Plan.builder().id("authored-${revision}").version(1).createdAt(start).tasks(tasks)
            .scheduledBlocks(blocks).changes(changes).build()
        new MessageRenderer(zone, 'C123', 7, new DeadlinePolicy('hard', null, null, 7, 7, 7, 7, zone))
            .renderProposal(plan, start, 'weekly', Duration.ofDays(7), null, revision)
    }

    def 'approved three-candidate fixture exposes displacement recovery and persistent risks independently of scheduler'() {
        given:
        def messages = (1..3).collect { candidate(it) }
        def facts = messages*.metadata*.reviewFacts

        when:
        def second = ReviewComparison.compare(facts[0], facts[1])
        def third = ReviewComparison.compare(facts[1], facts[2])

        then:
        facts*.changeCount == [24, 23, 24]
        facts.collect { it.risks.size() } == [4, 5, 4]
        facts*.unchangedCount == [32, 32, 32]
        facts[0].risks[0].number == 1
        facts[1].risks[0].number == 1
        facts[0].risks[0].taskId != facts[1].risks[0].taskId
        SlackReviewViews.view([message: messages[1].toMap(), status: 'ACTIVE'], [section: 'risks'], 'risk').blocks.toString()
            .contains("proposal ${messages[1].proposalId}")
        second.entries.find { it.taskId == 'example-1' }.effect == 'Changed placement'
        second.entries.findAll { it.taskId == 'example-2' }*.effect == ['Removed placement', 'New Deadline risk']
        third.entries.findAll { it.taskId == 'example-2' }*.effect == ['Added placement', 'No longer in risk inventory']
        third.entries.find { it.taskId == 'example-3' }.end == '2026-12-22T20:30:00Z'
        !third.entries.any { it.taskId == 'example-1' }
        third.remainingRisks == 4
        second.unchanged == 54
        third.unchanged == 54

        and: 'first proposals and verified successors open on different baselines'
        Map firstState = [:], nextState = [:]
        SlackReviewViews.view([message: messages[0].toMap(), status: 'ACTIVE'], firstState, 'first')
        SlackReviewViews.view([message: messages[1].toMap(), status: 'ACTIVE', comparison: second], nextState, 'next')
        firstState.section == 'changes'
        nextState.section == 'comparison'
    }

    def 'comparison preserves repeated identities intervals and scope rather than matching titles or treating missing evidence as zero'() {
        given:
        Map original = [rangeStart: start.toString(), rangeEnd: start.plusSeconds(86400).toString(), risks: [], agenda: [
            [taskId: 'a', title: 'Same title', start: start.plusSeconds(3600).toString(), end: start.plusSeconds(5400).toString()],
            [taskId: 'a', title: 'Same title', start: start.plusSeconds(7200).toString(), end: start.plusSeconds(9000).toString()],
            [taskId: 'b', title: 'Same title', start: start.plusSeconds(10800).toString(), end: start.plusSeconds(12600).toString()]]]
        Map next = new LinkedHashMap(original) + [agenda: [original.agenda[0], original.agenda[2],
            original.agenda[1] + [end: start.plusSeconds(9900).toString()]]]

        expect:
        ReviewComparison.compare(original, next).entries*.taskId == ['a']
        ReviewComparison.compare(original, next).unchanged == 2
        ReviewComparison.compare(original, next + [rangeEnd: start.plusSeconds(172800).toString()]).rangeChanged
        ReviewComparison.compare(original, next + [rangeStart: start.plusSeconds(6000).toString()]).entries.any { it.effect.contains('outside shared scope') }
        !ReviewComparison.compare(null, next).available
        !ReviewComparison.compare(original, next + [rangeEnd: null]).available
    }

    def 'publication range lineage and old candidate text survive restart while prepared sends and legacy records confer no evidence'() {
        given:
        def directory = Files.createTempDirectory('review-store-')
        def store = new ConversationStore(directory)
        def first = candidate(1), second = candidate(2)
        Map saved = store.retainReview(first.toMap())
        def record = new ConversationRecord(channelId: 'C123', threadTs: '1000.1', runName: 'weekly',
            planId: first.planId, planVersion: first.planVersion, planHash: first.planHash, proposalId: first.proposalId,
            createdAt: start, updatedAt: start)

        expect:
        !store.reviewByCandidate('C123', '1000.1', first.proposalId, first.planHash)

        when:
        store.save(record)
        def successor = store.retainReview(second.withDeliveryKey('successor', [threadTs: '1000.1']).toMap(), first.proposalId)
        store.save(record.next(planId: second.planId, planVersion: second.planVersion, planHash: second.planHash, proposalId: second.proposalId))
        store = new ConversationStore(directory)

        then:
        store.review(saved.reference).activated
        store.reviewByCandidate('C123', '1000.1', first.proposalId, first.planHash.take(12)).message == first.toMap()
        store.reviewPredecessor(store.review(successor.reference)).reference == saved.reference
        store.review(successor.reference).message.metadata.reviewFacts.rangeEnd == '2026-12-28T05:00:00Z'
        !store.reviewByCandidate('C999', '1000.1', first.proposalId, first.planHash)
        !store.reviewByCandidate('C123', '1000.1', first.proposalId, 'abcd')
        !store.reviewByCandidate('C123', '1000.1', first.proposalId, 'f' * 12)
        !store.reviewPredecessor([channelId: 'C123', threadTs: 'legacy', previousProposalId: first.proposalId])

        cleanup:
        directory?.toFile()?.deleteDir()
    }

    def 'native views retain complete long reasons dates empty states and explicit application without hidden authority'() {
        given:
        Map message = new JsonSlurper().parseText(JsonOutput.toJson(candidate(1).toMap()))
        Map review = [message: message, status: 'ACTIVE']
        Map row = message.metadata.reviewFacts.changes[0] + [title: 'Repeated title ' * 400, reason: 'Long explanation ' * 600]
        Map state = [section: 'agenda', page: 0, date: '2026-12-28']

        expect:
        SlackReviewViews.view(review, state, 'agenda').blocks*.text*.text.join('\n').contains('No entries for this section/date')
        SlackReviewViews.view(review, [screen: 'apply'], 'apply').blocks.toString().contains('4 unresolved risks remain')
        !SlackReviewViews.view(review + [status: 'APPLIED'], [screen: 'apply'], 'applied').blocks.toString().contains('review_apply')
        SlackReviewViews.chunks(SlackReviewViews.detail(row, zone.id)).join('').contains(row.reason)
        SlackReviewViews.chunks(SlackReviewViews.detail(row, zone.id)).every { it.length() <= 2800 }
        SlackReviewViews.view(review, [screen: 'detail', entry: row, detailPage: 4], 'detail').blocks.findAll { it.type == 'section' }.every { it.text.text.length() <= 3000 }

        and: 'all dates and pages expose their complete candidate entries within native block limits'
        (0..7).every { int offset ->
            Map dayState = [section: 'agenda', date: LocalDate.parse('2026-12-21').plusDays(offset).toString(), includeUnchanged: true]
            Map dayView = SlackReviewViews.view(review, dayState, "day-${offset}")
            assert dayView.blocks.size() < 100
            assert dayView.blocks.findAll { it.type == 'section' }.every { it.text.text.length() <= 3000 }
            assert dayView.blocks.toString().contains(dayState.date)
            true
        }

        when:
        message.metadata.reviewFacts = message.metadata.reviewFacts + [changes: [], risks: [], changeCount: 0, safeCount: 0]
        def empty = SlackReviewViews.view(review, [section: 'changes', page: 999], 'empty')

        then:
        empty.blocks.toString().contains('0 entries · Page 1 of 1')
        empty.blocks.toString().contains('0 unresolved Deadline risks')
    }

    def 'task details appear only for omitted content and separators distinguish entries across review sections'() {
        given:
        Map message = candidate(1).toMap()
        Map row = [taskId: 'example-1', title: 'Review estimate', content: 'Review estimate', reason: 'Fits before deadline',
            start: '2026-12-21T14:00:00Z', end: '2026-12-21T14:30:00Z', priority: 3,
            scoreTaskId: 'example-1', scoreParts: [priority: 250, total: 250]] + extra
        List rows = [row, row + [taskId: 'example-2', scoreTaskId: 'example-2']]
        Map review = [message: message + [metadata: message.metadata + [reviewFacts: message.metadata.reviewFacts +
            [changes: rows, agenda: rows, risks: rows, feedbackConflicts: rows]]], status: 'ACTIVE',
            comparison: [available: true, entries: rows]]

        expect:
        ['changes', 'agenda', 'comparison', 'risks', 'feedback_conflicts'].every { String selected ->
            Map view = SlackReviewViews.view(review, [section: selected, date: '2026-12-21', detailedReasoning: true], 'test')
            List entries = view.blocks.findAll { it.type == 'section' && it.text.text.contains('Review estimate') }
            assert entries.size() == 2
            assert entries.every { (it.accessory?.action_id != null) == expected }
            int first = view.blocks.indexOf(entries[0])
            assert view.blocks[first + 1].type == 'divider'
            assert view.blocks[first + 2] == entries[1]
            true
        }
        (0..<SlackReviewViews.chunks(SlackReviewViews.detail(row, zone.id, true)).size()).collect { int page ->
            SlackReviewViews.view(review, [screen: 'detail', entry: row, detailPage: page, detailedReasoning: true], 'test').blocks.toString()
        }.join('').contains('Priority P2 +250')
        SlackReviewViews.chunks(SlackReviewViews.detail(row, zone.id, true)).join('').contains(row.reason)

        where:
        extra                                                     | expected
        [:]                                                       | false
        [reason: 'x' * 500]                                        | false
        [reason: 'x' * 501]                                        | true
        [title: 'Review estimate' + 'x' * 160, content: 'Review estimate' + 'x' * 160] | true
        [number: 1, projectName: 'x' * 161]                         | true
        [conflict: 'Additional policy conflict']                   | true
        [eligibility: 'x' * 2800]                                  | true
    }

    def 'detailed score labels use local deadline Todoist priority and task totals without inventing legacy attribution'() {
        given:
        Map message = candidate(1).toMap()
        Map row = [taskId: 'example-1', title: 'Estimate', scoreTaskId: 'example-1', priority: 4,
            deadline: '2027-01-01T02:00:00Z', scoreParts: [deadline: 1313, priority: 400, move: -30, total: 1683], batchScore: 1857]
        Map review = [message: message + [metadata: message.metadata + [reviewFacts: message.metadata.reviewFacts + [changes: [row]]]], status: 'ACTIVE']

        when:
        String text = SlackReviewViews.view(review, [section: 'changes', detailedReasoning: true], 'test').blocks.toString()
        String legacy = SlackReviewViews.view(review, [screen: 'detail', entry: row + [scoreTaskId: null], detailedReasoning: true], 'test').blocks.toString()
        String zero = SlackReviewViews.view(review, [screen: 'detail', entry: row + [priority: 1, deadline: null, score: 1857,
            scoreParts: [deadline: 10, priority: 40, move: -50, total: 0]], detailedReasoning: true], 'test').blocks.toString()

        then:
        text.contains('Deadline 12/31 +1313')
        text.contains('Priority P1 +400')
        text.contains('Total score 1683 (this task)')
        text.contains('Batch selection score 1857 (weighted)')
        !SlackReviewViews.view(review, [section: 'changes'], 'test').blocks.toString().contains('Detailed reasoning')
        legacy.contains('Task-level breakdown unavailable')
        !legacy.contains('Deadline 12/31 +1313')
        !legacy.contains('Priority P1 +400')
        zero.contains('No deadline +10')
        zero.contains('Priority P4 +40')
        zero.contains('Total score 0 (this task)')
    }

    def 'feedback exceptions stay visible across review sections and page into local-time task details without new authority'() {
        given: 'authored presentation rows, not scheduler output'
        Message message = candidate(2)
        List rows = (0..<5).collect { int i ->
            [taskId: "example-${i + 1}", title: "Protected task ${i + 1}", type: 'Kept protected placement; feedback not satisfied',
             start: '2026-12-21T02:00:00Z', end: '2026-12-21T02:30:00Z',
             reason: 'Kept by automatic freeze window (PT24H). Temporary feedback not satisfied: daily window 08:00 to 18:00.']
        }
        Map authored = message.toMap() + [metadata: message.metadata +
            [reviewFacts: message.metadata.reviewFacts + [feedbackConflicts: rows]]]
        Map review = [message: authored, status: 'ACTIVE']
        Map state = [section: 'feedback_conflicts']

        when:
        Map first = SlackReviewViews.view(review, state, 'exact')
        Map last = SlackReviewViews.view(review, state + [page: 1], 'exact')
        Map detail = SlackReviewViews.view(review, [screen: 'detail', entry: rows.last()], 'exact')

        then:
        first.blocks.toString().contains('Feedback not satisfied for 5 protected tasks')
        first.blocks.toString().contains('5 entries · Page 1 of 2')
        state.visible*.taskId == rows.take(4)*.taskId
        last.blocks.toString().contains('5 entries · Page 2 of 2')
        last.blocks.toString().contains('Protected task 5')
        detail.blocks.toString().contains('Sun Dec 20, 2026 9:00 PM EST')
        detail.blocks.toString().contains(rows.last().reason)
        !detail.blocks.toString().contains('review_apply')
        SlackReviewViews.view(review, [section: 'risks'], 'exact').blocks.toString().contains('Feedback not satisfied for 5 protected tasks')
        SlackReviewViews.view(review + [status: 'APPLIED'], state, 'exact').blocks.toString().contains('Feedback not satisfied for 5 protected tasks')

        and: 'older candidates have an explicit empty section and no false conflict warning'
        Map legacy = SlackReviewViews.view([message: candidate(1).toMap(), status: 'ACTIVE'], [section: 'feedback_conflicts'], 'legacy')
        legacy.blocks.toString().contains('No entries for this section/date')
        !legacy.blocks.toString().contains('⚠️')
        legacy.blocks.find { it.type == 'actions' && it.elements[0].action_id == 'review_section' }.elements[0].initial_option.value == 'feedback_conflicts'
    }

    def 'feedback groups each task once and presents local bounds and readable daily windows without changing confirmed data'() {
        given: 'authored interpretation values, not model or scheduler output'
        Plan plan = Plan.builder().id('presentation-only').tasks([
            Task.builder().id('training').content('Scout Safety Training').effectiveDuration(Duration.ofMinutes(30)).durationSource('fixture').build(),
            Task.builder().id('alarm').content('Simplisafe Alarm').effectiveDuration(Duration.ofMinutes(30)).durationSource('fixture').build(),
            Task.builder().id('gifts').content('Jamie bday presents').effectiveDuration(Duration.ofMinutes(30)).durationSource('fixture').build()]).build()
        List suggestions = [
            [taskIds: ['training'], overrideType: 'not_before', value: '2026-12-28T02:15:00Z', rationale: 'Deferred to 2026-12-28T02:15:00Z.'],
            [taskIds: ['alarm'], overrideType: 'daily_window', value: '08:00-18:00', rationale: 'Hard window 08:00-18:00 in planner timezone.'],
            [taskIds: ['gifts'], overrideType: 'not_before', value: '2027-01-01T05:00:00Z', rationale: 'January through early February.'],
            [taskIds: ['gifts'], overrideType: 'not_after', value: '2027-02-11T05:00:00Z', rationale: 'January through early February.']]
        Map pending = [rangeStart: '2026-12-21T05:00:00Z', rangeEnd: '2026-12-28T05:00:00Z',
            expiresAt: '2026-12-20T21:30:00.123456789Z', contentHash: 'unchanged-confirmation']
        String original = JsonOutput.toJson([suggestions, pending])

        when:
        String text = SlackReviewViews.feedbackInterpretation(plan, suggestions, pending, zone.id)
        Map rendered = SlackReviewViews.view([message: candidate(1).toMap(), status: 'ACTIVE'],
            [screen: 'confirm_feedback', interpretation: text, confirmationHash: pending.contentHash], 'token')
        String displayed = rendered.blocks.findAll { it.type == 'section' }.collect { it.text.text }.join('\n')

        then:
        displayed.readLines().count { it.startsWith('• ') } == 3
        displayed.count('Jamie bday presents') == 1
        displayed.contains('Earliest start: Sun Dec 27, 2026 9:15 PM EST')
        displayed.contains('Schedule only from 8:00 AM to 6:00 PM each day (America/New_York)')
        displayed.contains('The whole task must fit within this interval.')
        displayed.contains('Why: Hard window 8:00 AM to 6:00 PM in planner timezone.')
        !displayed.contains('08:00-18:00')
        displayed.contains('Earliest start: Fri Jan 1, 2027 12:00 AM EST')
        displayed.contains('Finish by: Thu Feb 11, 2027 12:00 AM EST')
        displayed.contains('\n\nScope: Mon Dec 21, 2026 12:00 AM EST')
        displayed.contains('\n\nConfirmation expires: Sun Dec 20, 2026 4:30 PM EST.\n\nThese overrides')
        displayed.contains('Protected placements cannot be moved')
        !displayed.contains('T05:00:00Z')
        rendered.blocks.last().text.text == '✅ Feedback Interpretation Completed'
        JsonOutput.toJson([suggestions, pending]) == original
    }

    def 'native review uses planner timezone across range comparison detail and status including daylight saving boundaries'() {
        given:
        Map message = new JsonSlurper().parseText(JsonOutput.toJson(candidate(1).toMap()))
        message.metadata.reviewFacts = message.metadata.reviewFacts + [rangeStart: '2026-03-08T06:30:00Z', rangeEnd: '2026-03-08T07:30:00Z']
        Map review = [message: message, status: 'ACTIVE', comparison: [available: true,
            previousRiskCount: 4, riskCount: 4, remainingRisks: 4, unchanged: 0, entries: [], rangeChanged: true,
            previousRange: '2026-03-08T06:30:00Z to 2026-03-08T07:30:00Z',
            currentRange: '2026-03-09T03:15:00Z to 2026-03-09T04:15:00Z']]
        Map row = [title: 'Keep date-only 2026-12-21', deadlineDate: '2026-12-21', number: 1,
            start: '2026-03-08T06:30:00Z', end: '2026-03-08T07:30:00Z',
            reason: 'After 2026-03-08T07:00:00Z; invalid model prose 2026-99-99T12:00:00Z',
            conflict: 'Unavailable until 2026-03-09T03:15:00Z']

        expect:
        SlackReviewViews.brief(Message.fromMap(message), 'reference').body.contains('Sun Mar 8, 2026 1:30 AM EST to Sun Mar 8, 2026 3:30 AM EDT')
        SlackReviewViews.view(review, [section: 'comparison'], 'comparison').blocks.toString()
            .contains('Current: Sun Mar 8, 2026 11:15 PM EDT to Mon Mar 9, 2026 12:15 AM EDT')
        SlackReviewViews.view(review, [screen: 'detail', entry: row], 'detail').blocks.toString()
            .contains('After Sun Mar 8, 2026 3:00 AM EDT; invalid model prose 2026-99-99T12:00:00Z')
        SlackReviewViews.detail(row, zone.id).contains('Keep date-only 2026-12-21')
        SlackReviewViews.detail(row, zone.id).contains('Policy conflict: Unavailable until Sun Mar 8, 2026 11:15 PM EDT')
        SlackReviewViews.view(review, [screen: 'revision_status', revisionMessage: 'Accepted 2026-03-08T07:30:00Z'], 'status')
            .blocks.toString().contains('Accepted Sun Mar 8, 2026 3:30 AM EDT')
        SlackReviewViews.view(review, [notice: 'Expires 2026-03-08T07:30:00Z'], 'notice')
            .blocks.toString().contains('Expires Sun Mar 8, 2026 3:30 AM EDT')
        review.message.metadata.reviewFacts.rangeStart == '2026-03-08T06:30:00Z'
    }

    def 'installed Bolt handlers acknowledge promptly and injected view transport keeps actor workspace location and intent bound'() {
        given:
        def calls = new LinkedBlockingQueue<Map>()
        def intents = new LinkedBlockingQueue<MessagingEvent>()
        def surface = new SlackSocketModeMessagingSurface([channel: 'C123'], null, { String method, Map apiPayload, String token ->
            calls.add([method: method, payload: apiPayload])
            [ok: true, view: [id: 'V1', hash: 'H1']]
        })
        surface.@teamId = 'T1'
        surface.@handler = { intents.add(it) } as java.util.function.Consumer<MessagingEvent>
        Map review = [message: candidate(1).toMap(), status: 'ACTIVE']
        surface.configureReview { ref, actor, channel, thread ->
            ref == 'retained' && actor == 'U1' && channel == 'C123' && thread == '1000.1' ? review : null
        }
        def app = surface.createSlackApp()
        Map payload = [type: 'block_actions', team: [id: 'T1'], user: [id: 'U1'], channel: [id: 'C123'],
            message: [ts: '1000.1'], trigger_id: 'trigger', actions: [[type: 'button', action_id: 'review_open', value: 'retained']]]
        def headers = new com.slack.api.bolt.request.RequestHeaders([:])
        def req = new com.slack.api.bolt.request.builtin.BlockActionRequest('', JsonOutput.toJson(payload), headers)

        when:
        long began = System.nanoTime()
        def ack = app.@blockActionHandlers.values().first().apply(req, new com.slack.api.bolt.context.builtin.ActionContext())
        long elapsed = System.nanoTime() - began
        Map opened = calls.poll(2, TimeUnit.SECONDS)
        // The fake transport observes dispatch before the serialized callback has stored its response.
        new spock.util.concurrent.PollingConditions(timeout: 2).eventually {
            assert surface.@reviewSessions.containsKey(opened.payload.view.private_metadata)
        }

        then:
        ack.statusCode == 200
        elapsed < 2_000_000_000L
        opened.method == 'views.open'
        opened.payload.trigger_id == 'trigger'

        when: 'navigate to page 2, inspect a task, and return to the same page'
        Closure interact = { String action, Map extra = [:], String feedback = null ->
            surface.handleReview([type: 'block_actions', team: [id: 'T1'], user: [id: 'U1'],
                view: [id: 'V1', hash: 'H1', private_metadata: opened.payload.view.private_metadata,
                    state: [values: [feedback: [request: [value: feedback]]]]],
                actions: [[action_id: 'review_' + action] + extra]])
            opened = calls.poll(2, TimeUnit.SECONDS)
            opened
        }
        interact('next')
        interact('task_1')
        interact('back')

        then:
        opened.method == 'views.update'
        opened.payload.hash == 'H1'
        opened.payload.view.blocks.toString().contains('Page 2 of 6')
        intents.empty

        when: 'the protected-feedback warning opens read-only task inspection through the installed transport'
        review.message.metadata.reviewFacts.feedbackConflicts = [review.message.metadata.reviewFacts.changes[0] +
            [reason: 'Kept protected placement; temporary feedback not satisfied']]
        interact('feedback_conflicts')
        Map conflicts = opened.payload.view
        interact('task_0')
        Map conflictDetail = opened.payload.view
        interact('back')

        then:
        conflicts.blocks.toString().contains('Feedback not satisfied for 1 protected task')
        conflicts.blocks.toString().contains('1 entries · Page 1 of 1')
        conflictDetail.blocks.toString().contains('Kept protected placement; temporary feedback not satisfied')
        opened.payload.view.blocks.toString().contains('Feedback not satisfied')
        intents.empty

        when: 'the installed submission handler keeps the form open and sends only a candidate-bound interpretation request'
        interact('section', [selected_option: [value: 'changes']])
        interact('next')
        interact('feedback')
        Map submission = [type: 'view_submission', team: [id: 'T1'], user: [id: 'U1'],
            view: [id: 'V1', hash: 'H1', callback_id: 'review_feedback', private_metadata: opened.payload.view.private_metadata,
                state: [values: [feedback: [request: [type: 'plain_text_input', value: 'Give this task 45 minutes']]]]]]
        def submissionReq = new com.slack.api.bolt.request.builtin.ViewSubmissionRequest('', JsonOutput.toJson(submission), headers)
        def submissionAck = app.@viewSubmissionHandlers.values().first().apply(submissionReq,
            new com.slack.api.bolt.context.builtin.ViewSubmissionContext())
        def preview = intents.poll(2, TimeUnit.SECONDS)
        opened = calls.poll(2, TimeUnit.SECONDS)

        then:
        submissionAck.statusCode == 200
        submissionAck.contentType.startsWith('application/json')
        new JsonSlurper().parseText(submissionAck.body).response_action == 'errors'
        new JsonSlurper().parseText(submissionAck.body).errors.feedback.startsWith('⏳')
        preview.review.intent == 'preview'
        preview.text == 'Give this task 45 minutes'
        preview.review.reference == 'retained'
        opened.payload.view.private_metadata == preview.review.sessionToken
        opened.payload.view.blocks.toString().contains('⏳ Interpreting your feedback')
        opened.payload.view.blocks.toString().contains('⏳ Loading interpretation')
        opened.payload.view.blocks.find { it.type == 'header' }.text.text == 'Feedback interpretation response'
        !opened.payload.view.containsKey('submit')
        !opened.payload.view.blocks.toString().contains('Generate revision')
        !opened.payload.view.blocks.toString().contains('Feedback Interpretation Completed')
        calls.empty

        when: 'an asynchronous canonical interpretation replaces loading with a clearly labeled completed response'
        surface.reviewResult(preview, [screen: 'confirm_feedback', interpretation: 'Temporary duration: 45 minutes. Scope: this candidate.', confirmationHash: 'exact'])
        opened = calls.poll(2, TimeUnit.SECONDS)

        then:
        opened.payload.view.blocks.find { it.type == 'header' }.text.text == 'Feedback interpretation response'
        opened.payload.view.blocks.toString().contains('Temporary duration: 45 minutes. Scope: this candidate.')
        opened.payload.view.blocks.last().text.text == '✅ Feedback Interpretation Completed'
        !opened.payload.view.blocks.toString().contains('⏳')
        opened.payload.view.blocks.toString().contains('Generate revision')

        when: 'generation stays on an explicit queued and running status screen'
        interact('generate')
        def generation = intents.poll(2, TimeUnit.SECONDS)

        then:
        generation.review.intent == 'generate'
        generation.review.confirmationHash == 'exact'
        opened.payload.view.private_metadata == generation.review.sessionToken
        opened.payload.view.blocks.toString().contains('⏳ Revision request queued')
        !opened.payload.view.blocks.toString().contains('Generate revision')

        when:
        surface.reviewResult(generation, [screen: 'revision_status', revisionPhase: 'generating', revisionMessage: 'Generating a candidate; nothing applied.'])
        opened = calls.poll(2, TimeUnit.SECONDS)

        then:
        opened.payload.view.blocks.toString().contains('⏳ Generating revision')
        opened.payload.view.private_metadata == generation.review.sessionToken
        !opened.payload.view.blocks.toString().contains('Revision ready for review')

        when: 'completion offers explicit successor navigation without retargeting the old candidate'
        review.latestReference = 'successor'
        surface.reviewResult(generation, [screen: 'revision_status', revisionPhase: 'complete', revisionMessage: 'Revision 2 published. Nothing applied.'])
        opened = calls.poll(2, TimeUnit.SECONDS)

        then:
        opened.payload.view.blocks.toString().contains('✅ Revision ready for review')
        opened.payload.view.blocks.toString().contains('Revision 2 published. Nothing applied.')
        opened.payload.view.blocks.toString().contains('Review new revision')
        opened.payload.view.blocks.toString().contains(review.message.proposalId)
        !opened.payload.view.blocks.toString().contains('⏳')
        intents.empty

        when: 'a refused replacement clears loading without falsely claiming success'
        interact('back')
        interact('feedback')
        submission.view.private_metadata = opened.payload.view.private_metadata
        surface.handleReview(submission)
        preview = intents.poll(2, TimeUnit.SECONDS)
        opened = calls.poll(2, TimeUnit.SECONDS)
        surface.reviewResult(preview, [screen: 'feedback', notice: 'The AI request timed out. No changes were made.'])
        opened = calls.poll(2, TimeUnit.SECONDS)

        then:
        opened.payload.view.blocks.toString().contains('The AI request timed out')
        !opened.payload.view.blocks.toString().contains('⏳')
        !opened.payload.view.blocks.toString().contains('Feedback Interpretation Completed')
        opened.payload.view.submit.text == 'Preview interpretation'

        and: 'the entered feedback and an in-pane retry are restored without reopening review'
        opened.payload.view.blocks.find { it.type == 'input' }.element.initial_value == 'Give this task 45 minutes'
        opened.payload.view.blocks.findAll { it.type == 'actions' }.elements.flatten().any {
            it.action_id == 'review_preview' && it.text.text == 'Preview interpretation'
        }

        when: 'the retry button submits edited input as a new attempt bound to the same candidate'
        String failedAttempt = preview.eventId
        interact('preview', [:], 'Give this task 50 minutes')
        def retry = intents.poll(2, TimeUnit.SECONDS)

        then:
        retry.eventId != failedAttempt
        retry.review.reference == preview.review.reference
        retry.review.intent == 'preview'
        retry.text == 'Give this task 50 minutes'
        opened.payload.view.blocks.toString().contains('⏳ Interpreting your feedback')
        !opened.payload.view.blocks.toString().contains('review_preview')

        when:
        surface.reviewResult(retry, [screen: 'feedback', notice: 'The AI stopped before completing your feedback interpretation. Try again.'])
        opened = calls.poll(2, TimeUnit.SECONDS)

        then:
        opened.payload.view.blocks.toString().contains('AI stopped before completing')
        opened.payload.view.blocks.toString().contains('review_preview')
        opened.payload.view.blocks.find { it.type == 'input' }.element.initial_value == 'Give this task 50 minutes'

        when: 'returning preserves the prior page'
        interact('back')

        then:
        opened.payload.view.blocks.toString().contains('Page 2 of 6')
        intents.empty

        when: 'reviewing application grants nothing until the explicit confirmation'
        interact('confirm_apply')

        then:
        intents.empty
        opened.payload.view.blocks.toString().contains('Apply revision 1?')

        when:
        interact('apply')
        def intent = intents.poll(2, TimeUnit.SECONDS)

        then:
        intent.review.intent == 'apply'
        intent.review.reference == 'retained'
        intent.actorId == 'U1'
        intent.channelId == 'C123'
        intent.threadTs == '1000.1'
        intent.review.workspace == 'T1'

        when: 'forged actor and workspace cannot inspect candidate data or enqueue writes'
        surface.handleReview(payload + [user: [id: 'OTHER']])
        surface.handleReview(payload + [team: [id: 'OTHER']])

        then:
        intents.empty
        calls.poll(2, TimeUnit.SECONDS).method == 'chat.postEphemeral'
        calls.empty

        when: 'expired triggers do not attempt an open and lost sessions do not retarget'
        surface.handleReview(payload + [reviewDeadline: System.nanoTime() - 1])
        surface.handleReview([type: 'block_actions', team: [id: 'T1'], user: [id: 'U1'],
            view: [id: 'V1', hash: 'H1', private_metadata: 'lost'], actions: [[action_id: 'review_apply']]])

        then:
        calls.poll(2, TimeUnit.SECONDS).method == 'chat.postEphemeral'
        calls.poll(2, TimeUnit.SECONDS).payload.view.title.text == 'Review unavailable'
        intents.empty

        cleanup:
        surface?.close()
    }

    def 'an immediate interpretation waits for the loading view and uses its returned Slack hash'() {
        given:
        def calls = new LinkedBlockingQueue<Map>()
        def loadingStarted = new java.util.concurrent.CountDownLatch(1)
        def releaseLoading = new java.util.concurrent.CountDownLatch(1)
        def resultSubmitted = new java.util.concurrent.CountDownLatch(1)
        def surface = new SlackSocketModeMessagingSurface([channel: 'C123'], null, { String method, Map body, String token ->
            calls.add([method: method, payload: body])
            if (body.view?.blocks?.toString()?.contains('⏳ Loading interpretation')) {
                loadingStarted.countDown()
                assert releaseLoading.await(2, TimeUnit.SECONDS)
                return [ok: true, view: [id: 'V1', hash: 'H-loading']]
            }
            [ok: true, view: [id: 'V1', hash: 'H1']]
        })
        surface.@teamId = 'T1'
        Map review = [message: candidate(1).toMap(), status: 'ACTIVE']
        surface.configureReview { ref, actor, channel, thread -> review }
        surface.@handler = { event ->
            surface.reviewResult(event, [screen: 'confirm_feedback', interpretation: 'Task duration: 45 minutes.', confirmationHash: 'exact'])
            resultSubmitted.countDown()
        } as java.util.function.Consumer<MessagingEvent>
        surface.handleReview([type: 'block_actions', team: [id: 'T1'], user: [id: 'U1'], channel: [id: 'C123'],
            message: [ts: '1000.1'], trigger_id: 'trigger', actions: [[action_id: 'review_open', value: 'retained']]])
        Map opened = calls.poll(2, TimeUnit.SECONDS)
        surface.handleReview([type: 'block_actions', team: [id: 'T1'], user: [id: 'U1'],
            view: [id: 'V1', hash: 'H1', private_metadata: opened.payload.view.private_metadata], actions: [[action_id: 'review_feedback']]])
        Map form = calls.poll(2, TimeUnit.SECONDS)
        Map submission = [type: 'view_submission', team: [id: 'T1'], user: [id: 'U1'],
            view: [id: 'V1', hash: 'H1', callback_id: 'review_feedback', private_metadata: form.payload.view.private_metadata,
                state: [values: [feedback: [request: [type: 'plain_text_input', value: 'Give this task 45 minutes']]]]]]
        def headers = new com.slack.api.bolt.request.RequestHeaders([:])
        def req = new com.slack.api.bolt.request.builtin.ViewSubmissionRequest('', JsonOutput.toJson(submission), headers)

        when:
        def ack = surface.createSlackApp().@viewSubmissionHandlers.values().first().apply(req,
            new com.slack.api.bolt.context.builtin.ViewSubmissionContext())

        then: 'acknowledgement and inference do not wait for the progress view network call'
        ack.statusCode == 200
        loadingStarted.await(2, TimeUnit.SECONDS)
        resultSubmitted.await(2, TimeUnit.SECONDS)
        calls.poll(2, TimeUnit.SECONDS).payload.view.blocks.toString().contains('⏳ Loading interpretation')
        calls.empty

        when:
        releaseLoading.countDown()
        Map completed = calls.poll(2, TimeUnit.SECONDS)

        then: 'completion follows loading with its current hash, never the submitted stale hash'
        completed.payload.hash == 'H-loading'
        completed.payload.view.blocks.toString().contains('Task duration: 45 minutes.')
        completed.payload.view.blocks.last().text.text == '✅ Feedback Interpretation Completed'
        !completed.payload.view.blocks.toString().contains('⏳')

        cleanup:
        releaseLoading.countDown()
        surface?.close()
    }

    def 'reviewers have independent dates and filters and a rejected stale hash cannot change their binding'() {
        given:
        List<Map> calls = []
        boolean rejectUpdate = false
        def surface = new SlackSocketModeMessagingSurface([channel: 'C123'], null, { String method, Map body, String token ->
            calls << [method: method, payload: body]
            method == 'views.update' && rejectUpdate ? [ok: false, error: 'hash_conflict'] :
                [ok: true, view: [id: body.view_id ?: 'V-' + body.trigger_id, hash: 'current-hash']]
        })
        Map review = [message: candidate(1).toMap(), status: 'ACTIVE']
        surface.@teamId = 'T1'
        surface.configureReview { ref, actor, channel, thread -> ref == 'retained' && actor in ['U1', 'U2'] ? review : null }
        Closure open = { String actor ->
            surface.handleReview([type: 'block_actions', team: [id: 'T1'], user: [id: actor], channel: [id: 'C123'],
                message: [ts: '1000.1'], trigger_id: actor, actions: [[action_id: 'review_open', value: 'retained']]])
            calls.last()
        }
        Map first = open('U1'), second = open('U2')
        Closure navigate = { String actor, Map previous, String name, Map extra = [:] ->
            surface.handleReview([type: 'block_actions', team: [id: 'T1'], user: [id: actor],
                view: [id: 'V-' + actor, hash: 'current-hash', private_metadata: previous.payload.view.private_metadata],
                actions: [[action_id: 'review_' + name] + extra]])
            calls.last()
        }

        when:
        first = navigate('U1', first, 'section', [selected_option: [value: 'agenda']])
        first = navigate('U1', first, 'date', [selected_date: '2026-12-24'])
        first = navigate('U1', first, 'unchanged')
        second = navigate('U2', second, 'section', [selected_option: [value: 'agenda']])

        then:
        first.payload.view.blocks.toString().contains('2026-12-24')
        first.payload.view.blocks.toString().contains('Hide unchanged context')
        second.payload.view.blocks.toString().contains('2026-12-21')
        second.payload.view.blocks.toString().contains('Show unchanged context')

        when:
        rejectUpdate = true
        navigate('U1', first, 'next')

        then:
        thrown(SlackSocketModeMessagingSurface.SlackSurfaceException)
        calls.last().payload.hash == 'current-hash'

        when: 'a retry with the same exact session still has its date and filter'
        rejectUpdate = false
        first = navigate('U1', first, 'back')

        then:
        first.payload.view.blocks.toString().contains('2026-12-24')
        first.payload.view.blocks.toString().contains('Hide unchanged context')
        calls.every { it.method in ['views.open', 'views.update'] }

        cleanup:
        surface?.close()
    }
}

package todoistcaldavsync.planner.adapters

import spock.lang.Specification
import todoistcaldavsync.planner.domain.Message
import todoistcaldavsync.planner.domain.Plan
import todoistcaldavsync.planner.domain.PlanChange
import todoistcaldavsync.planner.domain.ScheduledBlock
import todoistcaldavsync.planner.domain.Task
import todoistcaldavsync.planner.domain.UnscheduledTask
import todoistcaldavsync.planner.messaging.MessageRenderer
import todoistcaldavsync.planner.messaging.MessageSections
import todoistcaldavsync.planner.scheduling.DeadlinePolicy

import java.net.URI
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference

class SlackMessagingGatewaySpec extends Specification {

    Instant now = Instant.parse('2026-08-07T12:00:00Z')

    private Message sample(String body = 'Hello <world> & co') {
        Message.builder()
            .kind('daily_summary')
            .subject('Daily plan')
            .body(body)
            .destination('#planner')
            .planId('p1')
            .planVersion(1)
            .planHash('abc123def456')
            .proposalId('prop-p1-v1-abc123def456')
            .idempotencyKey('msg-daily-001')
            .createdAt(now)
            .build()
    }

    /** A chat_api gateway whose transport records each post and answers with the next ts. */
    private SlackMessagingGateway chatGateway(List<Map> posts, Closure<SlackMessagingGateway.HttpResult> answer = null) {
        new SlackMessagingGateway(
            mode: 'chat_api', botTokenOverride: 'xoxb-test', destination: 'C123', clock: { now },
            transport: { SlackMessagingGateway.HttpCall call ->
                posts << (new groovy.json.JsonSlurper().parseText(call.body) as Map)
                answer != null ? answer.call(posts.size())
                    : new SlackMessagingGateway.HttpResult(200, "{\"ok\":true,\"ts\":\"5000.${posts.size()}\",\"channel\":\"C123\"}")
            })
    }

    private Message longMessage(String kind = 'proposal', Map metadata = [:]) {
        String body = (1..12).collect { int p -> (1..10).collect { "paragraph ${p} line ${it} " + ('x' * 40) }.join('\n') }.join('\n\n')
        Message.builder().kind(kind).subject('Proposal prop-1').body(body).destination('C123')
            .planId('p').planVersion(1).planHash('abc').proposalId('prop-1')
            .idempotencyKey('k').createdAt(now).metadata(metadata).build()
    }

    def "chat payload captions the native deadline risk table and carries a text fallback"() {
        given:
        List<Map> posts = []
        def message = Message.builder()
            .kind('proposal').subject('Proposal prop-1').body('unused when sections are declared')
            .destination('C123').planId('p').planVersion(1).planHash('abc').proposalId('prop-1')
            .idempotencyKey('k').createdAt(now)
            .metadata([threadTs: '1.1', sections: [
                MessageSections.text('Planning run eight-day · window not recorded', []),
                MessageSections.table('deadline-risk', 'Deadline risk: 2 tasks need a decision',
                    ['#', 'Task', 'Project', 'Deadline', 'Policy', 'Priority', 'Reason'], [
                    ['1', MessageSections.link('Same <script>', 'https://app.todoist.com/app/task/a'), 'Alpha',
                     '2026-08-07', 'hard', 'P4', 'overdue and unscheduled'],
                    ['2', MessageSections.link('Same <script>', 'https://app.todoist.com/app/task/b'), 'Beta',
                     '2026-08-08', 'soft', 'P1', 'scheduled to finish after Deadline']
                ]),
                MessageSections.text(null, ['Reply in this thread to change a Deadline.'])
            ]]).build()

        when:
        def receipt = chatGateway(posts).send(message)
        def payload = posts[0]
        def table = payload.blocks.find { it.type == 'table' }

        then:
        receipt.status == 'DELIVERED'
        posts.size() == 1
        payload.thread_ts == '1.1'

        and: 'the heading that names the count sits directly above the table'
        payload.blocks*.type == ['header', 'section', 'table', 'section', 'context']
        payload.blocks[1].text.text == '*Planning run eight-day · window not recorded*\n\n*Deadline risk: 2 tasks need a decision*'
        table.block_id == 'deadline-risk-prop-1-1-1'
        table.rows.size() == 3
        table.rows[0]*.text == ['#', 'Task', 'Project', 'Deadline', 'Policy', 'Priority', 'Reason']
        table.rows[1][0].text == '1'
        table.rows[1][1].elements[0].elements[0] ==
            [type: 'link', url: 'https://app.todoist.com/app/task/a', text: 'Same <script>']
        table.rows[2][2].text == 'Beta'
        table.rows*.getAt(6)*.text == ['Reason', 'overdue and unscheduled', 'scheduled to finish after Deadline']

        and: 'the notification text carries the same rows'
        payload.text.contains('1 | <https://app.todoist.com/app/task/a|Same &lt;script&gt;> | Alpha | 2026-08-07 | hard | P4 | overdue and unscheduled')
        payload.text.contains('2 | <https://app.todoist.com/app/task/b|Same &lt;script&gt;> | Beta')
    }

    def "a message that exceeds one Slack message continues as replies in its thread"() {
        given:
        List<Map> posts = []
        def message = longMessage()
        assert message.body.length() > 2 * SlackMessagingGateway.SLACK_TEXT_LIMIT

        when:
        def receipt = chatGateway(posts).send(message)

        then: 'the channel message is first and the rest are replies to it, in order'
        posts.size() == 3
        !posts[0].containsKey('thread_ts')
        posts.drop(1)*.thread_ts == ['5000.1', '5000.1']
        posts*.channel == ['C123'] * 3

        and: 'the channel message says so and nothing is cut or omitted'
        posts[0].text.endsWith('\n\nThis proposal continues in the thread.')
        posts.every { it.text.length() <= SlackMessagingGateway.SLACK_TEXT_LIMIT }
        posts*.text.join('\n\n').replace('\n\nThis proposal continues in the thread.', '') == message.body
        !posts.toString().contains('omitted')
        posts.every { post -> post.blocks.findAll { it.type == 'section' }*.text*.text.join('\n\n') == post.text }

        and: 'only the channel message has the header, and each part is labelled'
        posts*.blocks*.first()*.type == ['header', 'section', 'section']
        posts.collect { it.blocks.last().elements[0].text.find(/part=\d\/\d/) } == ['part=1/3', 'part=2/3', 'part=3/3']

        and: 'the receipt is the channel message under the message key'
        receipt.status == 'DELIVERED'
        receipt.idempotencyKey == 'k'
        receipt.providerMessageId == '5000.1'
        receipt.metadata.pages == 3
    }

    def "a long reply already in a thread continues in that thread"() {
        given:
        List<Map> posts = []

        when:
        def receipt = chatGateway(posts).send(longMessage('approval_status', [threadTs: '4000.9']))

        then:
        receipt.status == 'DELIVERED'
        posts*.thread_ts == ['4000.9'] * 3
        posts[0].text.endsWith('This message continues in the thread.')
    }

    def "a continuation that fails makes the whole delivery fail"() {
        given:
        List<Map> posts = []
        def gw = chatGateway(posts) { int post ->
            post == 2 ? new SlackMessagingGateway.HttpResult(500, 'unavailable')
                : new SlackMessagingGateway.HttpResult(200, "{\"ok\":true,\"ts\":\"5000.${post}\",\"channel\":\"C123\"}")
        }

        when:
        def receipt = gw.send(longMessage())

        then:
        posts.size() == 2
        receipt.status == 'FAILED'
        receipt.idempotencyKey == 'k'
        receipt.errorClassification == 'HTTP_5XX'
        receipt.errorMessage.startsWith('page 2 of 3')
        receipt.metadata.deliveredPages == 1
    }

    def "a webhook cannot thread, so a long message follows as consecutive messages"() {
        given:
        List<Map> posts = []
        def gw = new SlackMessagingGateway(
            mode: 'webhook', webhookUrlOverride: 'https://hooks.slack.com/services/T/B/x', clock: { now },
            transport: { SlackMessagingGateway.HttpCall call ->
                posts << (new groovy.json.JsonSlurper().parseText(call.body) as Map)
                new SlackMessagingGateway.HttpResult(200, 'ok')
            })
        def message = longMessage()

        when:
        def receipt = gw.send(message)

        then:
        receipt.status == 'DELIVERED'
        posts.size() == 3
        posts.every { !it.containsKey('thread_ts') }
        posts[0].text.endsWith('\n\nThis proposal continues in the next message.')
        posts*.text.join('\n\n').replace('\n\nThis proposal continues in the next message.', '') == message.body
    }

    def "a table row that cannot fit one message fails the delivery instead of being cut"() {
        given:
        List<Map> posts = []
        def message = longMessage('proposal', [sections: [
            MessageSections.table('deadline-risk', 'Deadline risk', ['#', 'Reason'], [['1', 'r' * 3100]])]])

        when:
        def receipt = chatGateway(posts).send(message)

        then:
        posts.empty
        receipt.status == 'FAILED'
        receipt.errorClassification == 'CONTENT'
    }

    def "a rendered proposal says what it proposes and continues in its thread without splitting a table row"() {
        given: 'sixty tasks at Deadline risk, thirty moves, and ten placements the proposal leaves alone'
        ZoneId zone = ZoneId.of('America/New_York')
        Instant planned = Instant.parse('2026-08-07T14:00:00Z') // Fri Aug 7 10:00 AM
        Instant day = LocalDateTime.of(2026, 8, 8, 9, 0).atZone(zone).toInstant()
        Closure<Task> task = { String id, String title, Instant deadline ->
            Task.builder().id(id).content(title).projectName('Home').priority(1).deadline(deadline)
                .effectiveDuration(Duration.ofMinutes(30)).durationSource('test').build()
        }
        List<Task> atRisk = (1..60).collect { task("7${String.format('%03d', it)}", "Renew permit ${it}", day + Duration.ofDays(2)) }
        List<Task> moved = (1..30).collect { task("8${String.format('%03d', it)}", "Move ${it}", null) }
        List<Task> kept = (1..10).collect { task("9${String.format('%03d', it)}", "Kept ${it}", null) }
        Closure<ScheduledBlock> block = { Task t, Instant start ->
            ScheduledBlock.builder().id("block-${t.id}").start(start).end(start + Duration.ofMinutes(30))
                .taskIds([t.id]).title(t.content).reason('scheduled').build()
        }
        Closure<PlanChange> change = { String type, Task t, Instant from, Instant to ->
            PlanChange.builder().id("chg-${type}-${t.id}").type(type).taskId(t.id)
                .previousStart(from).previousEnd(from + Duration.ofMinutes(30))
                .newStart(to).newEnd(to + Duration.ofMinutes(30)).reason('better fit').build()
        }
        def plan = Plan.builder().id('plan-e2e').version(1).createdAt(planned).mode('approval_required')
            .tasks(atRisk + moved + kept)
            .scheduledBlocks(
                moved.withIndex().collect { Task t, int i -> block(t, day + Duration.ofHours(i)) } +
                kept.withIndex().collect { Task t, int i -> block(t, day + Duration.ofDays(4) + Duration.ofHours(i)) })
            .unscheduled(atRisk.collect { new UnscheduledTask(it, 'no slot before the Deadline', 'no_capacity', [:]) })
            .changes(
                moved.withIndex().collect { Task t, int i -> change('move', t, day - Duration.ofHours(1), day + Duration.ofHours(i)) } +
                kept.withIndex().collect { Task t, int i ->
                    Instant at = day + Duration.ofDays(4) + Duration.ofHours(i)
                    change('keep', t, at, at)
                })
            .build()
        def message = new MessageRenderer(zone, 'C123', 5, new DeadlinePolicy('hard', null, null, 7, 7, 7, 7, zone))
            .renderProposal(plan, planned, 'eight-day', Duration.ofDays(8))
        List<Map> posts = []

        when:
        def receipt = chatGateway(posts).send(message)
        String text = posts*.text.join('\n\n')
        List<Map> tables = posts.collectMany { post -> post.blocks.findAll { it.type == 'table' } }

        then: 'the channel message names the run and window and says the proposal continues'
        receipt.status == 'DELIVERED'
        posts[0].text.startsWith('*Planning run eight-day · Fri Aug 7, 2026 – Sat Aug 15, 2026 (America/New_York)*')
        posts[0].text.endsWith('This proposal continues in the thread.')
        !posts[0].containsKey('thread_ts')

        and: 'the rest are replies in its thread and nothing is cut'
        posts.size() > 3
        posts.drop(1).every { it.thread_ts == '5000.1' }
        posts.every { it.text.length() <= SlackMessagingGateway.SLACK_TEXT_LIMIT }
        !text.contains('omitted')
        !text.contains('Unscheduled:')
        !text.contains('no slot before the Deadline')

        and: 'the risk table is captioned with its count, continued with its header, and has a reason in every row'
        tables.size() > 1
        tables.every { it.rows[0]*.text == ['#', 'Task', 'Project', 'Deadline', 'Policy', 'Priority', 'Reason'] }
        tables.collectMany { it.rows.drop(1) }.collect { it[0].text } == (1..60)*.toString()
        tables.collectMany { it.rows.drop(1) }.every {
            it.size() == 7 && it[6].text == 'unscheduled inside the warning window' &&
                it[1].elements[0].elements[0].url ==~ 'https://app.todoist.com/app/task/70[0-9][0-9]'
        }
        posts.findAll { post -> post.blocks.any { it.type == 'table' } }.collect { post ->
            int at = post.blocks.findIndexOf { it.type == 'table' }
            post.blocks[at - 1].text.text.readLines().last()
        } == ['*Deadline risk: 60 tasks need a decision*'] +
            ['*Deadline risk: 60 tasks need a decision (continued)*'] * (tables.size() - 1)

        and: 'no message ends in the middle of a table row'
        text.readLines().findAll { it ==~ /\d+ \| .*/ }.size() == 60
        text.readLines().findAll { it ==~ /\d+ \| .*/ }.every { it.split(/ \| /).size() == 7 }

        and: 'changes come before the schedule and name each task by a link to it'
        text.contains('*Proposed changes: 30 — 30 safe (apply-safe eligible)*')
        text.indexOf('*Deadline risk: 60') < text.indexOf('*Proposed changes: 30')
        text.indexOf('*Proposed changes: 30') < text.indexOf('*Proposed schedule: 30 placements*')
        text.contains('- <https://app.todoist.com/app/task/8002|Move 2> — move: ' +
            'now Sat Aug 8 8:00 AM–8:30 AM → proposed Sat Aug 8 10:00 AM–10:30 AM — better fit')
        text.contains('- Sat Aug 8 10:00 AM–10:30 AM — <https://app.todoist.com/app/task/8002|Move 2>')
        (1..30).every { text.count("|Move ${it}>") == 2 }

        and: 'placements the proposal does not change are a count'
        text.contains('*Already on the calendar, not part of this proposal:*\n- 10 placements, not listed here')
        !text.contains('Kept ')

        and: 'the approval grammar closes the thread'
        posts.last().text.endsWith("- approve ${message.proposalId} ${message.planHash.substring(0, 12)}\n" +
            "- reject ${message.proposalId} ${message.planHash.substring(0, 12)} &lt;reason&gt;\n" +
            "- apply-safe ${message.proposalId} ${message.planHash.substring(0, 12)}")

        and: 'the same stress candidate has a usable brief and every private entry remains reachable'
        def facts = message.metadata.reviewFacts
        facts.changeCount == 30
        facts.safeCount == 30
        facts.unchangedCount == 10
        facts.risks*.number == (1..60).toList()
        facts.agenda.size() == 40
        def brief = todoistcaldavsync.planner.messaging.SlackReviewViews.brief(message, 'opaque-reference')
        def briefPayload = new groovy.json.JsonSlurper().parseText(chatGateway([]).buildPayload(brief, 'C123'))
        briefPayload.text.length() < 1500
        briefPayload.text.contains('60 unresolved Deadline risks')
        !briefPayload.text.contains('Renew permit 1')
        briefPayload.blocks.find { it.type == 'actions' }.elements*.action_id == ['review_open', 'review_full_text']
        (0..<15).collectMany { int page ->
            Map state = [section: 'risks', page: page]
            def view = todoistcaldavsync.planner.messaging.SlackReviewViews.view([message: message.toMap(), status: 'ACTIVE'], state, 'private-token')
            assert view.blocks.size() < 100
            assert view.blocks.findAll { it.type == 'section' }.every { it.text.text.length() <= 3000 }
            state.visible*.number
        } == (1..60).toList()
    }

    def "webhook send succeeds with injectable transport and escapes mrkdwn"() {
        given:
        def captured = new AtomicReference<SlackMessagingGateway.HttpCall>()
        def gw = new SlackMessagingGateway(
            mode: 'webhook',
            webhookUrlEnv: 'SLACK_WEBHOOK_URL',
            destination: '#planner',
            envResolver: { String n -> n == 'SLACK_WEBHOOK_URL' ? 'https://hooks.slack.com/services/T/B/xxx' : null },
            transport: { SlackMessagingGateway.HttpCall c ->
                captured.set(c)
                new SlackMessagingGateway.HttpResult(200, 'ok')
            },
            clock: { now }
        )

        when:
        def receipt = gw.send(sample())

        then:
        receipt.status == 'DELIVERED'
        captured.get().uri.host == 'hooks.slack.com'
        captured.get().body.contains('&lt;world&gt;')
        captured.get().body.contains('&amp;')
        !captured.get().body.toLowerCase().contains('xoxb')
        !receipt.errorMessage
    }

    def "chat_api mode uses bot token env and never logs raw token"() {
        given:
        def captured = new AtomicReference<SlackMessagingGateway.HttpCall>()
        def gw = new SlackMessagingGateway(
            mode: 'chat_api',
            botTokenEnv: 'SLACK_BOT_TOKEN',
            destination: 'C0123',
            envResolver: { String n -> n == 'SLACK_BOT_TOKEN' ? 'xoxb-secret-token-value' : null },
            transport: { SlackMessagingGateway.HttpCall c ->
                captured.set(c)
                new SlackMessagingGateway.HttpResult(200,
                    '{"ok":true,"ts":"123.456","channel":"C0123"}')
            },
            clock: { now }
        )

        when:
        def receipt = gw.send(sample())

        then:
        receipt.status == 'DELIVERED'
        receipt.providerMessageId == '123.456'
        receipt.channelId == 'C0123'
        captured.get().uri.host == 'slack.com'
        captured.get().uri.path.startsWith('/api/')
        captured.get().headers.Authorization.contains('Bearer')
        // fingerprint redacted
        captured.get().credentialFingerprint != 'xoxb-secret-token-value'
        !receipt.toMap().toString().contains('xoxb-secret-token-value')
    }

    def "rejects non-HTTPS and non-allowlisted hosts"() {
        given:
        def gw = new SlackMessagingGateway(
            mode: 'webhook',
            webhookUrlOverride: url,
            destination: '#x',
            transport: { c -> new SlackMessagingGateway.HttpResult(200, 'ok') },
            clock: { now }
        )

        when:
        def r = gw.send(sample())

        then:
        r.status == 'FAILED'
        r.errorClassification == 'ENDPOINT'

        where:
        url << [
            'http://hooks.slack.com/services/T/B/x',
            'https://evil.example.com/hooks',
            'https://hooks.slack.com.evil.com/x'
        ]
    }

    def "label truncation inserts omitted-count marker"() {
        when:
        def longText = 'x' * 5000
        def out = SlackMessagingGateway.truncateWithOmitted(longText, 100)

        then:
        out.length() <= 100
        out.contains('omitted')
    }

    def "escape mrkdwn is deterministic"() {
        expect:
        SlackMessagingGateway.escapeMrkdwn('a <b> & c > d') == 'a &lt;b&gt; &amp; c &gt; d'
    }

    def "429 captures retry-after without sleeping"() {
        given:
        def gw = new SlackMessagingGateway(
            mode: 'webhook',
            webhookUrlOverride: 'https://hooks.slack.com/services/T/B/x',
            transport: { c ->
                new SlackMessagingGateway.HttpResult(429, 'rate limited',
                    ['Retry-After': ['12']])
            },
            clock: { now }
        )

        when:
        def r = gw.send(sample())

        then:
        r.status == 'FAILED'
        r.errorClassification == 'RATE_LIMIT'
        r.metadata.retryAfterSeconds == 12L
        r.errorMessage.contains('retry-after=12')
    }

    def "4xx and 5xx classified"() {
        given:
        def gw = new SlackMessagingGateway(
            mode: 'webhook',
            webhookUrlOverride: 'https://hooks.slack.com/services/T/B/x',
            transport: { c -> new SlackMessagingGateway.HttpResult(status, 'err') },
            clock: { now }
        )

        expect:
        gw.send(sample()).errorClassification == cls

        where:
        status | cls
        400    | 'HTTP_4XX'
        404    | 'HTTP_4XX'
        500    | 'HTTP_5XX'
        503    | 'HTTP_5XX'
    }

    def "timeout classified as TIMEOUT"() {
        given:
        def gw = new SlackMessagingGateway(
            mode: 'webhook',
            webhookUrlOverride: 'https://hooks.slack.com/services/T/B/x',
            transport: { c -> throw new HttpTimeoutException('request timed out') },
            clock: { now }
        )

        when:
        def r = gw.send(sample())

        then:
        r.status == 'FAILED'
        r.errorClassification == 'TIMEOUT'
    }

    def "malformed JSON response fails without delivered"() {
        given:
        def gw = new SlackMessagingGateway(
            mode: 'chat_api',
            botTokenOverride: 'xoxb-test',
            destination: 'C1',
            transport: { c -> new SlackMessagingGateway.HttpResult(200, 'not-json') },
            clock: { now }
        )

        when:
        def r = gw.send(sample())

        then:
        r.status == 'FAILED'
        r.errorClassification == 'MALFORMED_JSON'
    }

    def "chat_api ok:false is PROVIDER failure"() {
        given:
        def gw = new SlackMessagingGateway(
            mode: 'chat_api',
            botTokenOverride: 'xoxb-test',
            destination: 'C1',
            transport: { c -> new SlackMessagingGateway.HttpResult(200, '{"ok":false,"error":"channel_not_found"}') },
            clock: { now }
        )

        when:
        def r = gw.send(sample())

        then:
        r.status == 'FAILED'
        r.errorClassification == 'PROVIDER'
        r.errorMessage.contains('channel_not_found')
    }

    def "missing env secret fails CONFIG without leaking"() {
        given:
        def gw = new SlackMessagingGateway(
            mode: 'webhook',
            webhookUrlEnv: 'MISSING_WEBHOOK',
            envResolver: { String n -> null },
            transport: { c -> new SlackMessagingGateway.HttpResult(200, 'ok') },
            clock: { now }
        )

        when:
        def r = gw.send(sample())

        then:
        r.status == 'FAILED'
        r.errorClassification == 'CONFIG'
        r.errorMessage.contains('MISSING_WEBHOOK')
        !r.errorMessage.toLowerCase().contains('xox')
    }

    def "scrub redacts tokens and webhook paths"() {
        expect:
        SlackMessagingGateway.scrub('Bearer xoxb-secret-123 and hooks.slack.com/services/T/B/XYZ')
            .contains('***')
        !SlackMessagingGateway.scrub('Bearer xoxb-secret-123').contains('xoxb-secret-123')
    }

    def "bounded body oversize is CONTENT"() {
        when:
        SlackMessagingGateway.readBounded(
            new ByteArrayInputStream(('y' * 100).getBytes('UTF-8')), 50)

        then:
        def e = thrown(SlackMessagingGateway.MessagingGatewayException)
        e.classification == 'CONTENT'
    }

    def "validateEndpoint webhook allows only hooks.slack.com https default port"() {
        given:
        def gw = new SlackMessagingGateway(
            mode: 'webhook',
            webhookUrlOverride: 'https://hooks.slack.com/services/T/B/x',
            transport: { c -> new SlackMessagingGateway.HttpResult(200, 'ok') }
        )

        when:
        gw.validateEndpoint(URI.create('https://hooks.slack.com/services/T/B/x'))

        then:
        noExceptionThrown()

        when:
        gw.validateEndpoint(URI.create(url))

        then:
        def e = thrown(SlackMessagingGateway.MessagingGatewayException)
        e.classification == 'ENDPOINT'

        where:
        url << [
            'https://example.com',
            'https://api.slack.com/api/chat.postMessage',
            'https://www.slack.com/services/x',
            'https://hooks.slack.com.evil.com/x',
            'https://evil-hooks.slack.com/x',
            'https://user:pass@hooks.slack.com/services/T/B/x',
            'https://hooks.slack.com:8443/services/T/B/x',
            'http://hooks.slack.com/services/T/B/x'
        ]
    }

    def "validateEndpoint chat_api requires slack.com host and /api/ path"() {
        given:
        def gw = new SlackMessagingGateway(
            mode: 'chat_api',
            botTokenOverride: 'xoxb-test',
            destination: 'C1',
            transport: { c -> new SlackMessagingGateway.HttpResult(200, '{"ok":true,"ts":"1"}') }
        )

        when:
        gw.validateEndpoint(URI.create('https://slack.com/api/chat.postMessage'))

        then:
        noExceptionThrown()

        when:
        gw.validateEndpoint(URI.create(url))

        then:
        def e = thrown(SlackMessagingGateway.MessagingGatewayException)
        e.classification == 'ENDPOINT'

        where:
        url << [
            'https://api.slack.com/api/chat.postMessage',
            'https://www.slack.com/api/chat.postMessage',
            'https://slack.com/chat.postMessage',
            'https://slack.com/',
            'https://hooks.slack.com/services/T/B/x',
            'https://slack.com.evil.com/api/x',
            'https://user@slack.com/api/chat.postMessage',
            'https://slack.com:8443/api/chat.postMessage'
        ]
    }

    def "chat_api default endpoint uses slack.com not api.slack.com"() {
        given:
        def captured = new AtomicReference<SlackMessagingGateway.HttpCall>()
        def gw = new SlackMessagingGateway(
            mode: 'chat_api',
            botTokenOverride: 'xoxb-test',
            destination: 'C1',
            transport: { SlackMessagingGateway.HttpCall c ->
                captured.set(c)
                new SlackMessagingGateway.HttpResult(200, '{"ok":true,"ts":"1.2","channel":"C1"}')
            },
            clock: { now }
        )

        when:
        def r = gw.send(sample())

        then:
        r.status == 'DELIVERED'
        captured.get().uri.host == 'slack.com'
        captured.get().uri.path.startsWith('/api/')
    }

    def "webhook strict success only plain ok; empty whitespace html json fail"() {
        given:
        def gw = new SlackMessagingGateway(
            mode: 'webhook',
            webhookUrlOverride: 'https://hooks.slack.com/services/T/B/x',
            transport: { c -> new SlackMessagingGateway.HttpResult(200, body) },
            clock: { now }
        )

        when:
        def r = gw.send(sample())

        then:
        r.status == expectedStatus
        if (expectedStatus == 'FAILED') {
            assert r.errorClassification == 'WEBHOOK_BODY'
            assert r.metadata.responseClass != null
        }

        where:
        body                         | expectedStatus
        'ok'                         | 'DELIVERED'
        'OK'                         | 'DELIVERED'
        ' ok '                       | 'DELIVERED'
        ''                           | 'FAILED'
        '   '                        | 'FAILED'
        '<html>proxy</html>'         | 'FAILED'
        '{}'                         | 'FAILED'
        '{"ok":true}'                | 'FAILED'
        '{"ok":false}'               | 'FAILED'
        'not-ok'                     | 'FAILED'
    }

    def "chat_api requires JSON ok true; false empty malformed fail"() {
        given:
        def gw = new SlackMessagingGateway(
            mode: 'chat_api',
            botTokenOverride: 'xoxb-test',
            destination: 'C1',
            transport: { c -> new SlackMessagingGateway.HttpResult(200, body) },
            clock: { now }
        )

        when:
        def r = gw.send(sample())

        then:
        r.status == expectedStatus
        r.errorClassification == cls || expectedStatus == 'DELIVERED'

        where:
        body                              | expectedStatus | cls
        '{"ok":true,"ts":"1"}'            | 'DELIVERED'    | null
        '{"ok":false,"error":"channel_not_found"}' | 'FAILED' | 'PROVIDER'
        ''                                | 'FAILED'       | 'MALFORMED_JSON'
        '   '                             | 'FAILED'       | 'MALFORMED_JSON'
        'not-json'                        | 'FAILED'       | 'MALFORMED_JSON'
        '[]'                              | 'FAILED'       | 'SCHEMA'
        '{}'                              | 'FAILED'       | 'SCHEMA'
        '{"ok":"yes"}'                    | 'FAILED'       | 'SCHEMA'
        '{"ok":"true"}'                   | 'FAILED'       | 'SCHEMA'
        '{"ok":"TRUE"}'                   | 'FAILED'       | 'SCHEMA'
        '{"ok":1}'                        | 'FAILED'       | 'SCHEMA'
        '{"ok":1.0}'                      | 'FAILED'       | 'SCHEMA'
    }

    def "chat_api rejects string true number 1 and truthy ok values as SCHEMA not DELIVERED"() {
        given:
        def gw = new SlackMessagingGateway(
            mode: 'chat_api',
            botTokenOverride: 'xoxb-test',
            destination: 'C1',
            transport: { c -> new SlackMessagingGateway.HttpResult(200, body) },
            clock: { now }
        )

        when:
        def r = gw.send(sample())

        then:
        r.status == 'FAILED'
        r.errorClassification == 'SCHEMA'
        r.metadata.responseClass == 'ok_invalid'

        where:
        body << [
            '{"ok":"true","ts":"1"}',
            '{"ok":"True","ts":"1"}',
            '{"ok":1,"ts":"1"}',
            '{"ok":"1","ts":"1"}',
            '{"ok":"yes","ts":"1"}',
            '{"ok":"ok","ts":"1"}',
            '{"ok":[true],"ts":"1"}',
            '{"ok":{"v":true},"ts":"1"}'
        ]
    }

    def "context metadata escapes hostile plan proposal kind destination thread ids"() {
        given:
        def captured = new AtomicReference<SlackMessagingGateway.HttpCall>()
        def gw = new SlackMessagingGateway(
            mode: 'webhook',
            webhookUrlOverride: 'https://hooks.slack.com/services/T/B/x',
            destination: '#planner',
            transport: { c ->
                captured.set(c)
                new SlackMessagingGateway.HttpResult(200, 'ok')
            },
            clock: { now }
        )
        def hostile = Message.builder()
            .kind('daily_summary<script>')
            .subject('subj')
            .body('body')
            .destination('<!channel>')
            .planId('<@U123>')
            .planVersion(1)
            .planHash('abc&def*ghi`jkl')
            .proposalId('prop-<@U>&x')
            .idempotencyKey('k1')
            .createdAt(now)
            .metadata([threadTs: '123.456\n<!here>'])
            .build()

        when:
        def r = gw.send(hostile)
        def payload = captured.get().body

        then:
        r.status == 'DELIVERED'
        // Raw injection tokens must not appear unescaped
        !payload.contains('<@U123>')
        !payload.contains('<!channel>')
        !payload.contains('<!here>')
        payload.contains('&lt;@U123&gt;') || payload.contains('&lt;@U')
        payload.contains('&lt;!channel&gt;') || payload.contains('&amp;')
        // amp and angle brackets escaped in meta
        payload.contains('&amp;') || payload.contains('&lt;')
        // Newlines collapsed out of meta values
        !payload.contains('123.456\n')
    }

    def "escapeAndBoundMeta is deterministic and bounds length"() {
        expect:
        SlackMessagingGateway.escapeAndBoundMeta('<@U> & * `') ==
            SlackMessagingGateway.escapeAndBoundMeta('<@U> & * `')
        SlackMessagingGateway.escapeAndBoundMeta('a <b> & c') == 'a &lt;b&gt; &amp; c'
        SlackMessagingGateway.escapeAndBoundMeta('x' * 500).length() <= 120
        SlackMessagingGateway.escapeAndBoundMeta('line1\nline2').contains('line1 line2')
    }

    def "buildHttpClient follows Redirect.NEVER and finite connect timeout"() {
        given:
        def timeout = Duration.ofSeconds(7)

        when:
        def client = SlackMessagingGateway.buildHttpClient(timeout)

        then:
        client != null
        client.followRedirects() == java.net.http.HttpClient.Redirect.NEVER
        client.connectTimeout().isPresent()
        client.connectTimeout().get() == timeout
        !client.connectTimeout().get().isZero()
        !client.connectTimeout().get().isNegative()

        when: 'default timeout used when null arg'
        def defClient = SlackMessagingGateway.buildHttpClient(null)
        then:
        defClient.followRedirects() == java.net.http.HttpClient.Redirect.NEVER
        defClient.connectTimeout().get() == SlackMessagingGateway.DEFAULT_TIMEOUT

        when: 'non-positive timeout rejected'
        SlackMessagingGateway.buildHttpClient(Duration.ZERO)
        then:
        thrown(IllegalArgumentException)
    }
}

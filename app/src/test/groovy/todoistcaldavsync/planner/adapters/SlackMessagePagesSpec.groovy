package todoistcaldavsync.planner.adapters

import spock.lang.Specification
import todoistcaldavsync.planner.domain.Message
import todoistcaldavsync.planner.messaging.MessageSections

import java.time.Instant

class SlackMessagePagesSpec extends Specification {
    static final int LIMIT = 3000
    static final List<String> COLUMNS = ['#', 'Task', 'Reason']

    private static Message message(List<Map> sections, String kind = 'proposal') {
        Message.builder().kind(kind).subject('Proposal prop-1').body(MessageSections.plainText(sections))
            .destination('C123').planId('p').planVersion(1).planHash('abc').proposalId('prop-1')
            .idempotencyKey('k').createdAt(Instant.parse('2026-08-07T12:00:00Z'))
            .metadata([sections: sections, deadlineRisks: []]).build()
    }

    private static Map list(String heading, int count, String prefix = 'entry') {
        MessageSections.text(heading, (1..count).collect { int n ->
            ['- ', MessageSections.link("${prefix} ${n}", "https://app.todoist.com/app/task/${n}"),
             ' — move: now Fri Aug 7 8:00 AM–9:00 AM → proposed Tue Aug 11 2:00 PM–3:00 PM']
        })
    }

    private static Map table(int rows, String reason = 'scheduled to finish after Deadline') {
        MessageSections.table('deadline-risk', "Deadline risk: ${rows} tasks need a decision", COLUMNS,
            (1..rows).collect { int n ->
                [n.toString(), MessageSections.link("Task ${n}", "https://app.todoist.com/app/task/${n}"), reason]
            })
    }

    private static List<Map> sectionsOf(Message page) {
        page.metadata.sections as List<Map>
    }

    private static int textLength(Message page) {
        SlackMessagePages.mrkdwn(sectionsOf(page)).length()
    }

    /** Entries or rows of every piece of the section with this heading, in page order. */
    private static List unitsOf(List<Message> pages, String heading) {
        pages.collectMany { Message page ->
            sectionsOf(page).findAll { it.heading == heading || it.heading == "${heading} (continued)".toString() }
                .collectMany { (it.kind == 'table' ? it.rows : it.entries) as List }
        }
    }

    def "a message that fits is posted as it is"() {
        given:
        def whole = message([MessageSections.text('Planning run eight-day', []), list('Proposed changes: 3', 3)])

        expect:
        SlackMessagePages.split(whole, LIMIT).every { it.is(whole) }
        SlackMessagePages.split(whole, LIMIT).size() == 1
    }

    def "a long proposal continues in order with nothing dropped and no message ending mid-entry"() {
        given:
        def run = MessageSections.text('Planning run eight-day · Fri Aug 7, 2026 – Sat Aug 15, 2026 (UTC)', [])
        def changes = list('Proposed changes: 70', 70, 'change')
        def schedule = list('Proposed schedule: 40 placements', 40, 'placement')
        def actions = MessageSections.text('Structured actions:', ['- approve prop-1 abc', '- apply-safe prop-1 abc'])

        when:
        def pages = SlackMessagePages.split(message([run, changes, schedule, actions]), LIMIT)

        then: 'each message stays within the ceiling, and no more are used than the content needs'
        pages.every { textLength(it) <= LIMIT }
        int fullMessages = Math.ceil(SlackMessagePages.mrkdwn([run, changes, schedule, actions]).length() / LIMIT) as int
        fullMessages == 5
        // The channel message, then each list longer than a message starts a message of its own.
        pages.size() == fullMessages + 2

        and: 'only the channel message says the proposal continues, as its last line'
        sectionsOf(pages[0]).last() == [kind: 'text', entries: [['This proposal continues in the thread.']]]
        pages.drop(1).every { !SlackMessagePages.mrkdwn(sectionsOf(it)).contains('continues in the thread') }

        and: 'every entry arrives whole, once, in its original order'
        unitsOf(pages, changes.heading) == changes.entries
        unitsOf(pages, schedule.heading) == schedule.entries
        sectionsOf(pages.last()).last() == actions

        and: 'sections keep their order: every change precedes every placement'
        pages.findLastIndexOf { unitsOf([it], changes.heading) } <= pages.findIndexOf { unitsOf([it], schedule.heading) }

        and: 'each page is a self-contained message with its own key'
        pages*.idempotencyKey == (1..pages.size()).collect { "k#page-${it}of${pages.size()}".toString() }
        pages*.subject == ['Proposal prop-1'] + [null] * (pages.size() - 1)
        pages.every { SlackMessagePages.split(it, LIMIT) == [it] }
        pages.every { it.metadata.deadlineRisks == [] && it.proposalId == 'prop-1' }
    }

    def "the channel message ends on a whole section when the changes outgrow it"() {
        given: 'the run line, the risk table, and the changes together exceed one message'
        def run = MessageSections.text('Planning run eight-day · Fri Aug 7, 2026 – Sat Aug 15, 2026 (UTC)', [])
        def risks = table(8)
        def changes = list('Proposed changes: 20', 20, 'change')
        def schedule = list('Proposed schedule: 3 placements', 3, 'placement')
        assert SlackMessagePages.mrkdwn([changes]).length() < LIMIT
        assert SlackMessagePages.mrkdwn([run, risks, changes]).length() > LIMIT

        when:
        def pages = SlackMessagePages.split(message([run, risks, changes, schedule]), LIMIT)

        then:
        pages.size() == 2
        sectionsOf(pages[0]) == [run, risks, MessageSections.text(null, ['This proposal continues in the thread.'])]
        sectionsOf(pages[1]) == [changes, schedule]
    }

    def "a table that fits only in the next message moves there whole under its heading"() {
        given:
        def run = list('Proposed changes: 20', 20, 'change')
        def risks = table(15)
        int room = LIMIT - SlackMessagePages.mrkdwn([run]).length()
        assert SlackMessagePages.mrkdwn([risks]).length() > room
        assert SlackMessagePages.mrkdwn([risks]).length() < LIMIT

        when:
        def pages = SlackMessagePages.split(message([run, risks]), LIMIT)

        then:
        pages.size() == 2
        !sectionsOf(pages[0]).any { it.kind == 'table' }
        sectionsOf(pages[1]) == [risks]
    }

    def "a table that fits in the room left stays in the channel message"() {
        given:
        def changes = list('Proposed changes: 40', 40, 'change')

        when:
        def pages = SlackMessagePages.split(message([table(3), changes]), LIMIT)

        then: 'the list is longer than a message, so it starts in the thread'
        sectionsOf(pages[0]) == [table(3), MessageSections.text(null, ['This proposal continues in the thread.'])]
        unitsOf(pages.drop(1), changes.heading) == changes.entries
    }

    def "a table longer than one message repeats its header and omits no row"() {
        given:
        def run = MessageSections.text('Planning run eight-day', [])
        def risks = table(130)
        def after = MessageSections.text(null, ['Reply in this thread to change a Deadline.'])

        when:
        def pages = SlackMessagePages.split(message([run, risks, after]), LIMIT)
        def carrying = pages.findAll { page -> sectionsOf(page).any { it.kind == 'table' } }
        def pieces = carrying.collect { page -> sectionsOf(page).find { it.kind == 'table' } }

        then: 'the table needs several messages'
        carrying.size() > 2
        pages.every { textLength(it) <= LIMIT }

        and: 'every message that carries part of it has the header and whole rows'
        pieces.every { it.columns == COLUMNS && it.id == 'deadline-risk' }
        pieces*.heading == [risks.heading] + [risks.heading + ' (continued)'] * (pieces.size() - 1)
        pieces.every { piece -> piece.rows.every { it.size() == 3 && it[1].url && it[2] == 'scheduled to finish after Deadline' } }

        and: 'the rows are all there, once, in their original order'
        pieces.collectMany { it.rows } == risks.rows
        pieces.collectMany { it.rows }*.getAt(0) == (1..130)*.toString()

        and: 'each native table block starts with the header row'
        carrying.every { page ->
            def block = SlackMessagePages.blocks(sectionsOf(page), 'prop-1-1').find { it.type == 'table' }
            block.rows[0]*.text == COLUMNS && block.rows.size() == sectionsOf(page).find { it.kind == 'table' }.rows.size() + 1
        }

        and: 'what follows the table follows its last rows'
        sectionsOf(pages.last()).last() == after
    }

    def "a table never exceeds the row limit of a Slack table block"() {
        given: 'short rows whose text would fit one message'
        def risks = MessageSections.table('deadline-risk', 'Deadline risk', ['#'], (1..150).collect { [it.toString()] })
        assert SlackMessagePages.mrkdwn([risks]).length() < LIMIT

        when:
        def pieces = SlackMessagePages.split(message([risks]), LIMIT)
            .collect { page -> sectionsOf(page).find { it.kind == 'table' } }

        then:
        pieces*.rows*.size() == [99, 51]
        pieces.collectMany { it.rows } == risks.rows
    }

    def "a message carries one table, so a second table starts the next message"() {
        given:
        def first = table(2)
        def second = MessageSections.table('other', 'Other table', ['#'], [['1'], ['']])

        when:
        def pages = SlackMessagePages.split(message([first, second]), LIMIT)

        then:
        pages.collect { page -> sectionsOf(page).findAll { it.kind == 'table' } } == [[first], [second]]

        and: 'an empty cell is sent as a dash, because Slack refuses an empty one'
        SlackMessagePages.blocks(sectionsOf(pages[1]), 'x').find { it.type == 'table' }.rows*.getAt(0)*.text == ['#', '1', '-']
    }

    def "a table row that cannot fit one message is refused rather than cut"() {
        when:
        SlackMessagePages.split(message([table(2, 'r' * 3100)]), LIMIT)

        then:
        thrown(IllegalArgumentException)
    }

    def "a list longer than one message repeats its heading at whole entries"() {
        given:
        def changes = list('Proposed changes: 90', 90, 'change')

        when:
        def pages = SlackMessagePages.split(message([changes]), LIMIT)

        then:
        pages.size() > 2
        pages.collect { sectionsOf(it)[0].heading } ==
            ['Proposed changes: 90'] + ['Proposed changes: 90 (continued)'] * (pages.size() - 1)
        unitsOf(pages, 'Proposed changes: 90') == changes.entries
    }

    def "a message without sections continues at paragraph and line boundaries"() {
        given:
        List<String> paragraphs = (1..12).collect { int p -> (1..8).collect { "paragraph ${p} line ${it} " + ('x' * 40) }.join('\n') }
        def plain = Message.builder().kind('approval_status').body(paragraphs.join('\n\n')).destination('C123')
            .idempotencyKey('reply').createdAt(Instant.parse('2026-08-07T12:00:00Z')).build()

        when:
        def pages = SlackMessagePages.split(plain, LIMIT)
        def texts = pages.collect { SlackMessagePages.mrkdwn(sectionsOf(it)) }

        then: 'twelve paragraphs of about 480 characters need two messages'
        pages.size() == 2
        texts.every { it.length() <= LIMIT }
        texts[0].endsWith('\n\nThis message continues in the thread.')
        texts.join('\n\n').replace('\n\nThis message continues in the thread.', '') == paragraphs.join('\n\n')
    }

    def "one unbroken entry longer than a message continues at spaces with its text kept"() {
        given:
        String paragraph = (1..900).collect { "word${it}" }.join(' ')
        def plain = Message.builder().kind('approval_status').body(paragraph).destination('C123')
            .idempotencyKey('reply').createdAt(Instant.parse('2026-08-07T12:00:00Z')).build()
        assert paragraph.length() > 2 * LIMIT

        when:
        def texts = SlackMessagePages.split(plain, LIMIT).collect { SlackMessagePages.mrkdwn(sectionsOf(it)) }

        then:
        texts.size() == 3
        texts.every { it.length() <= LIMIT }
        texts.join(' ').replace('\n\nThis message continues in the thread.', '')
            .split(/\s+/).toList() == paragraph.split(' ').toList()
    }

    def "text is escaped for mrkdwn and a task is a link labelled by its title"() {
        given:
        def sections = [
            MessageSections.text('Proposed changes: 1 <b>', [
                ['- ', MessageSections.link('Fix <script> & ship\nnow', 'https://app.todoist.com/app/task/42'), ' — a > b']]),
            table(1)
        ]

        expect:
        SlackMessagePages.mrkdwn(sections) == '*Proposed changes: 1 &lt;b&gt;*\n' +
            '- <https://app.todoist.com/app/task/42|Fix &lt;script&gt; &amp; ship now> — a &gt; b\n\n' +
            '*Deadline risk: 1 tasks need a decision*\n' +
            '# | Task | Reason\n' +
            '1 | <https://app.todoist.com/app/task/1|Task 1> | scheduled to finish after Deadline'
    }

    def "a link target Slack cannot carry is shown as its label only"() {
        expect:
        SlackMessagePages.mrkdwn([MessageSections.text(null, [[MessageSections.link('Title', url)]])]) == 'Title'

        where:
        url << ['javascript:alert(1)', 'https://example.com/a|<!channel>', 'https://example.com/a b', null]
    }

    def "blocks show text as one section and a table as a native table under its heading"() {
        given:
        def sections = [MessageSections.text('Planning run eight-day', []), table(2),
                        MessageSections.text(null, ['Reply in this thread.']), list('Proposed changes: 1', 1)]

        when:
        def blocks = SlackMessagePages.blocks(sections, 'prop-1-2')

        then:
        blocks*.type == ['section', 'table', 'section']
        blocks[0].text == [type: 'mrkdwn', text: '*Planning run eight-day*\n\n*Deadline risk: 2 tasks need a decision*']
        blocks[1].block_id == 'deadline-risk-prop-1-2-1'
        blocks[1].rows == [
            [[type: 'raw_text', text: '#'], [type: 'raw_text', text: 'Task'], [type: 'raw_text', text: 'Reason']],
            [[type: 'raw_text', text: '1'],
             [type: 'rich_text', elements: [[type: 'rich_text_section', elements: [
                 [type: 'link', url: 'https://app.todoist.com/app/task/1', text: 'Task 1']]]]],
             [type: 'raw_text', text: 'scheduled to finish after Deadline']],
            [[type: 'raw_text', text: '2'],
             [type: 'rich_text', elements: [[type: 'rich_text_section', elements: [
                 [type: 'link', url: 'https://app.todoist.com/app/task/2', text: 'Task 2']]]]],
             [type: 'raw_text', text: 'scheduled to finish after Deadline']]
        ]
        blocks[2].text.text.startsWith('Reply in this thread.\n\n*Proposed changes: 1*\n- <https://app.todoist.com/app/task/1|entry 1>')
    }
}

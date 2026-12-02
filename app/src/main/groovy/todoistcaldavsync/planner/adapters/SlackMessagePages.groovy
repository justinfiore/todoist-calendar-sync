package todoistcaldavsync.planner.adapters

import todoistcaldavsync.planner.domain.DeliveryReceipt
import todoistcaldavsync.planner.domain.Message
import todoistcaldavsync.planner.messaging.MessageRenderer
import todoistcaldavsync.planner.messaging.MessageSections

/**
 * Fits a message's sections into Slack messages. What does not fit one message continues in
 * later messages, in order, at section boundaries. Nothing is dropped and no entry or table row
 * is cut. A section stays whole in the message where it fits and moves whole to the next message
 * when it fits only there. One longer than a message starts a message of its own and continues
 * with its heading repeated, a table also with its column header.
 */
final class SlackMessagePages {
    /** Slack accepts at most 100 rows in a table block, the header row included. */
    static final int MAX_TABLE_ROWS = 100
    private static final String SEPARATOR = '\n\n'
    private static final int MIN_ENTRY_BUDGET = 16

    private SlackMessagePages() {}

    /**
     * The ordered Slack messages for {@code message}: the message itself when it fits in
     * {@code limit} characters of mrkdwn, otherwise one self-contained message per page, each with
     * its own idempotency key. The first page says that the message continues.
     */
    static List<Message> split(Message message, int limit, boolean threaded = true) {
        List<Map> sections = MessageSections.of(message)
        List<List<Map>> pages = pack(sections, limit, 0)
        if (pages.size() <= 1) return [message]
        String subject = message.kind == MessageRenderer.KIND_PROPOSAL ? 'proposal' : 'message'
        Map notice = MessageSections.text(null,
            ["This ${subject} continues in ${threaded ? 'the thread' : 'the next message'}.".toString()])
        pages = pack(sections, limit, mrkdwn([notice]).length() + SEPARATOR.length())
        pages[0] = pages[0] + [notice]
        int count = pages.size()
        (0..<count).collect { int index ->
            Map metadata = new LinkedHashMap(message.metadata ?: [:])
            metadata[MessageSections.KEY] = pages[index]
            metadata.page = [index: index + 1, count: count]
            Message.builder().kind(message.kind).subject(index == 0 ? message.subject : null)
                .body(MessageSections.plainText(pages[index])).destination(message.destination)
                .planId(message.planId).planVersion(message.planVersion).planHash(message.planHash)
                .proposalId(message.proposalId)
                .idempotencyKey("${message.idempotencyKey}#page-${index + 1}of${count}")
                .createdAt(message.createdAt).metadata(metadata).build()
        }
    }

    /**
     * The page as it is posted once {@code first} is the receipt of the first page: a reply in the
     * thread the message already belongs to, or else in the thread the first page started.
     */
    static Message inThread(Message page, DeliveryReceipt first) {
        String thread = page.metadata.threadTs ?: first?.providerMessageId
        thread ? page.withDeliveryKey(page.idempotencyKey, [threadTs: thread]) : page
    }

    /** The mrkdwn text of a message: every section, with tables as one line per row. */
    static String mrkdwn(List<Map> sections) {
        sections.collect { sectionMrkdwn(it) }.join(SEPARATOR)
    }

    /** Block Kit content: consecutive text as one section block, each table as a native table block. */
    static List<Map> blocks(List<Map> sections, String blockIdSuffix) {
        List<Map> out = []
        List<String> text = []
        Closure flush = {
            if (text) out << [type: 'section', text: [type: 'mrkdwn', text: text.join(SEPARATOR)]]
            text = []
        }
        sections.eachWithIndex { Map section, int index ->
            if (section.kind != MessageSections.KIND_TABLE) {
                text << sectionMrkdwn(section)
                return
            }
            if (section.heading) text << heading(section)
            flush()
            String blockId = "${section.id ?: 'table'}-${blockIdSuffix}-${index}"
            out << [type: 'table', block_id: blockId.take(255), rows: tableRows(section)]
        }
        flush()
        out
    }

    private static List<List<Map>> pack(List<Map> sections, int limit, int firstPageReserve) {
        List<List<Map>> pages = [[]]
        int used = 0
        Closure<Integer> capacity = { int page -> limit - (page == 0 ? firstPageReserve : 0) }
        sections.findAll { units(it) || it.heading }.each { Map section ->
            int length = sectionMrkdwn(section).length()
            int room = capacity(pages.size() - 1) - used - (pages[-1] ? SEPARATOR.length() : 0)
            // Slack accepts one table block in a message.
            boolean secondTable = section.kind == MessageSections.KIND_TABLE &&
                pages[-1].any { it.kind == MessageSections.KIND_TABLE }
            if (!secondTable && fits(section, room)) {
                used += length + (pages[-1] ? SEPARATOR.length() : 0)
                pages[-1] << section
                return
            }
            if (pages[-1]) pages << []
            int firstPiecePage = pages.size() - 1
            List<Map> pieces = fits(section, capacity(firstPiecePage)) ? [section]
                : continued(section, { int piece -> capacity(firstPiecePage + piece) })
            pieces.eachWithIndex { Map piece, int index ->
                if (index > 0) pages << []
                pages[-1] << piece
                used = sectionMrkdwn(piece).length()
            }
        }
        pages
    }

    /** A section longer than one message, as pieces of whole entries or rows under a repeated header. */
    private static List<Map> continued(Map section, Closure<Integer> capacity) {
        boolean table = section.kind == MessageSections.KIND_TABLE
        if (!units(section)) return continued(MessageSections.text(null, [section.heading]), capacity)
        List<Map> pieces = []
        List current = []
        LinkedList queue = new LinkedList(units(section))
        while (queue) {
            Object unit = queue.removeFirst()
            int room = capacity(pieces.size())
            if (fits(piece(section, current + [unit], !pieces.isEmpty()), room)) {
                current << unit
                continue
            }
            if (current) {
                pieces << piece(section, current, !pieces.isEmpty())
                current = []
                queue.addFirst(unit)
                continue
            }
            if (table) throw new IllegalArgumentException('A table row does not fit in one Slack message')
            int budget = room - sectionMrkdwn(piece(section, [], true)).length() - 1
            if (budget < MIN_ENTRY_BUDGET) throw new IllegalArgumentException('A section heading does not fit in one Slack message')
            wrapEntry(unit as List, budget).reverseEach { queue.addFirst(it) }
        }
        if (current) pieces << piece(section, current, !pieces.isEmpty())
        pieces
    }

    private static Map piece(Map section, List units, boolean continuation) {
        Map piece = new LinkedHashMap(section)
        piece[section.kind == MessageSections.KIND_TABLE ? 'rows' : 'entries'] = units
        if (continuation && section.heading) piece.heading = "${section.heading} (continued)".toString()
        piece
    }

    private static List units(Map section) {
        (section.kind == MessageSections.KIND_TABLE ? section.rows : section.entries) as List ?: []
    }

    private static boolean fits(Map section, int room) {
        if (section.kind == MessageSections.KIND_TABLE && units(section).size() + 1 > MAX_TABLE_ROWS) return false
        sectionMrkdwn(section).length() <= room
    }

    /**
     * Last resort for a single entry longer than one message, such as an unbroken paragraph in a
     * free-text reply: continue it at spaces. Its text is kept; a link that cannot fit loses only
     * its link markup.
     */
    private static List<List> wrapEntry(List entry, int budget) {
        List tokens = entry.collectMany { Object span ->
            if (span instanceof Map && mrkdwnSpan(span).length() <= budget) return [span]
            String raw = span instanceof Map ? "${span.text} ${span.url ?: ''}".trim() : span.toString()
            (raw =~ /\S+\s*|\s+/).collect { it.toString() }.collectMany { String word ->
                // Escaping grows a character to at most five, so a fifth of the budget always fits.
                escape(word).length() <= budget ? [word] : (word.toList().collate(Math.max(1, budget.intdiv(5))))*.join('')
            }
        }
        List<List> lines = [[]]
        int used = 0
        tokens.each { Object token ->
            int length = mrkdwnSpan(token).length()
            if (lines[-1] && used + length > budget) {
                lines << []
                used = 0
            }
            if (token instanceof String && lines[-1] && lines[-1][-1] instanceof String) {
                lines[-1][-1] = lines[-1][-1] + token
            } else {
                lines[-1] << token
            }
            used += length
        }
        lines
    }

    private static String sectionMrkdwn(Map section) {
        List<String> lines = []
        if (section.heading) lines << heading(section)
        if (section.kind == MessageSections.KIND_TABLE) {
            lines << (section.columns as List).collect { escape(it.toString()) }.join(' | ')
            (section.rows as List<List>).each { List row -> lines << row.collect { mrkdwnSpan(it) }.join(' | ') }
        } else {
            (section.entries as List<List>).each { List spans -> lines << spans.collect { mrkdwnSpan(it) }.join('') }
        }
        lines.join('\n')
    }

    private static String heading(Map section) {
        "*${escape(section.heading.toString())}*"
    }

    private static String mrkdwnSpan(Object span) {
        if (!(span instanceof Map)) return escape(span.toString())
        String label = escape(span.text?.toString() ?: '').replaceAll(/[\r\n]+/, ' ')
        String url = linkUrl(span)
        if (url == null) return label
        label ? "<${url.replace('&', '&amp;')}|${label}>" : "<${url.replace('&', '&amp;')}>"
    }

    /** A link target Slack link syntax can carry; anything else is shown as its label only. */
    private static String linkUrl(Map span) {
        String url = span.url?.toString()
        url ==~ /https?:\/\/[^\s<>|]+/ ? url : null
    }

    private static List<List<Map>> tableRows(Map section) {
        List<List<Map>> rows = [(section.columns as List).collect { [type: 'raw_text', text: it.toString()] }]
        (section.rows as List<List>).each { List row ->
            rows << row.collect { Object cell ->
                String url = cell instanceof Map ? linkUrl(cell) : null
                String text = cell instanceof Map ? (cell.text?.toString() ?: '') : cell.toString()
                url ? [type: 'rich_text', elements: [[type: 'rich_text_section', elements: [[
                        type: 'link', url: url, text: text ?: url]]]]]
                    : [type: 'raw_text', text: text ?: '-'] // Slack refuses an empty cell
            }
        }
        rows
    }

    private static String escape(String raw) {
        SlackMessagingGateway.escapeMrkdwn(raw)
    }
}

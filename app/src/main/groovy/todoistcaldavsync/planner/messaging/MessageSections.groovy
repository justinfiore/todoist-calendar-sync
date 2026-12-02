package todoistcaldavsync.planner.messaging

import todoistcaldavsync.planner.domain.Message

/**
 * Provider-neutral structure of a message, stored under {@link #KEY} in message metadata so it
 * survives JSON persistence. A message is an ordered list of sections; an adapter that cannot
 * fit them in one provider message continues at section boundaries.
 *
 * <ul>
 *   <li>Text section: {@code [kind: 'text', heading: String?, entries: List<entry>]}.</li>
 *   <li>Table section: {@code [kind: 'table', id: String, heading: String?, columns: List<String>,
 *       rows: List<List<span>>]}. A row is never cut.</li>
 * </ul>
 * An entry is a list of spans and is never cut. A span is a String or a link
 * {@code [text: String, url: String]}.
 */
final class MessageSections {
    static final String KEY = 'sections'
    static final String KIND_TEXT = 'text'
    static final String KIND_TABLE = 'table'

    private MessageSections() {}

    static Map link(String text, String url) {
        url ? [text: text ?: '', url: url] : [text: text ?: '']
    }

    static Map text(String heading, List entries) {
        Map section = [kind: KIND_TEXT, entries: (entries ?: []).collect { entry(it) }]
        if (heading) section.heading = heading
        section
    }

    static Map table(String id, String heading, List<String> columns, List<List> rows) {
        Map section = [kind: KIND_TABLE, id: id, columns: new ArrayList<String>(columns),
                       rows: rows.collect { List row -> row.collect { span(it) } }]
        if (heading) section.heading = heading
        section
    }

    /** The sections a message declares, or its body as one text section per paragraph. */
    static List<Map> of(Message message) {
        def declared = message?.metadata?.get(KEY)
        if (declared instanceof List && !declared.isEmpty()) return declared as List<Map>
        fromBody(message?.body)
    }

    static List<Map> fromBody(String body) {
        (body ?: '').split(/\n[ \t]*\n/).collect { String paragraph ->
            paragraph.split('\n').findAll { it.trim() }.collect { [it] }
        }.findAll { it }.collect { text(null, it) }
    }

    /** Plain-text rendering used as the provider-neutral message body. */
    static String plainText(List<Map> sections) {
        sections.collect { Map section ->
            List<String> lines = []
            if (section.heading) lines << section.heading.toString()
            if (section.kind == KIND_TABLE) {
                lines << (section.columns as List).join(' | ')
                (section.rows as List<List>).each { List row -> lines << row.collect { plainSpan(it) }.join(' | ') }
            } else {
                (section.entries as List<List>).each { List spans -> lines << spans.collect { plainSpan(it) }.join('') }
            }
            lines.join('\n')
        }.join('\n\n') + '\n'
    }

    private static List entry(Object value) {
        value instanceof List ? (value as List).collect { span(it) } : [span(value)]
    }

    private static Object span(Object value) {
        value instanceof Map ? link(value.text?.toString(), value.url?.toString()) : (value == null ? '' : value.toString())
    }

    private static String plainSpan(Object span) {
        if (!(span instanceof Map)) return span.toString()
        span.url ? "${span.text} <${span.url}>" : span.text.toString()
    }
}

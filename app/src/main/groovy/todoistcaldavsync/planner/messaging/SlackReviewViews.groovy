package todoistcaldavsync.planner.messaging

import todoistcaldavsync.planner.adapters.SlackMessagePages
import todoistcaldavsync.planner.domain.Message
import todoistcaldavsync.planner.domain.Plan

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** Native Block Kit presentation. All state and authority stay on the server. */
final class SlackReviewViews {
    static final int PAGE_SIZE = 4
    static final Map SECTIONS = [changes: 'Changes', risks: 'Deadline risks', agenda: 'By day', comparison: 'Since last revision',
        feedback_conflicts: 'Feedback not satisfied']

    static Message brief(Message message, String reference, String status = 'ACTIVE') {
        Map f = message.metadata.reviewFacts as Map
        List<Map> sections = [MessageSections.text(null, [
            "Planning run ${message.metadata.planningRun} · ${formatTime(f.rangeStart, f.zone)} to ${formatTime(f.rangeEnd, f.zone)} (${f.zone})",
            "Revision ${f.revision} · ${statusText(status)}",
            "${f.changeCount} proposed changes · ${f.safeCount} apply-safe eligible change records",
            "${f.risks.size()} unresolved Deadline risks · ${f.unchangedCount} unchanged placements",
            "Full text: reply `details ${message.proposalId} ${message.planHash.take(12)}` in this thread."
        ])]
        if (f.feedbackConflicts) sections << MessageSections.text(null,
            ["Feedback not satisfied for ${f.feedbackConflicts.size()} protected ${f.feedbackConflicts.size() == 1 ? 'task' : 'tasks'}. Inspect Feedback not satisfied in review."])
        Map copy = message.toMap()
        copy.body = MessageSections.plainText(sections)
        copy.metadata = new LinkedHashMap(message.metadata) + [(MessageSections.KEY): sections,
            reviewReference: reference, reviewMode: true]
        Message.fromMap(copy)
    }

    static String statusText(String status) {
        status == 'ACTIVE' ? 'Awaiting review. Nothing applied.' :
            status == 'APPLIED' ? 'Applied. Unresolved risks remain.' :
            "${status}. No additional application is authorized by browsing."
    }

    static Map view(Map review, Map state, String token) {
        Message m = Message.fromMap(review.message as Map)
        Map f = m.metadata.reviewFacts as Map
        List<Map> blocks = []
        blocks << section("*Planning run ${escape(m.metadata.planningRun)} · Revision ${f.revision}*\n" +
            "${formatTime(f.rangeStart, f.zone)} to ${formatTime(f.rangeEnd, f.zone)} (${escape(f.zone)})\n" +
            "${escape(statusText(review.status.toString()))}\n" +
            "*${f.changeCount} changes · ${f.safeCount} apply-safe eligible change records*\n" +
            "*${f.risks.size()} unresolved Deadline risks* · ${f.unchangedCount} unchanged placements")
        blocks << section("Candidate: `${escape(m.proposalId)}` · `${m.planHash.take(12)}`")
        if (f.feedbackConflicts) {
            blocks << section("*⚠️ Feedback not satisfied for ${f.feedbackConflicts.size()} protected ${f.feedbackConflicts.size() == 1 ? 'task' : 'tasks'}*\nProtected placements were kept. Other planning continued; accepting feedback does not mean every request could be fulfilled.")
            blocks << actions([button('Inspect feedback conflicts', 'feedback_conflicts')])
        }
        if (review.previousProposalId && !review.comparison?.available)
            blocks << section('Comparison unavailable: trustworthy predecessor or reviewed range is missing. Changes uses the calendar baseline.')
        blocks << actions([button('Inspect remaining risks', 'risks'), button('Full text in thread', 'details')])
        String screen = state.screen ?: 'plan'
        if (state.notice) blocks << section(escape(localDates(state.notice, f.zone.toString())))
        if (screen == 'apply') {
            blocks << section("*Apply revision ${f.revision}?*\nApply the full candidate in the reviewed range through existing safety gates. " +
                "${f.changeCount} change records; ${f.safeCount} apply-safe eligible. This is not safe-only application.\n" +
                "*${f.risks.size()} unresolved risks remain, even after successful application.* Approval does not guarantee successful writes.")
            blocks << actions([button('Keep reviewing', 'back'), button('Inspect risks first', 'risks')])
            if (review.status == 'ACTIVE') blocks << actions([button('Confirm application', 'apply', 'primary')])
        } else if (screen == 'feedback') {
            blocks << section('*Temporary planning feedback*\nThis request is bound to this candidate. It cannot edit source Todoist fields or apply a plan. ' +
                'Explicitly repeat any earlier temporary duration you want to retain. Only supported deterministic or validated AI overrides can run.')
            blocks << [type: 'input', block_id: 'feedback', label: plain('Temporary planning feedback'),
                element: [type: 'plain_text_input', action_id: 'request', multiline: true, max_length: 3000] +
                    (state.feedbackText ? [initial_value: state.feedbackText] : [:])]
            blocks << actions([button('Preview interpretation', 'preview', 'primary'), button('Back to plan', 'back')])
        } else if (screen == 'interpreting') {
            blocks << section('*⏳ Interpreting your feedback…*\nPlease wait. No revision has been generated and nothing has been applied.')
            blocks << [type: 'divider']
            blocks << [type: 'header', text: plain('Feedback interpretation response')]
            blocks << section('⏳ Loading interpretation… Your interpreted feedback will appear here when it is ready.')
            blocks << [type: 'divider']
        } else if (screen == 'revision_status') {
            blocks << [type: 'divider']
            blocks << [type: 'header', text: plain('Revision generation status')]
            Map labels = [queued: '⏳ Revision request queued', generating: '⏳ Generating revision…',
                complete: '✅ Revision ready for review', refused: '⚠️ Revision request needs attention',
                recovering: '⏳ Revision not finished; recovery pending']
            blocks << section('*' + (labels[state.revisionPhase] ?: labels.queued) + '*\n' +
                escape(localDates(state.revisionMessage ?: 'Waiting for the planner to process your confirmed request.', f.zone.toString())))
            blocks << section('Nothing has been applied. Closing this panel does not cancel accepted work. The proposal thread keeps the progress and result messages.')
            blocks << [type: 'divider']
            if (state.revisionPhase == 'complete' && review.latestReference)
                blocks << actions([button('Review new revision', 'latest', 'primary')])
            blocks << actions([button('Back to plan', 'back')])
        } else if (screen == 'confirm_feedback') {
            blocks << section('*Confirm temporary planning feedback*')
            blocks << [type: 'divider']
            blocks << [type: 'header', text: plain('Feedback interpretation response')]
            List<String> parts = chunks(escape(localDates(state.interpretation ?: 'Interpretation unavailable', f.zone.toString())))
            int page = Math.max(0, Math.min((state.detailPage ?: 0) as int, parts.size() - 1))
            blocks << section(parts[page])
            blocks << section("Interpretation page ${page + 1} of ${parts.size()}")
            blocks << [type: 'divider']
            List<Map> paging = []
            if (page > 0) paging << button('Previous interpretation', 'detail_previous')
            if (page + 1 < parts.size()) paging << button('Next interpretation', 'detail_next')
            if (paging) blocks << actions(paging)
            blocks << section('No source fields will change. Nothing will be applied. A new candidate requires separate application confirmation.')
            blocks << actions([button('Edit request', 'feedback'), button('Back to plan', 'back')])
            blocks << actions([button('Generate revision', 'generate', 'primary')])
            blocks << section('✅ Feedback Interpretation Completed')
        } else if (screen == 'detail') {
            List<String> parts = chunks(detail(state.entry as Map, f.zone.toString(), state.detailedReasoning == true))
            int page = Math.max(0, Math.min((state.detailPage ?: 0) as int, parts.size() - 1))
            blocks << section(parts[page])
            blocks << section("Detail page ${page + 1} of ${parts.size()}")
            blocks << actions(([button('Back to plan', 'back')] + (page > 0 ? [button('Previous detail', 'detail_previous')] : []) +
                (page + 1 < parts.size() ? [button('Next detail', 'detail_next')] : [])))
        } else {
            String selected = state.section ?: (review.comparison?.available ? 'comparison' : 'changes')
            List options = SECTIONS.collect { k, v -> [text: plain(v), value: k] }
            blocks << [type: 'actions', elements: [[type: 'static_select', action_id: 'review_section',
                placeholder: plain('Review section'), options: options, initial_option: options.find { it.value == selected }]]]
            List<Map> entries
            if (selected == 'comparison') {
                Map c = review.comparison ?: [available: false]
                blocks << section(c.available ? "*Since last revision*\n${c.previousRiskCount} → ${c.riskCount} risks; " +
                    "${c.remainingRisks} preexisting risks remain. ${c.unchanged} unchanged member placements in shared scope.\n" +
                    (c.rangeChanged ? "*Reviewed range changed.*\nPrevious: ${escape(localDates(c.previousRange, f.zone.toString()))}\nCurrent: ${escape(localDates(c.currentRange, f.zone.toString()))}" :
                        'Reviewed range unchanged. Request acceptance alone does not establish improvement.') :
                    'Comparison unavailable: trustworthy predecessor or reviewed range is missing.')
                entries = c.entries ?: []
            } else if (selected == 'feedback_conflicts') {
                blocks << section('*Feedback not satisfied*\nThese tasks stayed in protected placements. Their conflicting temporary time requests were not fulfilled. No source fields changed.')
                entries = f.feedbackConflicts ?: []
            } else if (selected == 'risks') {
                blocks << section('*Deadline risks need a decision*\nThese warnings describe this proposal, not proof that no feasible schedule exists.\n' +
                    '*Source-edit authority:* explicit numbered thread replies can change native Todoist Deadline or priority immediately after validation. ' +
                    'Temporary planning feedback cannot do this.\n' +
                    ((f.revision as int) > 1 ? "Begin a source-edit reply with `proposal ${escape(m.proposalId)}` on its own line, then " : 'In this proposal thread, reply with ') +
                    'e.g. `1 elevate to P2` or `change deadline to Dec 5 for 2`.')
                entries = f.risks.collect { new LinkedHashMap(it) + [title: it.content] }
            } else if (selected == 'agenda') {
                String date = state.date ?: Instant.parse(f.rangeStart).atZone(ZoneId.of(f.zone)).toLocalDate().toString()
                state.date = date
                blocks << [type: 'actions', elements: [[type: 'datepicker', action_id: 'review_date', initial_date: date,
                    placeholder: plain('Agenda date')], button(state.includeUnchanged ? 'Hide unchanged context' : 'Show unchanged context', 'unchanged')]]
                blocks << section("*By day · ${escape(date)}*\nProposed-placement agenda only. Omitted time is not proof of free capacity. Whole-week grids are deferred.")
                blocks << actions([button(state.detailedReasoning ? 'Hide detailed reasoning' : 'Show detailed reasoning', 'reasoning')])
                entries = f.agenda.findAll { Map row ->
                    row.start && Instant.parse(row.start).atZone(ZoneId.of(f.zone)).toLocalDate().toString() <= date &&
                        Instant.parse(row.end).minusNanos(1).atZone(ZoneId.of(f.zone)).toLocalDate().toString() >= date &&
                        (state.includeUnchanged || !row.unchanged)
                }.sort { a, b -> a.start <=> b.start }
            } else {
                blocks << section('*Changes · Calendar baseline → candidate*')
                blocks << actions([button(state.detailedReasoning ? 'Hide detailed reasoning' : 'Show detailed reasoning', 'reasoning')])
                entries = f.changes
            }
            int pages = Math.max(1, (int) Math.ceil(entries.size() / (double) PAGE_SIZE))
            int page = Math.max(0, Math.min((state.page ?: 0) as int, pages - 1))
            state.page = page
            state.section = selected
            List<Map> visible = entries.drop(page * PAGE_SIZE).take(PAGE_SIZE)
            state.visible = visible
            blocks << section("${entries.size()} entries · Page ${page + 1} of ${pages}")
            if (!visible) blocks << section('No entries for this section/date and filter.')
            visible.eachWithIndex { Map row, int index ->
                if (index) blocks << [type: 'divider']
                String text = summary(row, f.zone.toString(), state.detailedReasoning == true)
                boolean omitted = text.length() > 2800 || localDates(row.reason ?: 'Reason unavailable', f.zone.toString()).length() > 500 ||
                    (row.title ?: row.content ?: 'Untitled task').toString().length() > 160 ||
                    (row.number && (row.projectName ?: row.projectId ?: 'Unavailable').toString().length() > 160) || row.conflict
                Map entry = [type: 'section', text: [type: 'mrkdwn', text: text.take(2800)]]
                if (omitted) entry.accessory = button('Task details', "task_${index}")
                blocks << entry
            }
            List<Map> paging = []
            if (page > 0) paging << button('Previous', 'previous')
            if (page + 1 < pages) paging << button('Next', 'next')
            if (paging) blocks << actions(paging)
            if (review.status == 'ACTIVE') blocks << actions([button('Request a revision', 'feedback'), button('Review application', 'confirm_apply', 'primary')])
            else if (review.latestReference) blocks << actions([button('Open latest explicitly', 'latest')])
        }
        Map view = [type: 'modal', callback_id: 'review_feedback', private_metadata: token,
            title: plain('Plan review'), close: plain('Leave unapproved'), blocks: blocks]
        if (screen == 'feedback') view.submit = plain('Preview interpretation')
        view
    }

    static Map button(String label, String action, String style = null) {
        Map b = [type: 'button', action_id: "review_${action}", text: plain(label), value: action]
        if (style) b.style = style
        b
    }
    static Map plain(Object text) { [type: 'plain_text', text: text.toString()] }
    static Map section(String text) { [type: 'section', text: [type: 'mrkdwn', text: text]] }
    static Map actions(List<Map> elements) { [type: 'actions', elements: elements] }
    static String escape(Object value) { (value == null ? 'Unavailable' : value.toString()).replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;') }
    static String link(Map row, int limit = 160) {
        String title = (row.title ?: row.content ?: 'Untitled task').toString()
        if (limit > 0 && title.length() > limit) title = title.take(limit - 1) + '…'
        row.url ? "<${row.url}|${escape(title)}>" : escape(title)
    }
    static String formatTime(Object value, String zone) {
        value ? DateTimeFormatter.ofPattern('EEE MMM d, yyyy h:mm a z', Locale.US).format(Instant.parse(value.toString()).atZone(ZoneId.of(zone))) : 'No placement'
    }
    /** Presentation only: retained facts, constraint values and confirmation hashes stay unchanged. */
    static String localDates(Object text, String zone) {
        (text ?: '').toString().replaceAll(/\b\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})\b/) { String timestamp ->
            try { formatTime(timestamp, zone) }
            catch (DateTimeParseException ignored) { timestamp } // Model prose is not a validated instant field.
        }
    }
    private static String dailyWindow(String value) {
        value.split('-').collect { LocalTime.parse(it).format(DateTimeFormatter.ofPattern('h:mm a', Locale.US)) }.join(' to ')
    }
    static String feedbackInterpretation(Plan plan, Collection suggestions, Map pending, String zone) {
        Map<String, List> byTask = new LinkedHashMap<>()
        suggestions.each { suggestion ->
            suggestion.taskIds.each { String id ->
                if (!byTask.containsKey(id)) byTask[id] = []
                byTask[id] << suggestion
            }
        }
        String requests = byTask.collect { String id, List overrides ->
            String title = plan.tasks.find { it.id == id }.content
            List<String> lines = overrides.collect { s ->
                switch (s.overrideType) {
                    case 'not_before': return "Earliest start: ${formatTime(s.value, zone)}"
                    case 'not_after': return "Finish by: ${formatTime(s.value, zone)}"
                    case 'daily_window': return "Schedule only from ${dailyWindow(s.value.toString())} each day (${zone}). The whole task must fit within this interval."
                    case 'duration_minutes': return "Temporary duration: ${s.value} minutes"
                    case 'context_label': return "Temporary context: ${s.value}"
                    default: return "${s.overrideType}: ${s.value}"
                }
            }
            overrides*.rationale.findAll { it }.unique().each { rationale ->
                // Avoid colon-delimited time-range tokens in Slack prose as well as in the canonical display.
                String explanation = localDates(rationale, zone).replaceAll(/\b((?:[01]\d|2[0-3]):[0-5]\d)-((?:[01]\d|2[0-3]):[0-5]\d)\b/) { String all, String from, String to ->
                    dailyWindow("${from}-${to}")
                }
                lines << "Why: ${explanation}"
            }
            "• ${title} (${todoistcaldavsync.planner.recurrence.LifecycleSupport.taskLink(id)})\n    " + lines.join('\n    ')
        }.join('\n\n')
        requests + "\n\nScope: ${formatTime(pending.rangeStart, zone)} to ${formatTime(pending.rangeEnd, zone)}.\n" +
            "Timezone: ${zone}.\n\nConfirmation expires: ${formatTime(pending.expiresAt, zone)}.\n\n" +
            'These overrides apply only to the next candidate; source durations, labels, dates, Deadline and priority stay unchanged.\n' +
            'Date bounds outside this range leave tasks unscheduled here; they do not extend the range.\n' +
            'Protected placements cannot be moved by temporary feedback. The revision keeps them in place and explains any feedback it could not satisfy.'
    }
    static String reasoning(Map row, String zone) {
        String deadline = row.deadline ? Instant.parse(row.deadline.toString()).atZone(ZoneId.of(zone)).format(DateTimeFormatter.ofPattern('MM/dd')) :
            (row.deadlineDate ? LocalDate.parse(row.deadlineDate.toString()).format(DateTimeFormatter.ofPattern('MM/dd')) : null)
        String priority = row.priority instanceof Number ? "P${5 - row.priority.intValue()}" : (row.priority ?: 'unavailable')
        Map labels = [deadline: deadline ? "Deadline ${deadline}" : 'No deadline', priority: "Priority ${priority}", projectBatch: 'Project batch', context: 'Context',
            weather: 'Weather', softConflict: 'Soft conflict', contextSwitch: 'Context switch', move: 'Move penalty',
            fragmentation: 'Fragmentation']
        List<String> lines = []
        boolean taskScore = row.taskId && row.scoreTaskId == row.taskId && row.scoreParts instanceof Map
        (taskScore ? row.scoreParts : [:]).each { key, value ->
            if (key != 'total' && value) lines << "${labels[key] ?: key} ${value > 0 ? '+' : ''}${value}"
        }
        if (taskScore && row.scoreParts.total != null) lines << "Total score ${row.scoreParts.total} (this task)"
        else if (row.scoreParts || row.score != null || row.batchScore != null)
            lines << 'Task-level breakdown unavailable for this saved candidate. Generate a new revision to see task-level scores.'
        if (row.batchScore != null) lines << "Batch selection score ${row.batchScore} (weighted)"
        lines ? "\n>*Detailed reasoning*\n>" + lines.collect { "• ${escape(it)}" }.join('\n>') : ''
    }
    static String summary(Map row, String zone, boolean detailed = false) {
        String reason = localDates(row.reason ?: 'Reason unavailable', zone)
        if (reason.length() > 500) reason = reason.take(499) + '…'
        "${row.number ? row.number.toString() + '. ' : ''}${link(row)}${row.unchanged ? ' · Unchanged context' : ''}\n" +
            "${escape(row.effect ?: row.type ?: row.mode ?: 'Proposed placement')}\n" +
            (row.previousStart ? "Now / previous: ${formatTime(row.previousStart, zone)} → ${formatTime(row.previousEnd, zone)}\n" : '') +
            (row.start ? "Proposed: ${formatTime(row.start, zone)} → ${formatTime(row.end, zone)}\n" : '') +
            (row.number ? "Project: ${escape((row.projectName ?: row.projectId ?: 'Unavailable').toString().take(160))} · Deadline: ${escape(row.deadlineDate)} · ${escape(row.mode)} · ${escape(row.priority)}\n" : '') +
            "${escape(row.eligibility ?: '')}\n${escape(reason)}${detailed ? reasoning(row, zone) : ''}"
    }
    static String detail(Map row, String zone, boolean detailed = false) {
        // Plain full title is separate so a long link is never cut across blocks.
        "${link(row)}\n${escape(row.title ?: row.content)}\n${summary(row, zone, detailed)}\nComplete reason: ${escape(localDates(row.reason ?: 'Reason unavailable', zone))}" +
            (row.number ? "\nComplete project: ${escape(row.projectName ?: row.projectId)}" : '') +
            (row.conflict ? "\nPolicy conflict: ${escape(localDates(row.conflict, zone))}" : '')
    }
    static List<String> chunks(String value) {
        List<String> result = []
        for (int i = 0; i < value.length(); i += 2800) result << value.substring(i, Math.min(i + 2800, value.length()))
        result ?: ['Unavailable']
    }
}

# Slack Socket Mode integration

SmartPlanner uses Slack Socket Mode for its long-running Messaging Surface. Socket Mode opens an
outbound WebSocket from SmartPlanner to Slack, so the operator does **not** expose a public inbound
port or Request URL. Provider callbacks are acknowledged only after bounded local queue admission.
An acknowledgement means the event was accepted onto a lane, not that a substantive reply has been
delivered. `status`, `help`, and an empty command (which already means help) use a reserved
informational lane; every other event, including proposal-thread replies that merely look like those
words, stays on the work lane. Each lane has one worker and `event_queue_capacity` queued slots
(default 100, so at most that many queued plus one active per lane). A full work lane does not consume
informational capacity. When the selected lane is full or closed, event callbacks return non-success so
Socket Mode can redeliver and slash commands receive an explicit busy response; refused work is not
executed inline. Healthy Slack and local state are required for a usable reply: a stalled provider,
credential refresh, disk, or an active conflicting writer can still delay work commands. Informational
commands skip optional working-status calls so a stalled status endpoint cannot delay `status` or `help`.

Authoritative references:

- [Using Socket Mode](https://docs.slack.dev/apis/events-api/using-socket-mode/)
- [Java Slack SDK Socket Mode](https://docs.slack.dev/tools/java-slack-sdk/guides/socket-mode/)
- [`assistant.threads.setStatus`](https://docs.slack.dev/reference/methods/assistant.threads.setStatus/)
- [Slash commands](https://docs.slack.dev/interactivity/implementing-slash-commands/)

## Register the app

Generate the manifest **before** configuring providers or obtaining credentials. From a source
checkout, build the installed launcher once:

```bash
./gradlew :app:installDist
app/build/install/todoist-caldav-sync/bin/todoist-caldav-sync \
  --operation slack-app-manifest > smartplanner-slack-app.yaml
```

With `todoist-caldav-sync` installed on PATH, the private-channel QA setup is:

```bash
todoist-caldav-sync --operation slack-app-manifest \
  --slack-app-name 'SmartPlanner QA' --slack-channel-types private \
  --slack-command /smartplanner-qa \
  > smartplanner-slack-app.yaml
```

This offline operation writes only YAML to stdout. It needs no `-f`, `-l`, Todoist/Google/Slack
credentials, or provider configuration; it does not contact Slack, register/install an app, start
providers, or create state. Shell redirection creates the output file. Do not combine it with
planner/auth/provisioning flags.

- `--slack-app-name` sets the app name (default **SmartPlanner**, 1–35 characters). The bot name
  is derived in lowercase, replacing unsupported characters with underscores (for example,
  **SmartPlanner QA** → `smartplanner_qa`); names with no usable bot characters fall back to
  `smartplanner`.
- `--slack-channel-types public|private|both` defaults to `public`. Public selects
  `channels:history` / `message.channels`; private selects `groups:history` / `message.groups`
  **instead**. Choose `both` only when both channel types are needed.
- `--slack-command /smartplanner-qa` optionally changes the default `/smartplanner` slash command.
  Commands must contain 1–31 lowercase letters, digits, underscores, or hyphens after `/`.

Then the workspace owner performs the Slack-side steps:

1. Open [Your Apps](https://api.slack.com/apps), choose **Create New App → From a manifest**,
   select the intended workspace, and paste the generated YAML in the YAML editor.
2. Review the app name, permissions, events, and slash command, then create the app. Socket Mode
   and interactivity are enabled; no public inbound port or Request URL is needed.
3. Install the app to the workspace and explicitly invite it to the configured destination channel
   (including private channels). Updating scopes on an existing app requires reinstalling it.
4. Create an app-level token with `connections:write` and store the `xapp-*` value only in the
   environment variable named by `app_token_env`.
5. Store the bot `xoxb-*` token only in the environment variable named by `bot_token_env`.
6. Set `planner.messaging.app_name` and `planner.messaging.command` to the generated app name
   and slash command; set `destination` to the invited channel's ID. Generation does not edit config.

All variants retain `app_mentions:read`, `assistant:write`, `chat:write`, `commands`, and
`app_mention`. No DM, channel-discovery, channel-join, or admin scopes are requested. The packaged
template is `conf/smartplanner-slack-app-manifest.example.yaml`; the default generated manifest
matches that public-channel example. Do not grant private-channel scopes unless needed.

The template uses Slack's `agent_view` because new apps cannot use the older `assistant_view`.
The daemon still handles configured channel mentions, slash commands, and proposal-thread replies;
generation does not add DM handling. See the [manifest reference](https://docs.slack.dev/reference/app-manifest/)
for Slack's import constraints. Import/review in the owner workspace remains the final Slack-side check.

## Configure SmartPlanner

```yaml
planner:
  daemon:
    enabled: true
    startup_connectivity_check: true
    shutdown_timeout: PT20S
    planning_runs:
      - name: daily
        horizon: P3D
        interval: PT6H
        initial_delay: PT0S
        run_on_startup: true
      - name: weekly
        horizon: P7D
        interval: P1D
        initial_delay: PT5M
        run_on_startup: true

  messaging:
    enabled: true
    provider: slack
    slack_mode: socket_mode
    destination: C0123456789
    app_name: SmartPlanner
    command: /smartplanner
    bot_token_env: SLACK_BOT_TOKEN
    app_token_env: SLACK_APP_TOKEN
    working_status: "is working on your request…"
    loading_messages:
      - "is planning…"
      - "is checking Todoist and calendar capacity…"

  integration:
    feedback:
      allowed_actors: [U0123456789]
      rules:
        - name: approve
          pattern: "(?i)^\\s*(yes|approve|looks good)\\s*$"
          action: approve
        - name: reject
          pattern: "(?i)^\\s*(no|reject)(?:\\s+(?<reason>.*))?$"
          action: reject
        - name: replan
          pattern: "(?i)^\\s*(replan|try again)(?:\\s+(?<feedback>.*))?$"
          action: replan
```

Patterns are ordered Java regular expressions and use full-string matching; the first match wins.
Invalid patterns fail configuration validation. Unknown actors fail closed. Inline token fields are
rejected.

### Opt-in weekly calendar planning

The existing interval runs above retain fixed-delay scheduling and their startup defaults. To opt in,
replace selected run entries with the commented two-run example in
[`conf/todoist-planner.conf.example.yaml`](../conf/todoist-planner.conf.example.yaml). Each run requires
a unique `name`, a positive ISO-8601 `horizon` between PT5M and P90D, and exactly one trigger:
`interval` (or its existing `periodicity` alias), or `calendar`. A calendar map accepts only
`day_of_week` (uppercase MONDAY through SUNDAY), `local_time` (quoted HH:mm, 00:00–23:59), and an
explicit IANA `timezone` such as America/New_York. Missing/invalid values, unknown calendar keys, and
calendar entries containing `interval`, `periodicity`, `initial_delay`, or `run_on_startup` are startup
errors—even when a conflicting field is null or `run_on_startup` is false. No host timezone is inherited.

The example's eight-day/P8D and thirty-day/P30D runs independently become due Sunday at 05:00 New
York time. Other weekdays, times, zones and horizons are supported; these are not built-in run types.
The trigger follows local civil time through DST, while the horizon remains an elapsed Duration from
**actual planning start**: P8D is 192 hours and P30D is 720 hours, not local-midnight counts. A gap uses
the first valid time after the gap; a fold uses its earlier offset once. Due work serializes safely;
two runs due at 05:00 are not guaranteed to start simultaneously.

First activation immediately catches up the newest occurrence at or before now, without an age limit
or a separate startup run. Starting before this Sunday's due time catches last Sunday; starting after
it catches today. After downtime only the newest unstarted occurrence is retained and older missed
weeks are recorded as skipped. Already admitted work finishes first, with at most one newest pending
successor. Successful publication completes the occurrence: waiting for approval does not pause the
next week. Each new proposal supersedes only its own run's previous proposal, even if unapproved.

## Commands and conversations

The default slash command is `/smartplanner`:

- `/smartplanner plan [run-name]` initiates one configured horizon immediately; omitting the name initiates all configured runs.
- `/smartplanner replan run-name` creates a linked iteration in that run's active proposal thread, or confirms its pending interpretation when one exists.
- `/smartplanner replan run-name feedback` previews temporary feedback through the same interpretation service as the native panel. It posts the interpretation or refusal in the proposal thread; it does not immediately generate a revision.
- `/smartplanner status` reports daemon run state, including calendar due/recovery details below.
- `/smartplanner help` prints command and thread-feedback help.

`@SmartPlanner plan daily`, `replan daily prefer mornings`, `status`, and `help` are also accepted through app mentions. Slash-command
callbacks are acknowledged before planning begins. Because slash commands have no parent message,
SmartPlanner posts a command receipt and uses its thread for working status.

Each plan proposal is a new message in `planner.messaging.destination`. Feedback for that proposal is
accepted only in its Slack thread. A replan reply publishes iteration 2, 3, and later in the **same**
thread while retaining the exact previous/current plan and proposal identities. Unrelated channels,
root messages, bot messages, unauthorized actors, duplicate Slack events, and stale/unknown threads
cannot apply changes.

A proposal message begins with the planning run and the window it was built for, as dates in the
messaging timezone. Complete-text delivery then shows, in this order: the Deadline-risk table, the proposed changes with
each task's current and proposed time, the placements the proposal sets, and the
approval commands. Every task is named by its title as a link to the Todoist task. Placements already
on the calendar that the proposal does not change are given as a count, not listed. Ordinary unscheduled
backlog is omitted. Qualifying unscheduled tasks remain in Deadline-risk detail.

A proposal that exceeds one Slack message (3,000 characters of text) continues as replies in the
message's own thread, in order, and the first message says so. Nothing is cut: a section that does not
fit in the room left moves whole to the next reply, and a table or list longer than one message
continues with its heading and column header repeated and only whole rows in each reply. A retry
after a failed reply resumes with that reply and does not post the channel message again.

### Private popup review

New Socket Mode proposals post a concise shared brief instead of pushing every detail page. It names
the exact candidate, run, reviewed range/timezone, revision, status, proposed-change count, apply-safe
eligible change-record count, unresolved-risk count and unchanged-placement count. Eligibility is a
snapshot classification, not a promise that provider preflight will allow writes. Review revision opens
a native Slack modal. Full text in thread, or `details <proposal-id> <hash-prefix>` in the originating
thread, reads the retained candidate, including superseded candidates, without restoring write authority.
Use at least the displayed 12 hash characters. Repeating a completed request references its existing
detail message; an interrupted delivery resumes the same page ledger. Webhook/noninteractive and
legacy messages keep complete-text delivery.

Changes compares the captured calendar baseline with the candidate. Verified successors open instead
on Since last revision, which compares immediate retained predecessor and successor snapshots by task
identity and interval, including additions, removals, risk changes and unchanged controls. Missing
snapshots/ranges mean unavailable comparison, never zero effects. Range changes are disclosed; effects
outside common scope are labeled separately. The comparison fixture in the design package is authored
review data and does not predict scheduler output.

Deadline risks retain each candidate's original numbers, links, project, Deadline, hard/soft policy,
priority and reason. By day uses a native date picker across the reviewed range, including empty dates;
unchanged context is opt-in. Omitted time is not verified free capacity. Whole-week grids/images remain
deferred. Task detail and Keep reviewing preserve the selected section, page and date. Private filters
are personal, expire after 30 minutes, and are bounded to 256 browsing sessions; the shared conversation
does not inherit them. Close, X and Leave unapproved dismiss review without a decision or cancellation.

Show detailed reasoning adds each task's score components, with the Deadline date in the plan's
timezone and the Todoist P1–P4 priority beside their points. No-deadline filler points are labeled
explicitly. The total is for that task; a separate weighted batch selection score identifies the
combined candidate score (the primary task counts in full, other members contribute one quarter).
These explanations do not change scheduling weights or decisions. Older saved candidates without
task-bound score data show an unavailable explanation instead of attributing the primary member's
points to every task. Generate a new revision or plan to obtain the task-level breakdown.

Request a revision accepts only temporary supported deterministic or validated AI planning overrides.
Preview interpretation shows the actual scope and confirmation expiry; Generate revision confirms that
candidate's interpretation. While interpretation runs, the popup shows an hourglass status and a loading
placeholder under **Feedback interpretation response**. A successful response replaces both loading
messages, appears under that heading between dividers, and ends with **✅ Feedback Interpretation Completed**.
Refusals return to the feedback form with their error notice and no success checkmark. Loading and result
updates share the review lane and current view hash so a fast result cannot be overwritten by loading.
Generate revision stays on a **Revision generation status** screen: queued, generating, ready for review,
refused, or pending recovery. Actual daemon receipts update the open panel; successful publication offers
**Review new revision**, which explicitly opens the successor rather than silently retargeting the old
candidate. A refusal shows the same reason as the thread, never a success mark. Closing or navigating
away can end private updates; the shared thread remains the durable progress/result record.
Explicitly repeat previous temporary durations you want retained. The form
never enters numbered Deadline/priority source-edit handling and never approves application. AI-disabled,
unsupported, changed and expired requests fail closed. Shared receipts report accepted/running work,
publication or failure, and actual comparison effects, including no effect. Closing does not stop accepted
work, and later revisions are not limited to the example's three candidates.

Every new revision reads the latest eligible Todoist inventory and calendar events before scheduling.
Edits, new tasks, removed tasks and changed availability do not invalidate the old candidate's feedback.
AI confirmation preserves the reviewed task IDs, values, range and expiry, then revalidates those exact
constraints against the refreshed inputs without another model call. A missing/completed/ineligible
feedback target produces an explicit refusal and releases the interpretation for replacement; a similarly
named task is never substituted. Confirmed temporary values override fresh source values only in the preview.
Planning currently uses full task/project reads and bounded calendar reads, not incremental planning caches;
background incremental sync cursors are separate and unchanged.

AI successor plans retain a hash-covered source-task fingerprint for audit. Snapshots preserve review,
comparison and exact-candidate application safety; the old fingerprint no longer blocks generation.
Each new confirmation applies only its newly confirmed temporary suggestions to fresh source copies;
a context-only successor restores current source durations. Recovery of an already saved successor
reuses that exact snapshot even if source data subsequently changed; it does not generate a second candidate.
Existing deterministic settings included in an AI confirmation are listed explicitly in its interpretation.
Long interpretations and task reasons have their own bounded pages. An expired confirmation releases
its pending interpretation without authorizing a revision; request a fresh interpretation to continue.

### Shared temporary date and time feedback

Slash-command feedback and the native panel share deterministic interpretation, AI schema validation,
exact-candidate confirmation and safe refusal reporting. AI-classified revision requests in ordinary
proposal-thread replies also use that service. Slash commands identify a configured **run name**, not
a candidate plan ID. Feedback after the run name is no longer merely stored as ineffective `criteria`.
After reading the slash-command interpretation, confirm with a configured replan phrase in the proposal
thread, or repeat `/smartplanner replan run-name` without feedback. In the panel, use Generate revision.
Both confirmations generate a candidate only; applying it still requires separate approval.

In addition to temporary durations and context labels, the schema supports task-specific `not_before`
(earliest start instant), `not_after` (finish-by boundary instant), and `daily_window` (same-day
`HH:mm-HH:mm` in the planner timezone). Examples include “defer training one week,” “alarm testing
during daytime,” and “birthday shopping in January or early February.” Relative deferrals use the
task's proposed start when available, otherwise the interpretation time, with calendar arithmetic in
the planner timezone. The AI is instructed to interpret unspecified daytime as 08:00–18:00 and resolve
named months/vague ranges into concrete dates in the next applicable year. Those are **proposed choices
for review**, not guaranteed model interpretations; inspect the actual bounds, timezone and rationale
before confirming. Supply explicit dates/hours if the interpretation differs from your intent.

The scheduler enforces the complete task/member interval against all confirmed bounds, alongside
availability, hard Deadlines, batching and existing stability policy. Conflicting date bounds and
overnight/reversed daily windows are refused. A constraint incompatible with a protected current
placement refuses generation rather than silently moving it. A bound outside the reviewed range, or
insufficient capacity inside the allowed window, leaves the task unscheduled in this candidate. It does
not extend the range, change Todoist due dates/Deadlines/labels, or create a persistent preference for
future runs. Explicitly include constraints again when requesting a later candidate.

Interpretation errors distinguish empty valid output, schema/semantic rejection, provider rejection,
authentication, usage limits, timeouts and oversized context. Shared refusals and panel notices include
a correlation reference. Durable interpretation receipts retain bounded audit/error metadata, not raw
model output, prompts or credentials; inference is not automatically retried. Starting a replacement
interpretation clears an older unconfirmed one so a refusal cannot accidentally confirm the old request.
The date/time follow-up extends the original review proposal's duration/context-only scope; the original
native desktop/phone validation matrix and deferred whole-week view remain separate.

Risk inspection separately explains the existing source-edit flow: an explicit numbered thread reply can
change native Todoist Deadline or priority immediately after validation. Start revised-candidate source
edits with `proposal <proposal-id>` on its own line. Old numbers cannot remap to the latest candidate.
Temporary feedback cannot change those source fields. This rendering-only compatibility rule also
appears in the unarchived `deadline-policy-and-risk-feedback` delta so later synchronization cannot
restore mandatory pushed tables: interactive entries are on demand; complete text retains native tables.
Risk qualification and source-write authority are unchanged. That older change still has unrelated
pre-existing routing-scenario/archive conflicts, which must be resolved before archiving it.

Review application opens Apply revision N? with full-candidate scope, eligibility and unresolved risks.
Only Confirm application enters the existing approval/application gates. Keep reviewing returns without
approval. Apply-safe, reject and acknowledge remain separate text operations in complete detail.
Application reports verified success, partial, blocked or unknown outcomes; success still discloses
unresolved risks. Reopening a result never authorizes another application.

Publication records retain the immutable complete message, reviewed range and immediate predecessor;
activation binds the confirmed channel/thread atomically with conversation state. Prepared or uncertain
publications are not readable/active. A successor receipt is independent of the cosmetic root update;
failed `chat.update` leaves the confirmed successor reachable and old actions bound to the old candidate.
Writer checks revalidate exact identity before any effect. Durable inbound intents contain normalized
bindings, not raw feedback prompts. Interpretation retains only validated canonical suggestions.
Revision publication recovery reuses the saved successor and delivery key; application recovery finds
the exact decision/receipt. An interrupted application without a verified receipt becomes UNKNOWN and
is not blindly replayed. Browsing-session loss does not erase those intents. Preserve plan, conversation,
decision, application and delivery state on rollback to complete-text delivery.

Scheduled receipt recovery clears its publication record before the worker finishes. It wakes deferred
replans after releasing the run guard, before scheduling a coalesced manual publication. This keeps a
fast recovery callback from consuming a queued replan as a terminal busy refusal. If another publisher
wins the guard, the command stays durably pending for that run; recovery skips it while the guard is
held and wakes it on release without waiting for a retry timer. Provider failures keep their existing
backoff. Retry delays and the retained publication identity stay unchanged.

Socket Mode already enables interactivity. `views.open`/`views.update` use the installed bot token and
interaction trigger; `chat.update` and private fallback notices use existing `chat:write`. No new scope,
public endpoint, installation or `files:write` permission is introduced. Startup `auth.test` binds the
workspace identity. Block actions and view submissions acknowledge on a separate bounded local lane;
planning/application never hold up opening a view. Triggers expire after three seconds; delayed or
failed opens offer the exact-candidate text path. SDK/injected-transport checks are not proof of native
desktop/phone rendering. Live Slack posts, provider-write checks, reinstall and deployment each require
separate authorization.

The feedback form stays open during asynchronous interpretation using Slack's field-error response
slot for the temporary “Interpreting” notice; the subsequent hash-checked view update replaces it with
confirmation. A stale/closed view cannot prevent the shared interpretation or accepted-work receipt.
Opening has a two-second local admission budget and one-second API timeout. Modal methods require no
additional OAuth scope ([open](https://docs.slack.dev/reference/methods/views.open/),
[update](https://docs.slack.dev/reference/methods/views.update/)); workspace app policy still applies.

Manual `plan` and thread `replan` do not consume or move calendar occurrences. Fresh same-run
publication queues behind an in-progress scheduled publication's automatic retries. Scheduling alone
never approves or applies a proposal; independently enabled sync, writeback or lifecycle features may
still mutate remote state, so proposal-only planning does not make the whole daemon read-only.

Regex actions are `acknowledge`, `approve`, `reject`, `replan`, `apply_safe`, `status`, and `help`.
Rules may include deterministic conversation-scoped `horizon`, `priority_overrides`,
`exclude_task_ids`, and `freeze_task_ids`. If AI and
`conversational_feedback_interpretation`/`temporary_planning_overrides` are explicitly enabled, an
unmatched bounded thread reply may be interpreted into validated structured feedback and temporary
planning overrides. The suggestion is persisted against the exact current plan and expires after 15
minutes. SmartPlanner posts a confirmation summary and performs no replan/apply until an authorized
follow-up matches the configured deterministic action phrase. Stale, expired, mismatched, unknown-task,
or out-of-range overrides fail closed. The LLM has no direct mutation port.

## Working status

Daemon/Slack status distinguishes trigger type and zone; next calendar due instant plus local
date/time/offset (`nextCalendarRunAt`); last scheduled occurrence and outcome; retry time (`retryAt`)
and attempt; skipped count/range; and uncertain-attempt/possible-duplicate identity. Next calendar due
is separate from retry time and is not moved by execution duration, manual commands or feedback.
Due/admitted, running, retrying uncertain publication, and waiting-for-feedback states have different
meanings. Inspect every run when several are due; one delayed run does not erase the others' due state.

For Slack-originated work, SmartPlanner calls `assistant.threads.setStatus` with the channel, thread,
status, and optional loading messages. Slack expires a status after two minutes and clears it when the
app replies; SmartPlanner also clears it explicitly. Status failures are logged and non-fatal so an
unsupported workspace/app configuration does not terminate planning or bypass safety.

## Lifecycle and failure behavior

Start the primary production process with:

```bash
export SLACK_BOT_TOKEN='xoxb-...'
export SLACK_APP_TOKEN='xapp-...'
todoist-caldav-sync -f conf/todoist-planner.conf.yaml -l conf/log4j.groovy \
  --operation planner-daemon
```

Startup configuration errors and failed Todoist/CalDAV connectivity checks terminate startup before
Socket Mode scheduling. After startup, a failed planning cycle, Slack send/status failure, malformed or
unauthorized feedback, or LLM failure is contained and the scheduler remains alive for the next run.
SIGTERM/SIGINT stops admission to both Slack lanes and the scheduled proposal worker. Shutdown
uses bounded drain waits and interrupts scheduled work; it does not release journal ownership
while an entered worker can still send or persist. A late Slack receipt does not activate a
conversation after closure. Retained inbound payloads and scheduled publication evidence remain
available for restart recovery.

Conversation correlation and event deduplication are atomically persisted below the configured
`deliveries_dir`. Inbound events move through durable `PENDING`/`PROCESSING`/`COMPLETED` states,
failed callback work is retried locally, and interrupted payloads are recovered after restart. Revised
proposals block the prior plan identity before the new Slack message is exposed. Socket readiness is
reported from the live SDK connection probe rather than process-start state. Restart restores proposal
threads and exact plan identity. Back up all four state directories together.

### Calendar state ownership and schedule changes

Calendar scheduling requires a persistent volume for planner state, including the calendar-run journal
under `planner.integration.state.deliveries_dir`. Run exactly **one active daemon per state directory**;
an exclusive OS ownership lock is acquired before recovery/provider work and a second owner is rejected.
This is local durable scheduling, not an active-active or distributed failover system. Corrupt/unwritable
required state fails closed before calendar publication; preserve the files and investigate rather than
deleting the journal to make startup succeed. Loss of state looks like first activation and may repeat
previously completed work. Compaction must retain terminal watermarks.

For edits, removal, migration or rollback:

1. Stop the daemon gracefully and verify the old owner exited. Back up all four state directories
   together while stopped, including journals, receipts, unresolved attempts and terminal watermarks.
2. Edit configuration offline. Reordering unchanged runs preserves identity. Renaming a run or changing
   its day/time/zone, horizon or Slack destination creates a new schedule revision with immediate
   newest-occurrence catch-up. Do not delete old state for removed or edited runs.
3. Restart one compatible daemon against the same persistent state. Old unresolved publication must
   finish before replacement work becomes runnable; removal is not permission to abandon an uncertain
   send. Preserve old revision history and watermarks even when returning to interval mode.
4. Check ownership, next due times, retries and possible duplicates in status before normal operation.
   A binary rollback requires explicit journal/schema compatibility review: do not let an older binary
   consume an unsupported retry lifecycle or erase evidence. No production restart is implied by this guide.

### Scheduled publication is at least once

Before sending a calendar proposal, durable state binds the exact immutable plan, rendered message
and logical delivery key. Restart/retry reuses them instead of generating a replacement plan. An
uncertain or interrupted send automatically retries with persisted backoff and audited attempt history;
no recovery CLI or manual reconciliation gate is required. **Slack may have accepted an unconfirmed
attempt, so a retry can create duplicate parent messages.** This accepted at-least-once publication
policy is not exactly-once networking and does not weaken unrelated summary/manual delivery barriers.

A durable confirmed receipt stops retries; recovery completes exact conversation correlation and
same-run supersession from that receipt. Only the confirmed journal-selected channel/thread is active
for the occurrence. Visible but uncorrelated duplicate threads cannot authorize feedback or application,
even if their text contains the same plan ID. Status retains uncertain attempt/possible duplicate
identities so operators can distinguish delivery ambiguity from the next weekly due time.

## Acceptance test

Use isolated Todoist, CalDAV, and Slack data. Verify:

1. Startup performs read-only Todoist and CalDAV probes and opens no inbound port.
2. `plan daily` and `plan weekly` produce channel-root proposals with different configured horizons.
3. A thread replan produces a revised proposal in the same thread and no remote writes.
4. Unauthorized, duplicate, bot, unrelated-channel, root, stale, and unknown-thread feedback writes
   nothing.
5. Exact approval applies once through the normal safety gates; reject/acknowledge write nothing.
6. Kill/restart before feedback; the same thread still resolves to the exact proposal.
7. Status appears while Slack-requested work runs and is cleared after the reply.
8. Logs and state contain no `xoxb-*`, `xapp-*`, webhook URL, or other credential.

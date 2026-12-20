# Design

## Context

See `proposal.md` for motivation. **Justin selected the Slack-native popup and the demonstrated review/revision behaviors.** He requested an implementation-ready OpenSpec plan and design files, and explicitly deferred a whole-week popup view. This change now plans that selected experience; this planning request does not start product implementation or authorize live Slack/provider changes.

Observed in this checkout:

- `MessageRenderer.renderProposal` emits run/window, deadline-risk table, changes, a second placement list, unchanged count, notes, identities and structured commands. `MessageSections` preserves semantic entries; `SlackMessagePages` owns Slack escaping and whole-entry pagination. Retain that boundary.
- The existing gateway stress fixture has 60 risk tasks, 30 moves and 10 kept placements. The prior implementation thread's final simulation needed seven messages. This is fixture evidence, not a measurement of Justin's current live proposal.
- `SmartPlannerDaemon.replanInThread` publishes a full successor into the same thread. `ConversationRecord` retains exact current/previous plan and proposal identities; `PlanStore` retains immutable candidates. There is no candidate-to-candidate review display.
- Feedback already has distinct authority paths: deterministic regex overrides; confirmed, validated AI duration/context overrides; and explicit numbered Deadline/priority edits that can write Todoist immediately after validation. These must not be conflated.
- `approve` can apply immediately through existing safety gates. A bare thread reply resolves against the active conversation, whereas a new interactive action must name the exact candidate the reviewer saw.
- The Slack surface registers commands, mentions and message events, but no block actions or modal submissions. The manifest already enables interactivity and Socket Mode. No browser app, web login, HTTP review server or calendar renderer exists.
- The guide still mentions an Unscheduled section despite the renderer/spec omitting it. Follow the code and durable spec; correct that passage only as part of later review-flow documentation.

Sources: the renderer, Slack gateway/surface, daemon feedback/replan paths, conversation/plan stores, `SlackMessagingGatewaySpec`, and [earlier analysis](https://ampcode.com/threads/T-01a231c1-8058-77e5-b10d-04705129b4f9) plus its [implementation/preview](https://ampcode.com/threads/T-01a236c1-0701-7109-b39a-fb29a9108564). Reuse its synthetic-fixture-to-local-browser-preview method; the comparison is not Slack's renderer or a live plan.

The portable implementation reference is [design/README.md](design/README.md): the approved [standalone prototype](design/review-popup.html), screen/behavior mapping, screenshots and [recording](design/review-walkthrough.mp4). It does not depend on this thread, an Amp session or a hosted service. The [earlier comparison](https://ampcode.com/artifacts/visuals/plan-review-comparison-ec3a09c2-193a-4568-a4d9-1021ee564fb5?version=1) is decision history, not an instruction to build alternatives.

## Goals / Non-Goals

**Goals:** Make the next decision apparent, keep detail available without pushing it all at once, and make revision effects and final write authority visible. Support a quick phone-sized check and a deeper review of a large candidate.

**Non-Goals:** A whole-week popup view, week grid/images, new scheduling policy, guaranteed resolution of risks, LLM-generated rationales, arbitrary conversational scheduling constraints, task-by-task selective apply, drag-and-drop, or a complete calendar client. By day remains a date-selectable agenda across the reviewed range, not a calendar canvas. Source changes through numbered Deadline replies retain their existing explicit authority; ordinary review and temporary planning feedback are read-only with respect to providers.

## Decisions

### Use the selected Slack-native popup

The review takes place in a private Slack modal over the conversation, not a persistent sidebar, App Home or separate web app. The following comparison records why this surface was selected; only the popup is in scope.

| Direction | Understand and inspect | Ask and iterate | Approve and resume | Cost and limitation |
| --- | --- | --- | --- | --- |
| Guided Slack thread | Compact brief; compact task entries instead of a wide default table; send one requested section/page at a time | Reply with supported instructions; bot posts accepted interpretation and successor delta | Explicit plan-bound command; shared thread remains the record | Least new surface; remains a chronological transcript and adds paging requests. Spatial review stays weak. |
| Slack-native panel | Brief opens a private modal; section selector for Changes, Deadline risks, By day, Since last revision; paginated entries with detail | Request revision form scopes the feedback to the displayed candidate, previews supported interpretation, then hands off to existing replan/AI confirmation | Review outcome in shared thread; reopen from brief; Review application names scope before Confirm application | No new hosted service or login. New interaction/session state and payload handling. Modal is constrained, not a week calendar; personal filters are not shared. |
| Linked plan workspace | Slack brief opens authenticated responsive review; calendar/agenda plus linked change inspector and candidate comparison | Persistent feedback draft, interpreted effects and side-by-side revision review | Exact-candidate decision from workspace with shared Slack receipt | Best spatial review and room for iteration, but adds hosting, auth, secure sessions/CSRF, retention and another UI. No existing infrastructure here. Requires a revised technical plan. |

**Selected: Slack-native panel, following the approved three-revision mockup.** It addresses navigation, repeated output, revision comparison and explicit decisions while retaining Slack as the entry point and shared record. Do not implement the other two alternatives or a temporary web service. A possible whole-week view inside the popup is a later design pass, not an unresolved prerequisite or a reason to switch to a workspace now.

Also considered: calendar images alone. They help see shape, but cannot inspect linked blocks, collect scoped feedback or explain candidate-to-candidate differences. `proposal-week-calendar-images` remains a separate unimplemented proposal; it is neither silently accepted nor cancelled here.

### Make review a loop with distinct read and write steps

1. **Orient.** One shared brief names run, full window/timezone, revision/status, changes, safe eligibility, risk count and unchanged placement count. It says “Nothing applied.” No model-written summary is required. Counts use their actual units; task risks, change records and placements are not interchangeable.
2. **Inspect.** A first proposal opens on Changes. A successor with a verified predecessor opens on Since last revision; Changes remains one selection away. Without trustworthy predecessor evidence, open Changes and explain why comparison is unavailable. Show current-calendar-to-candidate times, change type, existing reason and eligibility. Risks retain number, project, Deadline, policy, priority and reason. By day is a date-selectable agenda of proposed placements, not proof of free capacity. Unchanged context is opt-in and explicitly labeled; external busy events are not reconstructed from absent snapshot data.
3. **Request a revision.** The form identifies the exact candidate and labels its input “Temporary planning feedback”. Deterministic supported feedback uses existing validation. AI-dependent requests show the existing bounded interpretation, scope and expiry and require existing confirmation. Unsupported requests say why they cannot be applied; do not claim that a stored criteria string changed the schedule. Submitting this form must never be routed to the immediate Todoist Deadline/priority mutation handler.
4. **Wait without losing the candidate.** Acknowledge accepted work immediately, close or update the panel, and report actual queued/running/failed state in the proposal thread. No invented progress percentage, automatic modal reopening or dependency on a modal staying open.
5. **Compare.** Reopen the successor from the shared brief. “Since revision N” compares the two stored candidate schedules and risks, while Changes still compares with the captured calendar baseline. Show feedback acceptance separately from observed effects: “Request accepted; no placement changed” is a valid outcome. A changed rolling horizon is disclosed; compare only common scope and list entering/leaving dates separately.
6. **Decide.** The mockup's “Review application” opens “Apply revision N?” with that exact candidate, full scope, apply-safe eligibility and unresolved risks; only “Confirm application” submits approval. “Keep reviewing” returns to the same section/page. “Leave unapproved”, Close and X only dismiss review: they do not reject, cancel a revision, or apply anything. “Apply safe changes” remains a separate existing operation, never a synonym for accepting selected rows. Keep the existing safe/reject/acknowledge text actions reachable through Full text in thread; this pass does not need new modal controls for each one.
7. **Verify outcome.** Shared thread receives the actual application receipt. Only verified success says Applied. Partial/blocked/unknown outcomes name what is known and what remains; no automatic re-apply on reopening or retrying the UI.

### Translate the approved mockup into native Slack controls

Use one updated modal for review, task inspection, feedback, interpretation and application confirmation. Keep title/app identity and close/submit controls native; use section/context blocks, linked task text, a section selector, a date selector for By day, and Previous/Next actions. Never embed HTML, render screenshots as the interactive UI, or build custom Slack chrome. Slack owns modal size, typography, focus, scroll and mobile layout. Match the reference information hierarchy and transitions rather than pixel-copying the browser approximation.

Keep run, range/timezone, revision/status, change and unchanged counts, and unresolved risk count visible above section content. Split long entries only at whole-entry boundaries; use a task detail view when needed to expose complete reasons. Restore section/page/date when returning from task detail, feedback or confirmation. Use proper field labels, native keyboard navigation, accessible task links and text alongside warning color. End/empty pages cannot produce blank or duplicate entries.

The prototype's outer revision jumps, fixed Tuesday excerpt, example-only task links, three-revision stopping point, immediate generation and example expiry are simulation aids, not product behavior. Real review supports every date in the range and continued revisions, real links, actual expiry and actual queued/running/result state. The handoff documents these differences and the required controls omitted from the focused mockup (safe eligibility and complete-text access). Preserve existing feedback scope: do not silently carry a previous candidate's overrides forward. When a request explicitly retains an earlier temporary duration, include it in the new exact-candidate interpretation and confirmation.

### Reuse immutable plans and existing authority, not display text

Keep a small read projection of plan changes, placements, risks and linked explanations. Derive it from `Plan`, stored risk inventory and conversation lineage. Extend the existing rendering boundary only as necessary; do not introduce a second domain plan or LLM call to summarize facts. A missing reason or previous snapshot is explicitly unavailable.

Use task/member identity plus change/interval identity for comparisons, not titles or list position. Several changes or placements for one task must not collapse. Keep risk numbering from each candidate; match tasks internally without carrying numbers into another candidate. The initial comparison needs only the immediate predecessor already referenced by conversation state. Do not infer older lineage from sorted plan IDs or promise a history browser.

Store the actual reviewed range and predecessor/successor link with publication state. Normal replans currently use a rolling `now + horizon`; AI-confirmed replans can use a fixed reviewed range. Never label an expanded range as unchanged. Legacy candidates without a trustworthy range or predecessor get an explicit unavailable comparison, not inferred zero changes.

### Refresh source inputs when generating revisions

Justin's implementation follow-up permits ordinary Todoist and calendar changes between review and replan. Preserve the old snapshot as review/comparison evidence and retain exact-candidate application checks. Do not require fresh source inventory or calendar events to equal the old candidate's input fingerprint before generating a new candidate.

Authenticate and validate the retained confirmed interpretation against its reviewed identity first. Fetch current eligible tasks and calendar events, preserve the task IDs, values, range and expiry, then revalidate the same constraints against a fresh input binding before existing confirmation and pure task-copy transformation. No second model call, source edit or application approval occurs. Missing/ineligible targets refuse explicitly and release the interpretation; renamed or similarly named tasks cannot redirect authority. A persisted successor wins on recovery even if provider data changed again, preventing a second generation for the same intent.

The current planning gateways perform full Todoist task/project reads and bounded calendar reads. Their separate incremental lifecycle/projection cursors do not own a complete planning inventory. This follow-up uses the existing fresh reads rather than consuming those cursors or treating deltas as complete inventory; incremental planning caches remain unimplemented.

While the popup remains open, Generate revision shows queued, generating and actual complete/refused/recovering states. Only successful publication offers explicit successor navigation. The shared thread remains durable when private view updates fail or the reviewer closes the popup.

### Keep Slack latency and authority boundaries separate

Slack supports interactive payloads over [Socket Mode](https://docs.slack.dev/apis/events-api/using-socket-mode), so a panel does not require a public endpoint. [Modals](https://docs.slack.dev/surfaces/modals) require a user interaction's trigger within three seconds, allow at most three stacked views, and support race-checked view updates. Use one updated, paginated modal with native section/choice controls rather than pretending to embed HTML tabs or a drag calendar. Private modal content is not the shared discussion; accepted requests and outcomes go back to the bound proposal thread.

Open from local retained data on a bounded interaction lane. Acknowledge within Slack's deadline, use the trigger immediately, and never queue the trigger behind remote planning or hold the writer lease to browse. Page/filter reads are local. Long generation/application runs through the existing bounded work paths, publication barriers and retries. View-update hashes prevent stale rendering; they do not authorize a plan.

Bind each interactive session server-side to workspace, allowed actor, channel/thread, run, proposal, plan version/hash and displayed revision. Use an opaque reference in the button/view payload, not client-supplied state as authority. Recheck the stored binding and current conversation under the existing writer guard before any decision. Superseded, rejected, already applied, pending-publication or mismatched candidates cannot silently retarget to the newest one. Offer an explicit Open latest action. Existing bare text commands retain documented active-thread semantics; the new UI uses exact-bound intents, not synthetic bare `approve` replies.

Reuse existing event deduplication and durable decision/publication receipts for side effects. Duplicate form submissions must resolve to one revision/application. After restart a lost browsing session can be reopened from the durable candidate; an unresolved accepted operation must reconcile its existing intent, not run again. Bounded browsing-session expiry only affects navigation, never erases decisions.

### Keep the shared brief navigational, not authoritative

The initial root is delivered with a usable brief and review reference. After a confirmed successor publication, refresh that root to show the latest revision/status and retain the original and successor snapshots. Use the confirmed root message timestamp; a thread timestamp alone is not enough for every update. `chat.update` failure cannot roll back durable authority or activate an uncertain successor. A separate thread receipt links the actual current revision; an older root action is rejected safely even if the visible refresh failed.

Review-mode messages do not automatically post the full plan. Always offer “Full text in thread”; that path reuses `MessageSections`, whole-row pagination and page-ledger recovery. If interactivity cannot open, explain how to request full text with a candidate-bound deterministic text command and retain exact structured decisions. Webhook/noninteractive delivery stays on the existing complete-text path. Do not remove existing content/retry guarantees from that path.

Use `details <proposal-id> <hash-prefix>` in the originating proposal thread as that read-only fallback. Authorize the actor and verify the retained exact candidate, even when it is no longer active; never interpret this command as planning feedback or application. Bind one full-text delivery operation to the request and candidate so retries resume pages. Repeat intentional requests can return the existing delivered detail reference rather than filling the thread again. Browsing old text does not restore old write authority.

### Preserve the distinct Deadline edit flow

The risks panel initially inspects and links back to explicit numbered thread instructions. It prominently says that those instructions change source Todoist fields after validation, unlike temporary planning feedback. Retain the existing revised-proposal identity prefix and no-extra-confirmation contract for that flow; do not add a competing unchecked modal editor.

The implemented but unarchived `deadline-policy-and-risk-feedback` change contains `specs/deadline-risk-feedback/spec.md`, whose warning requirement still mandates a native table. The selected compatibility rule is complete risk entries on demand in interactive review, with all its fields, numbering and mitigation instructions preserved; complete-text delivery retains the native table. Its risk qualification, source-edit and replay contracts do not change. Before syncing/archiving overlapping specs during implementation, reconcile that rendering-only wording in the appropriate change/main spec so archive order cannot restore mandatory pushed tables. Do not edit or archive that other change during this planning task. `proposal-week-calendar-images` likewise stays untouched and deferred, with no image upload or `files:write` requirement here.

## Risks / Trade-offs

- [A modal still feels cramped for a week] → Use bounded pages, comparison-first successor review and the day agenda now. Justin explicitly deferred a whole-week popup view to a later pass; do not expand this implementation into a calendar client.
- [Important risks disappear behind navigation] → Always show the risk count and meaning in the brief/confirmation, with a direct risk view. Approval never implies risks were fixed.
- [Concise output becomes omission] → Complete detail remains reachable for the exact candidate, with whole-entry text fallback and delivery recovery. Never make “Open review” the only fallback instruction.
- [AI-disabled deployment cannot interpret a request] → Show deterministic supported operations and a truthful refusal. No new schema or arbitrary constraint promise.
- [Two reviewers or a new scheduled run race] → Personal navigation is independent; decisions recheck the exact active candidate. A visible old control never targets a successor.
- [UI says success before writes finish] → Durable operation/receipt state owns outcome, not view submission, approval acceptance or a Slack update result.
- [Unbounded private state or task disclosure] → Bound and expire browsing state, retain only necessary normalized feedback, authorize all reads, and never place task details or tokens in URLs/public exports.

## Migration Plan

1. The surface choice is resolved by Justin's approval of the popup and demonstrated behaviors. Implement from the local design package and the two delta specs when implementation is requested; do not reopen the three-way design gate.
2. Verify installed SDK methods, view/message limits, method permissions and interactivity in a fixture-only spike. No new Slack scope is assumed. Any reinstall or shared app change needs separate authorization.
3. Add review metadata compatibly. Old retained messages/conversations remain readable and use the existing text behavior. Do not fabricate review ranges or migrate old pending AI authority.
4. Verify with synthetic fixtures and an offline payload transport first. Later, with explicit approval, run disposable-channel Slack UI checks on desktop and mobile; a local HTML simulation does not prove Slack rendering.
5. Enable the selected review flow only after restart, duplicate, supersession, publication-failure and application-outcome checks pass. Rollback returns new messages to complete text; retain all decisions, plans, publication receipts and unresolved operations. Old interactive controls fail closed or point to the supported text path.

## Acceptance Walkthrough

Follow the [packaged walkthrough and state matrix](design/README.md). The fixture holds the same reviewed range, Dec 21–28, 2026 in America/New_York, so comparison is not confused with horizon changes.

| Candidate | Proposed changes | Unchanged placements | Risks | Observed difference |
| --- | ---: | ---: | ---: | --- |
| Revision 1 | 24 | 32 | 4 | Budget 30 min, expense report Tue 9:30 AM, reading 60 min |
| Revision 2 | 23 | 32 | 5 | Budget 90 min; expense report loses its slot and joins the risk inventory |
| Revision 3 | 24 | 32 | 4 | Reading 30 min; expense report recovered Tue 3:30 PM; budget explicitly kept at 90 min |

All four original risks (tax estimate, permit, insurance, portfolio) remain unresolved. Inspect them before application; leaving unapproved makes no decision and no provider writes. Successful application also must not claim the risks are resolved. These are authored review fixtures, not scheduler output: use retained-candidate fixtures to verify rendering/comparison and separate existing planner/override contracts to verify actual generation without hard-coding these exact placements into the scheduler.

Also cover the existing stress scale (60 risks, 30 moves, 10 unchanged placements), repeated titles, no changes, zero risks, unknown predecessor/range, accepted feedback with no effect, unsupported feedback, expired confirmation, superseded view, restart, text fallback and incomplete application. See tasks for focused tests and separately authorized native Slack checks. The local HTML/captures verify the design simulation only.

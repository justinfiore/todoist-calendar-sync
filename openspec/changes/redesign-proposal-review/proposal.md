# Proposal

## Why

SmartPlanner now delivers complete, linked Slack proposals, but reviewing a large plan still means reading paginated risk tables, changes, and a second schedule listing, then mentally comparing revisions. Justin needs to understand the decision, ask for a change, see what the next iteration did, and approve the exact plan he reviewed without reconstructing a conversation.

## What Changes

- Implement the Slack-native popup selected by Justin in the design review: a short shared brief opens a private, paginated modal over the conversation. The shared thread retains requests, revision results and application receipts. The guided-thread and hosted-workspace alternatives are not part of this pass.
- Provide Changes, Deadline risks, By day and Since last revision using Slack-native controls. First proposals open on Changes; verified successors open on Since last revision. Keep the day-by-day agenda; defer a whole-week popup view, calendar grid and calendar images to a later pass.
- Lead with run/window/timezone, revision and status, change counts, apply-safe eligibility, unresolved deadline risks, and the next step. Keep all details reachable; do not hide backlog inside a new default view or discard overflow.
- Separate the current-calendar-to-candidate diff from the previous-candidate-to-current-candidate diff. Explain what feedback was accepted, unsupported, or ineffective, without inventing planner reasoning.
- Let the reviewer request a revision through existing supported feedback/confirmation paths, show progress and a linked successor, then explicitly approve and apply that exact successor. A draft, modal submission, or interpreted suggestion is not approval.
- Preserve linked tasks, stable proposal-bound risk numbers, durable publication/replay safety, existing approval/apply-safe gates, and a complete text fallback. Distinguish proposed, applied, partially applied, stale, superseded, and failed outcomes.
- Include the approved standalone HTML prototype, annotated behavior/screen handoff, reference screenshots and three-revision recording in [the design package](design/README.md). Implement native Slack views from the behavioral contracts, not by embedding the prototype's HTML or copying its simulated planner.

## Capabilities

### New Capabilities

- `proposal-review`: Slack-native popup review, revision comparison, bounded feedback and exact-plan decision handoff, following the selected design package.

### Modified Capabilities

- `proposal-message`: support a concise review brief with reachable detail instead of requiring every risk/change/schedule entry to be pushed into the thread by default; retain complete text delivery in fallback mode.

## Impact

- Extend the existing `MessageRenderer` / `MessageSections` and Slack adapter boundaries, `SlackSocketModeMessagingSurface`, `MessagingEvent`, `SmartPlannerDaemon`, and conversation/publication state. Load immutable candidates from `PlanStore`; use existing decision, AI-confirmation and application services rather than creating a second authority path.
- Add Slack block-action/view-submission handling, view updates, and shared brief status refresh. Socket Mode already supports interactivity and the manifest enables it; there is no existing review UI or web server to reuse. Confirm method permissions and installed SDK support during the bounded feasibility task, without changing the installed Slack app in this planning task.
- Preserve the Deadline-policy/source-edit behavior from `deadline-policy-and-risk-feedback`, while rendering full risk context on demand in review mode and retaining its table in complete-text mode. Reconcile its unarchived table-specific wording before spec synchronization. Leave that change's files untouched here.
- Defer `proposal-week-calendar-images` and any future whole-week popup view from this implementation. Neither is a prerequisite. Do not archive, implement or silently supersede the image proposal.
- No scheduler, sync, provider-write authority, AI schema, arbitrary per-task acceptance, drag-and-drop scheduling, permanent preference editing, hosting, or authentication changes. No product code, live Slack posts, provider mutations, deployment, or installation changes in this planning work.

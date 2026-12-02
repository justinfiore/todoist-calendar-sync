# Design

## Context

See proposal.md for why. Two mechanisms currently collapse into one flag.

`RoutedPlanningInputs.block` builds every reconciled current placement with `manualOverride` hardcoded to true and the reason "Reconciled current schedule; proposal does not authorize a move." Its retention filter then keeps a block when it is frozen, when `keep_manual_moves` is on, or when it falls inside the freeze window. With the default on, every current placement is kept and inserted as a hard blocker, so the scheduler never considers moving it.

`keep_manual_moves` means something else at apply time. `PlanApplier.detectBlockDrift` uses it to decide whether a calendar event the user dragged away from the last applied time is protected from being overwritten. Turning it off disables that protection. It does not unlock rescheduling, because the block still carries `manualOverride`.

The deadline policy already states the intended rule: preserve manual and frozen placements, and report a hard deadline they make unmeetable. The scheduler honors that for blocks flagged manual or frozen. The defect is that reconciliation flags every current placement as manual.

`MessageRenderer.renderProposal` calls the shared summary renderer with a null horizon, so the proposal skips the horizon line and the date filter that the weekly and medium summaries use. The daemon knows the run name and horizon and stores them on message metadata only after rendering. `SlackMessagingGateway` truncates the body at 3,000 characters and inserts the deadline-risk table with no caption.

## Goals / Non-Goals

**Goals:**

- A reconciled current placement enters planning as a previous placement the scheduler may move, occupying its current time until the scheduler moves it.
- Hand-moved and frozen placements stay protected and stay hard blockers.
- A proposed move of an existing placement is reported with both times and follows the existing approval-window rule.
- The proposal message names its run and window and leads with the decision.

**Non-Goals:**

- Changing what `keep_manual_moves` protects. It still governs hand-moved times only.
- Changing sync authority. Sync still mirrors current schedules and does not choose new times.
- Changing reply numbers, the approve/reject/apply-safe grammar, or deadline classification.
- Re-optimizing placements that do not conflict and are not needed to meet a deadline. The scheduler already penalizes churn; this change does not ask it to reshuffle a calm calendar.

## Decisions

1. **Split "current" from "hand-moved" at reconciliation.** A reconciled placement is built with `manualOverride` false unless the user moved it by hand since the last applied plan. Frozen stays frozen. The retention filter then keeps only frozen and hand-moved blocks, and only those become hard blockers. The rest enter the scheduler as previous placements, so it can emit a `move` when the current time conflicts or loses to a deadline.
   Alternative considered: key the retention filter off `keep_manual_moves`. Rejected, because that flag protects hand-moved times at apply time, and overloading it is what produced the current behavior.

2. **Detect a hand move from the applied baseline, not from the flag.** A placement is hand-moved when its live calendar time differs from the last applied time for that event and the change was not written by the planner. This reuses the comparison `PlanApplier.detectBlockDrift` already makes. Where no applied baseline exists, the placement is treated as current rather than hand-moved, so the first reviewed plan can deconflict a calendar the planner inherited.
   Alternative considered: treat any time the planner did not itself write as hand-moved. Rejected, because that is true of the entire inherited calendar and would lock the overlap the user showed.

3. **The message renderer takes the run and window as arguments.** `renderProposal` gains the run name and horizon the daemon already has, and prints them first. It stops summing block durations and calling the result available capacity. Unchanged current placements collapse to a count. Changes render before the schedule, with task titles and the existing task link. The deadline-risk table gets a heading block and a reason column from data the row already carries.
   Alternative considered: encode the horizon in the proposal id. Rejected, because the daemon already passes the run name and horizon and the renderer simply never receives them.

4. **A proposal that does not fit continues in its thread.** The renderer splits the proposal into ordered parts at section boundaries, and the publisher posts the first as the channel message and each later part as a reply to it. The channel message says the proposal continues in the thread. Nothing is dropped. The 3,000-character notification ceiling stays; overflow moves to the next message instead of being cut.
   A table is a unit. If it fits in the room left in the current message it stays there. If it does not, and it fits in one message, the whole table including its heading moves to the next message. If it is longer than one message, it continues across messages with the header repeated and only whole rows in each. A row is never cut.
   Alternative considered: cut on a section boundary and name what was omitted. Rejected, because a long change list is the part the reader needs, and omitting it recreates the current failure in a shorter form.

5. **The proposed schedule is a picture, one week per image.** The text lists changes, not the schedule. The schedule is rendered as a week calendar and uploaded into the proposal thread, one image per week the window covers, in order, each labeled with its week. An eight-day window that starts on Sunday therefore produces two images. Placements the proposal does not change stay the count in the text and are not drawn as proposed changes.
   Uploading needs `files:write`, which the app manifest does not grant today. It has `chat:write`, `commands`, `app_mentions:read`, `assistant:write`, and `channels:history`. The manifest and the Slack guide gain `files:write`, and the operator reinstalls the app before images deliver. Until that scope is present, the proposal text still posts and says the calendar image could not be attached.
   Alternative considered: paste the week as a text grid in the message. Rejected, because a text grid is the dump this replaces and it overflows the message the same way the current list does.

## Risks / Trade-offs

- [A proposal moves a time the user set and forgot about] → Moves inside the approval window still require approval, and the message shows both times. A hand move, once detected against the applied baseline, is protected.
- [No applied baseline exists for an inherited calendar, so nothing is detected as hand-moved] → Accepted. The first reviewed plan is allowed to propose moves; the user approves them. Subsequent plans protect drags made after that.
- [Deconflicting a crowded calendar produces a large change list] → The message leads with changes and collapses the unchanged calendar. What does not fit the channel message continues as replies in its thread, so the change list is delivered rather than cut.
- [The calendar image needs a scope the installed app does not have] → The manifest gains `files:write` and the operator reinstalls. Until then the text still posts and says the image could not be attached.
- [Existing tests assert that reconciled placements are retained] → Those tests encode the defect. They are updated to assert the new rule rather than weakened.

## Migration Plan

No stored-state migration. The change takes effect on the next proposal; existing stored plans are unchanged and a stale plan still fails its input check. Rollback is reverting the reconciliation and renderer changes. `keep_manual_moves` needs no config edit.

## Open Questions

None that change the specs or the task breakdown.

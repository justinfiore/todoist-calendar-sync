# Design

## Context

See proposal.md for why. `MessageRenderer.renderProposal` calls the shared summary renderer with a null horizon, so the proposal skips the horizon line and the date filter that the weekly and medium summaries use. The daemon knows the run name and horizon and stores them on message metadata only after rendering. `SlackMessagingGateway` truncates the body at 3,000 characters and inserts the deadline-risk table with no caption. Whether a proposal may move an existing placement is a separate change, `reschedule-movable-placements`.

## Goals / Non-Goals

**Goals:**

- The proposal message names its run and window and leads with the decision.
- A proposal that does not fit in one Slack message continues in its thread, with nothing dropped and no table split mid-row.

**Non-Goals:**

- Changing scheduling, reconciliation, sync authority, or approval. Those belong to `reschedule-movable-placements`.
- Changing reply numbers or the approve/reject/apply-safe grammar.
- Rendering the schedule as a calendar image. That is `proposal-week-calendar-images`.

## Decisions

1. **The message renderer takes the run and window as arguments.** `renderProposal` gains the run name and horizon the daemon already has, and prints them first. It stops summing block durations and calling the result available capacity. Unchanged current placements collapse to a count. Changes render before the schedule, with task titles and the existing task link. The deadline-risk table gets a heading block and a reason column from data the row already carries.
   Alternative considered: encode the horizon in the proposal id. Rejected, because the daemon already passes the run name and horizon and the renderer simply never receives them.

2. **A proposal that does not fit continues in its thread.** The renderer splits the proposal into ordered parts at section boundaries, and the publisher posts the first as the channel message and each later part as a reply to it. The channel message says the proposal continues in the thread. Nothing is dropped. The 3,000-character notification ceiling stays; overflow moves to the next message instead of being cut.
   A table is a unit. If it fits in the room left in the current message it stays there. If it does not, and it fits in one message, the whole table including its heading moves to the next message. If it is longer than one message, it continues across messages with the header repeated and only whole rows in each. A row is never cut.
   Alternative considered: cut on a section boundary and name what was omitted. Rejected, because a long change list is the part the reader needs, and omitting it recreates the current failure in a shorter form.

## Risks / Trade-offs

- [A long change list still overflows one message] → What does not fit the channel message continues as replies in its thread, so the change list is delivered rather than cut.

## Migration Plan

No stored-state migration. The change takes effect on the next proposal message. Rollback is reverting the renderer and Slack publisher changes.

## Open Questions

None that change the specs or the task breakdown.

# Proposal

## Why

The Slack message prints the current calendar as if it were the plan, without saying which run or window it came from, and cuts off the only section that says what would change.

## What Changes

- **BREAKING** for the proposal message: it leads with the planning run and its window, captions the deadline-risk table and shows each row's reason, lists proposed changes before the schedule, links every mentioned task to Todoist, and collapses unchanged current-calendar placements to a count.
- A proposal that does not fit in one Slack message continues in replies to that message. The channel message stays whole, and a table is kept whole in one message or continued with its header, never split mid-row.

## Capabilities

### New Capabilities

- `proposal-message`: how a plan proposal is rendered in Slack, including the run and horizon, the deadline-risk table, proposed changes, task links, and threaded continuation.

### Modified Capabilities

None. Letting a proposal move an ordinary current placement is a separate change, `reschedule-movable-placements`.

## Impact

- `MessageRenderer` and `SlackMessagingGateway` change what a proposal message contains. A proposal that exceeds one message is posted as the channel message plus replies in its thread. Reply numbers and the approve/reject/apply-safe grammar stay the same.
- The calendar image of the proposed schedule is a separate change, `proposal-week-calendar-images`.
- No change to scheduling, sync authority, or approval. This change only changes what the message says.

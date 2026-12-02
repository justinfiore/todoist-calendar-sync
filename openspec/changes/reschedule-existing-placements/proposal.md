# Proposal

## Why

A proposal cannot fix a stacked calendar. Every task that already has a time is copied back at that time and stamped so the proposal refuses to move it, so overlapping planner events stay overlapping and the planner only fills gaps around them. The Slack message then prints that locked calendar as if it were the plan, without saying which run or window it came from, and cuts off the only section that says what would change.

## What Changes

- A reconciled current placement is the starting point a new proposal may move, not a lock. The scheduler proposes a new time when the current one conflicts with another planner task, a hard blocker, or a deadline, and reports the move as a proposed change.
- A time the user actually moved by hand, and any placement inside the freeze window, stays protected. `keep_manual_moves` keeps its meaning: it protects hand-moved times from being overwritten, and it is not the switch that unlocks rescheduling.
- Protected placements that leave a hard deadline unmeetable are preserved and reported as risk, matching the existing deadline policy. They are not silently moved.
- A move of an existing placement inside the approval window requires approval, the same way a move of a prior plan placement does today.
- **BREAKING** for the proposal message: it leads with the planning run and its window, captions the deadline-risk table and shows each row's reason, lists proposed changes before the schedule, links every mentioned task to Todoist, and collapses unchanged current-calendar placements to a count.
- A proposal that does not fit in one Slack message continues in replies to that message. The channel message stays whole, and a table is kept whole in one message or continued with its header, never split mid-row.
- The proposed schedule is delivered as calendar images rather than a text dump: one image per week of the planning window, posted in the proposal thread. Unchanged current placements stay a count.

## Capabilities

### New Capabilities

- `proposal-message`: how a plan proposal is rendered in Slack, including the run and horizon, the deadline-risk table, proposed changes, task links, threaded continuation, and a week-by-week calendar image of the proposed schedule.

### Modified Capabilities

- `planner-schedule-sync`: a fresh proposal may supersede a reconciled current placement that the user did not move by hand and that is outside the freeze window, instead of treating every current placement as protected.
- `task-deadline-policy`: protected placements remain limited to hand-moved and frozen placements; an ordinary current time does not count as protected capacity.

## Impact

- `RoutedPlanningInputs` currently stamps `manualOverride` on every reconciled placement and retains all of them while `keep_manual_moves` is on. That is the behavior this change replaces.
- `DeterministicScheduler` and `PlanApplier` keep their protection rules for hand-moved and frozen blocks. `keep_manual_moves` is unchanged.
- `MessageRenderer` and `SlackMessagingGateway` change what a proposal message contains. A proposal that exceeds one message is posted as the channel message plus replies in its thread. The proposed schedule is rendered as one calendar image per week and uploaded to that thread, which requires adding `files:write` to the Slack app. Reply numbers and the approve/reject/apply-safe grammar stay the same.
- No new dependency, no schema migration, no change to sync authority: sync still mirrors current schedules, and only an authorized plan applies a move.

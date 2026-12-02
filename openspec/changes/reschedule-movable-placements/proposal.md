# Proposal

## Why

A proposal cannot fix a stacked calendar. Every task that already has a time is copied back at that time and stamped so the proposal refuses to move it, so overlapping planner events stay overlapping and the planner only fills gaps around them.

## What Changes

- A reconciled current placement is the starting point a new proposal may move, not a lock. The scheduler proposes a new time when the current one conflicts with another planner task, a hard blocker, or a deadline, and reports the move as a proposed change.
- A time the user actually moved by hand, and any placement inside the freeze window, stays protected. `keep_manual_moves` keeps its meaning: it protects hand-moved times from being overwritten, and it is not the switch that unlocks rescheduling.
- Protected placements that leave a hard deadline unmeetable are preserved and reported as risk, matching the existing deadline policy. They are not silently moved.
- A move of an existing placement inside the approval window requires approval, the same way a move of a prior plan placement does today.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `planner-schedule-sync`: a fresh proposal may supersede a reconciled current placement that the user did not move by hand and that is outside the freeze window, instead of treating every current placement as protected.
- `task-deadline-policy`: protected placements remain limited to hand-moved and frozen placements; an ordinary current time does not count as protected capacity.

## Impact

- `RoutedPlanningInputs` currently stamps `manualOverride` on every reconciled placement and retains all of them while `keep_manual_moves` is on. That is the behavior this change replaces.
- `DeterministicScheduler` and `PlanApplier` keep their protection rules for hand-moved and frozen blocks. `keep_manual_moves` is unchanged.
- No new dependency, no schema migration, no change to sync authority: sync still mirrors current schedules, and only an authorized plan applies a move.
- How the proposal is rendered in Slack is a separate change, `reschedule-existing-placements`.

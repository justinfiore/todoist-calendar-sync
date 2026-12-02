# Proposal

## Why

A proposal cannot fix a stacked calendar. Every task that already has a time is copied back at that time and stamped so the proposal refuses to move it, so overlapping planner events stay overlapping and the planner only fills gaps around them.

## What Changes

- A reconciled current placement is the starting point a new proposal may move, not a lock. The scheduler proposes a new time when the current one conflicts with another planner task, a hard blocker, or a deadline, and reports the move as a proposed change.
- `planner.stability.keep_manual_moves` (default `true`) protects detected hand-moved times only when enabled. With it set to `false`, a hand-moved time is a preference eligible for rescheduling, unless independently frozen; it need not move. Ordinary current placements are movable regardless of this setting.
- An eligible, unfrozen hand-moved placement with `keep_manual_moves: false` has "squatters' rights" at its current feasible interval: when Todoist priority, effective deadline date, and hard/soft classification match, the incumbent wins, even if only one task can fit. At equal priority, a sooner or harder deadline can displace it. Use the existing priority and deadline-urgency scoring for other importance trade-offs, not task IDs or incidental placement bonuses. Preserve otherwise feasible completion of all hard commitments; when equal-ranked hard tasks cannot both fit, keep the incumbent and report the other's risk. This is a soft preference, not a hard blocker.
- The Todoist label configured by `planner.tasks.manual_label` (default `manual`) is separate from detecting a hand move. A task carrying this label is excluded from automatic placement or movement, but its existing timed placement remains in planning inputs as a hard blocker. Other tasks must not be scheduled over it, regardless of `keep_manual_moves` or the freeze window. An unscheduled manual-labeled task has no occupied interval to block.
- `planner.stability.freeze_within` (default `PT48H`) protects placements starting within the configured duration from the planning time, independently of `keep_manual_moves`. `PT24H` protects the next 24 hours; `PT0S` removes the forward-looking freeze window. Explicitly frozen placements remain protected as well.
- Protected placements that leave a hard deadline unmeetable are preserved and reported as risk, matching the existing deadline policy. They are not silently moved.
- `planner.stability.require_approval_for_move_within` (default `P7D`) allows proposed moves but requires explicit approval before applying a move whose current start is inside that window. The check uses the current start, not the proposed start; `apply-safe` skips such moves without approval. Beyond this window, the overall operating mode may still require approval. Unlike freezing, this rule gates application rather than protecting a placement from rescheduling.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `planner-schedule-sync`: a fresh proposal may supersede a reconciled current placement that the user did not move by hand and that is outside the freeze window, instead of treating every current placement as protected.
- `task-deadline-policy`: distinguish fixed manual-labeled work, frozen placements, and hand moves protected by configuration from movable capacity. Squatters' rights break equal-rank competition without preventing more important or urgent work from displacing an unprotected placement.

## Impact

- `RoutedPlanningInputs` currently stamps `manualOverride` on every reconciled placement and retains all of them while `keep_manual_moves` is on. That is the behavior this change replaces.
- `DeterministicScheduler` gives feasible unprotected hand-moved incumbents preference over equally ranked competing work; its existing churn penalty alone does not guarantee this across task ordering. `PlanApplier` keeps existing approval and protection rules. The meaning and default of `keep_manual_moves` are unchanged.
- No new dependency, no schema migration, no change to sync authority: sync still mirrors current schedules, and only an authorized plan applies a move.
- How the proposal is rendered in Slack is a separate change, `reschedule-existing-placements`.

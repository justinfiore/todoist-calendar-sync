# Design

## Context

See proposal.md for why. Two mechanisms currently collapse into one flag.

`RoutedPlanningInputs.block` builds every reconciled current placement with `manualOverride` hardcoded to true and the reason "Reconciled current schedule; proposal does not authorize a move." Its retention filter then keeps a block when it is frozen, when `keep_manual_moves` is on, or when it falls inside the freeze window. With the default on, every current placement is kept and inserted as a hard blocker, so the scheduler never considers moving it.

`keep_manual_moves` means something else at apply time. `PlanApplier.detectBlockDrift` uses it to decide whether a calendar event the user dragged away from the last applied time is protected from being overwritten. Turning it off disables that protection. It does not unlock rescheduling, because the block still carries `manualOverride`.

The deadline policy already states the intended rule: preserve manual and frozen placements, and report a hard deadline they make unmeetable. The scheduler honors that for blocks flagged manual or frozen. The defect is that reconciliation flags every current placement as manual.

## Goals / Non-Goals

**Goals:**

- A reconciled current placement enters planning as a previous placement the scheduler may move, occupying its current time until the scheduler moves it.
- Hand-moved and frozen placements stay protected and stay hard blockers.
- A proposed move of an existing placement is reported with both times and follows the existing approval-window rule.

**Non-Goals:**

- Changing what `keep_manual_moves` protects. It still governs hand-moved times only.
- Changing sync authority. Sync still mirrors current schedules and does not choose new times.
- Changing deadline classification.
- Re-optimizing placements that do not conflict and are not needed to meet a deadline. The scheduler already penalizes churn; this change does not ask it to reshuffle a calm calendar.
- Changing how a proposal is rendered in Slack. That is `reschedule-existing-placements`.

## Decisions

1. **Split "current" from "hand-moved" at reconciliation.** A reconciled placement is built with `manualOverride` false unless the user moved it by hand since the last applied plan. Frozen stays frozen. The retention filter then keeps only frozen and hand-moved blocks, and only those become hard blockers. The rest enter the scheduler as previous placements, so it can emit a `move` when the current time conflicts or loses to a deadline.
   Alternative considered: key the retention filter off `keep_manual_moves`. Rejected, because that flag protects hand-moved times at apply time, and overloading it is what produced the current behavior.

2. **Detect a hand move from the applied baseline, not from the flag.** A placement is hand-moved when its live calendar time differs from the last applied time for that event and the change was not written by the planner. This reuses the comparison `PlanApplier.detectBlockDrift` already makes. Where no applied baseline exists, the placement is treated as current rather than hand-moved, so the first reviewed plan can deconflict a calendar the planner inherited.
   Alternative considered: treat any time the planner did not itself write as hand-moved. Rejected, because that is true of the entire inherited calendar and would lock the overlap the user showed.

## Risks / Trade-offs

- [A proposal moves a time the user set and forgot about] → Moves inside the approval window still require approval, and the message shows both times. A hand move, once detected against the applied baseline, is protected.
- [No applied baseline exists for an inherited calendar, so nothing is detected as hand-moved] → Accepted. The first reviewed plan is allowed to propose moves; the user approves them. Subsequent plans protect drags made after that.
- [Existing tests assert that reconciled placements are retained] → Those tests encode the defect. They are updated to assert the new rule rather than weakened.

## Migration Plan

No stored-state migration. The change takes effect on the next proposal; existing stored plans are unchanged and a stale plan still fails its input check. Rollback is reverting the reconciliation change. `keep_manual_moves` needs no config edit.

## Open Questions

None that change the specs or the task breakdown.

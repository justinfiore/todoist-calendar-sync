# Design

## Context

See proposal.md for why. Two mechanisms currently collapse into one flag.

`RoutedPlanningInputs.block` builds every reconciled current placement with `manualOverride` hardcoded to true and the reason "Reconciled current schedule; proposal does not authorize a move." Its retention filter then keeps a block when it is frozen, when `keep_manual_moves` is on, or when it falls inside the freeze window. With the default on, every current placement is kept and inserted as a hard blocker, so the scheduler never considers moving it.

`keep_manual_moves` means something else at apply time. `PlanApplier.detectBlockDrift` uses it to decide whether a calendar event the user dragged away from the last applied time is protected from being overwritten. Turning it off disables that protection. It does not unlock rescheduling, because the block still carries `manualOverride`.

The deadline policy already states the intended rule: preserve manual and frozen placements, and report a hard deadline they make unmeetable. The scheduler honors that for blocks flagged manual or frozen. The defect is that reconciliation flags every current placement as manual.

## Goals / Non-Goals

**Goals:**

- A reconciled current placement enters planning as a previous placement the scheduler may move, occupying its current time until the scheduler moves it.
- Hand-moved placements stay protected and stay hard blockers when `keep_manual_moves` is true. Frozen placements stay protected independently.
- With `keep_manual_moves` false, preserve feasible hand-moved intervals against equal-ranked competitors without locking them against more important or urgent work.
- Keep manual-labeled tasks out of automatic placement and movement, while including their existing timed placements as hard blockers.
- A proposed move of an existing placement is reported with both times and follows the existing approval-window rule.

**Non-Goals:**

- Changing what `keep_manual_moves` protects. It still governs hand-moved times only.
- Changing sync authority. Sync still mirrors current schedules and does not choose new times.
- Changing deadline classification.
- Re-optimizing placements that do not conflict and are not needed to meet a deadline. The scheduler already penalizes churn; this change does not ask it to reshuffle a calm calendar.
- Changing how a proposal is rendered in Slack. That is `reschedule-existing-placements`.

## Decisions

1. **Split "current" from "hand-moved" at reconciliation.** A reconciled placement is built with `manualOverride` false unless the user moved it by hand since the last applied plan. Among optimizer-eligible placements, retain a block as a hard blocker only when it is frozen or when it is hand-moved and `planner.stability.keep_manual_moves` is true (the default). With this flag false, hand-moved times enter the scheduler as previous-placement preferences, eligible but not required to move. Ordinary current times enter as previous placements regardless of the flag. Manual-labeled tasks remain outside optimization but their timed placements remain hard blockers, as described below.
   Alternative considered: retain every current placement whenever `keep_manual_moves` is true. Rejected, because the flag governs hand-moved protection only, not whether ordinary placements can be rescheduled.

2. **Detect a hand move from the applied baseline, not from the flag.** A placement is hand-moved when its live calendar time differs from the last applied time for that event and the change was not written by the planner. This reuses the comparison `PlanApplier.detectBlockDrift` already makes. Where no applied baseline exists, the placement is treated as current rather than hand-moved, so the first reviewed plan can deconflict a calendar the planner inherited.
   Alternative considered: treat any time the planner did not itself write as hand-moved. Rejected, because that is true of the entire inherited calendar and would lock the overlap the user showed.

3. **Keep freeze and approval windows independent.** `planner.stability.freeze_within` defaults to `PT48H` and protects placements starting from the planning time through the end of that duration, independently of `keep_manual_moves`. `PT0S` removes the forward-looking window, not an explicit frozen flag. `planner.stability.require_approval_for_move_within` defaults to `P7D`: an otherwise movable placement whose current start is within the approval window may be proposed for a move, but applying it requires explicit approval, including under `apply-safe`. The current start determines this requirement, not the proposed start. Outside the window, overall operating-mode approval rules still apply. For example, with the defaults an ordinary placement three days away is not frozen, but moving it requires approval.

4. **Give movable hand-moved incumbents squatters' rights, not reservations.** For an optimizer-eligible, unfrozen hand-moved placement with `keep_manual_moves` false, retain its current feasible interval over a competitor with the same Todoist priority, effective deadline date, and hard/soft classification (two absent deadlines also match). This exact tie is not broken by capacity-pressure differences, stable task IDs, batching, context, or other incidental placement bonuses. At equal priority, a sooner deadline with no weaker classification, or a harder deadline with no later date, outranks the incumbent. Resolve remaining trade-offs, including higher priority versus earlier deadline and earlier-soft versus later-hard deadlines, using the existing `PlanScorer.priorityWeight` plus `deadlineUrgency` components and existing deadline policy; an equal importance score favors retaining the incumbent. Do not include batching, context, weather bonuses, fragmentation, or churn penalties in the inter-task importance comparison; feasibility checks still apply. This preference concerns retaining the current interval only, not choosing arbitrary alternative intervals. It must not become a hard reservation. Preserve the ability to complete all hard commitments when a feasible arrangement exists; if equally ranked hard tasks cannot both fit, the incumbent wins and the other is reported at risk. Conflicting current placements must still be deconflicted. The current churn penalty only compares placements for a task once it is processed and does not guarantee this inter-task preference when a newcomer is processed first.

5. **Manual label means fixed work, not invisible work.** `planner.tasks.manual_label` defaults to `manual` and is independent of the inferred hand-moved flag. Exclude labeled tasks from automatic placement and movement, but keep existing timed placements in availability inputs as hard blockers with either value of `keep_manual_moves` and outside the freeze window as well. Do not place other tasks over them or move them to accommodate higher-priority work; report hard scheduling risk when appropriate. Without a scheduled interval there is no capacity to block. Preserve existing date-only projection semantics rather than inventing a timed reservation for a date-only task. A mixed projection containing a manual-labeled member must not be partially moved.

## Application boundary (unchanged)

Scheduling chooses proposed times; it does not grant write authority. Keep the existing application rules rather than introducing a new authorization policy here:

- `preview` performs zero remote writes.
- `approval_required` requires an approval bound to the exact plan id, version, and hash.
- `apply_safe_changes` may apply eligible unprotected changes without approval, but withholds protected blocks and changes marked `approvalRequired` without valid explicit approval. The `apply-safe` action does not escalate authority.
- `fully_automated` currently refuses writes; this proposal does not enable it.
- Routed application revalidates bound source inputs before dependent writes, with existing ownership, destination, and guarded-write checks unchanged. Approval does not make stale inputs valid.

The move-window marker depends on the current start and remains independent of the importance comparison above. These notes summarize existing behavior in `PlanApplier.evaluateApproval`, `PlanApplier.blockRequiresApproval`, and `RoutedPlanApplication.apply`; they do not redefine which tasks scheduling may move. See also the main `planner-schedule-sync` requirement on stale input and `calendar-provider-routing` approval/ownership safety contracts.

## Risks / Trade-offs

- [A proposal moves a time the user set and forgot about] → Moves whose current start is inside the approval window still require approval, and the proposed change records both times. A hand move, once detected against the applied baseline, is protected when `keep_manual_moves` is true; freezing applies independently.
- [No applied baseline exists for an inherited calendar, so nothing is detected as hand-moved] → Accepted. The first reviewed plan is allowed to propose moves subject to the approval policy. Subsequent plans protect detected drags when `keep_manual_moves` is true.
- [Existing tests assert that reconciled placements are retained] → Those tests encode the defect. They are updated to assert the new rule rather than weakened.

## Migration Plan

No stored-state migration. The change takes effect on the next proposal; existing stored plans are unchanged and a stale plan still fails its input check. Rollback is reverting the reconciliation change. `keep_manual_moves` needs no config edit.

## Open Questions

None that change the specs or the task breakdown.

# Tasks

## 1. Reconciliation lets a proposal move an ordinary current placement

- [ ] 1.1 Stop stamping `manualOverride` on every reconciled placement in `RoutedPlanningInputs.block`, and set it only when the live calendar time differs from the last applied time for that event and the planner did not write the change. Verify with a test that two overlapping planner-owned events, neither hand-moved and neither inside the freeze window, produce a proposal that moves at least one and names both times.
- [ ] 1.2 Change the retention filter so only frozen and hand-moved placements are retained and inserted as hard blockers, and pass the rest to the scheduler as previous placements. Verify that a hand-moved placement and a placement inside the freeze window stay at their current times, and that an ordinary current placement is movable.
- [ ] 1.3 Keep `keep_manual_moves` governing hand-moved protection only, in both reconciliation and `PlanApplier.detectBlockDrift`. Verify that setting it to false does not by itself unlock rescheduling, and that with it on a hand-moved event is still protected from overwrite.
- [ ] 1.4 Update the tests that assert every reconciled placement is retained, so they assert the new rule instead. Verify the planner scheduling and sync test suites pass.

## 2. Hard deadlines displace an ordinary current time

- [ ] 2.1 Confirm the scheduler treats an ordinary current placement as movable capacity when it occupies the only interval in which a hard task can finish on time, and emits a move. Verify with a test where a hand-moved or frozen placement in that interval is preserved and reported as hard scheduling risk, while an ordinary one is moved and the hard task lands on time.
- [ ] 2.2 Verify a proposed move of an existing placement inside the approval window carries the existing approval-required marker, and that apply writes nothing for it without explicit approval.

# Tasks

## 1. Reconciliation lets a proposal move an ordinary current placement

- [ ] 1.1 Stop stamping `manualOverride` on every reconciled placement in `RoutedPlanningInputs.block`, and set it only when the live calendar time differs from the last applied time for that event and the planner did not write the change. Verify with a test that two overlapping planner-owned events, neither hand-moved and neither inside the freeze window, produce a proposal that moves at least one and names both times.
- [ ] 1.2 Change the retention filter so only frozen and hand-moved placements are retained and inserted as hard blockers, and pass the rest to the scheduler as previous placements. Verify that a hand-moved placement and a placement inside the freeze window stay at their current times, and that an ordinary current placement is movable.
- [ ] 1.3 Keep `keep_manual_moves` governing hand-moved protection only, in both reconciliation and `PlanApplier.detectBlockDrift`. Verify that setting it to false does not by itself unlock rescheduling, and that with it on a hand-moved event is still protected from overwrite.
- [ ] 1.4 Update the tests that assert every reconciled placement is retained, so they assert the new rule instead. Verify the planner scheduling and sync test suites pass.

## 2. Hard deadlines displace an ordinary current time

- [ ] 2.1 Confirm the scheduler treats an ordinary current placement as movable capacity when it occupies the only interval in which a hard task can finish on time, and emits a move. Verify with a test where a hand-moved or frozen placement in that interval is preserved and reported as hard scheduling risk, while an ordinary one is moved and the hard task lands on time.
- [ ] 2.2 Verify a proposed move of an existing placement inside the approval window carries the existing approval-required marker, and that apply writes nothing for it without explicit approval.

## 3. The proposal message says what it proposes

- [ ] 3.1 Pass the run name and horizon into `renderProposal` and print them as the first line, as dates in the messaging timezone. Verify an eight-day proposal starts with the run name and its window, and that a message missing either says so.
- [ ] 3.2 Render the deadline-risk table under a heading that names the count, and add the reason column from the row data already computed. Verify the row numbers are unchanged from the current inventory ordering.
- [ ] 3.3 Render proposed changes before the schedule, with the task title, the existing task link, and both times. Verify a moved task shows its current and proposed time ahead of the schedule, and that no section shows a raw task id as its label.
- [ ] 3.4 Collapse placements the proposal does not change to a count under a heading that says they are already on the calendar and not part of the proposal. Verify the message does not print one line per such placement and does not call them manual.
- [ ] 3.5 Post a proposal that exceeds one Slack message as the channel message plus replies in its thread, in order, with the channel message saying the proposal continues in the thread. Verify that nothing is dropped, that no message ends mid-entry, and that the existing truncation tests are updated to expect continuation rather than an omitted-character notice.
- [ ] 3.6 Keep a table whole in one message, or continue it with its header repeated and only whole rows in each message. Verify that a table which fits only in the next message moves there whole, and that a table longer than one message repeats its header and omits no row.
- [ ] 3.7 Render the proposed schedule as one calendar image per week of the planning window and upload each image to the proposal thread, in order, labeled with its week. Verify that a window within one week produces one image, that an eight-day window starting on Sunday produces two labeled images, and that the message text does not list the scheduled entries.
- [ ] 3.8 Add `files:write` to the Slack app manifest and document the reinstall. Verify the manifest grants it, and that a proposal whose upload is rejected for a missing scope still posts its text and says the calendar image could not be attached.

## 4. End to end

- [ ] 4.1 Run the planner test suite and verify a fixture with two planner events stacked at the same time yields a proposal that deconflicts them, protects a hand-moved event, and renders the run, the window, the captioned risk table, and the changes ahead of the schedule.

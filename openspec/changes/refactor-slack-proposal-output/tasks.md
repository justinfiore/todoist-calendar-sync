# Tasks

## 1. The proposal message says what it proposes

- [x] 1.1 Pass the run name and horizon into `renderProposal` and print them as the first line, as dates in the messaging timezone. Verify an eight-day proposal starts with the run name and its window, and that a message missing either says so.
- [x] 1.2 Render the deadline-risk table under a heading that names the count, and add the reason column from the row data already computed. Verify the row numbers are unchanged from the current inventory ordering.
- [x] 1.3 Render proposed changes before the schedule, with the task title, the existing task link, and both times. Verify a moved task shows its current and proposed time ahead of the schedule, and that no section shows a raw task id as its label.
- [x] 1.4 Collapse placements the proposal does not change to a count under a heading that says they are already on the calendar and not part of the proposal. Verify the message does not print one line per such placement and does not call them manual.
- [x] 1.5 Post a proposal that exceeds one Slack message as the channel message plus replies in its thread, in order, with the channel message saying the proposal continues in the thread. Verify that nothing is dropped, that no message ends mid-entry, and that the existing truncation tests are updated to expect continuation rather than an omitted-character notice.
- [x] 1.6 Keep a table whole in one message, or continue it with its header repeated and only whole rows in each message. Verify that a table which fits only in the next message moves there whole, and that a table longer than one message repeats its header and omits no row.

## 2. End to end

- [x] 2.1 Render a proposal fixture and verify the message names the run and window, captions the risk table with its reason column, lists changes ahead of the schedule with task links, collapses unchanged placements to a count, and continues in thread replies when it does not fit, with no table split mid-row.

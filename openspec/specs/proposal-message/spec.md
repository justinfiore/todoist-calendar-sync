# proposal-message Specification

## Purpose

Renders a plan proposal so the reader can see which run it came from, what it would change, and which tasks need a decision, without reading the current calendar as if it were the plan.

## Requirements

### Requirement: A proposal names its run and window
A proposal message SHALL begin with the planning run name and the window the plan was built for, stated as dates in the messaging timezone. A message that cannot name both SHALL say so rather than omit the line.

#### Scenario: Eight-day run
- **WHEN** the eight-day run produces a proposal
- **THEN** the first line SHALL name the eight-day run and the start and end dates of its window

### Requirement: The deadline-risk table is captioned
A proposal that carries deadline-risk rows SHALL render them under a heading that says they need a decision, and each row SHALL show why it is there. The row numbers SHALL stay stable for the life of the proposal.

#### Scenario: Two tasks are at risk
- **WHEN** a proposal has two deadline-risk rows
- **THEN** the table SHALL appear under a heading naming the count, and each row SHALL include its reason

### Requirement: Proposals omit the unscheduled task list
A proposal message SHALL NOT include an Unscheduled section or enumerate tasks merely because they were not scheduled. Unscheduled tasks that meet the deadline-risk policy SHALL remain in the deadline-risk table.

#### Scenario: Unscheduled tasks include deadline risks and ordinary backlog
- **WHEN** a plan contains both an unscheduled task at deadline risk and an unscheduled task without a deadline
- **THEN** the proposal SHALL include the at-risk task in the deadline-risk table, SHALL NOT list the ordinary backlog task, and SHALL NOT include an Unscheduled section

### Requirement: Proposed changes come before the schedule
A proposal message SHALL list what would change before it lists the schedule. Each change SHALL name the task by title, link the task, and give the current time and the proposed time when both exist.

#### Scenario: A task would move
- **WHEN** the plan moves a task from one time to another
- **THEN** the changes section SHALL show the task title, a link to the task, the current time, and the proposed time, ahead of the schedule

### Requirement: Every mentioned task is linked
Every task named in a proposal message SHALL link to that task. The link SHALL be the only way the message identifies the task for the reader; a raw task id SHALL NOT be the visible label.

#### Scenario: A task appears in three sections
- **WHEN** one task appears in the risk table, the changes, and the schedule
- **THEN** each mention SHALL link to the same task

### Requirement: Unchanged current placements collapse
Placements the proposal would not change SHALL be summarized by count under a heading that says they are already on the calendar and not part of the proposal. The message SHALL NOT list them individually by default, and SHALL NOT describe them as manual.

#### Scenario: A long unchanged calendar
- **WHEN** the plan carries current placements the proposal does not move
- **THEN** the message SHALL show their count under that heading and SHALL NOT print one line per placement

### Requirement: A long proposal continues in its thread
When a proposal exceeds one Slack message, the channel message SHALL contain only whole sections and the remainder SHALL be posted as replies in that message's thread, in the same order. No content SHALL be dropped, and no message SHALL end mid-entry. The channel message SHALL say that the proposal continues in the thread.

#### Scenario: The changes outgrow the channel message
- **WHEN** the run line, the risk table, and the changes together exceed one message
- **THEN** the channel message SHALL end on a whole section and SHALL say the proposal continues in the thread, and the following replies SHALL carry the remaining sections in order

### Requirement: A table is never split mid-row
A table that fits in the remaining room of a message SHALL stay there whole. A table that does not fit SHALL move whole to the next message when it fits in one message, and SHALL otherwise continue across messages with its header repeated and only whole rows in each. A row SHALL NOT be cut.

#### Scenario: The risk table fits only in the next message
- **WHEN** the deadline-risk table does not fit in the room left in the channel message but fits in one message on its own
- **THEN** the channel message SHALL end before the table and the table SHALL appear whole, under its heading, in the first thread reply

#### Scenario: The risk table is longer than one message
- **WHEN** the deadline-risk table has more rows than fit in one message
- **THEN** each message that carries part of it SHALL repeat the header and contain only whole rows, and the rows SHALL appear in their original order with no row omitted

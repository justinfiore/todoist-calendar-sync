# Spec Delta

## Purpose

Renders a plan proposal so the reader can see which run it came from, what it would change, and which tasks need a decision, without reading the current calendar as if it were the plan.

## ADDED Requirements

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

### Requirement: Truncation lands on a section boundary
When a proposal message exceeds the delivery limit, the cut SHALL fall on a section boundary and the message SHALL say which sections were omitted. It SHALL NOT end mid-line.

#### Scenario: The schedule does not fit
- **WHEN** the rendered schedule exceeds the remaining delivery limit
- **THEN** the message SHALL end the schedule at a whole entry and SHALL say that the schedule was truncated and how many entries remain

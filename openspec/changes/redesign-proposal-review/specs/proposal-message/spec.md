# Spec Delta

## ADDED Requirements

### Requirement: A review brief exposes the decision before detail
A review-mode proposal SHALL show run/window/timezone, revision/status, proposed change count, apply-safe eligibility, unresolved deadline-risk count and unchanged placement count before detailed lists. It SHALL state whether anything has been applied and expose exact-candidate review and complete-text entry points without requiring the reviewer to read overflow pages.

#### Scenario: Large proposal starts with a usable brief
- **WHEN** a candidate has 60 deadline risks, 30 proposed moves and 10 unchanged placements
- **THEN** the root message SHALL expose those counts and next steps within the first message without a 60-row table displacing the decision brief
- **AND** it SHALL NOT describe risk tasks, change records and placements as the same unit

## MODIFIED Requirements

### Requirement: The deadline-risk table is captioned
A proposal that carries deadline-risk rows SHALL expose them under a heading that says they need a decision, and each row or review entry SHALL show why it is there. The row numbers SHALL stay stable for the life of the proposal. Review mode SHALL expose the count and direct access in the brief; complete-text mode SHALL retain the captioned table and its context.

#### Scenario: Two tasks are at risk
- **WHEN** a proposal has two deadline-risk rows
- **THEN** risk detail SHALL appear under a heading naming the count, and each row or entry SHALL include its reason

#### Scenario: Details are opened after paging
- **WHEN** a reviewer opens the second page of risk detail
- **THEN** the original proposal's numbers, linked titles, project, Deadline, policy, priority and reason SHALL remain available without renumbering

### Requirement: Proposals omit the unscheduled task list
A proposal message SHALL NOT include an Unscheduled section or enumerate tasks merely because they were not scheduled. Unscheduled tasks that meet the deadline-risk policy SHALL remain in the proposal's deadline-risk detail, rendered as a table in complete-text mode or as review entries in review mode.

#### Scenario: Unscheduled tasks include deadline risks and ordinary backlog
- **WHEN** a plan contains both an unscheduled task at deadline risk and an unscheduled task without a deadline
- **THEN** the proposal SHALL include the at-risk task in deadline-risk detail, SHALL NOT list the ordinary backlog task, and SHALL NOT include an Unscheduled section

### Requirement: Proposed changes come before the schedule
A proposal SHALL expose what would change before its proposed schedule. Each change SHALL name the task by title, link the task, and give the current time and proposed time when both exist. Review mode SHALL open first proposals on Changes and verified successors on Since last revision, with Changes directly available. The schedule SHALL be an optional By day agenda; complete-text mode SHALL list changes before the schedule.

#### Scenario: A task would move
- **WHEN** the plan moves a task from one time to another
- **THEN** change detail SHALL show the task title, a link to the task, the current time and the proposed time before schedule detail

#### Scenario: Reopen a successor from its thread receipt
- **WHEN** a successor and its predecessor are verified and the successor is published in the originating thread
- **THEN** its review entry point SHALL open that exact successor on Since last revision with Changes still available
- **AND** the thread SHALL expose the successor's risk count and actual application status rather than implying that feedback approval applied the plan

### Requirement: A long proposal continues in its thread
Complete-text delivery of a proposal that exceeds one Slack message SHALL continue in the same thread, in order, with whole sections where possible, no dropped content and no mid-entry cut. The first message SHALL say it continues. Review-mode delivery SHALL keep all detail reachable on demand and offer complete text in that thread instead of pushing every entry by default.

#### Scenario: The changes outgrow the channel message
- **WHEN** a complete-text proposal's run line, risk table and changes together exceed one message
- **THEN** the channel message SHALL end on a whole section and SHALL say the proposal continues in the thread, and following replies SHALL carry the remaining sections in order

#### Scenario: Review is unavailable
- **WHEN** a reviewer requests full text or the destination cannot support interactive review
- **THEN** complete-text delivery SHALL preserve all entries and the existing retry/resume behavior without reposting successfully delivered pages

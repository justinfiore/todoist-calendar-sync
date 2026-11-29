# Spec Delta

## MODIFIED Requirements

### Requirement: Manual edits are mirrored before future planning decisions
For an owned current occurrence, sync SHALL mirror timed Todoist Due/native-duration edits into calendar start/end and enabled calendar start/end edits into Todoist Due/native duration. Changes SHALL be reconciled from a verified common baseline. Deadline, recurrence, content, and completion SHALL remain unchanged by schedule mirroring. Date-only task markers SHALL represent preferences without reserving busy capacity or selecting a time.

#### Scenario: Todoist task moves
- **WHEN** the user changes a single task's Due from 10:00 to 14:00 without a competing calendar change
- **THEN** sync SHALL move its event to 14:00 without requiring plan approval or reusing an old proposal's time

#### Scenario: Calendar event is resized
- **WHEN** an owned single-task event changes from 30 minutes to 45 minutes without a competing task edit
- **THEN** enabled reverse sync SHALL verify a 45-minute native Todoist duration, even if the previous effective duration came from a label/default

#### Scenario: Recurring task is moved or resized
- **WHEN** sync updates a recurring task's current schedule
- **THEN** it SHALL preserve the full live recurrence tuple and completed count, retain the current occurrence identity, and SHALL NOT complete/reopen the task

#### Scenario: Date-only or absent Due
- **WHEN** initial reconstruction reads a date-only Due or a task without Due
- **THEN** it SHALL respectively create a nonblocking all-day task marker on that local date or no event, without inventing a Due time
- **AND** a later calendar edit that would convert all-day scheduling into timed scheduling SHALL be withheld as an explicit conflict rather than silently choosing a conversion

#### Scenario: User removes time from Todoist Due
- **WHEN** a verified one-sided Todoist edit changes a current timed Due into date-only Due
- **THEN** sync SHALL reconcile its owned active coverage into a nonblocking date marker without retaining the old busy interval, altering native duration, or selecting a replacement time
- **AND** shared projections SHALL use the existing member-split/replacement journal and preserve unaffected members

## ADDED Requirements

### Requirement: Date markers and genuine all-day events have different capacity meaning
An owned verified date-only task marker SHALL consume no planner or provider free/busy capacity, regardless of its destination's ordinary task-output occupancy rules. This exception SHALL NOT apply to unrelated, uncertain, or genuine all-day events. Those events SHALL retain configured roles, buffers, and inclusive-start/exclusive-end civil-date semantics across DST.

#### Scenario: Marker shares a date with an appointment
- **WHEN** a date-only task marker and a genuine timed appointment occupy the same local date
- **THEN** only the appointment's configured blocked interval SHALL be subtracted; the marker SHALL not hide the day's remaining capacity

#### Scenario: Genuine all-day commitment
- **WHEN** a genuine all-day event is classified as a hard blocker
- **THEN** its entire configured local-date interval SHALL remain blocked, including a 23-hour or 25-hour local day

#### Scenario: Unknown event resembles a task marker
- **WHEN** an all-day event lacks trustworthy current ownership and date-marker provenance
- **THEN** the planner SHALL NOT treat it as free solely because its title, calendar, or duration resembles a task

#### Scenario: Applied marker becomes work
- **WHEN** a conversion authorized under normal planning-mode rules replaces a date marker with a timed work event
- **THEN** provider free/busy and planner availability SHALL reserve the verified work interval exactly once and no date marker SHALL continue to claim active coverage for that occurrence

# Spec Delta

## Purpose

Shows the proposed schedule as a week calendar the reader can scan, instead of a list of times in the message text.

## ADDED Requirements

### Requirement: The proposed schedule is one image per week
The proposed schedule SHALL be delivered as calendar images posted in the proposal thread, one image per week the planning window covers. A window within one week SHALL produce exactly one image. A window covering more than one week SHALL produce one image per week, in order. Each image SHALL be labeled with its week.

#### Scenario: An eight-day window crosses two weeks
- **WHEN** a proposal's window runs from a Sunday through the following Monday
- **THEN** the thread SHALL receive two calendar images in order, the first labeled with the first week and the second labeled with the following week

#### Scenario: A window fits in one week
- **WHEN** a proposal's window falls within a single week
- **THEN** the thread SHALL receive exactly one calendar image for that week

### Requirement: The message text does not list the schedule
The proposal message text SHALL NOT list the proposed schedule entry by entry. Placements the proposal does not change SHALL remain a count in the text and SHALL NOT be drawn on the calendar as proposed changes.

#### Scenario: A proposal changes three tasks and leaves the rest
- **WHEN** a proposal moves or adds three tasks and leaves the remaining current placements unchanged
- **THEN** the message text SHALL NOT list the scheduled entries, the unchanged placements SHALL appear only as a count, and the calendar images SHALL show the proposed schedule

### Requirement: A missing upload scope does not drop the proposal
When the Slack app cannot upload a file, the proposal text SHALL still be posted and the message SHALL say the calendar image could not be attached.

#### Scenario: The app lacks file upload permission
- **WHEN** the image upload is rejected because the app token lacks permission to upload files
- **THEN** the proposal text SHALL be delivered and SHALL say the calendar image could not be attached

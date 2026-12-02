# Spec Delta

## MODIFIED Requirements

### Requirement: Manual edits invalidate stale plans and preserve current placements
An approved plan SHALL bind task schedule, native/effective durations, recurrence/occurrence, destination/rule fingerprint, and projection membership/revision. A changed bound input SHALL invalidate application before dependent writes. New proposals SHALL begin from reconciled current placements. A reconciled current placement whose time the user did not change by hand, and that is outside the freeze window, SHALL be movable by a fresh proposal, and that proposal SHALL report the move as a proposed change. Only a fresh authorized plan SHALL supersede a placement the user moved by hand, and only under the existing approval and protection policy.

#### Scenario: Edit after approval
- **WHEN** a task or group changes after its plan was approved
- **THEN** applying that plan SHALL report stale input and SHALL NOT restore its old schedule

#### Scenario: Proposal without application
- **WHEN** a new proposal suggests moving a task the user placed by hand
- **THEN** current Todoist and calendar placements SHALL remain unchanged until a fresh matching plan is authorized and applied

#### Scenario: Overlapping current placements
- **WHEN** two planner-owned events occupy the same time and neither was moved by hand nor falls inside the freeze window
- **THEN** a new proposal SHALL propose a non-overlapping time for at least one of them and SHALL name both the current time and the proposed time

#### Scenario: Ordinary current time is not a lock
- **WHEN** a planner-owned task has a current time the user did not move by hand and that time is outside the freeze window
- **THEN** a new proposal MAY move it to resolve a conflict or meet a deadline, and approving the proposal SHALL be what authorizes the move

# Spec Delta

## MODIFIED Requirements

### Requirement: Reconstruction preserves Todoist's current schedule
Reconstruction SHALL create individual routed planner-owned events from fresh live Todoist Due and resolved duration without optimizing, batching, changing Todoist fields, or initializing lifecycle metadata. Date-only tasks SHALL preserve their local date as nonblocking task markers rather than occupied all-day work; undated, ineligible and unroutable tasks SHALL be reported explicitly. Known unsynced calendar edits SHALL be reconciled or explicitly declined before deletion approval.

#### Scenario: Existing task is inconveniently scheduled
- **WHEN** Todoist schedules an eligible task outside working hours
- **THEN** reconstruction SHALL preserve that time and SHALL NOT move it to improve capacity

#### Scenario: Task changes during the gap
- **WHEN** Todoist Due changes after inventory and before reconstruction
- **THEN** reconstruction SHALL use and record the fresh live schedule, verify its event, and SHALL NOT restore inventory Due

#### Scenario: Legacy default time differs from date-only Due
- **WHEN** a reviewed legacy event starts at 09:00 but fresh Todoist Due is date-only
- **THEN** reconstruction SHALL use a nonblocking marker on the Todoist date, not infer an intentional 09:00 work appointment from the legacy default
- **AND** an unresolved manual calendar edit SHALL still prevent destructive migration

## ADDED Requirements

### Requirement: Existing date-only projections require reviewed representation upgrade
Changing existing owned date-only projections to nonblocking markers SHALL require a reviewed version-bound inventory, backup, exclusive writer authority, and resumable per-resource verification. The upgrade SHALL NOT choose work times or mutate Todoist. Old/unknown representations and pending operations SHALL block affected planning until reconciled. Historical and unrelated events SHALL remain outside the upgrade.

#### Scenario: Current all-day task projection is upgraded
- **WHEN** an approved unchanged resource matches live current date-only Due and occurrence
- **THEN** the upgrade SHALL preserve its date, task link, destination, and occurrence identity while verifying nonblocking semantics and versioned marker provenance
- **AND** parity SHALL distinguish date markers from timed placements before planning is enabled

#### Scenario: Human edit or ambiguous outcome intervenes
- **WHEN** a resource drifts after review or an upgrade write has unknown outcome
- **THEN** dependent writes SHALL stop and recovery SHALL reread the exact resource before continuing, without blind replay or overwriting human edits

#### Scenario: Rollback would restore busy interpretation
- **WHEN** rollback to an older representation is requested
- **THEN** restoration SHALL require separate approval and version checks, preserve subsequent edits and known history, and keep affected planning disabled until parity is reverified

# Spec Delta

## MODIFIED Requirements

### Requirement: Manual edits invalidate stale plans and preserve current placements
An approved plan SHALL bind task schedule, native/effective durations, recurrence/occurrence, destination/rule fingerprint, and projection membership/revision. A changed bound input SHALL invalidate application before dependent writes. New proposals SHALL begin from reconciled current placements. An optimizer-eligible reconciled current placement whose time the user did not change by hand, and that is outside the freeze window, SHALL be movable by a fresh proposal, and that proposal SHALL report the move as a proposed change. Only a fresh authorized plan SHALL supersede a placement the user moved by hand, and only under the existing approval and protection policy. Tasks carrying the configured manual label SHALL remain fixed and their timed placements SHALL block scheduling as specified below.

`planner.stability.keep_manual_moves` (default `true`) SHALL protect detected hand-moved placements only when enabled. With it false, an unfrozen hand-moved placement SHALL be eligible for rescheduling as a previous-placement preference, not a lock. `planner.stability.freeze_within` (default `PT48H`) SHALL protect placements starting from the planning time through the end of that duration independently of `keep_manual_moves`; `PT0S` SHALL remove the forward-looking freeze window without removing explicit frozen protection.

`planner.stability.require_approval_for_move_within` (default `P7D`) SHALL permit proposed moves but require explicit approval before applying a move whose current start is within that window. The check SHALL use the current start, not the proposed start, and `apply-safe` SHALL skip such moves without explicit approval. Outside this window, overall operating-mode approval requirements SHALL still apply.

#### Scenario: Edit after approval
- **WHEN** a task or group changes after its plan was approved
- **THEN** applying that plan SHALL report stale input and SHALL NOT restore its old schedule

#### Scenario: Proposal without application
- **WHEN** a new proposal suggests moving a task the user placed by hand
- **THEN** current Todoist and calendar placements SHALL remain unchanged until a fresh matching plan is authorized and applied

#### Scenario: Overlapping current placements
- **WHEN** two optimizer-eligible planner-owned events occupy the same time and neither was moved by hand nor falls inside the freeze window
- **THEN** a new proposal SHALL propose a non-overlapping time for at least one of them and SHALL name both the current time and the proposed time

#### Scenario: Ordinary current time is not a lock
- **WHEN** an optimizer-eligible planner-owned task has a current time the user did not move by hand and that time is outside the freeze window
- **THEN** a new proposal MAY move it to resolve a conflict or meet a deadline, and approving the proposal SHALL be what authorizes the move

#### Scenario: Hand-move protection is disabled
- **WHEN** `keep_manual_moves` is false and an optimizer-eligible detected hand-moved placement is neither explicitly frozen nor inside the configured freeze window
- **THEN** a new proposal MAY reschedule it, subject to the approval policy, without being required to move it

#### Scenario: Freezing is independent of hand-move protection
- **WHEN** `keep_manual_moves` is false and a placement is explicitly frozen or starts inside the configured freeze window
- **THEN** the placement SHALL remain protected from rescheduling

#### Scenario: Current start determines move approval
- **WHEN** an ordinary placement starts three days from planning time with the default 48-hour freeze and seven-day approval windows
- **THEN** a move MAY be proposed but SHALL NOT be applied without explicit approval, including under `apply-safe`, regardless of its proposed start

## ADDED Requirements

### Requirement: Manual-labeled tasks stay fixed and occupy capacity
A task carrying the label configured by `planner.tasks.manual_label` (default `manual`) SHALL be excluded from automatic placement and movement, but its existing timed placement SHALL be included in planning availability as a hard blocker. This SHALL apply independently of `keep_manual_moves`, freeze windows, and competing task priority. The label SHALL NOT be conflated with an inferred hand move. An unscheduled manual-labeled task SHALL NOT create a blocking interval; existing date-only projection semantics SHALL be preserved.

#### Scenario: Fixed manual-labeled work blocks a more important task
- **WHEN** a manual-labeled task has a timed placement outside the freeze window with `keep_manual_moves` false and higher-priority work needs that interval
- **THEN** the planner SHALL NOT move the labeled task or schedule the competing work over it
- **AND** SHALL report hard scheduling risk if the fixed placement prevents meeting a hard deadline

#### Scenario: A custom manual label has the same blocking semantics
- **WHEN** `planner.tasks.manual_label` is configured to a custom label and a task carrying that label has a timed placement
- **THEN** that task SHALL remain fixed and its interval SHALL block competing placements

#### Scenario: An unscheduled manual-labeled task does not reserve time
- **WHEN** a manual-labeled task has no scheduled interval
- **THEN** the planner SHALL NOT automatically place it or invent an interval to block

### Requirement: Movable hand-moved placements have squatters' rights against equal-ranked work
For an optimizer-eligible hand-moved placement outside the freeze window and not explicitly frozen, with `keep_manual_moves` false, the scheduler SHALL prefer keeping its current feasible interval over assigning that interval to competing work of equal Todoist priority and equal deadline urgency under the existing policy, including hard/soft classification and capacity pressure. Stable task IDs and incidental placement bonuses SHALL NOT defeat this preference. The incumbent SHALL remain movable, not a hard blocker: higher-priority or more deadline-urgent work MAY displace it, and feasibility and hard-deadline capacity constraints SHALL take precedence. This preference SHALL apply only to retaining the current interval, not to arbitrary alternative intervals.

#### Scenario: Equal-ranked newcomer cannot evict a feasible incumbent
- **WHEN** a hand-moved incumbent and an earlier-sorting newcomer compete for the incumbent's feasible current interval, their Todoist priority and deadline urgency are equal, and `keep_manual_moves` is false with neither placement frozen
- **THEN** the incumbent SHALL retain that interval and the newcomer SHALL use another feasible interval or remain unscheduled if none exists
- **AND** task ordering or incidental batching or context bonuses SHALL NOT reverse that result

#### Scenario: More important or urgent work may displace the incumbent
- **WHEN** a higher-priority or more deadline-urgent task needs an unprotected hand-moved incumbent's interval
- **THEN** the scheduler MAY propose moving the incumbent, subject to the existing approval policy for application

#### Scenario: Squatters' rights cannot preserve a conflict
- **WHEN** a hand-moved incumbent's current interval conflicts with a hard blocker or another current placement
- **THEN** the scheduler SHALL resolve the conflict rather than retaining overlapping placements on the strength of squatters' rights

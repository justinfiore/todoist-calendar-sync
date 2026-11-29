# Spec Delta

## Integration precedence

This delta explicitly revises the same-occurrence reconciliation contract in the unarchived `add-deadline-recurrence-support` change. It does not edit or archive that change. Its review-only handling is superseded only for unambiguous external edits satisfying the requirements below; unsafe outcomes remain fail-closed. The delivered `deadline-policy-and-risk-feedback` change remains authoritative for independent hard/soft classification, including its configurable hard default. Neither Due nor recurrence supplies a missing Deadline merely through scheduling.

## MODIFIED Requirements

### Requirement: User edits are distinguished from scheduler state
The system SHALL compare live recurrence, current Due, Deadline, labels, lifecycle metadata, verified common baselines and recorded planner operations before every mutation. Enabled lifecycle reconciliation SHALL automatically adopt an unambiguous external recurrence, Due or current-Deadline edit without a second confirmation, preserving native fields and human description text. It SHALL update only owned provenance, invalidate stale plans, and retain independent normal scheduling authority. Preview or disabled lifecycle authority SHALL NOT permit adoption writes. Planner echoes and unresolved or conflicting writes SHALL NOT become external-edit authority.

#### Scenario: User changes the recurrence expression
- **WHEN** the live complete recurrence tuple differs from the last verified tuple and intact occurrence authority, common baselines and resolved operation records establish an unambiguous external edit
- **THEN** SmartPlanner SHALL adopt the new tuple opaquely and refresh its fingerprint without rewriting native recurrence or the current Deadline
- **AND** subsequent scheduling SHALL require fresh source-bound planning, not another confirmation of the edit

#### Scenario: User moves Due without changing the recurrence rule
- **WHEN** completed count is unchanged and a valid external Due edit is unambiguous against verified baselines and recorded planner writes
- **THEN** SmartPlanner SHALL adopt the live Due as a same-occurrence user edit and replace any prior preferred-date provenance
- **AND** a timed user placement SHALL retain existing manual-move protection

#### Scenario: User edits Deadline
- **WHEN** an unambiguous external edit changes the live current Deadline
- **THEN** SmartPlanner SHALL adopt that Deadline in owned provenance without replacing it during the current occurrence
- **AND** SHALL preserve the original date preference when Due did not change

#### Scenario: User changes hard classification
- **WHEN** labels or effective Deadline mode differ from the approved source
- **THEN** SmartPlanner SHALL invalidate that plan and use the independent live Deadline policy on replanning
- **AND** SHALL NOT treat classification alone as recurrence corruption

#### Scenario: User removes recurrence
- **WHEN** an onboarded task is no longer recurring
- **THEN** SmartPlanner SHALL retain the existing explicit transition out of recurring management rather than adopt it as an ordinary rule edit

#### Scenario: An unmatched Due follows an unknown planner write
- **WHEN** an overlapping planner operation has an unresolved outcome or native fields disagree with its saved intended tuple
- **THEN** SmartPlanner SHALL reconcile that operation under the existing bounded guarded-write contract before dependent mutation
- **AND** SHALL NOT accept the mismatch as external intent merely because it differs from the prior baseline

#### Scenario: Native completion and rule editing cannot be ordered
- **WHEN** completed count advances while the native rule also changes and available evidence cannot safely establish their order
- **THEN** SmartPlanner SHALL preserve live values and withhold dependent mutations for review
- **AND** count advancement alone SHALL NOT authorize adopting the competing edit or replaying stale provenance onto the successor

## ADDED Requirements

### Requirement: Native edit adoption preserves onboarding and successor authority
Adoption SHALL NOT enable management, bypass legacy cutoff/request gates, infer recurrence offsets, or create a nonrecurring Deadline. An unambiguous external Due edit to an observed legacy candidate SHALL refresh its pending user-source date and saved tuple; a planner echo SHALL NOT. Existing Deadline SHALL be preserved during onboarding. After verified native completion of an already managed series, the successor Deadline SHALL use fresh native Due's local date, regardless of the previous occurrence's original or edited Deadline.

#### Scenario: Monthly current Deadline differs from its native rule
- **WHEN** a monthly-on-the-5th series has January Deadline edited to January 10 and adopted, then native completion produces February 5 Due
- **THEN** managed successor Deadline SHALL become February 5, not February 10

#### Scenario: Native monthly rule changes to the 10th
- **WHEN** a valid monthly-on-the-10th edit is adopted without changing the current Deadline and native completion subsequently produces Due on the 10th
- **THEN** managed successor Deadline SHALL use that fresh Due date without interpreting the expression or computing an offset

#### Scenario: Legacy candidate has no onboarding request
- **WHEN** a legacy candidate's external Due edit is adopted without an authorized onboarding request
- **THEN** its pending source SHALL refresh but management SHALL remain disabled and no Deadline SHALL be created

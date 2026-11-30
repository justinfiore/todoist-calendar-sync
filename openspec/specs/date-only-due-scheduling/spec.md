# date-only-due-scheduling Specification

## Purpose

Schedule finite work from date-only Todoist Due preferences without confusing a preferred day with reserved all-day capacity or an independent completion Deadline.

## Requirements

### Requirement: Date-only Due is a flexible civil-date preference
SmartPlanner SHALL interpret date-only Due in the configured planner timezone as a preferred work-start date, not a reserved interval, midnight appointment, not-before boundary, or Deadline. Otherwise equivalent feasible placements SHALL prefer that date, then smaller civil-day displacement, then earlier placement. Existing Deadline urgency, protected capacity, manual/frozen placements, and feasibility SHALL take precedence.

#### Scenario: Preferred day has capacity
- **WHEN** a date-only task has otherwise equivalent feasible placements on its preferred day and another day
- **THEN** the planner SHALL select the preferred day and reserve only its finite resolved duration

#### Scenario: Another day is necessary
- **WHEN** the preferred day cannot accommodate a non-manual task but a different day can under the independent Deadline and other feasibility rules
- **THEN** the task SHALL remain schedulable on that different day, whether earlier or later than Due
- **AND** the proposal SHALL explain the deviation without calling it a missed Deadline solely because Due passed

#### Scenario: Equal displacement
- **WHEN** otherwise equivalent placements one day before and one day after the preferred date are feasible
- **THEN** the earlier placement SHALL win deterministically

#### Scenario: Preferred day is outside the horizon
- **WHEN** a non-manual task's date-only Due is past or beyond the planning horizon
- **THEN** feasible in-horizon placements SHALL remain candidates without scheduling in the past or extending the horizon implicitly

### Requirement: Work duration has one precedence contract
The planner SHALL use positive native Todoist duration first, then a recognized legacy duration label, then 30 minutes when neither supplies duration. It SHALL report the selected duration and source. Date-only status SHALL NOT change resolution or write an estimated duration into Todoist. Recognition SHALL use the shared duration contract, not a separate date-only parser.

#### Scenario: Conflicting duration sources
- **WHEN** a date-only task has native duration of 45 minutes and a recognized one-hour label
- **THEN** its proposed work SHALL last 45 minutes and identify native duration as the source

#### Scenario: Legacy hours and fallback
- **WHEN** tasks without native duration have recognized `t2`, recognized `t1`, or no recognized duration label respectively
- **THEN** their proposed work SHALL last 120, 60, and 30 minutes respectively
- **AND** unknown labels SHALL NOT be guessed into duration values

### Requirement: Manual date-only tasks do not imply reserved time
An otherwise eligible manual date-only task SHALL be eligible for finite placement wholly within its specified local date under normal planning authority. If no feasible interval fits, it SHALL remain unscheduled/nonblocking with an explanation. Its manual label SHALL remain unchanged and its resulting timed placement SHALL be protected. Other excluded tasks SHALL remain unscheduled/nonblocking; manual timed placements SHALL retain existing protection.

#### Scenario: Manual task has no clock time
- **WHEN** an included task has date-only Due and the manual label
- **THEN** sync SHALL represent its date without busy capacity and planning SHALL be allowed to choose a finite available interval wholly within that date
- **AND** application SHALL use normal planning authority, preserve the manual label, and protect the resulting timed placement

#### Scenario: Manual date has no feasible interval
- **WHEN** no remaining interval within a manual task's specified local date fits its duration and applicable constraints, including when the date is past
- **THEN** the planner SHALL leave it unscheduled with an explanation, without moving it to another date, assigning time in the past, or blocking the whole day

#### Scenario: Another rule excludes a manual date-only task
- **WHEN** a manual date-only task fails ordinary inclusion, routing, or other non-manual eligibility rules
- **THEN** the within-date exception SHALL NOT make it planning-eligible

#### Scenario: Manual task already has a time
- **WHEN** a manual task has a timed Due and a 60-minute duration
- **THEN** its current 60-minute placement SHALL remain protected rather than becoming a nonblocking date marker

### Requirement: Deadline authority remains independent
Date-only interpretation and schedule conversion SHALL NOT create, clear, move, or replace native Deadline, nor substitute Due for absent Deadline. Hard/soft classification SHALL use the independent configured Deadline policy. Separately enabled, eligible lifecycle initialization/advancement SHALL retain its own authorization and verification, not gain authority from this feature.

#### Scenario: Hard Deadline precedes preferred day
- **WHEN** Due prefers Friday but the effective hard Deadline ends Thursday
- **THEN** the planner SHALL finish by Thursday if feasible or report hard-deadline risk, without changing either native date during preview

#### Scenario: Soft Deadline permits lateness
- **WHEN** the only feasible work interval ends after an effective soft Deadline
- **THEN** late placement SHALL remain eligible under the existing urgency/risk policy and native Deadline SHALL remain unchanged by scheduling

#### Scenario: No Deadline exists
- **WHEN** a nonrecurring date-only task without Deadline is planned or applied
- **THEN** it SHALL remain without Deadline, including where a mode label matches

### Requirement: Date-form conversion uses normal planning authority
Date-only-to-timed conversion SHALL use existing planning-mode authority without an extra conversion-specific confirmation. Approval-required modes SHALL require the normal matching plan approval; automatic modes SHALL retain their existing safety gates. Intent SHALL bind live task, occurrence, duration, Deadline policy, routing, projection revision, and source preference. Preview SHALL remain read-only and sync-only SHALL NOT choose work times.

#### Scenario: Authorized finite work session
- **WHEN** normal planning-mode authority permits an unchanged date-only task's selected 10:00–10:45 interval
- **THEN** apply SHALL verify timed Due at 10:00 and replace its date marker with exactly one current timed projection
- **AND** native duration, Deadline, priority, labels, content, and completion SHALL remain unchanged by the Due conversion

#### Scenario: Automatic mode permits safe scheduling
- **WHEN** a date-only task satisfies the existing automatic mode's scheduling and safety gates
- **THEN** its first timed placement SHALL NOT require an additional owner confirmation solely because Due was date-only

#### Scenario: Approval-required mode or preview
- **WHEN** the selected mode requires plan approval or is preview-only
- **THEN** date-only handling SHALL NOT bypass that approval or authorize remote writes from preview

#### Scenario: Bound intent becomes stale
- **WHEN** native duration, Due, Deadline, recurrence, occurrence, manual status, projection, or relevant policy changes after planning or authorization
- **THEN** apply SHALL withhold dependent writes and require reconciliation and fresh planning under the selected mode's authority

### Requirement: Preference provenance survives scheduling and recurrence advancement
The original preferred civil date SHALL remain distinct from planner-authored timed Due and Deadline for the current occurrence, survive restart/recovery, and remain bound to planning intent. A verified external Due edit SHALL replace that preference after automatic reconciliation when unambiguous. Only native Todoist completion SHALL advance recurrence; the next occurrence SHALL use fresh provider Due, not inherit the previous occurrence's preference.

#### Scenario: Same occurrence is replanned
- **WHEN** Monday was the original preferred date and authorized work is placed Tuesday, followed by another planning run
- **THEN** the current occurrence's preference SHALL remain Monday, not become Tuesday merely because the planner wrote Tuesday Due

#### Scenario: Native recurring task is scheduled
- **WHEN** a complete recurring date-only Due tuple is converted to timed work
- **THEN** the guarded update SHALL preserve its opaque expression, recurring flag, language, timezone semantics, and completed count
- **AND** SHALL use the existing bounded verification/repair contract, never a datetime-only recurring POST or complete/reopen simulation

#### Scenario: Native completion produces another date-only occurrence
- **WHEN** authoritative native evidence advances completed count and the successor has date-only Due
- **THEN** sync SHALL retain only the prior verified work interval as historical coverage and represent the successor as a nonblocking date marker
- **AND** planning SHALL use the successor's fresh date preference and duration without inventing missed occurrences or native calendar recurrence rules

#### Scenario: Completion occurs without an applied work interval
- **WHEN** a date-only task completes natively while represented only by an unscheduled date marker
- **THEN** any retained historical marker SHALL remain nonblocking and SHALL NOT claim an invented timed work interval or whole-day work commitment

#### Scenario: Native successor is timed or lifecycle evidence is uncertain
- **WHEN** the provider returns a timed successor or cannot establish the expected current occurrence
- **THEN** sync SHALL respectively preserve the fresh timed schedule or withhold dependent writes for reconciliation rather than force date-only semantics

### Requirement: Managed successor Deadline follows native advancement without offsets
For an enabled Deadline-managed recurrence, verified native completion SHALL set the successor's Deadline from fresh native Due's local date. A current-occurrence Deadline edit SHALL NOT alter the native recurrence or create an offset rule. Scheduling SHALL preserve the current Deadline; lifecycle advancement SHALL remain separate. Unonboarded scheduling-only series SHALL NOT acquire managed Deadline authority from this feature.

#### Scenario: Current Deadline is changed but recurrence is not
- **WHEN** monthly-on-the-5th has its January Deadline externally changed to January 10 and the edit is unambiguously adopted, then native completion advances Due to February 5
- **THEN** the managed successor's Deadline SHALL become February 5, not February 10
- **AND** the recurrence SHALL remain monthly-on-the-5th

#### Scenario: Native recurrence changes to the 10th
- **WHEN** an unambiguous native rule edit to monthly-on-the-10th is adopted and native completion produces a successor Due on the 10th
- **THEN** the managed successor's Deadline SHALL use that fresh Due date without a SmartPlanner-computed recurrence or offset

### Requirement: Unambiguous native edits are adopted without another confirmation
Enabled managed lifecycle SHALL automatically adopt valid unambiguous external Todoist recurrence, Due and current-Deadline edits after reconciliation against verified baselines and recorded planner operations. UI and external API edits SHALL have the same authority. Adoption SHALL update only owned provenance, preserve native fields and human text, invalidate stale plans, and require no second confirmation or user metadata edits.

#### Scenario: User changes native recurrence in Todoist
- **WHEN** a managed task's current native recurrence changes from monthly-on-the-5th to monthly-on-the-10th with valid live tuple, intact authority and no unresolved or competing operation
- **THEN** SmartPlanner SHALL automatically adopt the new tuple, update its verified provenance and invalidate stale plans without rewriting the native rule or completing the task
- **AND** its current Deadline SHALL remain unchanged unless the external edit also changed that field

#### Scenario: User changes Due and Deadline together through an API
- **WHEN** valid external Due and current-Deadline edits are unambiguous against verified baselines and operation records
- **THEN** SmartPlanner SHALL adopt both live values without another confirmation, preserve native duration and completed count, and use normal scheduling authority for subsequent work placement

#### Scenario: Deadline edit does not reset the date preference
- **WHEN** an unambiguous external edit changes only the current Deadline
- **THEN** SmartPlanner SHALL adopt that Deadline without changing recurrence, Due, or the current occurrence's preferred date

#### Scenario: New or legacy task is edited before onboarding
- **WHEN** the user changes native recurrence or Due before initial classification or while a legacy task awaits explicitly authorized onboarding
- **THEN** initial classification or automatic reconciliation SHALL accept the valid live rule without manual metadata edits
- **AND** an unambiguous external Due edit SHALL refresh the pending user-source date, but a planner-write echo SHALL NOT replace that original source
- **AND** adoption alone SHALL NOT bypass the cutoff, onboarding request, or existing Deadline-preservation rules

#### Scenario: Preview or lifecycle adoption is disabled
- **WHEN** an operation is preview-only or native-edit adoption lacks enabled lifecycle mutation authority
- **THEN** it SHALL report the observed change without writing task provenance or enabling lifecycle management

### Requirement: Planner echoes and ambiguous changes do not become external edit authority
Automatic adoption SHALL require evidence distinguishing a valid external edit from recorded planner intent and unresolved writes; an unmatched value alone SHALL NOT prove user authorship. Planner echoes SHALL reconcile existing operations, not reset preferences. Unknown outcomes, competing edits, damaged tuples, or missing/conflicting authority SHALL suspend affected mutations for review without blind retries or metadata repair by the user.

#### Scenario: Verified planner Due update returns through Sync
- **WHEN** live Due matches a verified recorded planner update
- **THEN** SmartPlanner SHALL recognize the echo without replacing the original preferred date, creating another Deadline, or adopting a different recurrence

#### Scenario: Rule damage follows an ambiguous planner write
- **WHEN** a timed schedule update has unknown outcome and the reread recurrence differs from its saved intended tuple
- **THEN** SmartPlanner SHALL reconcile the operation under its bounded guarded-write contract rather than accept the mismatch as a new external rule merely because it differs from baseline

#### Scenario: External edit arrives during pending work or unsafe recovery
- **WHEN** native fields change while an overlapping write remains unresolved, or trustworthy task/projection authority cannot be established
- **THEN** affected dependent mutations SHALL stop for reconciliation/review while preserving live edits and evidence
- **AND** the user SHALL NOT be instructed to edit/delete the metadata suffix or toggle management labels as a substitute for safe reconciliation

#### Scenario: Adoption is interrupted or native completion races it
- **WHEN** provenance adoption has unknown outcome, task state changes before verification, or completion and a rule edit cannot be safely ordered from available evidence
- **THEN** SmartPlanner SHALL reread and reconcile task, occurrence and recorded intent before continuing, without replaying a stale adoption onto the successor

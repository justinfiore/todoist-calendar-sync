# planner-schedule-sync Specification

## Purpose

Maintain the user's current task schedule across Todoist and owned calendar events independently of generating or applying a new optimized plan, including editable focus groups.

## Requirements

### Requirement: Shared native-first duration resolution
SmartPlanner capacity, planning, routed schedule sync, apply validation and migration
reconstruction SHALL resolve positive native Todoist duration before explicit configured
label mappings, built-in legacy labels, and the configured default, in that order.
Label lookup SHALL be case-insensitive; the first matching task label within a tier
SHALL win. Explicit mappings SHALL remain minute values and override implicit legacy
estimates. Built-in `t1` through `t10` SHALL mean hours, `t11` through `t99` SHALL mean
minutes, and `t0` SHALL mean the configured default. Other labels SHALL have no implicit
duration. This intentionally supports two-digit values excluded by the legacy
renderer’s length check; the legacy renderer SHALL remain unchanged. All-day routed
projections SHALL retain their existing local-day span. Migration approval scope SHALL
bind these resolution semantics so an older inventory cannot authorize changed reconstruction.

#### Scenario: Legacy labels need no explicit mappings
- **WHEN** tasks have `t1`, `t2`, or `t3` and no native duration or matching configured mapping
- **THEN** their effective durations SHALL be 60, 120, and 180 minutes respectively, even if duration mappings are absent or empty

#### Scenario: Native and configured durations override implicit estimates
- **WHEN** a task has `t2`, an explicit `t2: 90` mapping and a native duration of 45 minutes
- **THEN** its effective duration SHALL be 45 minutes
- **AND** without native duration it SHALL be 90 minutes

### Requirement: Sync and planning have separate authority
SmartPlanner SHALL provide one-shot and independently scheduled sync-only operation. Explicit sync enablement SHALL authorize mirroring current schedules and manual edits, not choosing new work times. Plan generation SHALL not apply a plan. Preview-only operation with sync/lifecycle mutations disabled SHALL perform zero remote writes.

#### Scenario: Sync runs without planning
- **WHEN** sync-only runs on eligible dated tasks
- **THEN** it SHALL create/reconcile projections at their current Due with resolved duration and SHALL NOT invoke scheduling, grouping optimization, Deadline initialization, or optimizer-selected Due changes

#### Scenario: Preview daemon has no write capabilities enabled
- **WHEN** planner mode is preview and independent sync, writeback, and lifecycle mutation features are disabled
- **THEN** scheduled cycles SHALL perform no Todoist or calendar mutations

#### Scenario: User explicitly enables sync alongside proposal-only planning
- **WHEN** sync is enabled but plan application is not authorized
- **THEN** status SHALL distinguish enabled sync writes from unapplied proposals, and only manual mirroring/current-schedule projection SHALL occur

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

### Requirement: Dragging a focus group shifts every member
For an owned focus group with verified ordered member intervals, a calendar drag SHALL shift every member Due by the event start-time delta and preserve member durations and order. A moved and resized event SHALL use the new start and the proportional resize rule together.

#### Scenario: Two-member group is dragged
- **WHEN** a group containing a 30-minute task at 09:00 and a 60-minute task at 09:30 is moved to 13:00 without changing its span
- **THEN** their verified Dues SHALL become 13:00 and 13:30, and durations SHALL remain 30 and 60 minutes

### Requirement: Focus resizing proportionally distributes positive whole minutes
Resizing a focus group SHALL distribute the new whole-minute span proportionally to the last verified member durations, preserve order, and make intervals consecutive from the new start. Each member SHALL receive at least one minute and the sum SHALL exactly equal the event span. Rounding SHALL be deterministic, with equal remainders resolved in stored member order.

#### Scenario: Asymmetric proportional resize
- **WHEN** a group with 30-minute and 60-minute members is shortened to 60 minutes
- **THEN** the native task durations SHALL become 20 and 40 minutes and the second Due SHALL become 20 minutes after the new group start

#### Scenario: Rounding tie
- **WHEN** two 10-minute members are resized to a 21-minute group
- **THEN** the first member SHALL receive 11 minutes and the second 10 minutes

#### Scenario: Minimum allocation constrains proportions
- **WHEN** members of 1, 1, and 98 minutes are resized to a 3-minute group
- **THEN** each SHALL receive one minute rather than a zero or negative duration

#### Scenario: Invalid target size
- **WHEN** a three-member group is resized to two minutes or to a span not expressible as whole minutes
- **THEN** no Todoist mutation SHALL begin and a visible conflict SHALL identify the unsupported span

### Requirement: Editing a task splits it out of a focus group
A user Due or native-duration edit to a group member SHALL remove it from that group and create its individual event at the edited schedule and resolved destination. Unaffected members SHALL keep their Dues and durations. Remaining consecutive members SHALL retain grouped representation; disjoint runs SHALL become separate projections rather than implying work in the removed member's gap.

#### Scenario: Middle member moves
- **WHEN** the middle task in a three-member focus block moves in Todoist
- **THEN** it SHALL gain an individual event, the old group SHALL no longer claim it, and the first/last tasks SHALL keep their original intervals as individual remaining runs

#### Scenario: Two members remain consecutive
- **WHEN** the last task of a three-member group changes duration in Todoist
- **THEN** the first two SHALL remain grouped unchanged and the edited task SHALL have an individual event with its new duration

#### Scenario: Group becomes empty or single-member
- **WHEN** splitting leaves zero or one member
- **THEN** sync SHALL respectively remove the verified owned empty event or retain a single-task representation, without duplicate task projections

### Requirement: Verified member departures preserve history and remaining schedules
Independent sync SHALL reconcile verified native completion/recurrence advancement, task deletion, Due removal, and projection inclusion/routing loss as member departures without waiting for planning. It SHALL remove only the departing occurrence from active membership, preserve unaffected task Dues/durations, and project maximal consecutive remaining runs at their existing intervals. Each verified completed member SHALL retain an independently addressable historical single-occurrence event covering only its last verified interval, never the entire former group. Deletion, Due removal, or eligibility loss alone SHALL NOT fabricate completed history; prior historical occurrences SHALL remain untouched. No resulting event SHALL mix historical and active members.

Departures SHALL require authoritative task/lifecycle evidence and matching persisted occurrence/membership baselines; an absent task in a partial response or an unexplained completed-count change SHALL NOT prove completion/deletion. A verified advanced occurrence that remains included, routable and dated SHALL receive an individual current projection from fresh Todoist Due/resolved duration without planning or lifecycle mutation. Ineligible or undated successors SHALL be reported without invented schedules.

#### Scenario: Recurring member advances while another remains open
- **WHEN** a verified native completion advances A:0 to A:1 in a group containing A:0 at 09:00 for 30 minutes and B at 09:30 for 60 minutes
- **THEN** sync SHALL retain A:0 as history only at 09:00–09:30, project B alone at 09:30–10:30 unchanged, and project eligible dated A:1 individually at its fresh Todoist schedule without a planning run
- **AND** the former mixed group SHALL be retired, with no duplicate active coverage or writeback from A:0 to A:1

#### Scenario: Non-recurring member completes or is deleted
- **WHEN** authoritative evidence verifies completion or deletion of a member of a focus group
- **THEN** sync SHALL detach that member and preserve the remaining runs and task schedules; completion SHALL retain only that member's verified historical interval, while deletion alone SHALL not create completed history

#### Scenario: Middle member loses Due or projection eligibility
- **WHEN** the middle member of a three-task group loses Due, inclusion, or a resolved managed route through a verified change
- **THEN** sync SHALL retire its active coverage, represent the first and last members separately at their unchanged intervals, preserve prior history and the Todoist task, and report the departure reason

#### Scenario: Departure replacement is interrupted
- **WHEN** historical/residual/successor replacements have been partly created and old-group retirement fails or has an unknown outcome
- **THEN** the durable operation SHALL identify exact source and target resources, expose pending status, withhold overlapping edits/planning, and reconcile before retry; successful completion SHALL leave exactly one active representation per remaining/current occurrence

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
- **THEN** a new proposal MAY move it to resolve a conflict or meet a deadline; application SHALL remain subject to the configured approval window and operating-mode policy

#### Scenario: Hand-move protection is disabled
- **WHEN** `keep_manual_moves` is false and an optimizer-eligible detected hand-moved placement is neither explicitly frozen nor inside the configured freeze window
- **THEN** a new proposal MAY reschedule it, subject to the approval policy, without being required to move it

#### Scenario: Freezing is independent of hand-move protection
- **WHEN** `keep_manual_moves` is false and a placement is explicitly frozen or starts inside the configured freeze window
- **THEN** the placement SHALL remain protected from rescheduling

#### Scenario: Current start determines move approval
- **WHEN** an ordinary placement starts three days from planning time with the default 48-hour freeze and seven-day approval windows
- **THEN** a move MAY be proposed but SHALL NOT be applied without explicit approval, including under `apply-safe`, regardless of its proposed start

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
For an optimizer-eligible hand-moved placement outside the freeze window and not explicitly frozen, with `keep_manual_moves` false, the scheduler SHALL retain its current feasible interval against a competitor with the same Todoist priority, effective deadline date, and hard/soft classification; two absent deadlines SHALL also match. Capacity-pressure differences, stable task IDs, and incidental placement bonuses SHALL NOT defeat this exact tie. At equal priority, a sooner deadline with no weaker classification, or a harder deadline with no later date, SHALL outrank the incumbent. Other importance trade-offs SHALL use the existing priority-weight plus deadline-urgency scoring components and deadline policy, excluding incidental placement bonuses and movement costs; equal importance scores SHALL favor the incumbent. The incumbent SHALL remain movable, not a hard blocker. Feasibility and preservation of otherwise feasible completion of all hard commitments SHALL take precedence; when equally ranked hard tasks cannot both fit, the incumbent SHALL win and the other SHALL be reported at risk. This preference SHALL apply only to retaining the current interval, not to arbitrary alternative intervals. Application SHALL remain subject to its independent approval and operating-mode policy.

#### Scenario: Equal-ranked newcomer cannot evict a feasible incumbent
- **WHEN** a hand-moved incumbent and an earlier-sorting newcomer compete for the incumbent's feasible current interval, their Todoist priority, effective deadline date, and hard/soft classification match, `keep_manual_moves` is false with neither placement frozen, and moving the incumbent is not needed to preserve otherwise feasible completion of all hard commitments
- **THEN** the incumbent SHALL retain that interval and the newcomer SHALL use another feasible interval or remain unscheduled if none exists
- **AND** task ordering or incidental batching or context bonuses SHALL NOT reverse that result

#### Scenario: An earlier deadline wins at equal priority and classification
- **WHEN** an equal-priority competitor with the same hard/soft classification needs an unprotected hand-moved incumbent's interval and has an earlier effective deadline
- **THEN** the competitor SHALL outrank the incumbent for that interval and the planner MAY propose moving the incumbent

#### Scenario: A harder deadline wins at equal priority and date
- **WHEN** an equal-priority competitor needs an unprotected hand-moved incumbent's interval, both have the same effective deadline date, and the competitor's deadline is hard while the incumbent's is soft
- **THEN** the competitor SHALL outrank the incumbent for that interval and the planner MAY propose moving the incumbent

#### Scenario: Mixed importance comparisons use existing scoring
- **WHEN** competing work has higher Todoist priority but a later deadline, or an earlier soft deadline competes with a later hard deadline
- **THEN** the existing priority-weight plus deadline-urgency score SHALL determine which task outranks the other, with an equal importance score favoring the incumbent rather than an incidental placement bonus or task ID

#### Scenario: Squatters' rights cannot preserve a conflict
- **WHEN** a hand-moved incumbent's current interval conflicts with a hard blocker or another current placement
- **THEN** the scheduler SHALL resolve the conflict rather than retaining overlapping placements on the strength of squatters' rights

### Requirement: Group writes are resumable and never pretend to be atomic
Sync SHALL durably record verified baselines, intended postconditions and per-member outcomes before group/split/departure/relocation mutations. Departure operations SHALL bind lifecycle evidence, historical/residual/successor identities and exact source/target resources, verify replacements before conditional source retirement, and commit membership only after all postconditions reconcile. Only those journal-bound resources SHALL be allowed as temporary duplicate coverage; availability SHALL count their logical placements once. Any failed or ambiguous outcome SHALL suspend dependent changes and overlapping planning until live reconciliation proves a safe continuation. Restart/echo processing SHALL not apply a drag or resize twice.

#### Scenario: Second member update times out
- **WHEN** the first member succeeds and the second update has an unknown outcome
- **THEN** status SHALL show partial/unknown state, later writes for that operation SHALL stop, and recovery SHALL reread live tasks and event before continuation

#### Scenario: Missing group metadata
- **WHEN** an event lacks trustworthy member intervals or references an advanced/completed occurrence without verified lifecycle evidence matching its baseline
- **THEN** sync SHALL withhold group edits and report repair required rather than infer members from title or event duration

#### Scenario: Verified completion is not metadata corruption
- **WHEN** trustworthy group metadata and authoritative native completion evidence establish a normal member departure
- **THEN** sync SHALL reconcile the departure under its journal rather than require manual group repair; the stale mixed event SHALL NOT authorize calendar-driven task edits during that transition

### Requirement: Conflicts do not grant scheduling authority
Missing/equal modification timestamps, edits to both schedules since a common baseline, invalid spans, and unsafe membership SHALL produce visible conflicts without destructive resolution. Sync SHALL retain the user's conflicting remote edits and block stale-plan application until explicit resolution or a fresh reviewed plan.

#### Scenario: Both sides changed
- **WHEN** a task and its event have different schedule edits since their last verified baseline
- **THEN** sync SHALL not pick a winner merely because one provider reports a later clock and SHALL expose the conflicting values

### Requirement: Historical occurrences are not current-task writeback targets
Native Todoist completion SHALL advance current occurrence identity while retained historical events remain independently addressable. A completed member of a mixed group SHALL be preserved through the verified departure transition rather than retaining a historical event that also claims active members. Sync SHALL not interpret editing a past occurrence as a request to move the active task, and SHALL not reconstruct unobserved occurrences or emit native calendar recurrence rules.

#### Scenario: Old occurrence is dragged
- **WHEN** the user moves an owned event for a prior completed occurrence
- **THEN** the active Todoist task SHALL remain unchanged and sync SHALL report the event as historical

### Requirement: Removing a schedule is distinct from deleting a task
Removing Todoist Due SHALL retire only its verified owned active coverage, using the member-departure transition for shared projections rather than deleting unaffected members' representation. A manual calendar deletion SHALL be recorded as cancellation/conflict, not task completion or an immediate event-recreation request. Task completion/deletion SHALL stop active-task writeback; known historical occurrences SHALL remain preserved and uncertain future orphan events SHALL require reconciliation.

#### Scenario: User removes Due in Todoist
- **WHEN** an active projected task loses Due
- **THEN** sync SHALL retire its owned current projection without deleting the task or prior historical events

#### Scenario: User deletes a calendar event
- **WHEN** an owned active event is manually deleted
- **THEN** sync SHALL leave Todoist completion and Due unchanged, report cancellation/conflict, and SHALL NOT immediately recreate the event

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

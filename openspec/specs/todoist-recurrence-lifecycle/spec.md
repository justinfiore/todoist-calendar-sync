# todoist-recurrence-lifecycle Specification

## Purpose

Defines a portable, fail-closed lifecycle for scheduling each occurrence of a native recurring Todoist task without losing its recurrence, deadline semantics, task linkage, or calendar history.

## Requirements

### Requirement: Recurring tasks retain their native recurrence
The system SHALL schedule a recurring Todoist task only when it has retained the complete current Due recurrence tuple, and SHALL preserve that tuple while changing only the current occurrence's Due date or datetime. The system SHALL treat the recurrence expression as opaque Todoist-owned data rather than interpreting its natural-language dialect.

#### Scenario: Current occurrence is rescheduled
- **WHEN** a scheduling-eligible recurring task has a valid Due tuple and SmartPlanner applies a selected work time
- **THEN** the task's current Due date or datetime SHALL become the selected work time
- **AND** its recurrence string, recurring flag, language, and timezone SHALL remain unchanged

#### Scenario: Recurrence data is incomplete
- **WHEN** a task reports that it is recurring but any field required to preserve its Due recurrence tuple is unavailable or malformed
- **THEN** SmartPlanner SHALL withhold all Todoist and Calendar mutations for that task
- **AND** SHALL report that recurrence preservation could not be guaranteed

#### Scenario: Rich recurrence remains Todoist-owned
- **WHEN** a task uses a recurrence expression beyond simple daily, weekly, monthly, or yearly intervals
- **THEN** SmartPlanner SHALL preserve the expression verbatim
- **AND** SHALL rely on Todoist completion semantics to calculate the next occurrence

### Requirement: First observation distinguishes user and planner Due values
The system SHALL classify a scheduling-eligible task before writing its Due. It SHALL copy a user-authored Due's local date only when Deadline is absent and new-task policy permits conversion, preserve an existing Deadline, and record planner-authored Due provenance so later polls do not manufacture a Deadline.

#### Scenario: Newly captured Due-only task is eligible for automatic conversion
- **WHEN** a scheduling-eligible task has a user-authored Due, has no Deadline or sentinel, and was created on or after the configured rollout cutoff
- **THEN** SmartPlanner SHALL copy only the Due's local calendar date to Deadline before moving Due
- **AND** SHALL add the configured seen sentinel after verified initialization

#### Scenario: Newly observed task already has Deadline
- **WHEN** a scheduling-eligible task has a Deadline but lacks the sentinel
- **THEN** SmartPlanner SHALL preserve that Deadline unchanged
- **AND** SHALL record classification and add the seen sentinel without copying Due

#### Scenario: Newly observed task has no Due
- **WHEN** a scheduling-eligible task has no Due at classification time
- **THEN** SmartPlanner SHALL copy nothing to Deadline
- **AND** SHALL record any later SmartPlanner scheduling Due as planner-authored

#### Scenario: Planner-authored Due is observed on a later poll
- **WHEN** a task has no Deadline and its live Due matches the last verified planner write
- **THEN** SmartPlanner SHALL NOT copy that Due to Deadline

#### Scenario: Previously classified task receives a new user Due
- **WHEN** a task with no Deadline receives a user-authored Due after its initial classification and is not a pending legacy candidate
- **THEN** SmartPlanner SHALL copy the new Due's local date to Deadline before moving Due
- **AND** SHALL update the verified lifecycle marker without repeating first-observation migration

### Requirement: Legacy Deadline conversion is incremental and label-driven
The system SHALL continue normal recurrence-safe SmartPlanning for legacy tasks while withholding automatic Due-to-Deadline conversion. It SHALL log eligible Due-only candidates and SHALL convert a candidate only when it has the configured `smartplanner-onboard` label and lacks the seen sentinel.

#### Scenario: Legacy Due-only task is discovered
- **WHEN** a pre-cutoff scheduling-eligible task has a user-authored Due, no Deadline, and no seen sentinel
- **THEN** SmartPlanner SHALL continue recurrence-safe planning without creating Deadline
- **AND** SHALL log its task name, task ID, and `https://app.todoist.com/app/task/<task-id>` deep link
- **AND** SHALL preserve the original Due date as the pending conversion source even if SmartPlanner later moves Due

#### Scenario: Owner labels a legacy candidate for onboarding
- **WHEN** a logged candidate has `smartplanner-onboard` and does not have the seen sentinel
- **THEN** SmartPlanner SHALL copy the pending original Due date to Deadline
- **AND** SHALL add the seen sentinel and remove `smartplanner-onboard` after verifying initialization

#### Scenario: Legacy task is not selected for onboarding
- **WHEN** a legacy candidate lacks `smartplanner-onboard`
- **THEN** SmartPlanner SHALL leave Deadline absent while continuing ordinary recurrence-safe SmartPlanning

#### Scenario: Legacy onboarding is incomplete or ambiguous
- **WHEN** any conversion write has an ambiguous outcome or the resulting Deadline, metadata, and sentinel cannot all be verified
- **THEN** SmartPlanner SHALL NOT remove `smartplanner-onboard`
- **AND** SHALL reconcile live task state before another conversion attempt

### Requirement: Deadline date and hard label have separate semantics
Authorized lifecycle initialization SHALL copy only Due's local date into Deadline, independently of effective hard/soft mode. Classification SHALL follow the independent task-deadline-policy contract: configurable `default_deadline_mode` defaults to hard, configured labels override it, and hard wins conflicts. Due time SHALL remain a scheduling preference; urgency windows SHALL use the independent policy rather than an implicit label or recurrence default.

#### Scenario: Due time is copied for either label state
- **WHEN** SmartPlanner initializes Deadline from a Due datetime
- **THEN** it SHALL copy only the Due's local calendar date
- **AND** SHALL NOT preserve the Due time as an exact cutoff

#### Scenario: Ordinary Deadline influences scheduling softly
- **WHEN** a task's effective Deadline mode is soft under the configured default and label overrides
- **THEN** SmartPlanner SHALL prefer completion by Deadline
- **AND** MAY place it after Deadline when required by stronger constraints

#### Scenario: Hard Deadline is outside the soon window
- **WHEN** a task's effective Deadline mode is hard and its Deadline lies outside the configured hard urgency window
- **THEN** hard treatment SHALL NOT grant a permanent urgency boost
- **AND** the task SHALL remain constrained to finish by the end of its Deadline date

#### Scenario: Hard Deadline enters the soon window
- **WHEN** a task's effective Deadline mode is hard and its Deadline is within the configured hard urgency window
- **THEN** scheduling urgency SHALL increase as Deadline approaches
- **AND** SHALL be capable of outranking a non-hard task with a higher Todoist priority

#### Scenario: Hard Deadline cannot be met
- **WHEN** available capacity cannot finish an effective hard task by the end of its Deadline date
- **THEN** SmartPlanner SHALL report an explicit hard-deadline risk rather than silently scheduling it late

### Requirement: Native completion advances the lifecycle
The system SHALL let Todoist complete recurring occurrences natively and SHALL detect advancement from the active task's increasing `completed_count`. It SHALL NOT complete and reopen a task to simulate recurrence.

#### Scenario: Todoist advances a recurring occurrence
- **WHEN** an active Deadline-managed task reappears with a greater `completed_count` and Todoist has advanced its Due
- **THEN** SmartPlanner SHALL recognize a new occurrence
- **AND** SHALL replace the stale Todoist Deadline from the newly advanced Due before scheduling that occurrence

#### Scenario: Todoist advances a legacy scheduling-only recurrence
- **WHEN** an unconverted legacy recurring task advances to its next occurrence
- **THEN** SmartPlanner SHALL preserve recurrence and schedule the new occurrence
- **AND** SHALL NOT create or advance Deadline unless the task is subsequently selected for onboarding

#### Scenario: More than one completion occurred between polls
- **WHEN** `completed_count` advances by more than one
- **THEN** SmartPlanner SHALL preserve the historical identity of every already known occurrence
- **AND** SHALL initialize and schedule only Todoist's currently active occurrence
- **AND** SHALL report that intermediate occurrences were not observed

#### Scenario: Completed feeds contain no recurring occurrence row
- **WHEN** Todoist's completed-task or activity feeds do not expose the recurring completion
- **THEN** incremental active-item Sync and `completed_count` SHALL remain sufficient to advance the lifecycle

### Requirement: Changed tasks are detected by crash-safe incremental Sync
The system SHALL poll a dedicated Todoist `items` Sync cursor every five minutes and SHALL durably preserve every returned item delta across cursor advancement. The cursor and pending deltas SHALL be replaceable operational state and SHALL NOT override Todoist lifecycle authority.

#### Scenario: Initial bootstrap has no cursor
- **WHEN** SmartPlanner has no valid dedicated items cursor
- **THEN** it SHALL request a full `items` Sync with `sync_token=*`
- **AND** SHALL stage the returned active items and replacement cursor before processing them

#### Scenario: Incremental poll has no changes
- **WHEN** a five-minute poll returns an empty incremental `items` response
- **THEN** SmartPlanner SHALL checkpoint the replacement cursor
- **AND** SHALL NOT fetch all active tasks or trigger lifecycle writes

#### Scenario: Native recurring completion is returned incrementally
- **WHEN** an incremental item delta contains an active recurring task with an increased `completed_count` and Todoist-advanced Due
- **THEN** SmartPlanner SHALL classify it as the next occurrence
- **AND** SHALL process it under the native-completion lifecycle requirements

#### Scenario: Process stops before checkpoint
- **WHEN** SmartPlanner receives a response but stops before atomically staging its delta and replacement cursor
- **THEN** the prior cursor SHALL remain current
- **AND** replay of the response SHALL be idempotent

#### Scenario: Process stops after checkpoint
- **WHEN** SmartPlanner stops after staging a response but before all pending items are processed
- **THEN** it SHALL resume the durable pending-delta inbox before relying on later cursor results

#### Scenario: Cursor state is unusable
- **WHEN** the dedicated cursor or inbox is missing or corrupt, or Todoist rejects the cursor as unusable
- **THEN** SmartPlanner SHALL rebuild from a full `items` Sync and reconcile against on-task markers and managed Calendar metadata
- **AND** SHALL NOT infer recurrence or occurrence authority from the lost local checkpoint

#### Scenario: Sync failure is transient
- **WHEN** an incremental request fails without proving the cursor unusable
- **THEN** SmartPlanner SHALL retain the current cursor and pending inbox, back off, and retry later
- **AND** SHALL report that the normal zero-to-five-minute detection latency has been exceeded

#### Scenario: Sync cursors are isolated
- **WHEN** another application path consumes Todoist Sync resources
- **THEN** SmartPlanner SHALL NOT share its items cursor with the legacy calendar-sync or metadata cursor

### Requirement: Lifecycle authority is portable on the Todoist task
The system SHALL store the versioned lifecycle state needed to interpret and recover the current occurrence in a reserved suffix of the Todoist task description. Local plans, mappings, and receipts SHALL be reconciliation evidence and SHALL NOT override a conflicting on-task lifecycle marker.

#### Scenario: Marker is appended to a human description
- **WHEN** SmartPlanner writes lifecycle metadata to a task with a human-authored description and no marker
- **THEN** it SHALL preserve the existing description prefix exactly
- **AND** SHALL append a Markdown divider, SmartPlanner warning, and fenced canonical single-line JSON marker at the end

#### Scenario: Existing marker is updated
- **WHEN** SmartPlanner updates a valid lifecycle marker anchored at the end of the description
- **THEN** it SHALL replace only that recognized suffix
- **AND** SHALL retain exactly one marker without reformatting the human-authored prefix

#### Scenario: Concurrent human description edit wins
- **WHEN** post-write verification finds the intended old or absent marker with a newer human-authored prefix and all lifecycle preconditions remain unchanged
- **THEN** SmartPlanner SHALL merge the intended marker into the latest prefix and retry with the same command identity
- **AND** SHALL stop after at most two additional attempts

#### Scenario: Concurrent retry is unsafe
- **WHEN** verification finds a different marker generation, lifecycle drift, an unclassifiable ambiguous result, or exhausted retries
- **THEN** SmartPlanner SHALL preserve the live task and withhold further mutation for reconciliation

#### Scenario: Description marker is unsafe to merge
- **WHEN** a marker is malformed, duplicated, relocated away from the suffix, or concurrently changed
- **THEN** SmartPlanner SHALL preserve the live description and withhold lifecycle mutations for reconciliation

#### Scenario: Local planner state is lost
- **WHEN** local state is unavailable but the Todoist task retains a valid lifecycle marker and sentinel
- **THEN** SmartPlanner SHALL recover the series and current occurrence identity from Todoist
- **AND** SHALL reconcile managed Calendar events before applying further writes

#### Scenario: Lifecycle marker is deleted
- **WHEN** a previously onboarded task retains the sentinel but its lifecycle marker is missing
- **THEN** SmartPlanner SHALL stop mutating that task and its Calendar event
- **AND** SHALL require explicit repair or re-onboarding

#### Scenario: Sentinel is deleted
- **WHEN** a task retains lifecycle metadata but its sentinel label is missing
- **THEN** SmartPlanner SHALL treat the state as drift rather than as a never-seen task
- **AND** SHALL not repeat first-observation conversion

#### Scenario: Marker version is unsupported
- **WHEN** the on-task marker has an unknown schema version
- **THEN** SmartPlanner SHALL preserve it unchanged and withhold lifecycle mutations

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

### Requirement: Occurrences have stable independent Calendar identity
Each recurring occurrence SHALL have an identity stable across rescheduling and distinct from every other occurrence of the same task. Moving one occurrence SHALL update its managed event, while advancing recurrence SHALL preserve prior occurrence events and create a distinct current event.

#### Scenario: Current occurrence moves
- **WHEN** SmartPlanner changes the selected work time without a change in occurrence identity
- **THEN** it SHALL update the same managed Calendar event

#### Scenario: Next occurrence becomes active
- **WHEN** Todoist advances `completed_count`
- **THEN** SmartPlanner SHALL retain the prior occurrence's managed Calendar event as history
- **AND** SHALL use a distinct identity for the newly active occurrence and its event

#### Scenario: Calendar mapping state is missing
- **WHEN** local mappings are missing but managed Calendar events contain planner ownership and occurrence metadata
- **THEN** SmartPlanner SHALL reconcile those events by occurrence identity before creating a replacement

### Requirement: Managed Calendar events link to Todoist tasks
Every managed Google Calendar event SHALL include stable Todoist task links in its description while retaining planner ownership and occurrence metadata.

#### Scenario: Event represents one task
- **WHEN** SmartPlanner creates or updates a managed event for one Todoist task
- **THEN** its description SHALL include `https://app.todoist.com/app/task/<task-id>`

#### Scenario: Focus event represents multiple tasks
- **WHEN** a managed event contains multiple Todoist tasks
- **THEN** its description SHALL list each task name with its distinct ID-only Todoist deep link

#### Scenario: Task content changes
- **WHEN** a task title changes but its task ID does not
- **THEN** SmartPlanner SHALL retain the same ID-only deep-link target without generating or depending on a title slug

### Requirement: Apply preflights lifecycle state and reconciles ambiguous writes
The system SHALL re-read the live Todoist task before a Calendar mutation, and SHALL use stable command identity plus live verification to resolve ambiguous Todoist mutations without blind retry.

#### Scenario: Task advances after plan creation
- **WHEN** preflight finds that occurrence identity or lifecycle state differs from the approved plan
- **THEN** SmartPlanner SHALL withhold both Todoist scheduling and Calendar mutation for the stale plan

#### Scenario: Todoist write result is ambiguous
- **WHEN** transport failure prevents determining whether a Todoist lifecycle mutation committed
- **THEN** SmartPlanner SHALL record the stable command identity and re-read the task
- **AND** SHALL retry only if live state proves the mutation did not commit and the original preconditions still hold

#### Scenario: Todoist verification fails before Calendar write
- **WHEN** the expected Due, Deadline, sentinel, or lifecycle metadata cannot be verified after a Todoist mutation
- **THEN** SmartPlanner SHALL NOT create or update the Calendar event

### Requirement: Existing unopted behavior remains compatible
The recurrence lifecycle SHALL affect only explicitly eligible and onboarded tasks. Preview SHALL remain read-only, and non-recurring or unopted tasks SHALL retain their existing planning and provider behavior.

#### Scenario: Preview evaluates an eligible recurring task
- **WHEN** SmartPlanner runs in preview mode
- **THEN** it SHALL describe proposed onboarding or scheduling without changing Todoist, Calendar, or on-task metadata

#### Scenario: Task is not opted into lifecycle management
- **WHEN** a task does not satisfy recurrence-lifecycle eligibility and rollout policy
- **THEN** SmartPlanner SHALL NOT initialize or advance its Deadline or sentinel
- **AND** MAY continue existing recurrence-safe scheduling behavior with provenance metadata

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

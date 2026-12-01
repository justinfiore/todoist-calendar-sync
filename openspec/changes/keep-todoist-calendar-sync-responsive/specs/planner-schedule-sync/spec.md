# Spec Delta

## ADDED Requirements

### Requirement: Proposals do not monopolize two-way sync
With routed sync enabled, slow proposal input gathering, computation and Slack delivery SHALL NOT prevent independently scheduled sync from mirroring eligible Todoist-to-calendar and enabled calendar-to-Todoist edits. Coordination SHALL cover consistent local input capture and durable proposal transitions, not slow proposal work. Conflicting provider writes SHALL remain serialized.

#### Scenario: Proposal input gathering or computation stalls
- **WHEN** a manual, scheduled or thread-replan proposal is stalled gathering inputs or computing, and independent edits affect different owned resources on each provider
- **THEN** sync SHALL verify both forward and reverse mirrored results before the proposal stall is released
- **AND** proposal generation SHALL NOT apply optimizer-selected placements

#### Scenario: Slack proposal delivery stalls
- **WHEN** a prepared proposal is stalled in Slack delivery
- **THEN** both sync directions SHALL continue to verify eligible edits before delivery resumes
- **AND** concurrent same-run work SHALL NOT publish a competing successor or activate an obsolete conversation

#### Scenario: Scheduled proposal capacity is occupied
- **WHEN** multiple planning runs become due while scheduled proposal work is stalled
- **THEN** independent sync SHALL retain execution capacity and verify both directions' eligible edits before proposal work completes
- **AND** proposal admission and retries SHALL remain bounded and coalesced per run, without a growing duplicate backlog

#### Scenario: Recovered feedback is slow
- **WHEN** confirmed proposal recovery releases a retained feedback event that stalls in inference
- **THEN** that event SHALL NOT retain proposal writer coordination or occupy the independent sync execution path

#### Scenario: Recovery dispatch is initially full
- **WHEN** retained feedback cannot enter the bounded work lane because it is full, and capacity subsequently becomes available
- **THEN** one coalesced recovery drain SHALL retry admission on work completion and eventually execute eligible retained events without another publication or restart
- **AND** recovery SHALL preserve retained order, claim only on execution and prevent duplicate queued/executing copies, including duplicates arriving through live intake
- **AND** retryable recovery SHALL use bounded backoff rather than spin, and shutdown SHALL preserve unadmitted durable payloads

### Requirement: Proposal capture uses current verified sync state without forced catch-up
Routed proposals SHALL NOT require an additional full sync cycle before each generation. They SHALL bind a consistent captured local baseline and verified provider inputs; unresolved journal operations, uncommitted projection state or conflicting input evidence SHALL still withhold unsafe proposals. Initial capture and post-gather validation SHALL attempt daemon mutation ownership immediately, then the fail-fast application writer lease, without waiting for either owner or retaining outer writer coordination. Pre-capture proposal reservation SHALL NOT introduce a blocking daemon acquisition. Writer-busy refusal SHALL terminate the attempt retryably without spinning, sleeping or immediate reacquisition; baseline-change races MAY retry once through the same immediate admission protocol. Remote reads SHALL NOT retain writer coordination. Local storage latency is outside this writer-admission guarantee.

#### Scenario: Current baseline is sufficient
- **WHEN** no unsafe operation or inconsistent source is present and independent sync has a verified baseline
- **THEN** proposal preparation SHALL proceed without invoking pre-plan writeback or waiting for the next full sync cycle

#### Scenario: Either writer owner is busy at initial capture
- **WHEN** another thread holds daemon mutation ownership with the application lease free, or another writer holds the application lease with daemon ownership free, and a routed proposal is requested
- **THEN** the preparation attempt SHALL return retryable before that owner is released, including when entry requires proposal reservation
- **AND** the attempt SHALL release any acquired ownership and process-local reservation without gathering provider inputs or publishing a proposal
- **AND** existing durable occurrence, confirmation and publication recovery barriers SHALL remain safe and recoverable; scheduled retry SHALL use coalesced backoff rather than an immediate reacquisition loop

#### Scenario: Either writer owner is busy at post-gather validation
- **WHEN** remote inputs have been gathered and another thread independently holds either daemon mutation ownership or the application writer lease before validation
- **THEN** validation SHALL return retryable before that owner is released and discard the gathered inputs
- **AND** the attempt SHALL release any acquired ownership and process-local reservation without further provider gathering or proposal publication, preserving durable recovery barriers
- **AND** writer-busy refusal SHALL NOT trigger the immediate baseline-change retry; a later uncontended attempt MAY prepare a new capture

#### Scenario: Sync changes baseline during capture
- **WHEN** a sync mutation changes the captured baseline while remote proposal inputs are being gathered
- **THEN** the mixed capture SHALL be discarded and retried at most once through immediate writer admission or reported retryable
- **AND** sync SHALL NOT wait for the remote gather to finish

#### Scenario: Pending operation or one-sided drift
- **WHEN** current evidence includes an ambiguous operation, uncommitted projection membership or provider drift that existing validation cannot safely interpret
- **THEN** proposal preparation SHALL fail closed and leave independent sync/reconciliation able to progress
- **AND** removing pre-plan catch-up SHALL NOT fabricate a common baseline or suppress a conflict

#### Scenario: Ordinary revision preparation is refused before publication
- **WHEN** an ordinary deterministic or confirmed-AI revision reserves preparation and capture or validation returns retryable before any successor send
- **THEN** the preparation reservation SHALL be released without persisting `PUBLISHING_REVISION` or changing the predecessor's `ACTIVE` state
- **AND** a later authorized request SHALL be able to prepare again after contention clears
- **AND** immediately before publication the exact predecessor SHALL be revalidated as still active and unchanged, then the publishing barrier SHALL be persisted before sending; intervening approval or terminal transition SHALL discard the obsolete successor
- **AND** Deadline's already-established post-write receipt/barrier and fail-closed behavior after any publishing barrier SHALL NOT be weakened or rolled back on assumed nondelivery

### Requirement: Intervening edits invalidate proposal application
A proposal SHALL remain informational until existing mode and exact approval checks permit application. Under serialized writer coordination, application SHALL revalidate its bound live task, occurrence, routing, projection and policy source before dependent writes. An edit after capture SHALL NOT be overwritten merely because proposal delivery or approval happened later.

#### Scenario: Forward edit after capture
- **WHEN** a task Due or duration changes and sync mirrors it after proposal capture but before exact authorized approval in approval-required mode
- **THEN** approval SHALL be refused as stale with zero dependent plan writes and both providers SHALL retain the mirrored edit

#### Scenario: Reverse edit during delivery
- **WHEN** an owned calendar move or resize is mirrored into Todoist while the old proposal is stalled in Slack delivery
- **THEN** later approval of that exact old proposal SHALL be refused as stale without restoring the old slot or duration

#### Scenario: Conflicting writers and safe authority
- **WHEN** sync, lifecycle, Deadline feedback, safe apply or approved apply target overlapping state
- **THEN** their conflicting writes SHALL remain serialized with existing pending/unknown-outcome recovery barriers
- **AND** neither proposal generation nor publication SHALL grant application authority

### Requirement: Lock lifecycle is observable in correlated JSON
Enabled diagnostics SHALL extend the existing run-diagnostics JSON with versioned wait/acquisition/refusal/release records and bounded live ownership snapshots for the material lock boundaries enumerated in design decision 7. Records SHALL identify the lock family and opaque lock instance, attempt/acquisition, process, captured owner thread, fixed operation and available run/work/attempt/phase. Wait and hold durations SHALL be separate monotonic measurements at actual lock boundaries, not log-drain time. Release records SHALL retain the original owner/acquisition identity and measured hold duration; unknown identity or incomplete intervals SHALL be explicit. Normal diagnostics SHALL expose this without requiring provider-request debug logging.

#### Scenario: A writer waits and later releases
- **WHEN** one operation holds a material lock while a second waits, then the first releases and the second acquires
- **THEN** JSON SHALL distinguish the owners and their acquisition intervals, report wait separately from hold, and correlate each successful release with its acquisition and original owner
- **AND** a healthy diagnostic heartbeat SHALL expose the current holder and waiter with elapsed durations before release, without acquiring the observed application lock

#### Scenario: Refusal, failure and nested ownership
- **WHEN** an immediate attempt is refused, a wait fails or is interrupted, or a guarded body throws within nested/reentrant ownership
- **THEN** refused/failed attempts SHALL NOT fabricate acquired or released ownership
- **AND** successful releases SHALL still be reported after body failure; reentrant depth SHALL distinguish inner release from the end of the outer hold
- **AND** release failure SHALL NOT be reported as successful unlock, and overlapping nested holds SHALL NOT be presented as additive run elapsed time

#### Scenario: Ownership outlives a run or emitter thread
- **WHEN** startup acquires a process-lifetime journal lease, or a diagnostic worker emits a release for a holder on another thread
- **THEN** captured ownership SHALL remain attributable independently of the emitter, and the lease SHALL remain visible on process heartbeats even without an active run until actual release
- **AND** external file-lock owners SHALL be unknown unless observed, and a process restart or lost release SHALL yield incomplete evidence rather than a synthetic complete hold

#### Scenario: Logging is slow, unavailable or incomplete
- **WHEN** diagnostic output stalls or throws, or bounded event/registry capacity is exceeded
- **THEN** application unlock, fail-fast admission and write outcomes SHALL NOT wait for or depend on diagnostic delivery
- **AND** dropped/overflow/sink-failure counters and incomplete lock coverage SHALL be recorded in bounded diagnostic state, not silently treated as complete evidence
- **AND** snapshots and event payloads SHALL contain no secrets, raw paths, task/provider/account identifiers or Slack content; existing run-summary consumers SHALL retain compatible field semantics

#### Scenario: Existing diagnostic emission reaches a stalled sink
- **WHEN** a normal proposal opens its diagnostic scope before writer admission, or guarded work emits existing run/phase/request/retry/summary JSON or human output, while the sink is stalled
- **THEN** bounded non-waiting dispatch SHALL isolate those existing emissions as well as new lock events, so writer-busy refusal and actual unlock SHALL complete before the sink is released
- **AND** the heartbeat scheduler SHALL continue bounded snapshot production and non-waiting admission or explicit loss accounting without sink I/O; delivery through the stalled sink is not guaranteed
- **AND** asynchronous output SHALL preserve captured identity, observation timestamps and existing field semantics, while local scope/summary state SHALL remain usable independently of delivery

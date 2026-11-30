# Spec Delta

## Purpose

Recover costly calendar-scheduled proposal generation after process or host interruption while preserving input validity, bounded resource use and existing review and delivery authority.

## ADDED Requirements

### Requirement: Scheduled generation recovers committed read work
Calendar-scheduled proposal generation SHALL preserve committed read-only progress on persistent storage across OOM, process termination, service deployment restart and host restart. Recovery SHALL retain the admitted occurrence and delivery identity. It SHALL reuse complete safe units, not repeat all completed projection verification, and SHALL NOT depend on shutdown handlers.

#### Scenario: Restart midway through projection verification
- **WHEN** 60 of 100 projection verifications are durably completed for three configured calendars and unchanged saved inputs pass recovery validation
- **THEN** none of the 360 completed one-page identity searches SHALL be reissued, and the remaining 40 verifications SHALL still perform both identity searches on every calendar
- **AND** validation, pagination, retry and startup requests SHALL be counted separately from avoided searches and included in total request comparisons

#### Scenario: Process dies between commit boundaries
- **WHEN** termination occurs after a page or verification result is written but before its progress reference is durable
- **THEN** recovery SHALL use the last fully committed dependency set and SHALL repeat at most that uncommitted read unit without accepting partial results

### Requirement: Recovery validates complete source dependencies
Before reusing unprepared generation work, the system SHALL validate its source, authenticated principal, local state and complete dependency identity. Google reuse SHALL require complete change evidence for all configured input and identity scopes. Todoist task/project inventory SHALL be recollected and compared on restart; a REST cursor or elapsed-age bound SHALL NOT prove unchanged inputs.

#### Scenario: New collision outside the planning horizon
- **WHEN** a saved verification exists and a same-identity resource is subsequently created on another configured calendar outside the horizon
- **THEN** full-scope change evidence SHALL invalidate saved Calendar-dependent work, and fresh lookup SHALL retain collision refusal

#### Scenario: Todoist task or local sync baseline changes
- **WHEN** task Due, native duration, recurrence, project, eligibility or membership changes, or local projection/operation/commit evidence no longer matches the saved baseline
- **THEN** dependent preparation and any computed plan SHALL be invalidated before unprepared publication, without interpreting partial task absence as deletion

#### Scenario: Proof cannot be completed
- **WHEN** change coverage is filtered, truncated, unavailable, expired or malformed
- **THEN** saved dependent reads SHALL NOT be accepted; the system SHALL use bounded fresh capture or the ordinary fresh preview path and expose why continuation was unavailable

### Requirement: Recovery freshness and compatibility are bounded
Unprepared checkpoints SHALL expire at 15 minutes from capture without sliding on restart. Expired range, future capture time, changed predecessor, principal, effective configuration, incompatible schema or build SHALL invalidate dependent work. Invalidating a checkpoint SHALL NOT discard admission. Same-principal credential refresh SHALL use existing authentication behavior.

#### Scenario: Age boundary and changed code
- **WHEN** unchanged work is recovered at age 14 minutes 59 seconds
- **THEN** age alone SHALL NOT prevent reuse if all other checks succeed
- **AND** at age 15 minutes or after an incompatible build/configuration change it SHALL be regenerated for the same occurrence and delivery key with a fresh range anchor

#### Scenario: Token refresh versus changed account
- **WHEN** an access token refreshes for the same verified principal
- **THEN** identity alone SHALL NOT invalidate saved progress
- **AND** a different or unverifiable principal SHALL prevent reuse, and terminal authentication failure SHALL NOT be bypassed by publishing cached work

### Requirement: Recovery storage is durable and bounded
Recovery SHALL reference only durable, checksum-validated data on a persistent volume with atomic replacement and directory durability. Checkpoint storage SHALL be capped at 64 MiB per generation, 256 MiB globally including temporary/orphan data, 1 MiB per manifest, 4 MiB per segment and 10,000 segments globally. Input item/response limits SHALL remain enforced; oversized inputs SHALL fail visibly before scheduling.

#### Scenario: Host restart and corrupt sidecar
- **WHEN** the host restarts during a stage transition, or a sidecar segment is missing, truncated or corrupt
- **THEN** no partially committed stage SHALL be accepted; valid committed dependencies SHALL resume or unsafe sidecar data SHALL be discarded within quota for fresh generation
- **AND** corrupt publication authority SHALL retain existing fail-closed handling rather than being reset as cache data

#### Scenario: Capacity exhaustion and cleanup
- **WHEN** a disk, byte, file-count or input-size limit is reached
- **THEN** the system SHALL expose capacity/non-resumable status without unbounded allocation, repeated OOM or partial publication, and SHALL preserve admission and delivery receipts
- **AND** cleanup SHALL reclaim only unreferenced recovery data under exclusive ownership, never active publication or application dependencies

### Requirement: Stage recovery preserves review and apply authority
Accepted inputs and completed plans SHALL have recoverable boundaries, but unprepared recovery SHALL revalidate dependencies even after a saved accepted-input or plan marker. Interrupted scheduling SHALL restart computation rather than require repeating safe provider reads. Recovery SHALL NOT weaken fresh exact source validation at apply, mode gates, protected-item policy or approval-required behavior.

#### Scenario: OOM during scheduling
- **WHEN** scheduling dies after inputs were durably accepted
- **THEN** restart SHALL validate saved inputs and restart computation using safe inputs, not repeat completed Google verification solely because scheduling was interrupted

#### Scenario: Edit after acceptance
- **WHEN** either provider changes after accepted capture and the informational proposal is subsequently delivered and explicitly approved
- **THEN** apply SHALL perform the existing fresh exact stale-source checks and refuse changed inputs before dependent writes; generation recovery SHALL confer no approval

### Requirement: Prepared publication takes precedence over checkpoint recovery
Once the complete PREPARED message is durable, recovery SHALL retain its exact payload, plan binding and delivery key regardless of sidecar expiry or later edits. Existing Slack receipt adoption, uncertain-send/duplicate handling, conversation selection and supersession SHALL remain authoritative. Sidecar loss SHALL NOT regenerate a possibly sent proposal.

#### Scenario: Receipt exists but finalization was interrupted
- **WHEN** Slack delivery was confirmed durably but journal receipt recording or conversation finalization was interrupted
- **THEN** recovery SHALL adopt the matching receipt and finish existing finalization without substituting a new plan, message or thread

#### Scenario: Unknown send and expired sidecar
- **WHEN** a PREPARED publication has an uncertain send outcome and its sidecar is expired, absent or incompatible
- **THEN** the current exact-payload retry and possible-duplicate policy SHALL remain unchanged, without interpreting checkpoint invalidation as permission to send a different payload

### Requirement: Recovery does not serialize independent sync behind proposals
Proposal network reads, checkpoint I/O, validation and computation SHALL run outside long-lived application writer exclusion and sync execution capacity. Short local capture/acceptance SHALL enforce existing pending-operation barriers and reservation checks. Invalidation retries SHALL be bounded to one fresh generation per dispatch before existing scheduled backoff. Recovery SHALL NOT invoke routed pre-plan catch-up.

#### Scenario: Two-way sync during stalled recovery
- **WHEN** a recovering proposal is stalled in provider gathering, checkpoint persistence, computation or delivery
- **THEN** independent eligible forward and reverse sync SHALL reach verified committed placements before that stall is released
- **AND** an intervening relevant local change SHALL invalidate capture at acceptance rather than be hidden or overwritten

### Requirement: Recovery accounting is attributable and private
Recovery SHALL distinguish resumed units, invalidated units and avoided logical reads from actual provider requests including proof, retries and failures. Concurrent sync traffic SHALL have separate attribution. Operational logging SHALL exclude provider identities, payloads, page/sync tokens and credentials; stored snapshots SHALL be service-user-only and SHALL NOT contain access credentials.

#### Scenario: Restart saves work but performs validation calls
- **WHEN** recovery reuses 60 completed projection units but performs change and inventory validation while independent sync also runs
- **THEN** actual Google and Todoist requests SHALL include recovery validation/retry traffic, separate sync traffic, and exclude reused units from physical request totals without leaking source data

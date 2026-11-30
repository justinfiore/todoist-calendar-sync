# Spec Delta

## Purpose

Admit named SmartPlanner planning runs on weekly local-calendar occurrences, preserving their identity and safe proposal publication across daylight-saving transitions, downtime and restart.

Policy status: the owner has resolved all five policy choices in `design.md`. This specification covers generic configurable weekly runs; Sunday 05:00 New York and P8D/P30D are examples. Implementation still requires separate authorization.

## ADDED Requirements

### Requirement: Named runs can select one weekly calendar trigger
Each named run SHALL accept either its existing interval trigger or a weekly calendar trigger with explicit day, local HH:mm time and IANA timezone. Existing interval behavior SHALL remain compatible. Calendar mode SHALL reject interval/periodicity, initial-delay and run-on-startup fields, invalid calendar values and unknown calendar keys before provider work or scheduling begins.

#### Scenario: Two weekly horizons
- **WHEN** eight-day/P8D and thirty-day/P30D runs both specify Sunday 05:00 America/New_York
- **THEN** each SHALL become due independently at that local time with its own planning horizon and proposal identity

#### Scenario: Invalid or mixed timing
- **WHEN** a calendar run includes interval, an invalid zone, Monday-like misspelling, 25:00, or an unsupported calendar key
- **THEN** startup SHALL reject it with an actionable configuration path before provider access

#### Scenario: Existing interval configuration
- **WHEN** an unchanged interval-based daemon configuration starts
- **THEN** its fixed-delay, initial-delay and startup behavior SHALL remain unchanged

### Requirement: Calendar occurrences follow civil time through timezone transitions
Weekly due instants SHALL be resolved from each local calendar date using the configured zone, independent of host timezone and previous execution time. Nonexistent times SHALL resolve to the first valid time after the gap. Repeated times SHALL select the earlier offset and retain one nominal civil occurrence identity.

#### Scenario: Sunday 05:00 crosses spring transition
- **WHEN** weekly New York runs cross March 7 and March 14, 2027
- **THEN** their due instants SHALL respectively be 10:00Z and 09:00Z, 167 hours apart, both at local 05:00

#### Scenario: Sunday 05:00 crosses fall transition
- **WHEN** weekly New York runs cross October 31 and November 7, 2027
- **THEN** their due instants SHALL respectively be 09:00Z and 10:00Z, 169 hours apart, both at local 05:00

#### Scenario: A configured time falls in a gap or fold
- **WHEN** New York Sunday 02:30 falls on March 14, 2027 or Sunday 01:30 falls on November 7, 2027
- **THEN** the gap occurrence SHALL resolve to 03:00/07:00Z and the fold occurrence to the earlier 01:30/05:30Z
- **AND** neither SHALL admit a second occurrence under the same nominal civil label

### Requirement: First activation and downtime have explicit missed-run behavior
A new schedule revision SHALL immediately admit the newest occurrence at or before activation, without enumerating earlier history. After downtime, the daemon SHALL admit only the newest due unstarted occurrence per run and record older missed occurrences as skipped. There SHALL be no age limit or separate startup run. Existing admitted work SHALL complete before its successor is admitted.

#### Scenario: First start after Sunday morning
- **WHEN** a never-activated schedule first starts on Sunday at 06:00 local
- **THEN** it SHALL immediately catch up today's 05:00 occurrence and keep the next Sunday anchor

#### Scenario: First start before the next scheduled time
- **WHEN** a never-activated Sunday 05:00 schedule first starts on Sunday at 04:00 local
- **THEN** it SHALL immediately catch up the previous Sunday's occurrence without replaying older history
- **AND** today's 05:00 occurrence SHALL remain independently due

#### Scenario: Restart after several missed Sundays
- **WHEN** an initialized daemon was down across three due Sundays and restarts Monday
- **THEN** it SHALL run only the newest missed Sunday per named run, record the earlier two as skipped and retain the next Sunday anchor

#### Scenario: Exact boundary and repeated restart
- **WHEN** the daemon evaluates at exactly 05:00 Sunday and later restarts after that occurrence was published
- **THEN** that occurrence SHALL be eligible at the boundary and SHALL NOT be admitted again after restart

#### Scenario: New week arrives during recovery
- **WHEN** an admitted occurrence remains retrying, including uncertain delivery, as another Sunday becomes due
- **THEN** its exact work SHALL remain tracked and at most the newest unstarted successor SHALL remain pending, without a backlog of parent proposals

### Requirement: Durable occurrence identity prevents duplicate scheduled work
Scheduled identity SHALL bind run name, canonical calendar fields including zone, horizon, destination and nominal civil occurrence. Restart, duplicate timers, retries, configuration reordering and clock rollback SHALL NOT create another published proposal for a completed occurrence. Semantic configuration changes SHALL establish a newly activated revision without discarding unresolved earlier work.

#### Scenario: Duplicate timer during execution
- **WHEN** the same due occurrence is observed twice while its planning is active
- **THEN** the duplicate SHALL NOT cause either overlapping work or an extra pending planning run for that occurrence

#### Scenario: Reorder versus edit
- **WHEN** run list order changes without semantic changes
- **THEN** existing occurrence history SHALL remain authoritative
- **AND** changing zone, time, horizon, destination or name SHALL create a new activation with newest-occurrence catch-up only after old in-flight publication completes

### Requirement: Recovery preserves exact plan and publication intent
Before scheduled publication the daemon SHALL durably bind an immutable plan and exact message to the occurrence. Retry/restart SHALL reuse that identity. Confirmed delivery SHALL recover exact conversation correlation and same-run supersession before completion. Uncertain outcomes SHALL automatically retry with persisted backoff, accepting duplicate parents without requiring operator reconciliation.

#### Scenario: Confirmed rejection retries
- **WHEN** a prepared proposal is proven not sent and a retry occurs after restart
- **THEN** the same plan, message and delivery key SHALL be retried with persisted backoff state rather than a newly generated proposal

#### Scenario: Crash after Slack accepts message
- **WHEN** a delivery receipt is durable but conversation persistence is interrupted
- **THEN** recovery SHALL restore exact conversation identity and finish supersession without another parent message

#### Scenario: Transport ambiguity or incomplete send record
- **WHEN** the provider may have accepted a send but the daemon cannot prove delivery/thread identity, including a transport-classified failed receipt
- **THEN** the run SHALL automatically retry the same prepared plan/message with the same logical delivery key and an audited new attempt
- **AND** it SHALL retain the uncertain attempt history and expose possible duplicates rather than pretend the prior attempt was definitely unsent

#### Scenario: An uncertain retry publishes a duplicate parent
- **WHEN** Slack accepted an earlier unconfirmed attempt and a later retry yields a confirmed receipt
- **THEN** only the confirmed journal-selected channel/thread SHALL become the active conversation for the occurrence
- **AND** an uncorrelated duplicate thread SHALL NOT authorize feedback/application, and the daemon SHALL stop retrying once a confirmed receipt is durable

#### Scenario: Other delivery workflows encounter uncertainty
- **WHEN** an unrelated summary, reply or manual publication has an uncertain outcome
- **THEN** the scheduled-publication retry exception SHALL NOT weaken its existing delivery barriers

### Requirement: Manual commands and approval authority remain separate
Manual plan/replan commands SHALL NOT consume or move calendar occurrences. Calendar proposals SHALL retain actor, channel, thread and exact-plan approval safeguards and SHALL NOT authorize application. Fresh same-run publication SHALL queue behind an in-progress scheduled publication's automatic retries. Successful weekly publication SHALL supersede only its own run's prior conversation, even when unapproved.

#### Scenario: Manual plan before Sunday
- **WHEN** an authorized user requests a fresh manual plan on Saturday
- **THEN** Sunday 05:00 SHALL remain independently due, and neither proposal SHALL apply merely because it was generated

#### Scenario: Both horizons publish
- **WHEN** the two Sunday occurrences succeed
- **THEN** each SHALL have its own proposal parent and correlation, without superseding the other horizon's active thread
- **AND** feedback on superseded same-run proposals SHALL remain stale under existing safeguards

### Requirement: Horizon duration is independent of trigger calendar
A scheduled plan SHALL use its run's existing elapsed Duration horizon beginning at actual planning start. Calendar DST resolution SHALL NOT change horizon arithmetic, and catch-up SHALL NOT generate a range beginning in the past merely to match the missed trigger.

#### Scenario: Delayed eight-day catch-up spans DST
- **WHEN** a P8D occurrence begins late at actual instant T across a timezone transition
- **THEN** its planning range SHALL be [T, T plus 192 hours), not eight local midnights or the missed Sunday's range

### Requirement: Due status remains stable under delays and clock changes
Status SHALL distinguish next calendar due instant/local offset, last occurrence/outcome, retry time/attempt, skipped work and uncertain delivery/possible duplicates. Calendar evaluation SHALL recheck wall time at least every 60 seconds while available. Manual work, retries, execution duration and feedback waiting SHALL NOT shift the weekly anchor; due runs SHALL serialize safely without a simultaneous-start guarantee.

#### Scenario: Retry and later calendar date
- **WHEN** a scheduled run fails transiently before next Sunday
- **THEN** status SHALL expose its retry time separately from next Sunday's due time

#### Scenario: Clock moves backward or forward
- **WHEN** wall time moves backward before a due instant or forward across missed occurrences
- **THEN** no early or repeated occurrence SHALL publish, and forward catch-up SHALL follow the newest-only policy on reevaluation

### Requirement: Durable state has one daemon owner and fails closed
Calendar scheduling SHALL require persistent state and exclusive daemon ownership of the configured state directory before recovery or provider work. A second owner, corrupt state or failed required persistence SHALL prevent calendar publication with an actionable error. Terminal occurrence watermarks SHALL survive compaction and ordinary restart.

#### Scenario: Second process or corrupt journal
- **WHEN** another daemon owns the state directory or the calendar journal cannot be safely read or written
- **THEN** the daemon SHALL refuse calendar publication rather than start a stateless replacement schedule

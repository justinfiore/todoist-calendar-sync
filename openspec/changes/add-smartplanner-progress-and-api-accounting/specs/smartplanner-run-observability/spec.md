# SmartPlanner run observability

## Purpose

Expose live proposal progress and attributable provider request volume so operators can identify rate-limit optimization opportunities without changing scheduling or request behavior.

## ADDED Requirements

### Requirement: Run and phase lifecycle diagnostics
SmartPlanner SHALL emit sanitized run/attempt and phase start/end diagnostics with monotonic elapsed milliseconds, outcome, and partial provider totals on success, failure, or interruption. A diagnostic run identifier SHALL be opaque and independent of task, calendar, account, and messaging identities. Diagnostic failure SHALL NOT change business outcomes or retry policy.

#### Scenario: Scheduled proposal crosses preparation stages
- **WHEN** preparation executes reconciliation, provider reads, projection verification, and plan building
- **THEN** each executed phase SHALL have a start and terminal event with elapsed time under the same run attempt
- **AND** rendering, persistence, and publication SHALL be distinguishable from provider preparation rather than included in an unexplained preparation duration
- **AND** optional absent stages SHALL not be reported as completed work

#### Scenario: Failure stops preparation
- **WHEN** a provider read fails or execution is interrupted during verification
- **THEN** the active phase and run SHALL end with a sanitized classification, elapsed time, and partial totals, without logging the exception message or falsely reporting completion
- **AND** a process termination that prevents terminal events SHALL leave prior live records recognizable as incomplete, not successful

### Requirement: Comparable end-to-end and phase timings
SmartPlanner SHALL expose versioned per-work and per-attempt elapsed timings for queue wait, lock acquisition, applicable pre-plan sync, provider reads/verification, scheduling, persistence, rendering, Slack delivery and finalization. Work wall time SHALL be separated from retry/backoff and wait time. Unknown or skipped spans SHALL not masquerade as measured zero durations.

#### Scenario: Queued proposal waits for the shared monitor
- **WHEN** admitted proposal work waits for executor capacity and then a planning/sync lock before preparation starts
- **THEN** admission-to-terminal elapsed SHALL include both waits and report them separately from execution work
- **AND** scheduled-occurrence lateness before admission SHALL remain separate from queue wait
- **AND** live diagnostics SHALL show queue/lock waiting before PREPARING, without acquiring that lock to read diagnostics
- **AND** fail-fast lock rejection SHALL be a rejection outcome, not an invented blocking interval

#### Scenario: Active work and retry delay have distinct costs
- **WHEN** a provider call is retried after a sleep, and a failed execution is later rescheduled
- **THEN** HTTP attempt latency, HTTP backoff and application retry delay SHALL be separately attributable to that work
- **AND** per-attempt totals and work totals SHALL retain failed-attempt cost rather than presenting only the successful attempt
- **AND** work wall time SHALL not be described as CPU time or used to imply provider latency was local computation
- **AND** Slack send-to-durable-receipt elapsed SHALL be distinct from rendering and publication finalization

### Requirement: Overlapping timing spans are not additive totals
Timing summaries SHALL distinguish inclusive spans from exclusive work/wait/backoff categories. Nested or concurrent spans SHALL not be summed as elapsed wall time twice. Recovered work SHALL identify process segments and unavailable intervals instead of claiming complete monotonic timing across restarts.

#### Scenario: Verification contains parallel provider requests
- **WHEN** a verification phase lasts 100 ms and two child requests overlap for that same 100 ms
- **THEN** phase elapsed SHALL be 100 ms, aggregate request latency MAY be 200 ms labeled as request-time sum, and request count SHALL be 2
- **AND** the run SHALL not claim 300 ms elapsed by adding the parent and its children
- **AND** unknown or unattributed time SHALL remain explicit rather than forced into scheduling time

### Requirement: Performance comparisons carry workload and coverage context
Per-run timing summaries SHALL correlate phase timings and provider counters with numeric workload sizes, outcome, schema/build version, run kind, horizon and enabled-stage categories. Comparisons SHALL identify workload or coverage differences before attributing a timing change to an optimization. Workload descriptors SHALL exclude private identities and content.

#### Scenario: Before and after have different request volume
- **WHEN** two comparable successful runs verify 40 projections across 3 calendars but one performs 240 logical requests and the other 120
- **THEN** their summaries SHALL expose the same verification workload, separate retry/backoff counts and timings, and the different request volume alongside elapsed time
- **AND** a run with a different horizon, task count, enabled pre-plan sync or missing phase coverage SHALL be marked as differing context rather than silently treated as a matched comparison
- **AND** elapsed-per-item/request values SHALL identify their denominator and remain undefined for zero or unknown denominators

### Requirement: Progress is visible before completion
Logs and daemon status snapshots SHALL expose the active phase, elapsed time, and cumulative provider counters during execution. Projection verification SHALL expose checked and total work with a stable denominator once known. In-flight logs SHALL be bounded to phase transitions and at most one progress summary per ten seconds per run; stalled work SHALL still produce a summary within that interval when the process is responsive.

#### Scenario: Projection lookup stalls
- **WHEN** a run completes 12 of 40 projection checks and blocks in the next provider lookup
- **THEN** before completion its progress SHALL show checked 12, total 40, current phase, elapsed time, and dispatched/completed/in-flight requests by provider
- **AND** repeated heartbeat summaries SHALL not claim the blocked check completed or generate one log line per projection

#### Scenario: Empty or not-yet-known workload
- **WHEN** there are no projection candidates or candidates have not yet been assembled
- **THEN** progress SHALL respectively report checked 0 of 0 or an unknown total, never an invented percentage
- **AND** a failed check SHALL not increment the successfully checked count

### Requirement: Provider request accounting has explicit units
SmartPlanner SHALL count each application HTTP dispatch attempt once by provider, run attempt, phase, and allowlisted operation, including failed attempts. It SHALL distinguish logical requests, continuation-page requests, retries of the same request, response statuses, transport/timeout failures, and in-flight attempts. Counts SHALL describe observed application dispatches, not provider quota units or confirmed server receipt.

#### Scenario: Pagination with a retry
- **WHEN** one Todoist task collection needs three pages, page two receives 429 then succeeds on retry, and pages one and three succeed initially
- **THEN** task-list accounting SHALL show 3 logical page requests, 2 continuation-page requests, 4 HTTP attempts, 1 retry attempt, and 1 rate-limit response
- **AND** the retry of page two SHALL retain its continuation-page dimension without becoming an additional logical page

#### Scenario: Dispatch fails or never begins
- **WHEN** a dispatched request times out without a response
- **THEN** it SHALL count as one attempt and one timeout, not a provider quota response
- **AND** local validation or credential resolution that fails before dispatch SHALL count as zero Calendar/Todoist API attempts and a separate pre-dispatch failure

### Requirement: Rate-limit evidence separates hints and actual delays
Diagnostics SHALL distinguish 429 and recognized Google rate-limit 403 reasons from other 403s, 5xx responses, transport failures, and application retries. They SHALL record observable sanitized Retry-After duration/parse state, rate-limit classification, retry ownership, exhaustion, and actual scheduled/elapsed backoff, including zero or unknown delay. Recording a delay hint SHALL NOT imply that it was honored.

#### Scenario: Google rate-limit response versus forbidden response
- **WHEN** Google returns 403 with an allowlisted rate-limit reason, then an unrelated request returns an unrecognized 403
- **THEN** only the first SHALL count as a recognized rate-limit response
- **AND** diagnostics SHALL expose existing retry/backoff decisions without adding retries for the second

#### Scenario: Retry-After is present but not used
- **WHEN** Todoist returns 429 with a valid Retry-After hint and current adapter policy retries immediately
- **THEN** diagnostics SHALL record the parsed hint, HTTP retry ownership, and zero policy backoff without claiming compliance
- **AND** invalid, absent, or unavailable hints SHALL be distinguishable without logging raw header values

### Requirement: Concurrent and repeated work remains attributable
Independent sync, lifecycle, proposal, apply/feedback, and SmartPlanner maintenance/QA execution SHALL have separate run scopes even when sharing provider instances or workers. Nested work invoked by a proposal SHALL retain its proposal attribution and phase without double counting. Application retries SHALL be distinguishable from HTTP retries; unscoped traffic SHALL never silently join the active proposal.

#### Scenario: Lookup volume is not retry amplification or sync traffic
- **WHEN** a proposal checks 40 projections across 3 Google calendars with two one-page identity queries per calendar and no HTTP retries, while independent sync dispatches 9 Google and 4 Todoist requests
- **THEN** the proposal verification summary SHALL show 240 Google logical requests and attempts, zero continuation requests and retries, 40 completed checks, and zero Todoist requests for that phase
- **AND** the sync run SHALL separately show 9 Google and 4 Todoist attempts
- **AND** a second proposal with the same 240 logical requests and 12 extra HTTP retries after rate-limit responses SHALL show 252 attempts, 12 retries, and those rate-limit responses/backoff separately, revealing amplification rather than a larger lookup workload
- **AND** at an intermediate barrier after 12 checks, live proposal progress SHALL show 12 of 40 and 72 Google attempts, excluding overlapping sync traffic

#### Scenario: Daemon retries preparation but only republishes a prepared message
- **WHEN** preparation fails and the daemon later starts preparation again
- **THEN** each execution SHALL have a distinct run-attempt identity correlated by an opaque work identifier, without labeling repeated preparation requests as HTTP retries
- **AND** a delivery-only retry that reuses prepared content SHALL show zero new preparation API attempts

### Requirement: Diagnostics preserve privacy and behavior
New diagnostics SHALL use fixed operation and error enums and numeric aggregates, never credentials, raw headers/URLs/query values, task/calendar/account identities, provider bodies, or raw LLM input/output. Instrumentation SHALL NOT add provider calls, change retries, page bounds, ordering, write safety, locking authority, or recovery semantics. Disabled providers SHALL have explicit zero totals, not missing ambiguous counts.

#### Scenario: Sensitive failure and shared worker reuse
- **WHEN** fixtures include secrets and identities in task data, request paths, provider error bodies, and exception messages, and a worker later serves another run
- **THEN** captured new logs/status SHALL contain none of those values, and the later run SHALL not inherit the earlier attribution
- **AND** enabling diagnostics SHALL leave request count/order, outcomes, and mutation replay behavior unchanged compared with the same fixtures without diagnostics

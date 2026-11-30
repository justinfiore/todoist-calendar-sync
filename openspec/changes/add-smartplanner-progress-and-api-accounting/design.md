# Design

## Context

See `proposal.md` for motivation and `rate-limit-audit.md` for the source-grounded policy inventory. Findings are from origin/master `6398bffd849d07b84d2b53682df049b1095e1c0c`, not a reproduction of the reported live run.

- `SmartPlannerDaemon.executeCalendarWork` sets journal state `PREPARING`, calls `pollCalendarWriteback`, then `preview`, renders, and stores `PREPARED`. Publication/recovery has a separate retry lifecycle. `planAndPublish` and feedback replans also generate proposals without that calendar journal.
- `ProductionPlannerOrchestrator.preview` reads eligible Todoist tasks and calendar events. Its routed `propose` reads Todoist inventory again before `RoutedPlanningInputs.prepare`; repeated reads are real volume, not retries.
- `RoutedPlanningInputs.prepare` loads current projection records, fills missing exact resources, then verifies owned candidates with `findEventByUid`. Google's `findIdentityResources` runs both iCalendar UID and private planner-UID list queries across every configured calendar, each paginated. For 40 owned candidates and 3 calendars, even single-page results imply 240 list requests, before range/exact reads or retries. This is an illustrative cost model, not the measured live-run count or proof of its cause.
- Shared gateways serve sync, lifecycle, apply, migration, capacity and connectivity too; `TodoistRestGateway` has distinct JSON and Sync-form HTTP send paths. Deadline feedback creates another gateway instance. OAuth and QA provisioning use separate transports.
- Current daemon serialization is not a safe accounting mechanism. The separately planned responsiveness change removes broad proposal locking and routed pre-plan sync, permits sync during gathering/compute/send, and uses consistent snapshots and short publication finalization. Its files are not present on this base; the parent thread's report is the overlap requirement, not implemented behavior here.

### Sanitized live evidence supplied after the source audit

The requesting thread supplied these successful-attempt measurements for the November 29 05:00 catch-ups that posted on November 30. All timestamps below are November 30 UTC; horizon labels are workload categories, not private run identifiers.

| Horizon | PREPARING start | Slack message timestamp | Start-to-message elapsed | Delivery attempt to durable receipt |
| --- | --- | --- | --- | --- |
| 8 days | 18:05:34.852666 | 18:32:29.060779 | 26m54.208113s | approximately 339 ms |
| 30 days | 18:32:30.145065 | 19:00:42.990399 | 28m12.845334s | approximately 194 ms |

Provenance: starts came from persisted conversation records, whose creation timestamp uses the same clock reading as `PREPARING` in `executeCalendarWork`; message timestamps and send durations came from matching durable Slack receipts. Timestamp differences were independently recomputed here, but the private records/receipts were not inspected in this thread. These elapsed intervals include pre-plan sync and exclude earlier queueing and failed attempts. They end at the message timestamp, not the finalization boundary; receipt latency is a separate measurement, so subtracting it does not establish exact planning time.

The supplied sanitized 8-day stack samples at approximately 18:13:28 and 18:23 UTC placed execution in `executeCalendarWork` → `preview/propose` → `RoutedPlanningInputs.prepare` → Google identity lookup → paginated read/send. The other worker was reported blocked on the shared planning/sync monitor. At those checks the journal exposed only 8-day `PREPARING` and 30-day `ADMITTED`, without checked/total progress, provider counts, or phase elapsed breakdown. These samples confirm phase presence at those instants, not its duration share, total request volume, retry amplification, or quota responses in either run.

This evidence supports live phase/progress/request diagnostics and independent observation of blocked work; it does not authorize lookup, retry, or locking changes. The 40-projection, 240-request and 252-attempt examples elsewhere in this design/spec remain **synthetic acceptance fixtures**, not measured live counts. See `rate-limit-audit.md` for the same evidence's audit limits.

## Goals / Non-Goals

**Goals:** bounded, live, privacy-safe evidence for bottleneck discovery and matched before/after performance evaluation; request-volume and retry-amplification diagnosis; attribution that survives worker reuse and independent sync overlap; exact application-dispatch units; unchanged business semantics.

**Non-goals:** caching/batching/reducing identity lookups; removing the second inventory read; new rate limiters; Retry-After compliance or retry-policy fixes; executor/lock redesign; provider quota billing estimates; changing approvals, write recovery, or journal states; a metrics backend or raw per-request INFO stream. Legacy sync and OAuth policies are audited, not rewritten or fully instrumented here. Slack/weather/LLM calls are not Calendar/Todoist API calls.

## Decisions

### 1. Run-local scopes, never subtraction of global counters

Create a small shared diagnostic scope at each actual execution boundary: `proposal`, `sync`, `lifecycle`, `apply`, `feedback`, `capacity`, `connectivity`, `migration`, `backup`, and `qa_provisioning`. Use random diagnostic `run_id`, `work_id`, execution-attempt number and a fixed trigger enum; do not log configured run names, delivery keys, plan IDs or provider identities. A work ID correlates application retry executions; it is not an HTTP retry ID. Retain that opaque correlation in scheduled work only if needed across restart; otherwise explicitly mark a new process segment rather than implying durable exact totals.

Pass/capture the scope explicitly when submitting work. A scoped thread-local bridge at synchronous gateway entry is acceptable to avoid changing every domain port, provided it saves/restores nested scope in `finally`, is not inheritable, and all worker handoffs explicitly rebind it. Never store mutable active-run context on a shared gateway. Calls without context use `unscoped` accounting, never whichever proposal is currently active. Nested pre-plan sync inherits the proposal scope with `pre_plan_reconciliation` phase; independent `syncNow` and items polling create separate scopes. Aggregate each dispatch once at the leaf phase, then derive provider/run totals, rather than adding nested copies.

Alternative rejected: process-wide before/after deltas would charge concurrent sync requests to the proposal. Per-gateway counters would conflate multiple instances and callers. Adding a broad lock for accounting would undo the responsiveness design.

### 2. Phase spans mirror real work and preserve journal semantics

Use fixed phase values: `pre_plan_reconciliation`, `todoist_input_read`, `calendar_input_read`, `projection_exact_reads`, `projection_verification`, `availability_weather`, `plan_build`, `plan_persist`, `render`, `publish`, `publication_finalize`; other run kinds use a small fixed vocabulary such as `sync_read`, `sync_reconcile`, `sync_write`, `items_poll`, `maintenance`. Repeated phase invocations get a numeric span sequence so the second Todoist inventory read is visible independently under the same operation/phase.

Start the work scope at actual admission, before executor submission, not inside `executeCalendarWork`; create an attempt scope for each execution and close it after publication finalization or attempt failure. Standalone preview ends after persistence. Separate timed plan-building from rendering/persistence; keep range/inventory reads and exact fill reads out of the verification denominator. No unconditional pre-plan phase when that work is disabled/removed. `PREPARING`, `PREPARED`, `PUBLISHING`, retry and receipt states remain authority/recovery state; observability is a separate live snapshot, not a replacement state machine. Add the sanitized summary to `statusSnapshot` and format a compact status suffix; do not copy existing private journal fields into the diagnostic logger.

Use UTC event timestamps for correlation and a monotonic clock for elapsed durations. Emit start, phase terminal and run terminal records, including failed/interrupted partial totals, from `finally` without swallowing the business exception. On uncatchable process exit the last heartbeat is explicitly incomplete; no final success is inferred. Log an allowlisted classification, not throwable message/stack/body.

#### Comparable timing boundaries and workload context

`evaluateCalendarRuns` currently submits work whose runnable acquires `mutationLock` before `executeCalendarWork` can set `PREPARING`. `safeScheduledRun` and `runNow` also acquire that monitor before planning. Observe submission, worker entry and immediately before/after existing lock acquisition; do not replace locks to instrument them. `ApplicationStateStore.withMutationLock` uses fail-fast `tryLock`, while its store-lock boundary uses a JVM monitor followed by blocking `FileChannel.lock`: record rejection separately from measured JVM/file-lock waits. Fixed lock-kind enums, not paths, identify the contention source. Reentrant acquisition does not add fictitious wait.

| Timing | Boundary and meaning |
| --- | --- |
| Work total | Actual admission to terminal completion/failure; includes execution attempts, queue/waits and observed retry intervals. Work retry summaries remain open until terminal and include failed-attempt cost. |
| Occurrence lateness | Scheduled instant to actual admission, wall-clock diagnostic only; never silently included as executor queue time. |
| Queue wait | Runnable enqueue to worker entry. Periodic scheduler lateness is measured from expected eligibility when available, otherwise coverage is unknown. Coalesced/rejected triggers are outcomes, not invented queued executions. |
| Lock wait | Immediately before acquisition to entry, separately for daemon monitor, state monitor and blocking file lock. Hold time is inclusive diagnostic context, never added to work elapsed again. |
| Preparation subphases | Applicable pre-plan sync, each Todoist inventory/project read, calendar range/exact reads, projection verification (including separate identity-query family aggregates), availability/weather and deterministic scheduling. |
| Provider attempt | Dispatch through bounded body consumption, with response-processing remainder separately attributable where observable; aggregate count/total/max latency by fixed provider/operation/outcome, split initial/retry. HTTP sleep is outside attempt latency. |
| Persistence/render | Plan persistence, proposal rendering and prepared-state persistence as separate subphases, without logging content, filenames or hashes derived from private inputs. |
| Slack delivery | Publication invocation through durable receipt, with actual send-attempt-to-receipt subspan where observable in `durableSend`; cached receipt recovery is labeled reused with zero new send. Slack quota/backoff is separate from Calendar/Todoist counters. |
| Finalization | Receipt/conversation/journal finalization after delivery; distinct from Slack message creation time. |
| Retry/backoff | Chosen and observed HTTP sleep, application retry eligibility interval and subsequent queue delay separately. Interruptions retain partial measured sleep; provider hints alone do not count as waiting. |

Use fixed `timing_schema_version`, deployment/build revision (or explicit unknown), clock/process segment, run kind/trigger, horizon duration, outcome and booleans/categories for routing, weather, lifecycle and pre-plan sync. Carry stage-local aggregate counts for tasks read/eligible, events read, projection candidates/checked, configured calendar count, output blocks and actual pages/logical requests/retries. Counts describe their stage, not a union of repeated inventories; do not add two inventories and call them unique tasks. No names, resource IDs, task labels, contents or input-derived fingerprints. Disabled stages are skipped; uninstrumented/recovered intervals are unknown. These fields are a comparison key/context, not high-cardinality metric labels.

Run/phase elapsed is inclusive wall time. Keep leaf work/wait/backoff categories exclusive within each sequential execution lane; parent exclusive time subtracts the union of child intervals, never the sum of overlapping children. Provider latency sums are labeled `request_time_sum_ms`, not elapsed time. For concurrent child lanes, report their request sums and inclusive spans separately; the parent total remains its measured critical-path wall interval. Bound interval state to active spans/lanes and aggregate completed records. Do not retain per-request histories to compute unions. If complete attribution is unavailable, expose `unattributed_ms`/coverage, not fabricated scheduling time or CPU time. Work wall time includes network/I/O latency and is explicitly not CPU utilization.

To evaluate a follow-on performance proposal, compare multiple matching outcomes/run kinds/horizons/workload sizes and enabled-stage contexts, retaining request/retry/backoff and measurement coverage alongside total/phase elapsed. Report distributions across repeated runs (at least sample count and median/range), not an optimization claim from one fast run. Normalized elapsed/request or elapsed/checked counts must name the denominator, exclude undefined zero/unknown cases, and must not be presented as provider latency when queueing or overlap is included. Reduced calls, fewer retries and reduced lock wait are separate possible explanations, not interchangeable speedup claims. The live 8-day/30-day evidence cannot be used as a matched before/after baseline because horizon, workload counts and phase coverage differ/are unknown.

Across restart, preserve only safe opaque work correlation and wall-clock landmarks where already supported, label separate monotonic process segments and unknown gaps; never subtract monotonic timestamps from different processes. Use measured same-process admission-to-terminal for exact totals; recovered wall-clock totals are labeled estimates with incomplete coverage. Extend the existing bounded heartbeat to queued/lock-wait/retry-wait scopes so the observer does not need the blocked business worker. Diagnostics do not create a new scheduler/lock policy or alter admission/recovery behavior.

### 3. Bounded progress includes blocked calls

After exact fill reads, determine the fixed list of owned verification candidates using the existing ownership selection, without new provider reads. Publish `checked=0,total=Y`; increment checked only after a candidate passes the existing verification work (not after merely dispatching its UID query). Record the remaining failure as an incomplete check. Empty workload is 0/0; before assembly the total is null. No task/resource labels and no changing denominator halfway through the loop.

A shared lightweight diagnostic timer reads immutable/atomic snapshots every ten seconds, independently of proposal workers and business mutation locks. It emits at most one progress record per run per ten-second interval; phase/run transitions flush regardless of the interval. Status can read the latest counters immediately and calculate elapsed time without waiting for a log. Heartbeats include in-flight attempts and time since last progress, so a blocked lookup still appears before completion. For small/quick runs phase transitions suffice. Keep only active scopes and a bounded last-summary slot per configured job; retire finished scopes and timer registrations, never keep per-task/per-request histories.

Alternative rejected: a callback only every N completed checks is silent during the very blocked lookup this change must explain. Logging every candidate would expose workload cardinality as log spam.

### 4. Instrument application dispatch and retain independent dimensions

Observe immediately around actual `HttpClient.send` in Google gateway `send`, Todoist `send`, Todoist `sendSyncForm`, and QA provisioning `request`. Record response status as soon as headers are available, even if reading/parsing the body subsequently fails. Do not count credential resolution or local rejection as an API dispatch; record `pre_dispatch_failure` separately. Count a timed-out/failed dispatch even when server receipt is unknowable. Java transport-internal retransmissions are not observable at these seams: label scope `application_http_dispatch`; do not claim exact socket transmissions or quota debits.

At request creation assign an opaque diagnostic logical-request token (never derived from resource identity), exposed only in sanitized retry-recovery/DEBUG events and reused across the existing HTTP retry loop. It is a local sequence or random token, not a provider request/command ID. First/next page each creates a new logical request. Preserve the page kind across retry attempts. Counter fields per provider/phase/operation:

- `logical_requests`: distinct page or non-paginated requests that reached first dispatch.
- `continuation_requests`: subset of logical requests caused by continuation tokens; first/empty pages still count as ordinary logical requests.
- `http_attempts`, `retry_attempts`: each dispatch and the subset repeating that logical request. Thus attempts = logical requests + retry attempts, even on failures.
- `responses_by_status`, `transport_failures`, `timeouts`, `interruptions`, `response_processing_failures`, `in_flight`: response and failure dimensions are not all disjoint; a 200 with malformed/oversized content remains a response plus processing failure. Attempts = completed attempts + in-flight; every attempt ends exactly once.
- `rate_limit_responses` plus fixed reason buckets (`http_429`, `rateLimitExceeded`, `userRateLimitExceeded`, `other_403` is not a confirmed rate limit); `exhausted_logical_requests` counts a retryable request reaching the existing limit, not all ordinary terminal failures.
- `backoff_scheduled_ms` and `backoff_elapsed_ms`, retry owner (`http`, `application`, `reconciliation`), sanitized hint presence/parse state and numeric `retry_after_ms`. Parse delta seconds or HTTP-date with the existing `planner.util.RetryAfter` contract, reject overflow/invalid values and omit raw values. Observe hints only; do not sleep differently. Todoist's current immediate GET retry has policy delay zero, not unknown; Google logs chosen jittered delay and measured actual sleep, including interrupted sleep. Application rescheduling emits a separate retry event, not an invented HTTP retry.

Represent attempts as the cross-product of `page_kind=initial|continuation|none` and `attempt_kind=initial|retry`, not mutually exclusive pagination/retry buckets. A retry of a continuation page contributes to retry attempts and retains continuation page kind, but never increments continuation logical requests twice. No token values are recorded. Cursor invalidation/full-feed restart is new logical workload with `restart_reason=cursor_expired`, not 429 or an HTTP retry.

### 5. Fixed operation vocabulary locates the request source

Pass fixed semantic tags at call sites, not extracted raw URL strings:

| Provider | Operations |
| --- | --- |
| `google_calendar` | `events_range_list`, `events_changes_list`, `identity_icaluid_list`, `identity_planneruid_list`, `event_get`, `event_create`, `event_update`, `event_delete`, `event_import`, `calendar_list`, `calendar_create` |
| `todoist` | `tasks_list`, `projects_list`, `task_get`, `account_get`, `items_sync`, `task_due_update`, `item_update` |

For `/sync`, count one HTTP request irrespective of item/command count; command outcomes (`committed`, `rejected`, `ambiguous`) are separate aggregates, not extra API calls or quota responses. Do not expose Sync command IDs or server error strings. The phase and run kind distinguish why the same operation occurred. Include explicit zero provider totals. CalDAV traffic is not Google Calendar REST traffic; annotate it as outside this counter's coverage rather than guessing from endpoint host. Google OAuth refresh, code exchange/tokeninfo and SDK certificate fetches are separate authentication traffic, not `google_calendar`; optional future accounting must use another service bucket and transport-level evidence.

### 6. Sanitized observability only; policy recommendations stay in the audit

Use existing application logging with versioned JSON records (`run_start`, `phase_start`, `progress`, `phase_end`, `retry`, `retry_recovery`, `attempt_summary`, `work_summary`), one finite schema and fixed numeric aggregate maps. Avoid logging every attempt at INFO; counters and bounded summaries carry volume, with sanitized retry events for decisions already made. No request URLs, provider/resource IDs, names, emails, credential tokens, headers, query/cursor/UID values, bodies, exception text or LLM text. Only the explicitly defined opaque diagnostic correlation tokens are allowed. Do not enable HTTP wire logging. A sink failure is best effort, bounded and nonrecursive, never blocks provider work indefinitely or affects authorization/retry outcome. This guarantees the new stream, not retroactive sanitization of every legacy log; existing exposures are explicit follow-ups in the audit.

#### Completion report contract

Emit one `attempt_summary` for each successful, failed or interrupted execution, plus one `work_summary` when admitted work actually terminates. A failed attempt with a scheduled retry has `work_terminal=false` and `retry_pending=true`; it is not a terminal work failure. The work summary aggregates all observed attempts and waits without counting attempt summaries twice. On abrupt process death no final report is guaranteed; prior heartbeats and recovered coverage explicitly remain incomplete.

Each summary is a single-line JSON object with `schema_version`, `event`, opaque work/run IDs, attempt number where applicable, outcome, sanitized failure classification/failed phase, `work_terminal`, `retry_pending`, UTC timestamp, process/build/coverage context, numeric `elapsed_ms`, phase rows and provider rows. Millisecond fields are nonnegative numbers or null with an unknown/partial/skipped coverage classification, never human-formatted strings. Phase rows have fixed names, invocation counts, inclusive/exclusive timing and outcome counts. Include queue/lock waits, actual HTTP backoff, application retry waits and unattributed time separately, identifying nested/overlapping values as nonadditive.

Provider rows always include Google Calendar and Todoist (including zero totals), with logical requests, HTTP attempts, completed/successful/failed/in-flight attempts, status/failure buckets, retry attempts, rate-limit responses, exhausted/recovered logical requests, `request_time_sum_ms`, max request duration and actual backoff. Attempt success means accepted HTTP status and successful required body/schema/command processing; a 2xx malformed body or rejected/ambiguous Sync command is not a successful operation. Preserve HTTP status and semantic outcomes separately. Each completed dispatch has one terminal success/failure classification; successes + failures + in-flight = attempts. Request-time sums include failed/retried attempts, exclude sleep and queue wait, and label partial in-flight duration/coverage separately. Slack delivery is a separate timed stage, not an implied count of all external APIs; weather/LLM/OAuth/CalDAV request counts remain outside coverage.

Render a compact multiline human report from exactly that same immutable summary snapshot, with the same correlation and event identifiers. Show overall duration and outcome first, then phase durations, wait/backoff breakdown, and provider rows such as `Todoist: X HTTP attempts (S successful, F failed); summed request time: Mm SS.sss s; rate limits: R; actual backoff: Mm SS.sss s`. Format numeric milliseconds as minutes/seconds without dropping precision; machine consumers use JSON, never parse this text. Label summed request time as nonadditive to wall time. Human and JSON representations are two views of one event, not two requests or runs. Include sample success/error/retry-pending outputs in operational documentation and test rendering against independently specified fixture values.

#### Rate-limit recovery episodes and optional dispatch detail

Maintain bounded counters only for active logical requests. If a logical request receives any recognized quota response, emit one `retry_recovery` summary when it succeeds, fails, exhausts its existing retry budget, or is interrupted. Include opaque logical token, provider/operation/phase/run/attempt, total attempts, rate-limit responses before the final outcome, first-rate-limit-to-terminal `recovery_elapsed_ms`, first-dispatch-to-terminal `logical_elapsed_ms`, summed attempt time, scheduled/actual HTTP backoff, final outcome/status/classification and exhaustion flag. No per-request history is retained. Run summaries aggregate recovered versus unrecovered requests and their rate limits/backoff; the episode itself supplies the causal link that run totals cannot establish. Existing retry events and live counters expose unresolved episodes before completion.

For a synthetic policy configured for four attempts, `429, 429, 429, 200` with 1/2/4-second sleeps and four 100 ms dispatches yields 4 attempts, 3 rate limits, 7,000 ms actual HTTP backoff, 400 ms request-time sum and 7,400 ms first-dispatch-to-terminal elapsed. Recovery from the first quota response is measured separately (7,300 ms with immediate classification in this fixture). An exhausted sequence is explicitly unrecovered. A later application execution is new logical workload: correlate through opaque work/attempt IDs but never claim its eventual success was a retry of that same HTTP request. Application retry waits remain separately reported.

Provide opt-in `request_start`/`request_end` DEBUG JSON events per application dispatch, disabled at normal INFO. Include opaque logical token and attempt ordinal, provider/fixed operation/phase, page kind, start timestamp, completion elapsed, numeric HTTP status when available, and allowlisted terminal outcome/failure class. Start/end pairing shows which call remains in flight; interrupted or crashed calls need not have an end. Apply the same privacy allowlist as INFO, never wire logging. Enabling DEBUG must neither change requests/retries nor accumulate a per-request in-memory history; INFO remains bounded and no per-call INFO event is added.

Recommended fixture: 40 verification candidates × 3 calendars × 2 identity query families = 240 initial one-page requests. Concurrent independent sync's 9 Google/4 Todoist requests belong only to sync. A second proposal adds 12 retries to the same 240 logical requests, yielding 252 attempts, with rate-limit/backoff buckets. A barrier after 12 checks validates live 12/40 and 72 attempts before completion. An independent three-page Todoist fixture retries page two: 3 logical, 2 continuation, 4 attempts, 1 retry. These distinguish high-volume loops, pagination and amplification without relying on elapsed time or matching implementation-generated expectations.

## Risks / Trade-offs

- [Snapshot/counter overhead or timer contention] → bounded aggregate state, no identities, no remote calls, timer independent of mutation locks and shared proposal scheduler; clean up on terminal paths/shutdown.
- [Concurrency refactor lands first] → bind scopes at its worker handoffs and immutable snapshot boundary; omit removed routed pre-plan sync. If logging lands first, preserve current reconciliation behavior. Neither proposal grants changes owned by the other.
- [Crash loses in-memory totals] → logs are incremental and attempts/segments explicitly bounded; no claim of durable all-time quota totals. Do not turn publication journal into a high-frequency metrics database.
- [Headers/status lost during body failure] → observe raw status before bounded consumption; maintain response/processing failure dimensions independently.
- [Audit reveals unsafe or leaky legacy behavior] → explicitly report it; do not silently fix behavior in this logging-only change.

## Migration Plan

Implementation requires a separate apply request. Add optional diagnostic metadata without altering existing journal state meanings; old journals remain readable. Validate entirely with local Spock/WireMock fixtures and concurrency barriers, then review sanitized example logs. Deployment, live probes and provider writes are not authorized by this proposal. Rollback removes diagnostic hooks/snapshots; no provider state or plan migration is necessary.

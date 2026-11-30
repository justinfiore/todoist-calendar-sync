# Design

## Context

See `proposal.md` for motivation and `contention-audit.md` for the daemon-wide audit, baseline references, confirmation levels and prioritized dispositions. The known mutation monitor is only one source of contention: callbacks and scheduled workers also stay occupied through synchronous work. Both independent sync directions share `RoutedSyncCycle` and the application writer lease. The existing routed apply path invokes `RoutedPlanningInputs.requireSource` with fresh provider inputs under that lease before new dependent writes.

The current `RoutedPlanningInputs.prepare` mixes local store reads with remote exact-resource/UID checks, and `preview` fetches tasks twice in routed mode. Simply deleting an outer `synchronized` block would permit mixed local snapshots and leave executor starvation and conversation races intact.

## Goals / Non-Goals

**Goals:**
- Isolate informational replies and routed proposal-only work from sync execution capacity.
- Permit both sync directions to finish eligible edits while proposal input gathering, computation or Slack delivery is deliberately stalled.
- Capture a consistent local baseline without holding a writer lease across proposal reads; tolerate freshness lag without interpreting ambiguous state as safe.
- Preserve authorization, exact AI confirmation, proposal identity, mode gates, durable publication recovery and serialization of conflicting writes.

**Non-Goals:**
- Concurrent conflicting writes, per-resource journal partitioning, forced catch-up before proposal generation, or atomic snapshots across remote providers.
- Parallelizing forward and reverse operations inside a sync cycle; guaranteeing progress when the active writer, shared credentials, disk or provider itself is unavailable.
- Changing legacy non-routed writeback cadence/authority, calendar occurrence policy, optimizer policy or scheduled duplicate-publication recovery.
- General HTTP retry/deadline, credential, lifecycle batching, outbox or storage redesign. Those audit follow-ups require separate evidence and scope.

## Decisions

### 1. Reserve a narrow informational callback lane

In `SlackSocketModeMessagingSurface.admit`, select capacity using normalized `MessagingEvent.isCommand()` and the same trimmed, case-insensitive first-token semantics as `handleCommand`: only `status`, `help`, and empty command text qualify. Both slash commands and normalized mentions qualify; thread replies, unknown verbs, all feedback and all work commands remain on the original single-worker lane. This avoids competing feedback parsers or speculative authorization in the transport.

Each lane has one worker, `event_queue_capacity` queued slots (existing default 100), AbortPolicy and the current bounded callback retry behavior. Capacity is independent: a full work lane cannot consume informational slots. Both invoke the same daemon handler, filtering, durable event claims and delivery idempotency. Admission ack still means only accepted, with existing busy responses on refusal. The existing callback executor injection remains the work-lane seam; add an optional informational-executor seam without breaking existing callers.

Informational commands skip optional `safeStatus`/clear-status calls, which can otherwise spend a Slack timeout before useful output. They still use existing command root/result correlation and normal reply delivery. Keep long-work status behavior. Alternatives rejected: a larger undifferentiated pool can fill with lock waiters; a priority queue cannot preempt its occupied worker; treating arbitrary configured thread feedback as read-only risks bypassing confirmation state.

### 2. Isolate scheduled proposal occupancy, not just lock ownership

Keep the default calendar timer's short wall-clock admission role. Add one bounded single-worker scheduled-proposal executor; its queue holds at most one admitted item per configured run, with capacity equal to at least one and otherwise the number of runs. Reserve the existing run guard before submitting, not when the worker finally starts. Preserve calendar occurrence journaling, same-run retry barriers and manual-trigger coalescing; overload retains durable calendar work or one pending manual/interval flag, never caller-runs or an unbounded backlog.

Interval/calendar/retry scheduler callbacks only admit/coalesce/dispatch proposals. They do not fetch, compute, send or wait for proposal completion. Existing sync and lifecycle jobs retain scheduler capacity and their serialized writer path. Slack work callbacks may execute their own reserved proposal directly on the already separate work lane; a manual call must not hold a scheduler worker waiting for the proposal executor. This adds only one proposal worker, not a per-run pool.

On completion, release reservation and request the existing pending/calendar evaluation path. Coalesce an interval retry and regular tick to one live retry/admission per run, respecting backoff rather than allowing a duplicate retry timer chain. Startup recovery must not replay long feedback inline on a clock/sync worker: finish publication recovery, release locks, and dispatch retained event payloads through bounded work dispatch. Claim on execution; failed admission leaves durable payload recoverable.

### 3. Remove routed pre-plan catch-up; preserve conflict barriers

For routed interval/manual and calendar-occurrence proposals, remove `pollCalendarWriteback` from the pre-plan path. `syncNow`/`safeSyncPoll` remain the independent forward/reverse authority and cadence; preview and replan do not acquire sync authority. Proposals read current provider evidence against a consistent current durable baseline, not necessarily a just-completed sync tick.

This does **not** mean relaxing `RoutedPlanningInputs` checks. Pending or unknown sync operations, verified-but-uncommitted replacements, cancellation, schedule/membership/occurrence drift and routing mismatch still withhold the proposal. Report a retryable/reconciliation-needed result and let independent sync proceed; do not silently accept mixed evidence, synthesize membership, or perform catch-up from the proposal worker. Existing calendar retry retains its occurrence; manual callers get an actionable retry response.

Preserve non-routed pre-plan writeback and its existing lock path because `planner.sync.enabled` requires routing and is not its replacement. Preserve lifecycle's pre-sync because it precedes actual lifecycle mutation rather than informational planning. This compatibility boundary is deliberate, not a claim that legacy pre-plan contention is fixed.

### 4. Capture local state briefly, gather remotely unlocked, compute from captured values

Separate routed preview into input capture, preparation/computation and immutable plan persistence using existing orchestrator ownership. Fetch one task inventory for eligibility, project names and routed preparation rather than mixing two independent inventories. Add a focused local planning-state snapshot operation to `ApplicationStateStore`, reused by `RoutedPlanningInputs`; do not create a general caching framework.

Capture protocol:
1. Under short daemon coordination and the existing application writer lease, deep-copy relevant projections, sync-operation/commit evidence, migration authority and policy/routing identity. Check pending barriers. Retain an equality token derived from this complete local planning state. No remote reads or plan computation occur here. Use the existing fail-fast writer lease; an occupied writer yields retryable capture, not remote work while waiting under the monitor.
2. Release coordination. Gather tasks/projects, ranged events and required exact-resource/UID evidence. Validate them against the captured immutable local state; `RoutedPlanningInputs` must not reread mutable stores halfway through preparation. Keep all existing drift/ownership checks. Provider reads are not an atomic distributed snapshot, so inconsistency fails closed; apply-time fresh validation remains final.
3. Briefly reacquire coordination/lease and compare the local state token, pending barriers and proposal reservation identity. If changed, discard the entire mixed capture and retry **once**; a second race returns retryable. Compare relevant durable state, not merely last-sync timestamps, runtime status or a cursor. No new persistent epoch/schema is required.
4. Compute availability, optional weather and scheduling, render and persist the immutable plan from captured inputs outside the lock. State may change after capture acceptance; that is allowed. Do not rebase/recompute endlessly on every sync tick. Retain the exact captured `routedSource` in the plan for live `requireSource` validation on apply.

A shared read/write lock held across remote input gathering was rejected: it merely renames the original sync blockage. A stale local cache alone was rejected: source validation still needs authoritative provider evidence. Automatic full reconciliation on mismatch was rejected: it recreates contention and gives proposal work unwanted mutation responsibility.

### 5. Reserve proposal identity, send unlocked, finalize conditionally

Apply this protocol to routed manual/interval/calendar proposals, deterministic thread replans, exact confirmed-AI previews and Deadline successors; an outer feedback `synchronized` must not accidentally retain the lock through these stages.

- **Reserve:** under short daemon coordination, bind run, predecessor channel/thread/plan/proposal/iteration and event or calendar occurrence. Use the existing per-run guards and journal/confirmation intents; all same-run proposal paths participate. For revisions, persist the existing fail-closed `PUBLISHING_REVISION` or `PUBLISHING_DEADLINE_REVISION` barrier before exposing a successor. Preserve exact AI confirmation intent before inference/preview, and recheck its actor, expiry, plan/input/content binding on acceptance.
- **Prepare:** gather/compute/persist outside the monitor as above. For numbered Deadline feedback, interpretation and read-only preflight may run unlocked, but reacquire writer coordination and revalidate exact conversation, task and policy binding before the authorized write batch. Keep all provider writes and verification serialized. Once its durable write receipt exists, successor preparation and result/proposal sends no longer need the writer lock. Never interpret completion of those writes as calendar-plan approval.
- **Prepare publication:** briefly validate reservation and persist exact calendar message/plan identity with existing PREPARED payload hash. Thread revisions keep their publishing barriers. Leave the lock before `surface.publishProposal`/`publishScheduledProposal`, Deadline result delivery and non-authoritative approval/safe-apply result sends. Preserve result-before-successor order without holding writer exclusion during either Slack call.
- **Finalize:** on confirmed receipt, briefly recheck reservation/predecessor identity, closure state and exact receipt/message bindings before conversation activation and same-run supersession. A competing terminal transition or shutdown must not be overwritten with an old `ACTIVE` record. An unfinalizable delivered message remains non-authoritative and follows existing recovery/fail-closed behavior; do not invent a thread or resend an unrelated payload.
- **Recovery:** calendar retries reuse the exact durable plan/message/key even if inputs later changed; their proposals can now be stale, never automatically applicable. Preserve uncertain scheduled-publication retry policy and selected-thread authority. Do not silently expand that exception to ordinary replies/manual revision sends. Dispatch retained events only after finalization and lock release.

Sync edits during computation/delivery do not cancel an otherwise reserved informational proposal. Approval still enters the daemon writer path and `withReconciledMutation`, then routed `requireSource` rereads source under the application lease; changed task/occurrence/duration, policy/routing, projections or input evidence refuse before dependent writes. Keep the whole approved/safe/Deadline/lifecycle mutation protocol serialized, not only its final HTTP call. Existing approval-required, protected safe-only and fully-automated refusal rules remain unchanged.

### 6. Extend shutdown ownership to new work

Stop admission on both callback lanes and scheduled proposal dispatch before draining. Track active proposal workers as well as events/AI/scheduler tasks, reject late capture/publication finalization after closure, and retain journal ownership until any entered worker that might send or persist has actually finished. Avoid awaiting an executor from its own worker on fatal shutdown. Keep configured bounded drain/interrupt behavior; do not release ownership just because a bounded wait expired.

## Acceptance and verification design

Use existing `SmartPlannerDaemonSpec`, injected Slack transport/SDK handlers, routed fake providers or existing WireMock fixtures in `sync/ProjectionMembershipE2ESpec` and `ProductionPlannerOrchestratorIntegrationSpec`. No production data or live tokens. Use latches/barriers, failure-safe cleanup and bounded waits; no test that releases a blocker before asserting progress and no sleep-only timing assertions.

1. **Ack versus usable response:** enter sync and hold its write lock; submit approval through real surface admission so its worker waits. Submit slash and mention status/help. Assert SDK accepted ack under three seconds **separately**, then inspect actual `chat.postMessage` result text/key/channel/thread before releasing either blocker. A root "handling" post or status indicator fails the result assertion. Repeat with a blocked replan and ordinary AI event. Verify zero provider writes by informational commands.
2. **Queue isolation and optional-status stall:** fill active+queued work capacity, show overload for another work event but usable control result. Fill the control lane independently and check refusal. Make `assistant.threads.setStatus` stall while normal posts work; informational commands must still answer. Cover mixed case/whitespace, empty command, thread-feedback lookalikes, bot/wrong channel/actor, duplicate IDs and released handler retry.
3. **Proposal stages versus real two-way sync:** seed asymmetric owned task/event pairs A and B with verified common baselines. Stall only the proposal's task/exact-resource read, then separately computation/weather, then proposal Slack send. While each is held, edit A in Todoist (09:00/30 min → 13:10/45 min) and B in calendar (10:00/60 min → 15:20/80 min); run the scheduled sync tick. Assert calendar A and Todoist B reach those exact new values and journal/projection commits verify **before** releasing the proposal. Use distinct resources to avoid testing a legitimate same-resource conflict. Cover interval and calendar scheduled paths, manual plan, deterministic replan and confirmed-AI/Deadline successor paths; reuse fixture setup and parameterize stage/path coverage rather than clone whole suites.
4. **Executor saturation:** configure two planning runs (shared pool size two), stall scheduled proposal work and admit the second run; trigger scheduled sync/lifecycle admission on the real scheduler. Assert sync's provider operations complete while proposals remain unfinished, one queued reservation per run, bounded rejection/coalescing, and calendar due evaluation still runs. This must fail a lock-only fix even if `syncNow()` called directly on a test thread would pass.
5. **Capture race/barriers:** mutate relevant projection/journal state during the first remote gather; assert first capture is discarded, second captures the new coherent source. Mutate on both attempts to require retryable termination, not unbounded retry. Pending/unknown and verified-uncommitted operations still withhold unsafe proposals. A clean current baseline must generate without a pre-plan sync call; retain a legacy test for its existing writeback-before-planning behavior.
6. **Stale approval:** after a capture is accepted, let each direction's edit complete while computation or Slack delivery is held; then finish delivery and send an exact authorized approval in `approval_required`. Assert a stale refusal/receipt, zero **additional plan-dependent** writes, and both providers still contain the edited Due/duration. Also test a manual edit not yet mirrored. Control case with unchanged exact inputs must apply under existing policy. Do not confuse the legitimate earlier sync writes with forbidden stale-plan writes.
7. **Transition and writer safety:** race same-run plan/replan/approval, confirmed-AI duplication, supersession and delivery completion; no obsolete activation or two successors. Stall an active sync/apply write and verify a second conflicting writer does not overlap. Keep partial/unknown receipt, expired confirmation, safe-only protection, mode refusal and scheduled exact-payload restart tests. Stall recovery-event inference and show it holds neither writer lock nor sync worker.
8. **Close/fatal:** close while both callback lanes and proposal work are active/queued; assert new admissions refused, no late activation/write, bounded draining and ownership retained until entered senders finish. Include startup recovery and fatal shutdown from a worker to expose self-wait or missed-worker tracking.

Report monotonic ack latency, final-reply arrival and sync verified-completion relative to held barriers as separate evidence. A healthy injected transport should produce a usable control response within a two-second test wait while the work latch remains closed; the invariant is completion-before-release, not a production two-second SLO. Production guarantee excludes Slack outage/rate limits, auth refresh failure, filesystem stalls and actual conflicting writer I/O. No benchmark claims are made by this proposal.

## Risks / Trade-offs

- **Source capture races:** one bounded retry can refuse during heavy mutation → keep retries actionable and scheduled backoff, do not stall sync or weaken checks.
- **Source freshness:** a delivered proposal can already be stale → preserve exact source in immutable plan and fail closed at apply; no freshness claim based only on delivery time.
- **Cross-lane replies:** informational commands can overtake earlier work and see transitional state → describe current readiness/activity without promising a globally atomic snapshot; do not reorder feedback actions.
- **New execution capacity:** two callback lanes and one scheduled proposal worker add threads/queued work → explicit bounds and per-run reservation; no new generic work framework or per-provider pools.
- **Residual serialization:** active writes, refresh locks, disk and provider quotas can still block → retain for correctness and list follow-ups in audit rather than claim all application work is nonblocking.
- **Publication crash windows:** sends cannot be atomic with local state → retain existing barriers, exact prepared calendar payloads and non-authoritative uncorrelated threads.

## Migration Plan

Planning only in this change draft. Implementation needs a separate apply request. No production state or credentials are inputs. No persistent schema/config migration is intended: capture tokens and reservations are process-local, with existing journal/confirmation/publishing states providing durable recovery. Update operator docs on per-lane queue capacity and removal of routed pre-plan catch-up. Run targeted tests then full `:app:test` and strict OpenSpec validation before review. Deployment is separately authorized. Rollback uses the previous application with existing state formats; preserve journal and receipt files, accepting the old contention behavior without replaying writes.

# Keep Todoist Calendar Sync Responsive

## Why

Slack Socket Mode acknowledges queue admission promptly, but its single callback worker can then wait behind sync, approval or replanning, preventing later `status` and `help` commands from producing usable replies. Proposal input gathering, computation and Slack delivery also hold the shared daemon lock and delay two-way sync unnecessarily; a proposal may use the current verified sync baseline without forcing full catch-up first.

## What Changes

- Give explicit Slack slash-command and app-mention `status`/`help` requests (including empty commands that already mean help) their own bounded, single-worker callback lane. Keep every other event on the existing bounded, single-worker work lane.
- Keep the same daemon authorization, event claims, deduplication, command parsing and reply delivery on both lanes; classification selects execution capacity, never authority.
- Preserve prompt admission acknowledgement and explicit overload refusal per lane. A full work lane must not consume the reserved control lane; no unbounded executor or inline fallback.
- Verify actual status/help result delivery while earlier work remains blocked, separately from the acknowledgement and working indicator.
- Isolate scheduled proposal work on a bounded worker so slow proposals cannot saturate the sync/lifecycle scheduler even after lock narrowing. Keep timers admission-only, coalesce retries and dispatch recovered feedback outside writer critical sections. Skip optional working-status I/O for informational commands.
- For routed two-way sync, narrow proposal coordination to consistent local baseline capture and durable conversation/publication transitions. Gather provider inputs, compute/persist immutable plans and send Slack proposals outside the shared daemon mutation lock, allowing both sync directions to continue.
- Make routed snapshot admission genuinely fail-fast: use one try-acquirable daemon mutation lock, then the existing fail-fast application writer lease, for initial capture and post-gather validation. Proposal reservation must not wait on that lock before capture. An occupied lock returns retryable without spinning or an immediate retry loop; actual conflicting writers retain blocking daemon acquisition and full write serialization.
- Remove unconditional routed daemon pre-plan `pollCalendarWriteback` from interval/manual planning and calendar-occurrence preparation. Use independent sync cadence and fail closed on unresolved operations or inconsistent inputs rather than forcing catch-up or ignoring conflicts. Preserve legacy non-routed writeback behavior, which lacks that independent sync authority.
- Preserve serialized conflicting writes, exact approval-required semantics and live stale-source validation at apply. Bound input-capture retries; retain per-run reservations and exact publication recovery so unlocked work cannot reactivate an obsolete conversation.
- Include a daemon-wide contention audit covering locks/hold scopes, worker queues, scheduler saturation, synchronous provider/AI/credential I/O, retries, recovery and shutdown. Prioritize the above fixes; defer resource-keyed writers, lifecycle batching and provider/storage redesign with explicit safety rationale and unmeasured limits.
- Extend existing `RunDiagnostics` JSON with lock wait/acquire/refusal/release events, captured owner and work correlation, separate monotonic wait/hold durations, and live held/waiting-lock snapshots. Cover material daemon, application-writer, local-store, credential and lifecycle ownership without weakening those locks. Bound diagnostic overhead, expose incomplete/dropped coverage, and keep sink I/O out of critical sections.
- Keep ordinary revision preparation process-local until inputs are prepared and the exact predecessor is revalidated; persist its publishing barrier only before sending. Retryable pre-send contention must not strand a conversation, while Deadline's post-write barrier and uncertain-send safety remain intact.
- Retry retained recovery payloads through a bounded, coalesced drain on work completion, with duplicate-admission protection and backed-off retries, so queue rejection does not require another publication or restart.
- Apply bounded nonblocking diagnostic dispatch to existing run/phase/progress/request/retry/summary emissions and human output as well as lock records; isolate heartbeat scheduling from sink I/O so existing logging cannot defeat fail-fast admission or timely unlock.

## Capabilities

### New Capabilities

- `slack-command-responsiveness`: Reserved bounded execution for informational Slack commands, admission versus response semantics, and preservation of existing safety/lifecycle behavior under contention.

### Modified Capabilities

- `planner-schedule-sync`: Add concurrent proposal preparation/publication using a consistent current baseline, without a mandatory pre-plan sync cycle, while retaining conflict barriers and stale-plan rejection. Existing mirroring policy and apply authority remain unchanged.

The daemon command contract currently resides in the unarchived `planner-integration` change, not a main capability. The new Slack capability strengthens that contract without editing another change or duplicating its full requirements.

## Impact

- Implementation owners: `SlackSocketModeMessagingSurface`, `SmartPlannerDaemon`, proposal preparation in `ProductionPlannerOrchestrator`/`RoutedPlanningInputs`, and short consistent-read support in `ApplicationStateStore`. Reuse existing writer leases, exact-source apply validation and calendar publication journal.
- Logging owners: extend `observability/RunDiagnostics` and instrument the material lock boundaries listed in design decision 7. Reuse its run/work/phase envelope and privacy rules; introduce a versioned lock payload rather than a second run-diagnostics system. Document field semantics and coverage for operators.
- Extend hermetic daemon and routed-sync tests with deliberately stalled proposal reads/computation/delivery, observable writes in both directions, admission versus final-response assertions, and stale approval rejection after an intervening edit. Document the two queues and current-baseline planning semantics.
- Audit details and source citations: `contention-audit.md`; concrete architecture, scope limits and acceptance matrix: `design.md`.
- No new dependency, provider API, persistent schema, optimization policy, sync cadence, or production configuration change. Reuse `event_queue_capacity` as each callback lane's bound (at most twice that bound queued, two active workers); add one bounded scheduled-proposal worker with at most one queued reservation per run.
- Planning-only baseline: fetched `origin/master` at `6398bffd849d07b84d2b53682df049b1095e1c0c`. No Nextcloud rollout workspace, private production state, deployment, or live provider experiment is an input or deliverable.
- Rebased onto `origin/master` at `69944d0cd4254bb0ee4db28d3633b47603b046a3` before adding the logging contract. The contention audit retains its explicitly identified original source baseline; the new diagnostics design builds on the rebased `RunDiagnostics`, not an assumption that its current aggregate lock-wait buckets already identify owners or hold intervals.

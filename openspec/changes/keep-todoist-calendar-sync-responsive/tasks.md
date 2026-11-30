# Tasks

## 1. Informational Slack capacity

- [ ] 1.1 Extend existing surface/daemon tests in `SmartPlannerDaemonSpec` to hold a real admitted work callback behind sync, then assert SDK acknowledgement separately from substantive slash/mention status/help delivery before releasing the blocker; verify the regression fails on the single-worker baseline.
- [ ] 1.2 Add the independent bounded informational lane in `SlackSocketModeMessagingSurface` and skip optional working-status I/O for informational commands in `SmartPlannerDaemon`; verify overload isolation, both lanes full/closed, mixed-case/empty command routing, feedback lookalikes, actor/channel/bot checks, duplicate claims and internal handler retry in the existing suite.
- [ ] 1.3 Update existing operator messaging documentation with admission-versus-response semantics, per-lane `event_queue_capacity` and healthy-dependency limits; verify examples match actual command parsing and overload replies.

## 2. Consistent proposal capture without forced routed sync

- [ ] 2.1 Add short immutable local planning-state capture/equality comparison in `ApplicationStateStore` and thread the snapshot through `RoutedPlanningInputs` preparation without mutable store rereads; verify capture coherence, pending/unknown/verified-uncommitted barriers and no held writer lease during stalled remote reads using existing store/integration fixtures.
- [ ] 2.2 Split routed preview capture from unlocked gathering/computation/persistence in `ProductionPlannerOrchestrator`, using one task inventory, complete captured source identity and one capture retry; verify a first mutation race recaptures and a second terminates retryably while unchanged inputs preserve proposal/apply behavior.
- [ ] 2.3 Remove routed pre-plan `pollCalendarWriteback` in daemon initial and calendar preparation paths while preserving legacy non-routed writeback and lifecycle pre-sync; verify clean-baseline planning makes no pre-plan sync request, mismatched source fails closed and the existing legacy writeback-before-planning test still passes. Update planning/sync documentation to explain current-baseline proposals and possible immediate staleness.

## 3. Proposal state transitions and delivery outside writer exclusion

- [ ] 3.1 Replace routed long run/replan critical sections in `SmartPlannerDaemon` with per-run reservation, unlocked preparation/send and conditional finalization; verify manual, interval, calendar and deterministic thread-replan proposal paths allow both sync directions to verify asymmetric edits while gather/computation/Slack delivery is held.
- [ ] 3.2 Split confirmed-AI and numbered Deadline read-only interpretation/successor work from serialized exact-intent acceptance and authorized write batches, preserving receipt and result-before-successor order; verify stalled inference/successor delivery permits sync, and duplicate/expired/stale confirmations and changed task/policy bindings cannot write or publish a second successor.
- [ ] 3.3 Move approval/safe-apply outcome sends outside writer critical sections after durable result persistence; verify a stalled result reply does not block sync while the actual guarded apply batch remains serialized and retains mode/safe-only protection.
- [ ] 3.4 Preserve exact prepared calendar payload, receipt/thread selection, fail-closed revision states and conditional same-run supersession across unlocked sends; verify current restart/uncertain-delivery tests, terminal-state-versus-finalization races and same-run plan/replan/approval contention produce no obsolete activation or uncorrelated approval authority. Document the retained recovery limits.

## 4. Worker occupancy, retry admission and recovery

- [ ] 4.1 Add one bounded scheduled-proposal worker and make interval/calendar/retry scheduler callbacks admission-only with reservation before enqueue and per-run retry coalescing; verify scheduled sync completes with two due stalled proposal runs, bounded queue/coalescing and no inline execution on overload, using the real scheduler rather than direct test-thread `syncNow` alone.
- [ ] 4.2 Dispatch recoverable inbound payloads only after receipt finalization and all writer locks are released, using bounded work dispatch that leaves unadmitted payloads recoverable; verify stalled recovered inference does not occupy sync/timer execution and duplicate event claims remain safe across restart.
- [ ] 4.3 Extend close/fatal ownership accounting to informational and proposal workers, avoiding self-await and refusing late commits; verify active/queued-lane shutdown, startup recovery and interrupted senders retain ownership until all entered workers finish. Document added worker/queue bounds alongside existing daemon lifecycle guidance.

## 5. Combined concurrency and safety acceptance

- [ ] 5.1 Complete the design's asymmetric forward/reverse stale-approval scenarios in routed integration fixtures: accept capture, stall computation/delivery, mirror intervening edits, then deliver and approve the exact old proposal; verify stale refusal, zero additional plan-dependent writes and preserved Due/durations, plus an unchanged-source positive apply control and an unmirrored edit case.
- [ ] 5.2 Run combined targeted daemon, orchestrator, routed-sync, application-state and existing guarded-apply tests, then `./gradlew :app:test`; record actual commands/results and separate ack timing, substantive response and verified sync-before-release evidence. Preserve pending/unknown writer barriers, mode refusal and write serialization controls.
- [ ] 5.3 Reconcile the delivered behavior against `contention-audit.md` P0 rows and explicit follow-ups, verify operator docs do not promise progress through an unavailable provider/credential/disk or an active conflicting writer, and run `openspec validate keep-todoist-calendar-sync-responsive --strict` plus `git diff --check` before implementation review.

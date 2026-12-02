# Tasks

## 1. Integrate the proposal capture boundary

- [ ] 1.1 Integrate PR #29's immutable local capture/acceptance, single routed task inventory and reserved proposal worker into `ProductionPlannerOrchestrator`/`RoutedPlanningInputs`; verify existing routed membership and orchestrator tests retain source equality, pending barriers and deterministic placements, and a stalled read does not hold the writer lease.
- [ ] 1.2 Define generation identity and dependency serialization within proposal state ownership, including predecessor, principal, full effective config and exact build compatibility; verify identity-change cases refuse reuse while same-principal credential refresh does not, and document version/rollback policy beside recovery operator guidance.

## 2. Land bounded durable sidecar storage

- [ ] 2.1 Add a proposal-specific store beside deliveries with immutable segments, checksum references, force/atomic replacement/directory durability and existing exclusive daemon ownership; verify restart at each storage transition uses only fully committed units, and malformed sidecar data never becomes publication authority.
- [ ] 2.2 Enforce design byte/file/segment/input ceilings, permissions and bounded orphan/expired/terminal cleanup; verify disk-full, oversized input, interrupted cleanup and duplicate owner cases preserve admissions, receipts and referenced plans, with no fast identical-capacity/OOM retry loop.
- [ ] 2.3 Add parent-directory durability for calendar journal PREPARED replacement and force/directory durability for its referenced plan bytes without schema changes; extend journal/plan persistence tests with failure injection and document persistent-volume/filesystem prerequisites and limits of process-kill evidence.

## 3. Expose resumable Google reads with independent coverage

- [ ] 3.1 Expose bounded page continuation for range and both identity lookup branches without changing ordinary read/write callers; extend `GoogleCalendarApiGatewayWireMockSpec`/routed gateway tests for exact query identity, empty intermediate pages, cumulative limits, duplicate physical matches and collision refusal after restart midway through private-UID pagination.
- [ ] 3.2 Add proposal-owned full-scope bootstrap/change-anchor reads including every configured calendar, tombstones and recurring masters, with supported sync-token query shape; verify page resume, final-token requirement, 410, missing/deleted minimal payloads and bounds, and prove sync cursors/inboxes remain untouched and unconfigured calendars receive no calls.
- [ ] 3.3 Implement complete empty-sweep reuse gating and explicit fresh-preview fallback when coverage cannot be established; verify new out-of-range cross-calendar collision, blocker edit, deletion, interrupted proof sweep and expired page token cause the specified invalidation/restart, and document the added cold bootstrap cost.

## 4. Checkpoint input preparation and completed plans

- [ ] 4.1 Gather one complete bounded Todoist task/project inventory for eligibility and routed preparation, recollect and compare on restart; extend orchestrator/provider fixtures for Due/native-duration/recurrence/project/removal changes and partial pages, proving no raw cursor is mistaken for an unchanged snapshot.
- [ ] 4.2 Save ranged pages, exact out-of-range reads and completed projection-verification units with stable worklist/dependency bindings; verify completed units skip their Google calls only after local/task/Calendar gates, both identity branches remain required, and coverage/retained/blocker reductions reproduce unchanged source evidence.
- [ ] 4.3 Persist INPUTS_ACCEPTED and PLAN_READY boundaries, bounded accepted inputs, forecast/fallback expiry and reserved plan identity; verify OOM/SIGKILL during scheduling resumes validated inputs without redoing safe Google units, stale weather reruns only dependent computation, and orphan plans cannot become implicit prior plans or publish without binding.
- [ ] 4.4 Implement non-sliding 15-minute age, range/clock/build/config/principal/predecessor invalidation and one fresh-generation retry per dispatch; verify both sides of the age boundary, every dependency change and repeated local races preserve the occurrence/key and yield existing scheduled backoff rather than an unbounded loop.

## 5. Wire scheduled recovery without changing authority

- [ ] 5.1 Wire `executeCalendarWork` to sidecar stages before the existing PREPARED handoff and preserve receipt-first recovery thereafter; extend `SmartPlannerDaemonSpec` for crashes before/after PREPARED, unknown send, ledger receipt, supersession and terminal watermark, including expired/missing/incompatible sidecars and edited/removed schedule revisions.
- [ ] 5.2 Preserve exact fresh `requireSource`/apply, approval-required, protected safe-only and confirmed-AI/Deadline boundaries; verify unchanged reviewed input still applies, both provider edit directions after capture refuse before new dependent writes, and checkpoint data is never used as apply-time evidence.
- [ ] 5.3 Integrate shutdown/retry ownership and PR #29 reservation checks without long writer exclusion, routed catch-up or sync executor occupation; use barrier tests to verify both sync directions commit before releasing stalled proposal read/disk/compute/send, and late closed/superseded work cannot activate a conversation.
- [ ] 5.4 Connect recovery outcomes and actual-versus-avoided request accounting to the separate logging proposal's eventual correlation/transport hooks; verify validation/retry/startup/overlapping-sync requests are correctly separated and totals include them, with sanitized operational output and protected snapshot permissions. Document operator recovery, capacity errors and fresh-preview fallback in existing daemon guidance.

## 6. Prove combined crash and request-volume behavior

- [ ] 6.1 Run the design's child-JVM crash matrix with SIGKILL, constrained-heap OOM, SIGTERM/deploy and simulated lost unforced directory entries; verify committed progress across restarts on the same persistent volume and report host-crash simulation separately from process-termination evidence.
- [ ] 6.2 Run the three-calendar/100-projection fixture against equivalent fresh-gather control: after 60 committed units, verify 360 identity plus four range requests avoided, 251 continuation versus 609 fresh-gather requests under stated no-retry assumptions, and independently reconcile all bootstrap/proof/Todoist/startup/sync traffic. Repeat with intervening edits and assert invalidated units claim zero avoided reads.
- [ ] 6.3 Run targeted daemon/journal/plan/orchestrator/Google/routed membership/apply suites and full `./gradlew :app:test`; run `openspec validate checkpoint-smartplanner-proposal-generation --strict` and `git diff --check`, recording actual results without presenting planned savings or crash cases as already measured.
- [ ] 6.4 Exercise rollback on the same fixture state: old binary ignores unprepared sidecars but recovers existing PREPARED publication exactly; verify receipts/admissions survive and the compatible new binary safely reclaims sidecars, then review operator instructions against those observed outcomes before requesting deployment authorization.

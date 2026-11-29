# Tasks

This checklist describes future implementation of confirmed owner decisions D1–D7, not implementation authorized by the proposal revision request. Obtain a separate apply request before starting. All implementation boxes are intentionally open.

## 1. Reconcile integration contracts

- [ ] 1.1 Reconcile implementation boundaries with confirmed D1–D7 in `design.md` and verify strict OpenSpec validation before apply; do not reopen confirmed decisions as implementation approval gates.
- [ ] 1.2 Reconcile the unarchived recurrence/Deadline contracts, including same-occurrence drift handling, without changing another thread's work implicitly; document enabled lifecycle authority and verify current Deadline preservation, January-10-to-February-5 advancement, changed native rule to the 10th, and unonboarded controls without offsets.
- [ ] 1.3 Integrate or explicitly depend on delivered shared duration-label work; verify native 45 over `t1`, `t1` = 60, `t2` = 120, no recognized label = 30 and approved configured minute labels. Leave multiple-label/configuration edge cases in that work; do not add a second date-only parser or new owner decision gate.

## 2. Preserve preference and normal planning authority

- [ ] 2.1 Extend task normalization and portable per-occurrence provenance to distinguish user preferred civil date from planner-authored timed Due; extend `TaskSpec` and persistence/recovery coverage to verify original preference survives conversion, restart and state reconstruction, while reconciled user edits replace it and conflicting/unknown metadata withholds mutation.
- [ ] 2.2 Carry the approved preference/representation policy through `PlanStore`, task-copy/override paths, source/hash and approval validation; verify persisted round trips preserve date and timezone and an old plan or changed native/effective duration, Deadline mode, Due, manual status, recurrence or projection revision cannot authorize conversion.
- [ ] 2.3 Document preference provenance and guarded suffix writes in the existing planner documentation; verify preview identifies original date, duration/source, proposed interval, effective Deadline and normal mode authority without claiming that native Deadline stores preference or requiring extra conversion confirmation.

## 3. Represent date markers without consuming capacity

- [ ] 3.1 Extend versioned `ProjectionMetadata`, `CalendarEvent` and `RoutedProjections` for the approved date-marker/work distinction and provider nonbusy semantics; extend round-trip/domain tests to verify one-day display geometry, exact finite work intervals, portable occurrence identity, links and fail-closed unknown schema behavior.
- [ ] 3.2 Add Google and CalDAV serialization/readback/postcondition support for nonbusy date markers and busy timed replacements; extend existing gateway WireMock tests to verify date/dateTime or VALUE=DATE transitions, transparency/TRANSP, exclusive end date, preserved raw fields and version conflicts, including DST local days.
- [ ] 3.3 Update both owned-projection and no-projection fallback paths in `RoutedPlanningInputs`; extend routed planning tests to verify ordinary/manual/excluded date-only tasks do not block a day, manual timed tasks retain finite capacity, genuine all-day hard/soft/informational roles remain unchanged, and uncertain lookalike events never gain marker authority.
- [ ] 3.4 Update sync/operator documentation with marker visibility/free-busy meaning; verify rendered provider payload examples do not invent 09:00 work or equate every all-day event with free capacity.

## 4. Schedule finite work with a date preference

- [ ] 4.1 Implement the approved date preference in `PlanScorer`/`DeterministicScheduler` candidate generation and comparison, including per-member starts for focus groups; extend existing scheduler tests so an equally feasible later preferred day beats an earlier alternative, blocked preferred dates allow earlier/later work, tie behavior is deterministic, and dates outside the horizon do not reject all work.
- [ ] 4.2 Add Deadline/control regressions in the existing scheduling suite: verify Thursday hard Deadline beats Friday Due, infeasible hard work reports risk instead of lateness, late soft work remains eligible, no-Deadline tasks stay unconstrained by Due, urgency protects capacity, and genuine all-day blockers/frozen/manual work cannot be displaced by preference.
- [ ] 4.3 Add local-date and explanation coverage and update planner documentation; verify America/New_York spring-forward/fall-back dates use civil-day preference, off-date work is not mislabeled as a Deadline miss, and preview reports finite duration/source without remote writes.
- [ ] 4.4 Extend eligibility, candidate filtering, planning inputs and apply protection for otherwise eligible manual date-only tasks: verify the entire selected interval fits within that civil date, no fit/past date remains unscheduled, other exclusion rules still apply, the manual label survives, and later timed placement remains protected, including group-member handling.

## 5. Guard conversion, sync and recurring lifecycle

- [ ] 5.1 Extend `RoutedPlanApplication`/`GuardedScheduleUpdate` only for proof-bound mode-authorized date-only conversion; verify normal approval-required behavior, automatic conversion when existing safety gates permit, no extra first-conversion confirmation, preview/sync-only boundaries, fresh preflight, finite replacement and unchanged native duration/Deadline/non-Due fields/human text.
- [ ] 5.2 Reuse the shared guarded recurring operation for date-only conversion; extend recurrence/apply tests for exact opaque tuple preservation, explicit-null versus missing timezone, incomplete-tuple rejection, bounded saved-tuple repair, native advancement during write and unchanged completed count, proving no datetime-only recurring POST or completion/reopen path.
- [ ] 5.3 Update reconciliation and member split/replacement to mirror one-sided Todoist timed-to-date-only edits without losing native duration; extend sync E2E tests for preserved unaffected members, calendar marker drag/date-form conflict, authorized-write echo suppression and stale-plan invalidation.
- [ ] 5.4 Extend native-completion E2E coverage for date-only and timed successors, unscheduled-marker completion, count jumps, historical marker nonbusy semantics and prior finite interval history; verify no previous preference leaks into the successor, no history claims unperformed timed work, and a historical event cannot move the active task.
- [ ] 5.5 Exercise journal recovery in existing apply/sync E2E tests and document recovery states; verify task-success/calendar-timeout and partial provenance updates suspend overlapping work, restart rereads exact resources, and completion leaves one active representation without replaying conversion or overwriting human edits.
- [ ] 5.6 Extend lifecycle classification, manager/poller reconciliation and provenance updates for automatic adoption of valid unambiguous external recurrence/Due/current-Deadline edits, replacing blanket same-count drift freezing only where evidence is safe. Verify UI/API-equivalent adoption without second confirmation, intact native fields/human text, fresh fingerprints, Deadline-only preference preservation, stale-plan invalidation and later normal scheduling authority.
- [ ] 5.7 Extend onboarding tests for fresh native rules at initial classification and external edits to already observed legacy candidates: refresh pending user-source Due only for verified external edits, not planner echoes, preserve existing Deadline and cutoff/request gates, and never enable management solely because a task was edited.
- [ ] 5.8 Extend recovery tests to distinguish planner echoes, unknown write damage, valid external edits and conflicting authority; verify saved-tuple bounded repair remains intact, adoption is idempotent after interrupted suffix writes, simultaneous completion/rule edits cannot hide behind count advancement, stale provenance cannot replay onto a successor, and recurrence removal uses its existing transition.
- [ ] 5.9 Update native-recurrence/operator documentation: change monthly-on-the-5th to monthly-on-the-10th in Todoist itself, automatically adopt clear edits, preserve live current Deadline, then use fresh successor Due on completion. Document genuine review conditions and preview/disabled behavior; never tell users to edit metadata or toggle labels as a repair workaround.

## 6. Upgrade representation and migration parity

- [ ] 6.1 Extend `LegacyCalendarMigration` reconstruction/parity and existing migration tests for fresh date-only Due versus legacy 09:00 defaults, duration provenance and nonbusy markers; verify sync-only reconstruction changes no Todoist fields or lifecycle metadata and retains delete-before-reconstruct/planning-enable gates.
- [ ] 6.2 Add reviewed version-bound upgrade inventory/recovery for existing planner date-only resources using current manifest/journal mechanisms; verify read-only defaults, backup/exclusive-writer requirements, history/unrelated exclusions, version drift rejection, ambiguous-write reconciliation and separately approved conditional rollback.
- [ ] 6.3 Update the existing migration/rollout runbook with marker/work parity, schema compatibility, invalidation of old approvals, writer shutdown and rollback limits; validate commands against isolated fixtures and document separate required approval for every external rollout/migration action.

## 7. Combined acceptance and authorized rollout gates

- [ ] 7.1 Run `./gradlew :app:test` with the required Java 25 toolchain after integration; verify the full suite passes, strict OpenSpec validation passes, and existing timed schedules, writeback, duration, recurrence and Deadline controls retain their contracts.
- [ ] 7.2 After separate isolated-test authorization, verify Google and CalDAV nonbusy marker/free-busy behavior and timed replacement; test native Todoist fixed-date and completion-relative recurrence through scheduling, native completion, incremental detection and successor reconciliation, recording raw recurrence/Deadline/duration/occurrence postconditions without secrets.
- [ ] 7.3 Obtain sanitized effective runner-config verification and explicit operator approval before any production migration or enablement; verify selected task/onboarding scope, duration configuration, timezone, accounts/calendars, backup, exclusive writers and parity, and keep this feature disabled if any prerequisite is unverified.

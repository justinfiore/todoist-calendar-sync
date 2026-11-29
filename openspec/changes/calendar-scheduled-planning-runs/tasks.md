# Tasks

This checklist is a conditional implementation plan, not authorization to execute it. All later groups assume the recommended draft contract; task 1.1 blocks them until the owner resolves the material choices.

## 1. Resolve policy and freeze the contract

- [ ] 1.1 Obtain owner decisions on all five approval-gate items in design.md; update proposal/design/spec/tasks together and verify no material policy remains unapproved before starting code.
- [ ] 1.2 Reconcile the calendar extension with the active planner-integration daemon spec without overwriting unrelated work; verify existing interval/coalescing/approval contracts remain covered and run `openspec validate calendar-scheduled-planning-runs --strict`.

## 2. Parse weekly calendar configuration and resolve time

- [ ] 2.1 Extend ProductionIntegrationConfig with exclusive interval/calendar triggers, strict calendar validation and unchanged interval defaults; extend existing configuration tests to reject mixed timing, unknown calendar keys, invalid zone/day/time and accept both named P8D/P30D runs before provider access.
- [ ] 2.2 Add calendar occurrence/next-due resolution using existing ScheduleOccurrence civil-time semantics where reusable, without coupling planning to summary windows; verify March 7/14 and October 31/November 7, 2027 produce 167/169-hour weeks, gap 02:30 resolves to 03:00 and fold 01:30 selects the earlier offset exactly once under non-New-York host timezone.
- [ ] 2.3 Add the opt-in two-run example to conf/todoist-planner.conf.example.yaml and describe trigger versus Duration horizon in docs/SLACK_INTEGRATION.md; verify the example parses with existing configuration validation and the original interval example still parses unchanged.

## 3. Persist occurrence ownership and admission

- [ ] 3.1 Add exclusive daemon state-directory ownership before recovery/provider work, using OS-lock lifecycle semantics; verify a second process cannot enter, a killed owner releases ownership, and startup failure/shutdown releases resources.
- [ ] 3.2 Add a versioned calendar-run journal under deliveries state with atomic locked persistence, activation/revision identity, terminal watermark, skipped ranges and in-flight plan/delivery/retry data; verify reopen preserves state, reorder preserves identity, semantic edits activate a new revision, and corrupt or unwritable state refuses publication.
- [ ] 3.3 Implement future-only initial activation, exact-boundary eligibility, newest-only downtime catch-up and one newest pending successor without losing admitted work; test first start Sunday 06:00, initialized restart Monday after three Sundays, repeated restart, blocked prior occurrence and journal compaction without duplicate admission.
- [ ] 3.4 Document persistent-volume, single-owner, state-backup and schedule-edit/removal requirements next to the daemon setup; verify the documented stop/edit/restart workflow retains unresolved publication and historical watermarks rather than deleting them.

## 4. Resume exact publication and conversation correlation

- [ ] 4.1 Split scheduled plan preparation from publication enough to persist exact plan/rendered-message intent before send; add daemon tests proving a confirmed-unsent retry after restart reuses plan identity/payload/key and a crash before preparation persistence sends no unbound proposal.
- [ ] 4.2 Integrate DeliveryLedger and conversation recovery so a confirmed receipt reconstructs channel/thread and idempotent same-run supersession; inject failures after receipt, after supersession and before occurrence completion, verifying exactly one parent and one current same-run conversation after restart.
- [ ] 4.3 Preserve a reconciliation barrier for PENDING/UNKNOWN/NEEDS_RECONCILIATION and transport-ambiguous FAILED, including thrown outbound exceptions; verify no automatic resend, regenerated plan, manual bypass or successor publication while blocked, and other run names remain eligible.
- [ ] 4.4 Document the owner-approved reconciliation procedure using existing audited DeliveryLedger reconciliation facilities where suitable, with exact occurrence/channel/thread/plan evidence; verify a hermetic unknown-send scenario resolves without deleting state or blindly retrying. Add a recovery CLI only if task 1.1 approves that scope.

## 5. Wire calendar cadence, manual work and status

- [ ] 5.1 Branch SmartPlannerDaemon scheduling by trigger type, retaining legacy fixed-delay loops and independent sync/item polls; use occurrence-aware calendar admission, persisted same-occurrence backoff and at-most-60-second wall-clock reevaluation, verifying backward/forward jumps, suspend-like delay and long executions do not shift Sundays or create duplicate retry streams.
- [ ] 5.2 Preserve per-run serialization and global mutation safety while separating manual pending work from calendar duplicates; extend daemon tests for two horizons due together, manual Saturday plan, thread replan, stale approval refusal and unresolved-publication same-run blocking, asserting zero optimizer-applied writes without authorization.
- [ ] 5.3 Extend daemon/Slack status with next calendar due local/instant/offset, last occurrence/outcome, retry time/attempt, skipped range and reconciliation identity; verify retry does not overwrite next Sunday and both delayed due runs remain visible. Update status and command documentation in docs/SLACK_INTEGRATION.md in this group.

## 6. Integrated verification before any rollout request

- [ ] 6.1 Run targeted daemon/config/calendar/delivery/conversation tests and `./gradlew :app:test`; verify interval, Slack authorization, summary delivery, recurrence and sync tests still pass with no live provider credentials required.
- [ ] 6.2 Run a hermetic multiweek lifecycle with both horizons, DST spring/fall, forced process restart and publication crash boundaries; verify exact due instants, independent occurrence/thread identities, skipped counts, actual-start Duration ranges and unchanged remote task/calendar state when independent mutation features are disabled.
- [ ] 6.3 Run `openspec validate calendar-scheduled-planning-runs --strict` and review the diff for scope; report local delivery state and request separate explicit approval for any live QA, service restart or production rollout, with no live action in this task.

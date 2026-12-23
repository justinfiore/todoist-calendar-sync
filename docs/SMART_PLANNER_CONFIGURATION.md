# SmartPlanner configuration

SmartPlanner configuration is under `planner`. The complete annotated template is
`conf/todoist-planner.conf.example.yaml`. Production operations fail closed if integration endpoints
or state paths are missing. Relative state paths resolve from the config file directory.

## Safety and modes

- `preview` is the default and makes the normal `apply` path refuse Todoist/calendar writes.
  `capacity` and `preview` themselves make no provider writes. The explicit `apply-safe` operation and
  separately enabled recurrence lifecycle processing remain write-capable.
- `approval_required` writes only with an approval whose plan id, version, and full semantic hash
  exactly match the stored plan.
- `apply_safe_changes` may write only ordinary blocks. Frozen, manual-override, and
  `approvalRequired` blocks remain withheld without an exact approval. The explicit `apply-safe`
  operation uses this same safe-only gate.
- `fully_automated` is not available. Both ordinary apply and safe apply refuse it with zero writes.

The calendar write boundary accepts only deterministic planner UIDs with the ownership marker on
`planner.output_calendar`. UID lookup searches every configured calendar; cross-calendar collisions
are errors. Ordinary Todoist scheduling writes send only fixed `due_datetime`, and that path refuses
Deadline writes. Native recurring tasks instead use Todoist Sync `item_update`, preserving the opaque
recurrence tuple. The explicitly enabled recurrence lifecycle is the only path permitted to initialize
or advance Deadline, and it verifies the live postcondition before Calendar mutation.

Todoist HTTP 429 responses establish a shared cooldown in the daemon's Todoist gateway, covering
planning, schedule sync, lifecycle polling, and writes. `Retry-After` accepts seconds or an HTTP date
(using the common parser's 24-hour maximum). Missing, invalid, or expired hints use an exponential
delay starting at one second and capped at one minute; a valid longer hint wins. Reads retain their
three-attempt limit, but the cooldown survives exhausted attempts and rate-limited writes. Writes are
not blindly retried. Cooldown waits are interruptible and included in HTTP backoff timing. The
cooldown is process-local, not durable across daemon restarts or shared with separate CLI processes.

Google Calendar HTTP 429 and HTTP 403 with `rateLimitExceeded` or `userRateLimitExceeded` likewise
establish a shared gateway cooldown for planning, sync, lifecycle reads, and writes. It honors
`Retry-After` seconds or HTTP dates (bounded to 24 hours), with exponential fallback starting at
one second plus up to 999ms jitter and capped at one minute. Concurrent responses can extend but
never shorten the deadline. The cooldown survives exhausted read attempts and failed writes;
reads retain their bounded attempt count, and writes are never blindly replayed. Other 403s remain
authorization failures and do not establish quota backoff. Credentials are obtained after waiting,
and completed waits appear in HTTP backoff diagnostics. This cooldown is also process-local.

### Calendar move writeback

Calendar-to-Todoist Due writeback is default-off. Enable it explicitly with:

```yaml
planner:
  calendarWriteback:
    enabled: true
```

`enabled` must be a YAML boolean; strings such as `"true"` fail configuration validation before a
planner run. When enabled, each daemon planning tick polls only the configured output calendar's
incremental change feed before scheduling. A moved event is eligible only when it is planner-owned and
its durable mapping names exactly one open task. A calendar modification timestamp strictly newer than
Todoist `updated_at` updates only that task's Due and makes the adopted event span the durable applied
slot, so the following plan uses it as its baseline. Missing or equal timestamps leave both sides
unchanged. Unowned events and multi-task focus blocks never write back.

This newer-wins check runs during apply before manual-move drift handling. Therefore a newer eligible
calendar move is adopted whether `stability.keep_manual_moves` is `true` or `false`, and apply does not
upsert the event back to the proposed time. The setting still controls planner drift that is not a
newer eligible calendar edit. Preview and capacity remain read-only; enabling writeback does not add
mutations to either standalone operation. Approval and protected-block gates still apply before apply
can adopt a move, and SmartPlanner never writes Deadline from a calendar edit.

Non-recurring writeback uses the Due-only update. Recurring writeback and normal recurring apply share
the guarded recurrence operation: it rereads the live task, preserves recurrence expression, recurring
flag, language, timezone, Deadline, labels, and description, and never completes the task. An incomplete
tuple is not written. Failed verification permits exactly one retry of the intended date using the
saved original recurrence tuple; an unresolved result stops dependent calendar writes without rollback.
Apply retains its lifecycle-marker behavior, while calendar writeback does not rewrite that marker.

Incremental cursor and echo state is stored separately at
`applications_dir/calendar-writeback.json`. Cursor invalidation retries a full provider read without
discarding echo records. Outbound managed-event updates use the live etag for concurrency when one is
available and record an echo so their inbound copy cannot be mistaken for a user move.

## Production integration

### Routed configuration foundation

**Implementation status:** shared routing/configuration, exact-resource provider write ports,
schedule reconciliation and recoverable group replacement services have hermetic test coverage.
The routed CLI, independent daemon sync, approved-plan application and reviewed migration boundary
are connected. Migration and combined acceptance pass hermetic verification. This section
is not production rollout authorization. Keep existing operational configuration until live gates pass.
No service or destructive migration is authorized by parsing this example.

Omitting `planner.routing` retains the compatible `output_calendar` boundary. Opting in requires
`routing.mode: legacy_rules`, explicit `labelsToInclude` and/or `projectsToInclude`, and ordered
`rules` containing `calendarName` and `rule`. Inclusion is label **or** exact project name; only the
first matching destination rule wins. Matching is case-sensitive. Terms support ` AND ` and leading
`NOT `; `p:` names a project. There is no OR operator: repeat a destination in multiple rules.
Blank/unsupported expressions fail validation. Included tasks with no destination are unroutable,
not assigned a default calendar. Undated tasks acquire no schedule merely by matching a rule.

The following sanitized fragment replaces `output_calendar` and the selected calendar provider
section; retain the template's Todoist, state, and availability sections. Predicates, prefixes,
account and IDs are illustrative and **not** the owner's effective configuration.

<!-- routed-example:start -->
```yaml
planner:
  routing:
    mode: legacy_rules
    labelsToInclude: [calendar]
    projectsToInclude: [Family]
    rules:
      - {calendarName: 'J&J', rule: joint}
      - {calendarName: Jack, rule: jack}
      - {calendarName: Evan, rule: evan}
      - {calendarName: Emily, rule: emily}
      - {calendarName: Colin, rule: colin}
      - {calendarName: Kids, rule: 'p:Family AND NOT joint'}
      - {calendarName: Todoist, rule: calendar}
  integration:
    calendar:
      provider: google_calendar_api
      google_calendar_api:
        oauth_client_secret_file: planner-private/google-oauth-client.json
        token_store_dir: planner-private/normal-event-only
        account_email: operator@example.test
        calendars:
          - {name: 'J&J', id: joint@example.test, role: informational, managed_destination: true, prefix: 'Joint: '}
          - {name: Todoist, id: todoist@example.test, role: informational, managed_destination: true}
          - {name: Jack, id: jack@example.test, role: informational, managed_destination: true}
          - {name: Evan, id: evan@example.test, role: informational, managed_destination: true}
          - {name: Emily, id: emily@example.test, role: informational, managed_destination: true}
          - {name: Colin, id: colin@example.test, role: informational, managed_destination: true}
          - {name: Kids, id: kids@example.test, role: informational, managed_destination: true}
```
<!-- routed-example:end -->

Every rule destination must match exactly one explicit `managed_destination: true` mapping.
Duplicate names/provider IDs, unknown destinations, mixed providers, and overlapping output models
fail validation before credential resolution or network requests. For CalDAV use the selected
`integration.caldav.calendars` with unique `name`/HTTPS `url`, existing environment-referenced `auth`,
and `managed_destination: true`; do not supply Google fields. Calendar prefixes belong to mappings,
not predicate expressions. `managed_destination` is a write allowlist flag, **not** an availability
role: managed calendars may still contain unrelated appointments. Routed mappings do not use the
single-output `managed_output` role. Routing fingerprints bind inclusion and rule order so future
sync/apply can reject stale routing snapshots rather than silently moving resources after rule edits.

Projection scope is distinct from optimizer/lifecycle scope: an included manual task can resolve a
destination but does not become eligible for automatic scheduling or lifecycle initialization.
The full schedule-mirroring acceptance remains open in the change's task list.

#### Routed service state and recovery (not a runtime enablement procedure)

The new service boundary writes version-1 `projections.json` and `sync-operations.json` beneath
`applications_dir`. This does not replace existing mappings/occurrence history or the separate
single-output calendar-writeback state. Portable version-2 `todoist-projection:` description
metadata retains destination, ordered occurrence intervals, membership revision, routing
fingerprint, Due tuple, native-duration presence, effective minutes and task timestamps. The
local projection also retains exact resource ID, ETag and verified event schedule. Historical
records contain only one completed occurrence; active records cannot overlap occurrence coverage.
Version 2 additionally binds `kind` (`date_preference` or `work`) and the marker's civil timezone.
Version-1 timed work remains readable; a current version-1 all-day task requires the reviewed
representation upgrade below before planning. Unknown versions never grant free-capacity authority.
Logical UIDs remain stable across regrouping, but Google provider IDs identify a single resource
lifetime: a fresh UID-bound ID is allocated and journaled before creation, then reused on recovery.
Cancelled Google IDs are never reinserted. CalDAV may reuse an absent resource URL conditionally.

Replacement operations persist their immutable source/target resources, task/lifecycle evidence
and per-resource pending/unknown/conflict/verified outcomes **before** mutation. They create and
verify replacements before conditionally retiring sources. Membership commits atomically only
after the whole set verifies. A restart reconciles the exact journaled resources, not a generic
UID match. Ordinary duplicate detection remains strict. Changed task/resource baselines stop
recovery; never delete a pending journal, rerun a resize as a fresh operation, or clear an unknown
outcome merely to resume writes. Cancelled calendar projections remain cancelled after restart;
calendar deletion does not complete the task or immediately recreate its event.

Restore the **entire** application state and associated plans, decisions, deliveries, cursor/inbox,
conversation and provider-resource evidence as one reviewed backup unit. Copying an old mappings
file alone cannot roll back remote changes or authorize stale cursor replay. Backups may contain
private task/calendar text and must stay outside published artifacts and source control; do not
bundle credentials. Portable metadata permits conservative recovery only when live task schedules,
routes and event intervals agree. Disagreement, stripped/malformed metadata and old groups without
trustworthy intervals require explicit review/repair, never guessed title/link-based membership.
Old single-task events can acquire portable state only when one fully applied local mapping,
exact series/occurrence markers, owned UID/block, fresh Todoist schedule and resolved destination
all agree. Upgrade conditionally changes only event metadata, retains the resource ID, schedule,
human text and mapping history, and journals ambiguous outcomes for exact-resource restart.
Lost old local mappings, old groups, malformed portable metadata or schedule disagreement stop
creation with an actionable repair report. Restore the complete evidence or review repair first;
task links and event titles are not substitutes for missing membership evidence.

#### Date-only Due, finite work and provenance

A date-only Todoist Due is a weak civil-date preference, not an appointment, not-before boundary,
or Deadline. A verified task marker is visible all-day but **free/nonbusy**. It consumes no planning
capacity even on a busy task-output calendar. Genuine all-day meetings, holidays and uncertain
lookalikes retain their configured roles and buffers. Civil dates use the planner timezone;
spring-forward/fall-back display days may contain 23 or 25 hours, never 24 hours of claimed work.

The planner prefers the original civil date among otherwise equivalent feasible choices, then
the nearest day, with earlier placement winning ties. Independent hard/soft Deadline policy,
urgency, protected placements and capacity win. Ordinary tasks may run before or after Due;
off-date work is not automatically a missed Deadline. A manual date-only task may receive work
only wholly within its date; no fit means unscheduled. Its manual label survives and the resulting
timed placement stays protected. Other exclusion and routing rules still apply.

Duration uses the shared native-first resolver, then recognized/configured legacy labels, then
30 minutes. Preview explains preferred date, duration/source, proposed finite interval and effective
Deadline. Scheduling does not materialize label/default duration into Todoist or create Deadline.
Conversion uses normal planning authority: matching approval in approval-required mode, existing
safety gates in automatic modes, no additional first-conversion confirmation. Preview cannot write;
sync-only mirrors native state but never chooses work times. Calendar marker drags/resizes or
date/timed-form conversions remain conflicts rather than authority to change Todoist.

The owned `SmartPlanner date preference — do not edit` suffix stores task ID, completed count,
original civil date/timezone and last planner Due, independently of lifecycle onboarding metadata.
It survives state reconstruction and replanning, preserves human text and coexists with the lifecycle
suffix. Do not edit either suffix. Conversion journals the preference write before Due and verifies
both before replacing the marker with busy finite work. Unknown writes suspend overlapping work;
restart rereads the exact intended suffix/task/resource before continuing, never rolls back Due or
blindly retries. A successor uses fresh native Due, not the prior occurrence's preference.

Provider payloads express the same semantics: Google markers use `start.date`, exclusive `end.date`
and `transparency: transparent`; work uses `dateTime` and `opaque`. CalDAV markers use
`DTSTART;VALUE=DATE`, exclusive `DTEND;VALUE=DATE` and `TRANSP:TRANSPARENT`; work uses finite datetimes
and `TRANSP:OPAQUE`. Conditional replacement preserves unrelated provider properties. No 09:00
appointment is invented from a date-only Due or a legacy default time.

Group splits retain maximal consecutive unchanged runs and leave gaps untouched. Completed
departures get individual historical intervals, not a historical copy of the former full group.
Newly observed completions prefix the retained event title with the plain text `✓ ` character,
including the old occurrence of a recurring task. Active successors and unfinished group members
remain unmarked. Existing historical events are not backfilled, and replaying a verified completion
does not duplicate the prefix. Google Calendar controls the checkmark's text color with the title;
the sync does not use a colored emoji or change Todoist task content.
Eligible native successors project at fresh Todoist Due; undated/ineligible successors are reported.
No split/departure changes residual Todoist Dues, native durations, Deadline or completion. Group
resizes allocate positive whole minutes proportionally: [30,60] → 60 gives [20,40], [10,10] → 21
gives [11,10] (persisted-order tie), and [1,1,98] → 3 gives [1,1,1]. Too-short/non-minute spans and
calendar all-day/timed conversions are withheld. Hermetic CLI/daemon scenarios cover these contracts;
fresh synthetic installed-launcher checks also cover enabled CalDAV sync, ambiguous-create restart,
and deletion-first migration through verified sync release. Installed release-planning and rollback
were not exercised in that follow-up; rollback has in-process provider E2E coverage. These checks
do not substitute for isolated live Google/Todoist acceptance or production handoff approval.

#### Independent routed synchronization

`planner.sync.enabled` defaults to false. Its validated `interval` defaults to `PT1M` and accepts
`PT10S` through `P1D`. Enabled sync requires explicit routed managed mappings. Do not enable it
over an active overlapping legacy writer: operational handoff/deletion/reconstruction approvals
remain separate; neither implementation nor a passing hermetic test authorizes production execution.

`planner-sync` performs one current-schedule reconciliation, requiring sync enablement;
`planner-sync-preview` reads and reports intended actions without provider mutations, cursor
checkpoints, operation replay or membership adoption. Both require `--range-start` and `--range-end`
as positive ISO instant bounds. Google incremental discovery covers the complete managed collection;
the range bounds CalDAV fallback reads, not authorization or a reason to infer missing tasks.
Only explicit managed destinations are polled; read-only blockers are not writeback targets.

Forward sync creates individual current projections and mirrors task edits without optimization,
including manual tasks, outside-hours scheduling and local-date all-day events. Reverse Due/native
duration mutation additionally requires `planner.calendarWriteback.enabled: true`. Sync never
authorizes plan application, Deadline initialization or completion. Existing single-output
writeback retains its due-only behavior outside routed mode. Routed daemon proposals do not
run a pre-plan sync; they bind the current verified baseline, so a proposal can already be stale
when it is delivered and apply still revalidates the live source. A stalled provider, credential,
disk, or active conflicting writer is not a promise of progress. Standalone `capacity`, `preview` and
sync-preview remain read-only even when daemon sync is enabled; proposal-only is **not** read-only
when independent sync or lifecycle writes are enabled.

If both providers changed a single timed task's schedule since its verified projection, sync uses
the strictly later Todoist `updated_at` or Calendar `updated` timestamp to choose **both start time
and duration**. The task must retain the same occurrence, Due semantics/recurrence tuple and routed
destination, and the local/portable membership baseline must agree. Both timestamps must advance
their saved baselines. Missing/equal timestamps, groups, all-day changes, free/busy conversions and
pending writes still require review. Calendar-winning writes require reverse writeback enablement.
Non-recurring Due wording may change with a date/time move; it is descriptive text, not a recurrence
rule. Recurring Due wording and the other protected Due fields must still match exactly.
Existing journals, fresh task preflight, conditional event writes and readback verification still
apply; restart resumes the saved intent rather than choosing again after sync changes timestamps.
These are whole-object modification times: a later unrelated title, label or metadata edit can
make that provider's older schedule win. This policy deliberately accepts that limitation.

The daemon can use `planning_runs: []` when sync is enabled; its existing configured Slack control
surface is still required. Sync runs independently at the configured interval, serializes with
other mutation work, and exposes forward/reverse/lifecycle/planning authorities in status. Provider
outages retain last-success and retry/backoff status; no cross-destination write starts until all
managed feeds are available. Required-provider authentication errors stop the daemon.

Dedicated state lives under `applications_dir/sync/`: `todoist-items-sync.json` has its own cursor
and durable items inbox, and `calendar-writeback.json` retains per-destination cursors plus pending
event/tombstone evidence. Neither is the legacy cursor nor the separate recurrence lifecycle cursor.
All feeds are read before mutations; checkpoints retain unprocessed evidence for restart. Expired
calendar cursors reset only disposable provider caches, never membership/journals or cancellations.
Corrupt state fails closed rather than being silently cleared. The projection file atomically
retains verified-operation commit receipts so restart can finish a crash between remote verification
and local membership commit without replaying older revisions.

Google incremental sync reuses verified local events only when neither the Calendar change feed
nor the current Todoist schedule reports a change. Task schedule changes force a fresh Calendar
read, preserving human title/description edits even after their feed entries were consumed.
Bootstrap, expired cursors and hourly full-resource audits also force fresh reads; other Calendar
providers retain full reads. Audits advance only after successful reconciliation. Actual writes
still require fresh preflight, conditional updates and verification.

Validated immutable projection/journal reads are reused only within one exclusive writer lease.
Projection/journal writes invalidate these snapshots, and releasing the lease discards them.
Empty recurrence lifecycle polls skip routed reconciliation; nonempty batches, including replayed
items, must reconcile schedules and pass the mutation guard before processing under the same lease.

Exit status is 0 for successful/preview reconciliation, 1 for visible conflicts/pending recovery or
provider failure, and 2 for invalid configuration/arguments. A cancelled event suppresses immediate
recreation. Conflicts show the resource/destination and reason; inspect both live schedules and the
retained operation evidence, resolve the actual provider disagreement under review, then rerun preview.
Do not delete a journal, infer completion from feed absence, or reapply an old plan as conflict repair.
Historical events never write back to a current task. Lost-state groups are adopted only when their
portable intervals, fresh tasks and current event agree; otherwise initial creation is withheld to
avoid duplicate active coverage. Old group metadata upgrade still requires explicit repair.

#### Routed proposals, approval and manual intent

Planning reads current verified placements rather than borrowing a previous proposal's times. A
synced manual move remains the baseline, including outside working hours; `keep_manual_moves`,
explicit freezes and the freeze horizon retain occupied placements. Real appointments and included
manual tasks remain blockers even when their managed calendar is informational. Replaceable task
projections do not block themselves. Focus batching partitions by destination as well as project and
context; sync itself never invents focus groups or work times. A mixed group with a protected member
is retained whole, not partly moved. Missing required calendars or disagreeing membership/schedules
withhold planning rather than treating unavailable time as free.

Temporary feedback cannot override these protections. If a confirmed time request conflicts with a
retained placement, revision generation keeps that placement, continues planning other work, and
records the task, protected interval, protection reason and unfulfilled request. The shared brief and
native review expose **Feedback not satisfied**, separate from Deadline risks. Each affected task
also emits a `smartplanner temporary_feedback_not_satisfied` warning with candidate/task IDs,
interval, timezone, protection and constraint values, without task titles or raw feedback/model text.
Generation reuses the exact persisted, validated feedback confirmed in preview and rebinds it to
fresh provider inputs deterministically; it does not ask the LLM to reinterpret it. Application still
requires review of the exact successor and fresh source-snapshot checks.

Every routed proposal stores and hashes its original Due, native/resolved duration, occurrence,
routing fingerprint and current resource/membership snapshots separately from proposed intervals.
An exact approval authorizes those proposed intervals only while the source remains unchanged.
Moving/resizing a calendar event, editing Due/duration, changing route, or syncing a manual edit
between proposal and approval requires a fresh proposal and review; approval of the old Slack message
cannot overwrite the edit. The Slack response reports failed/stale application rather than claiming
success. Generating or acknowledging a proposal never changes remote schedules.

Routed apply uses the same writer lease and durable operation store as synchronization. It verifies
all members/sources before writes, journals each Due and exact calendar resource, verifies target
projections, then conditionally retires superseded representations. A partial apply keeps its journal
and blocks overlapping sync/lifecycle/planning. Resume only the same stored plan with its original
authorization; sync authority cannot complete a pending plan. Reapplying a successful plan is a no-op
only when its own operation's verified tasks/resources still match live state. A later human edit is
not an idempotent echo. Never clear operation evidence to make an old proposal applicable.

Existing authorization policies remain: `approval_required` needs an exact plan/version/hash;
`apply_safe_changes` withholds frozen, manual-override and approval-required blocks without valid
explicit approval; `fully_automated` continues to refuse writes. Sync enablement grants none of
these planning permissions. Operational migration/release approvals remain separate.

#### Reviewed deletion-first migration

**Production/live gates remain unavailable and unchecked.** Owner-reported legacy-active/planner-disabled
state is context, not verified runner evidence. Do not copy QA credentials, infer account/IDs/rules from
this example, or enable/stop production services to test this implementation. Before live acceptance,
obtain isolated Google/Todoist accounts, credentials provisioned through their authorized mechanisms,
scopes/calendar IDs and permission to mutate only those fixtures. Production handoff additionally needs
sanitized runner-side routing/inclusion/prefix/timezone/account checks, writer-stop evidence, an exact
manifest deletion approval and separate approval for each service/configuration change.

The installed command is `todoist-caldav-sync -f <config> -l <logging> --operation planner-migrate`.
It defaults to read-only remote inventory; `--migration-step` selects an explicit step:

| Step | Authority and outcome |
| --- | --- |
| `inventory` | Reads full managed collections and live Todoist identity/tasks; writes only private local export/evidence. |
| `status` | Reads local stage, hashes, counts, exclusions, skipped tasks and per-resource outcomes. |
| `approve-delete --approval <file>` | Revalidates exact manifest/account/routing/versions, private complete backup, authorized actor and writer handoff; persists approval only. |
| `delete` | Uses that live expiring capability and conditional exact-resource deletion. No reconstruction happens here. |
| `reconstruct` | Requires **every** approved legacy deletion absent; creates only individual projections at fresh Todoist Due/resolved duration. |
| `verify` | Requires exact schedules/destinations/membership, complete coverage, no legacy IDs/UIDs or duplicates, and unchanged Todoist input. Commits verified local projection baselines. |
| `release-sync --approval <file>` | Separately permits normal sync after parity. It does not enable sync or change a service. |
| `release-planning --approval <file>` | Separately releases first proposals after sync release and fresh parity. Normal exact plan application approval still applies. |
| `review-rollback` | Reads live replacement versions and missing/surviving legacy resources; persists a new rollback review hash without remote writes. |
| `rollback --approval <file>` | Removes only reviewed unchanged migration-created replacements, then restores reviewed missing legacy payloads. Preserves newer human edits and all current Todoist fields. |

For existing portable version-1 owned date-only projections, use the same command with
`--migration-kind date-markers`. Default `inventory` remains remote-read-only and exports full resource
payloads plus private state backups under `applications_dir/date-marker-upgrade`; it does not delete
legacy resources or overwrite the legacy migration record. Only unambiguous current date-only
occurrences matching fresh Todoist, routing, exact provider versions and local baselines qualify.
History, unrelated events, unknown metadata and disagreements are excluded, not guessed.

Use `approve-upgrade --approval <file>` (approval action `upgrade`) then `upgrade`, **not** `delete` or
`reconstruct`. The existing authorized-actor, expiring hash-bound approval, backup, account/scope and
exclusive-writer checks apply. Hold old/legacy writers and all mutation loops. Each in-place update
is journaled, version-conditioned and reread; restart `upgrade` reconciles a matching unknown outcome
without replay, while drift stops it. `verify`, separately approved `release-sync` and
`release-planning` retain their gates. Old routed-source approvals are invalid and must be regenerated.

`review-rollback` and a separately approved `rollback` restore the prior busy interpretation only
against unchanged reviewed versions, advance metadata revision, never restore Todoist schedules,
and leave planning held. A binary downgrade is not a semantic rollback. Do not execute any of these
external migration/release steps without separate operator authorization and sanitized runner-config
verification. Isolated live Google/CalDAV free-busy and fixed/completion-relative Todoist recurrence
acceptance is still required before production rollout; hermetic payload tests do not claim it ran.

Stages persist as `INVENTORIED → DELETION_APPROVED → LEGACY_DELETED → RECONSTRUCTING → VERIFIED →
PLANNING_RELEASED`, with separately persisted normal-sync release. Rollback uses `ROLLING_BACK →
ROLLED_BACK`; planner authorities remain held afterwards. The migration directory is
`applications_dir/migration`, with atomic checksummed `state.json` and immutable hash-named exports.
Back up the **entire** directory after every maintenance-window step along with the four normal state
units. A missing/corrupt state file is a stop condition, not permission to reset the migration.

Inventory candidates need a current task association and exact legacy user/task-derived UID, a strong
provider version, and a restorable payload. Appointments, uncertain/unmapped history, duplicate UIDs,
native calendar series and unsupported resources remain visible exclusions. Full raw Google JSON or
original GET iCalendar is retained, including reminders, locations and unknown iCalendar properties;
normalized planner events alone are not a backup. The private export also holds raw task schedules/
recurrence, routing snapshot/fingerprints and complete plans/applications/decisions/deliveries file
contents (including cursors/conversations, excluding live lock files and recursive migration exports).
Credential paths must not overlap state units; authenticated `/user` response export is whitelisted to
ID/email because Todoist may return a secret token in that response. Exports are owner-only files under
an owner-only directory. Keep these private files out of repository artifacts/logs.

Review the actual private export before approval. Calendar/task schedule disagreements are flagged;
adopt intended calendar edits into Todoist through the existing reviewed process **before inventory**,
or list each exact resource ID in `declinedCalendarEdits` to explicitly choose fresh Todoist instead.
Reinventory before any deletion attempt can replace an unexecuted manifest and revoke its approval;
old hash-named exports remain. After a journaled deletion starts, retain its evidence and resume or
review rollback instead of replacing the manifest.

An approval JSON/YAML object uses these fields (placeholders are not authorizations):

```json
{
  "action": "delete",
  "manifestHash": "<status.manifestHash>",
  "reviewHash": "<status.manifestHash>",
  "actor": "<configured feedback.allowed_actors member>",
  "approvedAt": "<reviewed ISO-8601 instant>",
  "expiresAt": "<later ISO-8601 instant, at most 24 hours after approval>",
  "declinedCalendarEdits": [],
  "handoff": {
    "legacyWritersStopped": true,
    "otherMutationLoopsHeld": true,
    "scopeHash": "<status.scopeHash>",
    "checkedAt": "<recent ISO-8601 instant>",
    "evidence": "<operator-reviewed runner maintenance/service-stop evidence reference>"
  }
}
```

The handoff is an explicit, scope-bound **operator attestation**, not automatic inspection of another
runner's services. Do not fill it from an orb assumption. Deletion/reconstruction require disabled
daemon/sync/writeback/lifecycle configuration, the application-store writer lease and recent handoff
evidence. Local migration guards also hold all normal planner/lifecycle writes until release.
Expiry/version/account/routing drift requires renewed exact review; no boolean cleanup flag bypasses it.
For release, use a distinct action `release-sync` or `release-planning` with the exact manifest review
hash. For rollback, use action `rollback`, original manifest hash and the new `status.rollbackReviewHash`
as `reviewHash`, plus renewed writer-stop evidence. Approval records do not change services or acquire
credentials. Operator service changes require their separate authorization.

During the intentional empty-calendar window, rerun the same `delete` or `reconstruct` step after
restart. Unknown writes are reread before retry: an already absent approved deletion or exactly matching
created target is reconciled, not repeated. Any remaining uncertain deletion blocks **all** creation.
Reconstruction preserves outside-hours and date-only local dates, explicitly reports undated/ineligible/
unroutable tasks, never batches/plans, and never changes Due, native duration, Deadline, recurrence,
description/labels/priority or completion. Task edits **before** reconstruction supply its fresh inputs;
concurrent changes during a partial reconstruction/parity stop for review rather than restoring an old
task snapshot. After normal sync release, first-planning parity checks fresh live common baselines,
not the inventory's obsolete schedule.

For rollback, stop/hold new writers again, inspect subsequent edits and run `review-rollback` before
the separate approval. Changed replacements are conflicts, never deletion candidates. Conditional
CalDAV restoration uses the complete original payload and `If-None-Match: *`; Google restoration uses
`events.import` for a private copy with the original iCalUID and records the **new** provider ID/ETag.
Read-only Google identity/version fields are retained in backup but regenerated by the provider;
full writable event fields are verified on restoration. Never supply both Google `id` and `iCalUID`.
Ambiguous imports reconcile the exact migration marker and payload before any retry. Do not restore
old Todoist Due/completed counts, blindly reinstall old application snapshots/cursors, or restart
legacy automatically. Reconcile current local/remote ownership and obtain new exclusive-writer/service
approval before any operational restart.

Hermetic acceptance lives in `ProjectionMembershipE2ESpec` (real HTTP adapters, durable restart, CLI,
daemon and approved plan application; only provider servers are fixtures) and
`RoutedProjectionGatewayWireMockSpec` (including original CalDAV payload restoration). The combined
scenario runs inventory/deletion, individual reconstruction, parity/release, approved grouping, drag,
proportional resize, split/route move and interrupted native-departure recovery without planning.
It also removes Due/inclusion and verifies deletion evidence without changing unrelated task fields.
These checks do **not** satisfy the separately authorized isolated live or production gates.

Provider contracts: [Todoist API v1](https://developer.todoist.com/api/v1/) (`/user` and Sync
`item_update.duration` with `{amount, unit}`), [Google events.import](https://developers.google.com/workspace/calendar/api/v3/reference/events/import),
and [CalDAV RFC 4791 §§5.3, 7.8](https://www.rfc-editor.org/rfc/rfc4791).

`planner.integration.todoist` requires:

- `base_url`: explicit absolute HTTPS REST base (normally `https://api.todoist.com/api/v1`).
- `token_env`: environment-variable name containing the bearer token.
- `timeout`, `max_pages`, `max_response_bytes`, `include_project_names`: bounded transport/read controls.

`planner.integration.calendar.provider` is required and must be exactly `caldav` or
`google_calendar_api`. Provider inference and fallback are intentionally unavailable. Mixed sections,
unknown provider fields, incomplete selected-provider configuration, duplicate calendar mappings, or
a managed-output mismatch fail startup before credentials are resolved or a network client is built.

For `provider: caldav`, configure `planner.integration.caldav`. It accepts positive `timeout` and
`max_response_bytes` controls, and `calendars` is the complete read scope. Every row requires a unique
`name` and absolute HTTPS `url`. Auth is `none`, `basic` (`username` + `password_env`), or `bearer`
(`token_env`). Raw secrets are rejected. Do not include `google_calendar_api` fields.

For `provider: google_calendar_api`, omit `planner.integration.caldav` and configure:

```yaml
planner:
  output_calendar: Todoist Planned
  integration:
    calendar:
      provider: google_calendar_api
      google_calendar_api:
        oauth_client_secret_file: secrets/google-oauth-client.json
        token_store_dir: tokens/normal-event-only
        qa_token_store_dir: tokens/qa-calendar-management
        account_email: dedicated-qa-account@example.test
        oauth_callback_port: 8787
        calendars:
          - name: Todoist Planned
            id: <provider-returned-managed-calendar-id>
            role: managed_output
          - name: Work
            id: <provider-returned-blocker-calendar-id>
            role: hard_blocker
```

This snippet assumes the configuration itself is in ignored `.qa/`. All paths are references resolved
within the configuration directory boundary; keep the referenced
client material and the two distinct token stores in ignored, owner-private local storage. Inline
client secrets, authorization codes, access/refresh tokens, authorization headers, static durable
tokens, and CalDAV authentication fields are rejected for this provider. Google account passwords and
app passwords are not part of this flow and must not be requested, stored, or shared.

`account_email` pins consent and QA preflight to the expected dedicated account.
`oauth_callback_port` defaults to `8787`; bootstrap binds only `127.0.0.1`. Normal production
configuration requires unique `name` and `id` values, supported roles (`managed_output`,
`hard_blocker`, `soft_blocker`, or `informational`), exactly one `managed_output`, and an exact match
between that row's name and `planner.output_calendar`. Bootstrap-specific validation deliberately
permits no `calendars` rows because consent precedes provisioning. Normal `capacity`, `preview`,
`apply`, `apply-safe`, and `planner-daemon` still require the complete mapping.

For either provider, every configured calendar participates in availability and global UID collision
checks, while `planner.output_calendar` is the only write target. The Google gateway additionally
enforces the managed-output role, planner UID/ownership metadata, live ownership/block revalidation
before delete, and no blind retry after an indeterminate mutation. Normal planner operations cannot
list, create, rename, or delete calendars.

`planner.integration.state` requires four independent paths:

- `plans_dir`: immutable plan snapshots and stability history.
- `applications_dir`: task/event mappings and application receipts.
- `decisions_dir`: append-only structured feedback decisions.
- `deliveries_dir`: message idempotency ledger and delivery receipts.

Back up all four together. Do not share one directory between different planner installations.

## Planning inputs

`timezone`, `availability.working_windows`, calendar defaults/rules, task labels/durations/contexts,
`planner.availability.include_all_day_events` defaults to true. Set it to false to ignore every
all-day event when calculating availability, including an all-day event promoted to `hard_blocker`
by a name rule. Timed events are unchanged. A missing or non-boolean value is a configuration error
when the key is present; omitting the key preserves the default.
batching, and stability are consumed by the deterministic scheduler. Live Todoist tasks are
normalized, `@manual` tasks are excluded, live CalDAV events retain configured calendar names, and
the latest persisted plan is the default stability baseline. Set
`planner.integration.previous_plan_id` to pin a specific baseline.

## Daemon scheduling and conversations

`planner-daemon` is the primary SmartPlanner production lifecycle. `planner.daemon.planning_runs` is a
non-empty list when enabled. Every run has a unique `name`, positive ISO-8601 `horizon`, `interval`,
optional `initial_delay`, and `run_on_startup`. Horizons are bounded to PT5M..P90D, intervals to
PT10S..P30D, and initial delay to PT0S..P30D. Runs are scheduled independently with per-run overlap
protection and a process-wide mutation lock so horizons cannot overlap provider/state mutations; an
already-active duplicate run trigger is coalesced/skipped. Retry delay is exponential and bounded by
`initial_delay <= PT1H`, `initial_delay <= max_delay <= P1D`, and multiplier 1..10. The graceful
`shutdown_timeout` is positive and at most PT10M.

Proposal retries (calendar and interval runs) use `planner.daemon.retry.proposal_max_delay`,
defaulting to `PT15M`, independently of the sync retry `max_delay` (default `PT5M`).
The proposal cap must be between `initial_delay` and `P1D`. Each proposal retry samples a delay
uniformly between half its capped exponential delay and that delay, never below `initial_delay`.
At the default cap this spreads retries over 7½–15 minutes. Calendar retry timestamps are persisted;
restarting does not recalculate an already saved timestamp. A retry timestamp is earliest eligibility,
not a guaranteed start time: other work can still hold the shared mutation lock.

Scheduled proposals use one separate worker with at most one reserved work item per configured run
and a queue sized to the number of runs (minimum one). Interval, calendar, and retry callbacks only
admit work; they do not gather inputs or send Slack proposals on the sync scheduler. Retained
feedback is admitted on the existing bounded Slack work lane rather than on the timer or sync
worker. Queue rejection keeps the event durable for a coalesced retry rather than running it inline.

Startup validates the complete configuration and performs bounded read-only Todoist/calendar probes.
Configuration or startup provider/authentication failure terminates startup. After readiness, failed
cycles, Slack interruptions, malformed feedback, status API failures, and LLM failures are contained;
the scheduler remains alive. `shutdown_timeout` bounds graceful SIGTERM/SIGINT drain.

A proposal is a channel-root message. Its channel/thread, run name, exact plan id/version/hash,
proposal id, iteration lineage, status, and temporary overrides are atomically stored under
`deliveries_dir/conversations`. Inbound event ids and recoverable payloads use durable
`PENDING`/`PROCESSING`/`COMPLETED` state for restart-safe retry and deduplication; payload content is
removed after completion.
Feedback is accepted only from `allowed_actors` in the matching proposal thread.

`feedback.rules` is an ordered list of unique names, Java regex patterns, actions, and optional
conversation-scoped overrides. The first full-string match wins. Supported actions are acknowledge,
approve, reject, replan, apply_safe, status, and help. Supported deterministic overrides are horizon,
per-task priority, task exclusion, and task freezing. Regex compilation errors fail configuration.

## Optional integrations

Weather is disabled unless `planner.weather.enabled: true`; configure latitude/longitude and the
explicit Open-Meteo endpoint under `planner.integration.weather`. The daemon requires
`planner.messaging.enabled: true`, provider `slack`, `slack_mode: socket_mode`, a channel id, and bot
plus app-token environment-variable references. Socket Mode opens only an outbound WebSocket. The
default Slack App manifest registers **SmartPlanner**, `/smartplanner`, message/app-mention events,
and working-status support; operators can edit the manifest and `app_name` to rename it. Feedback
authorization is the exact `planner.integration.feedback.allowed_actors` allowlist; empty means deny
all. AI is disabled unless explicitly enabled and remains a bounded interpretation/temporary-override
side service with no direct mutation port. See `SLACK_INTEGRATION.md` and the other feature guides.

## Live progress and provider accounting

SmartPlanner emits a sanitized diagnostic stream alongside existing journal states. `PREPARING`, `PREPARED`, and `PUBLISHING` remain the recovery authority. Diagnostics are a separate live snapshot: current phase, checked/total projection work, elapsed milliseconds, and in-flight Google Calendar or Todoist attempts. Status and logs never include task, calendar, or account identities, request URLs, headers, bodies, or raw exception text.

Lock events use `lock_schema_version` 1 and are additive to the run summary. `wait_ms` is the time spent acquiring the lock; `held_ms` is the time from acquisition to successful release. They are not interchangeable, and nested holds are not added into run elapsed time. A missing release is incomplete evidence, not a synthetic unlock. Lock records use fixed labels and opaque process-local identities; they do not include paths, credentials, task ids, or Slack text. A stalled diagnostic sink must not be required to unlock or to refuse a busy writer.

The dispatcher has space for 256 events, and the live lock registry tracks up to 256 attempts or holds. The daemon enables INFO-level lock output; a standalone invocation can opt in with the JVM property `smartplanner.diagnostics.locks=true` without changing its default machine-readable streams. Request start/end events remain at FINE. The ten-second process heartbeat reports `held_locks` and `waiting_locks` even without an active run, for example while the journal owner lease is held. `lock_sequence` and timestamp describe observation order, not output arrival. Check `lock_events_dropped`, `diagnostic_events_dropped`, `lock_registry_overflow`, `lock_release_failures`, `diagnostic_sink_failures`, and `lock_coverage` before interpreting gaps. A held entry with `release_unknown: true` does not prove the lock is still held. Diagnostics do not know the owner of an unobserved lock in another process.

Correlate records by `process_instance_id`, `lock_id` (instance), `lock_attempt_id` (request), and `acquisition_id` (ownership interval). `lock_name` and `lock_type` describe the boundary; monitor and file components of one store have separate records. `acquisition_mode` distinguishes `try` from `blocking`; `operation`, `run_id`, `work_id`, `attempt`, and `phase` identify the caller when scoped. `requester_id`, `requester_thread_id`, and sanitized `requester_thread_name` identify the attempt; a refusal has no acquired owner. `owner_id`, `owner_thread_id`, and sanitized `owner_thread_name` identify the original holder, not the thread printing the record. `depth` is the remaining depth on release; `acquired_at` and `released_at` are wall-clock correlation fields. An absent or null duration is not zero. Look for `lock_wait_end` on failed or interrupted waits, `lock_rejected` on busy immediate attempts, and `lock_release_failed` when release could not be confirmed. For example (fields omitted):

```json
{"event":"lock_acquired","lock_schema_version":"1","lock_name":"daemon_mutation","lock_id":"<instance>","lock_attempt_id":"<attempt>","acquisition_id":"<interval>","owner_id":"<owner>","depth":1,"wait_ms":130,"outcome":"acquired"}
{"event":"lock_released","lock_schema_version":"1","lock_name":"daemon_mutation","lock_id":"<instance>","lock_attempt_id":"<attempt>","acquisition_id":"<interval>","owner_id":"<owner>","depth":0,"wait_ms":130,"held_ms":470,"outcome":"released"}
```

Counts are application HTTP dispatches, not provider quota units or confirmed server receipt. A recorded Retry-After hint is not a claim that the adapter honored it. Wall elapsed time includes network and lock waits and is not CPU time. Summed request time is labeled nonadditive to wall time. Comparisons require matching schema, build, horizon, outcome, and enabled-stage coverage. Elapsed-per-request is undefined when the request count is zero or unknown.

For week proposals, keep these measurements separate:

| Work | Google Calendar attempts | Outcome |
| --- | ---: | --- |
| Historical eight-day proposal at `69944d0` | 13,157 | Slack delivered; 1,480,273 ms through publication. Pre-plan sync ran. |
| Three December 12 UTC preparations | 5,701 | 27 `rateLimitExceeded` responses; none reached Slack delivery. |
| Quiet incremental sync after the sync improvements | 7 | About 25 seconds; a separate operation. |

A matched proof requires the same horizon, owned projections verified, configured calendars, and confirmed Slack delivery. Report the read-set size separately. Report whether pre-plan sync ran; routed proposals no longer run it, and those saved requests do not belong to the census. Count the range fetch separately from verification, whose request budget is the census pages plus required exact reads plus their retries. Compare phase start and end for the same span, subtract cumulative provider counters, and never sum nested phase snapshots. If the export ends at publication without a work summary, use the publication snapshot for elapsed time and provider totals. Confirm Slack receipt separately when it falls outside that snapshot.

The manual Slack handler stopped after three attempts. Its `retry_pending=true` status did not schedule a fourth attempt. Changing that handler is a separate follow-up, as is durable census resume. Fresh preparation never falls back to Google per-event UID searches; apply still reads live resources independently.

The full-history census has separate limits of 200 pages or 50,000 event rows per calendar, including unrelated events returned by Google. These are adapter guards, not YAML settings; ordinary reads retain their existing default limits of 20 pages or 5,000 rows. The census processes each page as it arrives and retains only matching identities instead of accumulating unrelated calendar history. A calendar over either census limit, or a list without a valid final token, still blocks proposal preparation; finding every requested identity does not justify accepting an incomplete scan.

Diagnostics keep provider calls cumulative through a baseline recapture, while `preparation_passes` counts gathers and checked/total describe the current gather. For failed verification, use the failed phase's matched end snapshot rather than a later terminal summary to measure phase cost. An attempt with `delivery_receipt_recovered=1` confirms prior delivery when the surface is Slack; it is not a fresh publication benchmark.

Example success report:

```text
attempt_summary run-1 work work-1 attempt 1
outcome success elapsed 26m 54.208 s coverage measured
retry_pending=false work_terminal=false
Google Calendar: 240 HTTP attempts (240 successful, 0 failed); summed request time: 48.000 s (nonadditive to wall time); rate limits: 0; actual backoff: 0.000 s
Todoist: 4 HTTP attempts (4 successful, 0 failed); summed request time: 1.200 s (nonadditive to wall time); rate limits: 0; actual backoff: 0.000 s
same_snapshot=true schema=1
```

Example retry-pending report:

```text
attempt_summary run-2 work work-1 attempt 1
outcome failed elapsed 7m 24.000 s coverage partial failed_phase projection_verification failure rate_limit
retry_pending=true work_terminal=false
Google Calendar: 252 HTTP attempts (240 successful, 12 failed); summed request time: 48.000 s (nonadditive to wall time); rate limits: 12; actual backoff: 7.000 s
Todoist: 0 HTTP attempts (0 successful, 0 failed); summed request time: 0.000 s (nonadditive to wall time); rate limits: 0; actual backoff: 0.000 s
same_snapshot=true schema=1
```

## Operations

All operations use `TodoistCalDavSync`/the installed `todoist-caldav-sync` launcher:

- `legacy-sync` (default): unchanged original sync/loop.
- `google-oauth-bootstrap`: Google-only, event-read/write consent into the normal token store. It
  accepts the pre-provisioning Google subset, prints the one-time URL only to the invoking terminal,
  persists a refresh-capable credential, and exits without planner or provisioning work.
- `google-oauth-bootstrap-qa`: Google-only, separate calendar-management consent into the QA token
  store. It exits without listing or provisioning calendars and never broadens the normal store.
- `google-oauth-import-legacy-qa`: requires `--confirm-legacy-qa-import --input-reference FILE`;
  validates the bounded referenced credential document for the configured account and exact QA scope,
  writes only the QA token store, and exits. It can never populate the normal store.
- `google-qa-calendars-list`: requires `--confirm-dedicated-qa-account`; uses only the QA credential,
  verifies the configured account against its primary calendar, and returns the calendar inventory.
- `google-qa-calendars-provision`: additionally requires `--qa-calendar
  'alias|role|name[;alias|role|name]'`; creates or exactly reuses named calendars and writes returned
  IDs only beneath ignored `.qa/state/calendar-ids.json`.
- `ai-auth-login`, `ai-auth-status`, `ai-auth-logout`: require `--ai-provider codex|grok`; login
  defaults to `--auth-flow device`, status alone accepts `--remote`, and all accept `--json`. OpenAI
  login requires explicit browser mode; its unproven Codex CLI device import fails closed. xAI uses
  direct RFC 8628 device login; browser mode fails closed. Neither implemented flow executes a vendor
  CLI or reads personal credentials. Merging leaves both disabled until explicitly configured,
  authenticated, and enabled. See
  [`AI_SUBSCRIPTION_AUTH.md`](AI_SUBSCRIPTION_AUTH.md).
- `planner-daemon`: primary long-running multi-horizon planning, Slack proposal/thread feedback, and graceful shutdown.
- `planner-sync`: independently authorized routed mirroring; explicit start/end required, no plan generation.
- `planner-sync-preview`: read-only routed reconciliation inspection; explicit start/end required.
- `capacity`: live read-only capacity report; requires explicit start/end instants.
- `preview`: live deterministic proposal + local persistence; requires explicit start/end.
- `apply`, `apply-safe`: stored plan application through safety gates.
- `deliver`: explicit kind or due schedules through the durable ledger.
- `feedback`: parse/persist only; never applies.
- `apply-decision`: explicit, exact revalidated decision application.
- `ai-suggest`: bounded suggestion request; no mutation or automatic confirmation.

The OAuth and QA operations are explicit one-shot launcher paths; they never start the daemon or run
planning. Use `capacity` and `preview` before any apply. Do not paste consent URLs, authorization
codes, credential documents, tokens, account passwords, or Slack secrets into Slack, tickets, logs,
receipts, screenshots, or evidence. For a remote browser, start
`ssh -N -L 8787:127.0.0.1:8787 hermes@<host>` (substitute the configured port), then open the URL
printed by the launcher locally; the callback returns through the tunnel without copying a code.

## Native recurrence and Deadline lifecycle

`planner.tasks.recurrence.enabled` gates native recurring-task management. The configured
`rollout_cutoff` is mandatory when enabled. Tasks created at or after it are classified before the
planner first changes Due. A user Due contributes only its local calendar date to Todoist Deadline;
an existing Deadline is preserved; an initially undated task records the later planner Due as
planner-authored and never copies it back into Deadline. The cutoff compares Todoist creation time;
missing creation time is treated as legacy. Lifecycle processing applies only to native recurring
tasks.

Pre-cutoff Due-only tasks remain recurrence-safe but are only logged as legacy candidates. Add
`smartplanner-onboard` in Todoist to migrate one candidate. SmartPlanner preserves its original Due
date in the description marker, writes and verifies Deadline and `smartplanner-seen`, and removes the
request label last. A pre-cutoff task that already has Deadline can be classified without conversion
or the request label. Deadline classification is independent of this lifecycle gate. `planner.tasks.default_deadline_mode`
defaults to `hard` for recurring and ordinary tasks. Optional `hard_label` and `soft_label` both
default to no match and override that default; when both match, hard wins and the proposal names the
conflict. A label literally named `hard` has no meaning until configured. Nested
`recurrence.hard_label` and `recurrence.hard_deadline_soon_days` are rejected. Move them to
`planner.tasks.hard_label` and `planner.tasks.hard_deadline_soon_days`. Four windows
(`hard_deadline_soon_days`, `soft_deadline_soon_days`, `messaging.hard_deadline_warning_days`,
`messaging.soft_deadline_warning_days`) each default to seven local calendar days and do not imply
each other. Select `default_deadline_mode: soft` to keep the previous unlabeled soft treatment.
Installations that previously relied on the implicit `hard` label must set `hard_label` explicitly.

Hard Deadlines still cannot finish late. The scheduler protects capacity a feasible hard Deadline
still needs, including against an earlier soft task, and keeps manual or frozen placements even when
that leaves the hard task unscheduled. A soft task may run first when the hard work can still finish
on time. Soft urgency rises with the approaching civil date and with scarcity of remaining feasible
capacity. Unknown coverage adds no invented free time. Inside its urgency window, a soft P4 outranks
P1–P3 work with no Deadline, with or without Due, without changing native priority. Overdue soft work
keeps that elevated urgency.

Proposal warnings use the warning window, not the urgency window. A task is at risk when the selected
plan leaves it unscheduled or finishing after Deadline. An unscheduled task whose Deadline is after
the proposal horizon is marked unverified, not impossible. Slack shows those rows in a native table
under a heading that names how many tasks need a decision, with a proposal-specific number, linked
task, project, Deadline, hard/soft mode, P1–P4 priority, and the reason the row is there.
Numbers stay bound to that proposal and thread. A numbered reply may change only the requested native
Deadline or priority after the configured interpreter returns a complete action set. Any unresolved
instruction asks in the same thread and writes nothing. A fully resolved authorized reply is the write
authority; it does not approve Calendar apply and does not widen temporary AI planning overrides.
When a proposal is revised in the same thread, start each Deadline reply (including clarification)
with the exact `proposal ...` line shown in that revision. This prevents a reply to an older table
from silently selecting a different task in the newer table.

Before every edit, SmartPlanner rereads the task and rejects changed or unavailable preconditions;
it rereads the edited field afterward and reports an unverified outcome as unknown. Todoist's
documented task update does not expose a conditional version check in this integration. An external
edit between the final read and the unconditional write can therefore still be overwritten, including
human description edits during a lifecycle marker update. Post-write verification cannot recover such
an edit. Avoid editing the same task concurrently with an authorized Deadline reply.

The final description suffix beginning `**SmartPlanner metadata — do not edit**` is portable
lifecycle authority. Human text before it remains owned by the user. A malformed, moved, duplicated,
missing, or unsupported marker freezes writes. Rollback means disable recurrence apply and return to
preview; it deliberately leaves marker, sentinel, mappings, and historical events intact for repair.
Deadline hard/soft classification remains independently configured; disabling lifecycle does not
turn date preferences into Deadlines or authorize a semantic representation rollback.

Recurring Due movement preserves Todoist's full opaque tuple. A floating tuple (`timezone` present
but null) receives a planner-zone civil datetime; a fixed tuple with an IANA timezone receives a UTC
instant while retaining that timezone, preserving local wall-clock time across DST. Users complete
recurring tasks through Todoist's native recurring-completion behavior. SmartPlanner only observes the
result: it does not complete tasks, uncomplete them, or use Todoist's simplified REST/Sync `close`
operations, which live QA found can remove the future Due of a fixed-zone recurrence.

Mobile and voice capture use the same Todoist workflow: capture the task normally, then add its native
recurrence and Due. Post-cutoff tasks are classified automatically; pre-cutoff tasks stay in legacy-log
mode until `smartplanner-onboard` is added. Do not dictate or paste the SmartPlanner metadata block.
SmartPlanner owns that suffix and preserves the human description above it.

Under enabled lifecycle mutation authority (not preview), unambiguous external Todoist UI/API
recurrence, Due and current-Deadline edits are automatically adopted without another confirmation.
Reconciliation first checks fresh native state, intact occurrence/sentinel authority, compatible
projection baselines and durable planner operations. It updates only owned provenance and invalidates
old plans, preserving native fields and human text. Deadline-only edits retain the original preferred
date. Known planner echoes retain preference; unknown writes, damaged tuples and competing authority
stop for review and saved-tuple recovery rather than becoming supposed external intent.

To change monthly-on-the-5th to monthly-on-the-10th, edit the native recurrence in Todoist, not Deadline,
metadata or labels. Adoption preserves the live current Deadline. On native completion, a managed
successor's Deadline comes from fresh successor Due: January Deadline changed to January 10 with an
unchanged monthly-on-the-5th rule yields February 5, not February 10. No offset is inferred. Clear
external Due edits refresh an observed legacy candidate's pending source but do not onboard it or
bypass cutoff/request gates. A simultaneous count/rule change whose order cannot be established
requires review. Disabled lifecycle/preview does not acquire provenance-write authority from an edit.

Managed Calendar events retain one identity per Todoist occurrence and include series/occurrence
ownership metadata plus ID-only Todoist links. Historical occurrences are not cleanup candidates when
the active occurrence advances. If local application state is lost, start in preview, inventory the
valid Todoist lifecycle marker and matching managed Calendar occurrence metadata, and apply only when
they agree; deterministic UID lookup then rebuilds the active index without creating a duplicate.
Conflicting, corrupt, or duplicate provider authority is a stop condition. Rollback never deletes
provider events or metadata; disposable or obsolete history is removed only by an explicitly approved,
inventory-based cleanup using the QA runbook.

The daemon starts a dedicated Todoist `items` Sync poll immediately and repeats it every five minutes.
Its cursor and pending-delta inbox are atomically stored at
`applications_dir/recurrence/todoist-items-sync.json`, isolated from the legacy synchronizer token.
Restart drains the inbox before another fetch. Missing/corrupt cursor state bootstraps a full item
snapshot; empty deltas remain incremental no-ops. Poll transport/rate-limit failures retain the state
for the next cadence, while required-provider 401/403 responses stop the daemon. Todoist mutations are
not blindly retried: ambiguous results require a live re-read and matching preconditions.

Occurrence history is also durable under `applications_dir`: the active mapping remains indexed by
task, while `mapping-history.json` retains mappings by `(task ID, completed_count)`. Back up and restore
the complete applications directory with the other three state directories.

### Recurrence reconciliation guide

| Observed state | Required operator action |
| --- | --- |
| Same count with an unambiguous native Due, recurrence or current-Deadline edit | Enabled lifecycle automatically adopts owned provenance after reconciliation; regenerate stale plans, without extra confirmation or metadata editing. |
| Unknown planner outcome, conflicting authority, or completion plus rule-edit race | Preserve live state and journals; reconcile the saved intent or obtain explicit repair review, never relabel the mismatch as user intent. |
| User Deadline or `hard` edit | Treat the old plan/approval as stale and replan from the live value. |
| Missing sentinel with valid marker | Repair or explicitly retire management; never repeat first-observation conversion. |
| Missing, malformed, duplicate, moved, or unsupported marker | Preserve the raw description and stop writes until an explicit repair is reviewed. |
| Recurrence removed | Stop lifecycle advancement and explicitly reconcile the task into ordinary non-recurring planning. |
| `completed_count` jumps | Schedule only Todoist's current active occurrence; retain known history and review the reported unobserved gap. |
| Marker is ahead of an older current Calendar occurrence but behind the live task | Sync can retain the old interval as history only from an exact, verified and committed source with intact native-advancement authority. A uniquely matching committed `schedule-forward` or `projection-replacement` successor can be reused without rewriting it; only an older task-update bookkeeping timestamp may differ. Changed rules, edited events and competing copies still stop recovery. |
| Counter regression or incomplete recurrence tuple | Stop writes; capture provider state and investigate rather than rewriting authority. |
| Todoist committed but Calendar failed, or response was ambiguous | Preserve receipts/state, re-read both providers, and resume only the same occurrence after postconditions are classified. |

Forward sync checks for older current occurrences again after refreshing its task inventory, before
creating a newer occurrence. Native completion between the two inventory reads therefore uses the
same guarded history/replacement path. Conflicts still stop the cycle and retain its pending inbox;
this does not enable per-task conflict isolation or reconstruct unobserved occurrence history.

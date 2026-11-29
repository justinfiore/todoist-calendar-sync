# Design

## Context

See `proposal.md` for motivation. Owner decisions D1–D6 and automatic native-edit adoption (D7) are now confirmed and recorded below. This is a planning-only revision, not authorization to implement or change production. Source observations describe the inspected checkout, not behavior already delivered by this proposal.

### Repository evidence inspected

| Boundary | Observed behavior and consequence |
| --- | --- |
| `openspec/specs/planner-schedule-sync/spec.md` | Explicitly requires initial date-only reconstruction as all-day and withholds calendar-driven all-day/timed conversion. This is a deliberate contract change, not just a missing duration fix. |
| `domain/Task.groovy`, `recurrence/TodoistDue.groovy` | Date-only Due is represented as local start-of-day plus `allDayDue`; civil dates use the planner timezone. The midnight instant must not be mistaken for an appointment or cutoff. |
| `sync/RoutedProjections.groovy` | Extends a date-only projection to the next local midnight, ignoring effective duration for event geometry. Metadata still records effective minutes separately. |
| `sync/RoutedPlanningInputs.groovy` | All-day owned projections are not replaceable work; they become hard blockers. Noncandidate date-only tasks without coverage also synthesize whole-day hard blockers. Both paths must change, including manual and excluded tasks; changing only calendar event serialization is insufficient. |
| `scheduling/AvailabilityCalculator.groovy` | Hard blockers and managed outputs consume their full intervals. A global all-day exemption would incorrectly free genuine commitments. |
| `scheduling/PlanScorer.groovy` | Scores priority, Deadline, context, weather, conflicts, churn and fragmentation; no distinct date-only preference term is present. Removing blockers alone does not implement the owner's date preference. |
| `apply/RoutedPlanApplication.groovy`, `sync/GuardedScheduleUpdate.groovy` | Explicitly reject date-only members/Due writes. These guards must be narrowed only for separately authorized conversion, not deleted. |
| `sync/RoutedScheduleReconciler.groovy`, `sync/GroupScheduleTransform.groovy` | All-day calendar edits/transforms remain guarded. Common-baseline, ownership, occurrence and journal checks already exist and should be reused. |
| `domain/ProjectionMetadata.groovy` | Schema v1 distinguishes `allDay` and `historical`, but not date preference versus work. Single-member all-day geometry is deliberately exempt from finite-duration equality. A new semantic kind cannot safely be inferred from title or destination. |
| `adapters/GoogleCalendarApiGateway.groovy` | Serializes all-day events using `start.date`/exclusive `end.date`; timed events use `dateTime`. Standard event creation does not emit transparency. Some raw-preserving operations retain provider transparency, but the normalized event model has no first-class transparency field. |
| `adapters/CalDavHttpGateway.groovy`, `domain/CalendarEvent.groovy` | Uses `VALUE=DATE` versus timed DTSTART/DTEND. Normalized event model does not distinguish a nonbusy task marker. Provider representation and verified readback need explicit treatment, not only planner-side classification. |
| `domain/Task.groovy` duration resolver, `config/PlannerConfig.groovy`, example config | Existing order is positive native duration, first matching configured case-insensitive label in task order, configurable default (builder default 30). Example mappings are `t15`, `t30`, `t60`, `t90`, not the owner's `t1`/`t2` hour vocabulary. |
| `TodoistCalDavSync.groovy` legacy event builder | Legacy recognizes a `t` prefix only with label length less than 3: `t1`–`t9` mean hours and `t0` means default 30. Longer-label minute branches are unreachable through that filter. Do not copy this parser or claim `t15` worked there. |
| `recurrence/GuardedRecurringDueUpdate.groovy` | Saves/revalidates full recurrence tuple, preserves non-Due state, verifies readback and permits one intended-update repair from saved values. Lifecycle changes stop repair. Null-versus-missing timezone semantics are deliberate. |
| `recurrence/RecurrenceLifecycleManager.groovy` | Separately enabled initialization can preserve existing Deadline or copy source Due's date for eligible new/onboarded recurring tasks. Managed completion advancement replaces Deadline from the fresh successor Due, including for a marker originally sourced from an existing Deadline. Ordinary scheduling must not expand or accidentally invoke that authority. |
| `recurrence/LifecycleClassifier.groovy`, `LifecycleMarkerWriter.groovy`, `TodoistItemsPoller.groovy` | Same-occurrence native recurrence/Due/Deadline drift currently freezes lifecycle mutation except for the existing authorized Deadline-reply receipt. Saved tuple fingerprints, last verified/planner Due, command/generation markers and operation journals support reconciliation, but are not proof that arbitrary unmatched data is a user edit. Automatic adoption is proposed new behavior. |
| `migration/LegacyCalendarMigration.groovy`, `state/PlanStore.groovy`, `domain/PlanHash.groovy` | Existing manifest, parity, journal and routed-source/approval binding provide reusable mechanisms, but must include representation semantics, original preference and duration/policy changes. Old saved plans cannot silently acquire conversion authority. |

Paths without an application prefix above are under `app/src/main/groovy/todoistcaldavsync/planner/`. Legacy builder is under `app/src/main/groovy/todoistcaldavsync/`.

The unarchived `add-deadline-recurrence-support` and `deadline-policy-and-risk-feedback` changes contain implemented recurrence/Deadline contracts not yet present as standalone main capabilities. Their older soft-by-default language conflicts with the newer configurable hard-default Deadline policy. This proposal uses the newer independent `DeadlinePolicy`, not a new default or literal-label heuristic. Archiving this proposal must not silently erase either lifecycle contract.

### Owner context, separate from local verification

The owner confirmed “prefer the task's date, but allow another day,” native duration before legacy labels before 30 minutes, and no date-only whole-day blockers. Subsequent decisions authorize choosing an available time within a manual date-only task's date while preserving manual timed placements, normal planning authority for first time assignment, successor-Due-based managed Deadline advancement without offsets, and automatic adoption of unambiguous Todoist edits. Nonbusy date markers and same-day/nearest-day/earlier-tie preference are accepted. Duration-label edge cases stay in the other thread. The owner already reviewed nonrecurring Dues and added Deadlines where warranted: no blanket nonrecurring Due-to-Deadline migration is appropriate. Legacy 09:00 projection defaults do not establish intentional appointments.

The separate [duration-label thread](https://ampcode.com/threads/T-01a228b9-10c9-74f0-b5a6-ad0c87e85059) was reported still under verification in the [parent thread](https://ampcode.com/threads/T-01a17b38-80be-73b1-88c5-b6ddb0df63c9). That is contextual evidence, not proof of landed code or effective runner configuration. No production configuration, task, calendar or provider behavior was queried here.

## Goals / Non-Goals

**Goals:** Separate raw Due date-form, preferred civil date, applied timed interval, and Deadline authority; make finite scheduling possible without day-long capacity loss; retain verified current occurrence and manual protections.

**Non-Goals:** Replace Todoist recurrence parsing/completion; add recurrence offsets or a second rule system; infer missed occurrences; bulk convert nonrecurring Due into Deadline; design duration-label conflict policy; redesign legacy sync, routing, batching, or Deadline urgency; execute migrations; enable production writes; select task-specific onboarding scope.

## Decisions

### 1. Separate date semantics from interval semantics

Retain raw `TodoistDue` including date-form and recurrence tuple. Add explicit per-occurrence preference provenance rather than redefining every `allDayDue` consumer as timed. Store the preferred `LocalDate`, planner timezone, source (user versus planner), last verified planner Due, and occurrence identity in portable versioned provenance. Reuse recognized on-task suffix conventions where task-side durability is required; keep projection metadata as corroborating recovery evidence, not authority to override a newer task marker/user edit. Do not initialize the recurring Deadline lifecycle just to store a nonrecurring preference.

Plan storage, copies of `Task` (including override paths in the orchestrator), hashes, preflight snapshots and recovery must preserve these semantics. Task and projection provenance writes are separately journaled and verified while preserving the human description prefix. Missing/conflicting preference provenance after a planner conversion is a repair condition, not permission to treat planner Due as a new user preference. An unconverted date-only Due supplies the initial preference directly. A reconciled user Due edit supersedes old preference; a timed user edit remains subject to existing manual-move protection, not an excuse to optimize it immediately.

Alternative: use the new timed Due as the next preferred date. Rejected because it ratchets the preference on every move. Alternative: preserve the date only in local plans. Rejected because restart/state loss or reconstruction would lose the owner's intent. No new Deadline is used as a storage shortcut.

### 2. Date preference ranks placements, not feasibility

Confirmed D3: preserve existing feasibility, hard-capacity and urgency decisions; among otherwise equivalent candidates rank preferred start date, then absolute civil-day displacement, then earlier start. No artificial minimum/maximum day displacement beyond the existing horizon for ordinary tasks; manual date-only has the within-date restriction in decision 4. Use civil dates, not elapsed 24-hour periods. The preference is weaker than Deadline urgency/protected placement and never clips a slot as if it were Deadline.

Integrate at the placement comparison/scoring boundary and candidate generation: enumerate working-window candidates on the preferred day as well as alternate days, including an interior day start when a free interval spans dates. Evaluate each member's own start/date when batching, not only the focus block's first member. Keep deterministic ordering, existing context/weather feasibility and finite duration. An off-date explanation is distinct from Deadline lateness. Test preferred-day selection with symmetric non-date score factors so an absent preference term fails; separately test stronger urgency/feasibility overriding it.

### 3. Keep date markers visible but nonbusy

Confirmed D1: unscheduled date-only tasks retain an individual all-day **date marker**, explicitly typed in a new projection schema and nonbusy both in provider free/busy and planner inputs. Do not create a synthetic 09:00 or midnight finite session. Do not change genuine all-day classification or globally ignore all-day events. Native Google transparency / CalDAV TRANSP behavior must be serialized, read back, compared in operation postconditions, and carried through event copies and replacement. The provider capability must fail closed if it cannot verify the chosen nonbusy representation.

Introduce semantic `date_preference` versus `work` distinction in portable projection metadata; keep the actual schema shape minimal. A date marker's local-midnight interval is display geometry only. Work member intervals still must equal resolved durations. Historical date markers must remain nonbusy and must not claim work occurred; historical work intervals retain existing behavior. Protect ownership/UID collisions and exact event versions. Date markers are never focus groups and never seed frozen midnight placements. Once timed work is authorized under normal planning-mode rules, preserve stable occurrence identity, replace the marker using the same logical UID/resource when supported, and verify busy timed coverage exactly once.

Alternative: no marker until work is scheduled. Simpler and avoids transparency support, but removes calendar visibility; owner selected visible nonbusy markers instead. Alternative: a tentative timed placeholder. Rejected because it invents scheduling authority and makes manual/default times look intentional.

### 4. Manual date-only permits choosing time within that date

Confirmed D2 supersedes the initial recommendation to exclude all manual tasks. An otherwise eligible manual date-only task may receive a finite available interval wholly within its specified civil date, subject to work windows, horizon, capacity and independent Deadline constraints. If no such interval fits, including a past date, leave it unscheduled/nonblocking with an explanation rather than move it to another day. Do not waive other inclusion/routing rules. Keep the manual label; after time assignment, protect the resulting timed placement under existing manual rules. Apply this narrow exception consistently through eligibility, candidate filtering, planning inputs, apply preflight and member protection without making all timed manual tasks movable. Do not use a focus-group transformation to evade manual interval protection.

Before assignment the task has a nonbusy date marker, so both owned-projection and no-projection fallback paths must avoid day blockers. Genuine calendar all-day commitments continue to reserve time according to their configured role. No new all-day-task label is proposed.

### 5. Use normal conversion authority; retain guarded writes

Confirmed D4: first date-only-to-timed assignment uses the same authority as ordinary SmartPlanner scheduling, without an extra conversion-specific approval. Approval-required modes still require the normal matching approval; safe-only or unattended modes still enforce their existing safety/eligibility gates, but date-only status alone adds no confirmation requirement. Bound intent includes original date, selected interval, duration source, effective Deadline mode and occurrence. Preview remains read-only. Sync-only creates/reconciles markers and existing schedules; it never chooses times. Calendar date-form edits, including dragging the marker to the hourly grid, remain conflicts under the existing guard. One-sided timed-to-date-only edits made in Todoist may be mirrored as markers, preserving native duration; group members use existing split/replacement recovery.

Extend `RoutedPlanApplication` and `GuardedScheduleUpdate` with proof of this exact mode-authorized intent, not a broad `allow all-day` bypass or overloading the existing undated-task `allowNewDue`. Bind representation policy/schema, preferred-date provenance, duration resolution/config and Deadline mode to source/operation identity and approvals where required. Invalidate old pending plans before rollout. Preflight all members/resources, journal intended changes before writes, verify Todoist/provenance before dependent calendar changes, and commit the common baseline only after all postconditions reconcile. If Todoist succeeds and calendar fails, leave a visible pending operation, block overlapping work, and resume from live evidence rather than revert Due or duplicate the marker.

The Due conversion does not materialize a fallback duration as native duration. Only existing authorized duration edits (such as later calendar resize) may do so. Existing native duration, Deadline, content, labels, priority and completed count remain guarded. Provider APIs lack cross-system atomicity; do not promise it.

### 6. Native recurrence and Deadline lifecycle remain separate

Use the complete live recurrence tuple through the existing shared guarded update for date-only conversion as well as later timed moves. Preserve expression/language/recurring flag verbatim, missing-versus-explicit-null timezone handling and the bounded intended-update repair. Never issue recurring datetime-only POST, reinterpret natural language, complete/reopen, or emit RRULEs.

Preference state is per occurrence. Native completion advances identity by authoritative completed-count/lifecycle evidence; retained history covers only observed prior intervals. An advanced date-only Due becomes a new marker/preference, while a timed successor remains timed. Do not assume the provider will strip a planner-selected time on completion. Completion-relative rules and fixed-date rules can react differently to rescheduling even when expression bytes survive: isolated live acceptance is required before enabling this feature for recurring tasks. Missing tuple, unexplained count, marker drift or native advancement during write stops dependent mutations.

Confirmed D5 retains the existing managed advancement model. The recurrence initializer/advancer may independently create or advance Deadline under explicitly enabled onboarding policy. This feature neither activates nor suppresses it. Existing Deadline is preserved at onboarding and during ordinary scheduling/representation upgrades. A valid external current-Deadline edit is adopted under decision 8. On verified native completion, managed Deadline is replaced with fresh successor Due's local date, regardless of the previous occurrence's original or manually edited Deadline. For monthly-on-the-5th, January Deadline changed to January 10 leads to February Deadline on February 5, not February 10. No offset rule is stored or inferred. Changing the actual recurrence means editing native Todoist Due recurrence, not Deadline or SmartPlanner metadata. Remaining nonrecurring Dues are not candidates for automatic Deadline creation.

### 7. Duration work is an integration dependency, not assumed delivery

Use one shared resolver contract across preview, sync, apply, batching and migration. Verify the independently delivered legacy-label behavior and actual configuration before implementation acceptance. Required controls include native 45 over `t1`, `t1` = 60, `t2` = 120, and no recognized label = 30. Do not copy the legacy length-filter bug. Existing configured minute labels remain supported by the shared resolver's approved contract.

Confirmed D6 leaves multiple/conflicting duration labels and related configuration edge cases to the separate duration work. They are not new owner decisions or bespoke acceptance gates here. This change consumes that work's shared resolver without another parser or a new conflict policy; retain the owner's native-first/label-next/30-minute fallback contract. Do not assume delivery or effective runner configuration. Invalid native duration follows shared validation, not silent data repair.

### 8. Automatically adopt unambiguous native Todoist edits

Confirmed D7: the external Todoist edit is sufficient user authorization; do not ask for a second confirmation merely to accept valid recurrence, Due or current-Deadline changes. Both UI and external API edits are supported. SmartPlanner is not required to identify a human actor: it must distinguish known planner operations from unambiguous external state changes using verified baselines and durable write records. This is new lifecycle reconciliation behavior; the current same-count drift freeze does not implement it.

Before adopting, reread the active task and establish valid task/occurrence identity, complete native recurrence tuple, supported intact marker/sentinel authority, and compatible projection/common baselines. Reconcile overlapping journal operations and their saved intended tuples/postconditions first. A matching planner echo completes/reconciles its recorded operation and never resets the preferred date. An unmatched value is not automatically external intent: an unknown write, damaged tuple or conflicting metadata must not be laundered into a newly accepted recurrence. Preserve the existing bounded recurring repair contract and stop on genuine uncertainty.

For an unambiguous external edit, journal the old baseline, observed native fields and intended provenance update. Verify the current native tuple, Due, Deadline, duration, completed count, labels, content and human description prefix remain unchanged by adoption; update only the recognized owned suffix/baselines. Update recurrence fingerprint/last-verified Due and current Deadline observation as applicable, distinguish the new external Due from the last planner-authored Due, and invalidate stale approvals/plans before further scheduling. A Deadline-only edit does not reset the date preference. A reconciled native timed Due remains protected according to existing manual-move policy. Adoption does not itself pick a work time or apply a calendar proposal; subsequent sync and planning keep their independent authorities.

Initial classification accepts the complete live native rule. If an already observed legacy candidate receives an unambiguous external Due edit before onboarding, refresh the pending user-source date and saved tuple rather than onboarding from an obsolete captured source. Planner echoes do not refresh that source. Do not auto-onboard a legacy task or bypass cutoff/eligibility/request gates; preserve any existing native Deadline. If a rule changes from monthly-on-the-5th to monthly-on-the-10th, adopt that rule without independently deriving a new current Deadline. Preserve the live current Deadline unless the external edit also changes it; after native completion the successor's fresh Due determines its managed Deadline.

Adoption is idempotent and resumable: unknown suffix writes require live readback before continuation, with no stale metadata replay onto an advanced occurrence. A completion/rule-edit race whose order cannot be safely established requires review; an increasing count alone must not hide a competing native edit. Recurrence removal retains the existing explicit transition out of recurring management rather than being treated as an ordinary rule change. Missing/conflicting authority remains a repair condition. Never direct the user to edit/delete the metadata suffix or toggle seen/onboard labels as a workaround. Preview reports the prospective adoption without writes; disabled lifecycle authority cannot gain mutation permission from the existence of an external edit.

## Risks / Trade-offs

- [Nonbusy in planner but busy in Calendar] → Verify provider free/busy semantics and raw transparency as well as planner capacity; representation-only metadata is insufficient.
- [All-day exemption frees a holiday or absence] → Require positive verified task-marker kind and occurrence; retain ordinary calendar-role rules for everything else.
- [Preference storage increases writes] → Store only durable per-occurrence intent, reuse suffix/journal boundaries, preserve human text, and make provenance writes visible under normal scheduling/lifecycle authority; withhold ambiguous drift, not clear external edits.
- [Current Deadline edit mistaken for a recurrence offset] → Preserve it for the current occurrence, then use fresh successor Due on completion as confirmed in D5; never infer an offset.
- [Broken planner write mistaken for a new user rule] → Reconcile saved intended tuples, command outcomes and live evidence before automatic adoption; pause only affected work when attribution/state is genuinely unsafe.
- [Native recurrence tuple preserved but completion semantics shift] → Test actual provider next occurrences for fixed and completion-relative rules in isolated accounts, then obtain separate production approval.
- [Version skew or rollback reintroduces day blockers] → Block affected planning until representation parity; unknown schema is not trusted as free, and old writers remain stopped.
- [Parallel duration work or runner config differs] → Require integration checks and sanitized effective-config verification; do not infer from examples or copy credentials.

## Migration Plan

1. Use confirmed D1–D7 and obtain a separate apply request before implementation. Reconcile unarchived recurrence/Deadline specifications, especially same-count drift handling, and duration-label delivery; do not archive another thread's change as part of this work.
2. Implement versioned readers/writers and preview diagnostics before enabling conversion. Invalidate old approvals and reject unknown semantics rather than widening v1 authority. Coordinate writer/schema versions and pending operations.
3. Run local/fixture and WireMock acceptance. Add isolated authorized Google/CalDAV acceptance for transparency, date/dateTime conversion, DST, native recurrence rescheduling and completion. No external writes are authorized by this proposal.
4. Inventory legacy and existing planner projections separately under read-only defaults. Legacy 09:00 defaults must be compared against fresh raw Due, not treated as appointments. Positively identify current date-only resources, exclusions, versions, human edits and restoration payloads. Do not touch history, uncertain associations, genuine all-day events, or task dates.
5. After separate operator approval and backup verification, stop overlapping legacy/old planner writers, hold mutation loops, drain/reconcile pending operations, and journal the exact version-bound representation upgrade. For legacy handoff retain the existing delete-before-reconstruct gate. Existing planner projections need no blanket legacy deletion; upgrade in place where verified safe.
6. Verify marker date, nonbusy provider semantics, effective duration/source, unchanged task fields/occurrence, portable metadata, destination and one logical active representation. Distinguish `date_preference`, timed work, undated/no-event, and excluded/unroutable outcomes in parity. Refuse a new optimized plan until required parity is verified.
7. Separately enable planning previews, then finite conversions under the configured normal planning authority and native-edit adoption under enabled lifecycle authority. Retain sync versus apply authority separation. Apply recurring conversion only to the reviewed population that passed live acceptance; use confirmed successor-Deadline policy without additional per-edit confirmations.
8. Rollback is separately reviewed and conditional on live versions; never overwrite post-upgrade human edits or restore an older task schedule. Restoring old busy all-day representations requires affected planning stopped, backups and parity checks. A binary downgrade alone is not a safe semantic rollback.

## Confirmed Owner Decisions

The owner confirmed these decisions in this thread. No D1–D7 product-choice questions remain open. Duration delivery, specification reconciliation, isolated provider acceptance, and production rollout approval remain integration/operational prerequisites, not new requests to reconfirm these choices.

| ID | Owner choice | Confirmed policy |
| --- | --- | --- |
| D1 | Calendar representation | Visible nonbusy all-day date markers until timed work is scheduled; genuine all-day commitments retain their roles. |
| D2 | Manual date-only | SmartPlanner may choose an available interval wholly within that date; no fit means unscheduled, not another day. Keep the label and protect resulting timed placement. |
| D3 | Date preference | Otherwise equivalent choices prefer same civil day, nearest day, then earlier on ties. Deadline urgency, feasibility and protected placements win. |
| D4 | Conversion authority | Use normal SmartPlanner scheduling authority, without an extra first-conversion confirmation. Sync-only never chooses times; calendar date-form edits remain conflict-guarded. |
| D5 | Managed recurring Deadline | Preserve current Deadline during scheduling and accept valid current edits; after completion use fresh successor Due's date, even after a manual prior-Deadline change. No offset system. Native Todoist recurrence remains authoritative. |
| D6 | Duration integration | Native duration, then recognized legacy label, then 30 minutes. Leave multiple-label/configuration edge cases to the duration thread; no second parser or new owner gate here. |
| D7 | Native-edit adoption | Automatically adopt unambiguous native recurrence/Due/current-Deadline edits without another confirmation, update only owned provenance and invalidate stale plans. Reconcile planner echoes; pause genuine conflicts/unknown outcomes/unsafe authority. Never ask users to edit metadata. |

## Verification Performed For This Proposal

Read-only source/spec/test inspection established the paths above, including existing `TaskSpec` duration and DST scenarios and `ProjectionMembershipE2ESpec` manual/all-day and protected-planning scenarios. Parent-thread context established owner choices and parallel-work status, not current runner state. `openspec validate smartplanner-date-only-due --strict` passed ("Change 'smartplanner-date-only-due' is valid"); `openspec status --change smartplanner-date-only-due` reported all four planning artifacts complete. Git status showed only the new proposal directory, with no application, configuration, or main-spec edits. No application test run, live provider acceptance, production inspection or production mutation is claimed by this planning-only change.

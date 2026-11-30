# Design

## Context

See `proposal.md` for motivation and the three capability deltas for behavior. The plan originally used `77d8fbb301ffb271e0ba6f8f05da32011838d8f8`. It is rebased onto `master` at `8d9addc85887e15c82290893b4c3c404cd5ea61d`, including PR #21's Deadline policy, PR #23's routed sync, date-only Due scheduling, calendar-scheduled planning runs, and calendar sync hardening. The earlier PR #21 source review at `1f296564d50bbed9ec8c46bf2ffe9cefbfaae34a` is historical; the integration assessment below uses the merged source and existing regressions, not an assumption that all earlier findings remain open or that a merge proves every guarantee.

Existing extension points:

- `PlannerConfig.contextsFor` already matches any context label case-insensitively. `TaskContext` contains preferred windows and score adjustments, but no energy/focus levels or restrictive window mode.
- `PreferredWindow` parses day groups and local hours. Existing preference scoring uses overlap, not full containment; preserve that behavior for old contexts.
- `PlanScorer` combines priority, urgency, contexts, batching, and stability. `DeterministicScheduler` and `ProjectBatcher` build candidate units; the latter groups within a project, resolved destination, and compatible context signature. Cross-project learned grouping therefore needs changes at candidate generation, not just a new score term, while retaining destination isolation.
- `Task` has task/project identity, labels, duration, and recurring occurrence identity (`taskId`, `completedCount`). Task snapshots and `updated_at` do not establish who moved a task, and disappearing from open tasks does not establish completion.
- `Plan` already holds `PlanningExplanation` entries and `PlanStore` persists snapshots. Reuse these rather than generate explanations independently after scheduling.
- Application mappings and calendar writeback echo detection distinguish known planner writes. They do not prove every other change was human-authored.
- Routed planning and application bind the reconciled current source, routing fingerprint, occurrence membership, projection revision, and schedules. `ApplicationStateStore` records verified projections and durable routed operations; pending operations block overlapping planning until reconciled.

## Goals / Non-Goals

**Goals:** Extend existing scheduling/configuration boundaries; make learning deterministic for fixed configuration, observations, and reference time; keep proposal explanations tied to the saved decisions; preserve provider and apply safety.

**Non-goals:** Task-description analysis, LLM-generated labels, estimating actual execution times from check-offs, changing Todoist priority/Deadline, changing task precedence, merging tasks, automatic Calendar application, modifying the legacy service, or accessing the runner. This change is planning only; any future implementation needs separate authorization.

## Decisions

### 1. Extend contexts and add separate personal profiles

Keep `planner.tasks.contexts` as the label classification source. Add optional energy/focus levels and a timing rule mode to its entries; reuse `match_labels` and local window syntax. Categories have no implicit labels. Keep existing contexts as preferences unless the new timing mode is explicitly selected. Resolve matching windows as a union and dimension levels as independent maxima, independent of label order.

Represent energy/focus availability in a new `planner.scheduling_profiles` section using the same day/local-window parser and planner timezone. Use low/medium/high levels; uncovered periods and tasks lacking a dimension are neutral for that dimension, not implicitly low. Reject contradictory overlapping profile levels instead of depending on config-map order. Validate profiles and hint fields before provider I/O. Preserve the current parser's overnight-window limits and document splitting an overnight profile at midnight rather than silently changing old window semantics.

Alternative: reserve morning/focus labels globally or parse descriptions. Rejected: the owner requires configurable label sets and labels-only interpretation in this change.

### 2. Separate feasibility, precedence, and placement preference

Retain calendar capacity, hard Deadline feasibility, and frozen/manual protections as non-negotiable. Keep the Deadline policy's task precedence independent of hint and learned scores. Restrictive timing windows require the task's full placement interval to fit a matching window; retain overlap scoring for legacy preferred windows.

Evaluate timing-conforming placement before Deadline-driven exceptions. If no conforming allocation can meet a native hard or soft Deadline but an otherwise eligible allocation can, permit out-of-window placement and save its reason. Never treat a high learned score as authorization for that exception. Check member durations, individual windows, and individual Deadlines inside every bundle. A unit that cannot meet those checks must be split or fall back to single-task placement.

Energy/focus mismatch is a bounded placement preference, not an exclusion. Apply learned terms only among feasible placement/grouping alternatives that preserve precedence; do not insert them into the task-order comparator. Candidate scoring needs an explicit boundary here because the existing scorer mixes urgency and placement terms.

Alternative: add one large learning bonus to the existing combined task/placement score. Rejected: it could accidentally reorder scarce-capacity allocation and defeat the owner's placement-only decision.

### 3. Use distinct collection and influence controls

Proposed configuration keys under `planner.learning`:

- `collect_observations: false`
- `use_learned_preferences: false`
- `evidence_threshold: 3`
- `evidence_half_life_days: 30`
- `missed_slot_grace_hours: 24`
- `task_to_project_weight_ratio: 2`

Both booleans default off. Collection-only mode records evidence without applying it. Influence-only mode reads retained evidence without collecting more. No learning-specific provider requests or observation writes occur when collection is off; existing unrelated planner reads continue normally. Both off avoids learning-state work beyond checking the configuration. Retained timestamps are never reset; compute decay at evaluation time, so turning switches off needs no background decay process.

Reject non-boolean switches, nonpositive thresholds/half-lives, negative grace durations, and task/project ratios that do not give task-level evidence greater weight. These key names and validation details are design choices, not new labels the owner must create.

### 4. Keep an occurrence-aware local evidence ledger

Add one versioned learning store following the project's atomic-write patterns. Record minimal facts: observation ID, task/project identity at observation time, occurrence identity, applied slot identity/start/end, normalized configured characteristics, outcome type, reference time, and attribution provenance. Do not retain task descriptions, credentials, or provider payload backups. Store stable observation identity, not just mutable aggregate counters, to deduplicate polling and restarts.

Collect missed-slot evidence only for actual applied slots, never proposed-but-unapproved ones. An unchanged task occurrence observed still incomplete after slot end plus grace is eligible. Completion before grace excludes the miss; missing tasks, failed reads, and unresolvable recurrence transitions are unknown, not misses. Use recurring occurrence advancement to avoid attaching the old slot's miss to the new occurrence. Do not backfill observations from periods when collection was disabled simply because the task is still overdue on re-enablement.

For moves, require positive provenance identifying a human action plus source/target placement. Known application receipts and writeback echoes exclude planner-origin changes; native recurrence transitions are a separate class. Unknown authorship is excluded, not given a weak weight. Existing REST task timestamps alone cannot support the human-move path. The implementation must connect a supported read-only provenance source when available and document its actual coverage; it must not claim that excluding known planner writes proves authorship. If no supported source supplies provenance, that class remains unavailable and the limitation must be reported before claiming implementation complete.

Use a move to support a tentative placement preference toward the chosen period and away from the abandoned period, not proof of execution there. Misses provide negative evidence about a period. Completion marking time is never positive evidence of an execution period. Cross-project grouping uses configured characteristics plus qualifying task/project evidence; do not introduce an unapproved global label-level evidence pool.

### 5. Gate on decayed evidence before applying task/project weights

For an observation with age in days \(a\), configured half-life \(h\), and fresh source weight \(s\), compute \(w(a)=s2^{-a/h}\). Ordinary placement observations and explicit grouping feedback have fresh weight one; task-specific separation moves have weight 0.5, and generalized explicit grouping feedback has weight 0.5. Gate each directional pattern at each applicable scope using the sum of these weights against the threshold; apply the task/project scheduling multiplier only after qualification. At the default settings, three unit-weight observations aged 30 days total 1.5 and no longer qualify.

Keep directional support for competing patterns rather than turning every observation into an accumulating positive bonus. Normalize qualifying task and project contributions separately so a large project history cannot win merely by volume, then combine using the configurable default 2:1 ratio. Bound total learning placement influence; select coefficients capable of outweighing an energy/focus preference while never outranking feasibility/precedence. Store the chosen score components and evidence snapshot with the plan. Exact scale is an implementation detail to validate using competing-placement fixtures, not a product tuning questionnaire.

Older evidence is retained while switches are off and continues to age. This first change does not introduce destructive automatic pruning or a new reset command.

### 6. Extend grouping candidates without fabricating a shared project

Extend the current batching path to consider both project-related and characteristic-related candidates when learned scheduling is enabled and qualifying grouping evidence exists. Consider cross-project candidates by configured context/characteristic signatures rather than descriptions. Keep project identity on each member; audit `SchedulingUnit` and renderer assumptions that currently describe one project. Respect the existing batching enablement, duration limits, buffers, and single-task fallback.

A grouping preference chooses adjacency/packaging among safe placement alternatives; it does not consume capacity needed by higher-precedence work. Compare against an ungrouped control and retain member-level intervals for apply. Planner-created arrangements, their approval, and adjacency alone do not establish positive grouping preference.

Explicit human grouping or ungrouping feedback supplies positive or negative evidence, respectively, for selected tasks at fresh weight 1.0, and at 0.5 for eligible similar-task patterns. A positively human-attributed move of a task out of a verified group supplies tentative negative evidence at 0.5 for that task and its former group members only; do not generalize that move. Unknown authorship, sync echoes, and group changes without a verified human move supply no such evidence. Negative evidence discourages rather than prohibits grouping; explanations identify its influence without claiming intent as fact. Each direction and scope qualifies independently using decayed source weights, and one action counts once per pattern despite retries, redelivery, or projection into multiple scopes.

A proposal-bound Slack reply such as “group tasks 2 and 5” or “don't group tasks 3 and 4” is a candidate explicit action: bind references to the exact proposal, resolve ambiguous references before recording, and acknowledge the selected tasks. Recording feedback does not itself apply a plan or move tasks, and collection-off records no observation. Exact interaction and authorization details require design against existing feedback machinery. Similar-task matching for generalized grouping feedback requires a shared project OR a shared configured characteristic; either alone suffices even when both fields are available. Shared characteristics alone do not pool project-level evidence or assign tasks to a shared project.

In routed mode a focus event may contain members from different projects only when every member resolves to the same managed destination and remains otherwise compatible. Different destinations may be scheduled adjacently as separate projections; never combine them or invent a shared route. Preserve destination/rule fingerprint, occurrence membership and ordered member intervals when forming candidates and applying approved plans. Audit the current single-project block title/project assumptions without assigning all members to the first member's project.

### 7. Render a concise deterministic explanation from saved evidence

Add `planner.messaging.explain_scheduling_decisions: true`, independent of both learning switches. Populate `PlanningExplanation` entries during scheduling with significant factors: timing compliance/exception, energy/focus suitability, qualified task/project learning, and learned grouping. Persist evidence reference time, applicable configuration identity, and contribution summaries as part of the plan snapshot; integrate schedule-affecting inputs with existing plan identity/approval checks.

`MessageRenderer` appends a concise closing paragraph from these entries. Do not call an LLM just to rationalize the schedule. When the toggle is off, omit only that explanatory section, not risk warnings, conflicts, or approval information. Re-rendering a saved plan must not consult today's learning state to explain yesterday's choices. Existing generic score-only diagnostics are not sufficient to claim that a learned pattern actually influenced a decision.

### 8. Integrate with the independent Deadline policy and feedback path

Reuse PR #21's `DeadlinePolicy` classification, constraint cutoff, local-day windows, and `identity()`. Deadline mode comes from native Deadline presence, `planner.tasks.default_deadline_mode`, and configured `hard_label`/`soft_label` overrides, independent of recurrence enablement; hard wins a label conflict. The literal `soft-deadline` label has no implicit meaning without configuration. Keep hard/soft urgency windows under `planner.tasks` separate from hard/soft warning windows under `planner.messaging`; all four dependency defaults are seven local days. Hint categories, energy/focus suitability, learned contributions, and explanation visibility do not redefine that policy or suppress its warnings.

Reservation must evaluate the same member timing rules, buffers, hard cutoffs, and split fallback as real placement. An optional bundle that cannot fit whole does not establish that its hard members are infeasible. Likewise, a mixed hard/soft bundle must not inherit its early hard member's precedence to consume another hard task's only feasible capacity. Compare grouped and ungrouped alternatives and split when necessary. Protecting precedence requires capacity checks as well as keeping learning out of the task-order comparator.

Preserve the existing plan identity/approval mechanism, including schedule-affecting hint and evidence inputs. Store the explanation's reference time and configuration/evidence identity alongside the saved plan. Conversation `deadlineRisks` and `deadlinePolicyIdentity` must describe the exact newly published proposal; replace risk rows even when the new list is empty. Toggling explanations cannot renumber rows, retarget feedback, or change policy identity. Reuse `replanInThread` for ordinary replans and the durable `publishDeadlineSuccessor` path for Deadline revisions, including their existing publisher and conversation registration. Revised Deadline replies retain the exact proposal-prefix binding; explanations cannot weaken it.

Keep old proposals non-approvable before a Deadline mutation may start, including ambiguous outcomes. Preserve receipt-backed recovery without replaying native writes, policy checks on approval and safe apply, and the planning-run barrier for unresolved Deadline revisions. Do not extend that barrier to ordinary failed replans, which retain their separate recovery path. Prepared successor messages and conversations must retain the same saved explanation evidence across publication failure and restart; a retry must not silently regenerate an explanation from newer learning data.

Classify an authorized Slack Deadline/priority edit separately from a human move of an execution interval. Its lifecycle acknowledgement and planner-generated successor placement do not establish human time-of-day or grouping preference. Exclude those events from human-reschedule evidence; a later applied slot can still produce an independently qualifying missed-slot observation under the normal rules.

The merged source clears successor risk rows even when empty, uses a per-call handler result instead of shared success state, loads only verified receipt IDs, rejects removed Deadlines, and checks current policy before approval/safe apply. It also includes the scorer regression for in-window hard/soft Deadlines exactly at the horizon. Preserve these as existing safeguards, not unfinished feature work. The horizon scheduler fixture is a compatibility control: it passed before and after the scoring fix and therefore does not establish reproduction of that bug.

Remaining scheduling checks are not satisfied merely by the merge: `hardCommitmentsStillFit` still tests whole units without the scheduler's split fallback; hard-peer filtering has a fallback that can admit a whole mixed bundle; soft scoring still saturates urgency from candidate lateness rather than overdue-at-reference-time. Master now estimates usable capacity across remaining fragments rather than just the candidate fragment, but still supplies zero competing minutes to scarcity. Exercise member-level and competing-placement scenarios when integrating hints and learned grouping, and resolve or explicitly report violations before claiming those guarantees. Do not treat these limitations as behavior to preserve or authorize implementation through this planning-only revision.

Todoist's final reread and unconditional update are not a compare-and-swap transaction. PR #21 records the owner's acceptance of an external edit racing that write, including lifecycle description updates; post-write verification cannot recover overwritten human edits. This plan preserves that limitation and grants no additional native edits or live access. Unknown authorship remains excluded from learning despite that accepted write race.

### 9. Preserve routed sync, membership, and approval boundaries

Independently enabled sync mirrors verified current schedules and permitted manual edits; it does not authorize the optimizer to select new work times or apply a proposal. Preview with sync/lifecycle mutation features disabled remains read-only. A synced current placement is not an approved plan placement merely because sync projected it; the existing applied-slot rule for missed evidence remains unchanged.

Use verified occurrence/projection baselines and routed operation journals to identify known planner/sync writes, echoes, membership transitions, and pending or ambiguous operations. Exclude them from human-move and positive grouping evidence. A one-sided change against a verified common baseline can authorize sync under its own rules, but does not by itself prove human authorship; continue to require positive provenance and exclude uncertain authorship. Do not collect observations from partial reads, unresolved conflicts, or pending replacement operations as if they were verified outcomes.

Member moves, splits, completion, deletion, loss of Due/eligibility, and recurring advancement use the existing member-departure and historical/current-occurrence rules. Keep unaffected members' schedules and occurrences intact; neither an absent task in a partial response nor a group replacement establishes completion or preference. Interrupted group replacements retain journal-bound identities and block dependent or overlapping work until reconciled; recovery and echoes must not duplicate observations or produce preference evidence.

Integrate hint/evidence identity with the existing routed source and approval binding rather than replacing it. A changed task schedule, native/effective duration, occurrence, resolved destination/routing fingerprint, projection membership/revision, or required calendar input must invalidate stale approval before dependent writes. Preserve reconciled current/manual placements and unrelated blockers; unknown required calendar data is not free capacity. Saved explanations and their risk bindings describe the exact proposal and cannot bypass routed apply preconditions or grant sync, writeback, or Calendar apply authority.

### 10. Preserve date-only and calendar-run contracts

Date-only Due is a civil-date preference, not a Deadline or reserved all-day interval; retain its displacement tie-break among otherwise equivalent placements and its independent Deadline policy. New hint and learning scores can differentiate placements before that tie-break. Eligible manual date-only tasks may be placed wholly within their date under normal authority; neither a timing exception nor grouping may move them to a different date. Existing timed manual placements remain protected. Preserve original occurrence preference across planner-authored timed conversion and recovery, adopt verified external edits under existing rules, and use fresh provider Due on recurrence advancement. Use the shared duration resolver for every member: positive native duration, explicit configured mapping, built-in legacy label, then configured default. Bind the preference and resolved duration/source into planning and stale-approval checks; do not write estimated duration to Todoist. A date marker is not an applied work slot or grouping/missed-slot evidence. Required explanations of off-preference placement remain visible even when the optional closing rationale is disabled.

Calendar-triggered runs bind an immutable plan and exact message to the scheduled occurrence before publication. Persist explanation and evidence snapshots in that prepared plan/message, and reuse them on retry or restart even if learning or configuration changes. Preserve journal-selected conversation correlation, same-run supersession and automatic uncertain-delivery retry: duplicate uncorrelated threads cannot authorize feedback or application. Manual runs do not consume scheduled occurrences, and different named runs retain independent identities. Do not generalize this scheduled retry exception to other delivery workflows.

## Risks / Trade-offs

- Sparse or ambiguous provider evidence → Exclude unknowns, deduplicate actual observations, and explain tentative missed-slot evidence honestly. A missed task is not proof that the time of day caused the miss.
- A 24-hour grace can span recurrence advancement → Key slots to occurrences; do not use a new occurrence's open state as evidence that the previous occurrence was missed.
- Decayed threshold of three is stricter than three lifetime events → Document that several separated observations may be needed; use fixed-clock boundary tests, not approximate lifetime counts.
- Bundles can hide precedence changes → Assert protected tasks still fit and compare grouped versus single-member alternatives under scarce asymmetric capacity.
- Personal profiles can conflict or leave gaps → Validate contradictions, use neutral uncovered periods, and preserve planner-timezone semantics including DST.
- Completion/activity provenance may be unavailable → Do not replace real provenance with synthetic fields in tests and call the feature production-ready. Report source limitations and retain conservative behavior.

## Migration Plan

This plan adds no new implicit label interpretation and leaves collection/influence off by default. Existing context-only scheduling remains compatible; the new explanation section is on by default and can be disabled separately. Read old plan snapshots without inventing learning reasons and write new evidence fields with explicit schema compatibility.

Implement on the merged Deadline-policy and routed-sync baseline identified above, preserving their configuration migration, source/approval binding, membership journals, and feedback/recovery safeguards. Review configuration examples before enabling either learning switch. Rollback at configuration level disables learned influence and collection without deleting evidence; reverting a future binary must preserve old-plan loading compatibility. No merge, rollout, runner changes, or service actions are part of preparing this plan.

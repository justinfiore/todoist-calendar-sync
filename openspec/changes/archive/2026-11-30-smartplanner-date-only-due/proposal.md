# Proposal

## Why

SmartPlanner currently represents date-only Todoist Due as an all-day task projection and retains that projection as occupied capacity. A date expressing preferred work day should not consume an entire day or prevent the planner from choosing a finite work interval on another day; only the separate hard/soft Deadline policy should supply completion constraints.

## What Changes

- **BREAKING**: Interpret date-only Due as a civil-date scheduling preference, not an all-day placement, midnight appointment, not-before date, or implicit Deadline. Prefer that date while permitting earlier/later feasible work under existing Deadline, manual, freeze, routing, and capacity protections.
- Resolve work length from positive native Todoist duration, then recognized legacy duration labels, then 30 minutes. Coordinate with, but do not assume delivery of, the separate duration-label work.
- Retain a clearly identified nonblocking all-day task marker until work is scheduled under normal SmartPlanner authority; then replace it with the finite timed projection. Genuine calendar all-day events retain their configured blocker/informational semantics.
- Allow an otherwise eligible manual date-only task to receive an available finite interval wholly within its specified local date; leave it unscheduled if none fits. Keep its manual label and protect the resulting timed placement. Other excluded tasks remain unscheduled/nonblocking.
- Use normal planning-mode authority for date-only-to-timed conversion, without an extra conversion-specific approval. Preview remains read-only; sync-only never chooses work times. Arbitrary calendar date-form conversions remain conflict-guarded.
- Preserve existing Deadlines and opaque native recurrence during scheduling. Retain independently enabled managed advancement: after native completion, set the successor's Deadline from fresh native Due, even if the prior occurrence's Deadline was manually changed. Do not add offsets or a second recurrence engine.
- Automatically adopt unambiguous external Todoist recurrence, Due and current-Deadline edits without a second confirmation. Reconcile verified baselines and planner-write records, update SmartPlanner-owned metadata, preserve native edits and human description text, and invalidate stale plans. Only genuine conflicts, unknown outcomes or unsafe evidence require review; users never edit metadata to change recurrence.
- Introduce a reviewed, resumable representation upgrade for existing owned date-only projections and extend legacy reconstruction/parity checks without writing Todoist schedules or Deadlines.

## Capabilities

### New Capabilities

- `date-only-due-scheduling`: Date preference, finite duration, within-date manual placement, Deadline separation, recurrence provenance, normal planning authority, and automatic adoption of unambiguous native Todoist edits.

### Modified Capabilities

- `planner-schedule-sync`: Distinguish nonblocking date markers from timed work; retain sync-only authority and reviewed conversion guards.
- `calendar-to-todoist-writeback`: Keep unsupported calendar date-form edits conflict-guarded while allowing plan conversion under normal scheduling authority.
- `legacy-calendar-migration`: Reconstruct date-only task markers without reserving capacity; version and review existing owned projection upgrades.
- `todoist-recurrence-lifecycle`: Replace same-occurrence review-only drift handling with verified automatic native-edit adoption under enabled lifecycle authority, while retaining unknown-write recovery and explicit legacy onboarding gates.

## Impact

Affected implementation boundaries are `Task`/`TodoistDue`, the shared duration resolver/config, `PlanScorer`/`DeterministicScheduler`, `RoutedProjections`, `RoutedPlanningInputs`, portable `ProjectionMetadata`, `PlanStore`/`PlanHash`, `RoutedPlanApplication`/`GuardedScheduleUpdate`, schedule reconciliation, recurrence lifecycle provenance, and migration parity/recovery. Google date/dateTime and CalDAV representation/availability must agree; legacy sync itself is not being redesigned.

This is planning only: no implementation, production changes, deployment, migration, service enablement, or remote acceptance testing are authorized. The design records confirmed owner decisions D1–D7, including native-edit adoption. Duration-label edge cases remain owned by the separate duration work, not new approval gates here. Implementation still requires a separate apply request and reconciliation with the unarchived recurrence/Deadline contracts; isolated provider acceptance and operator rollout authorization remain required.

# Proposal

## Why

SmartPlanner loses partial proposal input gathering on process death, OOM, host restart, or deployment restart and repeats work it already finished. Durable admission and the final `PREPARED` publication protect scheduled delivery, but do not preserve completed Calendar reads before that boundary.

## What Changes

- Add bounded, durable proposal-generation checkpoints for calendar-scheduled runs, initially optimized for routed Google Calendar planning. Preserve the admitted occurrence and delivery identity across recovery.
- Resume committed Google range pages, identity census pages, and exact projection reads only after proposal-owned, full-scope Calendar change proof validates them. Never use routed sync cursors or fall back to per-event UID searches during preparation or recovery.
- Restart Todoist task/project collection on recovery and compare its complete normalized inventory; REST pagination alone does not prove a coherent reusable snapshot. Keep one inventory per proposal attempt.
- Persist accepted inputs and a completed plan before rendering and handing off to the existing exact `PREPARED` message/receipt protocol. Restart CPU-only scheduling if interrupted; do not serialize heaps or partial optimizer state.
- Specify invalidation, bounded retries, freshness, storage budgets, crash-safe transitions and build/config compatibility. Continue independent two-way sync rather than holding its writer lease across checkpoint I/O or remote gathering.
- Define failure-injection acceptance scenarios with separately counted avoided provider calls, including restart midway through census pagination and deliberate invalidation.

## Capabilities

### New Capabilities

- `planner-proposal-recovery`: Durable, bounded recovery of scheduled proposal generation without granting application authority or trusting obsolete inputs.

### Modified Capabilities

- `google-calendar-api-gateway`: Add bounded proposal-read continuation and independent full-scope change evidence while retaining existing range, UID-collision and mutation semantics.

Existing schedule-sync, approval and Slack publication requirements remain unchanged; their preservation is an explicit recovery requirement, not a replacement specification.

## Impact

- Primary owners: `SmartPlannerDaemon.executeCalendarWork`, `CalendarRunJournal`, `ProductionPlannerOrchestrator.preview`/`propose`, `RoutedPlanningInputs.prepare`, `GoogleCalendarApiGateway`, and bounded Todoist inventory gathering. Add a proposal-specific state store beside deliveries; do not grow the complete calendar-run journal with provider payloads.
- Tests: existing daemon/journal, orchestrator, routed membership, provider WireMock and apply suites, plus a subprocess crash-recovery fixture. No production data or credentials required.
- Requires `reduce-week-proposal-calendar-volume`'s fresh preparation path. Checkpointing adds recovery to that path; single-UID lookups outside preparation and fresh apply checks stay unchanged.
- Compatible with PR #29 (`keep-todoist-calendar-sync-responsive`, reviewed at head `e9e38a929fe23ab05fd4e54bec405841f6f2f329`): reuse short local capture/acceptance and isolated proposal execution; do not reintroduce routed pre-plan catch-up or long writer locks.
- Compatible with merged PR #30 (`add-smartplanner-progress-and-api-accounting`, `583b2db`): reuse opaque work/run/attempt correlation and application HTTP dispatch accounting, expose low-cardinality recovery outcomes and actual requests versus reused work; no new general logging or retry framework here.
- Planning only. Drafted against `6398bffd849d07b84d2b53682df049b1095e1c0c`, then rebased onto `origin/master` `583b2db520ded5cefc613e56953734aabc4af076` before the proposal PR. No application changes, deployment, merge, or performance claim is included.

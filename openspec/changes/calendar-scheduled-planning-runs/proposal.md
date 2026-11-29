# Proposal

## Why

SmartPlanner planning runs currently repeat after elapsed delays and reset their timing on restart. Named 8-day and 30-day runs need a durable Sunday 05:00 America/New_York calendar trigger that follows daylight saving time without duplicate proposals or a burst of obsolete catch-up plans.

## What Changes

- Add an opt-in weekly calendar trigger to each named daemon planning run, mutually exclusive with its existing interval trigger; preserve existing interval configurations.
- Resolve local calendar occurrences using an explicit IANA zone, not host timezone or a fixed UTC offset. Keep horizon duration separate from trigger cadence.
- Persist scheduled occurrence admission, exact prepared plan/delivery identity, retry progress, and completion so restarts resume work rather than regenerate it.
- Define first activation, downtime catch-up, duplicate admission, clock changes, DST gaps/folds, simultaneous horizons, and uncertain Slack publication.
- Keep Slack `plan`/`replan` manual and keep proposal approval, sync, recurrence polling, and message-summary schedules independent.
- Expose next calendar due time separately from retries and blocked delivery state.

Planning only: no code, active configuration, service restart, provider call, or production change is authorized here. The design records recommended semantics and owner decisions; those decisions must be resolved before implementation.

## Capabilities

### New Capabilities

- `planning-run-calendar-scheduling`: Calendar-based admission and durable lifecycle of named planning occurrences, including restart, DST, and proposal publication recovery.

### Modified Capabilities

None. Main `planner-schedule-sync` governs schedule mirroring, not planning triggers, and remains unchanged. The unarchived `planner-integration` change already describes daemon horizons and proposals; implementation must preserve those safety contracts and reconcile its periodicity wording when that change is finalized.

## Impact

- `ProductionIntegrationConfig.groovy`, `SmartPlannerDaemon.groovy`, durable planner state, and their tests.
- Reuse calendar resolution semantics from `messaging/ScheduleOccurrence.groovy` without using summary delivery windows as planning timers.
- Integrate with `ConversationStore`, `DeliveryLedger`, and `SlackSocketModeMessagingSurface`; retain unknown-delivery barriers.
- Update `conf/todoist-planner.conf.example.yaml` and `docs/SLACK_INTEGRATION.md` only during future implementation. No new external scheduler or dependency is proposed.
- Requires persistent state storage and one active daemon per state directory; local file persistence is not a distributed scheduler.

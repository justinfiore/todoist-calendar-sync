# Proposal

## Why

SmartPlanner planning runs currently repeat after elapsed delays and reset their timing on restart. Generic named runs need configurable weekly local-calendar triggers independent of their planning horizons; 8-day and 30-day proposals every Sunday at 05:00 America/New_York are examples, not hard-coded schedules.

## What Changes

- Add an opt-in weekly calendar trigger to each named daemon planning run, mutually exclusive with its existing interval trigger; preserve existing interval configurations.
- Resolve local calendar occurrences using an explicit IANA zone, not host timezone or a fixed UTC offset. Keep horizon duration separate from trigger cadence.
- Persist scheduled occurrence admission, exact prepared plan/delivery identity, retry progress, and completion so restarts resume work rather than regenerate it.
- Immediately catch up only the newest due occurrence on first activation and after downtime, without replaying a backlog or moving the weekly anchor.
- Automatically retry uncertain Slack publication using the same prepared plan and message, explicitly accepting possible duplicate parents while avoiding duplicate logical occurrence admission.
- Publish separate proposals per named run, superseding only that run's previous proposal even if unapproved; keep horizons as elapsed durations from actual execution start.
- Define duplicate admission, clock changes, DST gaps/folds, simultaneous horizons, and single-daemon ownership of persistent state.
- Keep Slack `plan`/`replan` manual and keep proposal approval, sync, recurrence polling, and message-summary schedules independent.
- Expose next calendar due time separately from retries, delivery uncertainty and possible duplicate attempts.

Planning only: no code, active configuration, service restart, provider call, or production change is authorized here. All five owner policy decisions are resolved in design.md; implementation still requires a separate request.

## Capabilities

### New Capabilities

- `planning-run-calendar-scheduling`: Calendar-based admission and durable lifecycle of named planning occurrences, including restart, DST, and proposal publication recovery.

### Modified Capabilities

None. Main `planner-schedule-sync` governs schedule mirroring, not planning triggers, and remains unchanged. The unarchived `planner-integration` change already describes daemon horizons and proposals; implementation must preserve those safety contracts and reconcile its periodicity wording when that change is finalized.

## Impact

- `ProductionIntegrationConfig.groovy`, `SmartPlannerDaemon.groovy`, durable planner state, and their tests.
- Reuse calendar resolution semantics from `messaging/ScheduleOccurrence.groovy` without using summary delivery windows as planning timers.
- Integrate with `ConversationStore`, `DeliveryLedger`, and `SlackSocketModeMessagingSurface`; add an audited scheduled-publication retry path for uncertain outcomes without weakening unrelated delivery barriers.
- Update `conf/todoist-planner.conf.example.yaml` and `docs/SLACK_INTEGRATION.md` only during future implementation. No new external scheduler or dependency is proposed.
- Requires persistent state storage and one active daemon per state directory; local file persistence is not a distributed scheduler.

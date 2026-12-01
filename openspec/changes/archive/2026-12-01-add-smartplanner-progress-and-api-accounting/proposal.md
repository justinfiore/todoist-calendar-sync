# SmartPlanner progress logging and provider API request accounting

## Why

A scheduled proposal remains `PREPARING` across reconciliation, provider reads, projection verification, and plan building; a reported long Google Calendar identity-lookup run exposed its phase but not its progress. Justin needs comparable timing, workload and request evidence to locate bottlenecks, evaluate before/after performance improvements, and identify later optimizations that reduce Google Calendar and Todoist rate-limit risk.

## What Changes

- Emit sanitized run and phase start/end events with monotonic elapsed time, outcomes, bounded in-flight progress, and partial counters on failure/interruption.
- Measure admission-to-terminal total and execution-attempt timings, separating queue/lock wait, applicable pre-plan sync, provider reads/verification, scheduling, persistence/rendering, Slack delivery and finalization. Distinguish work wall time from retry/backoff and avoid summing overlapping/nested spans twice.
- Correlate versioned timing summaries with numeric workload sizes, request counts, outcomes and enabled-stage categories so matched before/after comparisons can explain whether work volume, provider latency, waiting or retries changed. Keep unknown measurements explicit and bound diagnostic volume.
- Expose current phase, checked/total projection work, elapsed time, and separate provider counts before completion through logs and the daemon status snapshot; preserve existing scheduling/publication journal states.
- Account for actual application HTTP dispatch attempts by provider, opaque run/attempt, phase, and fixed low-cardinality operation. Distinguish first-page requests, continuation pages, retries, rate-limit responses, observable provider delay hints, and actual backoff.
- Require consolidated success/error reports in versioned JSON and a human-readable rendering of the same snapshot: overall/phase/wait timings, provider attempts/successes/failures and summed request time, retry recovery and incomplete coverage. Distinguish failed attempts awaiting retry from terminal work outcomes.
- Summarize each rate-limited logical request's eventual success or failure, attempts, quota responses and actual backoff; offer opt-in sanitized per-dispatch DEBUG start/end events without an unbounded INFO request stream or retained request history.
- Attribute independent sync/lifecycle/maintenance work separately even when it overlaps a proposal. Instrument shared SmartPlanner provider boundaries, not only preview calls.
- Include a source-grounded cross-workflow rate-limit audit, current gaps, and proposed tests. Use the evidence for later optimization/policy proposals, not request-behavior changes here.
- Keep new diagnostics free of credentials, task/calendar/account identities, provider payloads, raw URLs/query values, and raw LLM content.

## Capabilities

### New Capabilities

- `smartplanner-run-observability`: live phase/progress reporting and run-scoped provider request accounting for operational diagnosis and future rate-limit optimization.

### Modified Capabilities

None. Scheduling authority, provider retry policies, and existing recovery/publication contracts remain unchanged.

## Impact

Proposed implementation touches `SmartPlannerDaemon`, `ProductionPlannerOrchestrator`, `RoutedPlanningInputs`, shared `GoogleCalendarApiGateway` and both send paths in `TodoistRestGateway`, plus explicit SmartPlanner maintenance/QA entry points and tests. No new external metrics service is required. Google OAuth traffic must be distinguished from Calendar API traffic, not silently included in its count.

This is a planning-only change based on origin/master `6398bffd849d07b84d2b53682df049b1095e1c0c`; no application or production changes are made. `rate-limit-audit.md` records observed behavior and follow-ups, including legacy/onboarding paths outside the proposed instrumentation's initial SmartPlanner boundary.

Keep this separate from `keep-todoist-calendar-sync-responsive`: consume its planned independent worker/snapshot boundaries if it lands first, but neither require its implementation nor restore removed routed pre-plan reconciliation. Accounting must work with overlapping sync/proposal work without broad locks or time-window subtraction.

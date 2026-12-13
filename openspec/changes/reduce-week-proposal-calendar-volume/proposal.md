# Reduce week-proposal Calendar volume

## Why

Proposal preparation still spends most of its time on one full-calendar identity scan per owned event. A successful 8-day proposal at `69944d0` posted to Slack in 24m 40s after 13,157 Google Calendar HTTP attempts. Three later manual attempts on December 12 UTC, after sync and quota-backoff improvements had landed, each died in that same verification loop and none was delivered. The scan is still the preparation bottleneck. The newer sync path is not.

## What Changes

- Replace per-projection full-calendar identity scans during proposal preparation with one bounded, preparation-local identity census of every configured calendar, covering both identity keys, then exact resource reads for recorded current projections the census must still confirm.
- Keep the verification predicate: live resource identity, etag, description, schedule, transparency, and title must match the planning baseline. A duplicate logical identity still fails closed, including a duplicate on another configured calendar. One resource that matches both keys counts once. Authorized relocation pairs stay authorized.
- Keep global single-UID lookup for writes, migration, and relocation recovery. Do not search only the expected calendar on those paths.
- Do not reuse, weaken, or reimplement the sync and admission behavior already on master at `111e319`: exclusive-writer-lease caching of immutable state, Google delta reuse plus hourly audits, fresh Calendar reads when a Todoist schedule changes, empty lifecycle polls that skip full routed reconciliation, shared Google and Todoist cooldowns, latest-modification conflict resolution for narrow timed edits, fail-fast proposal capture, or the single Todoist inventory. Routed daemon proposals do not run a pre-plan sync; this change does not put that sync back.
- Judge a later run by a request budget that scales with census pages plus required exact reads, on a matched workload, and only after confirmed Slack delivery. Resumed calls count once. Reused committed pages and exact reads do not count again. The December 12 attempts are failed preparations, not that benchmark.
- If proposal generation is checkpointed, resume the census by committed page and resume required exact-resource reads. Do not fall back to per-event global UID searches. A saved page or exact read is reusable only while its query identity and the proposal change proof still hold. Partial pages, missing resources, and collisions stay fail-closed. Apply-time freshness does not read the checkpoint.
- Leave scheduling, approval, apply-time freshness checks, and publication behavior unchanged. Manual Slack handler retries that stop after three attempts, while `retry_pending` still reads true, are a separate change.

## Capabilities

### New Capabilities

- `proposal-calendar-read-budget`: bounded proposal-preparation Calendar reads that still prove current projection identity and detect cross-calendar collisions.

### Modified Capabilities

- `google-calendar-api-gateway`: add a bounded multi-identity read for proposal preparation while retaining global single-UID lookup and collision failure.
- `smartplanner-run-observability`: attribute bulk preparation reads to the issuing phase, and require comparison context that separates the historical success, later failed attempts, and already-improved pre-plan sync.

## Impact

- On `111e319`, `RoutedPlanningInputs.prepare` still calls `findEventByUid` once per owned event after `capturePlanningState`. `GoogleCalendarApiGateway.findIdentityResources` still lists every configured calendar twice. That remote scan is what this change replaces. Capture stays a short fail-fast lease and is released before those reads.
- Write preflight, migration parity, and relocation recovery keep today's global lookup. Apply still rereads live resources before dependent writes.
- The checkpoint change on this master, `checkpoint-smartplanner-proposal-generation`, still specifies resume of both per-UID search branches. This proposal does not edit that change. Applying both requires the follow-up in design.md: change its continuation, recovery, and volume-fixture requirements from per-UID branches to census pages and exact reads before either implementation lands. Until that follow-up, this proposal forbids falling back to the old searches.
- Repeatable checks are local gateway and planning-input tests with counted dispatches. Production exports stay out of the repository.

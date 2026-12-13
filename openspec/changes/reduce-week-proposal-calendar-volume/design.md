# Design

## Context

See proposal.md for why this change exists. This revision is against `origin/master` `111e319f749f52cd1238ea6e918b7ab71d1e84fc`. Current code still has the fan-out: `RoutedPlanningInputs.prepare` calls `findEventByUid` for each owned event, and `findIdentityResources` runs an `iCalUID` list and a `privateExtendedProperty=plannerUid` list on every configured calendar. That is at least 42 dispatches per event before pagination. Master has since reduced other paths. This design must not undo those paths or take credit for them.

### Historical success

The allowlisted export for the successful `week` run at `69944d0` has no terminal work summary. The publication phase snapshot is the end-to-end total. Slack receipt is 273 ms later and is outside that snapshot. Provider snapshots are cumulative.

| | |
| --- | --- |
| Publication elapsed | 1,480,273 ms |
| Slack | delivered, 24m 40s |
| Google Calendar | 13,120 logical, 13,157 HTTP attempts, 37 retries, 37 rate-limit responses, 32 recovered, backoff 57,546 ms |
| Todoist | 21 attempts, 12 continuation pages, 0 retries |

`projection_verification` was 299 serial lookups, each adding exactly 42 logical requests, 12,558 of 13,120, and 1,315,337 ms of wall. Exact reads were 235 gets. The range read was 21. Plan build through publish made no provider calls. The allowlist dropped rate-limit reason, so that export cannot name 429 versus recognized 403.

### December 12 failures

A manual week request started at 23:29:16 UTC. Three preparations failed. None delivered a proposal. Phase durations below are matching phase start/end elapsed differences, not sums of nested snapshots. The 374 figure is the read-set denominator, not a count of owned projections. Durable state at the earlier verification had 298 current projections and 277 verified operations; that workload can change.

| Attempt | Elapsed | Verification | Checked | Google attempts / retries / rate limits | Backoff | Todoist |
| --- | ---: | --- | --- | --- | ---: | ---: |
| 1 | 312,539 ms | 48 spans, 210,688 ms, including the failing span | 47 of 374 | 2,286 / 9 / 10 | 14,729 ms | 21, no rate limit |
| 2 | 309,973 ms | failed in verification | 48 of 374 | 2,307 / 12 / 13 | 20,846 ms | 21 |
| 3 | 178,370 ms | failed in verification | 20 of 374 | 1,108 / 3 / 4 | 5,557 ms | 21 |

Attempt 1 also measured pre-plan reconciliation at 23,120 ms, two Todoist input spans totaling 1,633 ms, a Calendar range read of 3,107 ms, and 236 exact-read spans totaling 30,187 ms. Across the three attempts: 5,701 Google attempts and 27 rate-limit responses. The Google reason was 403 `rateLimitExceeded`. One logical request was exhausted on the first attempt. These are three failed full preparations. They are not a successful optimized benchmark, and they are not a measurement of the already-improved sync path.

### What master already changed

Quiet incremental syncs on the new path took 25.2 s and 24.2 s with 7 Google requests, against 305 requests before. That saving is sync, not proposal verification. The safeguards this change must leave in place:

- Immutable projection and journal snapshots are reused only inside the exclusive writer lease. Writes invalidate them. Releasing the lease discards them.
- Google incremental sync reuses a verified local event only when the Calendar change feed and the current Todoist schedule both show no change. A Todoist schedule change forces a fresh Calendar read. Bootstrap, an expired cursor, and the hourly full-resource audit also force fresh reads. Audits advance only after successful reconciliation. Writes still preflight.
- An empty lifecycle poll skips full routed reconciliation. A nonempty batch, including replayed items, still reconciles under the same lease and mutation guard.
- Google 429 and 403 `rateLimitExceeded` / `userRateLimitExceeded` set a process-local shared cooldown that honors Retry-After, with exponential fallback, jitter, and a one-minute cap. Other 403s stay authorization failures. Todoist 429 sets its own shared cooldown. Writes are not blindly retried.
- Narrow timed conflicts resolve by latest modification, with the documented whole-object timestamp limitation. Both-sides-changed conflicts still do not pick a winner. Verified recurring successors can retire a raced predecessor.
- Routed daemon proposals no longer run a pre-plan sync. They capture a local planning snapshot under a fail-fast daemon lock and application writer lease, release both before remote reads, and use one Todoist inventory. A busy writer refuses immediately. Post-gather validation compares the captured baseline and may retry once. Apply still revalidates the live source. The historical `69944d0` run did include `pre_plan_reconciliation`; a matched comparison against that run must say pre-plan sync is now absent, not treat its absence as a census saving.

The manual request used `SlackSocketModeMessagingSurface`'s three-attempt handler loop, with 100 ms and 200 ms sleeps, not the background scheduled-proposal retry. After attempt three it stopped. Conversation state stayed `PENDING` with `failedAt` `23:44:29.510768479Z` for restart recovery. No fourth automatic retry was scheduled. `retry_pending=true` did not prove a scheduled retry. No restart or extra manual trigger was issued.

The checkpoint change on this master still resumes both per-UID branches. This proposal does not edit it. The required follow-up is below. Until that follow-up lands, implementation of this change must not call the old searches as a resume fallback.

## Goals / Non-Goals

**Goals:**

- Cut proposal-preparation identity listing from two queries per event per calendar to one census of the configured calendars, plus the exact reads already required.
- Keep collision failure, the unchanged-resource predicate, apply-time fresh reads, and the sync safeguards above.
- Make a later comparison name its workload, its delivery outcome, and its request budget in census pages plus exact reads.

**Non-Goals:**

- Replacing the shared Google or Todoist cooldown, or adding another rate limiter. December 12 backoff was 14.7 s, 20.8 s, and 5.6 s. The attempts died because verification kept issuing full-calendar scans, not because cooldown was missing.
- Parallelizing the current per-UID scan. The logical-request count would remain, and these runs already received `rateLimitExceeded`.
- Using the writer-lease snapshot, the fail-fast planning capture, the routed sync cursor, or an hourly audit as the proposal census. Those proofs are local or sync-scoped and do not cover blocker calendars or a new unowned identity.
- Restoring routed pre-plan sync, holding the writer lease across the census, or fetching a second Todoist inventory. `111e319` already removed those.
- Caching a census across proposal attempts, or reusing it at apply time.
- Scheduling a fourth retry for a manual Slack command, or changing `retry_pending` so it means a retry was actually scheduled. That is a separate change.
- Treating the quiet-sync improvement, or the December 12 failures, as the before/after proof for this optimization.

## Decisions

1. **Census once per preparation, then exact reads.** `findEventByUid` stays the public single-UID port and keeps both queries on every configured calendar. Proposal preparation lists each configured calendar once with both identity keys, deduplicates a resource that matches both, and fails on a second resource for the same logical identity unless it is the authorized relocation pair. Recorded current projections outside the fetched range still get one exact read. Verification of an event already in hand does not issue another HTTP call.

   Alternative: exact read of the expected calendar only. Rejected. A duplicate on another configured calendar would no longer fail closed.

   Alternative: resume per-UID pages, as the checkpoint proposal describes. That avoids repeating finished lookups after a crash, but a live attempt still pays two lists per event per calendar. December 12 failed three times inside that loop. The census removes the loop.

2. **Census is not a time-range read and not the sync delta.** The range read already missed 235 and 236 current projections in the two measured preparations. A windowed list cannot prove absence. The sync delta is filtered and cursor-scoped; the checkpoint proposal already records that it cannot prove a new unowned collision. The census uses the same unbounded, paged event list bounds as today's identity lists and fails closed on a repeated token, a malformed field, or a truncated result.

3. **Do not share the census with sync.** Sync may keep reusing an unchanged verified event inside the writer lease. Proposal preparation does not read that snapshot and does not skip its census because the last lifecycle poll was empty. Apply keeps its own fresh checks. This is the boundary that stops the optimization from weakening two-way sync or approval.

4. **Budget is pages plus exact reads, not "under 13,157".** For 21 calendars and one page each, identity listing is 21 requests instead of 42 per owned event. Exact reads stay one per recorded current projection absent from the range. Retries of those requests count. A run that skips the census, skips an exact read, or fails before Slack delivery does not pass, even if its attempt count is below the historical total.

5. **Comparison sets stay separate.** Historical success: delivered, 13,157 Google attempts, 1,480,273 ms through publication. December 12: three failed preparations, 5,701 Google attempts, 27 `rateLimitExceeded` responses, no delivery. Quiet sync: 7 Google requests and about 25 s, a different operation. A matched proof of this change is a later delivered proposal with the same horizon, owned-projection count, calendar count, and pre-plan sync, whose Google attempts equal the census-page budget. A resumed run counts each new dispatch once. A reused committed page or exact read is avoided work, not a second attempt.

6. **Checkpoint reuse follows the census, or it does not resume.** This change does not add the checkpoint store. If `checkpoint-smartplanner-proposal-generation` is also applied, preparation and resume use only these units:

| Saved unit | Reuse while | Refresh or invalidate when |
| --- | --- | --- |
| Committed census page | Same calendar, query, page size, and cumulative bounds, and the proposal's own full-scope change proof still covers it | Token repeats or expires, mapping or page size changes, proof is missing, filtered, truncated, or 410, or the proof reports an edit, deletion, or new collision |
| Committed exact read | Same recorded calendar and resource id, under that same proof | Proof no longer covers it, resource is missing or cancelled, or the live fields differ from the baseline |
| Uncommitted page or exact read | Never | Restart that unit from its first page. Do not mix old bytes into the fresh result |
| Per-event UID search pages | Never | Do not resume them and do not start them as a fallback |

Partial pagination is not a complete census. A finished first identity key is not a finished check, because the census is one list carrying both keys, not two branches. Saved absence is not cancellation. Apply still rereads live resources and does not accept a checkpoint page as freshness.

7. **Checkpoint follow-up, not edited here.** `checkpoint-smartplanner-proposal-generation` still requires both per-UID branches. Before either change is implemented, that change needs its own revision:

- Gateway continuation: replace "both global UID search branches" and the interrupted iCalendar-then-private-UID scenario with census-page continuation. A resource matching both keys still counts once.
- Recovery scenario "Restart midway through projection verification": replace "none of the 360 completed one-page identity searches" and "the remaining 40 verifications SHALL still perform both identity searches on every calendar" with reused committed census pages and exact reads, and remaining census pages plus required exact reads. No per-event search.
- Design phase "Global projection verification" and acceptance item 1: replace the six identity-query branches, 360 avoided searches, and 240 remaining searches with the census-page and exact-read budget. The private-UID-page crash case becomes a crash mid-census-page: an uncommitted page repeats, and a committed page is not a reason to start per-event searches.
- Tasks 3.1, 4.2, and 6.2: same substitution. Keep that change's anchors, 15-minute expiry, Todoist recollection, apply-time `requireSource`, and the rule that checkpoint data is not apply evidence.

This proposal does not make those edits. Implementing this change against the checkpoint text as written would reintroduce the fan-out. That is the unresolved dependency.

## Risks / Trade-offs

- [Census lists every event, not one UID] → Bound it with the existing page and result limits and fail closed. A calendar over the bound blocks planning rather than returning a partial identity set.
- [Census is larger per call than a filtered UID list] → One page per calendar in the measured runs. Extra pages are linear in calendar size, not in projections times calendars.
- [Provider edit during the census] → The unchanged-resource check still fails a projection whose live fields differ from the baseline. Apply rereads again. The census does not claim a distributed snapshot.
- [Checkpoint change still requires per-UID resume] → This proposal forbids that fallback. The other change must be revised as in decision 7 before either implementation. That revision is not included here.
- [Manual command stops after three handler attempts] → Documented as a follow-up. This change does not schedule another retry or treat `retry_pending` as proof that one exists.
- [Read-set denominator 374 versus owned projections] → Report owned projections verified from the verification checks, and keep 374 labeled as the read-set size.

## Migration Plan

No state migration and no change to stored cursors, journals, leases, or approval records. Deploy with the application. Rollback is reverting the preparation read path. Single-UID lookup, sync reuse rules, and cooldowns stay.

## Open Questions

The checkpoint follow-up in decision 7 is unresolved and blocks implementation of either change together. It does not change this proposal's census, collision rules, or budget. It does require a later edit to `checkpoint-smartplanner-proposal-generation`, which this task does not make.

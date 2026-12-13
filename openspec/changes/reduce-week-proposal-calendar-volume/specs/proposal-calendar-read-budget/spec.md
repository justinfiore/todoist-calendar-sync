# Spec Delta

## Purpose

Bound Google Calendar reads during SmartPlanner proposal preparation without weakening live projection verification, cross-calendar identity checks, or the sync safeguards already on master.

## ADDED Requirements

### Requirement: Proposal preparation uses one complete identity census
Proposal preparation SHALL obtain live identity coverage for every configured calendar through one bounded census per preparation. The census SHALL include both the provider iCalendar UID and the writable private planner UID. It SHALL NOT issue a separate full-calendar identity scan for each owned event. A census that repeats a page token, omits a required identity field, or exceeds the configured page or result bound SHALL fail preparation before a proposal is published. One resource that matches both keys SHALL count once.

#### Scenario: Verification no longer multiplies calendar scans
- **WHEN** proposal preparation verifies owned events across 21 configured calendars and each census list fits in one page
- **THEN** identity listing SHALL be one census of those calendars rather than two list queries per event per calendar
- **AND** Google Calendar logical requests for that preparation SHALL be the census pages plus one exact read per recorded current projection absent from the already fetched range
- **AND** the published proposal SHALL still be refused when any required live projection does not match its planning baseline

#### Scenario: Census pagination is incomplete
- **WHEN** a configured calendar returns a repeated page token, a malformed identity field, or more events than the configured result bound
- **THEN** preparation SHALL fail with the existing pagination, malformed-response, or result-limit classification
- **AND** it SHALL NOT publish a proposal from the partial census

### Requirement: Verification predicate is unchanged
For every owned event used as a planning baseline, preparation SHALL require the live resource to match calendar, resource identity, logical identity, etag, description, start, end, all-day flag, transparency, and title. A missing or cancelled live resource, a changed field, or more than one logical identity SHALL block planning. A provider edit that lands after the planning baseline was read SHALL fail that check rather than be silently accepted. Date-marker, retained-placement, and drift rules that already run after that check SHALL keep their current outcomes.

#### Scenario: Etag or schedule drift still blocks planning
- **WHEN** the census and exact read show a recorded projection whose etag, description, start, end, transparency, or title differs from the planning baseline
- **THEN** preparation SHALL fail before scheduling and SHALL NOT treat the stale baseline as the current placement

#### Scenario: Duplicate logical identity on another calendar fails closed
- **WHEN** the census finds the same logical planner identity on two resources that are not an authorized recorded relocation pair, including a copy on a different configured calendar
- **THEN** preparation SHALL raise a collision error and SHALL NOT select either resource as the verified projection

#### Scenario: Missing or cancelled resource blocks planning
- **WHEN** an exact read for a recorded current projection returns missing or cancelled
- **THEN** preparation SHALL block planning until reconciliation and SHALL NOT treat the projection as absent

### Requirement: Exact reads remain mandatory outside the horizon
A recorded current projection that is absent from the time-bounded planning range SHALL still be read by its recorded calendar and resource identity before it can be omitted, retained, or moved. The census SHALL NOT replace that exact read. Apply-time checks SHALL still reread live resources before dependent writes and SHALL NOT reuse the preparation census.

#### Scenario: Horizon omits an existing projection
- **WHEN** persisted state has a current projection outside the fetched planning range
- **THEN** preparation SHALL read that exact resource once and include the live event in the planning baseline

#### Scenario: Apply does not trust the preparation census
- **WHEN** an approved plan is applied after preparation used a census
- **THEN** apply SHALL perform its existing fresh resource checks
- **AND** it SHALL NOT treat the preparation census or a saved checkpoint page as proof that the resource is unchanged

### Requirement: Proposal census does not replace sync safeguards
The census SHALL apply only to proposal preparation. Write preflight, deletion, migration parity, relocation recovery, and a caller that asks for one UID SHALL keep a global lookup across every configured calendar. Preparation SHALL NOT cache a census across proposal attempts. It SHALL NOT reuse the exclusive writer-lease snapshot, the routed sync cursor, an hourly audit, or the fail-fast planning capture as that census. Sync SHALL keep reusing verified local events only inside the exclusive writer lease when Google delta evidence and the Todoist schedule both show no change, SHALL force a fresh Calendar read when a Todoist schedule changes, SHALL keep hourly full-resource audits, and SHALL keep skipping full routed reconciliation on an empty lifecycle poll. Routed daemon proposals SHALL NOT regain a pre-plan sync. Capture SHALL stay a short fail-fast lease released before remote reads.

#### Scenario: Write lookup stays global
- **WHEN** a write, deletion, migration, or relocation recovery looks up one planner UID
- **THEN** that lookup SHALL still search every configured calendar by provider iCalendar UID and writable private planner UID
- **AND** it SHALL NOT reuse a proposal census from another attempt

### Requirement: Interrupted preparation resumes the census
When the separate checkpoint change adds durable preparation, resume SHALL continue committed census pages and required exact-resource reads. It SHALL NOT fall back to a per-event global UID search, including the two-branch `iCalUID` and private planner-UID lookup. A committed census page SHALL be reusable only for the same calendar, query, page size, and cumulative bounds, and only while the proposal's own full-scope change proof still covers that page. A committed exact read SHALL be reusable only for the same recorded calendar and resource identity under that same proof. With valid proof and a valid cursor, an uncommitted page or exact read SHALL repeat only that unit. A repeated or expired cursor under valid proof SHALL restart the affected query from page one; a missing final page SHALL NOT complete it. An invalid or changed proof SHALL discard all dependent Calendar reads. Fresh fallback SHALL accept zero saved reads and pass the normal fresh gates without per-event UID dispatches. Saved absence SHALL NOT be treated as cancellation.

#### Scenario: Restart continues the census page, not a UID search
- **WHEN** preparation is interrupted after a census page is durably committed and before the census is complete
- **THEN** resume SHALL continue that census from the next unseen page
- **AND** it SHALL NOT issue a per-event global UID search for events already covered by the committed page or for events still unread

#### Scenario: Stale checkpoint cannot be reused
- **WHEN** the saved page token expires, the calendar mapping or page size differs, or the proposal change proof reports a new collision, deletion, or edit
- **THEN** the affected saved pages and exact reads SHALL be invalidated
- **AND** preparation SHALL restart those units without mixing old pages into the fresh result

#### Scenario: Missing resource and collision stay fail-closed on resume
- **WHEN** resume reuses a committed exact read that is missing or cancelled, or the census shows a duplicate logical identity that is not an authorized relocation pair
- **THEN** preparation SHALL block planning with the same missing-resource or collision failure as a fresh run

### Requirement: Quiet sync is not a proposal census
Quiet incremental sync SHALL NOT stand in for the proposal census.

#### Scenario: Empty lifecycle poll still prepares with a census
- **WHEN** an empty lifecycle poll skips full routed reconciliation, or sync reuses an unchanged verified event under the writer lease
- **THEN** a following proposal preparation SHALL still perform its own census and required exact reads
- **AND** this change SHALL NOT remove the lease limit, the hourly audit, or the fresh read on a Todoist schedule change

#### Scenario: Routed proposal does not regain pre-plan sync
- **WHEN** a routed daemon proposal is prepared after this change
- **THEN** it SHALL NOT run a pre-plan sync or hold the writer lease across the census
- **AND** a busy writer SHALL still refuse capture immediately rather than waiting for the census

### Requirement: Matched comparison requires delivery and a page-scaled budget
A fresh run is comparable to the historical successful baseline only when horizon, owned projections verified, and configured-calendar count match, and only after confirmed Slack delivery. The historical run included pre-plan sync; current routed proposals do not. The report SHALL note the build and stage differences and SHALL NOT count missing pre-plan calls as census savings. The historical baseline is the successful 8-day proposal at revision `69944d0cd4254bb0ee4db28d3633b47603b046a3`: 13,157 Google Calendar HTTP attempts, 37 retries, 21 Todoist attempts, and 1,480,273 ms from run start through publication. December 12 UTC attempts that failed during verification are not that baseline and are not proof of an optimization. Verification attempts SHALL equal census pages plus required exact reads, plus retries of those requests. The whole-run total SHALL separately account for the range fetch and any other Google requests and SHALL be below the historical 13,157 attempts. A future resumed attempt SHALL count each physical dispatch once and report reused pages and exact reads separately as avoided work.

#### Scenario: Same workload, bounded attempts, confirmed delivery
- **WHEN** a later routed run verifies the same owned-projection count across the same 21 calendars, each census list fits in one page, and Slack delivery is confirmed
- **THEN** its verification attempts SHALL equal 21 census pages plus required exact reads, plus retries of those requests, and its separately accounted whole-run Google Calendar total SHALL be below 13,157
- **AND** its publication elapsed time SHALL be below 1,480,273 ms
- **AND** a difference in horizon, owned-projection count, or calendar count SHALL be reported as a different workload, and the pre-plan sync difference SHALL be reported separately from the census saving

#### Scenario: Failed preparations are not the benchmark
- **WHEN** a manual request fails during verification and does not deliver a proposal, including the three December 12 attempts that checked 47, 48, and 20 of a 374-event read set
- **THEN** its attempt counts and backoff SHALL be reported as failed preparation cost
- **AND** they SHALL NOT be compared with the historical successful publication as if delivery had succeeded

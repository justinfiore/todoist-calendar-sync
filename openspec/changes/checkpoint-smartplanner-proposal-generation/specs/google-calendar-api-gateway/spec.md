# Spec Delta

## ADDED Requirements

### Requirement: Proposal reads support bounded safe continuation
Ranged reads and the preparation identity census SHALL expose durable page boundaries bound to provider, calendar, exact query, page size and cumulative bounds. Partial collections SHALL NOT become complete inputs. Preparation and resume SHALL NOT issue per-event UID searches. Single-UID lookup outside preparation SHALL keep its existing semantics.

#### Scenario: Identity census is interrupted
- **WHEN** a proposal is interrupted after a census page is committed and its coverage proof still holds at recovery
- **THEN** recovery SHALL continue from the next unseen page and finish every configured calendar before verifying identities
- **AND** a resource matching both keys SHALL count once by physical calendar/resource identity and cross-calendar collisions SHALL still fail closed

#### Scenario: Cursor fails or query changes
- **WHEN** a saved page token expires or repeats, its query, calendar mapping, page size or bounds differ, or its committed page chain is incomplete or corrupt
- **THEN** the incomplete query SHALL restart from page one without mixing old pages with fresh results or resetting cumulative bounds to bypass limits

#### Scenario: Exact resource verification resumes
- **WHEN** a committed exact projection read is recovered with valid change proof
- **THEN** it SHALL be reusable only for the same recorded calendar and resource ID and SHALL pass the live-field comparison required in preparation
- **AND** missing or cancelled resources SHALL still block preparation; saved absence SHALL NOT count as cancellation

### Requirement: Proposal reuse has independent complete change coverage
Google proposal recovery SHALL obtain its own full-scope change anchors for every configured input/UID calendar before dependent reads. Coverage SHALL include arbitrary creations, edits and deletions, including recurring masters and outside-range resources. It SHALL NOT reuse or mutate routed sync cursor/inbox state, filtered ownership evidence or bounded-range reads as global change proof.

#### Scenario: Blocker or non-owned collision changes
- **WHEN** an event changes on a configured read-only blocker calendar or a new unowned UID match appears outside the planning range
- **THEN** proposal recovery SHALL observe that change without requiring managed ownership and SHALL invalidate dependent saved reads
- **AND** it SHALL issue no reads against unconfigured calendars and no remote writes

#### Scenario: Expired change token
- **WHEN** the provider returns 410 for a proposal anchor
- **THEN** dependent saved evidence SHALL be invalidated and fresh full-scope anchoring SHALL be required for later reuse; no partial incremental result SHALL substitute for coverage

#### Scenario: Full-scope bootstrap or change sweep is incomplete
- **WHEN** the final page/token is missing or pagination/result bounds prevent complete coverage
- **THEN** the gateway SHALL report continuation unavailable rather than assert unchanged inputs, and SHALL leave independent sync checkpoints untouched

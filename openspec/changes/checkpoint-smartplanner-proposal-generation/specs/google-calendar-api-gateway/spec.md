# Spec Delta

## ADDED Requirements

### Requirement: Proposal reads support bounded safe continuation
Proposal input pagination SHALL expose durable continuation boundaries bound to exact provider/calendar/query identity and cumulative limits. Continuation SHALL retain existing range expansion, both global UID search branches, physical-resource deduplication and collision refusal. Partial pages or partially searched scopes SHALL NOT become a complete lookup.

#### Scenario: Projection identity search is interrupted
- **WHEN** a proposal completes the iCalendar UID search but is interrupted midway through private planner UID pagination
- **THEN** recovery SHALL finish every required branch/calendar before treating identity verification as complete, subject to source validation
- **AND** a resource matching both branches SHALL be counted once by physical calendar/resource identity

#### Scenario: Cursor fails or query changes
- **WHEN** a saved page token expires or its query, calendar mapping or page size differs
- **THEN** the incomplete query SHALL restart from page one without mixing old pages with fresh results or resetting cumulative bounds to bypass limits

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

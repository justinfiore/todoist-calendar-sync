# Spec Delta

## ADDED Requirements

### Requirement: Proposal preparation can census identities once
The Google Calendar API gateway SHALL provide a preparation-only read that lists identity-bearing events for every configured calendar once, with bounded pagination and the same malformed-response and collision rules as global UID lookup. The census SHALL include provider iCalendar UID, writable private planner UID, resource id, etag, status, and the fields required to compare a projection. One resource matching both keys SHALL count once. The census SHALL NOT replace a single-UID lookup outside proposal preparation, and SHALL NOT replace the shared Google cooldown already applied to 429 and recognized rate-limit 403 responses.

#### Scenario: Census covers every configured calendar once
- **WHEN** proposal preparation requests an identity census and each calendar fits in one page
- **THEN** the gateway SHALL query each configured calendar once for that census, follow only unseen page tokens, and return identity-bearing events from all of them
- **AND** a repeated token, a malformed identity field, or a result over the configured bound SHALL fail the census rather than return a partial identity set

#### Scenario: Checkpoint resume does not restore per-event searches
- **WHEN** a checkpoint resumes an interrupted proposal preparation
- **THEN** continuation SHALL be the next unseen census page or a required exact-resource read
- **AND** it SHALL NOT continue or restart a per-event iCalendar UID search and private planner-UID search as the preparation lookup

#### Scenario: Single-UID lookup is unchanged
- **WHEN** a caller looks up one event UID
- **THEN** the gateway SHALL still search every configured calendar by provider iCalendar UID and writable private planner UID
- **AND** more than one match that is not an authorized recorded relocation pair SHALL still raise a collision error

#### Scenario: Recognized rate limit still sets the shared cooldown
- **WHEN** a census list receives HTTP 403 with `rateLimitExceeded` or `userRateLimitExceeded`, or HTTP 429
- **THEN** the existing shared Google cooldown SHALL apply to that response
- **AND** an unrecognized 403 SHALL remain an authorization failure and SHALL NOT start that cooldown

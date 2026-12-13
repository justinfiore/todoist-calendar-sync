# Spec Delta

## Purpose

Keep informational SmartPlanner Slack commands usable during long-running work while preserving bounded admission, authorization and safe event processing.

## ADDED Requirements

### Requirement: Informational commands have independent response capacity
Authorized slash-command and app-mention `status` and `help` requests, including empty commands meaning help, SHALL have reserved bounded execution capacity independent of planning and feedback work. With healthy Slack and local state, they SHALL deliver substantive results without waiting for earlier long-running work or its mutation lock. Acknowledgements, command-root notices and working indicators SHALL NOT count as results.

#### Scenario: Approval waits behind sync
- **WHEN** sync holds the mutation lock, an earlier accepted approval is waiting, and a later authorized status or help command is admitted
- **THEN** the later command SHALL deliver its status summary or command guidance while sync and approval remain blocked
- **AND** its execution SHALL NOT cause a Todoist or calendar write

#### Scenario: Proposal or inference is slow
- **WHEN** an earlier command or feedback event remains stalled in provider input gathering, computation, AI inference or proposal delivery
- **THEN** a later admitted informational command SHALL deliver its substantive result before that stalled operation is released, given an independently healthy reply transport

#### Scenario: Optional working-status API stalls
- **WHEN** the optional working-status endpoint stalls but ordinary Slack replies are healthy
- **THEN** informational commands SHALL deliver their result without waiting for working-status setup or cleanup

### Requirement: Admission is bounded and distinct from completion
Socket Mode SHALL acknowledge successful queue admission within three seconds, not imply completed execution. Work overload SHALL NOT consume reserved informational capacity. When the selected capacity is exhausted or closed, the request SHALL be refused using existing busy/retry semantics, without inline execution or an accepted acknowledgement for dropped work.

#### Scenario: Work queue is full
- **WHEN** long-running callback capacity is full but informational capacity is available
- **THEN** a new work request SHALL receive the existing overload response
- **AND** an informational command SHALL still be admitted and answered

#### Scenario: Informational queue is full
- **WHEN** informational capacity is full
- **THEN** another informational request SHALL receive the existing overload response rather than silently disappear or execute on the Socket Mode callback

### Requirement: Reserved capacity does not confer authority
All lanes SHALL use the same channel, actor, bot filtering, event deduplication and command authorization rules. Only explicit informational command events SHALL use reserved capacity; proposal-thread feedback SHALL retain its existing ordered interpretation and confirmation rules.

#### Scenario: Routing cannot bypass authorization
- **WHEN** status/help comes from a forbidden actor, another channel or a bot
- **THEN** existing denial or ignore behavior SHALL apply without exposing status or causing provider writes

#### Scenario: Feedback resembles a command
- **WHEN** a proposal-thread reply says `help`, `status`, or text matched by a configured feedback rule
- **THEN** it SHALL retain thread-feedback processing rather than bypass proposal or confirmation checks as a control command

### Requirement: Concurrent callbacks retain recovery and shutdown safety
Concurrent informational and work callbacks SHALL retain event claim/release/completion semantics and reply idempotency. Shutdown SHALL reject new admissions on both lanes, bound draining and retain state ownership while an entered worker can still publish or persist, without accepting late proposal results after closure.

#### Scenario: Duplicate command and shutdown
- **WHEN** duplicate event IDs arrive across concurrent processing or shutdown begins with both lanes active
- **THEN** no duplicate action SHALL be authorized, new work SHALL be refused after admission closes, and state ownership SHALL NOT be released while an entered worker can still mutate or send

# Spec Delta

## Purpose

Let a reviewer inspect a specific SmartPlanner candidate, request a bounded revision, compare its actual effects and make an explicit plan-bound decision without reconstructing Slack message history.

## ADDED Requirements

### Requirement: Review opens on an exact candidate
An authorized reviewer SHALL open a Slack-native review from a proposal brief. The review SHALL identify run, window/timezone, revision, status and exact candidate. Navigation SHALL NOT read providers, create a revision or authorize writes. Unavailable review SHALL offer a complete candidate-bound text path.

#### Scenario: First proposal and verified successor
- **WHEN** a reviewer opens the first proposal
- **THEN** the popup SHALL open on Changes
- **AND** opening a successor with a verified predecessor SHALL open on Since last revision, with Changes still available
- **AND** a successor without trustworthy predecessor evidence SHALL open on Changes and identify comparison as unavailable

#### Scenario: Open and inspect
- **WHEN** an authorized actor opens a proposal and changes the selected review section
- **THEN** the review SHALL retain the same candidate identity and show its stored information without a provider mutation or new plan

#### Scenario: Panel cannot open
- **WHEN** an interaction expires or Slack cannot open the panel
- **THEN** the reviewer SHALL receive an explanation and a deterministic way to request that candidate's complete text in its thread

#### Scenario: Read retained detail without restoring authority
- **WHEN** an authorized actor sends `details <proposal-id> <hash-prefix>` in the originating thread for a verified retained candidate
- **THEN** the system SHALL deliver or reference that candidate's complete text, including for a superseded candidate, without treating the request as approval or replanning
- **AND** a mismatched identity or unauthorized actor SHALL receive no candidate detail

### Requirement: Review exposes complete navigable detail
The review SHALL provide Changes, Deadline risks, By day and Since last revision sections with bounded pages and visible total/page counts. Changes SHALL show baseline/proposed times, reason and eligibility; risks SHALL retain proposal-bound numbers and context. Every named task SHALL link to Todoist. Unknown context SHALL be labeled unavailable.

#### Scenario: Large candidate and repeated task names
- **WHEN** a candidate has 60 risks, 30 moves, 10 unchanged placements and repeated titles
- **THEN** every change and risk SHALL remain reachable without truncation or identity loss
- **AND** paging SHALL NOT renumber risk entries or present unchanged placements as proposed moves

#### Scenario: Agenda is not capacity
- **WHEN** the reviewer opens By day
- **THEN** a date selector SHALL expose a proposed-placement agenda for every date in the reviewed range, including an explicit empty day
- **AND** the agenda SHALL NOT imply that omitted calendar time is free or require a whole-week grid or calendar image
- **AND** unchanged context SHALL be opt-in and visibly distinct

#### Scenario: Return from task detail
- **WHEN** the reviewer opens a task's detail and returns to the plan
- **THEN** the same section, page and selected date SHALL be restored
- **AND** complete linked task context SHALL remain reachable through labeled native controls without truncated reasons becoming the only available explanation

### Requirement: Unresolved risks remain visible through review
The popup SHALL show unresolved risk count and application status above section content and provide direct risk inspection. Comparing revisions or approving a plan SHALL NOT imply that remaining risks have been resolved.

#### Scenario: One recovered task leaves other risks
- **WHEN** revision 2 adds a fifth risk and revision 3 removes only that added risk
- **THEN** comparison SHALL show the five-to-four reduction and retain access to all four original risks
- **AND** application confirmation and any successful receipt SHALL still disclose the unresolved risks

#### Scenario: Candidate has no changes or risks
- **WHEN** a candidate has zero proposed changes or no qualifying risks
- **THEN** the review SHALL state the zero count and show an explicit empty section without an invented warning or invalid pagination

### Requirement: Revision comparison distinguishes its baselines
The review SHALL distinguish calendar-baseline-to-candidate changes from predecessor-candidate-to-successor effects. It SHALL show changed, added and removed placements and risk effects using identities rather than titles. Range differences SHALL be explicit. Missing predecessor evidence SHALL be unavailable, never zero changes.

#### Scenario: One requested change and an unchanged control
- **WHEN** revision 2 changes one task's duration while another placement and a deadline risk remain unchanged from revision 1
- **THEN** Since last revision SHALL show the duration effect, distinguish the unchanged control and retain the unresolved risk
- **AND** Changes SHALL still compare revision 2 with its captured calendar baseline

#### Scenario: A request displaces another task
- **WHEN** a temporary duration request lengthens one placement and the successor removes another task's placement while adding it to the risk inventory
- **THEN** comparison SHALL show both observed effects and the increased risk count, not just request acceptance
- **AND** unchanged placements and preexisting risks SHALL remain distinguishable from the new risk

#### Scenario: Rolling horizon changes
- **WHEN** the successor's reviewed range differs from its predecessor
- **THEN** comparison SHALL disclose both ranges, compare shared scope and distinguish entering/leaving scope from scheduling changes

#### Scenario: Missing historical snapshot
- **WHEN** the predecessor snapshot cannot be verified
- **THEN** the review SHALL say comparison is unavailable and still permit inspection of the verified current candidate

### Requirement: Planning feedback is bounded and explicit
Temporary planning feedback SHALL bind to the displayed candidate and use existing validated deterministic or confirmed AI paths. The reviewer SHALL see accepted interpretation, scope, expiry when applicable and unsupported requests before execution. Feedback submission SHALL NOT enter the source Deadline/priority-edit path or grant plan-application authority.

#### Scenario: Confirm a supported temporary duration request
- **WHEN** an authorized reviewer requests a supported AI duration override
- **THEN** the system SHALL show its validated interpretation and require the existing exact confirmation before generating a successor
- **AND** temporary feedback SHALL NOT change Todoist source duration, labels, Deadline or priority

#### Scenario: Explicitly retain an earlier temporary request
- **WHEN** a reviewer requests a new duration change and explicitly retains an earlier temporary duration for the displayed successor
- **THEN** the new interpretation SHALL include both requests bound to that candidate and require existing confirmation when applicable
- **AND** confirming or submitting a new request SHALL NOT silently reuse a predecessor's confirmation or its override authority

#### Scenario: AI is disabled or request is unsupported
- **WHEN** feedback cannot be applied through an enabled supported path
- **THEN** the review SHALL identify the limitation without claiming that merely retaining the text changed planning behavior

#### Scenario: Interpretation fails and the reviewer retries in place
- **WHEN** the provider fails or returns an incomplete or invalid interpretation
- **THEN** the popup SHALL show a friendly failure reason, preserve the entered feedback and restore an in-pane Preview interpretation button without leaving the pane
- **AND** an explicit retry SHALL create a new candidate-bound attempt, hide retry controls while waiting and grant no confirmation or application authority from failed output
- **AND** provider failure logs SHALL capture bounded redacted response diagnostics, including terminal incomplete details when available, without outbound prompts or credentials

#### Scenario: Request has no schedule effect
- **WHEN** an accepted revision request produces no placement change
- **THEN** the result SHALL distinguish request acceptance from observed effects and SHALL NOT claim an improvement

#### Scenario: Source data changes before generating a revision
- **WHEN** Todoist task fields, inventory or calendar availability change after the reviewed candidate
- **THEN** a new revision SHALL fetch current task and calendar data and schedule against those inputs plus the confirmed temporary constraints
- **AND** the earlier source fingerprint SHALL NOT veto generation; immutable snapshots SHALL remain available for comparison and exact-candidate application safety
- **AND** task IDs, constraint values, reviewed range and expiry SHALL remain unchanged without another model interpretation

#### Scenario: A confirmed feedback target disappears
- **WHEN** a target task is absent, completed or no longer planning-eligible in the refreshed inventory
- **THEN** generation SHALL identify the missing target, refuse without source writes and release the interpretation for replacement
- **AND** a task with a similar title SHALL NOT inherit the constraint

#### Scenario: Confirmed time feedback conflicts with a protected placement
- **WHEN** a confirmed temporary time constraint conflicts with a placement retained by existing freeze, manual-move or group protection
- **THEN** revision generation SHALL retain that placement and continue planning other work without another model interpretation
- **AND** the successor, shared result and native review SHALL identify feedback that was not satisfied, including the affected task, retained interval and protection reason
- **AND** each affected task SHALL emit a structured warning identifying the candidate, task, retained interval, protection and constraint values without task titles or raw feedback/model text
- **AND** application authority and existing placement protections SHALL remain unchanged

### Requirement: Revision progress survives leaving review
An accepted revision request SHALL receive a shared thread receipt with actual progress and either a linked successor or an explicit failure. Closing review SHALL NOT cancel or repeat accepted work. Duplicate submissions and restart recovery SHALL reuse the durable request and successor identity.

#### Scenario: Close and reopen after submission
- **WHEN** a reviewer submits once, closes the panel and later reopens after restart
- **THEN** the system SHALL resolve the same accepted request and SHALL NOT generate a second successor for it

#### Scenario: Generation continues without an open popup
- **WHEN** a revision request is accepted and planning takes time or fails
- **THEN** the originating thread SHALL report actual accepted/running/result state and retain the reviewed candidate until a successor is confirmed published
- **AND** the result SHALL provide a review entry point or an explicit failure without automatically reopening the popup
- **AND** a later revision request SHALL remain possible; the flow SHALL NOT be limited to the prototype's three revisions

#### Scenario: The reviewer remains in the popup during generation
- **WHEN** Generate revision is queued and subsequently accepted
- **THEN** the popup SHALL show queued and generating status followed by actual completion, refusal or pending recovery
- **AND** completion SHALL offer explicit navigation to the successor without silently retargeting the old candidate

### Requirement: Interactive decisions never retarget a different candidate
Every interactive decision SHALL bind to the displayed candidate, authorized actor and originating workspace/channel/thread. Approval SHALL explicitly name application and require confirmation of scope and unresolved risks. The system SHALL recheck current authority before execution and refuse stale or mismatched intents without retargeting them.

#### Scenario: Old panel after supersession
- **WHEN** a reviewer confirms revision 1 after revision 2 becomes active
- **THEN** the system SHALL apply neither revision, explain supersession and offer explicit review of revision 2

#### Scenario: Forged or replayed interaction
- **WHEN** an interaction carries an altered candidate reference, an unauthorized actor or a previously executed submission
- **THEN** it SHALL NOT grant new write authority or repeat a provider operation

#### Scenario: Read actions and safe application
- **WHEN** a reviewer filters, closes or confirms temporary feedback
- **THEN** no plan application SHALL occur
- **AND** applying safe changes SHALL remain a separate operation using the existing eligibility and safety checks, without granting arbitrary per-task selection

#### Scenario: Review before explicit application
- **WHEN** the reviewer chooses Review application
- **THEN** the popup SHALL name the exact revision, reviewed scope, change count, eligibility and unresolved risk count before offering Confirm application
- **AND** Keep reviewing SHALL return to the prior review location without applying anything
- **AND** only confirmation SHALL submit the exact-bound approval to the existing application safety gates, without guaranteeing successful writes

#### Scenario: Leave a plan unapproved
- **WHEN** the reviewer chooses Leave unapproved, Close or the native dismiss control
- **THEN** the popup SHALL close without approval, rejection, provider mutation or cancellation of already accepted work
- **AND** the shared brief and accepted-request receipts SHALL remain available for later review

### Requirement: Shared review status reports actual outcomes
The shared brief and thread SHALL distinguish candidate review, revision in progress, superseded, rejected, applied, partial, blocked and unknown outcomes from durable state. A display-update failure SHALL NOT change authority. Private navigation SHALL NOT imply a shared decision; accepted requests and decisions SHALL produce shared receipts.

#### Scenario: Approval accepted but application is incomplete
- **WHEN** approval is recorded and application is blocked, partial or uncertain
- **THEN** the thread SHALL report the actual known outcome and remaining uncertainty instead of claiming Applied
- **AND** reopening or refreshing review SHALL NOT retry an uncertain write

#### Scenario: Shared brief refresh fails
- **WHEN** a successor is durably activated but updating the root message fails
- **THEN** the confirmed successor thread receipt SHALL remain reachable and the old root action SHALL NOT authorize the successor

### Requirement: Source task edits remain distinct
Deadline-risk inspection SHALL explain that explicit numbered thread mitigation can change native Todoist Deadline or priority under the existing validated authority path. Temporary planning feedback SHALL NOT perform those edits. Risk numbers SHALL remain exact-proposal-bound across revisions and restart.

#### Scenario: Same risk number in two candidates
- **WHEN** revision 2 assigns number 1 to a different task than revision 1
- **THEN** inspection or instructions bound to revision 1 SHALL NOT remap to revision 2's task
- **AND** the reviewer SHALL retain the existing explicit source-edit instructions and revised-proposal identity requirement

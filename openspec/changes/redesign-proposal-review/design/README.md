# Slack popup design package

Build the Slack-native popup Justin selected: a compact shared proposal, private review and revision comparison, and a shared record of requests and verified outcomes. A whole-week popup view is deferred; a date-selectable By day agenda is part of this pass.

This package preserves the approved design without depending on an Amp artifact, temporary file or live Slack account. The screenshots and recording come from the HTML simulation. They demonstrate appearance and interaction, not native Slack rendering, scheduler output or provider execution.

## Start with the working reference

- Open [review-popup.html](review-popup.html) directly in a browser. It is self-contained and works offline. It starts on revision 2's trade-off; Start walkthrough resets to revision 1. The outer revision buttons jump between example states.
- Watch [review-walkthrough.mp4](review-walkthrough.mp4) for the full sequence, including closing the popup, reopening from the thread, inspecting risks and leaving the final candidate unapproved.
- Read [design.md](../design.md) for architecture, authority, compatibility and recovery decisions. The [review spec](../specs/proposal-review/spec.md) and [message spec](../specs/proposal-message/spec.md) own the behavior contract; [tasks.md](../tasks.md) maps it to implementation and checks.

The HTML's embedded task arrays and candidate projection functions are the authored fixture source. Reuse their meaning in retained-plan test fixtures; do not copy the simulated planning algorithm into the application or add a second JSON fixture that can drift. All task identities are fictional.

## The screenshots identify concrete states

| Reference | What implementation must preserve |
| --- | --- |
| [01 · Shared thread](images/01-shared-thread.png) | Compact current-candidate brief, explicit Nothing applied, review entry point, shared accepted requests and results |
| [02 · First proposal](images/02-first-proposal.png) | Changes first, current/proposed times, eligibility, distinct change/unchanged/risk counts, complete-entry paging |
| [03 · Feedback](images/03-feedback.png) | Exact displayed revision, labeled Temporary planning feedback, explicit no source-edit/no-apply boundary |
| [04 · Confirm feedback](images/04-confirm-feedback.png) | Interpreted task/duration, scope and expiry; separate Generate revision confirmation |
| [05 · Revision 2](images/05-revision-two.png) | Since last revision first; show both longer budget and displaced expense report; risk count rises |
| [06 · Newly added risk](images/06-new-risk.png) | Risk page 2 preserves original numbers, fields and reasons, including the newly unscheduled task |
| [07 · Revision 3](images/07-revision-three.png) | Show shorter reading and recovered expense report; explicitly retain four original risks |
| [08 · Remaining risks](images/08-remaining-risks.png) | Full hard/soft Deadline context, linked identities, stable numbering and source-edit distinction |
| [09 · Application confirmation](images/09-confirm-application.png) | Exact revision and application scope, warning that approval does not resolve risks, explicit Confirm application |
| [10 · Narrow layout](images/10-narrow-layout.png) | Readable hierarchy and reachable controls at a narrow width; illustrative Chromium layout, not a Slack phone screenshot |

The same popup over the dimmed conversation is the visual anchor throughout:

![Revision 2 reveals a newly displaced task](images/05-revision-two.png)

The successor improves one risk without concealing the others:

![Revision 3 retains four unresolved risks](images/07-revision-three.png)

## The walkthrough has three candidates, not three independent plans

All candidates review Dec 21–28, 2026 in America/New_York. The fixture has 32 unchanged placements throughout. Proposed-change totals are not total task or risk counts.

| Candidate | Changes | Risks | Budget | Expense report | Reading |
| --- | ---: | ---: | --- | --- | --- |
| 1 | 24 | 4 | Tue 9:00–9:30 AM | Tue 9:30–10:00 AM | Tue 3:00–4:00 PM |
| 2 | 23 | 5 | Tue 9:00–10:30 AM | No proposed slot; new Tue Deadline risk | Tue 3:00–4:00 PM |
| 3 | 24 | 4 | Tue 9:00–10:30 AM | Tue 3:30–4:00 PM; recovered | Tue 3:00–3:30 PM |

First request: “Give Review monthly budget 90 minutes for this plan.” Second request: “Keep Review monthly budget at 90 minutes and make Read industry roundup 30 minutes for this plan.” Each request binds to its displayed candidate. The second explicitly reconfirms the retained temporary duration; predecessor confirmation is not reusable authority. Todoist source durations remain 30 minutes for budget and 60 minutes for reading.

The original risks are Prepare quarterly tax estimate (hard, P1), Renew parking permit (hard, P2), Review insurance options (soft, P3) and Update portfolio (soft, P3). They remain in every candidate. The expense report (hard, P2) is added only in revision 2. Numbering belongs to each proposal's retained risk inventory, not to a global task index.

Acceptance sequence:

1. Inspect the first candidate's Changes and risks. Read counts without expanding all 24 changes or the 32 unchanged placements.
2. Request and confirm the 90-minute budget interpretation. Close review while work runs; the thread owns accepted/running/result state. Nothing is applied.
3. Reopen revision 2 on Since last revision. Observe the budget effect, removed expense placement, unchanged controls, and risk count of five. Inspect risk page 2.
4. Request the second revision and confirm both temporary durations for the displayed candidate. Reopen revision 3; verify the recovered expense placement and four remaining risks.
5. Inspect the four risks and Review application. Keep reviewing returns to the same section/page; Leave unapproved closes without making a decision. This is how the recording ends.
6. In a separate application-contract check, confirm the exact candidate through existing safety gates. Show actual success, partial, blocked or unknown receipt and remaining risks. The recording does not exercise this provider path.

Use stored candidate fixtures to assert these review differences independently of scheduling. Actual planner tests must cover valid overrides and safety without requiring this authored calendar outcome.

## Each screen has one authority boundary

| State | Controls and next state | Allowed effect |
| --- | --- | --- |
| Shared brief | Review revision N; Full text in thread; existing structured decision instructions | Open a candidate-bound review or read-only text operation |
| Changes | Review section; Previous/Next; task detail; Request a revision; Inspect remaining risks; Review application | Read retained current-calendar-to-candidate facts only |
| Deadline risks | Same paging; original numbers, linked task, project, Deadline, mode, P1–P4 and reason; source-edit instructions | Read only; explicit numbered thread replies have the separate existing source-write authority |
| By day | Date selector across reviewed range, bounded agenda, opt-in unchanged context | Read retained proposed placements; empty time is not proof of capacity |
| Since last revision | Previous/current revision and ranges, added/removed/changed placements, new/resolved/remaining risks, unchanged summary | Read predecessor-to-successor facts only; never claim acceptance proves improvement |
| Task detail | Real Todoist link; Back to plan | Read only; restore prior section/page/date |
| Temporary feedback | Labeled input, Back, Preview interpretation | Validate supported input for this exact candidate; no source or Calendar mutation |
| Confirm feedback | Interpreted tasks, scope, expiry, Edit request, Generate revision | Existing deterministic/confirmed-AI planning authority only; never Calendar approval |
| Revision accepted/running | Close popup; shared progress receipt; later Review revision N | Queue/reconcile one request; activate successor only after confirmed publication; never auto-reopen |
| Application confirmation | Apply revision N?; full scope/change count/eligibility/risks; Keep reviewing; Inspect risks first; Leave unapproved; Confirm application | Only Confirm application submits exact-candidate approval to existing safety gates |
| Outcome | Shared verified receipt; retained read-only detail | Report actual results; reopening cannot reapply, and approval cannot resolve risks by assertion |
| Superseded/expired/unavailable | Explain state; Open latest explicitly; exact-candidate text fallback | No silent retarget, new authority, duplicate operation or unverified success |

X, Close and Leave unapproved dismiss browsing. They are not Reject or Cancel. Accepted work continues even when browsing ends. Application accepted is not application completed.

## Build native Slack views, not a web app

Use a modal title and native dismiss/submit footer; section/context blocks for identity, counts and content; native section/date selection; actions for paging and secondary paths; a multiline input for feedback; and task links to Todoist. Use one updated view rather than accumulating nested screens. Slack controls layout, typography, focus and scrolling. Preserve information hierarchy, labels and navigation, not custom CSS measurements.

The complete modal must keep identity and warning context above section content and fit actual Block Kit limits using whole-entry pagination. Long reasons remain accessible via retained task detail. Preserve review location on Back, label inputs, support keyboard/native dismiss and use warning text alongside color. Exact candidate bindings stay server-side; Slack view hashes only protect rendering races.

The prototype omits or simplifies some required behavior:

| Prototype convenience | Actual implementation |
| --- | --- |
| Outer revision jump buttons, fake Slack workspace/chrome | Design controls only; do not implement them in Slack |
| Fixed Tuesday excerpt | Native date selector and agenda for every reviewed day, including empty days; no week grid |
| Fixed three candidates; Request revision absent after candidate 3 | Continue supported revisions while the candidate is active; three is only the example's stopping point |
| Instant generation and a simulated successful application receipt | Actual durable progress and verified provider outcomes, with failure/restart/uncertainty handling |
| Example expiry of 15 minutes and prefilled feedback matching | Existing actual confirmation expiry and validated supported deterministic/AI requests; truthful unsupported/disabled paths |
| Fake task links and unlinked task names in some shared receipts | Real Todoist task links everywhere the messaging contract requires them; no visible raw task ids |
| Eligibility tags on entries, but no aggregate in the brief/confirmation | Aggregate apply-safe eligibility in brief and application confirmation, in addition to per-change eligibility |
| Compact review button without the full fallback instructions | Full text in thread control plus `details <proposal-id> <hash-prefix>` and existing exact structured decisions |
| No modal buttons for safe-only, Reject or Acknowledge | Preserve their existing distinct text operations via complete detail; do not invent arbitrary row selection |
| Handwritten comparison explanations | Derive effects from retained snapshots; use stored reasons, or say unavailable; no extra rationale-generation call |
| Browser focus and narrow styling | Native Slack desktop/phone verification later; the HTML cannot prove either client |

When prototype copy and the delta specs differ, the specs and these explicit translations own behavior. This prevents accidentally implementing simulation shortcuts while preserving the selected experience.

## Validation and capture provenance

The supplied captures were produced from the identical supplied HTML using Chromium at 1180 × 980 CSS pixels and 2× scale; the narrow capture uses 390 × 1050 at 2× scale. They were visually inspected, including the two risk pages, feedback/confirmation, revision comparisons and application confirmation. The inspected 36-second recording follows both replans with a real moving pointer, returns to the thread twice and ends without applying.

The simulation was also exercised for page 2 of the 24 changes, the added fifth risk, explicit reconfirmation of both durations, unapproved close, unsupported example input, Escape/focus restoration and narrow overflow. These checks do not replace implementation tests or native Slack checks.

To reproduce the images, open the HTML at the stated viewport and scale. Use the outer jumps for candidate screens, the section selector for risks, Request a revision for feedback/confirmation, and Review application for the final decision. Close candidate 3 to reproduce the shared-thread screenshot. Capture each screen only after its controls and content settle. Retain the original references; add separately labeled actual Slack evidence during implementation, not screenshots that silently pretend the simulation was native Slack.

Remaining implementation checks include empty/large/long-title content, all dates, supersession during confirmation, expired triggers/interpretations, failed publication/root update, retries/restarts, unavailable predecessor, text fallback and actual incomplete application. Tasks 1.3–5.2 specify the checks and permissions. A live Slack post, provider write, app reinstall or deployment still requires its own authorization.

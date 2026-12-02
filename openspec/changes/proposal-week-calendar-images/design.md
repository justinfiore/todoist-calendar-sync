# Design

## Context

See proposal.md for why. The Slack app manifest grants `chat:write`, `commands`, `app_mentions:read`, `assistant:write`, and `channels:history`. It does not grant `files:write`, and no code path uploads a file. The proposal text shape, including the collapsed unchanged calendar, comes from `refactor-slack-proposal-output`.

## Goals / Non-Goals

**Goals:**

- One calendar image per week of the planning window, labeled with that week, posted in the proposal thread in week order.
- The message text carries the changes and the unchanged count, not the schedule listing.
- A missing upload scope degrades to text plus a notice, not a failed proposal.

**Non-Goals:**

- Drawing placements the proposal does not change as proposed changes.
- Interactive Slack calendars. The deliverable is an image.
- Changing planning, approval, or the reply grammar.

## Decisions

1. **Render one week grid per image.** Each image is a week calendar in the messaging timezone, labeled with the week's start and end dates. Blocks the proposal places or moves are drawn at their proposed times. The window is split on week boundaries, so an eight-day window starting Sunday yields two images.
   Alternative considered: one continuous image for the whole window. Rejected, because a thirty-day window becomes unreadable and the reader asked to look at one week at a time.

2. **Upload with `files:write`, and say so when it is missing.** The manifest and the Slack guide gain `files:write`, and the operator reinstalls the app. If the upload is rejected for a missing scope, the proposal text still posts and says the calendar image could not be attached.
   Alternative considered: a text grid in the message. Rejected, because that is the dump this replaces and it overflows the message the same way the current list does.

## Risks / Trade-offs

- [The installed app lacks `files:write` until the operator reinstalls] → The text still posts and names the missing image. The guide says to reinstall.
- [A week image is generated for a window with nothing proposed] → The image still shows the week, so the reader sees an empty calendar rather than wondering whether the image failed.

## Migration Plan

No stored-state migration. The manifest change takes effect only after the operator reinstalls the Slack app. Rollback is reverting the renderer and the manifest entry.

## Open Questions

None that change the specs or the task breakdown.

# Proposal

## Why

The proposed schedule is easier to read as a calendar than as a list, and a list is what makes a proposal too long to read. The text of a proposal should say what would change. The picture should show what the resulting week looks like.

## What Changes

- The proposed schedule is delivered as calendar images, one image per week of the planning window, posted in the proposal thread. A window within one week produces one image. A window covering more than one week produces one image per week, in order, each labeled with its week.
- The message text does not list the schedule entry by entry. Placements the proposal does not change stay a count and are not drawn as proposed changes.
- Uploading an image requires `files:write`, which the Slack app does not grant today. The manifest and the Slack guide gain it, and the operator reinstalls the app. Until that scope is present, the proposal text still posts and says the calendar image could not be attached.

## Capabilities

### New Capabilities

- `proposal-schedule-image`: rendering the proposed schedule as one labeled calendar image per week and uploading those images to the proposal thread.

### Modified Capabilities

None.

## Impact

- Adds an image renderer and a Slack file upload alongside `MessageRenderer` and `SlackMessagingGateway`.
- Adds `files:write` to `conf/smartplanner-slack-app-manifest.example.yaml` and the documented scopes. The installed app must be reinstalled before images deliver.
- Depends on the proposal message shape from `refactor-slack-proposal-output`: the text already collapses the unchanged calendar to a count and leads with changes. This change supplies the picture that replaces the schedule listing.
- No change to planning, approval, or the reply grammar.

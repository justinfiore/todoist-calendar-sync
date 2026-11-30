# Spec Delta

## ADDED Requirements

### Requirement: Date-form edits do not silently authorize schedule conversion
SmartPlanner SHALL distinguish nonblocking date markers from timed work. Calendar edits that change date form or move/resize an all-day marker SHALL remain explicit conflicts without Todoist mutation. A fresh plan authorized under normal planning-mode rules SHALL be allowed to convert a verified current marker into timed work without extra conversion approval; that authority SHALL NOT weaken ordinary sync/writeback guards or alter legacy due-only behavior.

#### Scenario: Marker is dragged into the hourly grid
- **WHEN** a user converts an owned nonblocking date marker into a timed calendar event outside a matching authorized planner operation
- **THEN** writeback SHALL leave Todoist Due, native duration, Deadline, recurrence, and completion unchanged and report review required
- **AND** planning SHALL remain blocked on that unresolved projection conflict rather than discard the edit

#### Scenario: Marker date is dragged to another day
- **WHEN** a user moves an owned date marker to a different all-day date
- **THEN** sync SHALL report a date-only edit conflict without guessing a new Todoist preference or duration

#### Scenario: Authorized conversion echo
- **WHEN** a verified conversion authorized under normal planning-mode rules is returned by the calendar change feed
- **THEN** sync SHALL recognize its operation and timed baseline without converting again, duplicating coverage, or treating it as an unauthorized manual edit

#### Scenario: Timed event is made all-day
- **WHEN** a user changes a timed current event to an all-day event without reviewed resolution
- **THEN** writeback SHALL retain the live edits, withhold Todoist updates, and report the date-form conflict

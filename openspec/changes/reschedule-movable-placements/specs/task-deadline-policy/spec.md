# Spec Delta

## MODIFIED Requirements

### Requirement: Hard deadlines constrain completion and protect needed capacity
The scheduler SHALL reject completion after an effective hard Deadline and give approaching hard commitments strong urgency. It SHALL protect capacity needed to meet feasible hard Deadlines from displacement by soft work. It SHALL preserve detected hand-moved placements when `planner.stability.keep_manual_moves` is true (the default), and preserve frozen placements independently of that setting, and report infeasible hard commitments rather than silently scheduling them late. The freeze window SHALL be controlled by `planner.stability.freeze_within` (default `PT48H`). Among optimizer-eligible tasks, an ordinary current time outside the freeze window, or an unfrozen hand-moved time with `keep_manual_moves` false, SHALL NOT count as protected capacity. Tasks carrying the configured manual label SHALL remain excluded from automatic movement and their existing timed placements SHALL remain hard blockers regardless of these settings.

#### Scenario: Soft work would consume the last hard opportunity
- **WHEN** a soft task competes for the only feasible interval in which a hard task can finish on time
- **THEN** the scheduler SHALL protect that interval for the hard commitment
- **AND** SHALL leave the soft task eligible for another interval, including after its target

#### Scenario: Hard work can safely wait
- **WHEN** a soft task can run first and the plan still has feasible capacity to complete all otherwise feasible hard commitments on time
- **THEN** the scheduler SHALL allow the urgent soft task to precede hard work rather than imposing unconditional hard-first ordering

#### Scenario: Protected placements leave insufficient hard capacity
- **WHEN** a hand-moved placement with `keep_manual_moves` true, or a frozen placement with either setting, prevents a hard task from fitting before Deadline
- **THEN** the planner SHALL preserve that placement and report the hard scheduling risk

#### Scenario: An ordinary current time blocks a hard deadline
- **WHEN** an optimizer-eligible planner-owned task sits at a time the user did not move by hand, outside the freeze window, and that time is the only interval in which a hard task can finish on time
- **THEN** the planner SHALL propose moving the ordinary placement and SHALL schedule the hard task on time

#### Scenario: An unprotected hand-moved time blocks a hard deadline
- **WHEN** `keep_manual_moves` is false and an optimizer-eligible hand-moved placement is neither explicitly frozen nor inside the configured freeze window, and moving it from the only interval usable by a waiting hard task permits both tasks to be scheduled within their hard constraints
- **THEN** the planner SHALL propose moving that placement and SHALL schedule the hard task on time, subject to the existing approval policy for applying moves

#### Scenario: Squatters' rights do not override needed hard capacity
- **WHEN** all hard commitments can be completed on time only by moving an unprotected hand-moved incumbent out of its current interval
- **THEN** hard-capacity protection SHALL take precedence over the incumbent's soft retention preference
- **AND** the incumbent SHALL remain eligible for a proposed move rather than being treated as a hard blocker

#### Scenario: Equally ranked hard commitments cannot both fit
- **WHEN** an unprotected hand-moved incumbent and a competing hard task have the same Todoist priority, effective deadline date, and hard classification, and insufficient capacity exists to complete both before their deadline even if the incumbent moves
- **THEN** the incumbent SHALL retain its feasible current interval and the competing task SHALL be reported at risk
- **AND** capacity-pressure differences or task ordering SHALL NOT evict the incumbent in this exact tie

#### Scenario: Manual-labeled capacity remains unavailable even to hard work
- **WHEN** a task carrying the configured manual label occupies the only interval in which another task can meet a hard deadline
- **THEN** the planner SHALL preserve the labeled task's interval, SHALL NOT schedule over it, and SHALL report the hard scheduling risk regardless of `keep_manual_moves`

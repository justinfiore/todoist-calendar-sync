# Spec Delta

## MODIFIED Requirements

### Requirement: Hard deadlines constrain completion and protect needed capacity
The scheduler SHALL reject completion after an effective hard Deadline and give approaching hard commitments strong urgency. It SHALL protect capacity needed to meet feasible hard Deadlines from displacement by soft work. It SHALL preserve placements the user moved by hand and frozen placements, and report infeasible hard commitments rather than silently scheduling them late. A current time the user did not move by hand and that is outside the freeze window SHALL NOT count as protected capacity.

#### Scenario: Soft work would consume the last hard opportunity
- **WHEN** a soft task competes for the only feasible interval in which a hard task can finish on time
- **THEN** the scheduler SHALL protect that interval for the hard commitment
- **AND** SHALL leave the soft task eligible for another interval, including after its target

#### Scenario: Hard work can safely wait
- **WHEN** a soft task can run first and the plan still has feasible capacity to complete all otherwise feasible hard commitments on time
- **THEN** the scheduler SHALL allow the urgent soft task to precede hard work rather than imposing unconditional hard-first ordering

#### Scenario: Protected placements leave insufficient hard capacity
- **WHEN** a hand-moved or frozen placement prevents a hard task from fitting before Deadline
- **THEN** the planner SHALL preserve that placement and report the hard scheduling risk

#### Scenario: An ordinary current time blocks a hard deadline
- **WHEN** a planner-owned task sits at a time the user did not move by hand, outside the freeze window, and that time is the only interval in which a hard task can finish on time
- **THEN** the planner SHALL propose moving the ordinary placement and SHALL schedule the hard task on time

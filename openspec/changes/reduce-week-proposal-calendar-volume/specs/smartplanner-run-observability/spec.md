# Spec Delta

## ADDED Requirements

### Requirement: Bulk preparation reads stay on the issuing phase
A shared identity census and each exact projection read SHALL be attributed to the phase that issues them. Provider snapshots on phase end SHALL remain cumulative for the run. A comparison of request volume SHALL use the delta between the snapshot before a phase and the snapshot at its end, and SHALL NOT add snapshots from nested or repeated phases. Phase duration SHALL be the difference between matching phase start and phase end elapsed times, not a sum of inclusive spans that share a name.

#### Scenario: Census is not charged to every verification
- **WHEN** proposal preparation performs one identity census and then verifies each recorded projection from that census
- **THEN** the census attempts SHALL appear on the census phase, and each exact read SHALL appear on the exact-read phase
- **AND** verification SHALL NOT be reported as having issued one full-calendar scan per projection when those scans were not dispatched

#### Scenario: Resume does not double-count a committed page
- **WHEN** preparation reuses a durably committed census page or exact read and dispatches only the remaining pages
- **THEN** provider attempt totals SHALL include the remaining dispatches and their retries once
- **AND** the reused page SHALL be reported as avoided work, not as another HTTP attempt

### Requirement: Week-proposal comparisons name their denominator and outcome
A proposal timing summary used for a before/after Calendar-volume check SHALL include horizon duration, owned projections verified, configured calendar count, whether pre-plan sync ran, and whether Slack delivery was confirmed. The read-set size used as a progress denominator SHALL NOT be reported as the owned-projection count. Elapsed time SHALL be run-start to publication when a proposal is delivered, and run-start to the failed phase end when it is not. HTTP attempts, retries, recognized rate-limit responses, and actual backoff SHALL be reported as separate counts. A historical successful publication, a later failed preparation, and an already-improved quiet sync SHALL NOT be treated as the same comparison.

#### Scenario: Export ends at publication
- **WHEN** a diagnostic export contains phase events through publication and no terminal work summary
- **THEN** end-to-end elapsed and provider totals SHALL be taken from the publication phase snapshot
- **AND** the summary SHALL say that Slack receipt after publication is outside that snapshot

#### Scenario: Failed attempt is not a delivered baseline
- **WHEN** preparation fails during verification and no proposal is delivered
- **THEN** the summary SHALL report the failed phase, checked count, read-set denominator, attempts, retries, rate-limit responses, and actual backoff for that attempt
- **AND** it SHALL NOT describe the attempt as a successful optimized publication or as a measured improvement of pre-plan sync

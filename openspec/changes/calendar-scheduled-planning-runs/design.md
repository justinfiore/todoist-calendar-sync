# Design

## Context

See `proposal.md` for motivation. Findings below are from this checkout, not a production inspection:

| Source | Observed contract / limitation |
| --- | --- |
| `ProductionIntegrationConfig.groovy:435–484` | Unique named runs, Duration horizon PT5M..P90D, required interval PT10S..P30D, initial delay up to P30D; startup defaults true. No calendar trigger. |
| `SmartPlannerDaemon.groovy:76–107,641–715,766–784` | `scheduleWithFixedDelay`; next run after completion; startup resets timers. Per-run active/pending flags and global mutation lock are in-memory. A duplicate trigger queues one additional run, not durable occurrence deduplication. Retry delay is capped exponential backoff, not a bounded number of attempts; one-shot retries coexist with the periodic timer. |
| `SmartPlannerDaemon.groovy:641–676` | Range is `[actual startedAt, startedAt + Duration horizon)`. Preview saves a plan, then proposal publication precedes conversation persistence. Delivery key is `daemon:runName:proposalId`, not calendar occurrence. A fresh preview on retry can change proposal identity. A successful new parent supersedes the previous conversation for the same run only. |
| `SmartPlannerDaemon.groovy:204–260` | Slack `plan [run-name]` is immediate; unnamed command invokes all runs. `replan` revises an active thread. `status` reads runtime state. No command edits scheduling config. |
| `messaging/ScheduleOccurrence.groovy` and `MessagingService.groovy:83–118,582–595` | Stored-plan summary delivery already parses daily/weekly/restricted cron expressions and uses local-time due windows. Gap resolves to first valid civil time, fold shares one civil occurrence key. This is not a planning trigger, has no persistent planning cursor, and its schedule hash does not include zone or run name. Reuse resolution semantics, not the whole summary identity/window model. |
| `state/ConversationStore.groovy:15–185` | Locked atomic JSON writes, durable conversations and inbound-event claims. A different process owner can reclaim an inbound claim; this is restart recovery, not multi-process leasing. No planning occurrence ledger. |
| `messaging/SlackSocketModeMessagingSurface.groovy:235–280` | Delivery ledger returns known DELIVERED receipts and blocks unsafe resend. Ambiguous returned outcomes / failed finalization become UNKNOWN. A thrown outbound exception is recorded FAILED with TRANSPORT classification; calendar recovery must not interpret every FAILED receipt as definitely unsent. |
| `SmartPlannerDaemonSpec.groovy:556,1240,1316,1413` | Existing tests cover proposal correlation/restart, interval timers and coalescing, transient retries, and event claims—not calendar admission through restart or DST. |

Main `planner-schedule-sync` preserves separation of planning and writes. The active `planner-integration` delta's main-application spec already covers named horizons, coalescing, proposal correlation and transient failures. This proposal adds a new trigger capability without editing either spec's unrelated contracts.

## Goals / Non-Goals

**Goals:** Generic configurable weekly civil-time admission; deterministic recovery with persistent state; one independently tracked logical occurrence per named run; unchanged approval safeguards; useful next-due/retry/delivery-uncertainty status. Automatic resend favors delivery over duplicate-parent prevention when Slack's outcome is unknown.

**Non-Goals:** General cron/RRULE engine, external cron deployment, active-active replicas, exactly-once Slack networking, automatically applying proposals, changing sync/item-poll cadences, altering summary delivery schedules, changing horizon arithmetic, or touching live configuration in this planning task. Both horizons become due at 05:00; they need not begin or finish simultaneously under the existing global mutation lock.

## Decisions

### 1. Add a narrow weekly trigger, not another interval convention

Proposed configuration (illustrative only; not currently supported). These are two examples of generic named runs, not built-in horizons or hard-coded day/time values:

```yaml
planner:
  daemon:
    planning_runs:
      - name: eight-day
        horizon: P8D
        calendar:
          day_of_week: SUNDAY
          local_time: "05:00"
          timezone: America/New_York
      - name: thirty-day
        horizon: P30D
        calendar:
          day_of_week: SUNDAY
          local_time: "05:00"
          timezone: America/New_York
```

Require exactly one trigger: existing interval/periodicity OR calendar. Keep interval defaults and aliases unchanged. Calendar requires valid day, HH:mm and explicit IANA ZoneId; reject unknown calendar keys and mixed interval/initial_delay/run_on_startup fields, even explicit false startup, to avoid silently ignored timing options. No inherited host zone. Weekly-only typed fields avoid implying arbitrary cron support; broader syntax can be separate work.

Keep P8D/P30D as existing Durations (192/720 elapsed hours) anchored to actual planning start, not the missed scheduled time. This intentionally separates trigger DST behavior from horizon arithmetic. Local-date horizons would be a separate behavior change requiring approval.

### 2. Resolve each week in local calendar time

Resolve the configured date/time through ZoneRules on each evaluation. Never add 604800 seconds to the previous instant. At a nonexistent time use the first valid time after the gap; at a repeated time use the earlier offset and one civil key. Preserve the nominal local date/time in identity, storing the resolved instant/offset separately.

For the requested 05:00 New York schedule, no gap/fold ambiguity occurs, but UTC changes: 2027-03-07 05:00 = 10:00Z; 2027-03-14 05:00 = 09:00Z; 2027-10-31 05:00 = 09:00Z; 2027-11-07 05:00 = 10:00Z. Neighboring intervals are 167 and 169 hours rather than always 168.

Use a bounded calendar recheck (at most 60 seconds) against the injected wall clock plus a wakeup near the next due instant. Recheck due-ness on wakeup so backward jumps do not fire early and forward jumps/suspend use missed-run rules. Ordinary run duration, retry delays and manual commands never move the weekly anchor. Equal-due runs are admitted independently in configuration order; no provider mutations overlap.

### 3. Persist admission and retain one newest catch-up, not every missed week

Owner-approved policy: first-ever activation establishes durable state and immediately admits the most recent configured occurrence at or before now, even if it predates activation. Do not enumerate pre-activation history beyond that occurrence. After initialization, consider due occurrences since the durable watermark, including exact equality with now. On downtime/forward jump, record older unstarted occurrences as skipped (compact ranges permitted) and execute only the newest due occurrence per run. No separate startup run or age limit on newest catch-up. Starting Sunday at 06:00 catches today's 05:00; starting before Sunday's 05:00 catches the previous Sunday while leaving the upcoming occurrence due normally.

Finish an already admitted occurrence before admitting its newest successor. Newer weeks may be recorded as pending, at most one newest unstarted candidate per run. Repeated wakes, retries, restart and clock rollback cannot re-admit a terminal occurrence. Retry is tied to the same occurrence with persisted attempt/retryAt; use existing capped backoff, and do not create a second weekly retry stream. Unknown delivery automatically retries that same prepared publication rather than waiting for operator reconciliation; other runs and independent polls remain eligible.

Persist a versioned calendar-run journal under the configured durable planner deliveries state, following existing file-lock/atomic-write patterns. Store run/config identity, activation time, evaluated watermark/skipped ranges, scheduled civil label and resolved instant, state/attempt/retryAt, plan ID/version/hash, rendered message/delivery key and correlated receipt/thread. Persist before any outbound proposal attempt. Crash before durable prepared state may recompute a read/preview, leaving an orphan immutable plan, but must not publish an unbound message.

Identity is run name + canonical weekly fields including zone + horizon + Slack destination (a schedule revision), then nominal local occurrence label. Exclude execution time, list order and generated proposal ID. Reordering config is a no-op. A rename or semantic edit establishes a new revision and immediately catches its newest due occurrence under the same first-activation policy. Old in-flight revisions must finish before replacement becomes runnable; do not silently abandon uncertain publication. Preserve terminal high-water marks when compacting; loss of state causes new activation and can repeat previously completed work, so persistent storage remains required.

### 4. Resume the exact prepared publication, never blindly regenerate

States: admitted/preparing → prepared → publishing → published; failed or uncertain attempts retain retry state. Persist plan and exact rendered payload before sending with an occurrence-bound logical delivery key. Reuse that payload/key across retries. If delivery is confirmed, use its durable receipt to reconstruct the exact conversation and finish same-run supersession idempotently. Mark published only after correlation is durable. A crash after a confirmed durable receipt but before conversation save must not create another parent or regenerate a plan.

Owner-approved exception for calendar publications: automatically resend when a prior attempt has an uncertain outcome, including interrupted PENDING/ATTEMPT, UNKNOWN/NEEDS_RECONCILIATION or transport-ambiguous FAILED. Retain truthful unknown outcomes and append an audited retry authorization/attempt linked to the same occurrence and exact payload; do not falsely mark the old attempt definitely unsent or discard its history. Extend DeliveryLedger with an explicit scheduled-publication retry path that can atomically claim the next attempt under the same logical key despite an uncertain prior attempt. Do not weaken barriers for unrelated summaries, replies or manual publications. The exclusive daemon owner ensures an interrupted attempt is not still being sent by another live process. Persist each attempt before send and the confirmed receipt before completing the conversation.

This is at-least-once delivery intent, not exactly-once Slack delivery. Retry can create duplicate parents if Slack accepted the earlier attempt; retries do not regenerate a plan. Correlate the confirmed receipt selected for this occurrence as its sole active conversation. Every uncorrelated duplicate thread remains unauthorized for feedback/apply; never infer its authority from text or plan ID. If several attempt receipts are known, keep their history but activate only the journal-selected thread. Once a confirmed receipt is durable, stop retries and recover from it. No dedicated operator recovery CLI or manual reconciliation gate is required for publication uncertainty under this decision.

Scheduling never authorizes apply. Retain inbound actor/thread validation, exact-plan approval, stale proposal rejection, and same-run supersession; eight-day and thirty-day conversations remain distinct. Existing explicitly enabled calendar writeback, sync or lifecycle features may independently mutate remote state, so do not describe the entire daemon as read-only merely because planning is proposal-only.

### 5. Keep manual work and observability separate

Manual `plan` and thread `replan` retain current behavior and do not consume, complete or move a calendar occurrence. Duplicate manual triggers may retain existing one-pending coalescing; calendar duplicates must not turn into that extra run. Serialize manual and calendar work through the existing mutation lock. A manual proposal may supersede an older same-run parent as today, but cannot rewrite its scheduled ledger entry. While a scheduled publication remains in progress, fresh same-run publication stays queued behind its automatic retries; operator reconciliation is not a prerequisite for progress.

Expose trigger type, zone, nextCalendarRunAt (instant plus local date/time/offset), last scheduled occurrence/outcome, retryAt/attempt, skipped count/range and uncertain-attempt/possible-duplicate identity. Do not overload next-due with retry time. Slack status should distinguish due/admitted, running, retrying uncertain delivery and waiting for feedback. A successful proposal is scheduling completion; waiting for approval does not pause the next weekly trigger.

## Resolved Owner Decisions — Not Implementation Authorization

All five policy choices were answered by the owner in this thread. They govern generic configured weekly runs; Sunday 05:00 and P8D/P30D remain examples. No material owner questions remain open for this scope.

1. **Missed runs / first activation:** Immediately catch up only the newest missed occurrence, including on first activation, with no age limit. Rejected alternatives: future-only activation, skip-all, and a 24-hour grace window.
2. **Proposal lifecycle:** Separate proposals per named run at its configured cadence; each supersedes its own prior proposal even if unapproved. Do not combine horizons or pause for feedback.
3. **Horizon meaning:** Preserve elapsed Duration ranges from actual planning start. Local-calendar-day and scheduled-time-anchored ranges are out of scope.
4. **Publication uncertainty:** Automatically resend the same prepared proposal despite possible duplicates. Operator-blocked reconciliation and a dedicated recovery CLI are not required for this policy.
5. **Deployment contract:** One active daemon, persistent deliveries state and an exclusive ownership lock rejecting a second daemon. Active-active replicas and cross-host failover are out of scope.

Approval of these planning decisions does not authorize implementation, live provider calls or rollout.

## Risks / Trade-offs

- Local durable state and Slack are not one transaction → automatically retry the same prepared publication and expose ambiguity/possible duplicates; the owner accepts duplicate parents in exchange for delivery progress.
- Duplicate Slack parents can remain visible after an uncertain send → activate only the confirmed journal-selected thread, retaining exact-plan/actor checks; uncorrelated duplicates cannot authorize changes.
- Existing conversation event reclaim assumes a prior process is dead → acquire an exclusive state-directory daemon lock before any recovery/provider work; reject a second owner, with OS lock release on process exit.
- Two runs due together queue behind long planning or sync work → persist due times and show actual start/lateness; do not promise both execute exactly at 05:00.
- A prepared plan can age during downtime → preserve exact sent/uncertain identity through retries; existing stale-input guards remain mandatory at apply. Operator can reject the correlated proposal and request a fresh plan; do not silently substitute payloads.
- State corruption/read-only disk or journal migration failure → fail closed before calendar publication, preserve files, emit actionable secret-free status. No fallback to stateless scheduling.
- JVM tzdb updates can change future resolution → retain past nominal labels and resolved instants; recompute future occurrences using installed rules and test independently of machine timezone.

## Migration Plan

After separate implementation authorization: run hermetic checks, then an isolated preview-mode daemon with all independent mutation features disabled and disposable messaging/state. Back up state while stopped. Leave interval configurations untouched; explicitly opt selected names into calendar config. Confirm both next due instants and durable ownership before enabling. Never enable production or issue live Slack/provider writes as part of this proposal.

Rollback by stopping the daemon and restoring interval configuration/binary compatible with pre-change state; preserve the calendar journal/delivery evidence, including uncertain attempts. Do not let an older binary consume the new retry lifecycle without schema compatibility checks. Downgrading must not delete files or silently re-admit an occurrence when calendar mode is re-enabled. Resume with the same semantic identity/watermark unless deliberately activating a new schedule revision, which immediately catches up its newest due occurrence.

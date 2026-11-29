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

**Goals:** Weekly civil-time admission; deterministic recovery with persistent state; one independently tracked occurrence per named run; unchanged approval safeguards; useful next-due/retry/blocked status.

**Non-Goals:** General cron/RRULE engine, external cron deployment, active-active replicas, exactly-once Slack networking, automatically applying proposals, changing sync/item-poll cadences, altering summary delivery schedules, changing horizon arithmetic, or touching live configuration in this planning task. Both horizons become due at 05:00; they need not begin or finish simultaneously under the existing global mutation lock.

## Decisions

### 1. Add a narrow weekly trigger, not another interval convention

Proposed configuration (illustrative only; not currently supported):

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

Recommended policy, pending owner approval: first-ever activation establishes a durable activation time and waits for the first occurrence at or after activation; it does not invent a prior-week run. After initialization, consider due occurrences since the durable watermark, including exact equality with now. On downtime/forward jump, record older unstarted occurrences as skipped (compact ranges permitted) and execute only the newest due occurrence per run. No extra startup run; no age limit on newest catch-up. This avoids a multiweek Slack flood while still catching a missed Sunday on Monday.

Finish or reconcile an already admitted occurrence before admitting its newest successor. Newer weeks may be recorded as pending, at most one newest unstarted candidate per run. Repeated wakes, retries, restart and clock rollback cannot re-admit a terminal occurrence. Retry is tied to the same occurrence with persisted attempt/retryAt; use existing capped backoff, and do not create a second weekly retry stream. Unknown-delivery blocks that run until reconciliation, while other runs and existing independent polls remain eligible.

Persist a versioned calendar-run journal under the configured durable planner deliveries state, following existing file-lock/atomic-write patterns. Store run/config identity, activation time, evaluated watermark/skipped ranges, scheduled civil label and resolved instant, state/attempt/retryAt, plan ID/version/hash, rendered message/delivery key and correlated receipt/thread. Persist before any outbound proposal attempt. Crash before durable prepared state may recompute a read/preview, leaving an orphan immutable plan, but must not publish an unbound message.

Identity is run name + canonical weekly fields including zone + horizon + Slack destination (a schedule revision), then nominal local occurrence label. Exclude execution time, list order and generated proposal ID. Reordering config is a no-op. A rename or semantic edit establishes a new revision at its activation time, with no historical catch-up. Old in-flight revisions must be resolved before replacement becomes runnable; do not silently abandon uncertain publication. Preserve terminal high-water marks when compacting; loss of state is new activation, not proof past work never happened.

### 4. Resume the exact prepared publication, never blindly regenerate

Proposed states: admitted/preparing → prepared → publishing → published; proven-unsent failures retain retry state; uncertain outcomes enter reconciliation-required. Persist plan and exact rendered payload before sending with an occurrence-bound key. Reuse that payload/key across retries. If delivery is confirmed, use its durable receipt to reconstruct the exact conversation and finish same-run supersession idempotently. Mark published only after correlation is durable. A crash after receipt but before conversation save must not create another parent or regenerate a plan.

PENDING/UNKNOWN or transport-ambiguous FAILED receipts require reconciliation, not automatic resend. Integrate the thrown-transport case noted above: normalize it to UNKNOWN or enforce the same barrier in calendar recovery. Known pre-send/proven rejection failures may retry. If the ledger/receipt cannot prove the provider outcome or thread identity, surface the occurrence/key for operator review and stop that run's publication. This provides durable deduplication with honest uncertainty, not exactly-once Slack delivery. A reconciliation procedure must bind any resolved receipt to exact channel/thread/plan before continuation; deleting the ledger is not recovery.

Scheduling never authorizes apply. Retain inbound actor/thread validation, exact-plan approval, stale proposal rejection, and same-run supersession; eight-day and thirty-day conversations remain distinct. Existing explicitly enabled calendar writeback, sync or lifecycle features may independently mutate remote state, so do not describe the entire daemon as read-only merely because planning is proposal-only.

### 5. Keep manual work and observability separate

Manual `plan` and thread `replan` retain current behavior and do not consume, complete or move a calendar occurrence. Duplicate manual triggers may retain existing one-pending coalescing; calendar duplicates must not turn into that extra run. Serialize manual and calendar work through the existing mutation lock. A manual proposal may supersede an older same-run parent as today, but cannot rewrite its scheduled ledger entry. Uncertain scheduled publication blocks fresh same-run publication until resolved so manual work cannot bypass the barrier.

Expose trigger type, zone, nextCalendarRunAt (instant plus local date/time/offset), last scheduled occurrence/outcome, retryAt/attempt, skipped count/range and reconciliation-required identity. Do not overload next-due with retry time. Slack status should distinguish due/admitted, running and waiting for feedback. A successful proposal is scheduling completion; waiting for approval does not pause the next weekly trigger.

## Owner Approval Gate — Not Implementation Authorization

The draft spec below adopts these recommendations to make review concrete. They are **proposed, not approved policy**. Resolve these material decisions and revise artifacts before applying; they are not deferred implementation details:

1. **Missed runs / first activation:** Approve newest-only catch-up without an age limit after initialization, but future-only on a new schedule? Alternative: skip all missed work or use a bounded grace window (owner must choose duration).
2. **Two simultaneous horizons:** Confirm both runs should publish separate parent proposals every Sunday and continue superseding their own previous proposal even if unapproved. Alternative: offset their times, combine their output, or pause while awaiting feedback (changes scope/contract).
3. **Horizon meaning:** Confirm P8D/P30D remain elapsed-hour ranges from actual start. If the goal is 8/30 local calendar dates or Sunday-anchored ranges, specify inclusive/exclusive end semantics before implementation.
4. **Publication uncertainty:** Approve fail-closed same-run blocking and operator receipt/channel reconciliation instead of automatic potentially duplicate resend. Identify who performs reconciliation and whether a dedicated recovery CLI is required; current Slack commands do not provide one.
5. **Deployment contract:** Confirm one active daemon and persistent deliveries state across restarts, including permission to enforce an exclusive daemon ownership lock. Active-active/failover on different hosts needs a shared transactional store/lease and a different design.

## Risks / Trade-offs

- Local durable state and Slack are not one transaction → preserve exact intent/receipt and expose ambiguity rather than promise exactly once.
- Existing conversation event reclaim assumes a prior process is dead → acquire an exclusive state-directory daemon lock before any recovery/provider work; reject a second owner, with OS lock release on process exit.
- Two runs due together queue behind long planning or sync work → persist due times and show actual start/lateness; do not promise both execute exactly at 05:00.
- A prepared plan can age during downtime → preserve exact sent/uncertain identity; existing stale-input guards remain mandatory at apply. Operator can reject and request a fresh plan after reconciliation; do not silently substitute payloads.
- State corruption/read-only disk or journal migration failure → fail closed before calendar publication, preserve files, emit actionable secret-free status. No fallback to stateless scheduling.
- JVM tzdb updates can change future resolution → retain past nominal labels and resolved instants; recompute future occurrences using installed rules and test independently of machine timezone.

## Migration Plan

After separate implementation authorization: run hermetic checks, then an isolated preview-mode daemon with all independent mutation features disabled and disposable messaging/state. Back up state while stopped. Leave interval configurations untouched; explicitly opt selected names into calendar config. Confirm both next due instants and durable ownership before enabling. Never enable production or issue live Slack/provider writes as part of this proposal.

Rollback by stopping the daemon and restoring interval configuration/binary compatible with pre-change state; preserve the calendar journal/delivery evidence. Resolve unknown/in-flight publication first. Downgrading must not delete files or silently re-admit an occurrence when calendar mode is re-enabled. Resume with the same semantic identity/watermark unless deliberately activating a new schedule revision.

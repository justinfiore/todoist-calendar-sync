package todoistcaldavsync.planner.sync

import todoistcaldavsync.planner.adapters.CalendarReadGateway
import todoistcaldavsync.planner.adapters.GoogleCalendarApiGateway
import todoistcaldavsync.planner.adapters.ProjectionCalendarGateway
import todoistcaldavsync.planner.config.PlannerConfig
import todoistcaldavsync.planner.domain.*
import todoistcaldavsync.planner.state.ApplicationStateStore
import todoistcaldavsync.planner.observability.RunDiagnostics
import todoistcaldavsync.planner.state.PlanStore

import java.time.Instant

/** Read-only planning baseline. A proposal never becomes evidence of a current placement. */
final class RoutedPlanningInputs {
    private final PlannerConfig config
    private final ApplicationStateStore store
    private final CalendarReadGateway calendar

    RoutedPlanningInputs(PlannerConfig config, ApplicationStateStore store, CalendarReadGateway calendar) {
        this.config = config
        this.store = store
        this.calendar = calendar
    }

    /** Re-read the approved source, not its proposed placements, before the first dependent write. */
    void requireSource(Plan plan, List<Task> inventory) {
        Map source = plan.metrics.routedSource as Map
        if (source?.schemaVersion != 2 || source.routingFingerprint != config.routing.fingerprint ||
            !(source.tasks instanceof List) || !(source.projections instanceof List) ||
            !(source.projectionState instanceof Map)) {
            throw new IllegalStateException('missing or changed routed source; request a fresh proposal')
        }
        Instant start = Instant.parse(source.rangeStart.toString()), end = Instant.parse(source.rangeEnd.toString())
        Set<String> ids = source.tasks*.id as Set
        if (ids.size() != source.tasks.size() || ids != (plan.tasks*.id as Set) || !end.isAfter(start)) {
            throw new IllegalStateException('routed source does not bind the planned tasks/range')
        }
        Map fresh = collectInputs(inventory, calendar.fetchEvents(start, end), start, end, plan.createdAt,
            [] as Set, ids, null, false).source as Map
        if (fresh != source) throw new IllegalStateException('routed source changed after proposal; request fresh review')
    }

    Map prepare(List<Task> inventory, List<CalendarEvent> events, Instant start, Instant end, Instant now,
                Set<String> frozenIds = [] as Set, Set<String> planningIds = null, Map capturedState = null) {
        collectInputs(inventory, events, start, end, now, frozenIds, planningIds, capturedState, true)
    }

    private Map collectInputs(List<Task> inventory, List<CalendarEvent> events, Instant start, Instant end, Instant now,
                              Set<String> frozenIds, Set<String> planningIds, Map capturedState, boolean proposal) {
        Map captured = capturedState == null ? store.capturePlanningState() : capturedState
        if (ApplicationStateStore.hasPendingPlanningOperations(captured)) {
            throw new IllegalStateException('pending routed operation blocks planning; reconcile first')
        }
        Map records = captured.projections as Map
        Map operations = captured.operations as Map
        Map mappings = captured.mappings.collectEntries { id, mapping -> [(id): AppliedMapping.fromMap(mapping as Map)] }
        Map<String, Task> tasks = inventory.collectEntries { [(it.id): it] }
        Map<String, CalendarEvent> owned = [:]
        List<CalendarEvent> blockers = []
        List<ScheduledBlock> current = []
        Set<String> coverage = [] as Set
        List<CalendarEvent> reads = new ArrayList<>(events)
        GoogleCalendarApiGateway google = proposal && calendar instanceof GoogleCalendarApiGateway ?
            (GoogleCalendarApiGateway) calendar : null
        RunDiagnostics.Scope verification = RunDiagnostics.current()
        verification?.resetProgress()
        if (google != null) {
            verification?.notePreparationPass()
            verification?.workload('horizon_seconds', java.time.Duration.between(start, end).seconds)
            verification?.workload('configured_calendar_count', google.configuredCalendarCount)
            verification?.workload('pre_plan_sync', 0)
            verification?.workload('owned_projections_verified', 0)
        }
        // A bounded list may omit an existing projection of a task that planning could move into the horizon.
        records.values().findAll { it.status == 'current' }.each { Map record ->
            CalendarEvent baseline = ProjectionMetadata.eventFromMap(record.event as Map)
            if (!reads.any { it.id == baseline.id && it.calendarName == baseline.calendarName }) {
                if (!(calendar instanceof ProjectionCalendarGateway)) throw new IllegalStateException('exact routed reads required')
                CalendarEvent live = inPhase('projection_exact_reads') {
                    CalendarEvent exact = (calendar as ProjectionCalendarGateway).readResource(baseline.calendarName, baseline.id)
                    if (exact == null) throw new IllegalStateException('missing current projection; reconcile cancellation before planning')
                    if (google != null && (exact.uid != baseline.uid || !isOwnedInput(exact))) {
                        throw new IllegalStateException('projection resource changed; reconciliation required')
                    }
                    exact
                }
                reads << live
            }
        }
        verification?.setTotal(reads.size())
        Set<String> identities = google == null ? null : reads.findAll { isOwnedInput(it) }*.uid as Set<String>
        Map<String, CalendarEvent> census = google == null ? null : inPhase('projection_identity_census') {
            google.censusProposalIdentities(identities)
        }
        int verifiedCount = 0
        Closure verifyRead = { CalendarEvent event ->
            if (!isOwnedInput(event)) {
                blockers << event
                return
            }
            ProjectionMetadata metadata = ProjectionMetadata.read(event)
            String key = ApplicationStateStore.projectionKey(event)
            if (owned.containsKey(key)) throw new IllegalStateException('duplicate routed resource in planning inputs')
            CalendarEvent verified = census != null ? census[event.uid] : calendar.findEventByUid(event.uid)
            ProjectionMetadata.requireUnchanged(event, verified)
            verification?.markChecked()
            verifiedCount++
            if (google != null) verification?.workload('owned_projections_verified', verifiedCount)
            if (metadata.value.historical) {
                if (metadata.isDateMarker() && event.transparent) return
                blockers << event
                return
            }
            if (metadata.value.routingFingerprint != config.routing.fingerprint ||
                (records[key] != null && (records[key].status != 'current' ||
                    ProjectionMetadata.read(ProjectionMetadata.eventFromMap(records[key].event as Map)).value != metadata.value))) {
                throw new IllegalStateException('routed membership/routing drift; reconcile before planning')
            }
            metadata.value.members.each { Map member ->
                Task task = tasks[member.taskId]
                if (!coverage.add(member.occurrenceKey.toString()) || task == null ||
                    task.occurrenceIdentity().occurrenceKey() != member.occurrenceKey ||
                    task.todoistDue?.snapshotMap() != member.due ||
                    task.nativeDuration?.toMinutes() != member.nativeMinutes ||
                    task.effectiveDuration.toMinutes() != member.effectiveMinutes ||
                    config.projectionDestination(task) != event.calendarName) {
                    throw new IllegalStateException('task/occurrence schedule drift; reconcile before planning')
                }
            }
            if (event.start.toString() != metadata.value.members[0].start ||
                event.end.toString() != metadata.value.members[-1].end || event.allDay != metadata.value.allDay) {
                throw new IllegalStateException('calendar schedule drift; reconcile before planning')
            }
            owned[key] = event
            if (metadata.isDateMarker()) {
                if (!event.transparent) throw new IllegalStateException('date marker became busy; reconcile before planning')
                return
            }
            if (event.allDay) throw new IllegalStateException('legacy date-only projection requires reviewed representation upgrade')
            boolean replaceable = !event.allDay && metadata.value.members.every {
                config.planningEligible(tasks[it.taskId]) && (planningIds == null || planningIds.contains(it.taskId))
            }
            if (replaceable) {
                current << block(event.uid, metadata.value.members as List, tasks, event.title,
                    metadata.value.members.any { frozenIds.contains(it.taskId) } ||
                        inFreezeWindow(event.start, now), handMoved(event, operations, mappings))
            } else if (!event.allDay && metadata.value.members.any {
                config.planningEligible(tasks[it.taskId]) && (planningIds == null || planningIds.contains(it.taskId))
            }) {
                // Do not partially reschedule a projection that still contains a protected/excluded member.
                current << block(event.uid, metadata.value.members as List, tasks, event.title, true)
            } else {
                // Retained timed work still occupies time even on an informational destination.
                blockers << event.withClassification(EventRole.HARD_BLOCKER, 'retained_projection', 'Retained current task placement')
            }
        }
        inPhase('projection_verification') { reads.each(verifyRead) }
        List<Task> candidates = inventory.findAll {
            config.planningEligible(it) && (planningIds == null || planningIds.contains(it.id))
        }
        inventory.findAll { Task task ->
            task.todoistDue != null && !task.allDayDue && config.projectionDestination(task) != null &&
                !coverage.contains(task.occurrenceIdentity().occurrenceKey()) && !candidates.contains(task)
        }.each { Task task ->
            Instant until = task.dueTime.plus(task.effectiveDuration)
            blockers << CalendarEvent.builder().id('retained-' + task.id).title(task.content)
                .calendarName(config.projectionDestination(task)).start(task.dueTime).end(until)
                .role(EventRole.HARD_BLOCKER).build()
        }
        candidates.findAll { it.todoistDue != null && !coverage.contains(it.occurrenceIdentity().occurrenceKey()) }.each { Task task ->
            if (records.values().any { Map record -> record.status == 'cancelled' &&
                ProjectionMetadata.read(ProjectionMetadata.eventFromMap(record.event as Map)).value.members.any {
                    it.occurrenceKey == task.occurrenceIdentity().occurrenceKey()
                } }) throw new IllegalStateException('cancelled task placement requires review before planning')
            if (!task.allDayDue) {
                Map member = [taskId: task.id, start: task.dueTime.toString(), end: task.dueTime.plus(task.effectiveDuration).toString()]
                current << block('current-' + task.id, [member], tasks, task.content, frozenIds.contains(task.id) ||
                    inFreezeWindow(task.dueTime, now))
            }
        }
        List<ScheduledBlock> retained = current.findAll { ScheduledBlock block ->
            block.frozen || (block.manualOverride && config.stability.keepManualMoves)
        }
        Set<String> retainedIds = retained.collectMany { it.taskIds } as Set
        retained.each { ScheduledBlock block ->
            blockers << CalendarEvent.builder().id(block.id).title(block.title).calendarName('retained task placement')
                .start(block.start).end(block.end).role(EventRole.HARD_BLOCKER).build()
        }
        Plan previous = Plan.builder().id('reconciled-current').createdAt(now).tasks(candidates)
            .scheduledBlocks(current.findAll { !it.taskIds.any { retainedIds.contains(it) } }).build()
        List<Task> bound = inventory.findAll { candidates.contains(it) || retainedIds.contains(it.id) }
        [tasks: candidates.findAll { !retainedIds.contains(it.id) }, allTasks: bound,
            events: blockers, retained: retained, previous: previous,
            source: [schemaVersion: 2, routingFingerprint: config.routing.fingerprint,
                deadlinePolicy: todoistcaldavsync.planner.scheduling.DeadlinePolicy.from(config).identity(),
                durationPolicy: [defaultMinutes: config.durationResolver.defaultDurationMinutes,
                    labels: config.durationResolver.durationLabels, resolution: 'native-configured-legacy-v1'],
                rangeStart: start.toString(), rangeEnd: end.toString(),
                tasks: bound.toSorted { it.id }.collect { PlanStore.taskToMap(it) },
                calendarInputs: reads.collect { ProjectionMetadata.eventMap(it) }.toSorted {
                    [it.calendarName, it.id, it.uid, it.start].join('\u0000')
                },
                projections: owned.keySet().toSorted().collect { ProjectionMetadata.eventMap(owned[it]) },
                projectionState: records]]
    }

    private boolean isOwnedInput(CalendarEvent event) {
        config.routing.destinations.contains(event.calendarName) &&
            (ManagedEventIds.isPlannerUid(event.uid) || ManagedEventIds.hasOwnershipMarker(event.description) ||
                (event.description ?: '').contains(ProjectionMetadata.PREFIX))
    }

    private static <T> T inPhase(String phase, Closure<T> action) {
        RunDiagnostics.Scope scope = RunDiagnostics.current()
        if (scope == null) return action.call()
        T value = null
        scope.phase(phase) { value = action.call() }
        value
    }

    private boolean inFreezeWindow(Instant start, Instant now) {
        !config.stability.freezeWithin.isZero() && !start.isBefore(now) &&
            !start.isAfter(now.plus(config.stability.freezeWithin))
    }

    private static boolean handMoved(CalendarEvent event, Map operations, Map mappings) {
        // Reverse reconciliation advances the projection baseline, not the planner-written time.
        // Compare the same resource lifetime, never a proposal or a different occurrence's UID.
        List<Map> applied = operations.values().findAll {
            it.intent.type in ['routed-plan', 'schedule-forward']
        }.collectMany { op ->
            op.outcomes.values().findAll { it.state == 'verified' && it.evidence?.event instanceof Map }
                .collect { it.evidence.event as Map }
        }.findAll { it.uid == event.uid && it.id == event.id && it.calendarName == event.calendarName }
        Map latest = applied.max { ProjectionMetadata.read(ProjectionMetadata.eventFromMap(it)).value.revision as long }
        if (latest != null) return event.start.toString() != latest.start || event.end.toString() != latest.end
        AppliedMapping prior = mappings.values().find { it.calendarApplied() && it.eventUid == event.uid }
        if (prior == null) return false
        Instant start = prior.metadata.blockStart ? Instant.parse(prior.metadata.blockStart.toString()) : prior.slotStart
        Instant end = prior.metadata.blockEnd ? Instant.parse(prior.metadata.blockEnd.toString()) : prior.slotEnd
        event.start != start || event.end != end
    }

    private static ScheduledBlock block(String id, List<Map> members, Map<String, Task> tasks, String title,
                                        boolean frozen, boolean manualOverride = false) {
        Task first = tasks[members[0].taskId]
        ScheduledBlock.builder().id(id).title(title).taskIds(members*.taskId)
            .start(Instant.parse(members[0].start.toString())).end(Instant.parse(members[-1].end.toString()))
            .memberIntervals(members.collect { new MemberInterval(it.taskId.toString(), Instant.parse(it.start.toString()), Instant.parse(it.end.toString())) })
            .projectId(first.projectId).projectName(first.projectName).focusBlock(members.size() > 1)
            .manualOverride(manualOverride).frozen(frozen).reason('Reconciled current schedule')
            .metadata([source: 'routed_sync']).build()
    }
}

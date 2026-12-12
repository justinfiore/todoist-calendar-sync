package todoistcaldavsync.planner.recurrence

import spock.lang.Specification
import spock.lang.Unroll
import todoistcaldavsync.planner.adapters.TodoistCommandResult
import todoistcaldavsync.planner.adapters.TodoistCommandState
import todoistcaldavsync.planner.adapters.TodoistLifecycleGateway
import todoistcaldavsync.planner.adapters.TodoistRestGateway
import todoistcaldavsync.planner.adapters.TodoistSyncPage
import todoistcaldavsync.planner.config.PlannerConfig
import todoistcaldavsync.planner.domain.Task

import java.nio.file.Files
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId

class RecurrenceLifecycleSpec extends Specification {
    def resolver = new Task.DurationResolver(30, [:])

    @spock.lang.TempDir java.nio.file.Path adoptionDirectory

    @Unroll
    def "enabled reconciliation adopts external #edit without changing native fields"() {
        given:
        def config = PlannerConfig.fromMap(planner: [mode: 'approval_required', timezone: 'America/New_York',
            availability: [working_windows: [weekday: ['09:00-12:00']]],
            tasks: [recurrence: [enabled: true, rollout_cutoff: '2026-10-03T00:00:00Z']]])
        Map originalDue = [date: '2026-10-05T14:00:00Z', string: 'every month on the 5th', is_recurring: true,
            lang: 'en', timezone: null]
        def previous = marker(0, 1, LifecycleSupport.fingerprint(task(originalDue, 0).todoistDue), originalDue.date)
        String description = new LifecycleMarkerCodec().merge('Keep my note ✓', previous)
        Map preference = [schemaVersion: 1, taskId: 't1', completedCount: 0,
            preferredDate: '2026-10-04', timezone: config.timezone.id, plannerDue: originalDue.date]
        description = DuePreferenceCodec.merge(description, preference)
        Map raw = rawTask(new LinkedHashMap(originalDue), 0, ['smartplanner-seen', 't1'], description)
        raw.duration = [amount: 45, unit: 'minute']
        if (edit in ['rule', 'both']) raw.due = originalDue + [date: '2026-10-10', string: 'every month on the 10th']
        if (edit in ['deadline', 'both']) raw.deadline = [date: '2026-10-12']
        Map nativeBefore = raw.findAll { key, value -> key != 'description' }
        int writes = 0
        TodoistLifecycleGateway gateway = [fetchTask: { String ignored -> new LinkedHashMap(raw) },
            updateLifecycleFields: { mutation ->
                assert mutation.deadlineDate == null && mutation.labels == null
                writes++
                raw.description = mutation.description
                new TodoistCommandResult(TodoistCommandState.COMMITTED, mutation.commandId)
            }] as TodoistLifecycleGateway
        def store = new todoistcaldavsync.planner.state.ApplicationStateStore(adoptionDirectory)
        def manager = new RecurrenceLifecycleManager(config, new LifecycleMarkerWriter(gateway, config),
            { ignored -> }, new NativeEditAdoption(config, store, gateway))

        when:
        def result = manager.process(Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))
        def again = manager.process(Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))

        then:
        result.action == 'native_edit_adopted'
        again.action == 'current'
        writes == 1
        raw.findAll { key, value -> key != 'description' } == nativeBefore
        DuePreferenceCodec.read(raw.description) == (edit == 'deadline' ? preference : null)
        new LifecycleMarkerCodec().read(DuePreferenceCodec.remove(raw.description)).humanPrefix == 'Keep my note ✓'
        new LifecycleMarkerCodec().read(raw.description).marker.recurrenceFingerprint ==
            LifecycleSupport.fingerprint(Task.fromTodoistMap(raw, resolver, 'manual', config.timezone).todoistDue)
        new LifecycleMarkerCodec().read(raw.description).marker.deadlineDate.toString() == raw.deadline.date
        store.loadSyncOperations().values().every { it.status == 'verified' }

        where:
        edit << ['rule', 'deadline', 'both']
    }

    def "native edit adoption and recovery cannot acquire authority from preview or disabled lifecycle"() {
        given:
        def config = PlannerConfig.fromMap(planner: [mode: mode, timezone: 'America/New_York',
            availability: [working_windows: [weekday: ['09:00-12:00']]],
            tasks: [recurrence: [enabled: enabled, rollout_cutoff: '2026-10-03T00:00:00Z']]])
        TodoistLifecycleGateway gateway = [fetchTask: { ignored -> throw new AssertionError('no provider access authorized') },
            updateLifecycleFields: { ignored -> throw new AssertionError('no provider write authorized') }] as TodoistLifecycleGateway
        def store = new todoistcaldavsync.planner.state.ApplicationStateStore(adoptionDirectory)
        def adoption = new NativeEditAdoption(config, store, gateway)

        expect:
        adoption.adopt(task([date: '2026-10-10', string: 'every month on the 10th', is_recurring: true,
            lang: 'en', timezone: null], 0)) == null
        store.loadSyncOperations().isEmpty()

        when:
        adoption.resume('pending-operation')

        then:
        thrown(IllegalStateException)

        where:
        mode                | enabled
        'preview'           | true
        'approval_required' | false
    }

    def "interrupted adoption reads its exact suffix outcome without replaying or accepting a successor"() {
        given:
        def config = PlannerConfig.fromMap(planner: [mode: 'approval_required', timezone: 'America/New_York',
            availability: [working_windows: [weekday: ['09:00-12:00']]],
            tasks: [recurrence: [enabled: true, rollout_cutoff: '2026-10-03T00:00:00Z']]])
        Map due = [date: '2026-10-05', string: 'every month on the 5th', is_recurring: true, lang: 'en', timezone: null]
        String description = new LifecycleMarkerCodec().merge('Human text',
            marker(0, 1, LifecycleSupport.fingerprint(task(due, 0).todoistDue), due.date))
        Map raw = rawTask(due, 0, ['smartplanner-seen'], description, '2026-10-10')
        int writes = 0
        TodoistLifecycleGateway gateway = [fetchTask: { String ignored -> new LinkedHashMap(raw) },
            updateLifecycleFields: { mutation ->
                writes++
                raw.description = mutation.description
                throw new IllegalStateException('lost response after commit')
            }] as TodoistLifecycleGateway
        def store = new todoistcaldavsync.planner.state.ApplicationStateStore(adoptionDirectory)
        def adoption = new NativeEditAdoption(config, store, gateway)

        when:
        adoption.adopt(Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))

        then:
        thrown(IllegalStateException)
        store.loadSyncOperations().values().first().status != 'verified'

        when:
        String id = store.loadSyncOperations().keySet().first()
        def recovered = new NativeEditAdoption(config,
            new todoistcaldavsync.planner.state.ApplicationStateStore(adoptionDirectory), gateway).resume(id)

        then:
        writes == 1
        recovered.deadlineDate.toString() == '2026-10-10'
        store.loadSyncOperations()[id].status == 'verified'

        when:
        raw.completed_count = 1
        raw.due = due + [date: '2026-11-05']
        adoption.resume(id)

        then:
        thrown(IllegalStateException)
        writes == 1
        raw.due.date == '2026-11-05'
    }

    def "external legacy Due refresh retains onboarding gate and does not create a Deadline"() {
        given:
        def config = PlannerConfig.fromMap(planner: [mode: 'approval_required', timezone: 'America/New_York',
            availability: [working_windows: [weekday: ['09:00-12:00']]],
            tasks: [recurrence: [enabled: true, rollout_cutoff: '2026-10-03T00:00:00Z']]])
        Map due = [date: '2026-10-05', string: 'every month on the 5th', is_recurring: true, lang: 'en', timezone: null]
        def previous = new LifecycleMarker(taskId: 't1', completedCount: 0, deadlineMode: 'legacy',
            deadlineSource: 'legacy_pending', deadlineDate: null, pendingLegacySourceDate: '2026-10-05',
            lastVerifiedDue: due.date, recurrenceFingerprint: LifecycleSupport.fingerprint(task(due, 0).todoistDue),
            lastPlannerDue: null, markerGeneration: 1, lastCommandId: UUID.randomUUID().toString())
        Map raw = rawTask(due + [date: '2026-10-10', string: 'every month on the 10th'], 0, [],
            new LifecycleMarkerCodec().merge('Keep human text', previous), null)
        int writes = 0
        TodoistLifecycleGateway gateway = [fetchTask: { String ignored -> new LinkedHashMap(raw) },
            updateLifecycleFields: { mutation ->
                assert mutation.deadlineDate == null && mutation.labels == null
                writes++
                raw.description = mutation.description
                new TodoistCommandResult(TodoistCommandState.COMMITTED, mutation.commandId)
            }] as TodoistLifecycleGateway
        def store = new todoistcaldavsync.planner.state.ApplicationStateStore(adoptionDirectory)
        def manager = new RecurrenceLifecycleManager(config, new LifecycleMarkerWriter(gateway, config),
            { ignored -> }, new NativeEditAdoption(config, store, gateway))

        when:
        def result = manager.process(Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))

        then:
        result.action == 'legacy_native_edit_adopted'
        !result.frozen
        writes == 1
        raw.deadline == null
        raw.labels.empty
        new LifecycleMarkerCodec().read(raw.description).marker.deadlineMode == 'legacy'
        new LifecycleMarkerCodec().read(raw.description).marker.pendingLegacySourceDate.toString() == '2026-10-10'

        when:
        Map unsupported = raw + [completed_count: 1, due: raw.due + [string: 'every other month on the 10th']]
        def classification = new LifecycleClassifier().classify(
            Task.fromTodoistMap(unsupported + [labels: ['smartplanner-seen']], resolver, 'manual', config.timezone), 'smartplanner-seen')

        then:
        classification.reason == 'completion_and_rule_edit_require_review'
        !classification.writable
        writes == 1

        when: 'a duplicated task contains the original legacy marker'
        raw.id = 'copied-task'
        def copied = Task.fromTodoistMap(raw, resolver, 'manual', config.timezone)
        def refused = manager.process(copied)

        then:
        refused.frozen
        refused.action == 'series_identity_mismatch'
        writes == 1

        when: 'the adoption boundary independently checks task identity'
        new NativeEditAdoption(config, store, gateway).adopt(copied)

        then:
        thrown(IllegalStateException)
        writes == 1
    }

    def "rich Due projection is verbatim and occurrence identity is monotonic"() {
        when:
        Task task = task([date: '2026-10-03T09:00:00', string: 'every! 2 weekdays at 9am',
                          is_recurring: true, lang: 'en', timezone: 'America/New_York'], 7)

        then:
        task.todoistDue.string == 'every! 2 weekdays at 9am'
        task.todoistDue.timezone == 'America/New_York'
        task.todoistDue.instant.toString() == '2026-10-03T13:00:00Z'
        task.occurrenceIdentity().occurrenceKey() == 't1:7'
        new OccurrenceIdentity('t1', 7).advancementFrom(task.occurrenceIdentity()) == 0
        new OccurrenceIdentity('t1', 8).advancementFrom(task.occurrenceIdentity()) == 1
        new OccurrenceIdentity('t1', 9).advancementFrom(task.occurrenceIdentity()) == 2

        when:
        task.occurrenceIdentity().advancementFrom(new OccurrenceIdentity('t1', 8))

        then:
        thrown(IllegalStateException)
    }

    @Unroll
    def "recurring Due refuses incomplete tuple #missing"() {
        given:
        Map due = [date: '2026-10-03', string: 'every day', is_recurring: true,
                   lang: 'en', timezone: 'America/New_York']
        due.remove(missing)

        when:
        task(due, 0)

        then:
        thrown(IllegalArgumentException)

        where:
        missing << ['date', 'string', 'lang', 'timezone']
    }

    def "recurring Due preserves Todoist floating timezone as an explicit null field"() {
        given:
        Map due = [date: '2026-10-03T09:00:00', string: 'every day @ 09:00',
            is_recurring: true, lang: 'en', timezone: null]

        when:
        Task task = task(due, 0)

        then:
        task.todoistDue.completeRecurrenceTuple()
        task.todoistDue.timezone == null
        task.todoistDue.timezonePresent
        task.todoistDue.syncTuple('2026-10-04T09:00:00').timezone == null
        task.todoistDue.instant.toString() == '2026-10-03T13:00:00Z'
    }

    def "provider-normalized date and timezone alias retain fingerprint while zone drift does not"() {
        given:
        TodoistDue original = task([date: '2026-10-03T09:00:00', string: 'every day @ 09:00',
            is_recurring: true, lang: 'en', timezone: null], 0).todoistDue
        TodoistDue normalized = task([date: '2026-10-04T10:30:00', string: 'every day @ 09:00',
            is_recurring: true, lang: 'en', time_zone: null], 1).todoistDue
        TodoistDue drifted = task([date: '2026-10-04T10:30:00', string: 'every day @ 09:00',
            is_recurring: true, lang: 'en', timezone: 'America/New_York'], 1).todoistDue

        expect:
        original.timezonePresent && normalized.timezonePresent
        LifecycleSupport.fingerprint(normalized) == LifecycleSupport.fingerprint(original)
        LifecycleSupport.fingerprint(drifted) != LifecycleSupport.fingerprint(original)
    }

    def "recurring due supports Todoist GMT offset timezone without changing its tuple"() {
        given:
        def due = task([date: '2026-10-04T02:00:00Z', string: 'every day',
            is_recurring: true, lang: 'en', timezone: 'GMT -5:00'], 0).todoistDue

        expect:
        due.localDate(ZoneId.of('America/New_York')).toString() == '2026-10-03'
        due.syncTuple().timezone == 'GMT -5:00'
    }

    def "marker codec preserves exact human prefix and canonical suffix without duplication"() {
        given:
        def codec = new LifecycleMarkerCodec()
        def initialMarker = marker(1, 3)
        String human = 'Human text with "quotes" and emoji ✓'

        when:
        String encoded = codec.merge(human, initialMarker)
        def read = codec.read(encoded)
        String replaced = codec.merge(encoded, marker(1, 4))

        then:
        encoded.startsWith(human + '\n\n---\n\n**SmartPlanner metadata — do not edit**\n\n```json\n{')
        encoded.endsWith('\n```')
        read.status == MarkerStatus.VALID
        read.humanPrefix == human
        read.marker.completedCount == 1
        codec.read(codec.merge('', initialMarker)).status == MarkerStatus.VALID
        codec.read('\n\n' + codec.merge('', initialMarker)).status == MarkerStatus.VALID
        codec.read('human' + codec.merge('', initialMarker)).status == MarkerStatus.UNSAFE
        codec.read(codec.merge('', initialMarker) + codec.merge('', initialMarker)).status == MarkerStatus.UNSAFE
        codec.read(encoded).marker.canonicalMap().keySet().toList() == [
            'schema_version', 'owner', 'task_id', 'completed_count', 'deadline_mode',
            'deadline_source', 'deadline_date', 'pending_legacy_source_date',
            'last_verified_due', 'recurrence_fingerprint', 'last_planner_due',
            'marker_generation', 'last_command_id']
        replaced.count(LifecycleMarkerCodec.WARNING) == 1
        codec.read(encoded.replace('\n```', '\n```\ntrailing')).status == MarkerStatus.UNSAFE
        codec.read(encoded + encoded).status == MarkerStatus.UNSAFE
    }

    def "classification distinguishes initialized advancement edits and sentinel drift"() {
        given:
        def codec = new LifecycleMarkerCodec()
        def classifier = new LifecycleClassifier()
        def due = [date: '2026-10-03T09:00:00', string: 'every day', is_recurring: true,
                   lang: 'en', timezone: 'America/New_York']
        Task base = task(due, 2)
        def marker = marker(2, 1, LifecycleSupport.fingerprint(base.todoistDue), due.date)

        expect:
        classifier.classify(task(due, count, labels, codec.merge('', marker), deadline), 'smartplanner-seen').state == expected

        where:
        count | labels                  | deadline     || expected
        2     | ['smartplanner-seen']   | '2026-10-03' || LifecycleState.INITIALIZED
        4     | ['smartplanner-seen']   | '2026-10-03' || LifecycleState.ADVANCED
        1     | ['smartplanner-seen']   | '2026-10-03' || LifecycleState.COUNT_REGRESSION
        2     | []                      | '2026-10-03' || LifecycleState.SENTINEL_MISSING
        2     | ['smartplanner-seen']   | '2026-10-04' || LifecycleState.USER_EDITED
    }

    def "classification fails closed for absent malformed and removed lifecycle authority"() {
        given:
        def classifier = new LifecycleClassifier()
        def codec = new LifecycleMarkerCodec()
        def due = [date: '2026-10-03T09:00:00', string: 'every day', is_recurring: true,
                   lang: 'en', timezone: 'America/New_York']
        Task base = task(due, 2)
        def valid = marker(2, 1, LifecycleSupport.fingerprint(base.todoistDue), due.date)

        expect:
        classifier.classify(task(due, 2, [], ''), 'smartplanner-seen').state == LifecycleState.UNMARKED
        classifier.classify(task(due, 2, ['smartplanner-seen'], ''), 'smartplanner-seen').state == LifecycleState.MARKER_MISSING
        classifier.classify(task(due, 2, ['smartplanner-seen'], codec.merge('', valid) + 'moved'),
            'smartplanner-seen').state == LifecycleState.UNSUPPORTED
        classifier.classify(Task.fromTodoistMap(rawTask([date: '2026-10-03'], 2,
            ['smartplanner-seen'], codec.merge('', valid)), resolver, 'manual', ZoneId.of('America/New_York')),
            'smartplanner-seen').state == LifecycleState.RECURRENCE_REMOVED
        classifier.classify(task(due, 4, ['smartplanner-seen'], codec.merge('', valid)),
            'smartplanner-seen').skippedOccurrences == 1
    }

    def "classification accepts a same-occurrence Due written from recorded planner provenance"() {
        given:
        def codec = new LifecycleMarkerCodec()
        def due = [date: '2026-10-03T14:00:00Z', string: 'every day', is_recurring: true,
                   lang: 'en', timezone: 'America/New_York']
        Task live = task(due, 2)
        def provenance = new LifecycleMarker(taskId: 't1', completedCount: 2,
            deadlineMode: 'managed', deadlineSource: 'initial_user_due',
            deadlineDate: LocalDate.parse('2026-10-03'), pendingLegacySourceDate: null,
            lastVerifiedDue: '2026-10-03T09:00:00',
            recurrenceFingerprint: LifecycleSupport.fingerprint(live.todoistDue),
            lastPlannerDue: due.date, markerGeneration: 2,
            lastCommandId: '11111111-1111-1111-1111-111111111111')
        Task withMarker = task(due, 2, ['smartplanner-seen'], codec.merge('', provenance))

        expect:
        new LifecycleClassifier().classify(withMarker, 'smartplanner-seen').state == LifecycleState.INITIALIZED
    }

    def "marker writer rebases a winning human prefix with one stable command identity"() {
        given:
        def codec = new LifecycleMarkerCodec()
        Map raw = rawTask([date: '2026-10-03T09:00:00', string: 'every day', is_recurring: true,
            lang: 'en', timezone: 'America/New_York'], 2, ['smartplanner-seen'], 'Original')
        Task expected = Task.fromTodoistMap(raw, resolver, 'manual', ZoneId.of('America/New_York'))
        LifecycleMarker intended = marker(2, 1,
            LifecycleSupport.fingerprint(expected.todoistDue), expected.todoistDue.date)
        List<String> commandIds = []
        int writes = 0
        TodoistLifecycleGateway gateway = [
            updateLifecycleFields: { mutation ->
                writes++
                commandIds << mutation.commandId
                def parsed = codec.read(mutation.description)
                raw.description = writes == 1 ? codec.merge('Human edit', parsed.marker) : mutation.description
                new TodoistCommandResult(TodoistCommandState.COMMITTED, mutation.commandId)
            },
            fetchTask: { String ignored -> new LinkedHashMap(raw) }
        ] as TodoistLifecycleGateway
        def config = PlannerConfig.fromMap(planner: [mode: 'preview', timezone: 'America/New_York',
            availability: [working_windows: [weekday: ['09:00-12:00']]]])

        when:
        Task verified = new LifecycleMarkerWriter(gateway, config).write(expected, intended)

        then:
        writes == 2
        commandIds.toSet() == [intended.lastCommandId] as Set
        codec.read(verified.description).humanPrefix == 'Human edit'
        codec.read(verified.description).marker.markerGeneration == 1
    }

    def "marker writer accepts an ambiguous response only after exact re-read verification"() {
        given:
        def codec = new LifecycleMarkerCodec()
        Map raw = rawTask([date: '2026-10-03', string: 'every day', is_recurring: true,
            lang: 'en', timezone: 'America/New_York'], 2, ['smartplanner-seen'], 'Human')
        Task expected = Task.fromTodoistMap(raw, resolver, 'manual', ZoneId.of('America/New_York'))
        LifecycleMarker intended = marker(2, 1, LifecycleSupport.fingerprint(expected.todoistDue), expected.todoistDue.date)
        TodoistLifecycleGateway gateway = [updateLifecycleFields: { mutation ->
            raw.description = mutation.description
            new TodoistCommandResult(TodoistCommandState.AMBIGUOUS, mutation.commandId)
        }, fetchTask: { String ignored -> new LinkedHashMap(raw) }] as TodoistLifecycleGateway
        def config = PlannerConfig.fromMap(planner: [availability: [working_windows: [weekday: ['09:00-12:00']]]])

        expect:
        codec.read(new LifecycleMarkerWriter(gateway, config).write(expected, intended).description).marker.lastCommandId ==
            intended.lastCommandId
    }

    def "marker writer preserves latest human text when bounded rebases exhaust"() {
        given:
        def codec = new LifecycleMarkerCodec()
        Map raw = rawTask([date: '2026-10-03', string: 'every day', is_recurring: true,
            lang: 'en', timezone: 'America/New_York'], 2, ['smartplanner-seen'], 'Human 0')
        Task expected = Task.fromTodoistMap(raw, resolver, 'manual', ZoneId.of('America/New_York'))
        LifecycleMarker intended = marker(2, 1, LifecycleSupport.fingerprint(expected.todoistDue), expected.todoistDue.date)
        int attempts = 0
        TodoistLifecycleGateway gateway = [updateLifecycleFields: { mutation ->
            attempts++
            raw.description = codec.merge("Human ${attempts}", codec.read(mutation.description).marker)
            new TodoistCommandResult(TodoistCommandState.COMMITTED, mutation.commandId)
        }, fetchTask: { String ignored -> new LinkedHashMap(raw) }] as TodoistLifecycleGateway
        def config = PlannerConfig.fromMap(planner: [availability: [working_windows: [weekday: ['09:00-12:00']]]])

        when:
        new LifecycleMarkerWriter(gateway, config).write(expected, intended)

        then:
        thrown(LifecycleConflictException)
        attempts == LifecycleMarkerWriter.MAX_ATTEMPTS
        codec.read(raw.description).humanPrefix == 'Human 3'
    }

    @Unroll
    def "marker writer fails closed when #drift drifts during write"() {
        given:
        Map raw = rawTask([date: '2026-10-03', string: 'every day', is_recurring: true,
            lang: 'en', timezone: 'America/New_York'], 2, ['smartplanner-seen'], 'Human')
        Task expected = Task.fromTodoistMap(raw, resolver, 'manual', ZoneId.of('America/New_York'))
        LifecycleMarker intended = marker(2, 1, LifecycleSupport.fingerprint(expected.todoistDue), expected.todoistDue.date)
        TodoistLifecycleGateway gateway = [updateLifecycleFields: { mutation ->
            raw.description = mutation.description
            mutateDuringWrite.call(raw)
            new TodoistCommandResult(TodoistCommandState.COMMITTED, mutation.commandId)
        }, fetchTask: { String ignored -> new LinkedHashMap(raw) }] as TodoistLifecycleGateway
        def config = PlannerConfig.fromMap(planner: [availability: [working_windows: [weekday: ['09:00-12:00']]]])

        when:
        new LifecycleMarkerWriter(gateway, config).write(expected, intended)

        then:
        thrown(LifecycleConflictException)

        where:
        drift        | mutateDuringWrite
        'Due'        | { Map state -> state.due.date = '2026-10-04' }
        'Deadline'   | { Map state -> state.deadline = [date: '2026-10-04'] }
        'labels'     | { Map state -> state.labels = ['smartplanner-seen', 'human-label'] }
        'count'      | { Map state -> state.completed_count = 3 }
        'generation' | { Map state -> state.description = state.description.replace('"marker_generation":1', '"marker_generation":99') }
    }

    def "legacy candidate preserves original source and removes onboarding request last"() {
        given:
        Map raw = rawTask([date: '2026-10-03T09:00:00', string: 'every day', is_recurring: true,
            lang: 'en', timezone: 'America/New_York'], 0, [], '', null)
        List<String> logs = []
        TodoistLifecycleGateway gateway = [
            updateLifecycleFields: { mutation ->
                if (mutation.deadlineDate != null) raw.deadline = [date: mutation.deadlineDate]
                if (mutation.labels != null) raw.labels = new ArrayList(mutation.labels)
                if (mutation.description != null) raw.description = mutation.description
                new TodoistCommandResult(TodoistCommandState.COMMITTED, mutation.commandId)
            },
            fetchTask: { String ignored -> new LinkedHashMap(raw) }
        ] as TodoistLifecycleGateway
        def config = PlannerConfig.fromMap(planner: [mode: 'approval_required', timezone: 'America/New_York',
            availability: [working_windows: [weekday: ['09:00-12:00']]],
            tasks: [recurrence: [enabled: true, rollout_cutoff: '2026-10-03T00:00:00Z']]])
        def store = new todoistcaldavsync.planner.state.ApplicationStateStore(adoptionDirectory)
        def manager = new RecurrenceLifecycleManager(config,
            new LifecycleMarkerWriter(gateway, config), { String message -> logs << message },
            new NativeEditAdoption(config, store, gateway))

        when: 'the legacy task is discovered and later moved by SmartPlanner'
        manager.process(Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))
        Map baseline = todoistcaldavsync.planner.state.PlanStore.taskToMap(Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))
        raw.due = new LinkedHashMap(raw.due as Map)
        raw.due.date = '2026-10-08T14:00:00Z'
        store.beginSyncOperation('planner-move', [type: 'routed-plan', taskIds: ['t1'],
            tasks: [t1: baseline],
            resources: ['task:t1:due': [action: 'due']]])
        store.checkpointSyncResource('planner-move', 'task:t1:due', 'verified',
            [task: todoistcaldavsync.planner.state.PlanStore.taskToMap(Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))])
        store.commitSyncProjections('planner-move')
        manager.process(Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))
        assert new LifecycleMarkerCodec().read(raw.description).marker.pendingLegacySourceDate.toString() == '2026-10-03'
        if (returnToPlannerValue) {
            raw.due.date = '2026-10-09T14:00:00Z'
            manager.process(Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))
            raw.due.date = '2026-10-08T14:00:00Z'
            manager.process(Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))
        }
        if (existingDeadline != null) raw.deadline = [date: existingDeadline]
        raw.labels = ['smartplanner-onboard']
        def result = manager.process(Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))

        then:
        result.action == 'onboarded'
        raw.deadline.date == (existingDeadline ?: (returnToPlannerValue ? '2026-10-08' : '2026-10-03'))
        raw.labels == ['smartplanner-seen']
        new LifecycleMarkerCodec().read(raw.description).marker.pendingLegacySourceDate == null
        logs.size() == 1
        logs[0].contains('name=Recurring task id=t1 url=https://app.todoist.com/app/task/t1')
        !logs[0].contains(raw.description)

        where:
        returnToPlannerValue | existingDeadline
        false                | null
        true                 | null
        false                | '2026-10-15'
    }

    def "first observation with onboarding request commits marker then removes request label"() {
        given:
        Map raw = rawTask([date: '2026-10-03T09:00:00', string: 'every day', is_recurring: true,
            lang: 'en', timezone: null], 0, ['smartplanner-onboard'], '', null)
        List<List<String>> labelWrites = []
        TodoistLifecycleGateway gateway = [
            updateLifecycleFields: { mutation ->
                if (mutation.deadlineDate != null) raw.deadline = [date: mutation.deadlineDate]
                if (mutation.labels != null) {
                    raw.labels = new ArrayList(mutation.labels)
                    labelWrites << new ArrayList(mutation.labels)
                }
                if (mutation.description != null) raw.description = mutation.description.stripLeading()
                new TodoistCommandResult(TodoistCommandState.COMMITTED, mutation.commandId)
            },
            fetchTask: { String ignored -> new LinkedHashMap(raw) }
        ] as TodoistLifecycleGateway
        def config = PlannerConfig.fromMap(planner: [mode: 'preview', timezone: 'America/New_York',
            availability: [working_windows: [weekday: ['09:00-12:00']]],
            tasks: [recurrence: [enabled: true, rollout_cutoff: '2026-10-03T00:00:00Z']]])

        when:
        def result = new RecurrenceLifecycleManager(config,
            new LifecycleMarkerWriter(gateway, config)).process(
            Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))

        then:
        result.action == 'initialized'
        labelWrites == [
            ['smartplanner-onboard', 'smartplanner-seen'],
            ['smartplanner-seen']
        ]
        raw.deadline.date == '2026-10-03'
        def marker = new LifecycleMarkerCodec().read(raw.description).marker
        marker.markerGeneration == 2
        marker.deadlineMode == 'managed'
        marker.deadlineSource == 'legacy_user_due'
    }

    def "Todoist Sync added_at drives automatic post-cutoff initialization"() {
        given:
        Map raw = rawTask([date: '2026-10-03T09:00:00', string: 'every day', is_recurring: true,
            lang: 'en', timezone: null], 0, [], '', null)
        raw.added_at = raw.remove('created_at')
        TodoistLifecycleGateway gateway = [
            updateLifecycleFields: { mutation ->
                if (mutation.deadlineDate != null) raw.deadline = [date: mutation.deadlineDate]
                if (mutation.labels != null) raw.labels = new ArrayList(mutation.labels)
                if (mutation.description != null) raw.description = mutation.description
                new TodoistCommandResult(TodoistCommandState.COMMITTED, mutation.commandId)
            },
            fetchTask: { String ignored -> new LinkedHashMap(raw) }
        ] as TodoistLifecycleGateway
        def config = PlannerConfig.fromMap(planner: [mode: 'preview', timezone: 'America/New_York',
            availability: [working_windows: [weekday: ['09:00-12:00']]],
            tasks: [recurrence: [enabled: true, rollout_cutoff: '2026-10-02T00:00:00Z']]])

        when:
        def result = new RecurrenceLifecycleManager(config,
            new LifecycleMarkerWriter(gateway, config)).process(
            Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))

        then:
        result.action == 'initialized'
        raw.deadline.date == '2026-10-03'
        raw.labels == ['smartplanner-seen']
        new LifecycleMarkerCodec().read(raw.description).marker.deadlineSource == 'initial_user_due'
    }

    def "restart after staged first-observation onboarding removes request label idempotently"() {
        given:
        Map raw = rawTask([date: '2026-10-03T09:00:00', string: 'every day', is_recurring: true,
            lang: 'en', timezone: null], 0, ['smartplanner-onboard'], '', null)
        int writes = 0
        boolean interrupt = true
        TodoistLifecycleGateway gateway = [
            updateLifecycleFields: { mutation ->
                writes++
                if (interrupt && writes == 2) throw new IllegalStateException('simulated process crash')
                if (mutation.deadlineDate != null) raw.deadline = [date: mutation.deadlineDate]
                if (mutation.labels != null) raw.labels = new ArrayList(mutation.labels)
                if (mutation.description != null) raw.description = mutation.description
                new TodoistCommandResult(TodoistCommandState.COMMITTED, mutation.commandId)
            },
            fetchTask: { String ignored -> new LinkedHashMap(raw) }
        ] as TodoistLifecycleGateway
        def config = PlannerConfig.fromMap(planner: [mode: 'preview', timezone: 'America/New_York',
            availability: [working_windows: [weekday: ['09:00-12:00']]],
            tasks: [recurrence: [enabled: true, rollout_cutoff: '2026-10-03T00:00:00Z']]])
        def manager = new RecurrenceLifecycleManager(config, new LifecycleMarkerWriter(gateway, config))

        when:
        manager.process(Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))

        then:
        thrown(IllegalStateException)
        raw.labels.toSet() == ['smartplanner-onboard', 'smartplanner-seen'] as Set
        new LifecycleMarkerCodec().read(raw.description).marker.markerGeneration == 1

        when:
        interrupt = false
        def replay = manager.process(Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))

        then:
        replay.action == 'onboarding_finalized'
        raw.labels == ['smartplanner-seen']
        new LifecycleMarkerCodec().read(raw.description).marker.markerGeneration == 2
    }

    def "partial onboarding keeps the request label after verified Deadline marker and sentinel staging"() {
        given:
        def codec = new LifecycleMarkerCodec()
        def config = PlannerConfig.fromMap(planner: [mode: 'preview', timezone: 'America/New_York',
            availability: [working_windows: [weekday: ['09:00-12:00']]],
            tasks: [recurrence: [enabled: true, rollout_cutoff: '2026-10-03T00:00:00Z']]])
        Map due = [date: '2026-10-08T14:00:00Z', string: 'every day', is_recurring: true,
            lang: 'en', timezone: 'America/New_York']
        Task live = task(due, 0, ['smartplanner-onboard'], '', null)
        def pending = new LifecycleMarker(taskId: 't1', completedCount: 0,
            deadlineMode: 'legacy', deadlineSource: 'legacy_pending', deadlineDate: null,
            pendingLegacySourceDate: LocalDate.parse('2026-10-03'), lastVerifiedDue: due.date,
            recurrenceFingerprint: LifecycleSupport.fingerprint(live.todoistDue), lastPlannerDue: due.date,
            markerGeneration: 1, lastCommandId: '11111111-1111-1111-1111-111111111111')
        Map raw = rawTask(due, 0, ['smartplanner-onboard'], codec.merge('', pending), null)
        int writes = 0
        TodoistLifecycleGateway gateway = [updateLifecycleFields: { mutation ->
            writes++
            if (writes == 2) return new TodoistCommandResult(TodoistCommandState.REJECTED, mutation.commandId)
            raw.deadline = [date: mutation.deadlineDate]
            raw.labels = new ArrayList(mutation.labels)
            raw.description = mutation.description
            new TodoistCommandResult(TodoistCommandState.COMMITTED, mutation.commandId)
        }, fetchTask: { String ignored -> new LinkedHashMap(raw) }] as TodoistLifecycleGateway

        when:
        new RecurrenceLifecycleManager(config, new LifecycleMarkerWriter(gateway, config)).process(
            Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))

        then:
        thrown(LifecycleConflictException)
        writes == 2
        raw.deadline.date == '2026-10-03'
        raw.labels.toSet() == ['smartplanner-onboard', 'smartplanner-seen'] as Set
        codec.read(raw.description).marker.deadlineMode == 'managed'
    }

    def "existing Deadline is preserved and a same-count user Due edit freezes lifecycle writes"() {
        given:
        def config = PlannerConfig.fromMap(planner: [mode: 'preview', timezone: 'America/New_York',
            availability: [working_windows: [weekday: ['09:00-12:00']]],
            tasks: [recurrence: [enabled: true, rollout_cutoff: '2026-01-01T00:00:00Z']]])
        Map raw = rawTask([date: '2026-10-08', string: 'every week', is_recurring: true,
            lang: 'en', timezone: 'America/New_York'], 0, [], '', '2026-10-10')
        int writes = 0
        TodoistLifecycleGateway gateway = [updateLifecycleFields: { mutation ->
            writes++
            raw.deadline = [date: mutation.deadlineDate]
            raw.labels = new ArrayList(mutation.labels)
            raw.description = mutation.description
            new TodoistCommandResult(TodoistCommandState.COMMITTED, mutation.commandId)
        }, fetchTask: { String ignored -> new LinkedHashMap(raw) }] as TodoistLifecycleGateway
        def manager = new RecurrenceLifecycleManager(config, new LifecycleMarkerWriter(gateway, config))

        when:
        def initialized = manager.process(Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))
        raw.due = [date: '2026-10-09', string: 'every week', is_recurring: true,
            lang: 'en', timezone: 'America/New_York']
        def edited = manager.process(Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))

        then:
        initialized.action == 'initialized'
        edited.frozen
        writes == 1
        raw.deadline.date == '2026-10-10'
        new LifecycleMarkerCodec().read(raw.description).marker.deadlineSource == 'existing_deadline'
    }

    @Unroll
    def "managed recurrence advances Deadline for two native #kind cycles without interpreting expression"() {
        given:
        def config = PlannerConfig.fromMap(planner: [mode: 'preview', timezone: 'America/New_York',
            availability: [working_windows: [weekday: ['09:00-12:00']]],
            tasks: [recurrence: [enabled: true, rollout_cutoff: '2026-01-01T00:00:00Z']]])
        def codec = new LifecycleMarkerCodec()
        Map raw = rawTask([date: firstDate, string: expression, is_recurring: true,
            lang: 'en', timezone: 'America/New_York'], 2, ['smartplanner-seen'], '', firstDeadline)
        Task seed = Task.fromTodoistMap(raw, resolver, 'manual', config.timezone)
        raw.description = codec.merge('', new LifecycleMarker(taskId: 't1', completedCount: 2,
            deadlineMode: 'managed', deadlineSource: 'initial_user_due',
            deadlineDate: LocalDate.parse(firstDeadline), pendingLegacySourceDate: null,
            lastVerifiedDue: firstDate, recurrenceFingerprint: LifecycleSupport.fingerprint(seed.todoistDue),
            lastPlannerDue: null, markerGeneration: 1,
            lastCommandId: '11111111-1111-1111-1111-111111111111'))
        TodoistLifecycleGateway gateway = [
            updateLifecycleFields: { mutation ->
                if (mutation.deadlineDate != null) raw.deadline = [date: mutation.deadlineDate]
                if (mutation.labels != null) raw.labels = new ArrayList(mutation.labels)
                if (mutation.description != null) raw.description = mutation.description
                new TodoistCommandResult(TodoistCommandState.COMMITTED, mutation.commandId)
            }, fetchTask: { String ignored -> new LinkedHashMap(raw) }
        ] as TodoistLifecycleGateway
        List<String> logs = []
        def manager = new RecurrenceLifecycleManager(config,
            new LifecycleMarkerWriter(gateway, config), { String message -> logs << message })

        when:
        [secondDate, thirdDate].eachWithIndex { String advancedDate, int index ->
            raw.completed_count = 3 + index
            raw.due = [date: advancedDate, string: expression, is_recurring: true,
                lang: 'en', timezone: 'America/New_York']
            manager.process(Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))
        }

        then:
        raw.deadline.date == thirdDeadline
        codec.read(raw.description).marker.completedCount == 4
        codec.read(raw.description).marker.recurrenceFingerprint == LifecycleSupport.fingerprint(
            Task.fromTodoistMap(raw, resolver, 'manual', config.timezone).todoistDue)

        where:
        kind              | expression                    | firstDate                   | firstDeadline | secondDate                  | thirdDate                   | thirdDeadline
        'daily'           | 'every day'                   | '2026-10-03'                | '2026-10-03'  | '2026-10-04'                | '2026-10-05'                | '2026-10-05'
        'weekly'          | 'every monday'                | '2026-10-05'                | '2026-10-05'  | '2026-10-12'                | '2026-10-19'                | '2026-10-19'
        'monthly'         | 'every 1st'                   | '2026-10-01'                | '2026-10-01'  | '2026-11-01'                | '2026-12-01'                | '2026-12-01'
        'monthly-edited-deadline' | 'every 5th'             | '2027-01-05'                | '2027-01-10'  | '2027-02-05'                | '2027-03-05'                | '2027-03-05'
        'monthly-native-rule-on-10th' | 'every 10th'         | '2027-01-10'                | '2027-01-12'  | '2027-02-10'                | '2027-03-10'                | '2027-03-10'
        'yearly'          | 'every Oct 3'                 | '2026-10-03'                | '2026-10-03'  | '2027-10-03'                | '2028-10-03'                | '2028-10-03'
        'strict-relative' | 'every! 2 weekdays'           | '2026-10-05'                | '2026-10-05'  | '2026-10-07'                | '2026-10-09'                | '2026-10-09'
        'explicit-time'   | 'every day at 9am'            | '2026-10-03T09:00:00-04:00' | '2026-10-03'  | '2026-10-04T09:00:00-04:00' | '2026-10-05T09:00:00-04:00' | '2026-10-05'
    }

    def "count jump reports missing occurrences and advances only the active item"() {
        given:
        def codec = new LifecycleMarkerCodec()
        def config = PlannerConfig.fromMap(planner: [mode: 'preview', timezone: 'America/New_York',
            availability: [working_windows: [weekday: ['09:00-12:00']]],
            tasks: [recurrence: [enabled: true, rollout_cutoff: '2026-01-01T00:00:00Z']]])
        Map due = [date: '2026-10-08', string: 'every day', is_recurring: true,
            lang: 'en', timezone: 'America/New_York']
        Task live = task(due, 5, ['smartplanner-seen'], '', '2026-10-03')
        def previous = new LifecycleMarker(taskId: 't1', completedCount: 2,
            deadlineMode: 'managed', deadlineSource: 'initial_user_due',
            deadlineDate: LocalDate.parse('2026-10-03'), pendingLegacySourceDate: null,
            lastVerifiedDue: '2026-10-03', recurrenceFingerprint: LifecycleSupport.fingerprint(live.todoistDue),
            lastPlannerDue: null, markerGeneration: 1,
            lastCommandId: '11111111-1111-1111-1111-111111111111')
        Map raw = rawTask(due, 5, ['smartplanner-seen'], codec.merge('', previous), '2026-10-03')
        TodoistLifecycleGateway gateway = [updateLifecycleFields: { mutation ->
            if (mutation.deadlineDate != null) raw.deadline = [date: mutation.deadlineDate]
            raw.description = mutation.description
            new TodoistCommandResult(TodoistCommandState.COMMITTED, mutation.commandId)
        }, fetchTask: { String ignored -> new LinkedHashMap(raw) }] as TodoistLifecycleGateway
        List<String> logs = []

        when:
        def result = new RecurrenceLifecycleManager(config, new LifecycleMarkerWriter(gateway, config),
            { String message -> logs << message }).process(
                Task.fromTodoistMap(raw, resolver, 'manual', config.timezone))

        then:
        result.action == 'advanced'
        result.skippedOccurrences == 2
        raw.deadline.date == '2026-10-08'
        codec.read(raw.description).marker.completedCount == 5
        logs == ['recurrence count jump id=t1 skipped=2 active=5 url=https://app.todoist.com/app/task/t1']
    }

    def "dedicated items cursor checkpoints response and replays inbox before acknowledgement"() {
        given:
        def dir = Files.createTempDirectory('items-sync')
        def store = new ItemsSyncStateStore(dir)

        expect:
        store.load().syncToken == '*'

        when:
        store.checkpoint(new TodoistSyncPage('token-2', true, '2026-10-02T12:00:00Z',
            [[id: 'a', completed_count: 1], [id: 'b', is_deleted: true]]))
        def restarted = new ItemsSyncStateStore(dir)

        then:
        restarted.load().syncToken == 'token-2'
        restarted.load().pendingItems*.id == ['a', 'b']

        when:
        restarted.acknowledge('a')

        then:
        restarted.load().pendingItems*.id == ['b']
    }

    def "enqueue preserves cursor and a poll fetches unrelated deltas after draining"() {
        given:
        def dir = Files.createTempDirectory('items-enqueue')
        def store = new ItemsSyncStateStore(dir)
        store.checkpoint(new TodoistSyncPage('old', false, null, []))
        new ItemsSyncStateStore(dir).enqueue([id: 'written'])
        List<String> tokens = []
        List<String> processed = []
        TodoistLifecycleGateway gateway = [syncItems: { String token ->
            tokens << token
            new TodoistSyncPage('new', false, null, [[id: 'unrelated']])
        }] as TodoistLifecycleGateway
        def poller = new TodoistItemsPoller(gateway, store, { Map item -> processed << item.id })

        when:
        poller.poll()
        poller.poll()

        then:
        tokens == ['old']
        processed == ['written', 'unrelated']
        store.load().syncToken == 'new'
    }

    def "checkpoint retains concurrent enqueues and acknowledgement removes only one occurrence"() {
        given:
        def dir = Files.createTempDirectory('items-merge')
        def first = new ItemsSyncStateStore(dir)
        def second = new ItemsSyncStateStore(dir)

        when:
        first.enqueue([id: 'a', version: 1])
        second.checkpoint(new TodoistSyncPage('next', false, null, [[id: 'b']]))
        second.enqueue([id: 'a', version: 2])
        first.acknowledge('a')

        then:
        first.load().syncToken == 'next'
        first.load().pendingItems == [[id: 'b'], [id: 'a', version: 2]]
    }

    def "independent store instances serialize concurrent enqueues"() {
        given:
        def dir = Files.createTempDirectory('items-concurrent')
        def pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        def start = new java.util.concurrent.CountDownLatch(1)

        when:
        def futures = (0..<40).collect { int n ->
            pool.submit({ -> start.await(); new ItemsSyncStateStore(dir).enqueue([id: "${n}".toString()]) } as Runnable)
        }
        start.countDown()
        futures*.get()

        then:
        new ItemsSyncStateStore(dir).load().pendingItems*.id.toSet() == (0..<40).collect { it.toString() }.toSet()

        cleanup:
        pool.shutdownNow()
    }

    def 'items poller guards nonempty batches before processing and retains rejected evidence'() {
        given:
        def dir = Files.createTempDirectory('items-batch-guard')
        def store = new ItemsSyncStateStore(dir)
        store.checkpoint(new TodoistSyncPage('next', false, null, [[id: 'a']]))
        List<String> processed = []
        boolean permitted = false
        TodoistLifecycleGateway gateway = [syncItems: { String token ->
            new TodoistSyncPage('empty', false, null, [])
        }] as TodoistLifecycleGateway
        def poller = new TodoistItemsPoller(gateway, store, { Map item ->
            assert permitted
            processed << item.id
        })

        when:
        poller.poll { throw new IllegalStateException('schedule conflict') }

        then:
        thrown(IllegalStateException)
        processed.empty
        store.load().pendingItems*.id == ['a']

        when:
        def replay = poller.poll { permitted = true }
        def empty = poller.poll { throw new AssertionError('empty poll must not reconcile schedules') }

        then:
        replay.processed == 1
        processed == ['a']
        empty.status == 'empty'
        store.load().pendingItems.empty

        cleanup:
        dir.toFile().deleteDir()
    }

    def "items poller replays a staged delta after processor failure without refetching"() {
        given:
        def dir = Files.createTempDirectory('items-poller-replay')
        def store = new ItemsSyncStateStore(dir)
        store.checkpoint(new TodoistSyncPage('token-2', false, null, [[id: 'a', completed_count: 1]]))
        int syncCalls = 0
        int processCalls = 0
        boolean fail = true
        TodoistLifecycleGateway gateway = [syncItems: { String ignored ->
            syncCalls++
            new TodoistSyncPage('token-3', false, null, [])
        }] as TodoistLifecycleGateway
        def poller = new TodoistItemsPoller(gateway, store, { Map item ->
            processCalls++
            if (fail) throw new IllegalStateException('simulated crash')
        })

        when:
        poller.poll()

        then:
        thrown(IllegalStateException)
        store.load().pendingItems*.id == ['a']
        syncCalls == 0

        when: 'a newly constructed process reopens the durable inbox'
        fail = false
        def restartedStore = new ItemsSyncStateStore(dir)
        def restartedPoller = new TodoistItemsPoller(gateway, restartedStore, { Map item ->
            processCalls++
            assert item.id == 'a'
        })
        def replay = restartedPoller.poll()

        then:
        replay.status == 'processed'
        processCalls == 2
        syncCalls == 0
        restartedStore.load().syncToken == 'token-2'
        restartedStore.load().pendingItems.isEmpty()
    }

    def "items poller immediately follows a full snapshot token and checkpoints its delta"() {
        given:
        def dir = Files.createTempDirectory('items-poller-bootstrap')
        def store = new ItemsSyncStateStore(dir)
        List<String> tokens = []
        List<String> processed = []
        TodoistLifecycleGateway gateway = [syncItems: { String token ->
            tokens << token
            token == '*' ? new TodoistSyncPage('token-full', true, '2026-10-02T12:00:00Z', [[id: 'a']]) :
                new TodoistSyncPage('token-incremental', false, null, [[id: 'b']])
        }] as TodoistLifecycleGateway

        when:
        def result = new TodoistItemsPoller(gateway, store,
            { Map item -> processed << item.id.toString() }).poll()

        then:
        tokens == ['*', 'token-full']
        processed == ['a', 'b']
        result.status == 'bootstrap_and_incremental'
        result.processed == 2
        store.load().syncToken == 'token-incremental'
        store.load().pendingItems.isEmpty()
    }

    def "items poller propagates provider authentication failure without resetting cursor"() {
        given:
        def dir = Files.createTempDirectory('items-poller-auth')
        def store = new ItemsSyncStateStore(dir)
        store.checkpoint(new TodoistSyncPage('token-2', false, null, []))
        TodoistLifecycleGateway gateway = [syncItems: { String ignored ->
            throw new TodoistRestGateway.TodoistGatewayException(
                'HTTP_STATUS', 'Todoist Sync failed with HTTP 401', null, 401)
        }] as TodoistLifecycleGateway

        when:
        new TodoistItemsPoller(gateway, store, { Map ignored -> }).poll()

        then:
        def error = thrown(TodoistRestGateway.TodoistGatewayException)
        error.statusCode == 401
        store.load().syncToken == 'token-2'
    }

    def "items poller resets an unusable incremental cursor for provider bootstrap"() {
        given:
        def dir = Files.createTempDirectory('items-poller-reset')
        def store = new ItemsSyncStateStore(dir)
        store.checkpoint(new TodoistSyncPage('expired-token', false, null, []))
        TodoistLifecycleGateway gateway = [syncItems: { String token ->
            assert token == 'expired-token'
            throw new TodoistRestGateway.TodoistGatewayException(
                'HTTP_STATUS', 'Todoist Sync failed with HTTP 400', null, 400)
        }] as TodoistLifecycleGateway

        when:
        def result = new TodoistItemsPoller(gateway, store, { Map ignored -> }).poll()

        then:
        result.status == 'cursor_reset'
        result.bootstrapRequired
        store.load().syncToken == '*'
        store.load().pendingItems.empty
    }

    private Task task(Map due, long count, List labels = ['smartplanner-seen'],
                      String description = '', String deadline = '2026-10-03') {
        Task.fromTodoistMap(rawTask(due, count, labels, description, deadline),
            resolver, 'manual', ZoneId.of('America/New_York'))
    }

    private static Map rawTask(Map due, long count, List labels = ['smartplanner-seen'],
                               String description = '', String deadline = '2026-10-03') {
        [id: 't1', content: 'Recurring task', labels: labels, priority: 1,
            due: due, deadline: deadline == null ? null : [date: deadline], description: description,
            created_at: '2026-10-02T12:00:00Z', updated_at: '2026-10-02T13:00:00Z',
            completed_count: count]
    }

    private LifecycleMarker marker(long count, long generation, String fingerprint = 'sha256:test',
                                   String due = '2026-10-03T09:00:00') {
        new LifecycleMarker(taskId: 't1', completedCount: count, deadlineMode: 'managed',
            deadlineSource: 'initial_user_due', deadlineDate: LocalDate.parse('2026-10-03'),
            pendingLegacySourceDate: null, lastVerifiedDue: due,
            recurrenceFingerprint: fingerprint, lastPlannerDue: due,
            markerGeneration: generation, lastCommandId: '11111111-1111-1111-1111-111111111111')
    }
}

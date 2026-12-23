package todoistcaldavsync.planner.config

import todoistcaldavsync.planner.domain.EventRole
import todoistcaldavsync.planner.domain.Task
import todoistcaldavsync.planner.ai.AiRedactor

import groovy.yaml.YamlSlurper

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.net.URI
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Collections
import java.util.Locale
import java.util.regex.Pattern

/**
 * Validated immutable planner configuration.
 */
final class PlannerConfig {
    final String mode
    final ZoneId timezone
    final String outputCalendar
    final TaskRoutingConfig routing
    final List<WorkingWindow> workingWindows
    final List<CalendarDefault> calendarDefaults
    final List<EventRule> eventRules
    final EventRole unknownCalendarFallback
    final boolean includeAllDayEvents
    final String manualLabel
    final List<String> schedulingEligibleLabels
    final int defaultDurationMinutes
    final Map<String, Integer> durationLabels
    final Task.DurationResolver durationResolver
    final StabilityConfig stability
    final BatchingConfig batching
    final List<TaskContext> taskContexts
    final WeatherConfig weather
    final MessagingConfig messaging
    final AiConfig ai
    final RecurrenceConfig recurrence
    final DeadlinePolicyConfig deadlinePolicy
    final boolean calendarWritebackEnabled

    private static final Set<String> VALID_MODES = ['preview', 'approval_required', 'apply_safe_changes', 'fully_automated'] as Set

    private PlannerConfig(Builder b) {
        this.mode = b.mode
        this.timezone = b.timezone
        this.outputCalendar = b.outputCalendar
        this.routing = b.routing
        this.workingWindows = Collections.unmodifiableList(new ArrayList<>(b.workingWindows))
        this.calendarDefaults = Collections.unmodifiableList(new ArrayList<>(b.calendarDefaults))
        this.eventRules = Collections.unmodifiableList(new ArrayList<>(b.eventRules))
        this.unknownCalendarFallback = b.unknownCalendarFallback
        this.includeAllDayEvents = b.includeAllDayEvents
        this.manualLabel = b.manualLabel
        this.schedulingEligibleLabels = Collections.unmodifiableList(new ArrayList<>(b.schedulingEligibleLabels))
        this.defaultDurationMinutes = b.defaultDurationMinutes
        this.durationLabels = Collections.unmodifiableMap(new LinkedHashMap<>(b.durationLabels))
        this.durationResolver = new Task.DurationResolver(b.defaultDurationMinutes, b.durationLabels)
        this.stability = b.stability ?: StabilityConfig.defaults()
        this.batching = b.batching ?: BatchingConfig.defaults()
        this.taskContexts = Collections.unmodifiableList(new ArrayList<>(b.taskContexts ?: []))
        this.weather = b.weather ?: WeatherConfig.disabled()
        this.messaging = b.messaging ?: MessagingConfig.disabled()
        this.ai = b.ai ?: AiConfig.disabled()
        this.recurrence = b.recurrence ?: RecurrenceConfig.disabled()
        this.deadlinePolicy = b.deadlinePolicy ?: DeadlinePolicyConfig.defaults(b.messaging)
        this.calendarWritebackEnabled = b.calendarWritebackEnabled
    }

    static Builder builder() {
        new Builder()
    }

    String projectionDestination(Task task) {
        routing != null ? routing.destination(task) : outputCalendar
    }

    boolean planningEligible(Task task, boolean retainManagedManualLifecycle = false) {
        (!task.manual || task.allDayDue || retainManagedManualLifecycle && task.lifecycleMarker != null) &&
            (routing == null || projectionDestination(task) != null) &&
            (!schedulingEligibleLabels || task.labels.any { String label ->
                schedulingEligibleLabels.any { it.equalsIgnoreCase(label) }
            })
    }

    static PlannerConfig load(File file) {
        if (file == null || !file.exists()) {
            throw new IllegalArgumentException("Planner config file not found: ${file}")
        }
        def slurped = new YamlSlurper().parse(file)
        return fromMap(slurped instanceof Map ? slurped : [:])
    }

    static PlannerConfig fromMap(Map root) {
        if (root == null) {
            throw new IllegalArgumentException('Planner config root must not be null')
        }
        def planner = root.planner instanceof Map ? root.planner : root
        if (!(planner instanceof Map)) {
            throw new IllegalArgumentException('Planner config must contain a planner section or be the planner map')
        }
        return validateAndBuild(planner as Map)
    }

    private static PlannerConfig validateAndBuild(Map p) {
        def errors = []

        def mode = (p.mode ?: 'preview').toString()
        if (!(mode in VALID_MODES)) {
            errors << "planner.mode must be one of ${VALID_MODES}, got: ${mode}"
        }

        ZoneId timezone
        try {
            timezone = ZoneId.of((p.timezone ?: 'UTC').toString())
        } catch (Exception e) {
            errors << "planner.timezone is invalid: ${p.timezone}"
            timezone = ZoneId.of('UTC')
        }

        def outputCalendar = p.output_calendar?.toString() ?: p.outputCalendar?.toString()
        TaskRoutingConfig routing = TaskRoutingConfig.fromMap(p.routing)
        if (routing != null && outputCalendar) {
            errors << 'planner.routing and planner.output_calendar are mutually exclusive'
        }

        def availability = p.availability instanceof Map ? p.availability as Map : [:]
        def workingWindows = parseWorkingWindows(availability.working_windows ?: availability.workingWindows, errors)
        def calendarDefaults = parseCalendarDefaults(availability.calendars, errors)
        def eventRules = parseEventRules(availability.event_rules ?: availability.eventRules, errors)

        def allDayRaw = availability.containsKey('include_all_day_events') ? availability.include_all_day_events :
            availability.containsKey('includeAllDayEvents') ? availability.includeAllDayEvents : true
        boolean includeAllDayEvents = true
        if (!(allDayRaw instanceof Boolean)) {
            errors << 'planner.availability.include_all_day_events must be true or false'
        } else {
            includeAllDayEvents = allDayRaw
        }

        def fallbackRaw = availability.unknown_calendar_fallback ?: availability.unknownCalendarFallback ?: 'informational'
        EventRole unknownFallback = null
        try {
            unknownFallback = EventRole.fromConfig(fallbackRaw.toString())
        } catch (IllegalArgumentException e) {
            errors << e.message
            unknownFallback = EventRole.INFORMATIONAL
        }

        def tasks = p.tasks instanceof Map ? p.tasks as Map : [:]
        def manualLabel = (tasks.manual_label ?: tasks.manualLabel ?: 'manual').toString()
        if (!manualLabel) {
            errors << 'planner.tasks.manual_label must not be empty'
        }

        def eligible = tasks.scheduling_eligible_labels ?: tasks.schedulingEligibleLabels ?: []
        List<String> eligibleLabels = []
        if (eligible instanceof Collection) {
            eligibleLabels = eligible.collect { it.toString() }
        } else if (eligible != null) {
            errors << 'planner.tasks.scheduling_eligible_labels must be a list'
        }

        int defaultDurationMinutes = 30
        def ddm = tasks.default_duration_minutes ?: tasks.defaultDurationMinutes
        if (ddm != null) {
            try {
                defaultDurationMinutes = ddm as int
                if (defaultDurationMinutes <= 0) {
                    errors << 'planner.tasks.default_duration_minutes must be positive'
                }
            } catch (Exception e) {
                errors << "planner.tasks.default_duration_minutes is invalid: ${ddm}"
            }
        }

        Map<String, Integer> durationLabels = [:]
        def dl = tasks.duration_labels ?: tasks.durationLabels
        if (dl instanceof Map) {
            dl.each { k, v ->
                try {
                    def mins = v as int
                    if (mins <= 0) {
                        errors << "planner.tasks.duration_labels.${k} must be positive"
                    } else {
                        durationLabels[k.toString()] = mins
                    }
                } catch (Exception e) {
                    errors << "planner.tasks.duration_labels.${k} is invalid: ${v}"
                }
            }
        } else if (dl != null) {
            errors << 'planner.tasks.duration_labels must be a map'
        }

        if (workingWindows.isEmpty()) {
            errors << 'planner.availability.working_windows must define at least one window'
        }

        StabilityConfig stability = parseStability(p.stability instanceof Map ? p.stability as Map : [:], errors)
        BatchingConfig batching = parseBatching(p.batching instanceof Map ? p.batching as Map : [:], errors)
        List<TaskContext> taskContexts = parseTaskContexts(tasks.contexts, errors)
        WeatherConfig weather = parseWeather(p.weather instanceof Map ? p.weather as Map : null, timezone, errors)
        MessagingConfig messaging = parseMessaging(
            p.messaging instanceof Map ? p.messaging as Map : null, timezone, errors)
        AiConfig ai = parseAi(p.ai instanceof Map ? p.ai as Map : null, errors)
        RecurrenceConfig recurrence = parseRecurrence(tasks, errors)
        DeadlinePolicyConfig deadlinePolicy = parseDeadlinePolicy(tasks, messaging, errors)
        boolean calendarWritebackEnabled = parseCalendarWriteback(p, errors)

        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("Invalid planner configuration:\n - " + errors.join("\n - "))
        }

        return new Builder()
            .mode(mode)
            .timezone(timezone)
            .outputCalendar(outputCalendar)
            .routing(routing)
            .workingWindows(workingWindows)
            .calendarDefaults(calendarDefaults)
            .eventRules(eventRules)
            .unknownCalendarFallback(unknownFallback)
            .includeAllDayEvents(includeAllDayEvents)
            .manualLabel(manualLabel)
            .schedulingEligibleLabels(eligibleLabels)
            .defaultDurationMinutes(defaultDurationMinutes)
            .durationLabels(durationLabels)
            .stability(stability)
            .batching(batching)
            .taskContexts(taskContexts)
            .weather(weather)
            .messaging(messaging)
            .ai(ai)
            .recurrence(recurrence)
            .deadlinePolicy(deadlinePolicy)
            .calendarWritebackEnabled(calendarWritebackEnabled)
            .build()
    }

    private static boolean parseCalendarWriteback(Map planner, List errors) {
        if (!planner.containsKey('calendarWriteback')) return false
        def section = planner.calendarWriteback
        if (!(section instanceof Map)) {
            errors << 'planner.calendarWriteback.enabled must be a boolean'
            return false
        }
        if (!section.containsKey('enabled')) return false
        if (!(section.enabled instanceof Boolean)) {
            errors << 'planner.calendarWriteback.enabled must be a boolean'
            return false
        }
        section.enabled == true
    }

    private static RecurrenceConfig parseRecurrence(Map tasks, List errors) {
        Map raw = tasks.recurrence instanceof Map ? tasks.recurrence as Map : [:]
        if (tasks.recurrence instanceof Map) {
            if (mapHasKey(raw, 'hard_label', 'hardLabel')) {
                errors << 'planner.tasks.recurrence.hard_label is no longer a deadline policy. ' +
                    'Move it to planner.tasks.hard_label (blank means no label match).'
            }
            if (mapHasKey(raw, 'hard_deadline_soon_days', 'hardDeadlineSoonDays')) {
                errors << 'planner.tasks.recurrence.hard_deadline_soon_days is no longer a deadline policy. ' +
                    'Move it to planner.tasks.hard_deadline_soon_days (default 7).'
            }
        }
        boolean enabled = raw.recurrence_enabled == true || raw.enabled == true && tasks.recurrence instanceof Map
        String seen = (raw.seen_label ?: raw.seenLabel ?: 'smartplanner-seen').toString()
        String onboard = (raw.onboard_label ?: raw.onboardLabel ?: 'smartplanner-onboard').toString()
        if (!seen || !onboard) errors << 'planner recurrence labels must not be empty'
        if (seen.toLowerCase(Locale.ROOT) == onboard.toLowerCase(Locale.ROOT)) {
            errors << 'planner recurrence seen and onboard labels must be distinct'
        }
        Instant cutoff = null
        def cutoffRaw = raw.rollout_cutoff ?: raw.rolloutCutoff
        if (cutoffRaw != null) {
            try { cutoff = Instant.parse(cutoffRaw.toString()) }
            catch (Exception ignored) { errors << 'planner.tasks.recurrence.rollout_cutoff must be an ISO-8601 instant' }
        }
        if (enabled && cutoff == null) errors << 'planner.tasks.recurrence.rollout_cutoff is required when recurrence lifecycle is enabled'
        new RecurrenceConfig(enabled, seen, onboard, cutoff)
    }

    /**
     * Explicit deadline policy. Recurrence enablement is not an input.
     * Old nested policy keys are rejected above so two authorities cannot coexist.
     */
    private static DeadlinePolicyConfig parseDeadlinePolicy(Map tasks, MessagingConfig messaging, List errors) {
        String mode = 'hard'
        if (mapHasKey(tasks, 'default_deadline_mode', 'defaultDeadlineMode')) {
            mode = (tasks.default_deadline_mode != null ? tasks.default_deadline_mode : tasks.defaultDeadlineMode).toString().trim().toLowerCase(Locale.ROOT)
            if (!(mode in ['hard', 'soft'])) {
                errors << "planner.tasks.default_deadline_mode must be hard or soft, got: ${mode}"
                mode = 'hard'
            }
        }
        String hardLabel = optionalLabel(tasks, 'hard_label', 'hardLabel', 'planner.tasks.hard_label', errors)
        String softLabel = optionalLabel(tasks, 'soft_label', 'softLabel', 'planner.tasks.soft_label', errors)
        if (hardLabel && softLabel && hardLabel.equalsIgnoreCase(softLabel)) {
            errors << 'planner.tasks.hard_label and planner.tasks.soft_label must be distinct'
        }
        int hardUrgency = positiveDays(tasks, 'hard_deadline_soon_days', 'hardDeadlineSoonDays',
            'planner.tasks.hard_deadline_soon_days', 7, errors)
        int softUrgency = positiveDays(tasks, 'soft_deadline_soon_days', 'softDeadlineSoonDays',
            'planner.tasks.soft_deadline_soon_days', 7, errors)
        int hardWarning = messaging?.hardDeadlineWarningDays ?: 7
        int softWarning = messaging?.softDeadlineWarningDays ?: 7
        new DeadlinePolicyConfig(mode, hardLabel, softLabel, hardUrgency, softUrgency, hardWarning, softWarning)
    }

    private static String optionalLabel(Map raw, String snake, String camel, String path, List errors) {
        if (!mapHasKey(raw, snake, camel)) return null
        def value = raw.containsKey(snake) ? raw[snake] : raw[camel]
        if (value == null) return null
        String text = value.toString()
        if (text.trim().isEmpty()) return null
        if (text != text.trim()) {
            errors << "${path} must not have surrounding whitespace"
        }
        return text.trim()
    }

    private static int positiveDays(Map raw, String snake, String camel, String path, int fallback, List errors) {
        if (!mapHasKey(raw, snake, camel)) return fallback
        def value = raw.containsKey(snake) ? raw[snake] : raw[camel]
        if (value == null) return fallback
        if (!(value instanceof Number) || value instanceof Double || value instanceof Float || value.toString().contains('.')) {
            try {
                if (value instanceof String && (value.toString() ==~ /-?\d+/)) {
                    int parsed = Integer.parseInt(value.toString())
                    if (parsed <= 0) errors << "${path} must be positive"
                    return parsed > 0 ? parsed : fallback
                }
            } catch (Exception ignored) { }
            errors << "${path} must be a positive integer"
            return fallback
        }
        int parsed = (value as Number).intValue()
        if (parsed <= 0) {
            errors << "${path} must be positive"
            return fallback
        }
        return parsed
    }

    private static boolean mapHasKey(Map raw, String... names) {
        if (raw == null) return false
        Set<String> wanted = names.collect { it?.toLowerCase(Locale.ROOT) }.findAll { it } as Set
        raw.keySet().any { k -> wanted.contains(k?.toString()?.toLowerCase(Locale.ROOT)) }
    }

    /**
     * Invariant checks shared by YAML load path and {@link Builder#build()}.
     */
    static List<String> collectInvariantErrors(Builder b) {
        List<String> errors = []
        if (!(b.mode in VALID_MODES)) {
            errors << "planner.mode must be one of ${VALID_MODES}, got: ${b.mode}"
        }
        if (b.timezone == null) {
            errors << 'planner.timezone is required'
        }
        if (!b.manualLabel) {
            errors << 'planner.tasks.manual_label must not be empty'
        }
        if (b.defaultDurationMinutes <= 0) {
            errors << 'planner.tasks.default_duration_minutes must be positive'
        }
        if (b.durationLabels) {
            b.durationLabels.each { k, v ->
                if (v == null || (v as int) <= 0) {
                    errors << "planner.tasks.duration_labels.${k} must be positive"
                }
            }
        }
        if (!b.workingWindows) {
            errors << 'planner.availability.working_windows must define at least one window'
        } else {
            b.workingWindows.eachWithIndex { WorkingWindow ww, int idx ->
                if (ww == null) {
                    errors << "workingWindows[${idx}] must not be null"
                } else if (ww.start == null || ww.end == null || !ww.end.isAfter(ww.start)) {
                    errors << "workingWindows[${idx}] end must be after start on the same local day (overnight unsupported)"
                }
            }
        }
        if (b.unknownCalendarFallback == null) {
            errors << 'planner.availability.unknown_calendar_fallback is required'
        }
        if (b.stability == null) {
            errors << 'planner.stability is required'
        } else {
            if (b.stability.freezeWithin == null || b.stability.freezeWithin.isNegative()) {
                errors << 'planner.stability.freeze_within must be a non-negative duration'
            }
            if (b.stability.minimumBufferBetweenBlocksMinutes < 0) {
                errors << 'planner.stability.minimum_buffer_between_blocks_minutes must be non-negative'
            }
            if (b.stability.churnPenalty < 0) {
                errors << 'planner.stability.churn_penalty must be non-negative'
            }
        }
        if (b.batching == null) {
            errors << 'planner.batching is required'
        } else {
            if (b.batching.projectBatchBonus < 0) {
                errors << 'planner.batching.project_batch_bonus must be non-negative'
            }
            if (b.batching.maxFocusBlockMinutes <= 0) {
                errors << 'planner.batching.max_focus_block_minutes must be positive'
            }
            if (b.batching.minimumFocusBlockMinutes <= 0) {
                errors << 'planner.batching.minimum_focus_block_minutes must be positive'
            }
            if (b.batching.minimumFocusBlockMinutes > b.batching.maxFocusBlockMinutes) {
                errors << 'planner.batching.minimum_focus_block_minutes must be <= max_focus_block_minutes'
            }
            if (b.batching.contextSwitchPenalty < 0) {
                errors << 'planner.batching.context_switch_penalty must be non-negative'
            }
        }
        if (b.recurrence == null) {
            errors << 'planner recurrence configuration is required'
        } else if (b.recurrence.enabled && b.recurrence.rolloutCutoff == null) {
            errors << 'planner.tasks.recurrence.rollout_cutoff is required when recurrence lifecycle is enabled'
        }
        if (b.eventRules) {
            b.eventRules.eachWithIndex { EventRule rule, int idx ->
                if (rule == null) {
                    errors << "eventRules[${idx}] must not be null"
                    return
                }
                if (!rule.name) {
                    errors << "eventRules[${idx}].name is required"
                }
                if (rule.role == null) {
                    errors << "eventRules[${idx}].role is required"
                }
                if (rule.calendarRegex == null && rule.titleRegex == null && rule.textRegex == null) {
                    errors << "eventRules[${idx}] ('${rule.name}') must specify at least one of calendar_regex, title_regex, or text_regex"
                }
                if (rule.bufferBeforeMinutes < 0 || rule.bufferAfterMinutes < 0) {
                    errors << "eventRules[${idx}] buffers must be non-negative"
                }
                if ((rule.bufferBeforeMinutes > 0 || rule.bufferAfterMinutes > 0) &&
                    rule.role != EventRole.HARD_BLOCKER && rule.role != EventRole.SOFT_BLOCKER) {
                    errors << "eventRules[${idx}] ('${rule.name}'): buffers are only allowed for hard_blocker and soft_blocker roles (got ${rule.role?.configValue})"
                }
            }
        }
        if (b.weather == null) {
            errors << 'planner.weather is required'
        } else {
            errors.addAll(collectWeatherErrors(b.weather))
        }
        if (b.messaging == null) {
            errors << 'planner.messaging is required'
        } else {
            errors.addAll(collectMessagingErrors(b.messaging))
        }
        if (b.ai == null) {
            errors << 'planner.ai is required'
        } else {
            errors.addAll(collectAiErrors(b.ai))
        }
        return errors
    }

    static final Set<String> AI_SUGGESTION_TYPES = [
        'task_suggestions', 'event_classification_suggestions',
        'temporary_planning_overrides', 'conversational_feedback_interpretation',
        'deadline_risk_mitigation'
    ] as Set

    private static AiConfig parseAi(Map raw, List errors) {
        if (raw == null) return AiConfig.disabled()
        validateAiShape(raw, errors)
        Map normalized = [:]
        raw.each { key, value -> normalized[normalizeConfigKey(key)] = value }
        boolean enabled = parseBoolDefault(normalized.enabled, false)
        String provider = (normalized.provider ?: (enabled ? 'openai_compatible' : 'none')).toString()
            .trim().toLowerCase(Locale.ROOT).replace('-', '_')
        String endpoint = (normalized.endpoint ?: 'https://api.openai.com/v1/chat/completions').toString().trim()
        String model = normalized.model?.toString()?.trim()
        String secretEnv = normalized.secretenv?.toString()?.trim()
        Duration connectTimeout = parseDurationValue(normalized.connecttimeout,
            Duration.ofSeconds(5), 'planner.ai.connect_timeout', errors)
        Duration requestTimeout = parseDurationValue(normalized.requesttimeout ?: normalized.timeout,
            Duration.ofSeconds(30), 'planner.ai.request_timeout', errors)
        int maxRequestBytes = parsePositiveInt(normalized.maxrequestbytes, 65536,
            'planner.ai.max_request_bytes', errors)
        // Structured text and subscription SSE framing/reasoning have separate bounded budgets.
        int maxResponseBytes = parsePositiveInt(normalized.maxresponsebytes, provider == 'grok_build_subscription' ? 262144 : 65536,
            'planner.ai.max_response_bytes', errors)
        int maxStreamBytes = parsePositiveInt(normalized.maxstreambytes, 4194304,
            'planner.ai.max_stream_bytes', errors)
        int maxItems = parsePositiveInt(normalized.maxitems, 250,
            'planner.ai.max_items', errors)
        int maxStringChars = parsePositiveInt(normalized.maxstringchars, 500,
            'planner.ai.max_string_chars', errors)
        int maxTokens = parsePositiveInt(normalized.maxtokens, 1200,
            'planner.ai.max_tokens', errors)
        def allowedRaw = normalized.containsKey('allowedsuggestiontypes') ? normalized.allowedsuggestiontypes : AI_SUGGESTION_TYPES
        Set<String> allowed = new LinkedHashSet<>()
        if (!(allowedRaw instanceof Collection)) {
            errors << 'planner.ai.allowed_suggestion_types must be a list'
        } else {
            allowedRaw.eachWithIndex { value, idx ->
                String type = value?.toString()?.trim()
                if (!(type in AI_SUGGESTION_TYPES)) {
                    errors << "planner.ai.allowed_suggestion_types[${idx}] contains an unsupported type"
                } else if (!allowed.add(type)) {
                    errors << "planner.ai.allowed_suggestion_types[${idx}] duplicates an earlier type"
                }
            }
        }
        def hostsRaw = normalized.containsKey('allowedhosts') ? normalized.allowedhosts : ['api.openai.com']
        Set<String> allowedHosts = new LinkedHashSet<>()
        if (!(hostsRaw instanceof Collection)) {
            errors << 'planner.ai.allowed_hosts must be a list'
        } else {
            hostsRaw.each { h -> if (h != null && h.toString().trim()) allowedHosts << h.toString().trim().toLowerCase(Locale.ROOT) }
        }
        Map safety = normalized.safety instanceof Map ? normalized.safety as Map : [:]
        Map normalizedSafety=[:];safety.each{key,value->normalizedSafety[normalizeConfigKey(key)]=value}
        def confirmationRaw = normalized.containsKey('requireconfirmation') ? normalized.requireconfirmation
            : normalizedSafety.requireconfirmationforpolicychanges
        boolean requireConfirmation = parseBoolDefault(confirmationRaw, true)
        def redactionRaw = normalized.redactionenabled
        boolean redact = parseBoolDefault(redactionRaw, true)
        SubscriptionConfig subscription = parseSubscription(normalized.subscription, errors)
        ['never_apply_changes_directly','require_structured_output','send_minimum_necessary_data'].each { key ->
            String normalizedKey=normalizeConfigKey(key)
            if (normalizedSafety.containsKey(normalizedKey) && !parseBoolDefault(normalizedSafety[normalizedKey], false)) {
                errors << "planner.ai.safety.${key} must remain true"
            }
        }
        AiConfig cfg = new AiConfig(enabled, provider, endpoint, model, secretEnv,
            connectTimeout, requestTimeout, maxRequestBytes, maxResponseBytes, maxItems,
            maxStringChars, maxTokens, allowed, allowedHosts, redact, requireConfirmation, subscription, maxStreamBytes)
        errors.addAll(collectAiErrors(cfg))
        return cfg
    }

    private static void validateAiShape(Map raw, List errors) {
        Map<String,String> known = [
            enabled:'enabled', provider:'provider', endpoint:'endpoint', model:'model', secretenv:'secret_env',
            connecttimeout:'connect_timeout', requesttimeout:'request_timeout', timeout:'request_timeout',
            maxrequestbytes:'max_request_bytes', maxresponsebytes:'max_response_bytes', maxstreambytes:'max_stream_bytes', maxitems:'max_items',
            maxstringchars:'max_string_chars', maxtokens:'max_tokens', allowedsuggestiontypes:'allowed_suggestion_types',
            allowedhosts:'allowed_hosts', requireconfirmation:'require_confirmation', redactionenabled:'redaction_enabled',
            safety:'safety', subscription:'subscription'
        ]
        Set<String> seen = [] as Set
        raw.each { key, value ->
            String normalized = normalizeConfigKey(key)
            String safePath = known.containsKey(normalized) ? "planner.ai.${known[normalized]}" : 'planner.ai.field'
            if (known.containsKey(normalized)) {
                if (!seen.add(known[normalized])) errors << "${safePath} duplicates an earlier alias"
            } else if (isSecretAlias(normalized)) {
                errors << 'planner.ai contains a forbidden secret field; use secret_env'
            } else {
                errors << 'planner.ai contains an unknown field'
            }
            if (value instanceof Map && !(normalized in ['safety', 'subscription'])) {
                errors << "${safePath} must not contain nested map data"
            }
            if (value instanceof Collection && !(normalized in ['allowedsuggestiontypes','allowedhosts'] as Set)) {
                errors << "${safePath} must not contain nested list data"
            }
            scanAiValue(value, safePath, normalized in ['endpoint','secretenv'] as Set, errors)
        }
        if (raw.safety != null && !(raw.safety instanceof Map)) {
            errors << 'planner.ai.safety must be an object'
        }
        if (raw.safety instanceof Map) {
            Set allowedSafety = ['neverapplychangesdirectly','requirestructuredoutput',
                'requireconfirmationforpolicychanges','sendminimumnecessarydata'] as Set
            (raw.safety as Map).each { key, value ->
                String normalized = normalizeConfigKey(key)
                String safePath=allowedSafety.contains(normalized) ? 'planner.ai.safety.control' : 'planner.ai.safety.field'
                if (isSecretAlias(normalized)) errors << 'planner.ai.safety contains a forbidden secret field'
                else if (!allowedSafety.contains(normalized)) errors << 'planner.ai.safety contains an unknown field'
                scanAiValue(value, safePath, false, errors)
            }
        }
    }

    private static SubscriptionConfig parseSubscription(def raw, List errors) {
        if (raw == null) return SubscriptionConfig.disabled()
        if (!(raw instanceof Map)) {
            errors << 'planner.ai.subscription must be an object'
            return SubscriptionConfig.disabled()
        }
        Map normalized = [:]
        (raw as Map).each { key, value -> normalized[normalizeConfigKey(key)] = value }
        Set allowed = ['authroot', 'experimentalprotocolacknowledged', 'logintimeout',
            'codex', 'grok'] as Set
        normalized.keySet().findAll { !(it in allowed) }.each {
            errors << 'planner.ai.subscription contains an unknown field'
        }
        Path authRoot = null
        String authRootText = normalized.authroot?.toString()?.trim()
        if (authRootText) {
            try {
                Path candidate = Paths.get(authRootText)
                if (!candidate.isAbsolute()) errors << 'planner.ai.subscription.auth_root must be absolute'
                else authRoot = candidate.normalize()
            } catch (Exception ignored) {
                errors << 'planner.ai.subscription.auth_root is invalid'
            }
        }
        Duration loginTimeout = parseDurationValue(normalized.logintimeout, Duration.ofMinutes(5),
            'planner.ai.subscription.login_timeout', errors)
        ProviderProfile codex = parseProviderProfile(normalized.codex, 'codex', errors)
        ProviderProfile grok = parseProviderProfile(normalized.grok, 'grok', errors)
        new SubscriptionConfig(authRoot,
            parseBoolDefault(normalized.experimentalprotocolacknowledged, false),
            loginTimeout, codex, grok)
    }

    private static ProviderProfile parseProviderProfile(def raw, String provider, List errors) {
        if (raw == null) return ProviderProfile.disabled(provider)
        if (!(raw instanceof Map)) {
            errors << "planner.ai.subscription.${provider} must be an object"
            return ProviderProfile.disabled(provider)
        }
        Map normalized = [:]
        (raw as Map).each { key, value -> normalized[normalizeConfigKey(key)] = value }
        Set allowed = ['executable', 'minversion', 'maxversion', 'model', 'allowedhosts'] as Set
        normalized.keySet().findAll { !(it in allowed) }.each {
            errors << "planner.ai.subscription.${provider} contains an unknown field"
        }
        Path executable = null
        String executableText = normalized.executable?.toString()?.trim()
        if (executableText) {
            try {
                Path candidate = Paths.get(executableText)
                if (!candidate.isAbsolute()) errors << "planner.ai.subscription.${provider}.executable must be absolute"
                else executable = candidate.normalize()
            } catch (Exception ignored) {
                errors << "planner.ai.subscription.${provider}.executable is invalid"
            }
        }
        Set<String> hosts = [] as LinkedHashSet
        if (normalized.allowedhosts != null && !(normalized.allowedhosts instanceof Collection)) {
            errors << "planner.ai.subscription.${provider}.allowed_hosts must be a list"
        } else {
            (normalized.allowedhosts ?: []).each { if (it != null) hosts << it.toString().trim().toLowerCase(Locale.ROOT) }
        }
        new ProviderProfile(provider, executable, normalized.minversion?.toString()?.trim(),
            normalized.maxversion?.toString()?.trim(), normalized.model?.toString()?.trim(), hosts)
    }

    private static void scanAiValue(Object value, String path, boolean allowedSpecial, List errors) {
        if (value instanceof Map) {
            (value as Map).each { key, child ->
                String normalized = normalizeConfigKey(key)
                if (isSecretAlias(normalized)) errors << "${path} contains a forbidden secret field"
                scanAiValue(child, "${path}.field", false, errors)
            }
        } else if (value instanceof Collection) {
            (value as Collection).eachWithIndex { child, index -> scanAiValue(child, "${path}[${index}]", false, errors) }
        } else if (!allowedSpecial && value instanceof CharSequence) {
            String text = value.toString()
            if (text ==~ /(?is).*\bBearer\s+\S+.*/ || text ==~ /(?is).*\b(?:sk|xox[baprs]|gh[pousr])[-_A-Za-z0-9]{8,}.*/ ||
                text ==~ /(?is).*https?:\/\/hooks\.slack\.com\/services\/\S+.*/ || text ==~ /(?is).*https?:\/\/\S+.*/ ||
                AiRedactor.redactText(text, Math.max(1,text.length())).redactionCount > 0) {
                errors << "${path} contains forbidden sensitive text"
            }
        }
    }

    private static String normalizeConfigKey(Object key) {
        key?.toString()?.toLowerCase(Locale.ROOT)?.replaceAll(/[^a-z0-9]/, '') ?: ''
    }

    private static boolean isSecretAlias(String normalized) {
        normalized ==~ /.*(?:apikey|token|bearer|secret|password|credential|webhook|authorization).*/
    }

    static List<String> collectAiErrors(AiConfig a) {
        List<String> errors = []
        if (a == null) return ['planner.ai is required']
        if (!(a.provider in ['none', 'disabled', 'fixture', 'openai_compatible',
                             'codex_subscription', 'grok_build_subscription'] as Set)) {
            errors << 'planner.ai.provider is unsupported'
        }
        if (a.enabled && (a.provider in ['none', 'disabled'])) {
            errors << 'planner.ai.provider must select an implemented provider when AI is enabled'
        }
        if (!(a.provider in ['codex_subscription', 'grok_build_subscription'])) {
            URI endpoint = null
            try { endpoint = URI.create(a.endpoint ?: '') } catch (Exception ignored) {}
            if (endpoint == null || endpoint.scheme?.toLowerCase(Locale.ROOT) != 'https' || !endpoint.host ||
                endpoint.userInfo || endpoint.fragment || !(endpoint.port in [-1, 443])) {
                errors << 'planner.ai.endpoint must be an absolute HTTPS URL on port 443 without credentials or fragment'
            } else if (!a.allowedHosts.contains(endpoint.host.toLowerCase(Locale.ROOT))) {
                errors << 'planner.ai.endpoint host is not in allowed_hosts'
            }
        }
        if (a.enabled && !a.model) {
            errors << 'planner.ai.model is required when AI is enabled'
        }
        if (a.model && !(a.model ==~ /^[A-Za-z0-9][A-Za-z0-9._:\/-]{0,127}$/)) {
            errors << 'planner.ai.model must be a bounded model identifier'
        }
        if (a.enabled && a.provider == 'openai_compatible' && !a.secretEnv) {
            errors << 'planner.ai.secret_env is required when AI is enabled'
        }
        if (a.provider in ['codex_subscription', 'grok_build_subscription']) {
            if (a.secretEnv) errors << 'planner.ai.secret_env is not allowed for subscription providers'
            if (a.enabled && !a.subscription?.experimentalProtocolAcknowledged) {
                errors << 'planner.ai.subscription.experimental_protocol_acknowledged must be true for subscription providers'
            }
            if (a.enabled && !a.subscription?.authRoot) {
                errors << 'planner.ai.subscription.auth_root is required for subscription providers'
            }
            if (a.enabled) {
                ProviderProfile profile = a.subscription.profile(a.provider == 'codex_subscription' ? 'codex' : 'grok')
                String requiredHost = a.provider == 'codex_subscription' ? 'api.openai.com' : 'api.x.ai'
                if (profile?.allowedHosts != [requiredHost] as Set) {
                    errors << "planner.ai.subscription profile must allow exactly the documented ${requiredHost} inference host"
                }
            }
        }
        if (a.secretEnv && !(a.secretEnv ==~ /^[A-Za-z_][A-Za-z0-9_]*$/)) {
            errors << 'planner.ai.secret_env must be an environment variable name'
        }
        if (!a.allowedHosts || !a.allowedHosts.every { it ==~ /(?i)^[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?$/ }) {
            errors << 'planner.ai.allowed_hosts must contain valid host names'
        }
        if (!a.connectTimeout || a.connectTimeout.isNegative() || a.connectTimeout.isZero() ||
            a.connectTimeout > Duration.ofSeconds(30)) errors << 'planner.ai.connect_timeout must be > 0 and <= PT30S'
        if (!a.requestTimeout || a.requestTimeout.isNegative() || a.requestTimeout.isZero() ||
            a.requestTimeout > Duration.ofMinutes(2)) errors << 'planner.ai.request_timeout must be > 0 and <= PT2M'
        if (a.maxRequestBytes < 1024 || a.maxRequestBytes > 1_048_576) errors << 'planner.ai.max_request_bytes must be 1024..1048576'
        if (a.maxResponseBytes < 1024 || a.maxResponseBytes > 1_048_576) errors << 'planner.ai.max_response_bytes must be 1024..1048576'
        if (a.maxStreamBytes < 1024 || a.maxStreamBytes > 16_777_216) errors << 'planner.ai.max_stream_bytes must be 1024..16777216'
        if (a.maxItems < 1 || a.maxItems > 500) errors << 'planner.ai.max_items must be 1..500'
        if (a.maxStringChars < 32 || a.maxStringChars > 4000) errors << 'planner.ai.max_string_chars must be 32..4000'
        if (a.maxTokens < 64 || a.maxTokens > 4096) errors << 'planner.ai.max_tokens must be 64..4096'
        if (a.enabled && !a.requireConfirmation) errors << 'planner.ai.require_confirmation must remain true'
        if (a.enabled && !a.redactionEnabled) errors << 'planner.ai.redaction_enabled must remain true'
        return errors
    }

    static List<String> collectWeatherErrors(WeatherConfig w) {
        List<String> errors = []
        if (w == null) {
            errors << 'planner.weather is required'
            return errors
        }
        // Coordinates: when present (enabled or disabled), must be finite and in range.
        // When enabled, both are required.
        if (w.enabled && (w.latitude == null || w.longitude == null)) {
            errors << 'planner.weather.latitude and longitude are required when weather is enabled'
        }
        if (w.latitude != null) {
            if (!Double.isFinite(w.latitude)) {
                errors << "planner.weather.latitude must be finite, got: ${w.latitude}"
            } else if (w.latitude < -90d || w.latitude > 90d) {
                errors << "planner.weather.latitude out of range: ${w.latitude}"
            }
        }
        if (w.longitude != null) {
            if (!Double.isFinite(w.longitude)) {
                errors << "planner.weather.longitude must be finite, got: ${w.longitude}"
            } else if (w.longitude < -180d || w.longitude > 180d) {
                errors << "planner.weather.longitude out of range: ${w.longitude}"
            }
        }
        if (w.provider) {
            String p = w.provider.toLowerCase(Locale.ROOT)
            if (!(p in ['open_meteo', 'open-meteo', 'fixture', 'none', 'disabled'] as Set)) {
                errors << "planner.weather.provider unsupported: ${w.provider}"
            }
        }
        if (w.maxAge != null && w.maxAge.isNegative()) {
            errors << 'planner.weather.max_age must be non-negative'
        }
        if (w.forecastHorizonDays != null && (w.forecastHorizonDays < 1 || w.forecastHorizonDays > 16)) {
            errors << 'planner.weather.forecast_horizon_days must be 1..16'
        }
        if (w.suitabilityBonus < 0) {
            errors << 'planner.weather.suitability_bonus must be non-negative'
        }
        String fb = (w.fallback ?: 'fail_closed').toLowerCase(Locale.ROOT)
        if (!(fb in ['fail_closed', 'fail_open', 'closed', 'open', 'allow'] as Set)) {
            errors << "planner.weather.fallback must be fail_closed or fail_open, got: ${w.fallback}"
        }
        // task_rules validated even when disabled so misconfiguration fails loudly
        w.taskRules?.eachWithIndex { WeatherTaskRule rule, int idx ->
            if (rule == null) {
                errors << "planner.weather.task_rules[${idx}] must not be null"
                return
            }
            if (!rule.matchLabels) {
                errors << "planner.weather.task_rules[${idx}].match_labels must not be empty"
            }
            if (rule.precipitationProbabilityMax != null &&
                (rule.precipitationProbabilityMax < 0d || rule.precipitationProbabilityMax > 100d ||
                    !Double.isFinite(rule.precipitationProbabilityMax))) {
                errors << "planner.weather.task_rules[${idx}].require.precipitation_probability_max must be 0..100"
            }
            if (rule.precipitationMmMax != null &&
                (rule.precipitationMmMax < 0d || !Double.isFinite(rule.precipitationMmMax))) {
                errors << "planner.weather.task_rules[${idx}].require.precipitation_mm_max must be non-negative"
            }
            if (rule.windSpeedKphMax != null &&
                (rule.windSpeedKphMax < 0d || !Double.isFinite(rule.windSpeedKphMax))) {
                errors << "planner.weather.task_rules[${idx}].require.wind_speed_kph_max must be non-negative"
            }
            if (rule.temperatureMinC != null && !Double.isFinite(rule.temperatureMinC)) {
                errors << "planner.weather.task_rules[${idx}].require.temperature_min_c must be finite"
            }
            if (rule.temperatureMaxC != null && !Double.isFinite(rule.temperatureMaxC)) {
                errors << "planner.weather.task_rules[${idx}].require.temperature_max_c must be finite"
            }
            if (rule.temperatureMinC != null && rule.temperatureMaxC != null &&
                rule.temperatureMinC > rule.temperatureMaxC) {
                errors << "planner.weather.task_rules[${idx}].require temperature_min_c must be <= temperature_max_c"
            }
            if (rule.preferredForecastConfidenceMin != null &&
                (rule.preferredForecastConfidenceMin < 0d || rule.preferredForecastConfidenceMin > 1d ||
                    !Double.isFinite(rule.preferredForecastConfidenceMin))) {
                errors << "planner.weather.task_rules[${idx}].preferred.forecast_confidence_min must be 0..1"
            }
            boolean anyConstraint =
                rule.precipitationProbabilityMax != null ||
                    rule.precipitationMmMax != null ||
                    rule.windSpeedKphMax != null ||
                    rule.temperatureMinC != null ||
                    rule.temperatureMaxC != null ||
                    rule.requireDaylight != null ||
                    rule.preferredDaylight != null ||
                    rule.preferredForecastConfidenceMin != null
            if (!anyConstraint) {
                errors << "planner.weather.task_rules[${idx}] must define at least one require/preferred constraint"
            }
        }
        return errors
    }

    private static List<WorkingWindow> parseWorkingWindows(def raw, List errors) {
        List<WorkingWindow> result = []
        if (raw == null) {
            return result
        }
        if (!(raw instanceof Map)) {
            errors << 'planner.availability.working_windows must be a map of day-group to time ranges'
            return result
        }
        raw.each { dayGroup, ranges ->
            def days = expandDayGroup(dayGroup.toString(), errors)
            if (!(ranges instanceof Collection)) {
                errors << "planner.availability.working_windows.${dayGroup} must be a list of HH:mm-HH:mm ranges"
                return
            }
            ranges.each { range ->
                def rangeStr = range?.toString()
                def parsed = parseTimeRange(rangeStr)
                if (!parsed) {
                    if (isOvernightRange(rangeStr)) {
                        errors << "Invalid working window range '${range}' under ${dayGroup}: overnight working windows are intentionally unsupported in Phase 1 (end must be after start on the same local day)"
                    } else {
                        errors << "Invalid working window range '${range}' under ${dayGroup}"
                    }
                } else {
                    days.each { DayOfWeek dow ->
                        result << new WorkingWindow(dow, parsed[0], parsed[1], dayGroup.toString())
                    }
                }
            }
        }
        return result
    }

    private static List<DayOfWeek> expandDayGroup(String group, List errors) {
        def g = group.toLowerCase()
        if (g == 'weekday' || g == 'weekdays') {
            return [DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY]
        }
        if (g == 'weekend' || g == 'weekends') {
            return [DayOfWeek.SATURDAY, DayOfWeek.SUNDAY]
        }
        if (g == 'everyday' || g == 'daily' || g == 'all') {
            return DayOfWeek.values() as List
        }
        try {
            return [DayOfWeek.valueOf(g.toUpperCase())]
        } catch (Exception e) {
            errors << "Unknown working window day group: ${group}"
            return []
        }
    }

    private static boolean isOvernightRange(String range) {
        if (!range) {
            return false
        }
        def m = range.trim() =~ /^(\d{1,2}:\d{2})\s*-\s*(\d{1,2}:\d{2})$/
        if (!m.matches()) {
            return false
        }
        try {
            def start = LocalTime.parse(m[0][1].length() == 4 ? '0' + m[0][1] : m[0][1])
            def end = LocalTime.parse(m[0][2].length() == 4 ? '0' + m[0][2] : m[0][2])
            return !end.isAfter(start)
        } catch (Exception e) {
            return false
        }
    }

    private static List<LocalTime> parseTimeRange(String range) {
        if (!range) {
            return null
        }
        def m = range.trim() =~ /^(\d{1,2}:\d{2})\s*-\s*(\d{1,2}:\d{2})$/
        if (!m.matches()) {
            return null
        }
        try {
            def start = LocalTime.parse(m[0][1].length() == 4 ? '0' + m[0][1] : m[0][1])
            def end = LocalTime.parse(m[0][2].length() == 4 ? '0' + m[0][2] : m[0][2])
            if (!end.isAfter(start)) {
                // Overnight windows (e.g. 22:00-06:00) are intentionally unsupported in Phase 1
                return null
            }
            return [start, end]
        } catch (Exception e) {
            return null
        }
    }

    private static List<CalendarDefault> parseCalendarDefaults(def raw, List errors) {
        List<CalendarDefault> result = []
        if (raw == null) {
            return result
        }
        if (!(raw instanceof Collection)) {
            errors << 'planner.availability.calendars must be a list'
            return result
        }
        raw.eachWithIndex { entry, idx ->
            if (!(entry instanceof Map)) {
                errors << "planner.availability.calendars[${idx}] must be a map"
                return
            }
            def name = entry.calendar?.toString() ?: entry.name?.toString()
            if (!name) {
                errors << "planner.availability.calendars[${idx}].calendar is required"
                return
            }
            def roleRaw = entry.default_role ?: entry.defaultRole
            if (!roleRaw) {
                errors << "planner.availability.calendars[${idx}].default_role is required"
                return
            }
            try {
                result << new CalendarDefault(name, EventRole.fromConfig(roleRaw.toString()))
            } catch (IllegalArgumentException e) {
                errors << "planner.availability.calendars[${idx}]: ${e.message}"
            }
        }
        return result
    }

    private static List<EventRule> parseEventRules(def raw, List errors) {
        List<EventRule> result = []
        if (raw == null) {
            return result
        }
        if (!(raw instanceof Collection)) {
            errors << 'planner.availability.event_rules must be a list'
            return result
        }
        raw.eachWithIndex { entry, idx ->
            if (!(entry instanceof Map)) {
                errors << "planner.availability.event_rules[${idx}] must be a map"
                return
            }
            def name = entry.name?.toString()
            if (!name) {
                errors << "planner.availability.event_rules[${idx}].name is required"
                return
            }
            def roleRaw = entry.role?.toString()
            EventRole role = null
            try {
                role = EventRole.fromConfig(roleRaw)
            } catch (Exception e) {
                errors << "planner.availability.event_rules[${idx}].role is invalid: ${roleRaw}"
                return
            }

            Pattern calendarRegex = compileOptional(entry.calendar_regex ?: entry.calendarRegex, "event_rules[${idx}].calendar_regex", errors)
            Pattern titleRegex = compileOptional(entry.title_regex ?: entry.titleRegex, "event_rules[${idx}].title_regex", errors)
            Pattern textRegex = compileOptional(entry.text_regex ?: entry.textRegex ?: entry.description_regex ?: entry.descriptionRegex,
                "event_rules[${idx}].text_regex", errors)

            if (calendarRegex == null && titleRegex == null && textRegex == null) {
                errors << "planner.availability.event_rules[${idx}] ('${name}') must specify at least one of calendar_regex, title_regex, or text_regex; catch-all behavior belongs on calendar defaults/global fallback"
            }

            int bufferBefore = parseNonNegInt(entry.buffer_before_minutes ?: entry.bufferBeforeMinutes, 0, "event_rules[${idx}].buffer_before_minutes", errors)
            int bufferAfter = parseNonNegInt(entry.buffer_after_minutes ?: entry.bufferAfterMinutes, 0, "event_rules[${idx}].buffer_after_minutes", errors)

            // Buffer semantics: only hard_blocker and soft_blocker may define buffers.
            // Informational never consumes capacity — buffers are rejected as ambiguous.
            // Managed output occupies its actual block only — buffers are rejected.
            if ((bufferBefore > 0 || bufferAfter > 0) &&
                role != EventRole.HARD_BLOCKER && role != EventRole.SOFT_BLOCKER) {
                errors << "planner.availability.event_rules[${idx}] ('${name}'): buffers are only allowed for hard_blocker and soft_blocker roles (got ${role.configValue}); informational ignores capacity and managed_output occupies its actual block without buffer expansion"
                bufferBefore = 0
                bufferAfter = 0
            }

            result << new EventRule(name, role, calendarRegex, titleRegex, textRegex, bufferBefore, bufferAfter)
        }
        return result
    }

    private static Pattern compileOptional(def value, String path, List errors) {
        if (value == null || value.toString().trim().isEmpty()) {
            return null
        }
        try {
            return Pattern.compile(value.toString())
        } catch (Exception e) {
            errors << "${path} is not a valid regex: ${value}"
            return null
        }
    }

    private static int parseNonNegInt(def value, int defaultValue, String path, List errors) {
        if (value == null) {
            return defaultValue
        }
        try {
            int v = value as int
            if (v < 0) {
                errors << "${path} must be non-negative"
                return defaultValue
            }
            return v
        } catch (Exception e) {
            errors << "${path} is invalid: ${value}"
            return defaultValue
        }
    }

    CalendarDefault findCalendarDefault(String calendarName) {
        calendarDefaults.find { it.calendarName.equalsIgnoreCase(calendarName) }
    }

    /**
     * Contexts whose match_labels intersect the task labels (case-insensitive).
     */
    List<TaskContext> contextsFor(Task task) {
        if (task == null || !task.labels || !taskContexts) {
            return []
        }
        Set<String> labels = task.labels.collect { it.toLowerCase(Locale.ROOT) } as Set
        return taskContexts.findAll { ctx ->
            ctx.matchLabels.any { labels.contains(it.toLowerCase(Locale.ROOT)) }
        }
    }

    private static StabilityConfig parseStability(Map raw, List errors) {
        Duration freezeWithin = parseDurationValue(
            raw.freeze_within ?: raw.freezeWithin, Duration.ofHours(48), 'planner.stability.freeze_within', errors)
        boolean keepManualMoves = raw.keep_manual_moves != null
            ? Boolean.valueOf(raw.keep_manual_moves.toString())
            : (raw.keepManualMoves != null ? Boolean.valueOf(raw.keepManualMoves.toString()) : true)
        Duration requireApprovalForMoveWithin = parseDurationValue(
            raw.require_approval_for_move_within ?: raw.requireApprovalForMoveWithin,
            Duration.ofDays(7), 'planner.stability.require_approval_for_move_within', errors)
        int minBuffer = parseNonNegInt(
            raw.minimum_buffer_between_blocks_minutes != null
                ? raw.minimum_buffer_between_blocks_minutes : raw.minimumBufferBetweenBlocksMinutes,
            10, 'planner.stability.minimum_buffer_between_blocks_minutes', errors)
        int churnPenalty = parseNonNegInt(
            raw.churn_penalty ?: raw.churnPenalty, 40, 'planner.stability.churn_penalty', errors)
        return new StabilityConfig(freezeWithin, keepManualMoves, requireApprovalForMoveWithin, minBuffer, churnPenalty)
    }

    private static BatchingConfig parseBatching(Map raw, List errors) {
        boolean enabled = raw.enabled != null ? Boolean.valueOf(raw.enabled.toString()) : true
        int bonus = parseNonNegInt(raw.project_batch_bonus ?: raw.projectBatchBonus, 25,
            'planner.batching.project_batch_bonus', errors)
        int maxFocus = parsePositiveInt(raw.max_focus_block_minutes ?: raw.maxFocusBlockMinutes, 90,
            'planner.batching.max_focus_block_minutes', errors)
        int minFocus = parsePositiveInt(raw.minimum_focus_block_minutes ?: raw.minimumFocusBlockMinutes, 30,
            'planner.batching.minimum_focus_block_minutes', errors)
        int switchPenalty = parseNonNegInt(raw.context_switch_penalty ?: raw.contextSwitchPenalty, 15,
            'planner.batching.context_switch_penalty', errors)
        if (minFocus > maxFocus) {
            errors << 'planner.batching.minimum_focus_block_minutes must be <= max_focus_block_minutes'
        }
        return new BatchingConfig(enabled, bonus, maxFocus, minFocus, switchPenalty)
    }

    private static List<TaskContext> parseTaskContexts(def raw, List errors) {
        List<TaskContext> result = []
        if (raw == null) {
            return result
        }
        if (!(raw instanceof Map)) {
            errors << 'planner.tasks.contexts must be a map of context name to settings'
            return result
        }
        raw.each { name, entry ->
            if (!(entry instanceof Map)) {
                errors << "planner.tasks.contexts.${name} must be a map"
                return
            }
            def matchRaw = entry.match_labels ?: entry.matchLabels ?: []
            List<String> matchLabels = []
            if (matchRaw instanceof Collection) {
                matchLabels = matchRaw.collect { it.toString() }.findAll { it }
            } else if (matchRaw != null) {
                errors << "planner.tasks.contexts.${name}.match_labels must be a list"
            }
            def windowsRaw = entry.preferred_windows ?: entry.preferredWindows ?: []
            List<PreferredWindow> windows = []
            if (windowsRaw instanceof Collection) {
                windowsRaw.each { w ->
                    def parsed = PreferredWindow.parse(w?.toString(), errors, "planner.tasks.contexts.${name}.preferred_windows")
                    if (parsed) {
                        windows << parsed
                    }
                }
            } else if (windowsRaw != null) {
                errors << "planner.tasks.contexts.${name}.preferred_windows must be a list"
            }
            int preferredBonus = parseNonNegInt(entry.preferred_bonus ?: entry.preferredBonus, 20,
                "planner.tasks.contexts.${name}.preferred_bonus", errors)
            int avoidPenalty = parseNonNegInt(entry.avoid_penalty ?: entry.avoidPenalty, 25,
                "planner.tasks.contexts.${name}.avoid_penalty", errors)
            result << new TaskContext(name.toString(), matchLabels, windows, preferredBonus, avoidPenalty)
        }
        return result
    }

    private static Duration parseDurationValue(def value, Duration defaultValue, String path, List errors) {
        if (value == null) {
            return defaultValue
        }
        try {
            Duration d = Duration.parse(value.toString().trim())
            if (d.isNegative()) {
                errors << "${path} must be non-negative"
                return defaultValue
            }
            return d
        } catch (Exception e) {
            errors << "${path} is an invalid ISO-8601 duration"
            return defaultValue
        }
    }

    /**
     * Optional weather section. Absent or {@code enabled: false} preserves Phase 2 schedules
     * for non-weather tasks and does not require a provider at startup.
     *
     * Per-task policy is deterministic: first {@code task_rules} entry whose
     * {@code match_labels} intersects the task labels (case-insensitive) wins.
     */
    private static WeatherConfig parseWeather(Map raw, ZoneId plannerTimezone, List errors) {
        if (raw == null || raw.isEmpty()) {
            return WeatherConfig.disabled()
        }
        boolean enabled = raw.enabled != null ? Boolean.valueOf(raw.enabled.toString()) : false
        // Disabled without any weather keys beyond enabled remains backward-compatible.
        // When task_rules / thresholds / coordinates are provided while disabled, still
        // parse and validate them so misconfiguration fails loudly; scheduler ignores
        // because enabled=false.
        boolean hasExtraKeys = raw.keySet().any { k ->
            String key = k?.toString()?.toLowerCase(Locale.ROOT)
            key && key != 'enabled'
        }
        if (!enabled && !hasExtraKeys) {
            return WeatherConfig.disabled()
        }
        String provider = (raw.provider ?: (enabled ? 'open_meteo' : 'none')).toString()
        Double lat = parseDoubleOpt(raw.latitude ?: raw.lat, 'planner.weather.latitude', errors)
        Double lon = parseDoubleOpt(raw.longitude ?: raw.lon ?: raw.lng, 'planner.weather.longitude', errors)
        ZoneId weatherTz = plannerTimezone
        def tzRaw = raw.timezone ?: raw.time_zone ?: raw.timeZone
        if (tzRaw) {
            try {
                weatherTz = ZoneId.of(tzRaw.toString())
            } catch (Exception e) {
                errors << "planner.weather.timezone is invalid: ${tzRaw}"
            }
        }
        Duration maxAge = parseDurationValue(
            raw.max_age ?: raw.maxAge ?: raw.freshness, Duration.ofHours(6),
            'planner.weather.max_age', errors)
        Integer horizon = null
        def hz = raw.forecast_horizon_days ?: raw.forecastHorizonDays ?: raw.forecast_days
        if (hz != null) {
            try {
                horizon = hz as int
                if (horizon < 1 || horizon > 16) {
                    errors << 'planner.weather.forecast_horizon_days must be 1..16'
                    horizon = 7
                }
            } catch (Exception e) {
                errors << "planner.weather.forecast_horizon_days is invalid: ${hz}"
                horizon = 7
            }
        } else {
            horizon = 7
        }
        String fallback = (raw.fallback ?: raw.missing_data_policy ?: raw.missingDataPolicy ?: 'fail_closed').toString()
        long suitabilityBonus = 35L
        def bonusRaw = raw.suitability_bonus ?: raw.suitabilityBonus ?: raw.weather_suitability_bonus
        if (bonusRaw != null) {
            try {
                suitabilityBonus = bonusRaw as long
                if (suitabilityBonus < 0L) {
                    errors << 'planner.weather.suitability_bonus must be non-negative'
                    suitabilityBonus = 35L
                }
            } catch (Exception e) {
                errors << "planner.weather.suitability_bonus is invalid: ${bonusRaw}"
            }
        }
        List<WeatherTaskRule> rules = parseWeatherTaskRules(
            raw.task_rules ?: raw.taskRules, errors)
        WeatherConfig cfg = new WeatherConfig(enabled, provider, lat, lon, weatherTz,
            maxAge, horizon, fallback, suitabilityBonus, rules)
        errors.addAll(collectWeatherErrors(cfg))
        return cfg
    }

    private static List<WeatherTaskRule> parseWeatherTaskRules(def raw, List errors) {
        List<WeatherTaskRule> result = []
        if (raw == null) {
            return result
        }
        if (!(raw instanceof Collection)) {
            errors << 'planner.weather.task_rules must be a list'
            return result
        }
        raw.eachWithIndex { entry, idx ->
            if (!(entry instanceof Map)) {
                errors << "planner.weather.task_rules[${idx}] must be a map"
                return
            }
            Map m = entry as Map
            String name = (m.name ?: m.id ?: "rule-${idx}").toString()
            String id = (m.id ?: name).toString()
            def matchRaw = m.match_labels ?: m.matchLabels ?: []
            List<String> matchLabels = []
            if (matchRaw instanceof Collection) {
                matchLabels = matchRaw.collect { it.toString() }.findAll { it }
            } else if (matchRaw != null) {
                errors << "planner.weather.task_rules[${idx}].match_labels must be a list"
            }
            Map require = m.require instanceof Map ? m.require as Map : [:]
            Map preferred = m.preferred instanceof Map ? m.preferred as Map : [:]
            Double precipProbMax = parseDoubleOpt(
                require.precipitation_probability_max ?: require.precipitationProbabilityMax,
                "planner.weather.task_rules[${idx}].require.precipitation_probability_max", errors)
            Double precipMmMax = parseDoubleOpt(
                require.precipitation_mm_max ?: require.precipitationMmMax,
                "planner.weather.task_rules[${idx}].require.precipitation_mm_max", errors)
            Double windMax = parseDoubleOpt(
                require.wind_speed_kph_max ?: require.windSpeedKphMax,
                "planner.weather.task_rules[${idx}].require.wind_speed_kph_max", errors)
            Double tempMin = parseDoubleOpt(
                require.temperature_min_c ?: require.temperatureMinC,
                "planner.weather.task_rules[${idx}].require.temperature_min_c", errors)
            Double tempMax = parseDoubleOpt(
                require.temperature_max_c ?: require.temperatureMaxC,
                "planner.weather.task_rules[${idx}].require.temperature_max_c", errors)
            Boolean requireDaylight = parseBooleanOpt(require.daylight)
            Boolean preferredDaylight = parseBooleanOpt(preferred.daylight)
            Double confMin = parseDoubleOpt(
                preferred.forecast_confidence_min ?: preferred.forecastConfidenceMin,
                "planner.weather.task_rules[${idx}].preferred.forecast_confidence_min", errors)
            result << new WeatherTaskRule(id, name, matchLabels, precipProbMax, precipMmMax,
                windMax, tempMin, tempMax, requireDaylight, preferredDaylight, confMin)
        }
        return result
    }

    private static Double parseDoubleOpt(def value, String path, List errors) {
        if (value == null) {
            return null
        }
        try {
            double d = value as double
            if (!Double.isFinite(d)) {
                errors << "${path} must be finite, got: ${value}"
                return null
            }
            return d
        } catch (Exception e) {
            errors << "${path} is invalid"
            return null
        }
    }

    private static Boolean parseBooleanOpt(def value) {
        if (value == null) {
            return null
        }
        return Boolean.valueOf(value.toString())
    }

    /**
     * Optional messaging section. Disabled by default; absent provider must not affect planning.
     * Secrets referenced by env var name only (never inline tokens).
     */
    private static MessagingConfig parseMessaging(Map raw, ZoneId plannerTimezone, List errors) {
        if (raw == null || raw.isEmpty()) {
            return MessagingConfig.disabled()
        }
        boolean enabled = raw.enabled != null ? Boolean.valueOf(raw.enabled.toString()) : false
        boolean hasExtra = raw.keySet().any { k ->
            String key = k?.toString()?.toLowerCase(Locale.ROOT)
            key && key != 'enabled'
        }
        if (!enabled && !hasExtra) {
            return MessagingConfig.disabled()
        }
        String provider = (raw.provider ?: (enabled ? 'slack' : 'none')).toString().toLowerCase(Locale.ROOT)
        String destination = (raw.destination ?: raw.channel ?: raw.channel_id ?: raw.channelId)?.toString()
        String secretEnv = (raw.secret_env ?: raw.secretEnv ?: raw.webhook_url_env ?: raw.webhookUrlEnv ?:
            raw.bot_token_env ?: raw.botTokenEnv)?.toString()
        String webhookUrlEnv = (raw.webhook_url_env ?: raw.webhookUrlEnv)?.toString()
        String botTokenEnv = (raw.bot_token_env ?: raw.botTokenEnv)?.toString()
        String slackMode = (raw.slack_mode ?: raw.slackMode ?: raw.mode ?:
            (botTokenEnv ? 'chat_api' : 'webhook')).toString().toLowerCase(Locale.ROOT)
        ZoneId msgTz = plannerTimezone
        def tzRaw = raw.timezone ?: raw.time_zone ?: raw.timeZone
        if (tzRaw) {
            try {
                msgTz = ZoneId.of(tzRaw.toString())
            } catch (Exception e) {
                errors << "planner.messaging.timezone is invalid: ${tzRaw}"
            }
        }
        boolean dailySummaryExplicit = messagingMapHasKey(raw, 'daily_summary', 'dailySummary')
        boolean weeklySummaryExplicit = messagingMapHasKey(raw, 'weekly_summary', 'weeklySummary')
        boolean mediumHorizonExplicit = messagingMapHasKey(raw, 'medium_horizon_summary', 'mediumHorizonSummary')
        boolean capacityRiskExplicit = messagingMapHasKey(raw, 'capacity_risk_alerts', 'capacityRiskAlerts')
        boolean proposalExplicit = messagingMapHasKey(raw, 'proposal_summary', 'proposalSummary')
        // Do not use Elvis on booleans: false is a valid explicit value.
        boolean dailySummary = parseBoolDefault(
            firstMessagingValue(raw, 'daily_summary', 'dailySummary'), true)
        boolean weeklySummary = parseBoolDefault(
            firstMessagingValue(raw, 'weekly_summary', 'weeklySummary'), true)
        boolean mediumHorizon = parseBoolDefault(
            firstMessagingValue(raw, 'medium_horizon_summary', 'mediumHorizonSummary'), true)
        boolean capacityRiskAlerts = parseBoolDefault(
            firstMessagingValue(raw, 'capacity_risk_alerts', 'capacityRiskAlerts'), true)
        boolean proposalSummary = parseBoolDefault(
            firstMessagingValue(raw, 'proposal_summary', 'proposalSummary'), true)
        Set<String> enabledKinds = new LinkedHashSet<>()
        boolean kindAllowlistExplicit = messagingMapHasKey(raw, 'enabled_kinds', 'enabledKinds', 'message_kinds')
        def kindsRaw = kindAllowlistExplicit
            ? (raw.enabled_kinds != null ? raw.enabled_kinds
                : (raw.enabledKinds != null ? raw.enabledKinds : raw.message_kinds))
            : null
        if (kindAllowlistExplicit) {
            if (!(kindsRaw instanceof Collection)) {
                errors << 'planner.messaging.enabled_kinds must be a list (empty list disables all kinds)'
            } else {
                enabledKinds.addAll(parseEnabledKindsAllowlist(kindsRaw as Collection, errors))
            }
            // Explicit allowlist wins for kind enablement; reject user-provided true
            // booleans for kinds omitted from the allowlist (defaults do not conflict).
            rejectEnabledKindsBooleanConflict(errors, enabledKinds, 'daily_summary',
                dailySummary, dailySummaryExplicit, 'daily_summary')
            rejectEnabledKindsBooleanConflict(errors, enabledKinds, 'weekly_summary',
                weeklySummary, weeklySummaryExplicit, 'weekly_summary')
            rejectEnabledKindsBooleanConflict(errors, enabledKinds, 'medium_horizon_summary',
                mediumHorizon, mediumHorizonExplicit, 'medium_horizon_summary')
            rejectEnabledKindsBooleanConflict(errors, enabledKinds, 'capacity_risk_alert',
                capacityRiskAlerts, capacityRiskExplicit, 'capacity_risk_alerts')
            rejectEnabledKindsBooleanConflict(errors, enabledKinds, 'proposal',
                proposalSummary, proposalExplicit, 'proposal_summary')
            // Align legacy boolean fields with exclusive allowlist so consumers of
            // capacityRiskAlerts / dailySummary do not disagree with isKindEnabled.
            dailySummary = enabledKinds.contains('daily_summary')
            weeklySummary = enabledKinds.contains('weekly_summary')
            mediumHorizon = enabledKinds.contains('medium_horizon_summary')
            capacityRiskAlerts = enabledKinds.contains('capacity_risk_alert')
            proposalSummary = enabledKinds.contains('proposal')
        } else {
            if (dailySummary) enabledKinds << 'daily_summary'
            if (weeklySummary) enabledKinds << 'weekly_summary'
            if (mediumHorizon) enabledKinds << 'medium_horizon_summary'
            if (capacityRiskAlerts) enabledKinds << 'capacity_risk_alert'
            if (proposalSummary) enabledKinds << 'proposal'
        }
        int riskDays = 5
        def rd = mapHasKey(raw, 'risk_deadline_days', 'riskDeadlineDays')
            ? (raw.containsKey('risk_deadline_days') ? raw.risk_deadline_days : raw.riskDeadlineDays)
            : null
        if (rd != null) {
            try {
                riskDays = rd as int
                if (riskDays < 0) {
                    errors << 'planner.messaging.risk_deadline_days must be non-negative'
                    riskDays = 5
                }
            } catch (Exception e) {
                errors << "planner.messaging.risk_deadline_days is invalid: ${rd}"
            }
        }
        List<MessageSchedule> schedules = parseMessageSchedules(
            raw.schedules ?: raw.delivery_schedules ?: raw.deliverySchedules, msgTz, errors)
        // Default schedules when enabled and none provided
        if (enabled && schedules.isEmpty()) {
            if (enabledKinds.contains('daily_summary')) {
                schedules << new MessageSchedule('daily', 'daily_summary', '06:00', Duration.ofDays(1), Duration.ofMinutes(30))
            }
            if (enabledKinds.contains('weekly_summary')) {
                schedules << new MessageSchedule('weekly', 'weekly_summary', 'mon 09:00', Duration.ofDays(7), Duration.ofMinutes(30))
            }
            if (enabledKinds.contains('medium_horizon_summary')) {
                schedules << new MessageSchedule('medium', 'medium_horizon_summary', 'mon 09:30', Duration.ofDays(14), Duration.ofMinutes(30))
            }
        }
        if (enabled && !provider) {
            errors << 'planner.messaging.provider is required when messaging is enabled'
        }
        if (enabled && provider == 'slack') {
            if (!destination) {
                errors << 'planner.messaging.destination (channel) is required when slack messaging is enabled'
            }
            if (!webhookUrlEnv && !botTokenEnv && !secretEnv) {
                errors << 'planner.messaging requires webhook_url_env or bot_token_env (secret name, not value)'
            }
            if (!(slackMode in ['webhook', 'chat_api', 'socket_mode'] as Set)) {
                errors << "planner.messaging.slack_mode must be webhook, chat_api, or socket_mode, got: ${slackMode}"
            }
        }
        if (enabled && provider && !(provider in ['slack', 'none', 'disabled', 'fixture', 'in_memory'] as Set)) {
            errors << "planner.messaging.provider unsupported: ${provider}"
        }
        // Reject obvious inline secrets
        raw.each { k, v ->
            String key = k?.toString()?.toLowerCase(Locale.ROOT) ?: ''
            if (key in ['token', 'bot_token', 'webhook_url', 'api_key', 'secret', 'password'] as Set) {
                errors << "planner.messaging.${k} must not store raw secrets; use *_env name references"
            }
        }
        int hardWarningDays = positiveDays(raw, 'hard_deadline_warning_days', 'hardDeadlineWarningDays',
            'planner.messaging.hard_deadline_warning_days', 7, errors)
        int softWarningDays = positiveDays(raw, 'soft_deadline_warning_days', 'softDeadlineWarningDays',
            'planner.messaging.soft_deadline_warning_days', 7, errors)
        MessagingConfig cfg = new MessagingConfig(enabled, provider, destination, secretEnv,
            webhookUrlEnv, botTokenEnv, slackMode, msgTz, dailySummary, weeklySummary, mediumHorizon,
            capacityRiskAlerts, proposalSummary, enabledKinds, kindAllowlistExplicit, riskDays,
            hardWarningDays, softWarningDays, schedules)
        errors.addAll(collectMessagingErrors(cfg))
        return cfg
    }

    private static boolean messagingMapHasKey(Map raw, String... names) {
        if (raw == null || names == null) {
            return false
        }
        Set<String> wanted = names.collect { it?.toLowerCase(Locale.ROOT) }.findAll { it } as Set
        raw.keySet().any { k ->
            String key = k?.toString()?.toLowerCase(Locale.ROOT)
            key && wanted.contains(key)
        }
    }

    /** First present map value among aliases; preserves explicit false (unlike Elvis). */
    private static Object firstMessagingValue(Map raw, String... names) {
        if (raw == null || names == null) {
            return null
        }
        for (String name : names) {
            if (name == null) {
                continue
            }
            String want = name.toLowerCase(Locale.ROOT)
            for (Object k : raw.keySet()) {
                String key = k?.toString()?.toLowerCase(Locale.ROOT)
                if (key && key == want) {
                    return raw.get(k)
                }
            }
        }
        return null
    }

    /**
     * Canonical message kinds accepted in {@code enabled_kinds} / schedules.
     * Aliases normalize case-insensitively (hyphen/underscore) to these values.
     */
    static final Set<String> CANONICAL_MESSAGE_KINDS = [
        'daily_summary', 'weekly_summary', 'medium_horizon_summary',
        'capacity_risk_alert', 'proposal'
    ] as Set

    private static final Map<String, String> MESSAGE_KIND_ALIASES

    static {
        Map<String, String> aliases = new LinkedHashMap<>()
        // daily
        ['daily_summary', 'daily-summary', 'daily', 'dailysummary', 'summary_daily'].each {
            aliases[it] = 'daily_summary'
        }
        // weekly
        ['weekly_summary', 'weekly-summary', 'weekly', 'weeklysummary', 'summary_weekly'].each {
            aliases[it] = 'weekly_summary'
        }
        // medium
        ['medium_horizon_summary', 'medium-horizon-summary', 'medium_horizon', 'medium-horizon',
         'medium', 'mediumhorizon', 'medium_horizon_summaries'].each {
            aliases[it] = 'medium_horizon_summary'
        }
        // risk
        ['capacity_risk_alert', 'capacity-risk-alert', 'capacity_risk_alerts', 'capacity-risk-alerts',
         'risk', 'risk_alert', 'risk-alert', 'capacity_risk', 'capacity-risk'].each {
            aliases[it] = 'capacity_risk_alert'
        }
        // proposal
        ['proposal', 'proposal_summary', 'proposal-summary', 'proposals'].each {
            aliases[it] = 'proposal'
        }
        MESSAGE_KIND_ALIASES = Collections.unmodifiableMap(aliases)
    }

    /**
     * Normalize a configured kind token to a canonical kind, or null if unknown/blank.
     */
    static String normalizeMessageKind(String raw) {
        if (raw == null) {
            return null
        }
        String s = raw.toString().trim()
        if (!s) {
            return null
        }
        String key = s.toLowerCase(Locale.ROOT).replace('-', '_')
        // also collapse internal spaces
        key = key.replaceAll(/\s+/, '_')
        if (MESSAGE_KIND_ALIASES.containsKey(key)) {
            return MESSAGE_KIND_ALIASES[key]
        }
        // try without underscores for compact forms already covered; reject otherwise
        String compact = key.replace('_', '')
        String found = MESSAGE_KIND_ALIASES.find { k, v -> k.replace('_', '') == compact }?.value
        return found
    }

    private static Set<String> parseEnabledKindsAllowlist(Collection kindsRaw, List errors) {
        Set<String> out = new LinkedHashSet<>()
        kindsRaw.eachWithIndex { entry, idx ->
            if (entry == null || entry.toString().trim().isEmpty()) {
                errors << "planner.messaging.enabled_kinds[${idx}] is blank; use canonical kinds ${CANONICAL_MESSAGE_KINDS}"
                return
            }
            String canonical = normalizeMessageKind(entry.toString())
            if (!canonical) {
                errors << "planner.messaging.enabled_kinds[${idx}] unknown kind '${entry}'; " +
                    "allowed: ${CANONICAL_MESSAGE_KINDS} (aliases normalized case-insensitively)"
                return
            }
            if (out.contains(canonical)) {
                errors << "planner.messaging.enabled_kinds contains duplicate kind '${canonical}' " +
                    "after normalization (entry[${idx}]='${entry}')"
                return
            }
            out << canonical
        }
        return out
    }

    private static void rejectEnabledKindsBooleanConflict(List errors, Set<String> allowlist,
                                                          String canonicalKind, boolean flagValue,
                                                          boolean flagExplicit, String flagName) {
        if (!flagExplicit || !flagValue) {
            return
        }
        if (!allowlist.contains(canonicalKind)) {
            errors << "planner.messaging.${flagName}=true conflicts with explicit enabled_kinds " +
                "allowlist that omits '${canonicalKind}'; remove the boolean or add the kind to enabled_kinds"
        }
    }

    private static boolean parseBoolDefault(def value, boolean defaultValue) {
        if (value == null) {
            return defaultValue
        }
        return Boolean.valueOf(value.toString())
    }

    private static List<MessageSchedule> parseMessageSchedules(def raw, ZoneId zone, List errors) {
        List<MessageSchedule> result = []
        if (raw == null) {
            return result
        }
        if (!(raw instanceof Collection)) {
            errors << 'planner.messaging.schedules must be a list'
            return result
        }
        // Track canonical delivery identity after kind normalization to reject duplicates.
        Set<String> seenDeliveryKeys = new LinkedHashSet<>()
        raw.eachWithIndex { entry, idx ->
            if (!(entry instanceof Map)) {
                errors << "planner.messaging.schedules[${idx}] must be a map"
                return
            }
            Map m = entry as Map
            String name = (m.name ?: m.id ?: "schedule-${idx}").toString()
            def kindRaw = m.containsKey('kind') ? m.kind
                : (m.containsKey('message_kind') ? m.message_kind
                    : (m.containsKey('messageKind') ? m.messageKind : null))
            String kind
            if (kindRaw == null || kindRaw.toString().trim().isEmpty()) {
                // Missing kind defaults to daily_summary only when the key is entirely absent.
                if (kindRaw == null && !m.containsKey('kind') && !m.containsKey('message_kind')
                    && !m.containsKey('messageKind')) {
                    kind = 'daily_summary'
                } else {
                    errors << "planner.messaging.schedules[${idx}].kind is blank or null" +
                        (kindRaw != null ? " (value='${kindRaw}')" : '') +
                        "; use canonical kinds ${CANONICAL_MESSAGE_KINDS}"
                    return
                }
            } else {
                kind = normalizeMessageKind(kindRaw.toString())
                if (!kind) {
                    errors << "planner.messaging.schedules[${idx}].kind unknown kind '${kindRaw}'; " +
                        "allowed: ${CANONICAL_MESSAGE_KINDS} (aliases normalized case-insensitively)"
                    return
                }
            }
            String schedule = (m.schedule ?: m.at ?: m.cron)?.toString()
            if (!schedule) {
                errors << "planner.messaging.schedules[${idx}].schedule is required"
                return
            }
            Duration horizonDefault
            if (kind == 'weekly_summary') {
                horizonDefault = Duration.ofDays(7)
            } else if (kind == 'medium_horizon_summary') {
                horizonDefault = Duration.ofDays(14)
            } else if (kind == 'capacity_risk_alert') {
                horizonDefault = Duration.ofDays(5)
            } else {
                horizonDefault = Duration.ofDays(1)
            }
            Duration horizon = parseDurationValue(
                m.horizon ?: m.horizon_duration, horizonDefault,
                "planner.messaging.schedules[${idx}].horizon", errors)
            Duration window = parseDurationValue(
                m.window ?: m.due_window, Duration.ofMinutes(30),
                "planner.messaging.schedules[${idx}].window", errors)
            // Validate schedule expression shape lightly
            if (!isValidScheduleExpression(schedule)) {
                errors << "planner.messaging.schedules[${idx}].schedule unsupported expression: ${schedule}"
            }
            String destKey = (m.destination ?: m.channel ?: '').toString().trim()
            String deliveryKey = [
                kind,
                schedule?.trim()?.toLowerCase(Locale.ROOT),
                horizon?.toString() ?: '',
                window?.toString() ?: '',
                destKey
            ].join('|')
            if (seenDeliveryKeys.contains(deliveryKey)) {
                errors << "planner.messaging.schedules[${idx}] duplicates delivery after kind normalization " +
                    "(canonical kind='${kind}', schedule='${schedule}', horizon=${horizon}, window=${window}" +
                    (destKey ? ", destination='${destKey}'" : '') +
                    "); remove the duplicate schedule entry"
                return
            }
            seenDeliveryKeys << deliveryKey
            result << new MessageSchedule(name, kind, schedule, horizon, window)
        }
        return result
    }

    static boolean isValidScheduleExpression(String expr) {
        if (!expr) {
            return false
        }
        String s = expr.trim()
        if (s ==~ /^\d{1,2}:\d{2}$/) {
            return true
        }
        if (s ==~ /^(?i)(mon|tue|wed|thu|fri|sat|sun|monday|tuesday|wednesday|thursday|friday|saturday|sunday)\s+\d{1,2}:\d{2}$/) {
            return true
        }
        if (s ==~ /^\d{1,2}\s+\d{1,2}\s+\*\s+\*\s+(\*|\d|mon|tue|wed|thu|fri|sat|sun)$/) {
            return true
        }
        // classic cron daily "0 6 * * *"
        if (s ==~ /^\d{1,2}\s+\d{1,2}\s+\*\s+\*\s+\*$/) {
            return true
        }
        return false
    }

    static List<String> collectMessagingErrors(MessagingConfig m) {
        List<String> errors = []
        if (m == null) {
            errors << 'planner.messaging is required'
            return errors
        }
        if (m.riskDeadlineDays < 0) {
            errors << 'planner.messaging.risk_deadline_days must be non-negative'
        }
        m.schedules?.eachWithIndex { MessageSchedule s, int idx ->
            if (!s.name) {
                errors << "planner.messaging.schedules[${idx}].name is required"
            }
            if (!s.kind) {
                errors << "planner.messaging.schedules[${idx}].kind is required"
            } else if (!CANONICAL_MESSAGE_KINDS.contains(s.kind)) {
                // Stored kind must already be canonical (parseMessageSchedules normalizes).
                errors << "planner.messaging.schedules[${idx}].kind must be canonical " +
                    "${CANONICAL_MESSAGE_KINDS}; got '${s.kind}'"
            }
            if (!s.schedule || !isValidScheduleExpression(s.schedule)) {
                errors << "planner.messaging.schedules[${idx}].schedule invalid: ${s.schedule}"
            }
            if (s.window != null && (s.window.isNegative() || s.window.isZero())) {
                errors << "planner.messaging.schedules[${idx}].window must be positive"
            }
        }
        return errors
    }

    private static int parsePositiveInt(def value, int defaultValue, String path, List errors) {
        if (value == null) {
            return defaultValue
        }
        try {
            int v = value as int
            if (v <= 0) {
                errors << "${path} must be positive"
                return defaultValue
            }
            return v
        } catch (Exception e) {
            errors << "${path} is invalid"
            return defaultValue
        }
    }

    /**
     * Stability / churn controls for the preview scheduler.
     * {@link #requireApprovalForMoveWithin} is preview-only metadata: when a proposed
     * move's previous start falls inside this horizon from planning {@code now}, the
     * corresponding {@code PlanChange} is tagged {@code approvalRequired=true} for a
     * later apply step. The Phase 2 scheduler never performs remote writes.
     */
    static final class StabilityConfig {
        final Duration freezeWithin
        final boolean keepManualMoves
        /** Preview-only: tag moves of prior placements within this horizon as approval-required. */
        final Duration requireApprovalForMoveWithin
        final int minimumBufferBetweenBlocksMinutes
        final int churnPenalty

        StabilityConfig(Duration freezeWithin, boolean keepManualMoves, Duration requireApprovalForMoveWithin,
                        int minimumBufferBetweenBlocksMinutes, int churnPenalty) {
            this.freezeWithin = freezeWithin
            this.keepManualMoves = keepManualMoves
            this.requireApprovalForMoveWithin = requireApprovalForMoveWithin
            this.minimumBufferBetweenBlocksMinutes = minimumBufferBetweenBlocksMinutes
            this.churnPenalty = churnPenalty
        }

        static StabilityConfig defaults() {
            new StabilityConfig(Duration.ofHours(48), true, Duration.ofDays(7), 10, 40)
        }
    }

    static final class BatchingConfig {
        final boolean enabled
        final int projectBatchBonus
        final int maxFocusBlockMinutes
        final int minimumFocusBlockMinutes
        final int contextSwitchPenalty

        BatchingConfig(boolean enabled, int projectBatchBonus, int maxFocusBlockMinutes,
                       int minimumFocusBlockMinutes, int contextSwitchPenalty) {
            this.enabled = enabled
            this.projectBatchBonus = projectBatchBonus
            this.maxFocusBlockMinutes = maxFocusBlockMinutes
            this.minimumFocusBlockMinutes = minimumFocusBlockMinutes
            this.contextSwitchPenalty = contextSwitchPenalty
        }

        static BatchingConfig defaults() {
            new BatchingConfig(true, 25, 90, 30, 15)
        }
    }

    /**
     * Optional Slack/messaging controls. Disabled by default; when disabled
     * planning is unaffected and no delivery occurs.
     *
     * Kind enablement and schedule kinds share {@link PlannerConfig#normalizeMessageKind}:
     * <ul>
     *   <li>If {@code enabled_kinds} is explicitly present, it is the exclusive allowlist
     *       of message kinds (after alias/case normalization). Empty list = disable all kinds.
     *       Per-kind boolean defaults do not re-enable omitted kinds; an explicit
     *       {@code true} boolean for an omitted kind is a config error.</li>
     *   <li>If {@code enabled_kinds} is absent, legacy per-kind booleans
     *       ({@code daily_summary}, {@code weekly_summary}, {@code medium_horizon_summary},
     *       {@code capacity_risk_alerts}, {@code proposal_summary}) apply with default true.</li>
     *   <li>{@code schedules[].kind} is normalized at load to a canonical kind
     *       ({@code daily_summary}, {@code weekly_summary}, {@code medium_horizon_summary},
     *       {@code capacity_risk_alert}, {@code proposal}). Unknown, blank, and null kinds
     *       fail validation with index and value. Duplicate delivery identity after
     *       normalization (same canonical kind+schedule+horizon+window+destination) is rejected.</li>
     * </ul>
     */
    static final class MessagingConfig {
        final boolean enabled
        final String provider
        final String destination
        /** Generic secret env name (legacy/single-field). */
        final String secretEnv
        final String webhookUrlEnv
        final String botTokenEnv
        final String slackMode
        final ZoneId timezone
        final boolean dailySummary
        final boolean weeklySummary
        final boolean mediumHorizonSummary
        final boolean capacityRiskAlerts
        final boolean proposalSummary
        final Set<String> enabledKinds
        /** True when config explicitly set {@code enabled_kinds} (including empty list). */
        final boolean kindAllowlistExplicit
        final int riskDeadlineDays
        final int hardDeadlineWarningDays
        final int softDeadlineWarningDays
        final List<MessageSchedule> schedules

        MessagingConfig(boolean enabled, String provider, String destination, String secretEnv,
                        String webhookUrlEnv, String botTokenEnv, String slackMode, ZoneId timezone,
                        boolean dailySummary, boolean weeklySummary, boolean mediumHorizonSummary,
                        boolean capacityRiskAlerts, boolean proposalSummary,
                        Set<String> enabledKinds, boolean kindAllowlistExplicit, int riskDeadlineDays,
                        int hardDeadlineWarningDays, int softDeadlineWarningDays,
                        List<MessageSchedule> schedules) {
            this.enabled = enabled
            this.provider = provider
            this.destination = destination
            this.secretEnv = secretEnv
            this.webhookUrlEnv = webhookUrlEnv
            this.botTokenEnv = botTokenEnv
            this.slackMode = slackMode ?: 'webhook'
            this.timezone = timezone
            this.dailySummary = dailySummary
            this.weeklySummary = weeklySummary
            this.mediumHorizonSummary = mediumHorizonSummary
            this.capacityRiskAlerts = capacityRiskAlerts
            this.proposalSummary = proposalSummary
            this.enabledKinds = Collections.unmodifiableSet(new LinkedHashSet<>(enabledKinds ?: []))
            this.kindAllowlistExplicit = kindAllowlistExplicit
            this.riskDeadlineDays = riskDeadlineDays
            this.hardDeadlineWarningDays = hardDeadlineWarningDays > 0 ? hardDeadlineWarningDays : 7
            this.softDeadlineWarningDays = softDeadlineWarningDays > 0 ? softDeadlineWarningDays : 7
            this.schedules = Collections.unmodifiableList(new ArrayList<>(schedules ?: []))
        }

        /**
         * Whether {@code kind} may be delivered. When messaging is disabled, always false.
         * Kind tokens are normalized (aliases/case) before allowlist/boolean checks.
         * With an explicit {@code enabled_kinds} allowlist, only listed canonical kinds
         * return true — omitted kinds are false even if legacy boolean fields default true.
         */
        boolean isKindEnabled(String kind) {
            if (!enabled) {
                return false
            }
            if (!kind) {
                return false
            }
            String canonical = normalizeMessageKind(kind) ?: kind
            if (kindAllowlistExplicit) {
                return enabledKinds.contains(canonical)
            }
            if (enabledKinds.contains(canonical)) {
                return true
            }
            if (canonical == 'daily_summary') return dailySummary
            if (canonical == 'weekly_summary') return weeklySummary
            if (canonical == 'medium_horizon_summary') return mediumHorizonSummary
            if (canonical == 'capacity_risk_alert') return capacityRiskAlerts
            if (canonical == 'proposal') return proposalSummary
            return false
        }

        static MessagingConfig disabled() {
            new MessagingConfig(false, 'none', null, null, null, null, 'webhook', null,
                true, true, true, true, true, [] as Set, false, 5, 7, 7, [])
        }
    }

    /**
     * Optional, provider-neutral AI side-service configuration. It is disabled by
     * default and is deliberately not consumed by the deterministic scheduler.
     * Secrets are environment-variable names, never values.
     */
    static final class AiConfig {
        final boolean enabled
        final String provider
        final String endpoint
        final String model
        final String secretEnv
        final Duration connectTimeout
        final Duration requestTimeout
        final int maxRequestBytes
        final int maxResponseBytes
        final int maxStreamBytes
        final int maxItems
        final int maxStringChars
        final int maxTokens
        final Set<String> allowedSuggestionTypes
        final Set<String> allowedHosts
        final boolean redactionEnabled
        final boolean requireConfirmation
        final SubscriptionConfig subscription

        AiConfig(boolean enabled, String provider, String endpoint, String model, String secretEnv,
                 Duration connectTimeout, Duration requestTimeout, int maxRequestBytes,
                 int maxResponseBytes, int maxItems, int maxStringChars, int maxTokens,
                 Set<String> allowedSuggestionTypes, Set<String> allowedHosts,
                 boolean redactionEnabled, boolean requireConfirmation,
                 SubscriptionConfig subscription = SubscriptionConfig.disabled(), int maxStreamBytes = 4194304) {
            this.enabled = enabled
            this.provider = provider ?: 'none'
            this.endpoint = endpoint ?: 'https://api.openai.com/v1/chat/completions'
            this.model = model
            this.secretEnv = secretEnv
            this.connectTimeout = connectTimeout
            this.requestTimeout = requestTimeout
            this.maxRequestBytes = maxRequestBytes
            this.maxResponseBytes = maxResponseBytes
            this.maxStreamBytes = maxStreamBytes
            this.maxItems = maxItems
            this.maxStringChars = maxStringChars
            this.maxTokens = maxTokens
            this.allowedSuggestionTypes = Collections.unmodifiableSet(
                new LinkedHashSet<>(allowedSuggestionTypes ?: []))
            this.allowedHosts = Collections.unmodifiableSet(new LinkedHashSet<>(allowedHosts ?: []))
            this.redactionEnabled = redactionEnabled
            this.requireConfirmation = requireConfirmation
            this.subscription = subscription ?: SubscriptionConfig.disabled()
        }

        static AiConfig disabled() {
            new AiConfig(false, 'none', 'https://api.openai.com/v1/chat/completions', null, null,
                Duration.ofSeconds(5), Duration.ofSeconds(30), 65536, 65536, 100, 500, 1200,
                AI_SUGGESTION_TYPES, ['api.openai.com'] as Set, true, true, SubscriptionConfig.disabled())
        }

        boolean allows(String type) { enabled && allowedSuggestionTypes.contains(type) }
    }

    static final class SubscriptionConfig {
        final Path authRoot
        final boolean experimentalProtocolAcknowledged
        final Duration loginTimeout
        final ProviderProfile codex
        final ProviderProfile grok

        SubscriptionConfig(Path authRoot, boolean acknowledged, Duration loginTimeout,
                           ProviderProfile codex, ProviderProfile grok) {
            this.authRoot = authRoot
            this.experimentalProtocolAcknowledged = acknowledged
            this.loginTimeout = loginTimeout
            this.codex = codex ?: ProviderProfile.disabled('codex')
            this.grok = grok ?: ProviderProfile.disabled('grok')
        }

        static SubscriptionConfig disabled() {
            new SubscriptionConfig(null, false, Duration.ofMinutes(5),
                ProviderProfile.disabled('codex'), ProviderProfile.disabled('grok'))
        }

        ProviderProfile profile(String provider) { provider == 'codex' ? codex : provider == 'grok' ? grok : null }
    }

    static final class ProviderProfile {
        final String provider
        final Path executable
        final String minVersion
        final String maxVersion
        final String model
        final Set<String> allowedHosts

        ProviderProfile(String provider, Path executable, String minVersion, String maxVersion,
                        String model, Set<String> allowedHosts) {
            this.provider = provider
            this.executable = executable
            this.minVersion = minVersion
            this.maxVersion = maxVersion
            this.model = model
            this.allowedHosts = Collections.unmodifiableSet(new LinkedHashSet<>(allowedHosts ?: []))
        }

        static ProviderProfile disabled(String provider) {
            new ProviderProfile(provider, null, null, null, null, [] as Set)
        }
    }

    static final class MessageSchedule {
        final String name
        final String kind
        final String schedule
        final Duration horizon
        final Duration window

        MessageSchedule(String name, String kind, String schedule, Duration horizon, Duration window) {
            this.name = name
            this.kind = kind
            this.schedule = schedule
            this.horizon = horizon
            this.window = window
        }
    }

    /**
     * Weather-aware planning controls. Disabled by default; when disabled the
     * scheduler behavior matches Phase 2/3 exactly for all tasks.
     */
    static final class WeatherConfig {
        final boolean enabled
        final String provider
        final Double latitude
        final Double longitude
        final ZoneId timezone
        final Duration maxAge
        final Integer forecastHorizonDays
        /** fail_closed | fail_open for stale/missing forecast data. */
        final String fallback
        final long suitabilityBonus
        final List<WeatherTaskRule> taskRules

        WeatherConfig(boolean enabled, String provider, Double latitude, Double longitude,
                      ZoneId timezone, Duration maxAge, Integer forecastHorizonDays,
                      String fallback, long suitabilityBonus, List<WeatherTaskRule> taskRules) {
            this.enabled = enabled
            this.provider = provider
            this.latitude = latitude
            this.longitude = longitude
            this.timezone = timezone
            this.maxAge = maxAge
            this.forecastHorizonDays = forecastHorizonDays
            this.fallback = fallback ?: 'fail_closed'
            this.suitabilityBonus = suitabilityBonus
            this.taskRules = Collections.unmodifiableList(new ArrayList<>(taskRules ?: []))
        }

        static WeatherConfig disabled() {
            new WeatherConfig(false, 'none', null, null, null, Duration.ofHours(6), 7,
                'fail_closed', 35L, [])
        }
    }

    /**
     * First-match weather policy for tasks whose labels intersect {@link #matchLabels}.
     */
    static final class WeatherTaskRule {
        final String id
        final String name
        final List<String> matchLabels
        final Double precipitationProbabilityMax
        final Double precipitationMmMax
        final Double windSpeedKphMax
        final Double temperatureMinC
        final Double temperatureMaxC
        final Boolean requireDaylight
        final Boolean preferredDaylight
        final Double preferredForecastConfidenceMin

        WeatherTaskRule(String id, String name, List<String> matchLabels,
                        Double precipitationProbabilityMax, Double precipitationMmMax,
                        Double windSpeedKphMax, Double temperatureMinC, Double temperatureMaxC,
                        Boolean requireDaylight, Boolean preferredDaylight,
                        Double preferredForecastConfidenceMin) {
            this.id = id
            this.name = name
            this.matchLabels = Collections.unmodifiableList(new ArrayList<>(matchLabels ?: []))
            this.precipitationProbabilityMax = precipitationProbabilityMax
            this.precipitationMmMax = precipitationMmMax
            this.windSpeedKphMax = windSpeedKphMax
            this.temperatureMinC = temperatureMinC
            this.temperatureMaxC = temperatureMaxC
            this.requireDaylight = requireDaylight
            this.preferredDaylight = preferredDaylight
            this.preferredForecastConfidenceMin = preferredForecastConfidenceMin
        }
    }

    static final class TaskContext {
        final String name
        final List<String> matchLabels
        final List<PreferredWindow> preferredWindows
        final int preferredBonus
        final int avoidPenalty

        TaskContext(String name, List<String> matchLabels, List<PreferredWindow> preferredWindows,
                    int preferredBonus, int avoidPenalty) {
            this.name = name
            this.matchLabels = Collections.unmodifiableList(new ArrayList<>(matchLabels ?: []))
            this.preferredWindows = Collections.unmodifiableList(new ArrayList<>(preferredWindows ?: []))
            this.preferredBonus = preferredBonus
            this.avoidPenalty = avoidPenalty
        }
    }

    static final class RecurrenceConfig {
        final boolean enabled
        final String seenLabel
        final String onboardLabel
        final Instant rolloutCutoff

        RecurrenceConfig(boolean enabled, String seenLabel, String onboardLabel, Instant rolloutCutoff) {
            this.enabled = enabled; this.seenLabel = seenLabel; this.onboardLabel = onboardLabel
            this.rolloutCutoff = rolloutCutoff
        }

        static RecurrenceConfig disabled() {
            new RecurrenceConfig(false, 'smartplanner-seen', 'smartplanner-onboard', null)
        }
    }

    /**
     * Recurrence-independent Deadline classification and windows.
     * Labels default to no match. Four windows default to seven local days and do not imply each other.
     */
    static final class DeadlinePolicyConfig {
        final String defaultMode
        final String hardLabel
        final String softLabel
        final int hardUrgencyDays
        final int softUrgencyDays
        final int hardWarningDays
        final int softWarningDays

        DeadlinePolicyConfig(String defaultMode, String hardLabel, String softLabel,
                             int hardUrgencyDays, int softUrgencyDays,
                             int hardWarningDays, int softWarningDays) {
            this.defaultMode = defaultMode == 'soft' ? 'soft' : 'hard'
            this.hardLabel = hardLabel
            this.softLabel = softLabel
            this.hardUrgencyDays = hardUrgencyDays
            this.softUrgencyDays = softUrgencyDays
            this.hardWarningDays = hardWarningDays
            this.softWarningDays = softWarningDays
        }

        static DeadlinePolicyConfig defaults(MessagingConfig messaging = null) {
            new DeadlinePolicyConfig('hard', null, null, 7, 7,
                messaging?.hardDeadlineWarningDays ?: 7, messaging?.softDeadlineWarningDays ?: 7)
        }
    }

    /**
     * Preferred local window: optional day group + HH:mm-HH:mm.
     * Examples: "weekday 12:00-13:00", "09:00-12:00", "saturday 10:00-14:00"
     */
    static final class PreferredWindow {
        final Set<DayOfWeek> days
        final LocalTime start
        final LocalTime end
        final String raw

        PreferredWindow(Set<DayOfWeek> days, LocalTime start, LocalTime end, String raw) {
            this.days = Collections.unmodifiableSet(new LinkedHashSet<>(days ?: []))
            this.start = start
            this.end = end
            this.raw = raw
        }

        boolean matches(DayOfWeek day, LocalTime time) {
            if (days && !days.contains(day)) {
                return false
            }
            return !time.isBefore(start) && time.isBefore(end)
        }

        /**
         * Whether [startZ, endZ) overlaps this preferred window on the same local calendar day.
         * Scheduling candidates are same-day intervals; multi-day or cross-midnight ranges
         * return false (overnight windows are unsupported). Uses the zone of {@code startZ}
         * so DST transitions on that local date are handled via ZonedDateTime conversion.
         */
        boolean overlapsInstantRange(java.time.ZonedDateTime startZ, java.time.ZonedDateTime endZ) {
            if (startZ == null || endZ == null || !endZ.isAfter(startZ)) {
                return false
            }
            // Same local calendar day only — candidates are same-day placeable fragments.
            if (startZ.toLocalDate() != endZ.toLocalDate()) {
                return false
            }
            def day = startZ.dayOfWeek
            if (days && !days.contains(day)) {
                return false
            }
            LocalTime t0 = startZ.toLocalTime()
            LocalTime t1 = endZ.toLocalTime()
            // Same local date already enforced; zero-length local times cannot overlap a window
            if (!t1.isAfter(t0)) {
                return false
            }
            // overlap of [t0,t1) with [start,end) on same local day
            return t0.isBefore(end) && start.isBefore(t1)
        }

        static PreferredWindow parse(String raw, List errors, String path) {
            if (!raw || raw.trim().isEmpty()) {
                errors << "${path} entry must not be empty"
                return null
            }
            def s = raw.trim()
            String dayPart = null
            String rangePart = s
            def m = s =~ /^(?i)(weekday|weekdays|weekend|weekends|everyday|daily|all|monday|tuesday|wednesday|thursday|friday|saturday|sunday)\s+(.+)$/
            if (m.matches()) {
                dayPart = m[0][1]
                rangePart = m[0][2].trim()
            }
            def range = parseTimeRange(rangePart)
            if (!range) {
                errors << "${path} invalid window '${raw}'"
                return null
            }
            Set<DayOfWeek> days = new LinkedHashSet<>()
            if (dayPart) {
                days.addAll(expandDayGroup(dayPart, errors))
            }
            return new PreferredWindow(days, range[0], range[1], s)
        }
    }

    static final class WorkingWindow {
        final DayOfWeek dayOfWeek
        final LocalTime start
        final LocalTime end
        final String groupName

        WorkingWindow(DayOfWeek dayOfWeek, LocalTime start, LocalTime end, String groupName) {
            this.dayOfWeek = dayOfWeek
            this.start = start
            this.end = end
            this.groupName = groupName
        }
    }

    static final class CalendarDefault {
        final String calendarName
        final EventRole defaultRole

        CalendarDefault(String calendarName, EventRole defaultRole) {
            this.calendarName = calendarName
            this.defaultRole = defaultRole
        }
    }

    static final class EventRule {
        final String name
        final EventRole role
        final Pattern calendarRegex
        final Pattern titleRegex
        final Pattern textRegex
        final int bufferBeforeMinutes
        final int bufferAfterMinutes

        EventRule(String name, EventRole role, Pattern calendarRegex, Pattern titleRegex, Pattern textRegex,
                  int bufferBeforeMinutes, int bufferAfterMinutes) {
            this.name = name
            this.role = role
            this.calendarRegex = calendarRegex
            this.titleRegex = titleRegex
            this.textRegex = textRegex
            this.bufferBeforeMinutes = bufferBeforeMinutes
            this.bufferAfterMinutes = bufferAfterMinutes
        }

        boolean matches(String calendarName, String title, String description) {
            if (calendarRegex && !calendarRegex.matcher(calendarName ?: '').find()) {
                return false
            }
            if (titleRegex && !titleRegex.matcher(title ?: '').find()) {
                return false
            }
            if (textRegex) {
                def haystack = ((title ?: '') + '\n' + (description ?: ''))
                if (!textRegex.matcher(haystack).find()) {
                    return false
                }
            }
            // At least one criterion should meaningfully constrain; pure role-only rules with only calendar regex are OK
            return true
        }
    }

    static final class Builder {
        private String mode = 'preview'
        private ZoneId timezone = ZoneId.of('UTC')
        private String outputCalendar
        private TaskRoutingConfig routing
        private List<WorkingWindow> workingWindows = []
        private List<CalendarDefault> calendarDefaults = []
        private List<EventRule> eventRules = []
        private EventRole unknownCalendarFallback = EventRole.INFORMATIONAL
        private boolean includeAllDayEvents = true
        private String manualLabel = 'manual'
        private List<String> schedulingEligibleLabels = []
        private int defaultDurationMinutes = 30
        private Map<String, Integer> durationLabels = [:]
        private StabilityConfig stability = StabilityConfig.defaults()
        private BatchingConfig batching = BatchingConfig.defaults()
        private List<TaskContext> taskContexts = []
        private WeatherConfig weather = WeatherConfig.disabled()
        private MessagingConfig messaging = MessagingConfig.disabled()
        private AiConfig ai = AiConfig.disabled()
        private RecurrenceConfig recurrence = RecurrenceConfig.disabled()
        private DeadlinePolicyConfig deadlinePolicy = DeadlinePolicyConfig.defaults()
        private boolean calendarWritebackEnabled = false

        Builder mode(String v) { this.mode = v; this }
        Builder timezone(ZoneId v) { this.timezone = v; this }
        Builder outputCalendar(String v) { this.outputCalendar = v; this }
        Builder routing(TaskRoutingConfig v) { this.routing = v; this }
        Builder workingWindows(List<WorkingWindow> v) { this.workingWindows = v ?: []; this }
        Builder calendarDefaults(List<CalendarDefault> v) { this.calendarDefaults = v ?: []; this }
        Builder eventRules(List<EventRule> v) { this.eventRules = v ?: []; this }
        Builder unknownCalendarFallback(EventRole v) { this.unknownCalendarFallback = v; this }
        Builder includeAllDayEvents(boolean v) { this.includeAllDayEvents = v; this }
        Builder manualLabel(String v) { this.manualLabel = v; this }
        Builder schedulingEligibleLabels(List<String> v) { this.schedulingEligibleLabels = v ?: []; this }
        Builder defaultDurationMinutes(int v) { this.defaultDurationMinutes = v; this }
        Builder durationLabels(Map<String, Integer> v) { this.durationLabels = v ?: [:]; this }
        Builder stability(StabilityConfig v) { this.stability = v; this }
        Builder batching(BatchingConfig v) { this.batching = v; this }
        Builder taskContexts(List<TaskContext> v) { this.taskContexts = v ?: []; this }
        Builder weather(WeatherConfig v) { this.weather = v ?: WeatherConfig.disabled(); this }
        Builder messaging(MessagingConfig v) { this.messaging = v ?: MessagingConfig.disabled(); this }
        Builder ai(AiConfig v) { this.ai = v ?: AiConfig.disabled(); this }
        Builder recurrence(RecurrenceConfig v) { this.recurrence = v ?: RecurrenceConfig.disabled(); this }
        Builder deadlinePolicy(DeadlinePolicyConfig v) { this.deadlinePolicy = v ?: DeadlinePolicyConfig.defaults(messaging); this }
        Builder calendarWritebackEnabled(boolean v) { this.calendarWritebackEnabled = v; this }

        // package-private accessors for invariant validation
        String getMode() { mode }
        ZoneId getTimezone() { timezone }
        String getManualLabel() { manualLabel }
        int getDefaultDurationMinutes() { defaultDurationMinutes }
        Map<String, Integer> getDurationLabels() { durationLabels }
        List<WorkingWindow> getWorkingWindows() { workingWindows }
        EventRole getUnknownCalendarFallback() { unknownCalendarFallback }
        List<EventRule> getEventRules() { eventRules }
        StabilityConfig getStability() { stability }
        BatchingConfig getBatching() { batching }
        List<TaskContext> getTaskContexts() { taskContexts }
        WeatherConfig getWeather() { weather }
        MessagingConfig getMessaging() { messaging }
        AiConfig getAi() { ai }
        RecurrenceConfig getRecurrence() { recurrence }
        DeadlinePolicyConfig getDeadlinePolicy() { deadlinePolicy }
        boolean getCalendarWritebackEnabled() { calendarWritebackEnabled }

        PlannerConfig build() {
            def errors = collectInvariantErrors(this)
            if (routing != null && outputCalendar) errors << 'planner.routing and planner.output_calendar are mutually exclusive'
            if (!errors.isEmpty()) {
                throw new IllegalArgumentException("Invalid planner configuration:\n - " + errors.join("\n - "))
            }
            new PlannerConfig(this)
        }
    }
}

package todoistcaldavsync.planner.adapters

import com.google.api.client.http.javanet.NetHttpTransport
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import todoistcaldavsync.planner.CalendarProviderConfig
import todoistcaldavsync.planner.domain.CalendarEvent
import todoistcaldavsync.planner.domain.ManagedEventIds
import todoistcaldavsync.planner.domain.ProjectionMetadata
import todoistcaldavsync.planner.state.ProjectionReplacementPermit
import todoistcaldavsync.planner.migration.LegacyMigrationPermit
import todoistcaldavsync.planner.oauth.GoogleOAuthClientMaterialLoader
import todoistcaldavsync.planner.oauth.GoogleOAuthCredentialService
import todoistcaldavsync.planner.oauth.GoogleOAuthScopes
import todoistcaldavsync.planner.oauth.PrivateFileGoogleOAuthTokenStore
import todoistcaldavsync.planner.observability.HttpDispatchObserver
import todoistcaldavsync.planner.util.RetryAfter

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.concurrent.ThreadLocalRandom
import java.util.function.Function
import java.util.function.Supplier
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Google Calendar v3 adapter behind the planner's provider-neutral calendar ports.
 * Reads are bounded per configured calendar. Mutations are at-most-once and are
 * guarded again here even when composition also uses ManagedCalendarWriteGateway.
 */
final class GoogleCalendarApiGateway implements ProjectionCalendarGateway, CalendarChangeGateway, MigrationCalendarGateway {
    private static final Logger LOG = LoggerFactory.getLogger(GoogleCalendarApiGateway)
    static final String DEFAULT_BASE_URL = 'https://www.googleapis.com/calendar/v3'
    static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10)
    static final int DEFAULT_MAX_PAGES = 20
    static final int DEFAULT_PAGE_SIZE = 250
    static final int DEFAULT_MAX_EVENTS = 5_000
    private static final int MAX_CENSUS_PAGES = 200
    private static final int MAX_CENSUS_EVENTS = 50_000
    static final long DEFAULT_MAX_RESPONSE_BYTES = 1_048_576L

    final CalendarProviderConfig.GoogleCalendarApiConfig config
    final String managedCalendarName
    final Set<String> managedCalendarNames
    final ZoneId timezone

    private final URI baseUri
    private final HttpClient client
    private final Supplier<String> accessTokenSupplier
    private final Supplier<Instant> clock
    private final Duration timeout
    private final int maxPagesPerCalendar
    private final int maxResultsPerPage
    private final int maxEventsPerCalendar
    private final long maxResponseBytes
    private final int readAttempts
    private final Function<Integer, String> exceptionClassifier
    private final List<CalendarMapping> calendars
    private final Closure sleeper
    private final Object cooldownLock = new Object()
    private Instant retryAt = Instant.MIN
    private int rateLimitStreak

    GoogleCalendarApiGateway(Map options) {
        if (!(options?.config instanceof CalendarProviderConfig.GoogleCalendarApiConfig)) {
            throw new IllegalArgumentException('validated Google calendar provider config is required')
        }
        this.config = options.config as CalendarProviderConfig.GoogleCalendarApiConfig
        this.managedCalendarName = options.managedCalendarName?.toString()
        this.timezone = options.timezone instanceof ZoneId ? options.timezone as ZoneId :
            ZoneId.of((options.timezone ?: 'UTC').toString())
        this.calendars = Collections.unmodifiableList(config.calendars.collect { Map row ->
            String name = row.name?.toString()
            String id = row.id?.toString()
            if (!name || !id) throw new IllegalArgumentException('configured Google calendars require name and id')
            new CalendarMapping(name, id, row.role?.toString(), row.prefix?.toString() ?: '')
        })
        if (options.managedCalendarNames != null) {
            if (managedCalendarName || !(options.managedCalendarNames instanceof Collection)) {
                throw new IllegalArgumentException('single and routed managed calendar models cannot be mixed')
            }
            Set<String> requested = options.managedCalendarNames as Set<String>
            Set<String> configured = config.calendars.findAll { it.managed_destination == true }*.name as Set<String>
            if (!requested || requested != configured || !calendars*.name.containsAll(requested) ||
                calendars.any { it.role == 'managed_output' }) {
                throw new IllegalArgumentException('routed managed destinations must match explicitly configured mappings')
            }
            this.managedCalendarNames = Collections.unmodifiableSet(new LinkedHashSet<>(requested))
        } else {
            if (!managedCalendarName || !calendars.any { it.name == managedCalendarName && it.role == 'managed_output' }) {
                throw new IllegalArgumentException('managed calendar must match the configured Google managed_output mapping')
            }
            this.managedCalendarNames = Collections.singleton(managedCalendarName)
        }

        String rawBase = (options.baseUrl ?: options.base_url ?: DEFAULT_BASE_URL).toString()
        this.baseUri = validateBaseUri(URI.create(rawBase), options.allowInsecureHttp == true)
        this.timeout = options.timeout instanceof Duration ? options.timeout as Duration : DEFAULT_TIMEOUT
        this.maxPagesPerCalendar = integerOption(options, 'maxPagesPerCalendar', DEFAULT_MAX_PAGES)
        this.maxResultsPerPage = integerOption(options, 'maxResultsPerPage', DEFAULT_PAGE_SIZE)
        this.maxEventsPerCalendar = integerOption(options, 'maxEventsPerCalendar', DEFAULT_MAX_EVENTS)
        this.maxResponseBytes = options.maxResponseBytes != null ? options.maxResponseBytes as long : DEFAULT_MAX_RESPONSE_BYTES
        this.readAttempts = integerOption(options, 'readAttempts', 3)
        if (timeout.isZero() || timeout.isNegative() || maxPagesPerCalendar < 1 || maxPagesPerCalendar > 1000 ||
            maxResultsPerPage < 1 || maxResultsPerPage > 2500 || maxEventsPerCalendar < 1 ||
            maxResponseBytes < 1 || readAttempts < 1 || readAttempts > 10) {
            throw new IllegalArgumentException('positive bounded Google Calendar timeout/page/result/response limits are required')
        }
        this.client = options.httpClient instanceof HttpClient ? options.httpClient as HttpClient :
            HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build()
        this.clock = options.clock instanceof Supplier ? options.clock as Supplier<Instant> :
            ({ Instant.now() } as Supplier<Instant>)
        this.sleeper = options.sleeper ?: { long millis -> Thread.sleep(millis) }
        this.accessTokenSupplier = tokenSupplier(options)
        def classifier = options.exceptionClassifier
        this.exceptionClassifier = classifier != null ?
            ({ Integer status -> classifier.call(status) } as Function<Integer, String>) :
            ({ Integer status -> classifyStatus(status) } as Function<Integer, String>)
    }

    @Override
    List<CalendarEvent> fetchEvents(Instant rangeStart, Instant rangeEnd) {
        if (rangeStart == null || rangeEnd == null || !rangeEnd.isAfter(rangeStart)) {
            throw new IllegalArgumentException('Google Calendar reads require a positive bounded date range')
        }
        List<CalendarEvent> result = []
        calendars.each { CalendarMapping calendar ->
            Map query = [timeMin: rangeStart.toString(), timeMax: rangeEnd.toString(),
                         singleEvents: 'true', orderBy: 'startTime']
            readAllPages(calendar, query, maxPagesPerCalendar, maxEventsPerCalendar, 'events_range_list').each { Map resource ->
                CalendarEvent event = fromGoogleEvent(resource, calendar.name, timezone)
                if (event.start.isBefore(rangeEnd) && event.end.isAfter(rangeStart)) result << event
            }
        }
        Collections.unmodifiableList(result)
    }

    @Override
    Map readChanges(String calendarName, Map state, Set<String> candidateUids,
                    Instant rangeStart, Instant rangeEnd) {
        readChanges(calendarName, state, candidateUids, rangeStart, rangeEnd, null)
    }

    Map readChanges(String calendarName, Map state, Set<String> candidateUids,
                    Instant rangeStart, Instant rangeEnd, Closure saveBootstrapPage) {
        CalendarMapping calendar = calendars.find { it.name == calendarName }
        if (calendar == null) {
            throw new IllegalArgumentException("unknown configured Google calendar '${calendarName}'")
        }
        if (candidateUids == null) requireManagedDestination(calendarName)
        Set<String> candidates = candidateUids == null ? null :
            new HashSet<>(candidateUids.findAll { it }*.toString())
        Closure<Boolean> accepts = { String uid -> candidates == null ? !!uid : candidates.contains(uid) }
        // Routed projections are standalone resources. Expanding unrelated series can exhaust the page budget.
        boolean unexpanded = candidates == null
        // Existing cursors were issued for singleEvents=true. Rebootstrap only the provider cursor.
        String cursor = unexpanded == (state?.googleUnexpanded == true) ? state?.cursor?.toString() : null
        boolean bootstrap = unexpanded && !cursor
        Map progress = bootstrap ? state?.googleBootstrap as Map : null
        if (progress && (progress.version != 1 || progress.calendarId != calendar.id ||
            progress.pageSize != maxResultsPerPage)) progress = null
        String cutoff = bootstrap ? (progress?.cutoff ?: rangeStart.atZone(timezone).toLocalDate()
            .minusDays(30).atStartOfDay(timezone).toInstant().toString()) : null
        Map<String, String> resourceUids = new LinkedHashMap<>()
        if ((progress?.resourceUids ?: state?.resourceUids) instanceof Map) {
            ((progress?.resourceUids ?: state.resourceUids) as Map).each { id, uid ->
                if (id != null && uid != null && accepts(uid.toString())) {
                    resourceUids[id.toString()] = uid.toString()
                }
            }
        }

        List<CalendarEvent> changed = (progress?.events ?: []).collect { ProjectionMetadata.eventFromMap(it as Map) }
        List<Map> deleted = new ArrayList<>(progress?.deleted ?: [])
        String pageToken = progress?.pageToken
        String nextSyncToken = null
        Set<String> seenTokens = new LinkedHashSet<>(progress?.seenTokens ?: [])
        int itemCount = progress?.itemCount ?: 0
        for (int page = seenTokens.size(); page < maxPagesPerCalendar; page++) {
            Map query = [singleEvents: Boolean.toString(!unexpanded), maxResults: maxResultsPerPage.toString()]
            if (cursor) query.syncToken = cursor
            if (bootstrap) query.timeMin = cutoff
            if (pageToken) query.pageToken = pageToken
            GatewayResponse response = sendReadWithRetry(eventsPath(calendar.id), query, 'events_changes_list')
            if (response.statusCode() == 410) {
                throw new CalendarCursorExpiredException(
                    "Google Calendar sync cursor expired for ${calendar.name}")
            }
            requireSuccess(response, "list changes for ${calendar.name}")
            Map parsed = parseObject(response.body(), false)
            if (!(parsed.items instanceof List) && parsed.containsKey('items')) {
                throw malformed('Google Calendar change list items must be an array')
            }
            List items = parsed.items instanceof List ? parsed.items as List : []
            itemCount += items.size()
            if (itemCount > maxEventsPerCalendar) {
                throw new GoogleCalendarGatewayException('RESULT_LIMIT',
                    "Google Calendar ${calendar.name} exceeded the configured event result bound")
            }
            items.each { item ->
                if (!(item instanceof Map)) throw malformed('Google Calendar change item must be an object')
                Map resource = item as Map
                String id = resource.id?.toString()
                String uid = managedUid(resource) ?: (id ? resourceUids[id] : null)
                if (!id || !uid || !accepts(uid)) return
                if (candidates == null && !resourceUids.containsKey(id) && !ManagedEventIds.isPlannerUid(uid) &&
                    !ManagedEventIds.hasOwnershipMarker(resource.description?.toString()) &&
                    !resource.description?.toString()?.contains(ProjectionMetadata.PREFIX)) return
                resourceUids[id] = uid
                if (resource.status?.toString() == 'cancelled') {
                    deleted << [id: id, uid: uid]
                } else {
                    changed << fromGoogleEvent(resource, calendar.name, timezone)
                }
            }
            String next = parsed.nextPageToken?.toString()
            if (!next) {
                nextSyncToken = parsed.nextSyncToken?.toString()
                if (!nextSyncToken) {
                    throw malformed('Google Calendar final change page omitted nextSyncToken')
                }
                Map nextState = new LinkedHashMap(state ?: [:])
                nextState.remove('googleBootstrap')
                nextState.cursor = nextSyncToken
                if (unexpanded) nextState.googleUnexpanded = true
                else nextState.remove('googleUnexpanded')
                nextState.resourceUids = Collections.unmodifiableMap(resourceUids)
                return [events: Collections.unmodifiableList(changed),
                        deleted: Collections.unmodifiableList(deleted),
                        state: Collections.unmodifiableMap(nextState)]
            }
            if (!seenTokens.add(next)) {
                throw new GoogleCalendarGatewayException('PAGINATION_LIMIT',
                    "Google Calendar ${calendar.name} repeated a page token")
            }
            if (bootstrap && saveBootstrapPage != null) {
                saveBootstrapPage.call([version: 1, calendarId: calendar.id, pageSize: maxResultsPerPage,
                    cutoff: cutoff, pageToken: next, seenTokens: seenTokens.toList(), itemCount: itemCount,
                    events: changed.collect { ProjectionMetadata.eventMap(it) }, deleted: deleted.toList(),
                    resourceUids: new LinkedHashMap<>(resourceUids)])
            }
            pageToken = next
        }
        throw new GoogleCalendarGatewayException('PAGINATION_LIMIT',
            "Google Calendar ${calendar.name} exceeded the configured page bound")
    }

    int getConfiguredCalendarCount() { calendars.size() }

    /** Preparation-only: check the requested identities against every configured calendar. */
    Map<String, CalendarEvent> censusProposalIdentities(Set<String> uids) {
        Map<String, CalendarEvent> matches = [:]
        calendars.each { CalendarMapping calendar ->
            Map query = [singleEvents: 'false', fields: 'nextPageToken,nextSyncToken,items(id,iCalUID,extendedProperties/private/plannerUid,status,etag,summary,description,start,end,updated,transparency)']
            readAllPages(calendar, query, MAX_CENSUS_PAGES, MAX_CENSUS_EVENTS, 'proposal_identity_census') { Map row ->
                if (row.status == 'cancelled') return
                if (!(row.id instanceof String) || row.id.isBlank() ||
                    !(row.iCalUID instanceof String) || row.iCalUID.isBlank() ||
                    (row.extendedProperties != null && !(row.extendedProperties instanceof Map)) ||
                    (row.extendedProperties?.private != null && !(row.extendedProperties.private instanceof Map))) {
                    throw malformed('Google Calendar census returned invalid identity fields')
                }
                Map privateFields = row.extendedProperties?.private as Map
                def plannerUid = privateFields?.plannerUid
                if (privateFields?.containsKey('plannerUid') && (!(plannerUid instanceof String) || plannerUid.isBlank())) {
                    throw malformed('Google Calendar census returned an invalid planner UID')
                }
                // The same physical resource can match both keys. Keep the event's actual logical UID
                // so a provider UID hit cannot hide a changed private planner UID.
                ([row.iCalUID, plannerUid] as Set).findAll { uids.contains(it) }.each { String uid ->
                    CalendarEvent event = fromGoogleEvent(row, calendar.name, timezone)
                    CalendarEvent prior = matches.put(uid, event)
                    if (prior != null) {
                        if (prior.id != event.id || prior.calendarName != event.calendarName) {
                            throw new GoogleCalendarGatewayException('UID_COLLISION',
                                "Google Calendar iCalUID collision across configured calendars: ${uid}")
                        }
                        ProjectionMetadata.requireResourceUnchanged(prior, event)
                    }
                }
            }
        }
        Collections.unmodifiableMap(matches)
    }

    @Override
    CalendarEvent findEventByUid(String uid) {
        List<CalendarEvent> matches = findIdentityResources(uid)
        if (matches.size() > 1) {
            throw new GoogleCalendarGatewayException('UID_COLLISION',
                "Google Calendar iCalUID collision across configured calendars: ${uid}")
        }
        matches ? matches[0] : null
    }

    private List<CalendarEvent> findIdentityResources(String uid) {
        if (!uid) throw new IllegalArgumentException('event iCalUID is required')
        // A provider event can legitimately match both the iCalUID collision
        // query and the private planner-UID query; count it once.
        Map<String, CalendarEvent> matchesByProviderId = new LinkedHashMap<>()
        calendars.each { CalendarMapping calendar ->
            // Google Event.iCalUID is server-generated/read-only.  Retain the
            // provider-level iCalUID query as a global collision barrier, then
            // resolve the planner's deterministic UID through the writable
            // private extended property carried on planner-owned events.
            readAllPages(calendar, [iCalUID: uid], maxPagesPerCalendar, maxEventsPerCalendar, 'identity_icaluid_list').each { Map resource ->
                CalendarEvent event = fromGoogleEvent(resource, calendar.name, timezone)
                if (resource.iCalUID?.toString() != uid) {
                    throw new GoogleCalendarGatewayException('MALFORMED_RESPONSE',
                        'Google Calendar iCalUID lookup returned a mismatched event')
                }
                matchesByProviderId["${calendar.id}\u0000${event.id}"] = event
            }
            readAllPages(calendar, [privateExtendedProperty: "plannerUid=${uid}"], maxPagesPerCalendar, maxEventsPerCalendar, 'identity_planneruid_list').each { Map resource ->
                CalendarEvent event = fromGoogleEvent(resource, calendar.name, timezone)
                String storedPlannerUid = resource.extendedProperties instanceof Map &&
                    (resource.extendedProperties as Map).private instanceof Map
                    ? ((resource.extendedProperties as Map).private as Map).plannerUid?.toString() : null
                if (storedPlannerUid != uid) {
                    throw new GoogleCalendarGatewayException('MALFORMED_RESPONSE',
                        'Google Calendar planner UID lookup returned a mismatched event')
                }
                matchesByProviderId["${calendar.id}\u0000${event.id}"] = CalendarEvent.builder().id(event.id).uid(uid).title(event.title)
                    .description(event.description).calendarName(event.calendarName).start(event.start)
                    .end(event.end).lastModified(event.lastModified).etag(event.etag)
                    .allDay(event.allDay).transparent(event.transparent).build()
            }
        }
        new ArrayList<>(matchesByProviderId.values())
    }

    @Override
    void upsertEvent(CalendarEvent event) {
        requireOwnedIncoming(event)
        if (managedCalendarName == null) {
            throw new IllegalStateException('routed writes require an exact-resource projection operation')
        }
        CalendarEvent existing = findEventByUid(event.uid)
        if (existing != null) {
            requireOwnedExisting(existing, ManagedEventIds.extractBlockId(event.description))
        }
        Map body = toGoogleEvent(event, timezone)
        CalendarMapping destination = calendars.find { it.name == event.calendarName }
        String path = existing == null ? eventsPath(destination.id) :
            eventsPath(destination.id) + '/' + segment(existing.id)
        String expectedEtag = event.etag ?: existing?.etag
        Map headers = expectedEtag ? ['If-Match': expectedEtag] : [:]
        GatewayResponse response = send(existing == null ? 'POST' : 'PUT', path, [:],
            JsonOutput.toJson(body).getBytes(StandardCharsets.UTF_8), true, headers,
            existing == null ? 'event_create' : 'event_update')
        requireSuccess(response, existing == null ? 'create event' : 'update event')
        try {
            Map returned = parseObject(response.body(), true)
            String returnedPlannerUid = returned.extendedProperties instanceof Map &&
                (returned.extendedProperties as Map).private instanceof Map
                ? ((returned.extendedProperties as Map).private as Map).plannerUid?.toString() : null
            if (!returned.id || returnedPlannerUid != event.uid) {
                throw new GoogleCalendarGatewayException('MALFORMED_RESPONSE',
                    'Google Calendar mutation returned an invalid event resource')
            }
        } catch (GoogleCalendarGatewayException e) {
            throw ambiguous(e)
        }
    }

    @Override
    void deleteOwnedEvent(String eventUid, String expectedBlockId) {
        if (managedCalendarName == null) throw new IllegalStateException('routed deletion requires an exact-resource projection operation')
        if (!eventUid || !expectedBlockId) {
            throw new IllegalArgumentException('event iCalUID and expected block id are required')
        }
        CalendarEvent live = findEventByUid(eventUid)
        if (live == null) throw new IllegalStateException("Cannot delete missing event uid=${eventUid}")
        requireOwnedExisting(live, expectedBlockId)
        CalendarMapping destination = calendars.find { it.name == live.calendarName }
        GatewayResponse response = send('DELETE', eventsPath(destination.id) + '/' + segment(live.id),
            [:], null, true, [:], 'event_delete')
        requireSuccess(response, 'delete event')
    }

    @Override
    List<Map> inventoryLegacyResources() {
        managedCalendarNames.collectMany { String destination ->
            CalendarMapping mapping = requireManagedDestination(destination)
            // Do not expand or time-bound: retain full, restorable resources and visible exclusions.
            readAllPages(mapping, [showDeleted: 'false'], maxPagesPerCalendar, maxEventsPerCalendar, 'events_range_list').collect { migrationResource(destination, it) }
        }
    }

    void verifyMigrationProjections(List<CalendarEvent> expected, List<CalendarEvent> absent = []) {
        def uids = expected.collectEntries { [(it.uid): it] }
        if (uids.size() != expected.size()) throw new IllegalStateException('duplicate projection baseline')
        def byCalendar = (expected + absent).groupBy { requireManagedDestination(it.calendarName).id }
        Set<String> seen = [] as Set
        def mappings = calendars.unique(false) { it.id }
        int completed = 0
        LOG.info("Calendar parity: scanning ${mappings.size()} calendars for ${expected.size()} projections".toString())
        mappings.each { CalendarMapping mapping ->
            def byId = (byCalendar[mapping.id] ?: []).collectEntries { [(it.id): it] }
            // A release audit must cover old events too: duplicates can be outside any planning window.
            readAllPages(mapping, [showDeleted: 'false', fields:
                'nextPageToken,items(id,iCalUID,status,extendedProperties/private/plannerUid,summary,description,start,end,transparency,updated,etag)'],
                Math.max(maxPagesPerCalendar, 200), Math.max(maxEventsPerCalendar, 50_000), 'events_range_list').each { Map row ->
                if (row.status == 'cancelled') return
                CalendarEvent exact = byId[row.id]
                if (exact != null && absent.contains(exact)) throw new IllegalStateException('retired/cancelled resource blocks planning release')
                Set<String> matches = ([row.iCalUID, managedUid(row)] as Set).findAll { uids.containsKey(it) } as Set<String>
                if (exact != null) {
                    ProjectionMetadata.requireUnchanged(exact, fromGoogleEvent(row, exact.calendarName, timezone))
                    if (matches != ([exact.uid] as Set) || !seen.add(exact.uid)) throw new IllegalStateException('duplicate planner identity blocks migration parity')
                } else if (matches || (calendars.any { it.id == mapping.id && managedCalendarNames.contains(it.name) } &&
                    (ManagedEventIds.isPlannerUid(managedUid(row)) || ManagedEventIds.hasOwnershipMarker(row.description?.toString())))) {
                    throw new IllegalStateException('unexplained planner projection/duplicate blocks migration parity')
                }
            }
            completed++
            LOG.info("Calendar parity: ${completed}/${mappings.size()} calendars scanned; ${seen.size()}/${expected.size()} projections verified".toString())
        }
        if (seen != uids.keySet()) throw new IllegalStateException('projection missing from live calendar parity')
    }

    @Override
    void requireMigrationIdentitiesAbsent(List<Map> reviewed, Set<String> replacementUids) {
        if (!reviewed && !replacementUids) return
        Set<String> uids = reviewed*.uid as Set<String>
        Map<String, Set<String>> idsByCalendar = reviewed.groupBy { it.destination }.collectEntries { destination, rows ->
            [(requireManagedDestination(destination.toString()).id): rows*.id as Set<String>]
        }
        calendars.unique(false) { it.id }.each { CalendarMapping mapping ->
            readAllPages(mapping, [showDeleted: 'false', fields: 'nextPageToken,items(id,iCalUID,status,extendedProperties/private/plannerUid)'],
                maxPagesPerCalendar, maxEventsPerCalendar, 'events_range_list').each { Map row ->
                if (row.status == 'cancelled') return
                if (idsByCalendar[mapping.id]?.contains(row.id) || uids.contains(row.iCalUID) || uids.contains(managedUid(row))) {
                    throw new IllegalStateException('approved legacy deletion not verified absent; reconstruction/planning held')
                }
                if (replacementUids.contains(row.iCalUID) || replacementUids.contains(managedUid(row))) {
                    throw new IllegalStateException('preexisting planner identity requires separate reconciliation')
                }
            }
        }
    }

    @Override
    Map readLegacyResource(String destination, String id) {
        CalendarMapping mapping = requireManagedDestination(destination)
        if (!id) throw new IllegalArgumentException('exact legacy resource ID required')
        GatewayResponse response = sendReadWithRetry(eventsPath(mapping.id) + '/' + segment(id), [:], 'event_get')
        if (response.statusCode() in [404, 410]) return null
        requireSuccess(response, 'read legacy resource')
        Map payload = parseObject(response.body(), false)
        if (payload.id != id) throw malformed('legacy exact read returned another resource')
        payload.status == 'cancelled' ? null : migrationResource(destination, payload)
    }

    @Override
    void deleteLegacyResource(String destination, String id, LegacyMigrationPermit permit) {
        if (permit?.action != 'delete') throw new IllegalArgumentException('legacy deletion capability required')
        Map expected = permit.resource(destination, id)
        permit.requireUnchanged(expected, readLegacyResource(destination, id))
        CalendarMapping mapping = requireManagedDestination(destination)
        requireSuccess(send('DELETE', eventsPath(mapping.id) + '/' + segment(id), [:], null, true,
            ['If-Match': expected.etag.toString()], 'event_delete'), 'delete reviewed legacy resource')
    }

    @Override
    Map restoreLegacyResource(String destination, String id, LegacyMigrationPermit permit) {
        if (permit?.action != 'restore') throw new IllegalArgumentException('legacy restoration capability required')
        Map expected = permit.resource(destination, id)
        if (!expected.restorable) throw new IllegalStateException('resource has no verified restoration format')
        CalendarMapping mapping = requireManagedDestination(destination)
        Map body = googleRestorePayload(expected.payload as Map)
        Map properties = new LinkedHashMap(body.extendedProperties ?: [:])
        properties.private = new LinkedHashMap(properties.private ?: [:]) + [todoistMigrationRestore: permit.manifestHash]
        body.extendedProperties = properties
        List<Map> existing = readAllPages(mapping, [iCalUID: expected.uid, showDeleted: 'false'],
            maxPagesPerCalendar, maxEventsPerCalendar, 'identity_icaluid_list')
        if (existing.size() > 1 || (existing && googleRestorePayload(existing[0]) != body)) {
            throw new IllegalStateException('legacy restore identity changed/collided; preserve human resource')
        }
        CalendarEvent identity = findEventByUid(expected.uid.toString())
        if (identity != null && (!existing || identity.calendarName != destination || identity.id != existing[0].id)) {
            throw new IllegalStateException('legacy restore UID exists in another configured calendar')
        }
        if (!existing) {
            // Import creates a private copy. Never supply both id and iCalUID (Google's contract).
            GatewayResponse response = send('POST', eventsPath(mapping.id) + '/import',
                [conferenceDataVersion: '1', supportsAttachments: 'true', eventLabelVersion: body.eventLabelId ? '1' : '0'],
                JsonOutput.toJson(body).getBytes(StandardCharsets.UTF_8), true, [:], 'event_import')
            requireSuccess(response, 'restore private legacy copy')
            existing = readAllPages(mapping, [iCalUID: expected.uid, showDeleted: 'false'],
                maxPagesPerCalendar, maxEventsPerCalendar, 'identity_icaluid_list')
        }
        if (existing.size() != 1 || googleRestorePayload(existing[0]) != body || !existing[0].etag) {
            throw new IllegalStateException('legacy restore readback mismatch; reconcile before retry')
        }
        migrationResource(destination, existing[0])
    }

    private Map migrationResource(String destination, Map payload) {
        Map event = null
        try { event = ProjectionMetadata.eventMap(fromGoogleEvent(payload, destination, timezone)) }
        catch (RuntimeException ignored) { /* Export unsupported resources intact, never authorize their deletion. */ }
        [destination: destination, id: payload.id, uid: payload.iCalUID, etag: payload.etag,
            payload: payload, event: event,
            restorable: event != null && (!payload.eventType || payload.eventType == 'default') &&
                !payload.recurrence && !payload.recurringEventId && !!payload.iCalUID]
    }

    private static Map googleRestorePayload(Map payload) {
        Set<String> writable = ['iCalUID', 'start', 'end', 'anyoneCanAddSelf', 'attachments', 'attendees',
            'attendeesOmitted', 'colorId', 'conferenceData', 'description', 'endTimeUnspecified',
            'extendedProperties', 'gadget', 'guestsCanInviteOthers', 'guestsCanModify', 'guestsCanSeeOtherGuests',
            'location', 'organizer', 'reminders', 'sequence', 'source', 'status', 'summary', 'transparency', 'visibility',
            'eventLabelId'] as Set
        payload.findAll { key, value -> writable.contains(key) }
    }

    @Override
    String projectionTitle(String destination, String title) {
        requireManagedDestination(destination).prefix + title
    }

    @Override
    String projectionResourceId(String destination, String uid) {
        requireManagedDestination(destination)
        if (!ManagedEventIds.isPlannerUid(uid)) throw new IllegalArgumentException('planner UID is required')
        java.security.MessageDigest.getInstance('SHA-256')
            .digest((destination + '\u0000' + uid).getBytes(StandardCharsets.UTF_8)).encodeHex().toString()
    }

    @Override
    String newProjectionResourceId(String destination, String uid) {
        // Google retains cancelled IDs. Logical UID is stable; each resource lifetime is new.
        projectionResourceId(destination, uid) + UUID.randomUUID().toString().replace('-', '')
    }

    @Override
    CalendarEvent readResource(String destination, String resourceId) {
        CalendarMapping mapping = requireManagedDestination(destination)
        if (!resourceId) throw new IllegalArgumentException('exact Google resource ID is required')
        GatewayResponse response = sendReadWithRetry(eventsPath(mapping.id) + '/' + segment(resourceId), [:], 'event_get')
        if (response.statusCode() == 404 || response.statusCode() == 410) return null
        requireSuccess(response, 'read exact projection')
        Map resource = parseObject(response.body(), false)
        if (resource.id != resourceId) throw malformed('exact Google read returned a different resource')
        if (resource.status == 'cancelled') return null
        fromGoogleEvent(resource, destination, timezone)
    }

    @Override
    CalendarEvent createProjection(CalendarEvent target) {
        createProjectionResource(target, null)
    }

    @Override
    CalendarEvent createReplacement(CalendarEvent target, ProjectionReplacementPermit permit) {
        if (permit == null) throw new IllegalArgumentException('replacement permit is required')
        createProjectionResource(target, permit)
    }

    @Override
    CalendarEvent verifyReplacement(CalendarEvent target, ProjectionReplacementPermit permit) {
        requireOwnedIncoming(target)
        if (permit == null) throw new IllegalArgumentException('replacement permit is required')
        permit.validate(target, findIdentityResources(target.uid))
        verifyProjectionWrite(target)
    }

    private CalendarEvent createProjectionResource(CalendarEvent target, ProjectionReplacementPermit permit) {
        requireOwnedIncoming(target)
        ProjectionMetadata.read(target)
        String prefix = projectionResourceId(target.calendarName, target.uid)
        if (target.id != prefix && !(target.id ==~ (java.util.regex.Pattern.quote(prefix) + '[a-f0-9]{32}'))) {
            throw new IllegalArgumentException('projection create requires a UID-bound provider resource lifetime')
        }
        List<CalendarEvent> collisions = findIdentityResources(target.uid)
        if (permit != null) permit.validate(target, collisions)
        if ((permit == null && collisions) || readResource(target.calendarName, target.id) != null) {
            throw new IllegalStateException('projection identity already exists; reconcile before create')
        }
        Map body = toGoogleEvent(target, timezone)
        body.id = target.id
        CalendarMapping mapping = requireManagedDestination(target.calendarName)
        GatewayResponse response = send('POST', eventsPath(mapping.id), [:],
            JsonOutput.toJson(body).getBytes(StandardCharsets.UTF_8), true, [:], 'event_create')
        requireSuccess(response, 'create exact projection')
        verifyProjectionWrite(target)
    }

    @Override
    CalendarEvent replaceProjection(CalendarEvent expected, CalendarEvent target) {
        requireOwnedIncoming(target)
        ProjectionMetadata next = ProjectionMetadata.read(target)
        ProjectionMetadata prior = ProjectionMetadata.read(expected)
        if (target.id != expected.id || target.uid != expected.uid || target.calendarName != expected.calendarName ||
            next.value.historical != prior.value.historical ||
            next.value.revision != prior.value.revision + 1 ||
            next.value.members*.occurrenceKey != prior.value.members*.occurrenceKey) {
            throw new IllegalArgumentException('in-place projection updates must preserve identity/membership and advance one revision')
        }
        ProjectionMetadata.requireUnchanged(expected, readResource(expected.calendarName, expected.id))
        CalendarMapping mapping = requireManagedDestination(target.calendarName)
        Map body = toGoogleEvent(target, timezone)
        if (expected.allDay != target.allDay) {
            // PATCH retains omitted nested fields; explicitly remove the old representation.
            [body.start, body.end].each { Map time ->
                if (target.allDay) { time.dateTime = null; time.timeZone = null }
                else time.date = null
            }
        }
        GatewayResponse response = send('PATCH', eventsPath(mapping.id) + '/' + segment(expected.id), [:],
            JsonOutput.toJson(body).getBytes(StandardCharsets.UTF_8), true,
            ['If-Match': expected.etag], 'event_update')
        requireSuccess(response, 'replace exact projection')
        verifyProjectionWrite(target)
    }

    @Override
    CalendarEvent upgradeSingleProjection(CalendarEvent expected, CalendarEvent target) {
        requireOwnedIncoming(target)
        ProjectionMetadata.requireSingleUpgrade(expected, target)
        ProjectionMetadata.requireResourceUnchanged(expected, readResource(expected.calendarName, expected.id))
        ProjectionMetadata.requireResourceUnchanged(expected, findEventByUid(expected.uid))
        CalendarMapping mapping = requireManagedDestination(target.calendarName)
        GatewayResponse response = send('PATCH', eventsPath(mapping.id) + '/' + segment(expected.id), [:],
            JsonOutput.toJson(toGoogleEvent(target, timezone)).getBytes(StandardCharsets.UTF_8), true,
            ['If-Match': expected.etag], 'event_update')
        requireSuccess(response, 'upgrade exact single projection')
        verifyProjectionWrite(target)
    }

    @Override
    void retireProjection(CalendarEvent expected) {
        requireOwnedIncoming(expected)
        ProjectionMetadata.requireUnchanged(expected, readResource(expected.calendarName, expected.id))
        CalendarMapping mapping = requireManagedDestination(expected.calendarName)
        GatewayResponse response = send('DELETE', eventsPath(mapping.id) + '/' + segment(expected.id), [:], null, true,
            ['If-Match': expected.etag], 'event_delete')
        requireSuccess(response, 'retire exact projection')
        if (readResource(expected.calendarName, expected.id) != null) {
            throw new GoogleCalendarGatewayException('AMBIGUOUS_WRITE', 'projection retirement was not verified absent')
        }
    }

    private CalendarEvent verifyProjectionWrite(CalendarEvent target) {
        try {
            CalendarEvent live = readResource(target.calendarName, target.id)
            if (live == null || !live.etag || live.uid != target.uid || live.start != target.start || live.end != target.end ||
                live.allDay != target.allDay || live.transparent != target.transparent || live.title != target.title || live.description != target.description) {
                throw new IllegalStateException('projection postconditions differ')
            }
            ProjectionMetadata.read(live)
            live
        } catch (Exception e) { throw ambiguous(e) }
    }

    private CalendarMapping requireManagedDestination(String name) {
        if (!managedCalendarNames.contains(name)) throw new IllegalStateException('destination is not explicitly managed')
        calendars.find { it.name == name }
    }

    private List<Map> readAllPages(CalendarMapping calendar, Map baseQuery,
                                   int pageLimit = maxPagesPerCalendar, int eventLimit = maxEventsPerCalendar,
                                   String operation = 'events_range_list', Closure rowConsumer = null) {
        List<Map> rows = []
        int rowCount = 0
        String pageToken = null
        Set<String> seenTokens = new HashSet<>()
        for (int page = 0; page < pageLimit; page++) {
            Map query = new LinkedHashMap(baseQuery)
            query.maxResults = maxResultsPerPage.toString()
            if (pageToken) query.pageToken = pageToken
            GatewayResponse response = sendReadWithRetry(eventsPath(calendar.id), query, operation, pageToken ? 'continuation' : 'initial')
            requireSuccess(response, "list events for ${calendar.name}")
            Map parsed = parseObject(response.body(), false)
            if (!(parsed.items instanceof List) && parsed.containsKey('items')) {
                throw malformed('Google Calendar event list items must be an array')
            }
            if (operation == 'proposal_identity_census') {
                def token = parsed.containsKey('nextPageToken') ? parsed.nextPageToken : parsed.nextSyncToken
                if (!(token instanceof String) || token.isBlank()) {
                    throw malformed('Google Calendar census omitted a valid continuation or final token')
                }
            }
            List items = parsed.items instanceof List ? parsed.items as List : []
            if (rowCount + items.size() > eventLimit) {
                throw new GoogleCalendarGatewayException('RESULT_LIMIT',
                    "Google Calendar ${calendar.name} exceeded the configured event result bound")
            }
            rowCount += items.size()
            items.each { item ->
                if (!(item instanceof Map)) throw malformed('Google Calendar event item must be an object')
                if (rowConsumer != null) rowConsumer.call(item as Map)
                else rows << new LinkedHashMap(item as Map)
            }
            String next = parsed.nextPageToken?.toString()
            if (!next) return rows
            if (!seenTokens.add(next)) {
                throw new GoogleCalendarGatewayException('PAGINATION_LIMIT',
                    "Google Calendar ${calendar.name} repeated a page token")
            }
            pageToken = next
        }
        throw new GoogleCalendarGatewayException('PAGINATION_LIMIT',
            "Google Calendar ${calendar.name} exceeded the configured page bound")
    }

    private GatewayResponse sendReadWithRetry(String path, Map query, String operation = 'events_range_list',
                                              String pageKind = 'none') {
        String logical = UUID.randomUUID().toString()
        for (int attempt = 1; attempt <= readAttempts; attempt++) {
            String problem
            HttpDispatchObserver observer = null
            boolean willRetryTimeout = attempt < readAttempts
            try {
                GatewayResponse response = send('GET', path, query, null, false, [:], operation, pageKind, attempt > 1, logical, willRetryTimeout)
                observer = response.observer
                String reason = response.rateLimitReason()
                boolean terminal = attempt == readAttempts || !(response.statusCode() == 429 || response.statusCode() >= 500 || reason)
                if (terminal) {
                    if (attempt == readAttempts && (response.statusCode() == 429 || reason)) observer?.exhausted()
                    if (response.statusCode() >= 200 && response.statusCode() < 300) observer?.success(response.statusCode())
                    else observer?.failure(response.statusCode(), HttpDispatchObserver.classifyStatus(response.statusCode(), reason))
                    return response
                }
                // The response established a shared deadline, including after the last
                // permitted attempt. The next dispatch waits there instead of sleeping twice.
                if (response.statusCode() == 429 || reason) continue
                problem = "HTTP ${response.statusCode()}${reason ? ' (' + reason + ')' : ''}"
            } catch (GoogleCalendarGatewayException e) {
                if (e.classification != 'TIMEOUT' || attempt == readAttempts) throw e
                problem = 'timed out'
            }
            long delay = Math.min(30_000L, (1_000L << (attempt - 1)) + ThreadLocalRandom.current().nextLong(1_000L))
            String readKind = path.endsWith('/events') ? 'event list' : 'event read'
            LOG.warn("Google Calendar ${readKind} ${problem}; retry ${attempt + 1}/${readAttempts} in ${delay} ms".toString())
            long started = System.nanoTime()
            try {
                Thread.sleep(delay)
                observer?.backoff('http', delay, Math.max(0L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)))
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt()
                observer?.backoff('http', delay, Math.max(0L, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)))
                observer?.transport(e)
                throw new GoogleCalendarGatewayException('INTERRUPTED', 'Google Calendar read retry was interrupted', e)
            }
        }
    }

    private GatewayResponse send(String method, String path, Map query, byte[] body, boolean mutation,
                                 Map<String, String> headers = [:], String operation = null,
                                 String pageKind = 'none', boolean retry = false, String logical = null,
                                 boolean deferTimeout = false) {
        String token
        HttpDispatchObserver observer = null
        try {
            Map cooldown = awaitCooldown()
            // Acquire credentials after waiting: a long Retry-After may outlive an access token.
            try { token = accessTokenSupplier.get() }
            catch (Exception e) {
                HttpDispatchObserver.notePreDispatch('google_calendar')
                throw new GoogleCalendarGatewayException('AUTHENTICATION',
                    'Google Calendar credential could not be obtained', e)
            }
            if (!token?.trim()) {
                HttpDispatchObserver.notePreDispatch('google_calendar')
                throw new GoogleCalendarGatewayException('AUTHENTICATION',
                    'Google Calendar credential is unavailable')
            }
            observer = HttpDispatchObserver.begin('google_calendar', operation ?: operationFor(method, path),
                pageKind, retry, logical, clock)
            if (cooldown.scheduled > 0L) observer.backoff('http', cooldown.scheduled as long, cooldown.elapsed as long)
            URI uri = resolve(path, query)
            def builder = HttpRequest.newBuilder(uri).timeout(timeout)
                .header('Authorization', "Bearer ${token.trim()}")
                .header('Accept', 'application/json')
            headers.each { String name, String value -> builder.header(name, value) }
            if (body != null) {
                builder.header('Content-Type', 'application/json; charset=UTF-8')
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(body))
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody())
            }
            HttpResponse<InputStream> raw = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
            if (raw.statusCode() == 429) observeRateLimit(raw.statusCode(), null, raw.headers())
            String content = readBounded(raw.body())
            GatewayResponse response = new GatewayResponse(raw.statusCode(), content, observer)
            String reason = response.rateLimitReason()
            if (raw.statusCode() != 429) observeRateLimit(raw.statusCode(), reason, raw.headers())
            observer?.headers(raw.statusCode(), raw.headers(), reason ? content : null)
            boolean retryable = !mutation && (raw.statusCode() == 429 || raw.statusCode() >= 500 || reason)
            if (!retryable) {
                if (raw.statusCode() >= 200 && raw.statusCode() < 300) observer?.success(raw.statusCode())
                else observer?.failure(raw.statusCode(), HttpDispatchObserver.classifyStatus(raw.statusCode(), reason))
            }
            return response
        } catch (InterruptedException e) {
            observer?.transport(e)
            Thread.currentThread().interrupt()
            if (mutation) throw ambiguous(e)
            throw new GoogleCalendarGatewayException('INTERRUPTED', 'Google Calendar request was interrupted', e)
        } catch (GoogleCalendarGatewayException e) {
            if (e.classification in ['CONTENT_LIMIT', 'MALFORMED_RESPONSE']) observer?.processing(0)
            if (mutation && e.classification in ['CONTENT_LIMIT', 'MALFORMED_RESPONSE']) throw ambiguous(e)
            throw e
        } catch (Exception e) {
            boolean retryableTimeout = deferTimeout && e instanceof HttpTimeoutException
            if (!retryableTimeout) observer?.transport(e)
            if (mutation) throw ambiguous(e)
            String classification = e instanceof HttpTimeoutException ? 'TIMEOUT' : 'TRANSPORT'
            throw new GoogleCalendarGatewayException(classification, 'Google Calendar request failed', e)
        } finally {
            token = null
        }
    }

    /** One cooldown for all reads and writes sharing this production Google gateway. */
    private void observeRateLimit(int status, String reason, java.net.http.HttpHeaders headers) {
        Long cooldownMillis = null
        synchronized (cooldownLock) {
            Instant now = clock.get()
            if (status == 429 || reason != null) {
                rateLimitStreak = Math.min(rateLimitStreak + 1, 7)
                long fallback = Math.min(60_000L, (1000L << (rateLimitStreak - 1)) + ThreadLocalRandom.current().nextLong(1000L))
                Long seconds = RetryAfter.parseSeconds(headers.map(), now)
                long delay = Math.max(fallback, seconds == null ? 0L : seconds * 1000L)
                Instant next = now.plusMillis(delay)
                if (next.isAfter(retryAt)) retryAt = next
                cooldownMillis = Duration.between(now, retryAt).toMillis()
            } else if (status >= 200 && status < 300 && !now.isBefore(retryAt)) {
                rateLimitStreak = 0
            }
        }
        if (cooldownMillis != null) {
            LOG.warn("Google Calendar rate limit HTTP ${status}${reason ? ' (' + reason + ')' : ''}; shared cooldown ${cooldownMillis} ms".toString())
        }
    }

    private Map awaitCooldown() {
        long scheduled = 0L, elapsed = 0L
        while (true) {
            long delay
            synchronized (cooldownLock) {
                Instant now = clock.get()
                delay = now.isBefore(retryAt) ? Math.max(1L, Duration.between(now, retryAt).toMillis()) : 0L
            }
            if (delay == 0L) return [scheduled: scheduled, elapsed: elapsed]
            Instant before = clock.get()
            // Never sleep holding the monitor: another in-flight response may extend it.
            sleeper.call(delay)
            scheduled += delay
            elapsed += Math.max(0L, Duration.between(before, clock.get()).toMillis())
        }
    }

    private static String operationFor(String method, String path) {
        if (path?.endsWith('/import')) return 'event_import'
        if (path?.contains('/calendars') && !path?.contains('/events')) return method == 'POST' ? 'calendar_create' : 'calendar_list'
        if (method == 'POST') return 'event_create'
        if (method == 'DELETE') return 'event_delete'
        if (method in ['PUT', 'PATCH']) return 'event_update'
        path?.endsWith('/events') ? 'events_range_list' : 'event_get'
    }

    private String readBounded(InputStream input) {
        if (input == null) return ''
        input.withCloseable { InputStream stream ->
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(maxResponseBytes, 8192L))
            byte[] buffer = new byte[8192]
            long total = 0
            int count
            while ((count = stream.read(buffer)) != -1) {
                total += count
                if (total > maxResponseBytes) {
                    throw new GoogleCalendarGatewayException('CONTENT_LIMIT',
                        'Google Calendar response exceeded the configured byte bound')
                }
                out.write(buffer, 0, count)
            }
            out.toString(StandardCharsets.UTF_8)
        }
    }

    private Map parseObject(String body, boolean mutationResponse) {
        try {
            def parsed = new JsonSlurper().parseText(body ?: '')
            if (!(parsed instanceof Map)) throw new IllegalArgumentException('root')
            return parsed as Map
        } catch (GoogleCalendarGatewayException e) {
            throw e
        } catch (Exception e) {
            throw malformed(mutationResponse ? 'Google Calendar mutation returned malformed JSON' :
                'Google Calendar returned malformed JSON', e)
        }
    }

    private void requireSuccess(GatewayResponse response, String operation) {
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String reason = response.rateLimitReason()
            String classification = reason ? 'RATE_LIMIT' : (exceptionClassifier.apply(response.statusCode()) ?: 'HTTP_STATUS')
            throw new GoogleCalendarGatewayException(classification,
                "Google Calendar ${operation} failed with HTTP ${response.statusCode()}${reason ? ' (' + reason + ')' : ''}")
        }
    }

    private void requireOwnedIncoming(CalendarEvent event) {
        if (event == null) throw new IllegalArgumentException('event is required')
        if (!managedCalendarNames.contains(event.calendarName)) {
            throw new IllegalStateException("Refusing Google Calendar write outside managed calendar '${managedCalendarName}'")
        }
        String blockId = ManagedEventIds.extractBlockId(event.description)
        if (!ManagedEventIds.isOwned(event, event.calendarName) || !blockId) {
            throw new IllegalStateException('Refusing Google Calendar write without planner UID, ownership, and block metadata')
        }
    }

    private void requireOwnedExisting(CalendarEvent existing, String expectedBlockId) {
        if (!managedCalendarNames.contains(existing?.calendarName) || !ManagedEventIds.isOwned(existing, existing?.calendarName)) {
            throw new IllegalStateException("Refusing Google Calendar mutation of external or unowned event uid=${existing?.uid}")
        }
        if (!expectedBlockId || !ManagedEventIds.descriptionHasBlockId(existing.description, expectedBlockId)) {
            throw new IllegalStateException("Refusing Google Calendar mutation after block metadata mismatch uid=${existing.uid}")
        }
    }

    private Supplier<String> tokenSupplier(Map options) {
        if (options.accessTokenSupplier instanceof Supplier) return options.accessTokenSupplier as Supplier<String>
        if (options.accessTokenSupplier instanceof Closure) {
            Closure supplied = options.accessTokenSupplier as Closure
            return ({ supplied.call()?.toString() } as Supplier<String>)
        }
        if (options.credentialService instanceof GoogleOAuthCredentialService) {
            GoogleOAuthCredentialService service = options.credentialService as GoogleOAuthCredentialService
            return ({ service.accessToken() } as Supplier<String>)
        }
        GoogleOAuthCredentialService[] holder = new GoogleOAuthCredentialService[1]
        ({ ->
            synchronized (holder) {
                if (holder[0] == null) {
                    holder[0] = new GoogleOAuthCredentialService(
                        new GoogleOAuthClientMaterialLoader().load(config.oauthClientSecretFile),
                        new PrivateFileGoogleOAuthTokenStore(config.tokenStoreDir), GoogleOAuthScopes.EVENTS,
                        config.accountEmail, clock, new NetHttpTransport())
                }
            }
            holder[0].accessToken()
        } as Supplier<String>)
    }

    static CalendarEvent fromGoogleEvent(Map resource, String calendarName, ZoneId defaultZone) {
        try {
            String id = resource.id?.toString()
            String uid = managedUid(resource)
            if (!id || !uid || !(resource.start instanceof Map) || !(resource.end instanceof Map)) {
                throw new IllegalArgumentException('required fields')
            }
            Map startValue = resource.start as Map
            Map endValue = resource.end as Map
            boolean allDay = startValue.date != null
            if (allDay != (endValue.date != null)) throw new IllegalArgumentException('mixed date forms')
            Instant start = allDay ? LocalDate.parse(startValue.date.toString()).atStartOfDay(defaultZone).toInstant() :
                eventInstant(startValue, defaultZone)
            Instant end = allDay ? LocalDate.parse(endValue.date.toString()).atStartOfDay(defaultZone).toInstant() :
                eventInstant(endValue, defaultZone)
            Instant updated = resource.updated == null ? null : Instant.parse(resource.updated.toString())
            CalendarEvent.builder().id(id).uid(uid).title(resource.summary?.toString() ?: '')
                .description(resource.description?.toString()).calendarName(calendarName)
                .start(start).end(end).lastModified(updated).etag(resource.etag?.toString())
                .allDay(allDay).transparent(resource.transparency == 'transparent').build()
        } catch (GoogleCalendarGatewayException e) {
            throw e
        } catch (Exception e) {
            throw malformed('Google Calendar returned an invalid event resource', e)
        }
    }

    private static String managedUid(Map resource) {
        Map extended = resource.extendedProperties instanceof Map ? resource.extendedProperties as Map : null
        Map privateFields = extended?.private instanceof Map ? extended.private as Map : null
        privateFields?.plannerUid?.toString() ?: resource.iCalUID?.toString()
    }

    static Map toGoogleEvent(CalendarEvent event, ZoneId zone) {
        String blockId = ManagedEventIds.extractBlockId(event.description)
        Map start = event.allDay ? [date: event.start.atZone(zone).toLocalDate().toString()] :
            [dateTime: event.start.toString(), timeZone: zone.id]
        Map end = event.allDay ? [date: event.end.atZone(zone).toLocalDate().toString()] :
            [dateTime: event.end.toString(), timeZone: zone.id]
        [summary: event.title, description: event.description,
         start: start, end: end, transparency: event.transparent ? 'transparent' : 'opaque',
         extendedProperties: [private: [todoistPlannerManaged: '1', plannerUid: event.uid, blockId: blockId]]]
    }

    private static Instant eventInstant(Map value, ZoneId defaultZone) {
        String raw = value.dateTime?.toString()
        if (!raw) throw new IllegalArgumentException('dateTime')
        try { return OffsetDateTime.parse(raw).toInstant() }
        catch (Exception ignored) {
            ZoneId zone = value.timeZone ? ZoneId.of(value.timeZone.toString()) : defaultZone
            return LocalDateTime.parse(raw).atZone(zone).toInstant()
        }
    }

    private URI resolve(String path, Map query) {
        String base = baseUri.toString().replaceAll('/+$', '')
        String encodedQuery = query.collect { key, value -> "${queryValue(key.toString())}=${queryValue(value.toString())}" }.join('&')
        URI.create(base + path + (encodedQuery ? '?' + encodedQuery : ''))
    }

    private static String eventsPath(String calendarId) { "/calendars/${segment(calendarId)}/events" }
    private static String segment(String value) { URLEncoder.encode(value, StandardCharsets.UTF_8).replace('+', '%20') }
    private static String queryValue(String value) { URLEncoder.encode(value, StandardCharsets.UTF_8) }
    private static int integerOption(Map options, String key, int defaultValue) {
        options[key] != null ? options[key] as int : defaultValue
    }

    private static URI validateBaseUri(URI uri, boolean allowHttp) {
        String scheme = uri.scheme?.toLowerCase(Locale.ROOT)
        if (!uri.host || !(scheme == 'https' || (allowHttp && scheme == 'http')) ||
            uri.userInfo || uri.query || uri.fragment) {
            throw new IllegalArgumentException('Google Calendar base_url must be an absolute HTTPS URL')
        }
        uri
    }

    private static String classifyStatus(int status) {
        if (status == 401) return 'AUTHENTICATION'
        if (status == 403) return 'AUTHORIZATION'
        if (status == 404) return 'NOT_FOUND'
        if (status == 409) return 'CONFLICT'
        if (status == 429) return 'RATE_LIMIT'
        if (status >= 500) return 'SERVER_ERROR'
        'HTTP_STATUS'
    }

    private static GoogleCalendarGatewayException malformed(String message, Throwable cause = null) {
        new GoogleCalendarGatewayException('MALFORMED_RESPONSE', message, cause)
    }

    private static GoogleCalendarGatewayException ambiguous(Throwable cause) {
        new GoogleCalendarGatewayException('AMBIGUOUS_WRITE',
            'Google Calendar mutation outcome is unknown and must be reconciled before retry', cause)
    }

    static final class GoogleCalendarGatewayException extends RuntimeException {
        final String classification
        GoogleCalendarGatewayException(String classification, String message, Throwable cause = null) {
            super(message, cause)
            this.classification = classification
        }
    }

    private static final class CalendarMapping {
        final String name
        final String id
        final String role
        final String prefix
        CalendarMapping(String name, String id, String role, String prefix) {
            this.name = name; this.id = id; this.role = role; this.prefix = prefix
        }
    }

    private static final class GatewayResponse {
        final int status
        final String content
        final HttpDispatchObserver observer
        GatewayResponse(int status, String content, HttpDispatchObserver observer = null) {
            this.status = status; this.content = content; this.observer = observer
        }
        int statusCode() { status }
        String body() { content }

        String rateLimitReason() {
            if (!(status in [403, 429])) return null
            try {
                def errors = new JsonSlurper().parseText(content).error?.errors
                if (errors instanceof List) {
                    return errors.find { it instanceof Map && it.reason in ['rateLimitExceeded', 'userRateLimitExceeded'] }?.reason
                }
            } catch (RuntimeException ignored) {
                // Error payloads are optional. An unknown 403 must not become retryable or count as absence.
            }
            null
        }
    }
}

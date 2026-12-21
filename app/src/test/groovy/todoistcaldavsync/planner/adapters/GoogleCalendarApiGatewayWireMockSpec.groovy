package todoistcaldavsync.planner.adapters

import com.github.tomakehurst.wiremock.WireMockServer
import groovy.json.JsonOutput
import spock.lang.Specification
import todoistcaldavsync.planner.CalendarProviderConfig
import todoistcaldavsync.planner.domain.CalendarEvent
import todoistcaldavsync.planner.domain.ManagedEventIds
import todoistcaldavsync.planner.observability.RunDiagnostics

import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference

import static com.github.tomakehurst.wiremock.client.WireMock.*
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options

class GoogleCalendarApiGatewayWireMockSpec extends Specification {
    WireMockServer server

    def setup() {
        server = new WireMockServer(options().dynamicPort())
        server.start()
    }

    def cleanup() { server.stop() }

    def "bounded event list traverses pages for every configured calendar and preserves names"() {
        given:
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .withQueryParam('timeMin', equalTo('2026-08-14T00:00:00Z'))
            .withQueryParam('timeMax', equalTo('2026-08-16T00:00:00Z'))
            .withQueryParam('singleEvents', equalTo('true'))
            .withQueryParam('orderBy', equalTo('startTime'))
            .withQueryParam('maxResults', equalTo('2'))
            .withQueryParam('pageToken', absent())
            .willReturn(okJson(eventsResponse([timed('provider-a', 'uid-a', 'Timed event',
                '2026-08-14T13:00:00-04:00', '2026-08-14T13:30:00-04:00')], 'next page'))))
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .withQueryParam('pageToken', equalTo('next page'))
            .willReturn(okJson(eventsResponse([allDay('provider-b', 'uid-b', 'All day', '2026-08-15', '2026-08-16')]))))
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/blocker%2Fid/events'))
            .willReturn(okJson(eventsResponse([]))))

        when:
        def events = gateway(maxResultsPerPage: 2).fetchEvents(
            Instant.parse('2026-08-14T00:00:00Z'), Instant.parse('2026-08-16T00:00:00Z'))

        then:
        events*.id == ['provider-a', 'provider-b']
        events*.uid == ['uid-a', 'uid-b']
        events*.calendarName == ['Output', 'Output']
        events*.allDay == [false, true]
        events[0].start == Instant.parse('2026-08-14T17:00:00Z')
        events[1].start == Instant.parse('2026-08-15T04:00:00Z')
        events[1].end == Instant.parse('2026-08-16T04:00:00Z')
        server.verify(3, getRequestedFor(urlPathMatching('/calendar/v3/calendars/.*/events'))
            .withHeader('Authorization', equalTo('Bearer access-token')))
        noMutations()
    }

    def "range reads map updated and etag while preserving events with no updated timestamp"() {
        given:
        Map withUpdated = timed('provider-a', 'uid-a', 'Updated',
            '2026-08-14T13:00:00Z', '2026-08-14T13:30:00Z') +
            [updated: '2026-08-14T12:34:56.789Z', etag: '"etag-a"']
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .willReturn(okJson(eventsResponse([withUpdated,
                timed('provider-b', 'uid-b', 'No timestamp',
                    '2026-08-14T14:00:00Z', '2026-08-14T14:30:00Z')]))))
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/blocker%2Fid/events'))
            .willReturn(okJson(eventsResponse([]))))

        when:
        def events = gateway().fetchEvents(
            Instant.parse('2026-08-14T00:00:00Z'), Instant.parse('2026-08-15T00:00:00Z'))

        then:
        events*.lastModified == [Instant.parse('2026-08-14T12:34:56.789Z'), null]
        events*.etag == ['"etag-a"', null]
    }

    def "initial change read is unfiltered, paginates to final cursor, and filters candidates locally"() {
        given:
        String candidate = 'planner-candidate'
        Map candidateEvent = timed('candidate-id', 'google-generated-uid', 'Moved',
            '2026-08-14T13:00:00Z', '2026-08-14T13:30:00Z') +
            [updated: '2026-08-14T12:34:56Z', etag: '"candidate-etag"',
             extendedProperties: [private: [plannerUid: candidate]]]
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .withQueryParam('singleEvents', equalTo('true'))
            .withQueryParam('maxResults', equalTo('2'))
            .withQueryParam('pageToken', absent())
            .willReturn(okJson(JsonOutput.toJson([items: [candidateEvent,
                timed('ignored-id', 'ignored-uid', 'Ignore',
                    '2026-08-14T15:00:00Z', '2026-08-14T15:30:00Z')], nextPageToken: 'page two']))))
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .withQueryParam('pageToken', equalTo('page two'))
            .willReturn(okJson(JsonOutput.toJson([items: [[id: 'deleted-id', status: 'cancelled']],
                nextSyncToken: 'initial-cursor']))))

        when:
        Map changes = gateway(maxResultsPerPage: 2).readChanges('Output',
            [resourceUids: ['deleted-id': candidate], echo: [kept: true]], [candidate] as Set,
            Instant.parse('2026-08-01T00:00:00Z'), Instant.parse('2026-09-01T00:00:00Z'))

        then:
        changes.events*.id == ['candidate-id']
        changes.events*.uid == [candidate]
        changes.events*.lastModified == [Instant.parse('2026-08-14T12:34:56Z')]
        changes.events*.etag == ['"candidate-etag"']
        changes.deleted == [[id: 'deleted-id', uid: candidate]]
        changes.state.cursor == 'initial-cursor'
        changes.state.resourceUids == ['deleted-id': candidate, 'candidate-id': candidate]
        changes.state.echo == [kept: true]
        server.verify(2, getRequestedFor(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .withQueryParam('syncToken', absent())
            .withQueryParam('timeMin', absent())
            .withQueryParam('timeMax', absent())
            .withQueryParam('updatedMin', absent())
            .withQueryParam('orderBy', absent())
            .withQueryParam('iCalUID', absent())
            .withQueryParam('privateExtendedProperty', absent()))
    }

    def "incremental change read sends only sync options and requires final replacement cursor"() {
        given:
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .withQueryParam('syncToken', equalTo('old cursor'))
            .withQueryParam('singleEvents', equalTo('true'))
            .willReturn(okJson(JsonOutput.toJson([items: [], nextSyncToken: finalToken]))))

        when:
        Map changes = gateway().readChanges('Output', [cursor: 'old cursor'], [] as Set,
            Instant.parse('2026-08-01T00:00:00Z'), Instant.parse('2026-09-01T00:00:00Z'))

        then:
        changes.state.cursor == 'new cursor'
        changes.events.empty
        changes.deleted.empty
        server.verify(1, getRequestedFor(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .withQueryParam('syncToken', equalTo('old cursor'))
            .withQueryParam('timeMin', absent())
            .withQueryParam('timeMax', absent())
            .withQueryParam('updatedMin', absent())
            .withQueryParam('orderBy', absent())
            .withQueryParam('iCalUID', absent())
            .withQueryParam('privateExtendedProperty', absent()))

        where:
        finalToken = 'new cursor'
    }

    def 'routed feed replaces the expanded cursor and retains owned schedule changes and cancellations'() {
        given:
        String path = '/calendar/v3/calendars/output-id/events'
        String uid = ManagedEventIds.uidForBlock('routed-edit')
        Map series = timed('series', 'unrelated', 'Unrelated recurring meeting',
            '2026-08-14T13:00:00Z', '2026-08-14T13:30:00Z') + [recurrence: ['RRULE:FREQ=DAILY']]
        Map moved = timed('owned', uid, 'Moved and resized', '2026-08-14T16:10:00Z', '2026-08-14T16:55:00Z')
        String cutoff = '2026-07-01T04:00:00Z'
        server.stubFor(get(urlPathEqualTo(path)).withQueryParam('singleEvents', equalTo('false'))
            .withQueryParam('syncToken', absent()).withQueryParam('pageToken', absent())
            .withQueryParam('timeMin', equalTo(cutoff))
            .willReturn(okJson(eventsResponse([series, moved], 'more'))))
        server.stubFor(get(urlPathEqualTo(path)).withQueryParam('singleEvents', equalTo('false'))
            .withQueryParam('syncToken', absent()).withQueryParam('pageToken', equalTo('more'))
            .withQueryParam('timeMin', equalTo(cutoff)).inScenario('resume')
            .whenScenarioStateIs('Started').willSetStateTo('resumed').willReturn(aResponse().withStatus(503)))
        server.stubFor(get(urlPathEqualTo(path)).withQueryParam('singleEvents', equalTo('false'))
            .withQueryParam('syncToken', absent()).withQueryParam('pageToken', equalTo('more'))
            .withQueryParam('timeMin', equalTo(cutoff)).inScenario('resume')
            .whenScenarioStateIs('resumed')
            .willReturn(okJson(JsonOutput.toJson([items: [], nextSyncToken: 'unexpanded-cursor']))))
        server.stubFor(get(urlPathEqualTo(path)).withQueryParam('singleEvents', equalTo('false'))
            .withQueryParam('syncToken', equalTo('unexpanded-cursor')).withQueryParam('pageToken', absent())
            .withQueryParam('timeMin', absent())
            .willReturn(okJson(JsonOutput.toJson([items: [[id: 'cancelled', status: 'cancelled']], nextSyncToken: 'next']))))
        def start = Instant.parse('2026-07-31T18:00:00Z')
        def end = Instant.parse('2026-09-01T00:00:00Z')
        Map previous = [cursor: 'old-expanded-cursor', resourceUids: [cancelled: uid]]
        String persisted = null

        when:
        gateway(maxPagesPerCalendar: 2).readChanges('Output', previous, null, start, end) { progress ->
            persisted = JsonOutput.toJson(previous + [googleBootstrap: progress])
        }

        then:
        thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        persisted != null

        when:
        def restarted = gateway(maxPagesPerCalendar: 2)
        Map initial = restarted.readChanges('Output', new groovy.json.JsonSlurper().parseText(persisted) as Map,
            null, start.plus(Duration.ofDays(1)), end)
        Map incremental = restarted.readChanges('Output', initial.state, null, start, end)

        then:
        initial.events*.id == ['owned']
        initial.events*.start == [Instant.parse('2026-08-14T16:10:00Z')]
        initial.events*.end == [Instant.parse('2026-08-14T16:55:00Z')]
        initial.state.cursor == 'unexpanded-cursor'
        !initial.state.containsKey('googleBootstrap')
        incremental.deleted == [[id: 'cancelled', uid: uid]]
        incremental.state.cursor == 'next'
        server.verify(4, getRequestedFor(urlPathEqualTo(path)).withQueryParam('singleEvents', equalTo('false')))
        noMutations()
    }

    def "expired cursor on a later page throws without returning a partial change result"() {
        given:
        String candidate = 'candidate-uid'
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .withQueryParam('pageToken', absent())
            .willReturn(okJson(JsonOutput.toJson([items: [timed('changed-id', candidate, 'Partial',
                '2026-08-14T13:00:00Z', '2026-08-14T13:30:00Z')], nextPageToken: 'later']))))
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .withQueryParam('pageToken', equalTo('later'))
            .willReturn(aResponse().withStatus(410)))

        when:
        gateway().readChanges('Output', [cursor: 'expired'], [candidate] as Set,
            Instant.parse('2026-08-01T00:00:00Z'), Instant.parse('2026-09-01T00:00:00Z'))

        then:
        thrown(CalendarCursorExpiredException)
        server.verify(2, getRequestedFor(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .withQueryParam('syncToken', equalTo('expired')))
    }

    def "event reads reject invalid ranges and enforce per-calendar page and result bounds"() {
        given:
        def gateway = gateway(maxPagesPerCalendar: 1, maxEventsPerCalendar: 1, maxResultsPerPage: 1)

        when: 'the caller does not provide a positive bounded range'
        gateway.fetchEvents(Instant.parse('2026-08-14T00:00:00Z'), Instant.parse('2026-08-14T00:00:00Z'))

        then:
        thrown(IllegalArgumentException)
        server.allServeEvents.empty

        when: 'Google claims another page beyond the configured per-calendar page bound'
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .willReturn(okJson(eventsResponse([], 'more'))))
        gateway.fetchEvents(Instant.parse('2026-08-14T00:00:00Z'), Instant.parse('2026-08-15T00:00:00Z'))

        then:
        def pageFailure = thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        pageFailure.classification == 'PAGINATION_LIMIT'
        server.verify(1, getRequestedFor(urlPathEqualTo('/calendar/v3/calendars/output-id/events')))

        when: 'a page exceeds the configured total result bound'
        server.resetAll()
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .willReturn(okJson(eventsResponse([
                timed('one', 'one-uid', 'One', '2026-08-14T10:00:00Z', '2026-08-14T11:00:00Z'),
                timed('two', 'two-uid', 'Two', '2026-08-14T12:00:00Z', '2026-08-14T13:00:00Z')]))))
        gateway.fetchEvents(Instant.parse('2026-08-14T00:00:00Z'), Instant.parse('2026-08-15T00:00:00Z'))

        then:
        def resultFailure = thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        resultFailure.classification == 'RESULT_LIMIT'
        noMutations()
    }

    def "malformed and oversized event-list responses fail closed"() {
        given:
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .willReturn(okJson('{not-json')))

        when:
        gateway().fetchEvents(Instant.parse('2026-08-14T00:00:00Z'), Instant.parse('2026-08-15T00:00:00Z'))

        then:
        def malformed = thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        malformed.classification == 'MALFORMED_RESPONSE'
        noMutations()

        when:
        server.resetAll()
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .willReturn(okJson(JsonOutput.toJson([items: [], padding: 'x' * 1024]))))
        gateway(maxResponseBytes: 128).fetchEvents(
            Instant.parse('2026-08-14T00:00:00Z'), Instant.parse('2026-08-15T00:00:00Z'))

        then:
        def oversized = thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        oversized.classification == 'CONTENT_LIMIT'
        noMutations()
    }

    def 'one census reads 21 calendars without UID filters and counts a dual key once'() {
        given:
        def extra = (1..19).collect { [name: "Extra ${it}".toString(), id: "extra-${it}".toString(), role: 'hard_blocker'] }
        def api = gateway(config: googleConfig(extra))
        def paths = ['output-id', 'blocker/id'] + extra*.id
        paths.each { id ->
            def resource = timed('same-resource-id', 'shared-uid', 'Owned',
                '2026-08-14T10:00:00Z', '2026-08-14T11:00:00Z')
            // The duplicate uses only the provider UID, and has the same id on another calendar.
            if (id != 'output-id') resource.remove('extendedProperties')
            server.stubFor(get(urlPathEqualTo("/calendar/v3/calendars/${encoded(id)}/events"))
                .withQueryParam('iCalUID', absent()).withQueryParam('privateExtendedProperty', absent())
                .withQueryParam('timeMin', absent()).withQueryParam('timeMax', absent())
                .withQueryParam('fields', containing('extendedProperties/private/plannerUid'))
                .willReturn(okJson(censusResponse((id == 'output-id' || (duplicate && id == 'extra-19')) ? [resource] : []))))
        }

        expect:
        if (duplicate) {
            try {
                api.censusProposalIdentities(['shared-uid'] as Set)
                assert false: 'expected duplicate to block the census'
            } catch (GoogleCalendarApiGateway.GoogleCalendarGatewayException failure) {
                assert failure.classification == 'UID_COLLISION'
            }
        } else {
            assert api.censusProposalIdentities(['shared-uid'] as Set)['shared-uid'].id == 'same-resource-id'
        }
        paths.each { server.verify(1, getRequestedFor(urlPathEqualTo("/calendar/v3/calendars/${encoded(it)}/events"))) }
        server.allServeEvents.size() == 21

        where:
        duplicate << [false, true]
    }

    def 'census fails closed on #problem'() {
        given:
        def path = urlPathEqualTo('/calendar/v3/calendars/output-id/events')
        Map resource = timed('id', 'uid', 'Owned', '2026-08-14T10:00:00Z', '2026-08-14T11:00:00Z')
        if (problem == 'malformed planner UID') resource.extendedProperties.private.plannerUid = [uid: 'uid']
        if (problem == 'missing iCalUID') resource.remove('iCalUID')
        List items = problem == 'repeated token' ? [] : [resource]
        server.stubFor(get(path).willReturn(okJson(problem == 'missing final token' ? '{}' :
            censusResponse(items, problem == 'repeated token' ? 'again' : null))))

        when:
        gateway().censusProposalIdentities(['uid'] as Set)

        then:
        def failure = thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        failure.classification == classification

        where:
        problem                 | classification
        'repeated token'        | 'PAGINATION_LIMIT'
        'malformed planner UID' | 'MALFORMED_RESPONSE'
        'missing iCalUID'       | 'MALFORMED_RESPONSE'
        'missing final token'  | 'MALFORMED_RESPONSE'
    }

    def 'census follows every page and indexes different UID keys for one physical resource'() {
        given:
        def output = urlPathEqualTo('/calendar/v3/calendars/output-id/events')
        Map row = timed('resource', 'provider-uid', 'Owned', '2026-08-14T10:00:00Z', '2026-08-14T11:00:00Z')
        row.extendedProperties.private.plannerUid = 'planner-uid'
        server.stubFor(get(output).withQueryParam('pageToken', absent())
            .willReturn(okJson(censusResponse([[id: 'cancelled', status: 'cancelled']], 'next'))))
        server.stubFor(get(output).withQueryParam('pageToken', equalTo('next'))
            .willReturn(okJson(censusResponse([row]))))
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/blocker%2Fid/events'))
            .willReturn(okJson('{"nextSyncToken":"empty"}')))

        expect:
        gateway().censusProposalIdentities(['provider-uid', 'planner-uid'] as Set).collectEntries { uid, event ->
            [(uid): event.id]
        } == ['provider-uid': 'resource', 'planner-uid': 'resource']
        server.allServeEvents.size() == 3
    }

    def 'census crosses the normal 20-page and 5000-row bounds and detects a late duplicate (#duplicate)'() {
        given:
        def output = urlPathEqualTo('/calendar/v3/calendars/output-id/events')
        Map target = timed('late-resource', 'wanted', 'Owned', '2026-08-14T10:00:00Z', '2026-08-14T11:00:00Z')
        (1..21).each { page ->
            List<Map> rows = page == 21 ? [target] : (1..250).collect { index ->
                [id: "unrelated-${page}-${index}".toString(), iCalUID: "other-${page}-${index}".toString()]
            }
            if (duplicate && page == 1) rows[0] = target + [id: 'early-resource']
            server.stubFor(get(output).withQueryParam('pageToken', page == 1 ? absent() : equalTo("page-${page}"))
                .willReturn(okJson(censusResponse(rows, page == 21 ? null : "page-${page + 1}"))))
        }
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/blocker%2Fid/events'))
            .willReturn(okJson(censusResponse([]))))
        def api = gateway(maxPagesPerCalendar: 20, maxEventsPerCalendar: 5000, maxResultsPerPage: 250)

        expect:
        if (duplicate) {
            try {
                api.censusProposalIdentities(['wanted'] as Set)
                assert false: 'a duplicate after page 20 must block preparation'
            } catch (GoogleCalendarApiGateway.GoogleCalendarGatewayException failure) {
                assert failure.classification == 'UID_COLLISION'
            }
        } else {
            assert api.censusProposalIdentities(['wanted'] as Set)['wanted'].id == 'late-resource'
        }
        noMutations()

        where:
        duplicate << [false, true]
    }

    def 'census accepts 200 complete pages but never a partial identity scan (#incomplete)'() {
        given:
        def output = urlPathEqualTo('/calendar/v3/calendars/output-id/events')
        Map target = timed('resource', 'wanted', 'Owned', '2026-08-14T10:00:00Z', '2026-08-14T11:00:00Z')
        (1..200).each { page ->
            String next = page == 200 && !incomplete ? null : "page-${page + 1}"
            server.stubFor(get(output).withQueryParam('pageToken', page == 1 ? absent() : equalTo("page-${page}"))
                .willReturn(okJson(censusResponse(page == 1 ? [target] : [], next))))
        }
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/blocker%2Fid/events'))
            .willReturn(okJson(censusResponse([]))))

        expect:
        if (incomplete) {
            try {
                gateway().censusProposalIdentities(['wanted'] as Set)
                assert false: 'finding the requested identity does not establish complete coverage'
            } catch (GoogleCalendarApiGateway.GoogleCalendarGatewayException failure) {
                assert failure.classification == 'PAGINATION_LIMIT'
            }
        } else {
            assert gateway().censusProposalIdentities(['wanted'] as Set)['wanted'].id == 'resource'
        }
        noMutations()

        where:
        incomplete << [false, true]
    }

    def 'census counts unrelated rows across streamed pages and rejects more than 50000 (#overflow)'() {
        given:
        def output = urlPathEqualTo('/calendar/v3/calendars/output-id/events')
        Map target = timed('resource', 'wanted', 'Owned', '2026-08-14T10:00:00Z', '2026-08-14T11:00:00Z')
        List<Map> unrelated = (1..2500).collect { [id: "other-${it}".toString(), iCalUID: "other-uid-${it}".toString()] }
        int pages = overflow ? 21 : 20
        (1..pages).each { page ->
            List<Map> rows = page == 21 ? unrelated.take(1) : (page == 1 ? [target] + unrelated.drop(1) : unrelated)
            server.stubFor(get(output).withQueryParam('pageToken', page == 1 ? absent() : equalTo("page-${page}"))
                .willReturn(okJson(censusResponse(rows, page == pages ? null : "page-${page + 1}"))))
        }
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/blocker%2Fid/events'))
            .willReturn(okJson(censusResponse([]))))
        def api = gateway(maxResultsPerPage: 2500, maxResponseBytes: 1_048_576)

        expect:
        if (overflow) {
            try {
                api.censusProposalIdentities(['wanted'] as Set)
                assert false: 'unrelated rows must still count toward the complete-scan budget'
            } catch (GoogleCalendarApiGateway.GoogleCalendarGatewayException failure) {
                assert failure.classification == 'RESULT_LIMIT'
            }
        } else {
            assert api.censusProposalIdentities(['wanted'] as Set)['wanted'].id == 'resource'
        }
        noMutations()

        where:
        overflow << [false, true]
    }

    def "global iCalUID lookup returns absent or one live event and detects cross-calendar collisions"() {
        given:
        stubUidLookup('output-id', 'planner-uid', [])
        stubUidLookup('blocker/id', 'planner-uid', [])

        expect:
        gateway().findEventByUid('planner-uid') == null
        server.verify(2, getRequestedFor(urlPathMatching('/calendar/v3/calendars/.*/events'))
            .withQueryParam('iCalUID', equalTo('planner-uid')))
        server.verify(2, getRequestedFor(urlPathMatching('/calendar/v3/calendars/.*/events'))
            .withQueryParam('privateExtendedProperty', equalTo('plannerUid=planner-uid')))
        noMutations()

        when:
        server.resetAll()
        stubUidLookup('output-id', 'planner-uid', [timed('live-google-id', 'planner-uid', 'Owned',
            '2026-08-14T10:00:00Z', '2026-08-14T11:00:00Z', ManagedEventIds.buildDescription('b1', 'p1'))])
        stubUidLookup('blocker/id', 'planner-uid', [])
        def found = gateway().findEventByUid('planner-uid')

        then:
        found.id == 'live-google-id'
        found.calendarName == 'Output'

        when:
        server.resetAll()
        stubUidLookup('output-id', 'planner-uid', [timed('one', 'planner-uid', 'One',
            '2026-08-14T10:00:00Z', '2026-08-14T11:00:00Z')])
        stubUidLookup('blocker/id', 'planner-uid', [timed('two', 'planner-uid', 'Two',
            '2026-08-14T12:00:00Z', '2026-08-14T13:00:00Z')])
        gateway().findEventByUid('planner-uid')

        then:
        def collision = thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        collision.classification == 'UID_COLLISION'
        noMutations()
    }

    def "a failed calendar in global UID lookup is never treated as absence"() {
        given:
        stubUidLookup('output-id', 'planner-uid', [])
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/blocker%2Fid/events'))
            .willReturn(aResponse().withStatus(status)))

        when:
        gateway(readAttempts: 1).findEventByUid('planner-uid')

        then:
        def failure = thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        failure.classification == expected
        noMutations()

        where:
        status | expected
        401    | 'AUTHENTICATION'
        403    | 'AUTHORIZATION'
        404    | 'NOT_FOUND'
        409    | 'CONFLICT'
        429    | 'RATE_LIMIT'
        503    | 'SERVER_ERROR'
    }

    def 'bulk legacy absence checks every page and detects a moved identity outside managed calendars'() {
        given:
        String output = '/calendar/v3/calendars/output-id/events'
        String blockers = '/calendar/v3/calendars/blocker%2Fid/events'
        server.stubFor(get(urlPathEqualTo(output)).willReturn(okJson(eventsResponse([
            [id: 'old-id', iCalUID: 'legacy-uid', status: 'cancelled']]))))
        server.stubFor(get(urlPathEqualTo(blockers)).withQueryParam('pageToken', absent())
            .willReturn(okJson(eventsResponse([], 'next'))))
        server.stubFor(get(urlPathEqualTo(blockers)).withQueryParam('pageToken', equalTo('next'))
            .willReturn(okJson(eventsResponse([collision]))))

        when:
        gateway().requireMigrationIdentitiesAbsent([[destination: 'Output', id: 'old-id', uid: 'legacy-uid']], replacements as Set)

        then:
        def failure = thrown(IllegalStateException)
        failure.message.contains(expected)
        server.verify(3, getRequestedFor(urlPathMatching('/calendar/v3/calendars/.+/events'))
            .withQueryParam('showDeleted', equalTo('false')).withQueryParam('iCalUID', absent()))
        noMutations()

        where:
        collision                                                                               | replacements   | expected
        [id: 'new-id', iCalUID: 'legacy-uid']                                                    | []             | 'legacy deletion'
        [id: 'new-id', iCalUID: 'other-uid', extendedProperties: [private: [plannerUid: 'next']]] | ['next']       | 'preexisting planner identity'
    }

    def 'batched projection parity rejects #problem without writes'() {
        given:
        def event = timed('projection', ManagedEventIds.uidForBlock('audit'), 'Scheduled work',
            '2026-08-14T13:00:00Z', '2026-08-14T13:30:00Z')
        def expected = GoogleCalendarApiGateway.fromGoogleEvent(event, 'Output', ZoneId.of('UTC'))
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .willReturn(okJson(eventsResponse([]))))
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/blocker%2Fid/events'))
            .willReturn(okJson(eventsResponse(problem == 'wrong calendar' ? [event] : []))))

        when:
        gateway().verifyMigrationProjections([expected])

        then:
        thrown(IllegalStateException)
        noMutations()

        where:
        problem << ['missing projection', 'wrong calendar']
    }

    def 'legacy event read retries a rate-limit 403 but never treats a forbidden 403 as absence'() {
        given:
        String path = '/calendar/v3/calendars/output-id/events/deleted-event'
        server.stubFor(get(urlPathEqualTo(path)).inScenario('recovering read')
            .whenScenarioStateIs('Started').willSetStateTo('retry')
            .willReturn(aResponse().withStatus(403).withBody('{"error":{"errors":[{"reason":"userRateLimitExceeded"}]}}')))
        server.stubFor(get(urlPathEqualTo(path)).inScenario('recovering read').whenScenarioStateIs('retry')
            .willReturn(aResponse().withStatus(410)))

        expect:
        gateway(readAttempts: 2).readLegacyResource('Output', 'deleted-event') == null
        server.verify(2, getRequestedFor(urlPathEqualTo(path)))

        when:
        server.resetAll()
        server.stubFor(get(urlPathEqualTo(path)).willReturn(aResponse().withStatus(403)
            .withBody('{"error":{"errors":[{"reason":"forbidden"}]}}')))
        gateway(readAttempts: 2).readLegacyResource('Output', 'deleted-event')

        then:
        def failure = thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        failure.classification == 'AUTHORIZATION'
        server.verify(1, getRequestedFor(urlPathEqualTo(path)))
        noMutations()
    }

    def 'a timed-out Google read can recover without replaying any writes'() {
        given:
        String path = '/calendar/v3/calendars/output-id/events/deleted-event'
        server.stubFor(get(urlPathEqualTo(path)).inScenario('timeout')
            .whenScenarioStateIs('Started').willSetStateTo('recovered')
            .willReturn(aResponse().withStatus(410).withFixedDelay(1500)))
        server.stubFor(get(urlPathEqualTo(path)).inScenario('timeout').whenScenarioStateIs('recovered')
            .willReturn(aResponse().withStatus(410)))

        expect:
        gateway(timeout: Duration.ofMillis(500), readAttempts: 2).readLegacyResource('Output', 'deleted-event') == null
        server.verify(2, getRequestedFor(urlPathEqualTo(path)))
        noMutations()
    }

    def "owned upsert creates on the managed calendar with Google event fields"() {
        given:
        String uid = ManagedEventIds.uidForBlock('block-create')
        stubUidLookup('output-id', uid, [])
        stubUidLookup('blocker/id', uid, [])
        server.stubFor(post(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .willReturn(okJson(JsonOutput.toJson(timed('new-live-id', uid, 'Scheduled work',
                '2026-08-14T13:00:00Z', '2026-08-14T13:30:00Z',
                ManagedEventIds.buildDescription('block-create', 'plan-1'))))))

        when:
        gateway().upsertEvent(ownedEvent(uid, 'block-create'))

        then:
        server.verify(1, postRequestedFor(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .withHeader('Authorization', equalTo('Bearer access-token'))
            .withHeader('Content-Type', containing('application/json'))
            .withRequestBody(notMatching('(?s).*"iCalUID".*'))
            .withRequestBody(matchingJsonPath('$.extendedProperties.private.plannerUid', equalTo(uid)))
            .withRequestBody(matchingJsonPath('$.summary', equalTo('Scheduled work')))
            .withRequestBody(matchingJsonPath('$.description', containing(ManagedEventIds.OWNERSHIP_MARKER)))
            .withRequestBody(matchingJsonPath('$.start.dateTime', equalTo('2026-08-14T13:00:00Z')))
            .withRequestBody(matchingJsonPath('$.end.dateTime', equalTo('2026-08-14T13:30:00Z')))
            .withRequestBody(matchingJsonPath('$.extendedProperties.private.blockId', equalTo('block-create'))))
        server.verify(0, postRequestedFor(urlPathMatching('/calendar/v3/calendars/blocker.*')))
        server.verify(0, putRequestedFor(anyUrl()))
    }

    def "owned upsert globally resolves and updates by the live Google provider event ID"() {
        given:
        String uid = ManagedEventIds.uidForBlock('block-update')
        String description = ManagedEventIds.buildDescription('block-update', 'old-plan')
        stubUidLookup('output-id', uid, [timed('live/provider id', uid, 'Old',
            '2026-08-14T12:00:00Z', '2026-08-14T12:30:00Z', description)])
        stubUidLookup('blocker/id', uid, [])
        server.stubFor(put(urlPathEqualTo('/calendar/v3/calendars/output-id/events/live%2Fprovider%20id'))
            .willReturn(okJson(JsonOutput.toJson(timed('live/provider id', uid, 'Scheduled work',
                '2026-08-14T13:00:00Z', '2026-08-14T13:30:00Z',
                ManagedEventIds.buildDescription('block-update', 'plan-1'))))))

        when:
        gateway().upsertEvent(ownedEvent(uid, 'block-update'))

        then:
        server.verify(1, putRequestedFor(urlPathEqualTo('/calendar/v3/calendars/output-id/events/live%2Fprovider%20id'))
            .withRequestBody(notMatching('(?s).*"iCalUID".*'))
            .withRequestBody(matchingJsonPath('$.extendedProperties.private.plannerUid', equalTo(uid))))
        server.verify(0, postRequestedFor(anyUrl()))
    }

    def "upsert retains the decision etag when a later lookup sees a concurrent edit"() {
        given:
        String uid = ManagedEventIds.uidForBlock('concurrent')
        Map newer = timed('provider-id', uid, 'Moved concurrently',
            '2026-08-14T15:00:00Z', '2026-08-14T15:30:00Z',
            ManagedEventIds.buildDescription('concurrent', 'old-plan')) + [etag: '"newer"']
        stubUidLookup('output-id', uid, [newer])
        stubUidLookup('blocker/id', uid, [])
        server.stubFor(put(urlPathEqualTo('/calendar/v3/calendars/output-id/events/provider-id'))
            .withHeader('If-Match', equalTo('"decision"'))
            .willReturn(aResponse().withStatus(412)))
        CalendarEvent incoming = CalendarEvent.builder().id(uid).uid(uid).title('Scheduled work')
            .description(ManagedEventIds.buildDescription('concurrent', 'plan-1')).calendarName('Output')
            .start(Instant.parse('2026-08-14T13:00:00Z')).end(Instant.parse('2026-08-14T13:30:00Z'))
            .etag('"decision"').build()

        when:
        gateway().upsertEvent(incoming)

        then:
        thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        server.verify(1, putRequestedFor(urlPathEqualTo('/calendar/v3/calendars/output-id/events/provider-id'))
            .withHeader('If-Match', equalTo('"decision"')))
    }

    def "upsert refuses cross-calendar, missing ownership, and mismatched live block before mutation"() {
        given:
        String uid = ManagedEventIds.uidForBlock('block-guard')

        when: 'the incoming target is not the configured managed output'
        gateway().upsertEvent(ownedEvent(uid, 'block-guard', 'Blockers'))

        then:
        thrown(IllegalStateException)
        server.allServeEvents.empty

        when: 'the incoming event lacks required planner ownership metadata'
        gateway().upsertEvent(CalendarEvent.builder().id(uid).uid(uid).title('Unsafe').description('block-id:block-guard')
            .calendarName('Output').start(Instant.parse('2026-08-14T13:00:00Z'))
            .end(Instant.parse('2026-08-14T13:30:00Z')).build())

        then:
        thrown(IllegalStateException)
        server.allServeEvents.empty

        when: 'the globally found live event has different block ownership metadata'
        stubUidLookup('output-id', uid, [timed('live-id', uid, 'Old', '2026-08-14T12:00:00Z',
            '2026-08-14T12:30:00Z', ManagedEventIds.buildDescription('other-block', 'old-plan'))])
        stubUidLookup('blocker/id', uid, [])
        gateway().upsertEvent(ownedEvent(uid, 'block-guard'))

        then:
        thrown(IllegalStateException)
        server.verify(0, postRequestedFor(anyUrl()))
        server.verify(0, putRequestedFor(anyUrl()))
    }

    def "delete rereads globally then uses only the live managed Google event ID"() {
        given:
        String uid = ManagedEventIds.uidForBlock('block-delete')
        stubUidLookup('output-id', uid, [timed('live-delete-id', uid, 'Delete me',
            '2026-08-14T12:00:00Z', '2026-08-14T12:30:00Z',
            ManagedEventIds.buildDescription('block-delete', 'plan-1'))])
        stubUidLookup('blocker/id', uid, [])
        server.stubFor(delete(urlPathEqualTo('/calendar/v3/calendars/output-id/events/live-delete-id'))
            .willReturn(aResponse().withStatus(204)))

        when:
        gateway().deleteOwnedEvent(uid, 'block-delete')

        then:
        server.verify(2, getRequestedFor(urlPathMatching('/calendar/v3/calendars/.*/events'))
            .withQueryParam('iCalUID', equalTo(uid)))
        server.verify(1, deleteRequestedFor(urlPathEqualTo('/calendar/v3/calendars/output-id/events/live-delete-id')))

        when: 'the live event block no longer matches'
        server.resetAll()
        stubUidLookup('output-id', uid, [timed('live-delete-id', uid, 'Changed',
            '2026-08-14T12:00:00Z', '2026-08-14T12:30:00Z',
            ManagedEventIds.buildDescription('different-block', 'plan-1'))])
        stubUidLookup('blocker/id', uid, [])
        gateway().deleteOwnedEvent(uid, 'block-delete')

        then:
        thrown(IllegalStateException)
        server.verify(0, deleteRequestedFor(anyUrl()))
    }

    def "determinate mutation HTTP failures are classified and never retried"() {
        given:
        String uid = ManagedEventIds.uidForBlock("block-${status}")
        stubUidLookup('output-id', uid, [])
        stubUidLookup('blocker/id', uid, [])
        server.stubFor(post(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .willReturn(aResponse().withStatus(status).withBody('{"error":{}}')))

        when:
        gateway(readAttempts: 3).upsertEvent(ownedEvent(uid, "block-${status}"))

        then:
        def failure = thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        failure.classification == expected
        server.verify(1, postRequestedFor(urlPathEqualTo('/calendar/v3/calendars/output-id/events')))

        where:
        status | expected
        401    | 'AUTHENTICATION'
        403    | 'AUTHORIZATION'
        404    | 'NOT_FOUND'
        409    | 'CONFLICT'
        429    | 'RATE_LIMIT'
        503    | 'SERVER_ERROR'
    }

    def "timeout and malformed post-dispatch mutation outcomes are ambiguous and not retried"() {
        given:
        String uid = ManagedEventIds.uidForBlock('block-timeout')
        stubUidLookup('output-id', uid, [])
        stubUidLookup('blocker/id', uid, [])
        server.stubFor(post(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .willReturn(aResponse().withStatus(200).withFixedDelay(300).withBody('{}')))

        when:
        gateway(timeout: Duration.ofMillis(50), readAttempts: 3).upsertEvent(ownedEvent(uid, 'block-timeout'))

        then:
        def timeout = thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        timeout.classification == 'AMBIGUOUS_WRITE'
        server.verify(1, postRequestedFor(urlPathEqualTo('/calendar/v3/calendars/output-id/events')))

        when: 'a successful status contains a malformed event resource'
        server.resetAll()
        String malformedUid = ManagedEventIds.uidForBlock('block-malformed')
        stubUidLookup('output-id', malformedUid, [])
        stubUidLookup('blocker/id', malformedUid, [])
        server.stubFor(post(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .willReturn(okJson('{}')))
        gateway().upsertEvent(ownedEvent(malformedUid, 'block-malformed'))

        then:
        def malformed = thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        malformed.classification == 'AMBIGUOUS_WRITE'
        malformed.cause.classification == 'MALFORMED_RESPONSE'
        server.verify(1, postRequestedFor(urlPathEqualTo('/calendar/v3/calendars/output-id/events')))
    }

    def "recognized rate limits are distinct from unknown 403, timeout, transport and exhausted content"() {
        given:
        RunDiagnostics diagnostics = new RunDiagnostics(timer: false, buildRevision: 'fixture')
        RunDiagnostics.Scope scope = diagnostics.open(kind: 'proposal', trigger: 'manual', workId: 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee')
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .inScenario('quota').whenScenarioStateIs(com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED)
            .willSetStateTo('forbidden')
            .willReturn(aResponse().withStatus(403).withBody('{"error":{"errors":[{"reason":"rateLimitExceeded"}]}}')))
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .inScenario('quota').whenScenarioStateIs('forbidden')
            .willReturn(aResponse().withStatus(403).withBody('{"error":{"errors":[{"reason":"notACalendarUser"}]}}')))

        when:
        gateway(readAttempts: 1).fetchEvents(Instant.parse('2026-08-14T00:00:00Z'), Instant.parse('2026-08-15T00:00:00Z'))
        then:
        thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        when:
        gateway(readAttempts: 1).fetchEvents(Instant.parse('2026-08-14T00:00:00Z'), Instant.parse('2026-08-15T00:00:00Z'))
        then:
        thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        scope.snapshot(false).providers.google_calendar.rate_limit_responses == 1
        scope.snapshot(false).providers.google_calendar.http_attempts == 2
        scope.snapshot(false).providers.google_calendar.rate_limit_reasons.rateLimitExceeded == 1

        when: 'a read times out rather than transporting a response'
        server.resetAll()
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .willReturn(aResponse().withStatus(200).withFixedDelay(400).withBody('{"items":[]}')))
        gateway(timeout: Duration.ofMillis(40), readAttempts: 1).fetchEvents(
            Instant.parse('2026-08-14T00:00:00Z'), Instant.parse('2026-08-15T00:00:00Z'))

        then:
        def timeout = thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        timeout.classification == 'TIMEOUT'
        scope.snapshot(false).providers.google_calendar.timeouts == 1

        cleanup:
        scope?.end('failed', 'rate_limit')
        diagnostics.shutdown()
    }

    def 'Google quota cooldown honors #hint across exhausted reads and a different operation'() {
        given:
        def response = aResponse().withStatus(status).withBody(JsonOutput.toJson(
            [error: [errors: [[reason: reason]]]]))
        if (hint != null) response.withHeader('Retry-After', hint)
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events')).willReturn(response))
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events/other')).willReturn(notFound()))
        Instant now = Instant.parse('2026-12-07T00:00:00Z')
        List<Long> waits = []
        def api = gateway(readAttempts: 3, clock: ({ now } as java.util.function.Supplier<Instant>),
            sleeper: { long millis -> waits << millis; now = now.plusMillis(millis) },
            accessTokenSupplier: { now.isBefore(Instant.parse('2026-12-07T00:00:01Z')) ? 'before-wait' : 'after-wait' })
        RunDiagnostics diagnostics = new RunDiagnostics(timer: false)
        def scope = diagnostics.open(kind: 'lifecycle', trigger: 'items_poll', workId: 'aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee')

        when:
        api.censusProposalIdentities(['uid'] as Set)

        then:
        def failure = thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        failure.classification == 'RATE_LIMIT'
        server.verify(3, getRequestedFor(urlPathEqualTo('/calendar/v3/calendars/output-id/events')))

        when:
        def other = api.readResource('Output', 'other')

        then:
        other == null
        waits.size() == 3
        (0..<3).every { waits[it] >= minimums[it] && waits[it] <= maximums[it] }
        server.verify(1, getRequestedFor(urlPathEqualTo('/calendar/v3/calendars/output-id/events/other'))
            .withHeader('Authorization', equalTo('Bearer after-wait')))
        scope.snapshot(false).providers.google_calendar.rate_limit_responses == 3
        scope.snapshot(false).providers.google_calendar.backoff_scheduled_ms == waits.sum()
        scope.snapshot(false).providers.google_calendar.backoff_elapsed_ms == waits.sum()

        cleanup:
        scope?.end('success')
        diagnostics.shutdown()

        where:
        status | reason                  | hint                             | minimums             | maximums
        403    | 'rateLimitExceeded'     | '9'                              | [9000, 9000, 9000]   | [9000, 9000, 9000]
        403    | 'userRateLimitExceeded' | 'Mon, 07 Dec 2026 00:00:09 GMT'  | [9000, 2000, 4000]   | [9000, 2999, 4999]
        403    | 'rateLimitExceeded'     | null                             | [1000, 2000, 4000]   | [1999, 2999, 4999]
        403    | 'rateLimitExceeded'     | 'invalid'                        | [1000, 2000, 4000]   | [1999, 2999, 4999]
        429    | 'unknown'               | '9'                              | [9000, 9000, 9000]   | [9000, 9000, 9000]
    }

    def 'another Google read honors cooldown while the quota warning is stalled'() {
        given:
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events/limited'))
            .willReturn(aResponse().withStatus(429).withHeader('Retry-After', '9')))
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events/other')).willReturn(notFound()))
        def now = new AtomicReference<Instant>(Instant.parse('2026-12-07T00:00:00Z'))
        def entered = new java.util.concurrent.CountDownLatch(1)
        def release = new java.util.concurrent.CountDownLatch(1)
        List<Long> waits = new java.util.concurrent.CopyOnWriteArrayList<>()
        def api = gateway(clock: ({ now.get() } as java.util.function.Supplier<Instant>), sleeper: { long millis ->
            waits << millis
            now.updateAndGet { it.plusMillis(millis) }
        })
        def logger = org.apache.log4j.Logger.getLogger(GoogleCalendarApiGateway.name)
        def previousLevel = logger.level
        logger.level = org.apache.log4j.Level.WARN
        def handler = new org.apache.log4j.AppenderSkeleton() {
            @Override protected void append(org.apache.log4j.spi.LoggingEvent record) {
                if (record.renderedMessage.startsWith('Google Calendar rate limit HTTP 429')) {
                    entered.countDown()
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                }
            }
            @Override boolean requiresLayout() { false }
            @Override void close() {}
        }
        logger.addAppender(handler)
        def workers = java.util.concurrent.Executors.newFixedThreadPool(2)

        when:
        def limited = workers.submit({
            try { api.readResource('Output', 'limited') }
            catch (GoogleCalendarApiGateway.GoogleCalendarGatewayException failure) { return failure.classification }
        } as java.util.concurrent.Callable)
        assert entered.await(3, java.util.concurrent.TimeUnit.SECONDS)
        def other = workers.submit({ api.readResource('Output', 'other') } as java.util.concurrent.Callable)

        then:
        other.get(3, java.util.concurrent.TimeUnit.SECONDS) == null
        waits == [9000L]
        !limited.done
        server.verify(1, getRequestedFor(urlPathEqualTo('/calendar/v3/calendars/output-id/events/other')))

        when:
        release.countDown()

        then:
        limited.get(3, java.util.concurrent.TimeUnit.SECONDS) == 'RATE_LIMIT'

        cleanup:
        release?.countDown()
        if (handler != null) logger.removeAppender(handler)
        logger.level = previousLevel
        workers?.shutdownNow()
    }

    def 'a Google mutation quota response blocks concurrent operations without replaying the write'() {
        given:
        String uid = ManagedEventIds.uidForBlock('quota-write')
        stubUidLookup('output-id', uid, [])
        stubUidLookup('blocker/id', uid, [])
        server.stubFor(post(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .willReturn(aResponse().withStatus(403).withHeader('Retry-After', '7')
                .withBody('{"error":{"errors":[{"reason":"rateLimitExceeded"}]}}')))
        server.stubFor(get(urlPathMatching('/calendar/v3/calendars/output-id/events/(a|b)')).willReturn(notFound()))
        def now = new AtomicReference<Instant>(Instant.parse('2026-12-07T00:00:00Z'))
        def waiting = new java.util.concurrent.CountDownLatch(2)
        def release = new java.util.concurrent.CountDownLatch(1)
        def executor = java.util.concurrent.Executors.newFixedThreadPool(2)
        def api = gateway(clock: ({ now.get() } as java.util.function.Supplier<Instant>),
            sleeper: { long millis ->
                assert millis == 7000L
                waiting.countDown()
                assert release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            })

        when:
        api.upsertEvent(ownedEvent(uid, 'quota-write'))

        then:
        def failure = thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        failure.classification == 'RATE_LIMIT'

        when:
        int before = server.allServeEvents.size()
        def first = executor.submit({ api.readResource('Output', 'a') } as java.util.concurrent.Callable)
        def second = executor.submit({ api.readResource('Output', 'b') } as java.util.concurrent.Callable)

        then:
        waiting.await(5, java.util.concurrent.TimeUnit.SECONDS)
        server.allServeEvents.size() == before

        when:
        now.set(now.get().plusSeconds(7))
        release.countDown()

        then:
        first.get(5, java.util.concurrent.TimeUnit.SECONDS) == null
        second.get(5, java.util.concurrent.TimeUnit.SECONDS) == null
        server.verify(1, postRequestedFor(urlPathEqualTo('/calendar/v3/calendars/output-id/events')))

        cleanup:
        release.countDown()
        executor.shutdownNow()
    }

    def 'Google quota fallback grows across failed operations and caps at one minute'() {
        given:
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events/limited'))
            .willReturn(aResponse().withStatus(403).withBody('{"error":{"errors":[{"reason":"rateLimitExceeded"}]}}')))
        Instant now = Instant.parse('2026-12-07T00:00:00Z')
        List<Long> waits = []
        def api = gateway(clock: ({ now } as java.util.function.Supplier<Instant>),
            sleeper: { long millis -> waits << millis; now = now.plusMillis(millis) })

        when:
        9.times {
            try { api.readResource('Output', 'limited'); assert false }
            catch (GoogleCalendarApiGateway.GoogleCalendarGatewayException failure) { assert failure.classification == 'RATE_LIMIT' }
        }

        then:
        waits.size() == 8
        (0..<6).every { waits[it] >= (1000L << it) && waits[it] < (1000L << it) + 1000L }
        waits[6..7] == [60000L, 60000L]
        server.allServeEvents.size() == 9
    }

    def 'an unrelated forbidden response never establishes a Google quota cooldown'() {
        given:
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .willReturn(aResponse().withStatus(403).withHeader('Retry-After', '90')
                .withBody('{"error":{"errors":[{"reason":"notACalendarUser"}]}}')))
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events/other')).willReturn(notFound()))
        List<Long> waits = []
        def api = gateway(readAttempts: 3, sleeper: { long millis -> waits << millis })

        when:
        api.censusProposalIdentities(['uid'] as Set)

        then:
        def failure = thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        failure.classification == 'AUTHORIZATION'

        when:
        def other = api.readResource('Output', 'other')

        then:
        other == null
        waits.empty
        server.allServeEvents.size() == 2
    }

    def 'interrupting Google quota cooldown sends no further request and preserves interruption'() {
        given:
        server.stubFor(get(urlPathEqualTo('/calendar/v3/calendars/output-id/events/limited'))
            .willReturn(aResponse().withStatus(403).withHeader('Retry-After', '90')
                .withBody('{"error":{"errors":[{"reason":"rateLimitExceeded"}]}}')))
        def api = gateway(sleeper: { long millis -> throw new InterruptedException('fixture') })

        when:
        api.readResource('Output', 'limited')

        then:
        thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)

        when:
        api.readResource('Output', 'other')

        then:
        def failure = thrown(GoogleCalendarApiGateway.GoogleCalendarGatewayException)
        failure.classification == 'INTERRUPTED'
        Thread.currentThread().isInterrupted()
        server.allServeEvents.size() == 1

        cleanup:
        Thread.interrupted()
    }

    def "an interrupted dispatched mutation is ambiguous and is not replayed"() {
        given:
        String uid = ManagedEventIds.uidForBlock('block-interrupted')
        stubUidLookup('output-id', uid, [])
        stubUidLookup('blocker/id', uid, [])
        server.stubFor(post(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))
            .willReturn(aResponse().withStatus(200).withFixedDelay(5_000).withBody('{}')))
        AtomicReference<Throwable> failure = new AtomicReference<>()
        Thread worker = new Thread({
            try { gateway(timeout: Duration.ofSeconds(10)).upsertEvent(ownedEvent(uid, 'block-interrupted')) }
            catch (Throwable t) { failure.set(t) }
        })

        when:
        worker.start()
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos()
        while (server.findAll(postRequestedFor(urlPathEqualTo('/calendar/v3/calendars/output-id/events'))).empty &&
            System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        worker.interrupt()
        worker.join(3_000)

        then:
        !worker.alive
        failure.get() instanceof GoogleCalendarApiGateway.GoogleCalendarGatewayException
        (failure.get() as GoogleCalendarApiGateway.GoogleCalendarGatewayException).classification == 'AMBIGUOUS_WRITE'
        server.verify(1, postRequestedFor(urlPathEqualTo('/calendar/v3/calendars/output-id/events')))
    }

    private GoogleCalendarApiGateway gateway(Map overrides = [:]) {
        Map options = [
            config: googleConfig(), managedCalendarName: 'Output', timezone: ZoneId.of('America/New_York'),
            baseUrl: "http://localhost:${server.port()}/calendar/v3", allowInsecureHttp: true,
            accessTokenSupplier: { 'access-token' }, timeout: Duration.ofSeconds(2),
            maxPagesPerCalendar: 3, maxResultsPerPage: 50, maxEventsPerCalendar: 100,
            maxResponseBytes: 65_536, readAttempts: 1
        ]
        options.putAll(overrides)
        new GoogleCalendarApiGateway(options)
    }

    private static CalendarProviderConfig.GoogleCalendarApiConfig googleConfig(List extra = []) {
        new CalendarProviderConfig.GoogleCalendarApiConfig(
            Path.of('/ignored/client.json'), Path.of('/ignored/token'), Path.of('/ignored/qa-token'),
            'owner@example.test', 8787, [
                [name: 'Output', id: 'output-id', role: 'managed_output'],
                [name: 'Blockers', id: 'blocker/id', role: 'hard_blocker']
            ] + extra)
    }

    private void stubUidLookup(String calendarId, String uid, List<Map> items) {
        server.stubFor(get(urlPathEqualTo("/calendar/v3/calendars/${encoded(calendarId)}/events"))
            .withQueryParam('iCalUID', equalTo(uid))
            .withQueryParam('maxResults', matching('\\d+'))
            .willReturn(okJson(eventsResponse(items))))
        server.stubFor(get(urlPathEqualTo("/calendar/v3/calendars/${encoded(calendarId)}/events"))
            .withQueryParam('privateExtendedProperty', equalTo("plannerUid=${uid}"))
            .withQueryParam('maxResults', matching('\\d+'))
            .willReturn(okJson(eventsResponse(items))))
    }

    private static Map timed(String id, String uid, String summary, String start, String end,
                             String description = '') {
        [id: id, iCalUID: uid, summary: summary, description: description,
         extendedProperties: [private: [plannerUid: uid]],
         start: [dateTime: start], end: [dateTime: end]]
    }

    private static Map allDay(String id, String uid, String summary, String start, String end) {
        [id: id, iCalUID: uid, summary: summary, start: [date: start], end: [date: end]]
    }

    private static CalendarEvent ownedEvent(String uid, String blockId, String calendarName = 'Output') {
        CalendarEvent.builder().id(uid).uid(uid).title('Scheduled work')
            .description(ManagedEventIds.buildDescription(blockId, 'plan-1')).calendarName(calendarName)
            .start(Instant.parse('2026-08-14T13:00:00Z')).end(Instant.parse('2026-08-14T13:30:00Z'))
            .build()
    }

    private static String eventsResponse(List<Map> items, String nextPageToken = null) {
        JsonOutput.toJson(nextPageToken ? [items: items, nextPageToken: nextPageToken] : [items: items])
    }

    private static String censusResponse(List<Map> items, String nextPageToken = null) {
        nextPageToken ? eventsResponse(items, nextPageToken) : JsonOutput.toJson([items: items, nextSyncToken: 'complete'])
    }

    private static String encoded(String value) {
        java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8).replace('+', '%20')
    }

    private void noMutations() {
        server.verify(0, postRequestedFor(anyUrl()))
        server.verify(0, putRequestedFor(anyUrl()))
        server.verify(0, patchRequestedFor(anyUrl()))
        server.verify(0, deleteRequestedFor(anyUrl()))
    }
}

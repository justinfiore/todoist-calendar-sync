package todoistcaldavsync.planner.observability

import todoistcaldavsync.planner.util.RetryAfter

import java.net.http.HttpHeaders
import java.net.http.HttpTimeoutException
import java.time.Instant
import java.util.function.Supplier

/**
 * Leaf observer for one application HTTP dispatch. Counts are application
 * dispatches, not provider quota units. A recorded Retry-After hint is not a
 * claim that the adapter honored it.
 */
final class HttpDispatchObserver {
    private final RunDiagnostics.Scope scope
    private final RunDiagnostics.Dispatch dispatch
    private final Supplier<Instant> clock
    private boolean finished

    private HttpDispatchObserver(RunDiagnostics.Scope scope, RunDiagnostics.Dispatch dispatch, Supplier<Instant> clock) {
        this.scope = scope
        this.dispatch = dispatch
        this.clock = clock
    }

    static HttpDispatchObserver begin(String provider, String operation, String pageKind, boolean retry,
                                      String logicalToken = null, Supplier<Instant> clock = null) {
        RunDiagnostics.Scope scope = RunDiagnostics.current()
        if (scope == null || provider in ['oauth', 'caldav']) {
            if (scope != null && provider in ['oauth', 'caldav']) scope.noteOutsideCoverage(provider)
            return new HttpDispatchObserver(null, null, clock ?: { Instant.now() })
        }
        RunDiagnostics.Dispatch dispatch = scope.observeDispatch(
            provider: provider, operation: operation, pageKind: pageKind ?: 'none',
            retry: retry, logicalToken: logicalToken)
        new HttpDispatchObserver(scope, dispatch, clock ?: { Instant.now() })
    }

    String getLogicalToken() { dispatch?.logicalToken }

    void preDispatchFailure() {
        if (scope == null || finished) return
        String provider = dispatch == null ? 'google_calendar' : null
        if (dispatch != null) {
            dispatch.complete('failed', null, 'pre_dispatch')
            finished = true
        }
    }

    static void notePreDispatch(String provider) {
        RunDiagnostics.Scope scope = RunDiagnostics.current()
        if (scope != null) scope.notePreDispatchFailure(provider)
    }

    void headers(int status, HttpHeaders headers, String bodyForReason = null) {
        if (dispatch == null || finished) return
        String reason = rateLimitReason(status, bodyForReason)
        dispatch.status(status, reason)
        observeHint(headers)
    }

    void backoff(String owner, long scheduledMs, long elapsedMs) {
        if (dispatch == null) return
        dispatch.backoff(owner, scheduledMs, elapsedMs)
    }

    void hint(String state, Long retryAfterMs) {
        if (dispatch == null) return
        dispatch.hint(state, retryAfterMs)
    }

    void success(int status) { finish('success', status, null) }

    void failure(int status, String classification) { finish('failed', status, classification) }

    void exhausted() { dispatch?.exhaust() }

    void transport(Throwable failure) {
        String classification = failure instanceof HttpTimeoutException ? 'timeout' :
            failure instanceof InterruptedException ? 'interrupted' : 'transport'
        finish('failed', null, classification)
    }

    void processing(int status) { finish('failed', status, 'response_processing') }

    private void finish(String terminal, Integer status, String classification) {
        if (finished || dispatch == null) return
        finished = true
        dispatch.complete(terminal, status, classification)
    }

    private void observeHint(HttpHeaders headers) {
        if (headers == null) {
            dispatch.hint('unavailable', null)
            return
        }
        List<String> values
        try { values = headers.allValues('Retry-After') } catch (Exception ignored) { values = null }
        if (values == null) {
            dispatch.hint('unavailable', null)
            return
        }
        if (!values || values.every { it == null || it.trim().isEmpty() }) {
            dispatch.hint('absent', null)
            return
        }
        String raw = values.find { it != null }?.trim()
        Long seconds = RetryAfter.parse(raw, clock.get())
        String state
        if (seconds == null) state = raw ==~ /^\d+$/ ? 'overflow' : 'malformed'
        else if (raw ==~ /^\d+$/ && Long.parseLong(raw) > RetryAfter.DEFAULT_MAX_SECONDS) state = 'clamped'
        else if (seconds == 0L && !(raw == '0')) state = 'past'
        else if (raw ==~ /^\d+$/) state = 'delta'
        else state = 'http_date'
        dispatch.hint(state, seconds == null ? null : seconds * 1000L)
    }

    static String rateLimitReason(int status, String body) {
        if (status == 429) return 'http_429'
        if (status != 403 || !body) return null
        if (body.contains('"userRateLimitExceeded"')) return 'userRateLimitExceeded'
        if (body.contains('"rateLimitExceeded"')) return 'rateLimitExceeded'
        null
    }

    static String classifyStatus(int status, String reason) {
        if (reason) return 'rate_limit'
        if (status == 401) return 'authentication'
        if (status == 403) return 'authorization'
        if (status == 429) return 'rate_limit'
        'http_status'
    }
}

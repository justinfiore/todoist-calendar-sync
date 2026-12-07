package todoistcaldavsync.planner.adapters

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import todoistcaldavsync.planner.observability.HttpDispatchObserver
import todoistcaldavsync.planner.observability.RunDiagnostics
import todoistcaldavsync.planner.recurrence.TodoistDue
import todoistcaldavsync.planner.util.RetryAfter

import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.util.function.Function

/**
 * Production Todoist REST adapter. Reads active tasks/projects and owns the one
 * planner mutation: changing a task's due datetime. Deadline mutation is
 * deliberately refused at this boundary.
 *
 * GETs retry boundedly for transient status codes. Writes are at-most-once: an
 * ambiguous failed write is surfaced for reconciliation rather than replayed.
 */
final class TodoistRestGateway implements TodoistScheduleGateway, TodoistMigrationGateway {
    static final String DEFAULT_BASE_URL = 'https://api.todoist.com/api/v1'
    static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10)
    static final int DEFAULT_PAGE_SIZE = 200
    static final int DEFAULT_MAX_PAGES = 100

    private final URI baseUri
    private final String tokenEnv
    private final Function<String, String> secretResolver
    private final Duration timeout
    private final int maxPages
    private final long maxResponseBytes
    private final HttpClient client
    private volatile String lastSyncToken
    private final boolean includeProjectNames
    private final Closure<Instant> clock
    private final Closure sleeper
    private final Object cooldownLock = new Object()
    private Instant retryAt = Instant.MIN
    private int rateLimitStreak

    TodoistRestGateway(Map options = [:]) {
        String rawBase = (options.baseUrl ?: options.base_url ?: DEFAULT_BASE_URL).toString()
        this.baseUri = validateBaseUri(URI.create(rawBase), options.allowInsecureHttp == true)
        this.tokenEnv = (options.tokenEnv ?: options.token_env ?: 'TODOIST_ACCESS_TOKEN').toString()
        String tokenOverride = options.tokenOverride?.toString()
        def resolver = options.secretResolver
        this.secretResolver = resolver != null
            ? ({ String name -> resolver.call(name) } as Function<String, String>)
            : ({ String name -> tokenOverride != null ? tokenOverride : System.getenv(name) } as Function<String, String>)
        this.timeout = options.timeout instanceof Duration ? options.timeout as Duration : DEFAULT_TIMEOUT
        this.maxPages = options.maxPages != null ? options.maxPages as int : DEFAULT_MAX_PAGES
        this.maxResponseBytes = options.maxResponseBytes != null ? options.maxResponseBytes as long : 1_048_576L
        this.includeProjectNames = options.includeProjectNames != false
        this.clock = options.clock ?: { Instant.now() }
        this.sleeper = options.sleeper ?: { long millis -> Thread.sleep(millis) }
        if (!tokenEnv || timeout.isZero() || timeout.isNegative() || maxPages < 1 || maxPages > 1000 || maxResponseBytes < 1) {
            throw new IllegalArgumentException('Todoist token_env, positive timeout/max_response_bytes, and max_pages 1..1000 are required')
        }
        this.client = options.httpClient instanceof HttpClient
            ? options.httpClient as HttpClient
            : HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build()
    }

    URI getBaseUri() { baseUri }
    String getLastSyncToken() { lastSyncToken }
    String getTokenEnv() { tokenEnv }

    @Override
    List<Map> fetchTasks() {
        List<Map> tasks = fetchCollection('/tasks', 'tasks_list')
        if (!includeProjectNames || tasks.isEmpty()) {
            return immutableCopies(tasks)
        }
        Map<String, String> projects = fetchCollection('/projects', 'projects_list').collectEntries { Map p ->
            p.id != null ? [(p.id.toString()): (p.name ?: '').toString()] : [:]
        }
        return immutableCopies(tasks.collect { Map task ->
            Map copy = new LinkedHashMap(task)
            if (!copy.project_name && copy.project_id != null) {
                copy.project_name = projects[copy.project_id.toString()]
            }
            copy
        })
    }

    @Override
    Map fetchAccountIdentity() {
        GatewayResponse response = sendReadWithRetry('/user', null, 'account_get')
        requireSuccess(response, 'read authenticated Todoist identity')
        def parsed = parseJson(response.body(), 'user')
        if (!(parsed instanceof Map) || !parsed.id || !parsed.email) {
            throw new TodoistGatewayException('SCHEMA', 'Todoist authenticated identity is incomplete')
        }
        Collections.unmodifiableMap([id: parsed.id.toString(), email: parsed.email.toString()])
    }

    @Override
    Map fetchTask(String taskId) {
        if (!taskId) throw new IllegalArgumentException('taskId is required')
        GatewayResponse response = sendReadWithRetry("/tasks/${segment(taskId)}", null, 'task_get')
        if (response.statusCode() == 404) return null
        requireSuccess(response, 'read task')
        Object parsed = parseJson(response.body(), 'task')
        if (!(parsed instanceof Map)) throw new TodoistGatewayException('SCHEMA', 'Todoist task response must be an object')
        Collections.unmodifiableMap(new LinkedHashMap(parsed as Map))
    }

    @Override
    TodoistCommandResult updateRecurringDue(String taskId, TodoistDue liveDue,
                                             String replacementDate, String commandId) {
        if (!taskId || !replacementDate || !validUuid(commandId)) {
            throw new IllegalArgumentException('taskId, replacementDate, and UUID commandId are required')
        }
        if (liveDue == null || !liveDue.recurring || !liveDue.completeRecurrenceTuple()) {
            throw new IllegalArgumentException('A complete live recurring Due tuple is required')
        }
        sendItemUpdate(taskId, commandId, [due: liveDue.syncTuple(replacementDate)])
    }

    @Override
    TodoistCommandResult updateLifecycleFields(LifecycleMutation mutation) {
        if (mutation == null) throw new IllegalArgumentException('validated lifecycle mutation is required')
        Map args = [:]
        if (mutation.deadlineDate != null) args.deadline = [date: mutation.deadlineDate]
        if (mutation.labels != null) args.labels = mutation.labels
        if (mutation.description != null) args.description = mutation.description
        sendItemUpdate(mutation.taskId, mutation.commandId, args)
    }

    @Override
    TodoistSyncPage syncItems(String syncToken) {
        String token = syncToken ?: '*'
        Map response = sendSyncForm([
            sync_token: token,
            resource_types: JsonOutput.toJson(['items'])
        ], false)
        String replacement = response.sync_token?.toString()
        if (!replacement || !(response.items instanceof List)) {
            throw new TodoistGatewayException('SCHEMA', 'Todoist items Sync response is incomplete')
        }
        boolean full = token == '*'
        if (full && !response.full_sync_date_utc) {
            throw new TodoistGatewayException('SCHEMA', 'Todoist full items Sync response lacks full_sync_date_utc')
        }
        new TodoistSyncPage(replacement, full, response.full_sync_date_utc?.toString(),
            (response.items as List).collect {
                if (!(it instanceof Map)) throw new TodoistGatewayException('SCHEMA', 'Todoist Sync item must be an object')
                new LinkedHashMap(it as Map)
            })
    }

    @Override
    void updateTaskDue(String taskId, String dueDateTimeIso) {
        if (!taskId || !dueDateTimeIso) {
            throw new IllegalArgumentException('taskId and dueDateTimeIso are required')
        }
        // Intentionally exactly one allowed field. Do not add deadline here.
        byte[] body = JsonOutput.toJson([due_datetime: dueDateTimeIso]).getBytes(StandardCharsets.UTF_8)
        GatewayResponse response = send('POST', "/tasks/${segment(taskId)}", null, body, 'task_due_update')
        requireSuccess(response, 'update task due')
    }

    @Override
    TodoistCommandResult updateTaskDuration(String taskId, int minutes, String commandId) {
        if (!taskId || minutes <= 0 || !validUuid(commandId)) {
            throw new IllegalArgumentException('taskId, positive whole minutes, and UUID commandId are required')
        }
        sendItemUpdate(taskId, commandId, [duration: [amount: minutes, unit: 'minute']])
    }

    @Override
    void updateTaskDeadline(String taskId, String deadlineIso) {
        throw new UnsupportedOperationException(
            'Ordinary planner writes do not mutate Deadline. Use updateAuthorizedDeadline from a validated risk reply.')
    }

    /**
     * Exact authorized Deadline edit. Not used by preview, warning generation, or Calendar apply.
     * The command id is the caller's stable receipt id so a redelivery is not a new write.
     */
    TodoistCommandResult updateAuthorizedDeadline(String taskId, String deadlineDate, String commandId) {
        if (!taskId || !(deadlineDate ==~ /\d{4}-\d{2}-\d{2}/) || !validUuid(commandId)) {
            throw new IllegalArgumentException('taskId, YYYY-MM-DD deadline, and UUID commandId are required')
        }
        sendItemUpdate(taskId, commandId, [deadline: [date: deadlineDate]])
    }

    TodoistCommandResult updateAuthorizedPriority(String taskId, int apiPriority, String commandId) {
        if (!taskId || apiPriority < 1 || apiPriority > 4 || !validUuid(commandId)) {
            throw new IllegalArgumentException('taskId, API priority 1..4, and UUID commandId are required')
        }
        sendItemUpdate(taskId, commandId, [priority: apiPriority])
    }

    private TodoistCommandResult sendItemUpdate(String taskId, String commandId, Map fields) {
        Map command = [type: 'item_update', uuid: commandId,
                       args: new LinkedHashMap([id: taskId] + fields)]
        Map response
        try {
            response = sendSyncForm([commands: JsonOutput.toJson([command])], true)
        } catch (TodoistGatewayException e) {
            if (e.classification == 'AMBIGUOUS_WRITE') {
                RunDiagnostics.current()?.noteCommand('ambiguous')
                return new TodoistCommandResult(TodoistCommandState.AMBIGUOUS, commandId)
            }
            throw e
        }
        if (!(response.sync_status instanceof Map) || !response.sync_status.containsKey(commandId)) {
            RunDiagnostics.current()?.noteCommand('ambiguous')
            return new TodoistCommandResult(TodoistCommandState.AMBIGUOUS, commandId)
        }
        Object status = response.sync_status[commandId]
        if (status == 'ok') {
            if (response.sync_token) lastSyncToken = response.sync_token.toString()
            RunDiagnostics.current()?.noteCommand('committed')
            return new TodoistCommandResult(TodoistCommandState.COMMITTED, commandId)
        }
        String code = status instanceof Map ? (status.error_code ?: status.error)?.toString() : 'rejected'
        RunDiagnostics.current()?.noteCommand('rejected')
        new TodoistCommandResult(TodoistCommandState.REJECTED, commandId, code)
    }

    private Map sendSyncForm(Map<String, String> fields, boolean mutation) {
        String form = fields.collect { k, v -> "${queryValue(k)}=${queryValue(v)}" }.join('&')
        String token
        HttpDispatchObserver observer = null
        try {
            token = resolveToken()
            observer = HttpDispatchObserver.begin('todoist', mutation ? 'item_update' : 'items_sync', 'none', false)
            awaitCooldown(observer)
            URI uri = resolve('/sync', null)
            HttpRequest request = HttpRequest.newBuilder(uri).timeout(timeout)
                .header('Authorization', "Bearer ${token}")
                .header('Accept', 'application/json')
                .header('Content-Type', 'application/x-www-form-urlencoded')
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8)).build()
            HttpResponse<InputStream> raw = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
            observer.headers(raw.statusCode(), raw.headers(), null)
            observeRateLimit(raw.statusCode(), raw.headers())
            String body = readBounded(raw.body())
            if (raw.statusCode() < 200 || raw.statusCode() >= 300) {
                observer.failure(raw.statusCode(), HttpDispatchObserver.classifyStatus(raw.statusCode(),
                    raw.statusCode() == 429 ? 'http_429' : null))
                throw new TodoistGatewayException('HTTP_STATUS',
                    "Todoist Sync failed with HTTP ${raw.statusCode()}", null, raw.statusCode())
            }
            Object parsed = parseJson(body, 'Sync')
            if (!(parsed instanceof Map)) {
                observer.processing(raw.statusCode())
                throw new TodoistGatewayException('SCHEMA', 'Todoist Sync response must be an object')
            }
            observer.success(raw.statusCode())
            parsed as Map
        } catch (InterruptedException e) {
            observer?.transport(e)
            Thread.currentThread().interrupt()
            throw new TodoistGatewayException(mutation ? 'AMBIGUOUS_WRITE' : 'INTERRUPTED', 'Todoist Sync interrupted', e)
        } catch (TodoistGatewayException e) { throw e }
        catch (Exception e) {
            observer?.transport(e)
            throw new TodoistGatewayException(mutation ? 'AMBIGUOUS_WRITE' : 'TRANSPORT', 'Todoist Sync failed', e)
        } finally { token = null }
    }

    private static Object parseJson(String body, String operation) {
        try { new JsonSlurper().parseText(body ?: '{}') }
        catch (Exception e) { throw new TodoistGatewayException('SCHEMA', "Todoist ${operation} returned malformed JSON", e) }
    }

    private static boolean validUuid(String value) {
        try { UUID.fromString(value); true } catch (Exception ignored) { false }
    }

    private List<Map> fetchCollection(String path, String operation = 'tasks_list') {
        List<Map> rows = []
        String cursor = null
        Set<String> seen = new HashSet<>()
        for (int page = 0; page < maxPages; page++) {
            String query = "limit=${DEFAULT_PAGE_SIZE}" + (cursor ? "&cursor=${queryValue(cursor)}" : '')
            GatewayResponse response = sendReadWithRetry(path, query, operation, cursor ? 'continuation' : 'initial')
            requireSuccess(response, "read ${path}")
            def parsed
            try {
                parsed = new JsonSlurper().parseText(response.body() ?: '[]')
            } catch (Exception e) {
                throw new TodoistGatewayException('SCHEMA', "Todoist ${path} returned malformed JSON", e)
            }
            List pageRows
            String next = null
            if (parsed instanceof List) {
                pageRows = parsed as List
            } else if (parsed instanceof Map) {
                def data = parsed.containsKey('results') ? parsed.results :
                    (parsed.containsKey('tasks') ? parsed.tasks :
                        (parsed.containsKey('projects') ? parsed.projects : parsed.items))
                if (!(data instanceof List)) {
                    throw new TodoistGatewayException('SCHEMA', "Todoist ${path} response missing results list")
                }
                pageRows = data as List
                next = (parsed.next_cursor ?: parsed.nextCursor)?.toString()
            } else {
                throw new TodoistGatewayException('SCHEMA', "Todoist ${path} response has invalid root")
            }
            pageRows.each { row ->
                if (!(row instanceof Map)) {
                    throw new TodoistGatewayException('SCHEMA', "Todoist ${path} result must be an object")
                }
                rows << new LinkedHashMap(row as Map)
            }
            if (!next) return rows
            if (!seen.add(next)) {
                throw new TodoistGatewayException('SCHEMA', "Todoist ${path} repeated pagination cursor")
            }
            cursor = next
        }
        throw new TodoistGatewayException('PAGINATION', "Todoist ${path} exceeded max_pages=${maxPages}")
    }

    private GatewayResponse sendReadWithRetry(String path, String query, String operation = 'tasks_list',
                                              String pageKind = 'none') {
        GatewayResponse last
        String logical = UUID.randomUUID().toString()
        for (int attempt = 1; attempt <= 3; attempt++) {
            last = send('GET', path, query, null, operation, pageKind, attempt > 1, logical)
            boolean terminal = !(last.statusCode() == 429 || last.statusCode() >= 500) || attempt == 3
            if (terminal) {
                if (attempt == 3 && last.statusCode() == 429) last.observer?.exhausted()
                if (last.statusCode() >= 200 && last.statusCode() < 300) last.observer?.success(last.statusCode())
                else last.observer?.failure(last.statusCode(), last.statusCode() == 429 ? 'rate_limit' : 'http_status')
                return last
            }
            if (last.statusCode() != 429) {
                last.observer?.backoff('http', 0L, 0L)
            }
        }
        return last
    }

    private GatewayResponse send(String method, String path, String query, byte[] body,
                                 String operation = null, String pageKind = 'none', boolean retry = false,
                                 String logical = null) {
        String token
        HttpDispatchObserver observer = null
        try {
            token = resolveToken()
            observer = HttpDispatchObserver.begin('todoist', operation ?: operationFor(path), pageKind, retry, logical)
            awaitCooldown(observer)
            URI uri = resolve(path, query)
            def builder = HttpRequest.newBuilder(uri).timeout(timeout)
                .header('Authorization', "Bearer ${token}")
                .header('Accept', 'application/json')
            if (body != null) {
                builder.header('Content-Type', 'application/json')
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(body))
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody())
            }
            HttpResponse<InputStream> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
            observeRateLimit(response.statusCode(), response.headers())
            String content = readBounded(response.body())
            observer.headers(response.statusCode(), response.headers(), response.statusCode() == 429 ? '{"reason":"http_429"}' : null)
            GatewayResponse gateway = new GatewayResponse(response.statusCode(), content, observer)
            boolean retryableRead = method == 'GET' && (response.statusCode() == 429 || response.statusCode() >= 500)
            if (!retryableRead) {
                if (response.statusCode() >= 200 && response.statusCode() < 300) observer.success(response.statusCode())
                else observer.failure(response.statusCode(), HttpDispatchObserver.classifyStatus(response.statusCode(),
                    response.statusCode() == 429 ? 'http_429' : null))
            }
            return gateway
        } catch (InterruptedException e) {
            observer?.transport(e)
            Thread.currentThread().interrupt()
            throw new TodoistGatewayException(isMutation(method) ? 'AMBIGUOUS_WRITE' : 'INTERRUPTED',
                "Todoist ${method} request interrupted", e)
        } catch (TodoistGatewayException e) {
            if (e.classification == 'CONTENT') observer?.processing(0)
            if (isMutation(method) && e.classification == 'CONTENT') {
                throw new TodoistGatewayException('AMBIGUOUS_WRITE',
                    "Todoist ${method} response could not be consumed after the mutation was sent", e)
            }
            throw e
        } catch (Exception e) {
            if (e instanceof TodoistGatewayException && e.classification == 'AUTHENTICATION') {
                HttpDispatchObserver.notePreDispatch('todoist')
            } else observer?.transport(e)
            throw new TodoistGatewayException(isMutation(method) ? 'AMBIGUOUS_WRITE' : 'TRANSPORT',
                "Todoist ${method} request failed", e)
        } finally {
            token = null
        }
    }

    /** Shared by all daemon loops through their single Todoist gateway. */
    private void observeRateLimit(int status, java.net.http.HttpHeaders headers) {
        synchronized (cooldownLock) {
            Instant now = clock.call()
            if (status == 429) {
                rateLimitStreak = Math.min(rateLimitStreak + 1, 7)
                long fallback = Math.min(60_000L, 1000L << (rateLimitStreak - 1))
                Long seconds = RetryAfter.parseSeconds(headers.map(), now)
                long delay = Math.max(fallback, seconds == null ? 0L : seconds * 1000L)
                Instant next = now.plusMillis(delay)
                if (next.isAfter(retryAt)) retryAt = next
            } else if (status >= 200 && status < 300 && !now.isBefore(retryAt)) {
                rateLimitStreak = 0
            }
        }
    }

    private void awaitCooldown(HttpDispatchObserver observer) {
        // Sleep outside the monitor so a later 429 can extend the shared deadline.
        while (true) {
            long delay
            synchronized (cooldownLock) {
                Instant now = clock.call()
                delay = now.isBefore(retryAt) ? Duration.between(now, retryAt).toMillis() : 0L
            }
            if (delay == 0L) return
            Instant before = clock.call()
            try { sleeper.call(delay) }
            finally {
                observer.backoff('http', delay, Duration.between(before, clock.call()).toMillis())
            }
        }
    }

    private static String operationFor(String path) {
        if (path?.startsWith('/projects')) return 'projects_list'
        if (path == '/user') return 'account_get'
        if (path ==~ /\/tasks\/.+/) return 'task_get'
        'tasks_list'
    }

    private String readBounded(InputStream input) {
        input.withCloseable { stream ->
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(maxResponseBytes, 8192L))
            byte[] buffer = new byte[8192]
            long total = 0L
            int count
            while ((count = stream.read(buffer)) != -1) {
                total += count
                if (total > maxResponseBytes) {
                    throw new TodoistGatewayException('CONTENT', 'Todoist response exceeded max_response_bytes')
                }
                out.write(buffer, 0, count)
            }
            out.toString(StandardCharsets.UTF_8)
        }
    }

    private static boolean isMutation(String method) {
        method in ['POST', 'PUT', 'PATCH', 'DELETE']
    }

    private String resolveToken() {
        String token
        try { token = secretResolver.apply(tokenEnv) } catch (Exception e) {
            HttpDispatchObserver.notePreDispatch('todoist')
            throw new TodoistGatewayException('AUTHENTICATION', 'Todoist credential could not be resolved', e)
        }
        if (!token?.trim()) {
            HttpDispatchObserver.notePreDispatch('todoist')
            throw new TodoistGatewayException('AUTHENTICATION', 'Todoist credential is unavailable')
        }
        token.trim()
    }

    private URI resolve(String path, String query) {
        String base = baseUri.toString().replaceAll('/+$', '')
        URI.create(base + path + (query ? '?' + query : ''))
    }

    private static void requireSuccess(GatewayResponse response, String operation) {
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new TodoistGatewayException('HTTP_STATUS',
                "Todoist ${operation} failed with HTTP ${response.statusCode()}", null, response.statusCode())
        }
    }

    private static URI validateBaseUri(URI uri, boolean allowHttp) {
        String scheme = uri.scheme?.toLowerCase(Locale.ROOT)
        if (!uri.host || !(scheme == 'https' || (allowHttp && scheme == 'http'))) {
            throw new IllegalArgumentException('Todoist base_url must be an absolute HTTPS URL')
        }
        if (uri.userInfo || uri.fragment || uri.query) {
            throw new IllegalArgumentException('Todoist base_url must not contain user-info, query, or fragment')
        }
        uri
    }

    private static String segment(String value) { URLEncoder.encode(value, StandardCharsets.UTF_8).replace('+', '%20') }
    private static String queryValue(String value) { URLEncoder.encode(value, StandardCharsets.UTF_8) }
    private static List<Map> immutableCopies(List<Map> rows) {
        Collections.unmodifiableList(rows.collect { Collections.unmodifiableMap(new LinkedHashMap(it)) })
    }

    static final class TodoistGatewayException extends RuntimeException {
        final String classification
        final Integer statusCode
        TodoistGatewayException(String classification, String message, Throwable cause = null,
                                Integer statusCode = null) {
            super(message, cause); this.classification = classification; this.statusCode = statusCode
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
    }
}

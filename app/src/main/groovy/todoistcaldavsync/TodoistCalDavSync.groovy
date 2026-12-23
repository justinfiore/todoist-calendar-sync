package todoistcaldavsync

import org.apache.commons.codec.binary.Base32
import java.time.*;
import org.apache.commons.lang3.*
import java.text.ParseException;
import org.apache.log4j.PropertyConfigurator
import groovy.util.logging.*
import groovy.yaml.YamlSlurper
import groovy.yaml.YamlBuilder
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.apache.commons.io.*
import org.apache.commons.io.filefilter.*
import java.text.SimpleDateFormat
import net.fortuna.ical4j.data.CalendarBuilder;
import net.fortuna.ical4j.model.*;
import net.fortuna.ical4j.model.component.CalendarComponent;
import net.fortuna.ical4j.model.Calendar;
import net.fortuna.ical4j.model.component.VEvent;
import net.fortuna.ical4j.model.property.DtStart;
import net.fortuna.ical4j.model.property.Summary;
import net.fortuna.ical4j.model.property.Description;
import net.fortuna.ical4j.model.property.Duration;
import net.fortuna.ical4j.model.property.Uid;
import net.fortuna.ical4j.model.property.ProdId;
import net.fortuna.ical4j.model.property.Version;
import net.fortuna.ical4j.model.property.Priority;
import net.fortuna.ical4j.model.property.Color;
import net.fortuna.ical4j.model.property.CalScale;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager
import org.apache.http.pool.PoolStats
import com.github.caldav4j.CalDAVCollection;
import com.github.caldav4j.util.ICalendarUtils;
import com.github.caldav4j.CalDAVConstants;
import com.github.caldav4j.exceptions.ResourceNotFoundException
import com.github.caldav4j.exceptions.BadStatusException
import java.util.concurrent.TimeUnit
import java.nio.file.Path
import groovy.cli.picocli.CliBuilder
import com.google.api.client.auth.oauth2.Credential;
import todoistcaldavsync.planner.ProductionPlannerOrchestrator
import todoistcaldavsync.planner.SmartPlannerDaemon
import todoistcaldavsync.planner.ai.AiSubscriptionAuthOperation
import todoistcaldavsync.planner.config.PlannerConfig
import todoistcaldavsync.planner.messaging.SlackAppManifest
import todoistcaldavsync.planner.messaging.SlackSocketModeMessagingSurface
import todoistcaldavsync.planner.state.DeliveryLedger
import todoistcaldavsync.planner.domain.Approval
import todoistcaldavsync.planner.ProductionIntegrationConfig
import todoistcaldavsync.planner.oauth.GoogleOAuthBootstrapMode
import todoistcaldavsync.planner.oauth.GoogleOAuthBootstrapService
import todoistcaldavsync.planner.oauth.GoogleTokenInfoLegacyOAuthCredentialVerifier
import todoistcaldavsync.planner.oauth.JsonFileLegacyGoogleOAuthCredentialSource
import todoistcaldavsync.planner.oauth.LegacyGoogleOAuthQaImportOperation
import todoistcaldavsync.planner.qa.QaCalendarProvisioningService
import todoistcaldavsync.planner.qa.QaCalendarSpec
import todoistcaldavsync.planner.adapters.CalDavHttpGateway
import todoistcaldavsync.planner.adapters.CalendarCursorExpiredException
import todoistcaldavsync.planner.adapters.CalendarReadGateway
import todoistcaldavsync.planner.adapters.TodoistRestGateway
import todoistcaldavsync.planner.domain.CalendarEvent
import todoistcaldavsync.planner.domain.Task
import todoistcaldavsync.planner.recurrence.GuardedRecurringDueUpdate
import todoistcaldavsync.planner.writeback.CalendarWritebackDecision
import todoistcaldavsync.planner.writeback.CalendarWritebackStore
import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport
import org.apache.commons.io.output.AppendableWriter


@Slf4j
class TodoistCalDavSync {

    public static void showHelp(cli) {
        cli.usage()
    }
    
    public static void main(String[] args) {
        int code = run(args, System.out, System.err)
        if (code != 0) System.exit(code)
    }

    /** Main command dispatcher retained on the legacy entry point; composition lives elsewhere. */
    static int run(String[] args, Appendable out = System.out, Appendable err = System.err,
                   Closure oauthBootstrapFactory = { googleConfig -> GoogleOAuthBootstrapService.production() },
                   Closure legacyQaImportFactory = { googleConfig ->
                       def transport = GoogleNetHttpTransport.newTrustedTransport()
                       LegacyGoogleOAuthQaImportOperation.production(googleConfig.accountEmail,
                           googleConfig.tokenStoreDir, googleConfig.qaTokenStoreDir,
                           new JsonFileLegacyGoogleOAuthCredentialSource(),
                           new GoogleTokenInfoLegacyOAuthCredentialVerifier(transport))
                   },
                   Closure qaCalendarProvisioningFactory = { googleConfig, qaRoot, stateFile ->
                       new QaCalendarProvisioningService(config: googleConfig, qaRoot: qaRoot, stateFile: stateFile)
                   },
                   Closure aiAuthFactory = { aiConfig -> new AiSubscriptionAuthOperation(aiConfig) },
                   Closure plannerFactory = { configFile -> new ProductionPlannerOrchestrator(configFile) }) {
        def cli = new CliBuilder(usage: 'TodoistCalDavSync -f config.yaml -l log4j.groovy [--operation OP]',
            writer: new PrintWriter(new AppendableWriter(out), true))
        cli.setFooter('Operations: legacy-sync (default), slack-app-manifest (no config or credentials required), google-oauth-bootstrap, google-oauth-bootstrap-qa, google-oauth-import-legacy-qa, google-qa-calendars-list, google-qa-calendars-provision, ai-auth-login, ai-auth-status, ai-auth-logout, planner-daemon, planner-sync, planner-sync-preview, planner-migrate, capacity, preview, apply, apply-safe, deliver, feedback, apply-decision, ai-suggest')
        cli.f(args: 1, argName: "configFile", "Specify the YAML config file to use")
        cli.l(args: 1, argName: "log4j.groovy", "the Log4j Configuration groovy file")
        cli.h(longOpt: 'help', args: 0, 'Show the help')
        cli._(longOpt: 'operation', args: 1, argName: 'operation', 'Operation (default: legacy-sync)')
        cli._(longOpt: 'slack-app-name', args: 1, argName: 'name', 'Manifest app/bot name (default: SmartPlanner)')
        cli._(longOpt: 'slack-channel-types', args: 1, argName: 'public|private|both', 'Manifest channel access (default: public)')
        cli._(longOpt: 'slack-command', args: 1, argName: '/command', 'Manifest slash command (default: /smartplanner)')
        cli._(longOpt: 'range-start', args: 1, argName: 'instant', 'ISO-8601 range start')
        cli._(longOpt: 'range-end', args: 1, argName: 'instant', 'ISO-8601 exclusive range end')
        cli._(longOpt: 'format', args: 1, argName: 'format', 'capacity format: markdown|json')
        cli._(longOpt: 'plan-id', args: 1, argName: 'id', 'Stored plan id')
        cli._(longOpt: 'previous-plan-id', args: 1, argName: 'id', 'Explicit stability baseline plan id')
        cli._(longOpt: 'approval', args: 1, argName: 'file', 'Exact approval JSON/YAML file')
        cli._(longOpt: 'migration-step', args: 1, argName: 'step', 'planner-migrate: inventory (default), status, approve-delete, delete, reconstruct, verify, release-sync, release-planning, review-rollback, rollback')
        cli._(longOpt: 'migration-kind', args: 1, argName: 'kind', 'legacy (default) or date-markers (approve-upgrade and upgrade replace deletion/reconstruction)')
        cli._(longOpt: 'kind', args: 1, argName: 'kind', 'Message kind (omit for deliver-due)')
        cli._(longOpt: 'feedback', args: 1, argName: 'command', 'Structured feedback command')
        cli._(longOpt: 'actor', args: 1, argName: 'id', 'Feedback actor id')
        cli._(longOpt: 'correlation-id', args: 1, argName: 'id', 'Feedback/AI correlation id')
        cli._(longOpt: 'message-id', args: 1, argName: 'id', 'Provider message id for idempotency')
        cli._(longOpt: 'decision-id', args: 1, argName: 'id', 'Stored decision id')
        cli._(longOpt: 'ai-type', args: 1, argName: 'type', 'Allowed bounded AI suggestion type')
        cli._(longOpt: 'ai-provider', args: 1, argName: 'codex|grok', 'Subscription authentication provider')
        cli._(longOpt: 'auth-flow', args: 1, argName: 'device|browser', 'Vendor login flow (default: device)')
        cli._(longOpt: 'remote', args: 0, 'Perform one remote entitlement check for ai-auth-status')
        cli._(longOpt: 'json', args: 0, 'Emit machine-readable AI authentication status')
        cli._(longOpt: 'confirm-legacy-qa-import', args: 0, 'Explicitly confirm operator-only legacy import to QA')
        cli._(longOpt: 'input-reference', args: 1, argName: 'reference', 'Explicit legacy OAuth credential input reference')
        cli._(longOpt: 'confirm-dedicated-qa-account', args: 0, 'Confirm the configured account is dedicated to isolated QA')
        cli._(longOpt: 'qa-calendar', args: 1, argName: 'alias|role|name[;...]', 'Semicolon-separated named QA calendars to provision')
        def options = cli.parse(args)
        if (!options) return 2
        if (options.h || options.help) {
            cli.usage()
            return 0
        }
        String operation = optionString(options, 'operation') ?: 'legacy-sync'
        List<String> manifestOptions = ['slack-app-name', 'slack-channel-types', 'slack-command']
        if (operation == 'slack-app-manifest') {
            try {
                // Inspect parsed options, not raw argv: values may themselves contain dashes.
                def supplied = options.getParseResult().matchedOptions()
                if (supplied.any { spec -> !spec.names().any { it in (['--operation'] + manifestOptions.collect { '--' + it }) } } ||
                    !options.arguments().empty) {
                    throw new IllegalArgumentException('Only --slack-app-name, --slack-channel-types, and --slack-command are allowed with slack-app-manifest')
                }
                out.append(SlackAppManifest.render(
                    options.hasOption('slack-app-name') ? options.getProperty('slack-app-name').toString() : 'SmartPlanner',
                    options.hasOption('slack-channel-types') ? options.getProperty('slack-channel-types').toString() : 'public',
                    options.hasOption('slack-command') ? options.getProperty('slack-command').toString() : '/smartplanner'))
                return 0
            } catch (IllegalArgumentException e) {
                err.append("Error: ${e.message}\n")
                return 2
            }
        }
        if (manifestOptions.any { options.hasOption(it) }) {
            err.append('Error: manifest options require --operation slack-app-manifest\n')
            return 2
        }
        if (!options.f) {
            err.append('Error: you must specify the config file\n')
            return 2
        }
        if (!options.l) {
            err.append('Error: you must specify the log4j file\n')
            return 2
        }
        try {
            File configFile = new File(options.f.toString())
            Set<String> authOperations = ['ai-auth-login', 'ai-auth-status', 'ai-auth-logout'] as Set
            if (!(operation in authOperations)) {
                def logConfig = new ConfigSlurper().parse(new File(options.l.toString()).toURI().toURL())
                PropertyConfigurator.configure(logConfig.toProperties())
                org.slf4j.bridge.SLF4JBridgeHandler.removeHandlersForRootLogger()
                java.util.logging.Logger.getLogger('').level = java.util.logging.Level.ALL
                org.slf4j.bridge.SLF4JBridgeHandler.install()
                log.info('----------------------------------------------------------------')
            }
            Set<String> supportedOperations = ['legacy-sync', 'planner-daemon', 'planner-sync', 'planner-sync-preview', 'planner-migrate', 'capacity', 'preview', 'apply', 'apply-safe',
                'deliver', 'feedback', 'apply-decision', 'ai-suggest',
                'ai-auth-login', 'ai-auth-status', 'ai-auth-logout',
                'google-oauth-bootstrap', 'google-oauth-bootstrap-qa', 'google-oauth-import-legacy-qa',
                'google-qa-calendars-list', 'google-qa-calendars-provision'] as Set
            if (!supportedOperations.contains(operation)) {
                throw new IllegalArgumentException("Unsupported operation: ${operation}")
            }
            if (!(operation in ['google-qa-calendars-list', 'google-qa-calendars-provision']) &&
                (options.hasOption('confirm-dedicated-qa-account') || optionString(options, 'qa-calendar'))) {
                throw new IllegalArgumentException('QA calendar provisioning options are refused by normal planner operations')
            }
            if (operation in authOperations) {
                List<String> refused = ['range-start', 'range-end', 'format', 'plan-id', 'previous-plan-id',
                    'approval', 'kind', 'feedback', 'actor', 'correlation-id', 'message-id', 'decision-id',
                    'ai-type', 'qa-calendar', 'input-reference']
                if (refused.any { options.hasOption(it) }) {
                    throw new IllegalArgumentException('Planner and provisioning arguments are refused by AI authentication operations')
                }
                String provider = requiredOption(options, 'ai-provider')
                String flow = optionString(options, 'auth-flow') ?: 'device'
                if (operation != 'ai-auth-login' && options.hasOption('auth-flow')) {
                    throw new IllegalArgumentException('--auth-flow is allowed only with ai-auth-login')
                }
                Map root = new YamlSlurper().parse(configFile) as Map
                def service = aiAuthFactory.call(PlannerConfig.fromMap(root).ai)
                if (service == null) throw new IllegalArgumentException('AI authentication service is unavailable')
                return service.execute(operation, provider, flow, options.hasOption('remote'),
                    options.hasOption('json'), out, err)
            }
            if (operation == 'legacy-sync') {
                File stateFile = new File(configFile.parentFile, configFile.name.replace('.conf', '.state'))
                new TodoistCalDavSync(configFile, stateFile).syncLoop()
                return 0
            }
            if (operation in ['google-oauth-bootstrap', 'google-oauth-bootstrap-qa']) {
                boolean qa = operation == 'google-oauth-bootstrap-qa'
                Map root = new YamlSlurper().parse(configFile) as Map
                def bootstrapConfig = ProductionIntegrationConfig.fromMapForGoogleOAuthBootstrap(
                    root, configFile.absoluteFile.parentFile.toPath(), qa)
                def google = bootstrapConfig.calendarProvider.googleCalendarApi
                def bootstrapService = oauthBootstrapFactory.call(google)
                if (bootstrapService == null) throw new IllegalArgumentException('Google OAuth bootstrap service is unavailable')
                bootstrapService.bootstrap(google,
                    qa ? GoogleOAuthBootstrapMode.QA : GoogleOAuthBootstrapMode.NORMAL, out)
                return 0
            }
            if (operation == 'google-oauth-import-legacy-qa') {
                if (!options.hasOption('confirm-legacy-qa-import')) {
                    throw new IllegalArgumentException('--confirm-legacy-qa-import is required')
                }
                String inputReference = requiredOption(options, 'input-reference')
                Map root = new YamlSlurper().parse(configFile) as Map
                def importConfig = ProductionIntegrationConfig.fromMapForGoogleOAuthBootstrap(
                    root, configFile.absoluteFile.parentFile.toPath(), true)
                def google = importConfig.calendarProvider.googleCalendarApi
                def operationService = legacyQaImportFactory.call(google)
                if (operationService == null) throw new IllegalArgumentException('Legacy Google OAuth QA import service is unavailable')
                operationService.importConfirmedReference(inputReference, true)
                out.append('Legacy Google OAuth credential verified and imported to isolated QA store.\n')
                return 0
            }
            if (operation in ['google-qa-calendars-list', 'google-qa-calendars-provision']) {
                if (!options.hasOption('confirm-dedicated-qa-account')) {
                    throw new IllegalArgumentException('--confirm-dedicated-qa-account is required')
                }
                Map root = new YamlSlurper().parse(configFile) as Map
                def provisionConfig = ProductionIntegrationConfig.fromMapForGoogleOAuthBootstrap(
                    root, configFile.absoluteFile.parentFile.toPath(), true)
                def google = provisionConfig.calendarProvider.googleCalendarApi
                Path configDir = configFile.absoluteFile.parentFile.toPath().normalize()
                Path qaRoot = configDir.fileName?.toString() == '.qa' ? configDir : configDir.resolve('.qa')
                Path stateFile = qaRoot.resolve('state/calendar-ids.json')
                def service = qaCalendarProvisioningFactory.call(google, qaRoot, stateFile)
                if (service == null) throw new IllegalArgumentException('QA calendar provisioning service is unavailable')
                def rows
                if (operation == 'google-qa-calendars-list') {
                    rows = service.list()
                } else {
                    String rawSpec = optionString(options, 'qa-calendar')
                    if (!rawSpec) throw new IllegalArgumentException('--qa-calendar is required for QA provisioning')
                    List<QaCalendarSpec> specs = rawSpec.split(/\s*;\s*/).collect { QaCalendarSpec.parse(it) }
                    rows = service.provision(specs)
                }
                out.append(JsonOutput.prettyPrint(JsonOutput.toJson(rows))).append('\n')
                return 0
            }
            def orchestrator = plannerFactory.call(configFile)
            try {
                def json = { value -> JsonOutput.prettyPrint(JsonOutput.toJson(value)) }
                switch (operation) {
                    case 'planner-daemon':
                        if (orchestrator.integrationConfig.daemon.enabled != true) {
                            throw new IllegalArgumentException('planner.daemon.enabled must be true for planner-daemon')
                        }
                        def surface = new SlackSocketModeMessagingSurface(orchestrator.integrationConfig.slack,
                            null, null, null, new DeliveryLedger(orchestrator.integrationConfig.deliveriesDir))
                        def daemon = new SmartPlannerDaemon(orchestrator, surface)
                        Thread shutdownHook = new Thread({ daemon.close() } as Runnable, 'smartplanner-shutdown')
                        Runtime.runtime.addShutdownHook(shutdownHook)
                        try {
                            daemon.start()
                            out.append('SmartPlanner daemon started.\n')
                            daemon.awaitTermination()
                        } finally {
                            try { Runtime.runtime.removeShutdownHook(shutdownHook) } catch (IllegalStateException ignored) {}
                            daemon.close()
                        }
                        break
                    case 'planner-migrate':
                        String migrationKind = optionString(options, 'migration-kind') ?: 'legacy'
                        if (!(migrationKind in ['legacy', 'date-markers'])) throw new IllegalArgumentException('unsupported migration kind')
                        def migration = migrationKind == 'date-markers' ? orchestrator.migration(true) : orchestrator.migration()
                        String step = optionString(options, 'migration-step') ?: 'inventory'
                        Map migrationResult
                        Map migrationApproval = null
                        if (step in ['approve-delete', 'approve-upgrade', 'release-sync', 'release-planning', 'rollback']) {
                            File approvalFile = new File(requiredOption(options, 'approval'))
                            migrationApproval = approvalFile.name.endsWith('.json') ?
                                new JsonSlurper().parse(approvalFile) as Map : new YamlSlurper().parse(approvalFile) as Map
                        }
                        switch (step) {
                            case 'inventory': migrationResult = migration.inventory(); break
                            case 'status': migrationResult = migration.status(); break
                            case 'approve-delete': migrationResult = migration.approveDeletion(migrationApproval); break
                            case 'approve-upgrade': migrationResult = migration.approveDeletion(migrationApproval); break
                            case 'upgrade': migrationResult = migration.upgradeApproved(); break
                            case 'delete': migrationResult = migration.deleteApproved(); break
                            case 'reconstruct': migrationResult = migration.reconstruct(); break
                            case 'verify': migrationResult = migration.verify(); break
                            case 'release-sync': migrationResult = migration.release('sync', migrationApproval); break
                            case 'release-planning': migrationResult = migration.release('planning', migrationApproval); break
                            case 'review-rollback': migrationResult = migration.reviewRollback(); break
                            case 'rollback': migrationResult = migration.rollback(migrationApproval); break
                            default: throw new IllegalArgumentException('unsupported migration step')
                        }
                        out.append(json(migrationResult)).append('\n')
                        break
                    case 'planner-sync':
                    case 'planner-sync-preview':
                        def syncBounds = requireBounds(options)
                        Map syncResult = orchestrator.syncSchedules(syncBounds[0], syncBounds[1], operation == 'planner-sync-preview')
                        out.append(json(syncResult)).append('\n')
                        if (syncResult.status in ['conflict', 'pending']) return 1
                        break
                    case 'capacity':
                        def bounds = requireBounds(options)
                        out.append(orchestrator.capacity(bounds[0], bounds[1], optionString(options, 'format') ?: 'markdown')).append('\n')
                        break
                    case 'preview':
                        def bounds = requireBounds(options)
                        out.append(orchestrator.renderPlan(orchestrator.preview(bounds[0], bounds[1], optionString(options, 'previous-plan-id')))).append('\n')
                        break
                    case 'apply':
                        Approval approval = optionString(options, 'approval') ?
                            ProductionPlannerOrchestrator.loadApproval(new File(optionString(options, 'approval'))) : null
                        out.append(json(orchestrator.apply(requiredOption(options, 'plan-id'), approval).toMap())).append('\n')
                        break
                    case 'apply-safe':
                        out.append(json(orchestrator.applySafe(requiredOption(options, 'plan-id')).toMap())).append('\n')
                        break
                    case 'deliver':
                        out.append(json(orchestrator.deliver(requiredOption(options, 'plan-id'), optionString(options, 'kind'))*.toMap())).append('\n')
                        break
                    case 'feedback':
                        def result = orchestrator.feedback(requiredOption(options, 'plan-id'),
                            requiredOption(options, 'feedback'), requiredOption(options, 'actor'),
                            optionString(options, 'correlation-id'), optionString(options, 'message-id'))
                        out.append(json([accepted: result.accepted, replayed: result.replayed,
                            message: result.message, decision: result.decision?.toMap(), approval: result.approval?.toMap()])).append('\n')
                        break
                    case 'apply-decision':
                        def result = orchestrator.applyDecision(requiredOption(options, 'plan-id'), requiredOption(options, 'decision-id'))
                        out.append(json([status: result.status?.name(), action: result.action,
                            decisionId: result.decisionId, reason: result.reason, receipt: result.receipt?.toMap()])).append('\n')
                        break
                    case 'ai-suggest':
                        def result = orchestrator.aiSuggestions(requiredOption(options, 'plan-id'),
                            requiredOption(options, 'ai-type'), requiredOption(options, 'correlation-id'),
                            optionString(options, 'feedback'))
                        out.append(json([accepted: result.bundle != null,
                            error: result.error != null ? [class: result.error.errorClass?.name(), detail: result.error.detail,
                                reasonCode: result.error.reasonCode, statusCode: result.error.statusCode,
                                responseBytes: result.error.responseBytes, structuredTextBytes: result.error.structuredTextBytes,
                                responseTruncated: result.error.responseTruncated] : null,
                            audit: result.audit?.toMap(),
                            bundle: result.bundle != null ? [type: result.bundle.suggestionType,
                                contentHash: result.bundle.contentHash,
                                suggestions: result.bundle.suggestions.collect { [id: it.suggestionId, type: it.class.simpleName] }] : null])).append('\n')
                        return result.bundle != null ? 0 : 1
                    default:
                        throw new IllegalArgumentException("Unsupported operation: ${operation}")
                }
                return 0
            } finally {
                orchestrator.close()
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            err.append("Error: ${e.message}\n")
            return 2
        } catch (Exception e) {
            err.append("Error: ${e.message}\n")
            return 1
        }
    }

    private static List<Instant> requireBounds(def options) {
        String start = requiredOption(options, 'range-start')
        String end = requiredOption(options, 'range-end')
        Instant s = Instant.parse(start)
        Instant e = Instant.parse(end)
        if (!e.isAfter(s)) throw new IllegalArgumentException('--range-end must be after --range-start')
        [s, e]
    }

    private static String requiredOption(def options, String name) {
        String value = optionString(options, name)
        if (!value) throw new IllegalArgumentException("--${name} is required")
        value
    }

    private static String optionString(def options, String name) {
        def value = options.getProperty(name)
        if (value == null || value == false || value == true) return null
        String text = value.toString()
        text && !(text in ['false', 'true']) ? text : null
    }

    static def todoistApiBaseUrl = "https://api.todoist.com/api/v1"

    def currentTimeZoneOffset() {
        return String.format("%tz", Instant.now().atZone(ZoneId.systemDefault()));
    }

    def dateTimeFormatWithNoTimeZone = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss")
    def dateFormatWithNoTimeZone = new SimpleDateFormat("yyyy-MM-dd")

    def getTimeZoneOffsetAtDateTime(dateTimeStrWithoutZone) {
        def dateTime = null
        try {
            dateTime = dateTimeFormatWithNoTimeZone.parse(dateTimeStrWithoutZone);
        } catch(ParseException e) {
            dateTime = dateFormatWithNoTimeZone.parse(dateTimeStrWithoutZone)
        }
        if(dateTime == null) {
            return ""
        }
        return String.format("%tz", Instant.ofEpochMilli(dateTime.getTime()).atZone(ZoneId.systemDefault()));
    }

    

    def config = [:]
    def state = [:]
    def stateFile = null
    def configFile = null
    def dryRun = false
    def DRY_RUN_PREFIX = "Dry Run:"
    boolean calendarWritebackEnabled = false
    CalendarWritebackStore calendarWritebackStore
    def calendarChangeGateway
    def todoistWritebackGateway
    PlannerConfig legacyPlannerConfig

    def caldavHttpClientsByCalendar = [:]
    def urlsByCalendar = [:]
    def connectionManagers = [:]
    def prefixesByCalendar = [:]
    def poolThresholdPercent = 50  // Reset pool when usage exceeds 50%
    def lastPoolResetTime = [:]     // Track when pools were last reset

    def TodoistCalDavSync(configFile, stateFile) {
        def slurper = new YamlSlurper();
		def config = slurper.parse(configFile);
		this.config = config

        // Validate the opt-in before constructing clients or starting any sync work.
        this.calendarWritebackEnabled = CalendarWritebackDecision.enabled(config as Map)
        this.calendarWritebackStore = new CalendarWritebackStore(configFile.absoluteFile.parentFile.toPath())

        if (config.dryRun) {
            this.dryRun = config.dryRun
            log.info("$DRY_RUN_PREFIX ${dryRun}")
        }

        if (stateFile.exists()) {
		
			try {
				state = slurper.parse(stateFile).state;
			} catch(Exception e) {
				log.error("Couldn't parse state file, proceeding with empty state")
				state = [:]
			}
        }

        this.configFile = configFile
        this.stateFile = stateFile
        configureCalendarUrls() 
        configureCalDavHttpClients()

    }

    def SUPPORTED_AUTH_SCHEMES = [AuthScheme.BASIC, AuthScheme.GOOGLE_OAUTH2]

    def configureCalendarUrls() {
         config.caldav.calendars.each { calConfig ->
            def calUrl = calConfig.url
            if(StringUtils.isBlank(calUrl)) {
                throw new IllegalArgumentException("url property of a calendar must not be empty")
            }

            def calName = calConfig.name
            if(StringUtils.isBlank(calName)) {
                throw new IllegalArgumentException("name property of a calendar must not be empty")
            }
            urlsByCalendar[calName] = calUrl
            if(calConfig.prefix) {
                prefixesByCalendar[calName] = calConfig.prefix
            }
         }
    }

    def destroyHttpClients() {
        connectionManagers.each { calendarName, cm ->
            log.trace("Shutting down ConnectionManager for calendar: $calendarName ...")
            cm.shutdown()
            log.trace("Shutting down ConnectionManager for calendar: $calendarName successful.")
        }
        caldavHttpClientsByCalendar.each { calendarName, httpClient ->
            log.trace("Shutting down HttpClient for calendar: $calendarName ...")
            httpClient.close()
            log.trace("Shutting down HttpClient for calendar: $calendarName successful.")
        }
        connectionManagers = [:]
        caldavHttpClientsByCalendar = [:]
    }

    GoogleAuthProvider googleAuthProvider = null

    def configureCalDavHttpClients() {

        if(!caldavHttpClientsByCalendar.isEmpty()) {
            destroyHttpClients()
        }

        def defaultAuthProps = config.caldav?.default?.auth

        config.caldav.calendars.each { calConfig ->
            def calAuthProps = calConfig.auth ?: defaultAuthProps
            def calUrl = calConfig.url
            if(StringUtils.isBlank(calUrl)) {
                throw new IllegalArgumentException("url property of a calendar must not be empty")
            }

            def calName = calConfig.name
            if(StringUtils.isBlank(calName)) {
                throw new IllegalArgumentException("name property of a calendar must not be empty")
            }
            def httpClientBuilder = HttpClients.custom()

            if(calAuthProps) {
                def scheme = AuthScheme.valueOf(calAuthProps.scheme)
                if(!SUPPORTED_AUTH_SCHEMES.contains(scheme)) {
                    throw new IllegalArgumentException("Invalid scheme: $scheme. Valid Schemes: ${SUPPORTED_AUTH_SCHEMES}")
                }

                if(scheme == AuthScheme.BASIC) {
                    def password = StringUtils.defaultString(calAuthProps.basicAuth?.password, System.getenv("CALDAV_AUTH_BASICAUTH_PASSWORD"))
                    def username = calAuthProps.basicAuth?.username
                    if(StringUtils.isBlank(password)) {
                        throw new IllegalArgumentException("Invalid password. It is blank")
                    }
                    if(StringUtils.isBlank(username)) {
                        throw new IllegalArgumentException("Invalid username. It is blank")
                    }
                    BasicCredentialsProvider credsProvider = new BasicCredentialsProvider();
                    def url = new URL(calUrl)
                    credsProvider.setCredentials(
                            new AuthScope(url.getHost(), url.getPort()),
                            new UsernamePasswordCredentials(username, password))
                    httpClientBuilder.setDefaultCredentialsProvider(credsProvider)
                    log.info("Using username: $username with calendar name: $calName")
                }
                if(scheme == AuthScheme.GOOGLE_OAUTH2) {
                    if(googleAuthProvider == null) {
                        googleAuthProvider = new GoogleAuthProvider(configFile.getParentFile())
                    }
                    def username = calAuthProps.google?.username
                    log.debug("Configuring Google OAuth2 Authentication Scheme for username: $username")
                    if(StringUtils.isBlank(username)) {
                        throw new IllegalArgumentException("Invalid username. It is blank")
                    }
                    Credential credential = googleAuthProvider.getCredential(username)
                    def googleOAuthInterceptor = new GoogleOAuthRequestInterceptor(credential)
                    httpClientBuilder.addInterceptorFirst(googleOAuthInterceptor)
                }
            }
            def timeout = 5
            RequestConfig requestConfig = RequestConfig.custom()
                .setConnectTimeout(timeout * 1000)
                .setConnectionRequestTimeout(timeout * 1000)
                .setSocketTimeout(timeout * 1000).build();
            PoolingHttpClientConnectionManager cm = new PoolingHttpClientConnectionManager();
            
            int maxConnections = config.maxConnectionsPerHttpClient ?: 10
            cm.setMaxTotal(maxConnections);
            cm.setDefaultMaxPerRoute(maxConnections);
            connectionManagers[calName] = cm
            httpClientBuilder.setConnectionManager(cm)
            httpClientBuilder.setDefaultRequestConfig(requestConfig)
            def httpClient = httpClientBuilder.build()
            caldavHttpClientsByCalendar.put(calName, httpClient)
        }
        log.info("Configured Calendars: ${caldavHttpClientsByCalendar.keySet()}")
    }

    def saveStateFile(state) {
        if(dryRun) {
            log.info("$DRY_RUN_PREFIX Would have written to state file: ${stateFile.getAbsolutePath()} $state")
        } else {

            def builder = new YamlBuilder()
            builder state: state
            stateFile.write(builder.toString(), "UTF-8")
        }
    }

    def getTodoistAccessToken() {
        def accessTokenFromEnv = System.getenv("TODOIST_ACCESS_TOKEN");
        if(StringUtils.isNotBlank(accessTokenFromEnv)) {
            return accessTokenFromEnv;
        } else if(StringUtils.isNotBlank(config.todoist.accessToken)) {
            return config.todoist.accessToken;
        } else {
            throw new IllegalStateException("Todoist access token must eithere be configured in config file or in env var TODOIST_ACCESS_TOKEN");
        }
    }

    def getLabelsToInclude() {

        def labelsToInclude = config.todoist.labelsToInclude
        
        if(!labelsToInclude instanceof List || ((List) labelsToInclude).size() == 0) {
            throw new IllegalStateException("todoist.labelsToInclude must be a non-empty array of label names")
        }
        return ((List) labelsToInclude);
    }

    def getProjectsToInclude() {
        def projectsToInclude = config.todoist.projectsToInclude
        
        if(!projectsToInclude || !projectsToInclude instanceof List || ((List) projectsToInclude).size() == 0) {
            return (List) []
        } else {
            return ((List) projectsToInclude);
        }
    }

    def syncLoop() {
        if(config.syncIntervalMs > 0) {
            while(true) {
                log.info("Syncing ...")
                try {
                    sync()
                    log.info("Sync run complete.")
                    configureCalDavHttpClients()
                } catch(Throwable t) {
                    log.error("Sync run failed with exception: ", t)
                }
                log.info("Sleeping for ${config.syncIntervalMs} ms before next sync run ...")
                Thread.sleep((long) config.syncIntervalMs)

            }
        } else {
            log.info("Syncing ...")
            sync()
            log.info("Sync run complete.")
        }
    }

    def sync() {
		
		log.info("Current Time Zone: " + currentTimeZoneOffset());
		
        def todoistAccessToken = getTodoistAccessToken();
        def todoistBasePath = new URL(todoistApiBaseUrl).getPath()
        def labelsToInclude = getLabelsToInclude();
        def projectsToInclude = getProjectsToInclude();

        log.info("Using Todoist access token from configured secret source (redacted)")
        log.info("todoistApiBaseUrl: $todoistApiBaseUrl")
        log.info("todoistBasePath: $todoistBasePath")
        log.info("projectsToInclude: $projectsToInclude")
        log.info("labelsToInclude: $labelsToInclude")
        

        def todoistClient = new TodoistHttpClient(todoistApiBaseUrl, todoistAccessToken)
		//ignoreSSLIssues(restClient)
		def needsV1Migration = !state.v1Migrated
		def syncToken = state.syncToken ?: '*'
		if(needsV1Migration) {
			log.info("v1 API migration detected - forcing full sync to migrate calendar event IDs")
			syncToken = '*'
		}
        if (calendarWritebackEnabled && !hasLegacyTaskCache()) {
            log.info('Calendar writeback task cache is absent; forcing one full Todoist bootstrap')
            syncToken = '*'
        }
        boolean fullItemsRead = syncToken == '*'
        def todoistParamsForItems = [sync_token: syncToken, resource_types: '["items"]']
        def todoistParams = [sync_token: '*', resource_types: '["projects", "labels", "user"]']
        def todoistData = [:]
        def items = []
        def itemDelta = []
        def todoistUserId = 0
        def todoistEmail = ""
        try {
            log.info("Calling Todoist Sync API for items with params: $todoistParamsForItems")
            def itemsResponseData = todoistClient.postForm(todoistBasePath + "/sync", todoistParamsForItems)
            syncToken = itemsResponseData.sync_token
            items = itemsResponseData.items
			itemDelta = items.collect { new LinkedHashMap(it as Map) }
			log.info("Items before filtering: " + JsonOutput.prettyPrint(JsonOutput.toJson(items)))
            
            if(items.size() > 0 || (calendarWritebackEnabled && fullItemsRead)) {
                log.info("Calling Todoist Sync API for metadata with params: $todoistParams")
                def metadataResponseData = todoistClient.postForm(todoistBasePath + "/sync", todoistParams)
                if (metadataResponseData) {
                    log.info("Got successful response from Todoist Sync API")
                    todoistData = metadataResponseData
                    todoistUserId = todoistData.user.id
                    todoistEmail = todoistData.user.email

                    def (labelsById, labelsByName) = collectMapsByIdAndName(todoistData.labels)
                    def (projectsById, projectsByName) = collectMapsByIdAndName(todoistData.projects)
                    log.info("labelsById: $labelsById")
                    log.info("labelsByName: $labelsByName")

                    def deletedItems = items.findAll { item -> item.is_deleted == true }

                    if(deletedItems.size() > 0) {
                        def deletedCount = 0
                        def totalDeleted = deletedItems.size()
                        deletedItems.each { item -> 
                            def uid = generateUidFromItem(todoistUserId, item)
                            log.info("Deleting event from all calendars because it was deleted with uid: $uid")
                            deleteFromAllCalendars(uid)
                            deletedCount++
                            
                            // Calculate and log progress percentage
                            def progressPercent = String.format("%.2f", (deletedCount.toDouble() / totalDeleted) * 100)
                            log.info("$deletedCount out of $totalDeleted items deleted ($progressPercent% complete)")
                        }
                    }
    
                    items = resolveLabelNames(items)
					//log.info("Items with label names: " + JsonOutput.prettyPrint(JsonOutput.toJson(items)))
                    items = resolveProjectName(items, projectsById)
					//log.info("Items with project names: " + JsonOutput.prettyPrint(JsonOutput.toJson(items)))
                    items = removeItemsWithNoDueDates(items)
					//log.info("Items after filtering no due dates: " + JsonOutput.prettyPrint(JsonOutput.toJson(items)))
                    items = filterItemsForInclusionInCalendar(items, labelsToInclude, projectsToInclude)
					//log.info("Items after filtering for included labels: " + JsonOutput.prettyPrint(JsonOutput.toJson(items)))
                    
                    if(needsV1Migration) {
                        migrateCalendarEventsFromV9(items, todoistUserId, todoistClient, todoistBasePath)
                        state.v1Migrated = true
                        saveStateFile(state)
                    }

                }
            }
			else {
				log.info("Todoist returned no items.")
			}
        } catch (Throwable e) {
            log.error("API Call to Todoist Failed: ", e)
            throw new RuntimeException("API Call to Todoist failed.", e)
        }


        def itemsJson = JsonOutput.prettyPrint(JsonOutput.toJson(items))

        log.info("Items: $itemsJson")

        def itemsByCalendar = sortItemsIntoCalendars(items)

        Set<String> suppressCalendarWrites = [] as Set
        if (calendarWritebackEnabled) {
            Map writeback = processLegacyCalendarChanges(itemDelta, itemsByCalendar, todoistUserId,
                fullItemsRead)
            todoistUserId = writeback.userId ?: todoistUserId
            suppressCalendarWrites.addAll(writeback.suppress as Set<String>)
            (writeback.outbound as Map<String, List<Map>>).each { String name, List<Map> queued ->
                List<Map> target = itemsByCalendar[name] ?: []
                Set<String> present = target.collect { it.id.toString() } as Set
                target.addAll(queued.findAll { !present.contains(it.id.toString()) })
                itemsByCalendar[name] = target
            }
        }

        if(updateCalendars(todoistUserId, itemsByCalendar, suppressCalendarWrites)) {
            log.info("Sync Succeeded, updating syncToken to: $syncToken")
            state.syncToken = syncToken
            saveStateFile(state)
        }

    }

    def sortItemsIntoCalendars(items) {
        def itemsByCalendar = [:]
        items.each { item ->
            def calendarName = identifyCalendarName(item)
            if(calendarName != null) {
                def list = itemsByCalendar[calendarName]
                if(list == null) {
                    list = []
                    itemsByCalendar[calendarName] = list
                }
                list.add(item)
            } else {
                log.warn("Couldn't find a calendar for item: ${item}")
            }
        }
        return itemsByCalendar
    }

    def identifyCalendarName(item) {
        TaskCalendarRouting.destination(item.label_names, item.project_name, config.caldav.rules)
    }

    def doRateLimit() {
        if(config.rateLimitMs && config.rateLimitMs > 0) {
            log.debug("Sleeping for ${config.rateLimitMs} ms ...")
            Thread.sleep((long) config.rateLimitMs)
        }
    }

    def deleteFromCalendars(calendarNames, uid) {
        calendarNames.each { calendarName ->
            def calendarUrl = urlsByCalendar[calendarName]
            deleteIfExists(calendarName, calendarUrl, uid)
        }
    }

    def deleteFromAllCalendars(uid) {
        deleteFromCalendars(urlsByCalendar.keySet(), uid);
    }

    def migrateCalendarEventsFromV9(items, todoistUserId, todoistClient, todoistBasePath) {
        log.info("=== Starting migration from Todoist API v9 to v1 ===")
        log.info("Migrating calendar events for ${items.size()} items to new ID format")

        // Create a map of new IDs to items for quick lookup
        def itemsByNewId = items.collectEntries { [(it.id): it] }

        def newIds = items.collect { it.id }
        def deletedCount = 0
        def totalMappingsExpected = newIds.size()
        def batchIndex = 0
        def totalBatches = (newIds.size() + 99) / 100  // Round up

        // ID mapping API supports up to 100 IDs at a time
        newIds.collate(100).each { batch ->
            batchIndex++
            def idsParam = batch.join(",")
            try {
                def responseData = todoistClient.get(todoistBasePath + "/id_mappings/tasks/" + idsParam)
                if(responseData) {
                    responseData.each { mapping ->
                        def item = itemsByNewId[mapping.new_id]
                        def eventName = item?.content ?: "Unknown"
                        def dueDate = item?.due?.date ?: "No due date"
                        def oldUid = generateUidFromItem(todoistUserId, [id: mapping.old_id])
                        log.info("Deleting old calendar event - task: '$eventName', due: $dueDate, old_id: ${mapping.old_id}, new_id: ${mapping.new_id}, old_uid: $oldUid")
                        deleteFromAllCalendars(oldUid)
                        deletedCount++
                        
                        // Calculate and log progress percentage
                        def progressPercent = String.format("%.2f", (deletedCount.toDouble() / totalMappingsExpected) * 100)
                        log.info("$deletedCount out of $totalMappingsExpected items deleted ($progressPercent% complete)")
                    }
                }
            } catch(Exception e) {
                log.warn("Failed to fetch ID mappings for batch $batchIndex/$totalBatches: ${e.message}", e)
            }
        }

        log.info("=== Migration complete. Deleted $deletedCount old calendar events. ===")
    }

    def retry(f, retries) {
        try {
            f()
        } catch(Throwable t) {
            if(retries > 0) {
                retries--
                doRateLimit()
                retry(f, retries)
            } else {
                throw t
            }
        }
    }

    def deleteIfExists(calendarName, calendarUrl, uid) {
        def eventUrl = calendarUrl + "/" + uid + ".ics"
        deleteWithRetry({
            try {
                // Fetch fresh httpClient inside closure to ensure we get latest after any reset
                def currentHttpClient = caldavHttpClientsByCalendar[calendarName]
                if (currentHttpClient == null) {
                    log.error("HttpClient not found for calendar: $calendarName after pool reset")
                    throw new RuntimeException("HttpClient not available for calendar: $calendarName")
                }
                CalDAVCollection collection = new CalDAVCollection(calendarUrl);
                log.debug("Deleting event: ${uid} from calendar: $calendarName with eventUrl: $eventUrl")
                collection.delete(currentHttpClient, eventUrl)
                log.debug("Successfully deleted event: $uid")
                    
            } catch(ResourceNotFoundException e) {
                // Ignore this since we are deleting it if it exists.
                log.debug("Couldn't delete event: $uid because it didn't exist in calendar: $calendarName")
            }
        }, calendarName, uid, 3)
    }

    def putWithLinearBackoff(calendarName, calendarUrl, calendar, uid, eventName) {
        int attempt = 0
        int maxAttempts = 10
        
        while (attempt < maxAttempts) {
            attempt++
            try {
                def httpClient = caldavHttpClientsByCalendar[calendarName]
                if (httpClient == null) {
                    log.error("HttpClient not found for calendar: $calendarName")
                    throw new RuntimeException("HttpClient not available for calendar: $calendarName")
                }
                CalDAVCollection collection = new CalDAVCollection(calendarUrl);
                collection.add(httpClient, calendar, false)
                return // Success
            } catch(BadStatusException e) {
                // Check if this is a 403 (Forbidden) - likely a rate limit from Google Calendar
                if (e.message?.contains("403")) {
                    if (attempt < maxAttempts) {
                        // Linear backoff: 10s, 20s, 30s, ... up to 100s
                        // https://developers.google.com/workspace/calendar/api/guides/errors
                        long backoffSeconds = attempt * 10
                        long backoffMs = backoffSeconds * 1000
                        log.warn("Received 403 Forbidden for event: $eventName (attempt $attempt/$maxAttempts). Applying ${backoffSeconds}s linear backoff...")
                        log.warn("BadStatusException details: ${e.message}")
                        
                        Thread.sleep(backoffMs)
                        doRateLimit()
                    } else {
                        log.error("Failed to PUT event: $eventName after $maxAttempts attempts with 403 errors", e)
                        throw e
                    }
                } else {
                    // Not a 403, throw immediately
                    log.error("BadStatusException (non-403): ${e.message}", e)
                    throw e
                }
            }
        }
    }

    def deleteWithRetry(f, calendarName, uid, retries) {
        int attempt = 0
        while(attempt <= retries) {
            try {
                attempt++
                // Proactively monitor and reset pool if needed
                checkAndResetPoolIfNeeded(calendarName)
                
                f()
                PoolStats ps = ((PoolingHttpClientConnectionManager) connectionManagers[calendarName]).getTotalStats()
                log.info("ConnectionPoolStats for calendarName: $calendarName $ps")
                return
            } catch(Throwable t) {
                PoolStats ps = ((PoolingHttpClientConnectionManager) connectionManagers[calendarName]).getTotalStats()
                log.warn("Couldn't delete event: $uid from calendar: $calendarName (attempt $attempt/$retries) - $ps because: ${t.message}")
                
                if(attempt <= retries) {
                    // Use linear backoff for 403 (rate limit), exponential for others
                    // https://developers.google.com/workspace/calendar/api/guides/errors
                    long backoffMs
                    if (t.message?.contains("403")) {
                        // Linear backoff for rate limits: 10s, 20s, 30s, ... up to 100s
                        long backoffSeconds = attempt * 10
                        backoffMs = backoffSeconds * 1000
                    } else {
                        // Exponential backoff for other errors: 1s, 2s, 4s
                        backoffMs = (1000L << (attempt - 1))
                    }
                    log.info("Waiting ${backoffMs}ms before retry...")
                    Thread.sleep(backoffMs)
                    doRateLimit()
                } else {
                    log.error("Failed to delete event: $uid after $retries retries", t)
                    // Don't throw - allow sync to continue
                }
            }
        }
    }

    def checkAndResetPoolIfNeeded(calendarName) {
        PoolingHttpClientConnectionManager cm = (PoolingHttpClientConnectionManager) connectionManagers[calendarName]
        if (cm == null) return
        
        PoolStats stats = cm.getTotalStats()
        int usagePercent = (stats.leased * 100) / stats.max
        
        if (usagePercent > poolThresholdPercent) {
            log.warn("Connection pool for $calendarName at ${usagePercent}% usage (${stats.leased}/${stats.max}). Resetting pool proactively...")
            resetPoolForCalendar(calendarName)
        }
    }

    def resetPoolForCalendar(calendarName) {
        try {
            // Prevent reset spam - only reset once per minute per calendar
            def now = System.currentTimeMillis()
            def lastReset = lastPoolResetTime[calendarName] ?: 0
            if (now - lastReset < 2000) {
                log.debug("Pool for $calendarName was reset recently, skipping...")
                return
            }
            
            log.info("Resetting HTTP connection pool for calendar: $calendarName")
            
            // Shutdown old client and manager
            PoolingHttpClientConnectionManager oldCm = connectionManagers[calendarName]
            CloseableHttpClient oldClient = caldavHttpClientsByCalendar[calendarName]
            
            if (oldClient != null) {
                try {
                    oldClient.close()
                    log.info("Closed old HttpClient for $calendarName")
                } catch (Exception e) {
                    log.warn("Error closing old HttpClient for $calendarName: ${e.message}")
                }
            }
            
            if (oldCm != null) {
                try {
                    oldCm.shutdown()
                    log.info("Shutdown old ConnectionManager for $calendarName")
                } catch (Exception e) {
                    log.warn("Error shutting down old ConnectionManager for $calendarName: ${e.message}")
                }
            }
            
            // Create fresh client and manager
            createHttpClientForCalendar(calendarName)
            lastPoolResetTime[calendarName] = now
            
            log.info("Successfully reset HTTP connection pool for calendar: $calendarName")
        } catch (Exception e) {
            log.error("Failed to reset connection pool for $calendarName: ${e.message}", e)
            // Don't throw - allow sync to continue with potentially degraded pool
        }
    }

    def createHttpClientForCalendar(calendarName) {
        def calConfig = config.caldav.calendars.find { it.name == calendarName }
        if (calConfig == null) {
            log.error("Calendar config not found for: $calendarName")
            return
        }
        
        def calUrl = calConfig.url
        def defaultAuthProps = config.caldav?.default?.auth
        def calAuthProps = calConfig.auth ?: defaultAuthProps
        
        def httpClientBuilder = HttpClients.custom()
        
        if(calAuthProps) {
            def scheme = AuthScheme.valueOf(calAuthProps.scheme)
            if(!SUPPORTED_AUTH_SCHEMES.contains(scheme)) {
                throw new IllegalArgumentException("Invalid scheme: $scheme. Valid Schemes: ${SUPPORTED_AUTH_SCHEMES}")
            }

            if(scheme == AuthScheme.BASIC) {
                def password = StringUtils.defaultString(calAuthProps.basicAuth?.password, System.getenv("CALDAV_AUTH_BASICAUTH_PASSWORD"))
                def username = calAuthProps.basicAuth?.username
                if(StringUtils.isBlank(password)) {
                    throw new IllegalArgumentException("Invalid password. It is blank")
                }
                if(StringUtils.isBlank(username)) {
                    throw new IllegalArgumentException("Invalid username. It is blank")
                }
                BasicCredentialsProvider credsProvider = new BasicCredentialsProvider();
                def url = new URL(calUrl)
                credsProvider.setCredentials(
                        new AuthScope(url.getHost(), url.getPort()),
                        new UsernamePasswordCredentials(username, password))
                httpClientBuilder.setDefaultCredentialsProvider(credsProvider)
                log.info("Using username: $username with calendar name: $calendarName")
            }
            if(scheme == AuthScheme.GOOGLE_OAUTH2) {
                // Reuse singleton googleAuthProvider instead of creating new
                def username = calAuthProps.google?.username
                log.debug("Configuring Google OAuth2 Authentication Scheme for username: $username")
                if(StringUtils.isBlank(username)) {
                    throw new IllegalArgumentException("Invalid username. It is blank")
                }
                Credential credential = googleAuthProvider.getCredential(username)
                def googleOAuthInterceptor = new GoogleOAuthRequestInterceptor(credential)
                httpClientBuilder.addInterceptorFirst(googleOAuthInterceptor)
            }
        }
        
        def timeout = 5
        RequestConfig requestConfig = RequestConfig.custom()
            .setConnectTimeout(timeout * 1000)
            .setConnectionRequestTimeout(timeout * 1000)
            .setSocketTimeout(timeout * 1000).build()
        
        PoolingHttpClientConnectionManager cm = new PoolingHttpClientConnectionManager()
        int maxConnections = config.maxConnectionsPerHttpClient ?: 10
        cm.setMaxTotal(maxConnections)
        cm.setDefaultMaxPerRoute(maxConnections)
        
        connectionManagers[calendarName] = cm
        httpClientBuilder.setConnectionManager(cm)
        httpClientBuilder.setDefaultRequestConfig(requestConfig)
        
        def httpClient = httpClientBuilder.build()
        caldavHttpClientsByCalendar[calendarName] = httpClient
        
        log.info("Created fresh HttpClient for calendar: $calendarName")
    }

    private boolean hasLegacyTaskCache() {
        !urlsByCalendar.isEmpty() && urlsByCalendar.keySet().every { String name ->
            Map saved = calendarWritebackStore.calendar(name)
            saved.taskCacheInitialized == true && saved.knownTasks instanceof Map && saved.userId != null
        }
    }

    /**
     * Merge Todoist's item delta into a durable identity cache, then classify calendar changes.
     * The cache is required because a calendar-only move commonly arrives with an empty Todoist delta.
     */
    private Map processLegacyCalendarChanges(List<Map> itemDelta, Map itemsByCalendar,
                                             def currentUserId, boolean fullItemsRead) {
        Map<String, Map> savedByCalendar = urlsByCalendar.keySet().collectEntries { String name ->
            [(name): calendarWritebackStore.calendar(name)]
        }
        String userId = currentUserId?.toString()
        if (!userId || userId == '0') {
            userId = savedByCalendar.values().find { it.userId != null }?.userId?.toString()
        }

        Set<String> changedIds = (itemDelta ?: []).findAll { it.id != null }
            .collect { it.id.toString() } as Set
        savedByCalendar.each { String name, Map saved ->
            Map known = fullItemsRead ? [:] : new LinkedHashMap((saved.knownTasks instanceof Map ? saved.knownTasks : [:]) as Map)
            changedIds.each { known.remove(it) }
            (itemsByCalendar[name] ?: []).findAll { Map item ->
                item.is_deleted != true && item.checked != true && item.completed_at == null
            }.each { Map item -> known[item.id.toString()] = new LinkedHashMap(item) }
            saved.knownTasks = known
            if (fullItemsRead) saved.taskCacheInitialized = true
            if (userId) saved.userId = userId
        }

        if (!userId) {
            log.info('Calendar writeback has no open included tasks to identify yet')
            savedByCalendar.each { String name, Map saved ->
                if (!dryRun) calendarWritebackStore.saveCalendar(name, saved)
            }
            return [userId: currentUserId, suppress: [] as Set, outbound: [:]]
        }

        // Rebuild the production reader each loop so OAuth bearer credentials can refresh.
        if (calendarChangeGateway instanceof CalDavHttpGateway) calendarChangeGateway = null
        def changes = legacyCalendarChangeGateway()
        def todoist = legacyTodoistWriteGateway()
        Set<String> suppress = [] as Set
        Map<String, List<Map>> outbound = [:].withDefault { [] }
        Instant rangeStart = Instant.parse('1970-01-01T00:00:00Z')
        Instant rangeEnd = Instant.parse('2100-01-01T00:00:00Z')

        savedByCalendar.each { String calendarName, Map saved ->
            Map<String, Map> known = (saved.knownTasks ?: [:]) as Map<String, Map>
            Set<String> candidateUids = known.keySet().collect {
                CalendarWritebackDecision.legacyUid(userId, it)
            } as Set
            Set<String> recreateNow = new LinkedHashSet<>((saved.pendingRecreate ?: [])*.toString())

            Map result
            try {
                result = changes.readChanges(calendarName, feedState(saved), candidateUids, rangeStart, rangeEnd)
            } catch (CalendarCursorExpiredException expired) {
                log.warn("Calendar cursor expired for ${calendarName}; retrying a full feed while retaining echoes")
                Map retryState = feedState(saved)
                retryState.remove('cursor')
                result = changes.readChanges(calendarName, retryState, candidateUids, rangeStart, rangeEnd)
            }

            Set<String> newlyCancelled = [] as Set
            Set<String> observedUids = [] as Set
            (result.deleted ?: []).each { Map deleted ->
                if (deleted.uid && candidateUids.contains(deleted.uid.toString())) {
                    observedUids << deleted.uid.toString()
                    newlyCancelled << deleted.uid.toString()
                    suppress << deleted.uid.toString()
                    log.info("Recorded cancelled calendar candidate ${deleted.uid}; Todoist task is unchanged")
                }
            }

            Closure classify = { CalendarEvent event, Map.Entry<String, Map> match ->
                observedUids << event.uid
                Map task = match.value
                Instant due = legacyDueInstant(task)
                Instant updated = parseLegacyInstant(task.updated_at ?: task.updatedAt)
                boolean echo = CalendarWritebackDecision.echo(event,
                    calendarWritebackStore.echo(calendarName, event.uid))
                boolean recurring = task.due instanceof Map && task.due.is_recurring == true
                String decision = CalendarWritebackDecision.decide(due, updated, event.start,
                    event.lastModified, recurring, echo)

                switch (decision) {
                    case CalendarWritebackDecision.UPDATE_TODOIST:
                        if (!dryRun) {
                            todoist.updateTaskDue(match.key, event.start.toString())
                            refreshNonRecurringTask(todoist, match.key, task, event.start)
                            log.info("Calendar writeback verified task ${match.key}: due ${due} -> ${event.start}, recurring=false, calendar=${calendarName}")
                        }
                        suppress << event.uid
                        break
                    case CalendarWritebackDecision.GUARDED_RECURRING:
                        if (!dryRun) {
                            Task verified = GuardedRecurringDueUpdate.update(todoist,
                                legacyRecurrenceConfig(), match.key, event.start.toString())
                            adoptVerifiedRecurringTask(task, verified, event.start)
                            log.info("Calendar writeback verified task ${match.key}: due ${due} -> ${event.start}, recurring=true, recurrence preserved, calendar=${calendarName}")
                        }
                        suppress << event.uid
                        break
                    case CalendarWritebackDecision.UPDATE_CALENDAR:
                        outbound[calendarName] << task
                        break
                    case CalendarWritebackDecision.NOOP:
                    case CalendarWritebackDecision.SKIP:
                        suppress << event.uid
                        if (decision == CalendarWritebackDecision.SKIP) {
                            log.warn("Recorded unresolved calendar/Todoist disagreement for task ${match.key}")
                        }
                        break
                }
            }

            (result.events ?: []).each { CalendarEvent event ->
                Map.Entry<String, Map> match = known.entrySet().find { entry ->
                    CalendarWritebackDecision.legacyCandidate(event, userId, entry.key,
                        urlsByCalendar.keySet() as Set<String>)
                }
                if (match == null) return
                classify(event, match)
            }

            // A Todoist-only delta still needs a live conflict read. Otherwise an unresolved
            // calendar move from an earlier tick can be overwritten merely because it was not
            // repeated in this incremental calendar feed.
            changedIds.each { String taskId ->
                Map task = known[taskId]
                if (task == null) return
                String uid = CalendarWritebackDecision.legacyUid(userId, taskId)
                if (observedUids.contains(uid)) return
                if (!(changes instanceof CalendarReadGateway)) {
                    throw new IllegalStateException('Legacy calendar change gateway must also implement CalendarReadGateway')
                }
                CalendarEvent live = (changes as CalendarReadGateway).findEventByUid(uid)
                if (live != null) classify(live, new AbstractMap.SimpleImmutableEntry<String, Map>(taskId, task))
            }

            recreateNow.each { String uid ->
                Map.Entry<String, Map> task = known.entrySet().find {
                    CalendarWritebackDecision.legacyUid(userId, it.key) == uid
                }
                if (task != null) outbound[calendarName] << task.value
            }

            Map checkpoint = new LinkedHashMap((result.state ?: [:]) as Map)
            checkpoint.knownTasks = known
            checkpoint.taskCacheInitialized = saved.taskCacheInitialized == true
            checkpoint.userId = userId
            checkpoint.pendingRecreate = newlyCancelled as List
            if (!dryRun) calendarWritebackStore.saveCalendar(calendarName, checkpoint)
        }
        [userId: userId, suppress: suppress, outbound: outbound]
    }

    private static Map feedState(Map saved) {
        new LinkedHashMap(saved.findAll { key, value ->
            !(key in ['knownTasks', 'taskCacheInitialized', 'userId', 'pendingRecreate'])
        })
    }

    private def legacyCalendarChangeGateway() {
        if (calendarChangeGateway != null) return calendarChangeGateway
        Map defaultAuth = config.caldav?.default?.auth instanceof Map ? config.caldav.default.auth as Map : [:]
        List<Map> endpoints = config.caldav.calendars.collect { Map calendar ->
            Map auth = calendar.auth instanceof Map ? calendar.auth as Map : defaultAuth
            String scheme = (auth.scheme ?: 'none').toString().toUpperCase(Locale.ROOT)
            Map gatewayAuth = [:]
            if (scheme == 'BASIC') {
                gatewayAuth = [type: 'basic', username: auth.basicAuth?.username,
                    passwordOverride: StringUtils.defaultString(auth.basicAuth?.password,
                        System.getenv('CALDAV_AUTH_BASICAUTH_PASSWORD'))]
            } else if (scheme == 'GOOGLE_OAUTH2') {
                if (googleAuthProvider == null) googleAuthProvider = new GoogleAuthProvider(configFile.parentFile)
                Credential credential = googleAuthProvider.getCredential(auth.google?.username?.toString())
                if (credential.expiresInSeconds == null || credential.expiresInSeconds <= 60) credential.refreshToken()
                gatewayAuth = [type: 'bearer', tokenOverride: credential.accessToken]
            }
            [name: calendar.name, url: calendar.url, auth: gatewayAuth]
        }
        calendarChangeGateway = new CalDavHttpGateway(calendars: endpoints,
            managedCalendarName: endpoints[0].name,
            deterministicResourceNames: true,
            timezone: ZoneId.systemDefault(),
            allowInsecureHttp: endpoints.any { it.url.toString().startsWith('http://') })
    }

    private def legacyTodoistWriteGateway() {
        if (todoistWritebackGateway == null) {
            todoistWritebackGateway = new TodoistRestGateway(baseUrl: todoistApiBaseUrl,
                tokenOverride: getTodoistAccessToken(),
                allowInsecureHttp: todoistApiBaseUrl.toString().startsWith('http://'),
                includeProjectNames: false)
        }
        todoistWritebackGateway
    }

    private PlannerConfig legacyRecurrenceConfig() {
        if (legacyPlannerConfig == null) {
            List windows = DayOfWeek.values().collect {
                new PlannerConfig.WorkingWindow(it, LocalTime.MIDNIGHT, LocalTime.of(23, 59), 'legacy')
            }
            legacyPlannerConfig = PlannerConfig.builder().timezone(ZoneId.systemDefault())
                .workingWindows(windows).build()
        }
        legacyPlannerConfig
    }

    private void refreshNonRecurringTask(def todoist, String taskId, Map task, Instant intendedStart) {
        Map live
        try {
            live = todoist.fetchTask(taskId) as Map
        } catch (Throwable e) {
            throw new IllegalStateException("Todoist post-write reread unavailable for task ${taskId}", e)
        }
        Instant liveDue = legacyDueInstant(live)
        Instant liveUpdated = parseLegacyInstant(live?.updated_at ?: live?.updatedAt)
        if (liveDue != intendedStart || liveUpdated == null) {
            throw new IllegalStateException("Todoist post-write verification failed for task ${taskId}")
        }
        // Keep label_names/project_name resolved by the legacy metadata pass. Only provider-live
        // conflict fields replace their cached values.
        task.due = new LinkedHashMap(live.due as Map)
        task.updated_at = (live.updated_at ?: live.updatedAt).toString()
        task.remove('updatedAt')
    }

    private static void adoptVerifiedRecurringTask(Map task, Task verified, Instant intendedStart) {
        if (verified?.todoistDue?.instant != intendedStart || verified.updatedAt == null) {
            throw new IllegalStateException("Todoist recurring post-write verification lacks live due/updated_at for task ${task.id}")
        }
        task.due = new LinkedHashMap(verified.todoistDue.syncTuple())
        task.updated_at = verified.updatedAt.toString()
        task.remove('updatedAt')
    }

    private Instant legacyDueInstant(Map item) {
        String value = item?.due?.date?.toString()
        if (!value) return null
        try { return Instant.parse(value) } catch (Exception ignored) {}
        try { return OffsetDateTime.parse(value).toInstant() } catch (Exception ignored) {}
        try { return LocalDateTime.parse(value).atZone(ZoneId.systemDefault()).toInstant() } catch (Exception ignored) {}
        try { return LocalDate.parse(value).atTime(9, 0).atZone(ZoneId.systemDefault()).toInstant() } catch (Exception ignored) {}
        null
    }

    private static Instant parseLegacyInstant(def value) {
        if (value == null) return null
        try { Instant.parse(value.toString()) } catch (Exception ignored) { null }
    }

    private static CalendarEvent calendarEventForVEvent(VEvent event, String calendarName) {
        Instant start = Instant.ofEpochMilli(event.startDate.date.time)
        Instant end = start.plus(event.duration.duration)
        CalendarEvent.builder().id(event.uid.value).uid(event.uid.value)
            .title(event.summary?.value ?: '').calendarName(calendarName).start(start).end(end).build()
    }

    def updateCalendars(todoistUserId, itemsByCalendar, Set<String> suppressUids = [] as Set) {
        itemsByCalendar.each { calendarName, items ->
            def calendarUrl = urlsByCalendar[calendarName]
            def otherCalendarNames = urlsByCalendar.keySet().findAll { k -> !k.equals(calendarName)}
            
            log.info("Updating Events for Calendar: $calendarName: Count = ${items.size()} ...")
            log.info("Using Calendar Base URL: ${calendarUrl}")
            
            items.each { item ->
                def vevent = itemToEvent(todoistUserId, item, calendarName)
                Calendar calendar = new Calendar();
                calendar.getProperties().add(new ProdId(CalDAVConstants.PROC_ID_DEFAULT));
                calendar.getProperties().add(Version.VERSION_2_0);
                calendar.getProperties().add(CalScale.GREGORIAN);
                calendar.getComponents().add(vevent)
                def uid = vevent.getUid()?.getValue()
                if (suppressUids.contains(uid)) {
                    log.info("Leaving calendar event unchanged after writeback decision: ${uid}")
                    return
                }

                if(dryRun) {
                    log.info("$DRY_RUN_PREFIX Would have deleted event: ${item.content} with uid: ${uid} from calendars: ${otherCalendarNames}")
                } else {
                    log.info("Deleting event: ${item.content} with uid: ${uid} from calendars: ${otherCalendarNames}")
                    deleteFromCalendars(otherCalendarNames, uid)
                }


                PoolStats ps = ((PoolingHttpClientConnectionManager) connectionManagers[calendarName]).getTotalStats()
                log.info("ConnectionPoolStats for calendarName: $calendarName $ps")

                if(dryRun) {
                    log.debug("$DRY_RUN_PREFIX Would have put event: ${item.content} with uid: ${uid} to calendar: $calendarName ...")
                } else {
                    deleteIfExists(calendarName, calendarUrl, uid)
                    log.info("Putting event: ${item.content} with uid: ${uid} to calendar: $calendarName ...")
                    log.debug("iCal event being PUT for ${item.content}:\n${calendar.toString()}")
                    putWithLinearBackoff(calendarName, calendarUrl, calendar, uid, item.content)
                    if (calendarWritebackEnabled) {
                        calendarWritebackStore.recordWrite(calendarEventForVEvent(vevent, calendarName), Instant.now())
                    }
                    log.info("Putting event: ${item.content} with uid: ${uid} to calendar: $calendarName successful.")
                    doRateLimit()
                }
            }
        }
        return true
    }

    def dateTimeFormat = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ")
    def dateFormat = new SimpleDateFormat("yyyy-MM-ddZ")

    def base32Codec = new Base32(true)

    def todoistToICalPriority(todoistPriority) {
        if(todoistPriority == 4) {
            return 1
        } else if(todoistPriority == 3) {
            return 2
        } else if(todoistPriority == 2) {
            return 3
        } else if(todoistPriority == 1) {
            return 4
        } else {
            return 5
        }
    }

    def generateUidFromItem(todoistUserId, item) {
        def id = "${todoistUserId}-${item.id}"
        def encodedId = base32Codec.encodeToString(id.getBytes("UTF-8")).replace("=", "").toLowerCase()
        log.debug("Calendar Event ID: $id")
        log.debug("Calendar Event Encoded ID: $encodedId")
        return encodedId
    }

    def itemToEvent(todoistUserId, item, calendarName) {
        VEvent event = new VEvent();
        def summary = item.content
        if(prefixesByCalendar[calendarName]) {
            summary = prefixesByCalendar[calendarName] + summary
        }
        event.getProperties().add(new Summary(summary))
        event.getProperties().add(new Description(renderDescription(item)))
        event.getProperties().add(new Uid(generateUidFromItem(todoistUserId, item)))
        def iCalPriority = todoistToICalPriority(item.priority)
        event.getProperties().add(new Priority(iCalPriority))
        /* TODO: Add Configurable Color
        def color = new Color()
        color.setValue("silver")
        event.getProperties().add(color)
        */
		log.debug("Found Due Date: ${item.due.date} ")
        def dueDateWithTimeZone = item.due.date
		if(!dueDateWithTimeZone.endsWith("Z")) {
			def timeZoneAtDate = getTimeZoneOffsetAtDateTime(dueDateWithTimeZone)
            log.debug("Appended Timezone: ${timeZoneAtDate}");
            dueDateWithTimeZone += timeZoneAtDate
		}
        dueDateWithTimeZone = dueDateWithTimeZone.replace("Z", "+0000")
		
        def startDate = null
        try {
			startDate = dateTimeFormat.parse(dueDateWithTimeZone)
		} catch(ParseException e) {
			try {
				startDate = dateFormat.parse(dueDateWithTimeZone)
				item.all_day = true
			} catch(ParseException e2) {
			  throw e
			}
			
		}
        log.debug("StartDate parsed: $startDate")
        
        // TODO: Customize the "start time" for all-day events
        if(item.all_day) {
            startDate.setHours(9)
            startDate.setMinutes(0)
            startDate.setSeconds(0)
        }

        def startDateTimeAsStr = dateTimeFormat.format(startDate)
        log.debug("startDateTimeAsStr: $startDateTimeAsStr")

        event.getProperties().add(new DtStart(new DateTime(startDate.getTime())));

        def tLabel = item.label_names.find { l -> l.startsWith("t") && l.length() < 3 }

        def defaultDurationMinutes = 30
        
        // Dur is days, hours, minutes, seconds
        Dur dur = new Dur(0, 0, 30, 0)

        if(tLabel != null) {
            // TODO: Make tLabels configurable?
            def tLabelRemainder = Integer.parseInt(tLabel.substring(1))
            if(tLabelRemainder > 10) {
                dur = new Dur(0, 0, tLabelRemainder, 0)
            }
            else if(tLabelRemainder == 0){
                dur = new Dur(0, 0, defaultDurationMinutes, 0)
            }
            else {
                dur = new Dur(0, tLabelRemainder, 0, 0)
            }
        }
        else {
            //TODO: Make default duration configurable
            dur = new Dur(0, 0, defaultDurationMinutes, 0)
        }

        // Parse the "duration" from Todoist.
        if(item.duration) {
            def amount = item.duration.amount
            def unit = item.duration.unit
            if(unit == "minute") {
                dur = new Dur(0, 0, amount, 0)
            } else if(unit == "hour") {
                dur = new Dur(0, amount, 0, 0)
            }
            log.debug("Parsed duration from Todoist into: $dur")
        }

        event.getProperties().add(new Duration(dur))

        log.debug("Built event:\n${event}")

        return event;

    }

    def collectMapsByIdAndName(arr) {
        def byId = [:]
        def byName = [:]
        arr.each { it ->
            byId[it.id] = it.name
            byName[it.name] = it.id
        }
        return [byId, byName]
    }

    def filterItemsForInclusionInCalendar(items, labelsToInclude, projectsToInclude) {
        return items.findAll { item ->
            TaskCalendarRouting.includes(item.labels, item.project_name, labelsToInclude, projectsToInclude)
        }

    }

    def resolveLabelNames(items) {
        items.each { item ->
            item.label_names = item.labels
        }
        return items
    }

    def resolveProjectName(items, projectsById) {
        items.each { item ->
            item.project_name = projectsById[item.project_id]
        }
        return items
    }

    def removeItemsWithNoDueDates(items) {
        return items.findAll { item -> item.due && item.due.date != null }
    }

    def renderDescription(item) {
        """Project: ${item.project_name}
        |Labels: ${item.label_names.join(", ")}
        |Priority: p${5-item.priority}
        |Todoist: https://app.todoist.com/app/task/${item.id}
        """.stripMargin()
    }








}

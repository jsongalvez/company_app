package com.companyb.companyapp

import com.companyb.companyapp.api.ApiRoutes
import com.companyb.companyapp.api.middleware.NulCharFilter
import com.companyb.companyapp.api.middleware.TraceIdFilter
import com.companyb.companyapp.api.routes.HealthRoutes
import com.companyb.companyapp.app.AppConfig
import com.companyb.companyapp.app.ScheduledJob
import com.companyb.companyapp.app.SchedulerLifecycle
import com.companyb.companyapp.audit.AuditLogRoutes
import com.companyb.companyapp.audit.OpLog
import com.companyb.companyapp.branch.BranchRoutes
import com.companyb.companyapp.branchday.BranchDayRoutes
import com.companyb.companyapp.branchday.BranchDayService
import com.companyb.companyapp.branchday.CloudflareTxt
import com.companyb.companyapp.branchday.OpTime
import com.companyb.companyapp.branchday.SiteHub
import com.companyb.companyapp.branchday.SiteHubCerts
import com.companyb.companyapp.branchday.SiteHubRoutes
import com.companyb.companyapp.client.ClientRoutes
import com.companyb.companyapp.commerce.BranchInventoryRoutes
import com.companyb.companyapp.commerce.ProductCategoryRoutes
import com.companyb.companyapp.commerce.ProductRoutes
import com.companyb.companyapp.commerce.ProductSaleRoutes
import com.companyb.companyapp.commission.CommissionRoutes
import com.companyb.companyapp.database.DatabaseConfig
import com.companyb.companyapp.exception.ConflictException
import com.companyb.companyapp.exception.ForbiddenException
import com.companyb.companyapp.exception.NotFoundException
import com.companyb.companyapp.exception.ValidationException
import com.companyb.companyapp.finance.AllowanceRoutes
import com.companyb.companyapp.finance.CompensationRoutes
import com.companyb.companyapp.finance.ExpenseRoutes
import com.companyb.companyapp.http.KotlinxSerializationMapper
import com.companyb.companyapp.http.SecurityHeaders
import com.companyb.companyapp.http.openapi.OpenApiCanonical
import com.companyb.companyapp.identity.AuthRoutes
import com.companyb.companyapp.identity.JwtService
import com.companyb.companyapp.identity.MeRoutes
import com.companyb.companyapp.identity.Password
import com.companyb.companyapp.identity.PasswordResetDelivery
import com.companyb.companyapp.identity.StartRoutes
import com.companyb.companyapp.identity.UserRoutes
import com.companyb.companyapp.identity.ViewAs
import com.companyb.companyapp.identity.ViewAsRoutes
import com.companyb.companyapp.logging.DeltaTimeConverter
import com.companyb.companyapp.logging.RequestElapsedConverter
import com.companyb.companyapp.logging.RequestLog
import com.companyb.companyapp.notification.NextAppointmentScheduler
import com.companyb.companyapp.notification.NotificationRoutes
import com.companyb.companyapp.observability.Auto5xxReport
import com.companyb.companyapp.observability.FeedbackRoutes
import com.companyb.companyapp.observability.IncidentDelivery
import com.companyb.companyapp.observability.IncidentService
import com.companyb.companyapp.observability.LabelSeal
import com.companyb.companyapp.observability.PostgresSpanExporter
import com.companyb.companyapp.observability.RouteLabels
import com.companyb.companyapp.observability.TelemetryRoutes
import com.companyb.companyapp.observability.Tracing
import com.companyb.companyapp.observability.UserFeedbackRoutes
import com.companyb.companyapp.observability.WebErrorAlerts
import com.companyb.companyapp.remittance.RemittancePickerRoutes
import com.companyb.companyapp.remittance.RemittanceRoutes
import com.companyb.companyapp.reporting.ClientHistoryRoutes
import com.companyb.companyapp.reporting.DailySalesSummaryRoutes
import com.companyb.companyapp.reporting.ExportRoutes
import com.companyb.companyapp.reporting.MonthlyRemittanceSummaryRoutes
import com.companyb.companyapp.reporting.MyHistoryRoutes
import com.companyb.companyapp.session.SessionBaseRateRoutes
import com.companyb.companyapp.session.SessionRoutes
import com.companyb.companyapp.session.VisitBookingRoutes
import com.companyb.companyapp.session.dashboard.DashboardRoutes
import com.companyb.companyapp.session.dashboard.TodayScreenRoutes
import com.companyb.companyapp.workforce.AttendanceRoutes
import com.companyb.companyapp.workforce.UserBranchAssignmentRoutes
import com.companyb.companyapp.workforce.relief.MedicalMissionDelegateRoutes
import com.companyb.companyapp.workforce.relief.ReliefAccessRoutes
import com.companyb.companyapp.workforce.relief.ReliefInviteReminderJob
import com.companyb.companyapp.workforce.relief.ReliefInviteRoutes
import com.companyb.companyapp.workforce.relief.ReliefRequestExpiryJob
import io.github.oshai.kotlinlogging.KotlinLogging
import io.javalin.Javalin
import io.javalin.http.BadRequestResponse
import io.javalin.http.HttpStatus
import io.javalin.http.UnauthorizedResponse
import io.javalin.http.staticfiles.Location
import io.javalin.openapi.plugin.OpenApiPlugin
import io.javalin.openapi.plugin.swagger.SwaggerPlugin

private val logger = KotlinLogging.logger {}

private const val KB = 1024L
private const val MAX_REQUEST_SIZE_KB = 64L
private const val HTTP_BAD_REQUEST = 400
private const val HTTP_FORBIDDEN = 403
private const val HTTP_NOT_FOUND = 404
private const val HTTP_CONFLICT = 409
private const val HTTP_INTERNAL_ERROR = 500
private const val TRACE_UNKNOWN = "unknown"

fun initializeJavalin(config: AppConfig) {
    logger.info { "[INITIALIZE-JAVALIN] Starting application" }

    Javalin
        .create { cfg ->
            configureHttpSurface(cfg, config)
            configureEvents(cfg)
            configureAuth(cfg)
            registerExceptionHandlers(cfg)
            registerServerErrorHandler(cfg)
            registerAllRoutes(cfg)
        }.start(config.appPort)
    logger.info { "[INITIALIZE-JAVALIN] Application started" }
}

/** What every response shares before any route: mapper, size limit, filters, headers, dev API map, web app. */
fun configureHttpSurface(
    cfg: io.javalin.config.JavalinConfig,
    config: AppConfig,
) {
    cfg.jsonMapper(KotlinxSerializationMapper())
    if (config.apiDocs) configureApiDocs(cfg)
    cfg.http.maxRequestSize = MAX_REQUEST_SIZE_KB * KB
    configureFilters(cfg, SecurityHeaders(config.webDir))
    config.webDir?.let { configureWebApp(cfg, it) }
}

private fun configureWebApp(
    config: io.javalin.config.JavalinConfig,
    webDir: String,
) {
    // Built files carry their content hash in the name, so a phone may keep them for good without asking again.
    config.staticFiles.add { files ->
        files.hostedPath = "/assets"
        files.directory = "$webDir/assets"
        files.location = Location.EXTERNAL
        files.headers = mapOf("Cache-Control" to "public, max-age=31536000, immutable")
    }
    config.staticFiles.add { files ->
        files.directory = webDir
        files.location = Location.EXTERNAL
        // Phones read this file to offer "Install app".
        files.mimeTypes.add("application/manifest+json", "webmanifest")
    }
    // No catch-all page: the app routes after "#", and a missing build file must be a 404, not the page,
    // because phones keep built files by name and a page saved as a script stays broken. "/" is the static index.html.
}

private fun configureApiDocs(config: io.javalin.config.JavalinConfig) {
    config.registerPlugin(
        OpenApiPlugin { openapi ->
            openapi.withDefinitionConfiguration { _, builder ->
                builder.info { info ->
                    info.title("CompanyApp Backend API")
                    info.version("1.0.0")
                }
                builder.withBearerAuth("BearerAuth")
            }
            // one canonical transformation owns the served document; offline
            // export calls the same function so the packaged app and export agree.
            openapi.withDefinitionProcessor(OpenApiCanonical.processor)
        },
    )
    config.registerPlugin(SwaggerPlugin())
}

private fun configureFilters(
    config: io.javalin.config.JavalinConfig,
    headers: SecurityHeaders,
) {
    config.routes.before {
        headers.apply(it)
        // logback.xml %X{traceId} %X == %mdc
        RequestElapsedConverter.startRequest()
        DeltaTimeConverter.startRequest()
        TraceIdFilter.before(it)
        NulCharFilter.before(it)
    }
    config.routes.after {
        TraceIdFilter.echo(it)
        OpLog.keep(it)
        RequestLog.complete(it)
    }
}

private fun configureEvents(config: io.javalin.config.JavalinConfig) {
    config.events.serverStartFailed {
        shutdownLifecycle()
    }
    config.events.serverStopping {
        shutdownLifecycle(closeDb = false)
    }
    config.events.serverStopped {
        shutdownLifecycle(stopScheduler = false)
    }
    config.events.serverStopFailed {
        shutdownLifecycle(stopScheduler = false)
    }
}

internal fun configureAuth(config: io.javalin.config.JavalinConfig) {
    config.routes.before("${ApiRoutes.API_PREFIX}*") { context ->
        val token = context.header("Authorization")?.removePrefix("Bearer ") ?: throw UnauthorizedResponse()
        val userId = JwtService.verifyToken(token) ?: throw UnauthorizedResponse()
        val runsAs = ViewAs.resolve(context, userId)
        context.attribute("userId", runsAs)
        OpTime.resolve(context)
        OpLog.answerRepeat(context, runsAs)
    }
}

/**
 * narrow production route seam callable by contract tests without database
 * or scheduler startup. Retains TraceIdFilter behavior via the caller's
 * config; tests capture method/path pairs with `config.events.handlerAdded`.
 */
fun registerAllRoutes(config: io.javalin.config.JavalinConfig) {
    HealthRoutes.register(config)
    registerAuthRoutes(config)
    MeRoutes.getMe(config)
    StartRoutes.register(config)
    MeRoutes.updateMe(config)
    MeRoutes.changePassword(config)
    MeRoutes.getCapabilities(config)
    ViewAsRoutes.register(config)
    MeRoutes.getBranches(config)
    MeRoutes.getActiveAttendance(config)
    AttendanceRoutes.clockIn(config)
    AttendanceRoutes.clockOut(config)
    AttendanceRoutes.mark(config)
    BranchRoutes.register(config)
    UserBranchAssignmentRoutes.register(config)
    UserRoutes.register(config)
    ReliefAccessRoutes.requestReliefAccess(config)
    ReliefAccessRoutes.grantReliefAccess(config)
    ReliefAccessRoutes.denyReliefAccess(config)
    ReliefAccessRoutes.cancelReliefAccess(config)
    ReliefAccessRoutes.listReliefAccess(config)
    ReliefAccessRoutes.listMine(config)
    ReliefAccessRoutes.listBranchOptions(config)
    ReliefInviteRoutes.register(config)
    MedicalMissionDelegateRoutes.listDelegates(config)
    MedicalMissionDelegateRoutes.assignDelegate(config)
    MedicalMissionDelegateRoutes.revokeDelegate(config)
    ClientRoutes.register(config)
    SessionBaseRateRoutes.register(config)
    VisitBookingRoutes.register(config)
    SessionRoutes.register(config)
    ProductCategoryRoutes.register(config)
    ProductRoutes.register(config)
    BranchInventoryRoutes.register(config)
    BranchDayRoutes.register(config)
    DashboardRoutes.register(config)
    TodayScreenRoutes.register(config)
    SiteHubRoutes.register(config)
    ProductSaleRoutes.register(config)
    CompensationRoutes.register(config)
    CommissionRoutes.register(config)
    DailySalesSummaryRoutes.register(config)
    ExpenseRoutes.register(config)
    AllowanceRoutes.register(config)
    NotificationRoutes.register(config)
    FeedbackRoutes.register(config)
    UserFeedbackRoutes.register(config)
    TelemetryRoutes.register(config)
    MonthlyRemittanceSummaryRoutes.register(config)
    RemittanceRoutes.register(config)
    RemittancePickerRoutes.register(config)
    AuditLogRoutes.register(config)
    ExportRoutes.register(config)
    MyHistoryRoutes.register(config)
    ClientHistoryRoutes.register(config)
}

private fun registerAuthRoutes(config: io.javalin.config.JavalinConfig) {
    AuthRoutes.login(config)
    AuthRoutes.refresh(config)
    AuthRoutes.acceptInvite(config)
    AuthRoutes.forgotPassword(config)
    AuthRoutes.resetPassword(config)
    AuthRoutes.logout(config)
}

internal fun registerExceptionHandlers(config: io.javalin.config.JavalinConfig) {
    config.routes.exception(BadRequestResponse::class.java) { e, ctx ->
        TraceIdFilter.echo(ctx)
        ctx.status(HTTP_BAD_REQUEST).json(mapOf("error" to (e.message ?: "Bad Request")))
        RequestLog.complete(ctx)
    }
    config.routes.exception(ValidationException::class.java) { e, ctx ->
        TraceIdFilter.echo(ctx)
        ctx.status(HTTP_BAD_REQUEST).json(mapOf("error" to (e.message ?: "Bad Request")))
        RequestLog.complete(ctx)
    }
    config.routes.exception(ForbiddenException::class.java) { e, ctx ->
        TraceIdFilter.echo(ctx)
        ctx.status(HTTP_FORBIDDEN).json(mapOf("error" to (e.message ?: "Forbidden")))
        RequestLog.complete(ctx)
    }
    config.routes.exception(NotFoundException::class.java) { e, ctx ->
        TraceIdFilter.echo(ctx)
        ctx.status(HTTP_NOT_FOUND).json(mapOf("error" to (e.message ?: "Not Found")))
        RequestLog.complete(ctx)
    }
    config.routes.exception(ConflictException::class.java) { e, ctx ->
        TraceIdFilter.echo(ctx)
        ctx.status(HTTP_CONFLICT).json(mapOf("error" to (e.message ?: "Conflict")))
        RequestLog.complete(ctx)
    }
}

/**
 * 5xx auto-file. A status handler (not a generic `Exception` handler)
 * so the domain handlers above keep their specificity: any response that
 * leaves the server as 500 files the same packet shape as a user report,
 * without user action. Dedup by trace id collapses the auto-file with a
 * user report for the same request.
 */
internal fun registerServerErrorHandler(config: io.javalin.config.JavalinConfig) {
    // Catch-all, nearest class wins: the HTTP-response and domain handlers above keep their statuses. It only
    // takes what Javalin would have answered as an uncaught 500, to keep the exception for the wide event.
    config.routes.exception(Exception::class.java) { e, ctx ->
        logger.error(e) { "[UNHANDLED] ${ctx.method().name} ${RouteLabels.routeLabel(ctx)}" }
        ctx.attribute(RequestLog.SERVER_ERROR_ATTRIBUTE, e)
        ctx.status(HttpStatus.INTERNAL_SERVER_ERROR)
    }
    config.routes.error(HttpStatus.INTERNAL_SERVER_ERROR) { ctx ->
        TraceIdFilter.echo(ctx)
        IncidentService.fileAuto5xx(
            Auto5xxReport(
                traceId = ctx.attribute<String>(TraceIdFilter.ATTRIBUTE) ?: TRACE_UNKNOWN,
                method = RouteLabels.normalizeMethod(ctx.method().name),
                route = RouteLabels.routeLabel(ctx),
                status = runCatching { ctx.statusCode() }.getOrDefault(HTTP_INTERNAL_ERROR),
                elapsedMs = RequestElapsedConverter.currentElapsedMs(),
                reporterRaw = ctx.attribute<String>("userId"),
            ),
        )
        ctx.status(HttpStatus.INTERNAL_SERVER_ERROR).json(mapOf("error" to "Internal Server Error"))
        RequestLog.complete(ctx)
    }
}

/**
 * application composition owns the concrete daily jobs; [SchedulerLifecycle]
 * keeps only executor lifecycle. Same three sweeps, same 24h periods:
 * appointments + relief-reminder at 07:00 Manila, relief-expiry at 04:05 Manila.
 */
private val schedulerLifecycle =
    SchedulerLifecycle(
        now = { java.time.ZonedDateTime.now(BranchDayService.manilaZone) },
        jobs =
            listOf(
                ScheduledJob(
                    name = "Notification",
                    initialDelayMs = NextAppointmentScheduler::nextRunDelayMs,
                    task = { NextAppointmentScheduler.run(java.time.Clock.system(BranchDayService.manilaZone)) },
                ),
                // expired relief requests announce themselves just after the 04:00 Manila
                // day boundary; same executor, own schedule.
                ScheduledJob(
                    name = "Relief-expiry",
                    initialDelayMs = ReliefRequestExpiryJob::nextRunDelayMs,
                    task = { ReliefRequestExpiryJob.run(java.time.Clock.system(BranchDayService.manilaZone)) },
                ),
                // accepted-invite reminders sweep at 07:00 Manila, same slot as appointments.
                ScheduledJob(
                    name = "Relief-reminder",
                    initialDelayMs = ReliefInviteReminderJob::nextRunDelayMs,
                    task = { ReliefInviteReminderJob.run(java.time.Clock.system(BranchDayService.manilaZone)) },
                ),
            ),
    )

/**
 * Single shutdown seam: every Javalin lifecycle event and the init
 * failure path drain through here with the same order (scheduler → mail →
 * database). Flags select the subset each event owns: stopping never owned
 * the database, stopped/stop-failed never owned the scheduler.
 */
private fun shutdownLifecycle(
    stopScheduler: Boolean = true,
    closeDb: Boolean = true,
) {
    if (stopScheduler) shutdownScheduler()
    PasswordResetDelivery.shutdown()
    IncidentDelivery.shutdown()
    Tracing.stop()
    if (closeDb) DatabaseConfig.close()
}

fun initializeScheduler() = schedulerLifecycle.start()

fun shutdownScheduler() = schedulerLifecycle.stop()

fun main() {
    main(AppConfig.parse())
}

fun main(config: AppConfig) {
    RequestElapsedConverter.startRequest()
    DeltaTimeConverter.startRequest()
    logger.info { "[INITIALIZATION] Starting initialization" }

    JwtService.init(config)
    LabelSeal.configure(System.getenv("TELEMETRY_SALT")?.takeIf { it.isNotBlank() } ?: config.jwtSecret)
    SiteHub.configure(config.jwtSecret)
    SiteHubCerts.configure(config.cloudflareDnsToken?.let { CloudflareTxt(it) })
    Password.init(config.authDummyPassword)
    PasswordResetDelivery.configure(config.smtp, config.passwordResetDevRelay)
    IncidentDelivery.configure(config.githubIssue, config.ntfy)
    WebErrorAlerts.configure(config.ntfy)

    DatabaseConfig.initialize(config)
    Tracing.start(PostgresSpanExporter())
    runCatching {
        initializeScheduler()
        initializeJavalin(config)
    }.onFailure {
        shutdownLifecycle()
    }.getOrThrow()

    val elapsed = RequestElapsedConverter.currentElapsedMs()
    logger.info { "[INITIALIZATION] Completed in $elapsed ms." }
    RequestElapsedConverter.endRequest()
    DeltaTimeConverter.endRequest()
}

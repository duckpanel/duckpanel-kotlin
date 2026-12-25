@file:OptIn(DuckpanelInternal::class)

package io.duckpanel

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicBoolean

// A distinct instance preserves the non-null public default through data-class copies
// while allowing platform bindings to distinguish an explicit "production" literal.
private val defaultProduction = String("production".toCharArray())

data class PerformanceOptions(
    val appStart: Boolean = true,
    val screenLoad: Boolean = true,
    val webVitals: Boolean = true,
    val hangs: Boolean = true,
    val frames: Boolean = true,
    val network: Boolean = true,
)

internal enum class PerformanceKind { APP_START, SCREEN_LOAD, WEB_VITALS, HANGS, FRAMES, NETWORK }

data class DuckpanelOptions(
    val endpoint: String? = null,
    val flushAt: Int = 50,
    val flushInterval: Long = 10000,
    val maxQueuedEvents: Int = 10000,
    val optOutByDefault: Boolean = false,
    val ttl: JsonElement? = null,
    val captureErrors: Boolean = true,
    val environment: String = defaultProduction,
    val beforeSend: ((JsonObject) -> JsonObject?)? = null,
    val release: String? = null,
    val appVersion: String? = null,
    val storageDirectory: File? = null,
    val performance: PerformanceOptions = PerformanceOptions(),
    val performanceSampleRate: Double = 1.0,
    val hangThresholdMs: Long = 500,
    val hangErrorMs: Long = 2000,
    val networkName: ((url: String, method: String, name: String) -> String?)? = null,
    val attachScreenshot: Boolean = false,
    val attachLogs: Boolean = false,
    val attachOn: AttachOn = AttachOn.UNHANDLED,
    val noScreenshotOn: List<String> = emptyList(),
    val mask: Boolean = true,
    val beforeAttachment: ((AttachmentInfo) -> Boolean)? = null,
    val updateId: String? = null,
    val frustration: Boolean = true,
    val logger: (String) -> Unit = { System.err.println(it) },
) {
    internal var requestTimeout = 30000L

    internal fun warn(line: String) {
        runCatching { logger(line) }.getOrElse { Unit }
    }
}

fun resolveEndpoint(
    endpoint: Any? = null,
    warning: (String) -> Unit = { System.err.println(it) },
): String? {
    if (endpoint == null || endpoint is String && endpoint.isBlank()) return Duckpanel.DEFAULT_ENDPOINT
    if (endpoint is String) {
        val uri = runCatching { URI(endpoint) }.getOrNull()
        if (uri?.host != null &&
            (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) &&
            uri.port <= 65535 &&
            uri.rawQuery == null &&
            uri.rawFragment == null
        ) {
            return endpoint.trimEnd('/')
        }
    }
    warning("duckpanel: invalid endpoint; expected an http(s) base URL without query or fragment")
    return null
}

/** The session clock returns milliseconds and is independent of delivery deadlines. */
class Duckpanel(
    private val sessionClock: () -> Long = System::currentTimeMillis,
    private val monotonicClock: () -> Double = { System.nanoTime() / 1e6 },
) {
    companion object {
        const val DEFAULT_ENDPOINT = "https://ingest.duckpanel.io"
    }

    private var client: DuckpanelClient? = null

    @Synchronized fun currentClient(logger: (String) -> Unit = { System.err.println(it) }): DuckpanelClient? {
        if (client == null) runCatching { logger("duckpanel: call before init, ignored") }.getOrElse { Unit }
        return client
    }

    fun init(
        projectKey: String,
        options: DuckpanelOptions = DuckpanelOptions(),
    ): DuckpanelClient = init(projectKey, options, emptyMap(), "production")

    /** Platform bindings supply automatic fields over JVM defaults and a fallback for an omitted environment. */
    @Synchronized fun init(
        projectKey: String,
        options: DuckpanelOptions,
        platformProperties: Map<String, String>,
        defaultEnvironment: String,
    ): DuckpanelClient = init(projectKey, options, platformProperties, defaultEnvironment, null)

    /** Not part of the supported API. */
    @DuckpanelInternal
    @JvmSynthetic
    @Synchronized
    fun init(
        projectKey: String,
        options: DuckpanelOptions,
        platformProperties: Map<String, String>,
        defaultEnvironment: String,
        platform: Platform?,
    ): DuckpanelClient {
        client?.let {
            it.duplicate()
            return it
        }
        val endpoint = resolveEndpoint(options.endpoint, options::warn)
        val environment = if (options.environment === defaultProduction) defaultEnvironment else options.environment
        val resolved = options.copy(endpoint = endpoint, environment = environment).also { it.requestTimeout = options.requestTimeout }
        return DuckpanelClient(projectKey, resolved, platformProperties, sessionClock, monotonicClock, platform).also {
            if (endpoint != null) client = it
        }
    }
}

class DuckpanelClient internal constructor(
    key: String,
    private val options: DuckpanelOptions,
    platformProperties: Map<String, String>,
    private val sessionClock: () -> Long,
    private val monotonicClock: () -> Double,
    platform: Platform? = null,
) {
    @Volatile private var screenListener: ((String) -> Unit)? = null

    @Volatile private var screenOptedOut = options.optOutByDefault
    private val screenLoads = ArrayDeque<Double>()
    private val hangThreshold = options.hangThresholdMs.coerceAtLeast(250)
    private var pendingHang: JsonObject? = null
    private var lastHang = Double.NEGATIVE_INFINITY
    private var currentScreen: String? = null
    private var warnedNetworkName = false
    private var summaries: Summaries? = null
    private var summaryTimer: ScheduledFuture<*>? = null
    private val timers = LinkedHashMap<String, Double>()
    private val errors = ErrorReports(options)
    private var workerThread: Thread? = null
    private val worker =
        ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "duckpanel").apply {
                isDaemon = true
                workerThread = this
            }
        }.apply {
            removeOnCancelPolicy = true
            setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        }
    internal val attachments = Attachments(options)
    private val storage = Storage(key, options)
    private val launch by lazy { platform?.let { Launch(storage.attachmentDirectory.parentFile!!, it, ::runFields) } }
    private val transport = Transport(key, options)
    private val threshold = options.flushAt.coerceIn(1, 500)
    private val interval = options.flushInterval.coerceIn(1000, 600000)
    private val cap = options.maxQueuedEvents.coerceIn(100, 100000)
    private val rate = options.performanceSampleRate.takeUnless { it.isNaN() }?.coerceIn(0.0, 1.0) ?: 1.0
    private val inSample = CompletableFuture<Boolean>()
    private lateinit var queue: DeliveryQueue
    private var session = Session()
    private val auto = automaticProperties(options.appVersion, platformProperties)
    private var resetListener: (() -> Unit)? = null
    private var consentListener: ((Boolean) -> Unit)? = null

    /** Not part of the supported API; for Duckpanel's own modules. May change in any release. */
    @DuckpanelInternal
    @JvmSynthetic
    public fun onConsent(listener: ((optedOut: Boolean) -> Unit)?) {
        submit {
            consentListener = listener
            notifyConsent()
        }
    }

    /** Not part of the supported API; for Duckpanel's own modules. May change in any release. */
    @DuckpanelInternal
    @JvmSynthetic
    public fun onReset(listener: (() -> Unit)?) {
        submit { resetListener = listener }
    }

    private fun notifyConsent() {
        consentListener?.let { listener -> runCatching { listener(optedOut) }.getOrElse { Unit } }
    }

    private val optedOut get() = queue.choice ?: options.optOutByDefault
    private var defaultTtl: Ttl? = null
    private var sending = false
    private var snapshot: ScheduledFuture<*>? = null
    private var wake: ScheduledFuture<*>? = null
    private val waiters = mutableListOf<CompletableFuture<Unit>>()
    private val cleanup = CompletableFuture<Unit>()
    private val closed = CompletableFuture<Unit>()
    private var closingAt = Long.MAX_VALUE
    private var stopped = false

    init {
        // Preserve the non-null init API without starting delivery or loading stored work on refusal.
        if (options.endpoint == null) {
            stopped = true
            queue = DeliveryQueue()
            inSample.complete(false)
            worker.shutdown()
            cleanup.complete(Unit)
            closed.complete(Unit)
        } else {
            start()
        }
    }

    internal fun measures(kind: PerformanceKind): Boolean =
        with(options.performance) {
            when (kind) {
                PerformanceKind.APP_START -> appStart
                PerformanceKind.SCREEN_LOAD -> screenLoad && isSampled()
                PerformanceKind.WEB_VITALS -> webVitals
                PerformanceKind.HANGS -> hangs
                PerformanceKind.FRAMES -> frames && isSampled()
                PerformanceKind.NETWORK -> network && isSampled()
            }
        }

    private fun isSampled(): Boolean = if (Thread.currentThread() === workerThread) inSample.getNow(false) else inSample.join()

    /** Not part of the supported API; for Duckpanel's own modules. May change in any release. */
    @DuckpanelInternal
    @JvmSynthetic
    public fun sampled(): CompletableFuture<Boolean> = inSample.thenApply { it }

    /** Not part of the supported API. */
    @DuckpanelInternal
    @JvmSynthetic
    fun markDebugged() {
        submit { launch?.markDebugged() }
    }

    private fun withGroups(fields: JsonObject) = if (queue.groups.isEmpty()) fields else JsonObject(fields + ("\$groups" to queue.groups))

    private fun runFields() =
        withGroups(
            buildJsonObject {
                put("\$session_id", session.id)
                auto["\$app_version"]?.let { put("\$app_version", it) }
                put("\$environment", errors.environment)
                errors.releaseFields.forEach { (key, value) -> put(key, value) }
            },
        )

    private fun publishContext() {
        if (!options.captureErrors || optedOut) return
        val target = launch ?: return
        val screen = currentScreen?.let { mapOf("\$screen_name" to JsonPrimitive(it)) }.orEmpty()
        val fields = JsonObject(runFields() + screen)
        runCatching { target.publish(fields, errors.crumbs) }.getOrElse { Unit }
    }

    private fun recoverCrash(
        crash: NativeCrash,
        run: JsonObject,
    ): Boolean {
        val report =
            errors.report(
                crash.type,
                crash.message,
                "signal",
                false,
                true,
                crash.frames,
                crash.modules,
                crash.time,
                previous = crash.context,
                run = run,
            )
                ?: return true
        return saveReport(report, crash.time, run)
    }

    private fun recoverExit(
        exit: ExitRecord,
        run: JsonObject,
    ) {
        val report =
            errors.report(
                exit.type,
                exit.message,
                exit.reason,
                false,
                true,
                JsonArray(exit.stack.take(100).map(::frame)),
                null,
                exit.time,
                probable = exit.probable,
                run = run,
            ) ?: return
        saveReport(report, exit.time, run)
    }

    // run: the previous run's fields from run.json (empty when it stored none); nothing comes from the new run's app version, release, environment or session.
    private fun saveReport(
        report: JsonObject,
        time: Long,
        run: JsonObject? = null,
    ): Boolean {
        val automatic = JsonObject(if (run == null) auto + ("\$session_id" to JsonPrimitive(session.id)) else auto - "\$app_version")
        val fitted =
            fitReport(report, if (run == null) session.withMark(withGroups(automatic)) else automatic, queue.registered) ?: return true
        var saved = false
        append("\$error", time, JsonObject(fitted - "\$attachments"), defaultTtl?.eventDays(time)) { saved = true }
        return saved
    }

    private fun start() {
        if (options.hangErrorMs in 1 until hangThreshold) options.warn("duckpanel: hangErrorMs clamped to $hangThreshold")
        if (hangThreshold != options.hangThresholdMs) options.warn("duckpanel: hangThresholdMs clamped to $hangThreshold")
        if (rate != options.performanceSampleRate) options.warn("duckpanel: performanceSampleRate clamped to $rate")
        if (threshold != options.flushAt) options.warn("duckpanel: flushAt clamped to $threshold")
        if (interval != options.flushInterval) options.warn("duckpanel: flushInterval clamped to $interval")
        if (cap != options.maxQueuedEvents) options.warn("duckpanel: maxQueuedEvents clamped to $cap")
        worker.execute {
            try {
                defaultTtl = validTtl(options.ttl, System.currentTimeMillis(), options::warn)
                queue =
                    runCatching { storage.read() }.getOrElse {
                        options.warn("duckpanel: cannot read state, starting empty")
                        DeliveryQueue()
                    }
                queue.registered = JsonObject(queue.registered - RESERVED_PROPERTIES)
                screenOptedOut = optedOut
                inSample.complete(queue.sample < rate)
            } finally {
                inSample.complete(false)
            }
            if (!optedOut) queue.trim(cap)
            runCatching { attachments.recover(storage.attachmentDirectory, queue, optedOut) }.getOrElse { Unit }
            runCatching {
                launch?.recover(
                    optedOut,
                    options.captureErrors,
                    if (hangErrorMs() != null) ::recoverHang else null,
                    ::recoverExit,
                    ::recoverCrash,
                )
            }.onFailure { options.warn("duckpanel: cannot recover previous run") }
            publishContext()
            if (optedOut) {
                queue.discard()
                save()
            } else {
                if (queue.events.isNotEmpty()) {
                    drain()
                } else {
                    save()
                    pump()
                }
            }
        }
        worker.scheduleAtFixedRate({
            if (closingAt == Long.MAX_VALUE &&
                queue.events.isNotEmpty()
            ) {
                drain()
            }
        }, interval, interval, MILLISECONDS)
    }

    @Synchronized private fun submit(action: () -> Unit): Boolean {
        if (options.endpoint == null) options.warn("duckpanel: call before init, ignored")
        if (stopped) return false
        worker.execute { runCatching(action).onFailure { options.warn("duckpanel: invalid input, ignored") } }
        return true
    }

    internal fun duplicate() {
        submit { options.warn("duckpanel: already initialized") }
    }

    /** Completes after the local save attempt, independently of HTTP delivery. */
    fun track(
        event: String,
        props: JsonObject = JsonObject(emptyMap()),
        ttl: JsonElement? = null,
    ): CompletableFuture<Unit> {
        val time = System.currentTimeMillis()
        val saved =
            change {
                if (optedOut) return@change
                enqueue(event, callerProperties(props), ttl, time)
            }
        if (Thread.currentThread() !== workerThread && saved !== closed) saved.join()
        return saved
    }

    /** Manual capture is independent of automatic capture. Wait only for the local write. */
    fun captureError(
        throwable: Throwable?,
        context: JsonObject? = null,
    ) = capture(throwable, context, false)

    /** Platform crash handlers call this before delegating. Waits for local persistence only. */
    fun captureFatal(throwable: Throwable) = capture(throwable, null, true)

    private val crashing = AtomicBoolean()

    // Set once the uncaught-crash handler starts. The process may linger (a crash dialog), so
    // nothing more is built or sent; saved events and crash attachments go at the next start.
    @Volatile private var crashed = false

    @DuckpanelInternal
    @JvmSynthetic
    fun captureCrash(throwable: Throwable) {
        crashed = true
        runCatching { capture(throwable, null, true, crash = true) }.getOrElse { Unit }
    }

    private fun captureCrashItems(
        event: JsonObject,
        plan: List<AttachmentInfo>,
        held: List<HeldAttachment>,
        time: Long,
    ) {
        if (!crashing.compareAndSet(false, true)) return
        try {
            val items = mutableListOf<HeldAttachment>()
            for (info in plan) {
                if (!fitsAttachments(held + items, 0)) break
                val item = attachments.capture(info, time) ?: continue
                if (fitsAttachments(held + items, item.bytes.size)) items.add(item)
            }
            if (items.isNotEmpty()) saveCrash(storage.attachmentDirectory, event, items)
        } finally {
            crashing.set(false)
        }
    }

    // Worker-owned. Removing a pending write also invalidates its caller's capture result.
    private val pendingReports = mutableSetOf<() -> Unit>()
    private val pendingSavedOnClose = CompletableFuture<Unit>()

    @DuckpanelInternal
    @JvmSynthetic
    fun attachmentSource(source: AttachmentSource?) {
        attachments.source = source
    }

    private fun capture(
        throwable: Throwable?,
        context: JsonObject?,
        fatal: Boolean,
        crash: Boolean = false,
    ) {
        if (Thread.currentThread() === workerThread) return
        val time = System.currentTimeMillis()
        val now = monotonicClock()
        var pending: (() -> Unit)? = null
        val saved =
            change {
                if (optedOut) return@change
                if (throwable == null) {
                    options.warn("duckpanel: missing throwable, ignored")
                    return@change
                }
                val report = withGroups(errors.capture(throwable, context, time, fatal, currentScreen) ?: return@change)
                val automatic = session.withMark(JsonObject(auto + ("\$session_id" to JsonPrimitive(session.at(sessionClock())))))
                val fitted = fitReport(report, automatic, queue.registered)
                if (fitted == null) {
                    options.warn("duckpanel: error report exceeds 64 KiB, ignored")
                    return@change
                }
                val registered = queue.registered

                fun finish(props: JsonObject): JsonObject {
                    errors.record("\$error", JsonObject(emptyMap()), time)
                    publishContext()
                    return append("\$error", time, props, defaultTtl?.eventDays(time)) {
                        if (crash) launch?.let { runCatching(it::markCrash).getOrElse { options.warn("duckpanel: crash mark failed") } }
                    }
                }
                if (crash) {
                    val event = finish(fitted)
                    val plan = attachments.plan(fitted, currentScreen, now)
                    if (plan.isNotEmpty()) {
                        val held = attachments.held.values.toList()
                        pending = { captureCrashItems(event, plan, held, time) }
                    }
                    return@change
                }
                val plan = attachments.plan(fitted, currentScreen, now)
                if (plan.isEmpty()) {
                    finish(fitted)
                } else {
                    val saveBare: () -> Unit = { finish(fitted) }
                    pendingReports.add(saveBare)
                    pending = {
                        val items = plan.mapNotNull { attachments.capture(it, time) }
                        val written =
                            change {
                                if (pendingReports.remove(saveBare) && !optedOut) {
                                    finish(attachments.list(items, report, automatic, registered) ?: fitted)
                                }
                            }
                        if (written === closed) pendingSavedOnClose.join() else written.join()
                    }
                }
            }
        if (saved !== closed) saved.join()
        pending?.invoke()
    }

    private fun change(action: () -> Unit): CompletableFuture<Unit> {
        val saved = CompletableFuture<Unit>()
        val accepted =
            submit {
                try {
                    action()
                } finally {
                    saved.complete(Unit)
                }
            }
        return if (accepted) saved else closed
    }

    /** Not part of the supported API; for Duckpanel's own modules. May change in any release. */
    @DuckpanelInternal
    @JvmSynthetic
    public fun onScreen(listener: ((String) -> Unit)?) {
        synchronized(this) {
            if (!stopped) screenListener = listener
        }
    }

    fun screen(name: String): CompletableFuture<Unit> {
        val time = System.currentTimeMillis()
        val saved =
            change {
                if (name.isEmpty()) return@change options.warn("duckpanel: empty screen name, ignored")
                val screen =
                    if (name.codePointCount(0, name.length) > 200) {
                        options.warn("duckpanel: screen name shortened to 200 characters")
                        name.substring(0, name.offsetByCodePoints(0, 200))
                    } else {
                        name
                    }
                currentScreen = screen
                if (!optedOut) errors.screen(screen, time)
                publishContext()
            }
        if (!screenOptedOut && name.isNotEmpty()) {
            screenListener?.let { listener -> runCatching { listener(name) }.getOrElse { Unit } }
        }
        return saved
    }

    fun time(name: String): CompletableFuture<Unit> {
        val start = monotonicClock()
        return change {
            if (optedOut) return@change
            if (name.codePointCount(0, name.length) !in 1..255) {
                options.warn("duckpanel: timer name must contain 1 to 255 characters, ignored")
                return@change
            }
            if (name in timers) {
                options.warn("duckpanel: timer already running, restarting")
            } else if (timers.size >= 100) {
                options.warn("duckpanel: 100 timers already running, ignored")
                return@change
            }
            timers[name] = start
        }
    }

    fun timeEnd(
        name: String,
        props: JsonObject = JsonObject(emptyMap()),
    ): CompletableFuture<Unit> {
        val end = monotonicClock()
        return change {
            if (optedOut) return@change
            val start = timers.remove(name) ?: return@change options.warn("duckpanel: timer not running, ignored")
            val duration = Math.round(end - start)
            if (duration !in 0L..86_400_000L) return@change options.warn("duckpanel: timer duration outside 0 to 24 hours, ignored")
            val fields =
                buildJsonObject {
                    put("\$name", name)
                    put("\$duration_ms", duration)
                }
            queuePerformance("\$timing", fields, props)
        }
    }

    /** Not part of the supported API; for Duckpanel's own modules. May change in any release. */
    @DuckpanelInternal
    @JvmSynthetic
    public fun recordAppStart(
        ms: Double,
        kind: String,
    ) {
        record(PerformanceKind.APP_START, ms) { _, duration ->
            if (kind != "cold" && kind != "warm") return@record options.warn("duckpanel: invalid start kind, ignored")
            if (duration > 60_000) return@record
            val fields =
                buildJsonObject {
                    put("\$duration_ms", duration)
                    put("\$start_kind", kind)
                }
            queuePerformance("\$app_start", fields)
        }
    }

    /** Not part of the supported API; for Duckpanel's own modules. May change in any release. */
    @DuckpanelInternal
    @JvmSynthetic
    public fun recordScreenLoad(ms: Double) {
        record(PerformanceKind.SCREEN_LOAD, ms) { now, duration ->
            val screen = currentScreen ?: return@record
            if (duration > 60_000) return@record
            while (screenLoads.isNotEmpty() && now - screenLoads.first() >= 60_000) screenLoads.removeFirst()
            if (screenLoads.size >= 60) return@record
            screenLoads.addLast(now)
            val fields =
                buildJsonObject {
                    put("\$duration_ms", duration)
                    put("\$screen_name", screen)
                }
            queuePerformance("\$screen_load", fields)
        }
    }

    /** Not part of the supported API. */
    @DuckpanelInternal
    @JvmSynthetic
    fun hangErrorMs(): Long? =
        options.hangErrorMs.takeIf { it > 0 && options.performance.hangs && options.captureErrors }?.coerceAtLeast(hangThreshold)

    /** Not part of the supported API. */
    @DuckpanelInternal
    @JvmSynthetic
    fun hangStack(stack: Array<StackTraceElement>) {
        val threshold = hangErrorMs() ?: return
        val time = System.currentTimeMillis()
        change {
            if (optedOut) return@change
            val candidate =
                buildJsonObject {
                    put("time", time)
                    put("\$error_type", "Hang")
                    put("\$error_message", "Main thread blocked for at least $threshold ms")
                    put("\$mechanism", "hang")
                    put("\$handled", false)
                    put("\$fatal", true)
                    put("\$frames", JsonArray(stack.take(100).map(::frame)))
                    currentScreen?.let { put("\$screen_name", it) }
                    put("\$environment", errors.environment)
                    put("\$trail", JsonArray(errors.crumbs.toList()))
                }
            pendingHang = candidate
            launch?.saveHang(candidate)
        }
    }

    private fun recoverHang(
        candidate: JsonObject,
        run: JsonObject,
    ) = reportHang(candidate, true, run)

    private fun reportHang(
        candidate: JsonObject,
        fatal: Boolean,
        run: JsonObject? = null,
    ) {
        val time = candidate.getValue("time").jsonPrimitive.long
        val report =
            errors.report(
                "Hang",
                candidate.getValue("\$error_message").jsonPrimitive.content,
                "hang",
                false,
                fatal,
                candidate.getValue("\$frames") as JsonArray,
                null,
                time,
                screen = candidate["\$screen_name"]?.jsonPrimitive?.content,
                // The hang's own trail and environment when it is reported on a later launch.
                previous = run?.let { JsonObject(candidate.filterKeys { it == "\$trail" || it == "\$environment" }) },
                run = run,
            ) ?: return
        saveReport(report, time, run)
    }

    /** Not part of the supported API; for Duckpanel's own modules. May change in any release. */
    @DuckpanelInternal
    @JvmSynthetic
    public fun recordHang(ms: Double) {
        val now = monotonicClock()
        change {
            val candidate = pendingHang
            pendingHang = null
            try {
                if (optedOut || !measures(PerformanceKind.HANGS)) return@change
                val duration = Math.round(ms)
                if (!ms.isFinite() || duration < 0) return@change options.warn("duckpanel: invalid duration, ignored")
                recordHangNumber(now, duration)
                if (candidate != null && ms >= (hangErrorMs() ?: return@change)) reportHang(candidate, false)
            } finally {
                launch?.clearHang()
            }
        }
    }

    private fun recordHangNumber(
        now: Double,
        duration: Long,
    ) {
        if (duration < hangThreshold || now - lastHang < 10_000) return
        lastHang = now
        val fields =
            buildJsonObject {
                put("\$duration_ms", duration)
                currentScreen?.let { put("\$screen_name", it) }
            }
        queuePerformance("\$hang", fields)
    }

    /** Not part of the supported API; for Duckpanel's own modules. May change in any release. */
    @DuckpanelInternal
    @JvmSynthetic
    public fun recordFrame(ms: Double) {
        recordSummary(PerformanceKind.FRAMES, ms) { window, duration -> window.frame(currentScreen ?: "unknown", duration) }
    }

    /** Not part of the supported API; for Duckpanel's own modules. May change in any release. */
    @DuckpanelInternal
    @JvmSynthetic
    public fun recordCall(
        endpoint: String,
        method: String,
        ms: Double,
        failed: Boolean,
    ) {
        recordSummary(PerformanceKind.NETWORK, ms) { window, duration -> window.call(endpoint, method, duration, failed) }
    }

    /** Not part of the supported API; for Duckpanel's own modules. May change in any release. */
    @DuckpanelInternal
    @JvmSynthetic
    public fun recordRequest(
        url: String,
        method: String,
        ms: Double,
        status: Int?,
    ) {
        record(PerformanceKind.NETWORK, ms) { now, duration ->
            val base = options.endpoint ?: return@record
            if (url == base || url.startsWith("$base/") || url.startsWith("$base?") || url.startsWith("$base#")) return@record
            val default = endpointName(url) ?: return@record
            val verb = method.uppercase()
            val name = requestName(url, verb, default) ?: return@record
            summaryWindow(now).call(name, verb, duration, status == null || status >= 500)
        }
    }

    private fun requestName(
        url: String,
        method: String,
        default: String,
    ): String? {
        val callback = options.networkName ?: return default
        val name = runCatching { callback(url, method, default) }.getOrDefault("")
        if (name != "") return name
        if (!warnedNetworkName) {
            warnedNetworkName = true
            options.warn("duckpanel: networkName failed or returned an empty name, using default")
        }
        return default
    }

    private fun record(
        kind: PerformanceKind,
        ms: Double,
        add: (Double, Long) -> Unit,
    ) {
        val now = monotonicClock()
        submit {
            if (optedOut || !measures(kind)) return@submit
            val duration = Math.round(ms)
            if (!ms.isFinite() || duration < 0) return@submit options.warn("duckpanel: invalid duration, ignored")
            add(now, duration)
        }
    }

    private fun recordSummary(
        kind: PerformanceKind,
        ms: Double,
        add: (Summaries, Long) -> Unit,
    ) {
        record(kind, ms) { now, duration -> add(summaryWindow(now), duration) }
    }

    private class Burst(
        val x: Double,
        val y: Double,
        val width: Double,
        val height: Double,
        val target: String,
        var last: Double,
        var count: Int = 1,
    )

    private var burst: Burst? = null
    private var rageSession: String? = null
    private var rageCount = 0
    private val lastRage = mutableMapOf<String, Double>()

    @DuckpanelInternal
    @JvmSynthetic
    public fun recordClick(
        x: Double,
        y: Double,
        width: Double,
        height: Double,
        target: String,
    ): CompletableFuture<Unit> =
        change {
            if (!options.frustration || optedOut || target.isEmpty() || width <= 0 || height <= 0) return@change
            val now = monotonicClock()
            val active = burst
            if (active != null && now - active.last < 1000 && Math.hypot(x - active.x, y - active.y) <= 30) {
                active.last = now
                if (active.count < 50) active.count++
            } else {
                endBurst(now)
                val name =
                    if (target.codePointCount(0, target.length) >
                        120
                    ) {
                        target.substring(0, target.offsetByCodePoints(0, 120))
                    } else {
                        target
                    }
                burst = Burst(x, y, width, height, name, now)
            }
            worker.schedule({ checkDue() }, 1000, MILLISECONDS)
        }

    private fun endBurst(now: Double) {
        val clicks = burst ?: return
        burst = null
        if (clicks.count < 3 || optedOut) return
        lastRage.entries.removeAll { now - it.value >= 5000 }
        if (clicks.target in lastRage) return
        val id = session.at(sessionClock())
        if (rageSession != id) {
            rageSession = id
            rageCount = 0
        }
        if (rageCount >= 10) return
        val fields =
            buildJsonObject {
                put("\$kind", "rage_click")
                put("\$target", clicks.target)
                put("\$count", clicks.count)
                put("\$x", Math.round(1000 * clicks.x / clicks.width).coerceIn(0, 1000))
                put("\$y", Math.round(1000 * clicks.y / clicks.height).coerceIn(0, 1000))
                currentScreen?.let { put("\$screen_name", it) }
            }
        if (queuePerformance("\$frustration", fields, sessionId = id)) {
            rageCount++
            lastRage[clicks.target] = now
        }
    }

    private fun summaryWindow(now: Double): Summaries {
        summaries?.let { if (Math.round(now - it.start) >= SUMMARY_WINDOW_MS) endWindow() }
        return summaries ?: Summaries(now).also {
            summaries = it
            scheduleSummary(SUMMARY_WINDOW_MS)
        }
    }

    @OptIn(DuckpanelInternal::class)
    private fun scheduleSummary(delay: Long) {
        summaryTimer?.cancel(false)
        summaryTimer = worker.schedule({ checkDue() }, delay, MILLISECONDS)
    }

    /** Not part of the supported API; for Duckpanel's own modules. May change in any release. */
    @DuckpanelInternal
    @JvmSynthetic
    public fun checkDue() {
        val now = monotonicClock()
        submit {
            burst?.let { if (now - it.last >= 1000) endBurst(now) }
            val window = summaries ?: return@submit
            val remaining = SUMMARY_WINDOW_MS - Math.round(now - window.start)
            if (remaining <= 0) endWindow() else scheduleSummary(remaining)
        }
    }

    private fun endWindow(discard: Boolean = false) {
        val window = summaries ?: return
        summaries = null
        summaryTimer?.cancel(false)
        summaryTimer = null
        if (discard) return
        for ((scene, histogram) in window.frames) {
            val fields =
                buildJsonObject {
                    put("\$scene", scene)
                    put("\$buckets", histogram.buckets())
                }
            queuePerformance("\$frame_stats", fields, summary = true)
        }
        for ((pair, histogram) in window.calls) {
            val fields =
                buildJsonObject {
                    put("\$endpoint", pair.first)
                    put("\$method", pair.second)
                    put("\$buckets", histogram.buckets())
                    put("\$failed", histogram.failed)
                }
            queuePerformance("\$network_stats", fields, summary = true)
        }
    }

    private fun queuePerformance(
        event: String,
        fields: JsonObject,
        caller: JsonObject = JsonObject(emptyMap()),
        summary: Boolean = false,
        sessionId: String? = null,
    ): Boolean {
        if (optedOut) return false
        if (caller.keys.any { it.startsWith('$') }) {
            options.warn("duckpanel: reserved timing property, ignored")
            return false
        }
        val time = System.currentTimeMillis()
        val properties =
            buildJsonObject {
                for (key in listOf("\$platform", "\$os", "\$os_version", "\$app_version", "\$device_model")) {
                    auto[key]?.let { put(key, it) }
                }
                errors.releaseFields.forEach { (key, value) -> put(key, value) }
                if (!summary) put("\$session_id", sessionId ?: session.at(sessionClock()))
                caller.forEach { (key, value) -> put(key, value) }
                fields.forEach { (key, value) -> put(key, value) }
            }
        val merged = if (summary) properties else session.withMark(properties)
        if (!summary) publishContext()
        if (!validEvent(event, merged, options::warn)) return false
        append(event, time, merged, defaultTtl?.eventDays(time))
        return true
    }

    fun group(
        type: String,
        id: String?,
        props: JsonObject? = null,
    ): CompletableFuture<Unit> =
        change {
            if (optedOut) return@change
            val groups = queue.groups
            if (!type.matches(Regex("[a-z0-9_]{1,40}")) ||
                (id != null && id.codePointCount(0, id.length) !in 1..255) ||
                (id != null && type !in groups && groups.size >= 5)
            ) {
                options.warn("duckpanel: invalid group or too many groups, ignored")
                return@change
            }
            if (props != null && !validEvent("\$group_set", props, options::warn)) return@change
            queue.groups = JsonObject(if (id == null) groups - type else groups + (type to JsonPrimitive(id)))
            if (id != null && props != null) {
                val fields =
                    buildJsonObject {
                        put("\$group_type", type)
                        put("\$group_id", id)
                        put("\$set", props)
                    }
                if (!enqueue("\$group_set", fields, null, System.currentTimeMillis(), internalEvent = true)) {
                    queue.groups = groups
                    return@change
                }
            } else {
                publishContext()
            }
            save()
        }

    private fun enqueue(
        event: String,
        props: JsonObject,
        ttl: JsonElement?,
        time: Long,
        internalEvent: Boolean = false,
    ): Boolean {
        if (optedOut) return false
        val properties =
            buildJsonObject {
                queue.registered.forEach { (key, value) -> put(key, value) }
                auto.forEach { (key, value) -> put(key, value) }
                errors.releaseFields.forEach { (key, value) -> put(key, value) }
                currentScreen?.let { put("\$screen_name", it) }
                put("\$session_id", session.at(sessionClock()))
                props.forEach { (key, value) -> put(key, value) }
            }
        val merged = session.withMark(withGroups(properties))
        val valid = if (internalEvent) validEvent(event, merged, options::warn) else validTrack(event, merged, options::warn)
        if (!valid) return false
        val custom = if (event.startsWith('$')) null else validTtl(ttl, time, options::warn)
        val days = listOfNotNull(defaultTtl, custom).minOfOrNull { it.eventDays(time) }
        errors.record(event, props, time)
        publishContext()
        append(event, time, merged, days)
        return true
    }

    private fun append(
        event: String,
        time: Long,
        merged: JsonObject,
        days: Int?,
        onSaved: (() -> Unit)? = null,
    ): JsonObject {
        val id = merged["\$session_id"]
        // Another event may have queued while an error waited for attachments.
        val props = if ("\$session_start" in merged && !session.peekMark(id)) JsonObject(merged - "\$session_start") else merged
        val item = wireEvent(event, time, queue.distinct, props, days)
        queue.events.add(item)
        if ("\$session_start" in props) session.commitMark(id)
        val dropped = queue.dropped
        queue.trim(cap)
        if (queue.dropped != dropped) attachments.sweep(queue)
        val appended = runCatching { storage.append(queue, item) }.isSuccess
        if (!crashed && queue.events.size >= threshold) {
            queue.build(threshold)
            if (!sending) {
                if (save()) onSaved?.invoke()
                pump()
                return item
            }
        }
        if (!appended || event == "\$error") {
            if (save()) onSaved?.invoke()
        } else if (snapshot == null) {
            snapshot = worker.schedule({ save() }, 100, MILLISECONDS)
        }
        return item
    }

    private fun callerProperties(props: JsonObject): JsonObject {
        val reserved = props.keys.intersect(RESERVED_PROPERTIES)
        if (reserved.isEmpty()) return props
        for (key in reserved) options.warn("duckpanel: reserved property $key, ignored")
        return JsonObject(props - reserved)
    }

    fun register(props: JsonObject) =
        change {
            if (optedOut) return@change
            val allowed = callerProperties(props)
            if (validTrack("register", allowed, options::warn)) {
                queue.registered = JsonObject(queue.registered + allowed)
                save()
            }
        }

    fun identify(userId: String) =
        change {
            if (optedOut) return@change
            if (userId.isEmpty()) {
                options.warn("duckpanel: identify() needs a user id, ignored")
            } else if (userId != queue.distinct) {
                queue.distinct = userId
                enqueue("\$identify", buildJsonObject { put("\$anon_distinct_id", queue.anonymous) }, null, System.currentTimeMillis())
            }
        }

    private fun update(
        name: String,
        props: JsonObject,
    ) = track(name, buildJsonObject { put(name, props) })

    fun setUserProperties(props: JsonObject) = update("\$set", props)

    fun setOnce(props: JsonObject) = update("\$set_once", props)

    fun increment(
        name: String,
        by: Number = 1,
    ) = change {
        if (!optedOut) {
            val props = buildJsonObject { put("\$add", buildJsonObject { put(name, by) }) }
            enqueue("\$add", props, null, System.currentTimeMillis())
        }
    }

    fun reset() =
        change {
            burst = null
            pendingReports.clear()
            clearUploads()
            queue.anonymous = UUID.randomUUID().toString()
            queue.distinct = queue.anonymous
            queue.registered = JsonObject(emptyMap())
            queue.groups = JsonObject(emptyMap())
            errors.clear()
            session = Session()
            pendingHang = null
            launch?.clear()
            if (!optedOut) launch?.let { runCatching(it::begin).getOrElse { Unit } }
            runCatching<Unit> { resetListener?.invoke() }.getOrElse { Unit }
            publishContext()
            save()
        }

    fun optOut() =
        change {
            burst = null
            pendingReports.clear()
            clearUploads()
            errors.clear()
            pendingHang = null
            launch?.clear()
            timers.clear()
            endWindow(discard = true)
            queue.choice = true
            screenOptedOut = optedOut
            wake?.cancel(false)
            queue.discard()
            save()
            notifyConsent()
        }

    fun optIn() =
        change {
            errors.clear()
            if (optedOut) launch?.let { runCatching(it::begin).getOrElse { Unit } }
            queue.choice = false
            screenOptedOut = optedOut
            save()
            notifyConsent()
            publishContext()
        }

    fun hasOptedOut(): CompletableFuture<Boolean> {
        val result = CompletableFuture<Boolean>()
        return if (submit { result.complete(optedOut) }) result else closed.thenApply { optedOut }
    }

    /** Record foreground activity even when no event accompanies the transition. */
    fun foreground() {
        submit {
            session.at(sessionClock())
            publishContext()
        }
    }

    /** Wait for local persistence only. HTTP runs independently on the transport thread. */
    fun background() {
        val saved =
            change {
                endWindow()
                drain()
            }
        if (Thread.currentThread() !== workerThread && saved !== closed) saved.join()
    }

    /** Release platform observers once the client has finished closing. */
    fun onClosed(action: Runnable) {
        cleanup.thenRun(action)
    }

    fun flush(): CompletableFuture<Unit> {
        val result = CompletableFuture<Unit>()
        val accepted =
            submit {
                waiters.add(result)
                drain()
            }
        return if (accepted) result else closed
    }

    @Synchronized fun close(): CompletableFuture<Unit> {
        if (!stopped) {
            stopped = true
            screenListener = null
            worker.execute {
                consentListener = null
                resetListener = null
                clearUploads()
                try {
                    pendingReports.forEach { it() }
                } finally {
                    pendingReports.clear()
                    pendingSavedOnClose.complete(Unit)
                }
                endWindow()
                closingAt = System.currentTimeMillis()
                drain()
            }
        }
        return closed
    }

    private fun save(): Boolean {
        snapshot?.cancel(false)
        snapshot = null
        return runCatching { storage.save(queue) }.onFailure { options.warn("duckpanel: unable to save state") }.isSuccess
    }

    private fun drain() {
        while (!crashed && queue.events.isNotEmpty()) queue.build(threshold)
        save()
        pump()
    }

    private var generation = 0L
    private var uploading = false
    private var uploadWake: ScheduledFuture<*>? = null

    private fun clearUploads() {
        generation++
        uploadWake?.cancel(false)
        attachments.held.clear()
    }

    private fun upload(now: Long) {
        if (crashed || uploading || attachments.held.isEmpty()) return
        uploadWake?.cancel(false)
        val (id, item) =
            attachments.held.entries
                .filter { it.value.token != null }
                .minByOrNull { it.value.due } ?: return
        if (item.expired(now)) {
            attachments.held.remove(id)
            upload(now)
            return
        }
        if (item.due > now) {
            uploadWake = worker.schedule({ pump() }, item.due - now, MILLISECONDS)
            return
        }
        val started = generation
        uploading = true
        item.attempts++
        val complete: (Int) -> Unit = { status ->
            submit {
                uploading = false
                if (generation == started && !item.retry(status, System.currentTimeMillis())) attachments.held.remove(id)
                pump()
            }
        }
        runCatching { transport.put(id, item, complete) }.onFailure { complete(0) }
    }

    private fun pump() {
        upload(System.currentTimeMillis())
        if (sending) return
        wake?.cancel(false)
        val now = System.currentTimeMillis()
        val batch = queue.batches.firstOrNull { !crashed && it.due <= minOf(now, closingAt) }
        if (batch == null) {
            if (uploading && closingAt == Long.MAX_VALUE) return
            val finished = waiters.toList()
            waiters.clear()
            finished.forEach { it.complete(Unit) }
            if (closingAt != Long.MAX_VALUE) {
                worker.shutdown()
                // Release platform hooks before close().join() allows immediate reinitialization.
                cleanup.complete(Unit)
                closed.complete(Unit)
            } else if (!crashed) {
                queue.batches.minOfOrNull { it.due }?.let { wake = worker.schedule({ pump() }, it - now, MILLISECONDS) }
            }
            return
        }
        if (snapshot != null) save()
        sending = true
        val complete: (Int, String) -> Unit = { status, body ->
            worker.execute {
                sending = false
                // Eviction can remove even the active batch while HTTP is outstanding.
                if (batch in queue.batches) {
                    if (retryable(status)) {
                        batch.retry()
                    } else {
                        attachments.answer(batch, body)
                        queue.delivered(batch)
                        attachments.sweep(queue)
                        save()
                    }
                }
                pump()
            }
        }
        runCatching { transport.post(batch, complete) }.onFailure {
            options.warn("duckpanel: cannot send request")
            complete(0, "")
        }
    }
}

internal class Session {
    var id = UUID.randomUUID().toString()
        private set
    private var last: Long? = null

    private var marked: String? = null

    fun peekMark(sessionId: JsonElement?) = marked != id && sessionId == JsonPrimitive(id)

    fun commitMark(sessionId: JsonElement?) {
        if (peekMark(sessionId)) marked = id
    }

    fun withMark(props: JsonObject): JsonObject =
        if (peekMark(props["\$session_id"])) JsonObject(props + ("\$session_start" to JsonPrimitive(true))) else props

    fun at(time: Long): String {
        if (time - (last ?: time) > 1800000L) id = UUID.randomUUID().toString()
        last = time
        return id
    }
}

private fun automaticProperties(
    appVersion: String?,
    platformProperties: Map<String, String>,
): JsonObject {
    val name = System.getProperty("os.name", "").lowercase()
    val os =
        when {
            name.startsWith("mac") || name == "darwin" -> "macos"
            name.startsWith("windows") -> "windows"
            name.startsWith("linux") -> "linux"
            else -> "jvm"
        }
    return buildJsonObject {
        if (!appVersion.isNullOrEmpty()) put("\$app_version", appVersion)
        put("\$platform", os)
        put("\$os", os)
        put("\$os_version", System.getProperty("os.version", ""))
        platformProperties.forEach { (name, value) -> put(name, value) }
        put("\$locale", Locale.getDefault().toLanguageTag())
    }
}

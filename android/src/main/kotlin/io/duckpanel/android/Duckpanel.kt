package io.duckpanel.android

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.system.Os
import android.util.DisplayMetrics
import android.view.Display
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import io.duckpanel.AttachmentSource
import io.duckpanel.DuckpanelClient
import io.duckpanel.DuckpanelInternal
import io.duckpanel.DuckpanelOptions
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import kotlin.math.roundToInt

object Duckpanel {
    const val DEFAULT_ENDPOINT = io.duckpanel.Duckpanel.DEFAULT_ENDPOINT

    @JvmStatic
    @JvmOverloads
    fun noFrustration(
        view: View,
        on: Boolean = true,
    ) {
        view.setTag(R.id.duckpanel_no_frustration, on)
    }

    @JvmStatic
    @JvmOverloads
    fun noCapture(
        view: View,
        on: Boolean = true,
    ) {
        view.setTag(R.id.duckpanel_no_capture, on)
    }

    @JvmStatic
    @JvmOverloads
    fun mask(
        view: View,
        on: Boolean = true,
    ) {
        view.setTag(R.id.duckpanel_mask, on)
    }

    @JvmStatic
    @JvmOverloads
    fun unmask(
        view: View,
        on: Boolean = true,
    ) {
        view.setTag(R.id.duckpanel_unmask, on)
    }

    @JvmStatic
    fun init(
        context: Context,
        projectKey: String,
        options: DuckpanelOptions = DuckpanelOptions(),
    ): DuckpanelClient = init(context, projectKey, options, sessionClock = System::currentTimeMillis)

    private var active: io.duckpanel.Duckpanel? = null

    @OptIn(DuckpanelInternal::class)
    @Synchronized
    internal fun init(
        context: Context,
        projectKey: String,
        options: DuckpanelOptions,
        clock: () -> Long = android.os.SystemClock::uptimeMillis,
        processStart: Long = Process.getStartUptimeMillis(),
        foregroundAtLaunch: () -> Boolean = {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        },
        runLogcat: (List<String>) -> java.lang.Process = { ProcessBuilder(it).start() },
        isDebugger: () -> Boolean = Debug::isDebuggerConnected,
        nativeFactory: ((String) -> Unit) -> NativeCrashes = { NativeCrashes(it) },
        sessionClock: () -> Long,
    ): DuckpanelClient {
        active?.let { return it.init(projectKey, options) }
        // Stable project directory: lowercase SHA-256 hex of the UTF-8 key.
        val hash = MessageDigest.getInstance("SHA-256").digest(projectKey.encodeToByteArray()).joinToString("") { "%02x".format(it) }
        val directory =
            context.filesDir
                .resolve("duckpanel")
                .resolve(hash)
        val debug = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val info = packageInfo(context)
        val appVersion = options.appVersion ?: info?.versionName
        val release =
            when {
                !options.release.isNullOrBlank() -> options.release
                appVersion.isNullOrBlank() || info == null -> null
                else -> "$appVersion (${info.buildNumber()})"
            }
        val resolved = options.copy(storageDirectory = directory, appVersion = appVersion, release = release)
        val sdk = io.duckpanel.Duckpanel(sessionClock)
        val native = if (options.captureErrors) nativeFactory(resolved.logger) else null
        val platform = AndroidPlatform(context.applicationContext, directory.resolve("native"), native, resolved.logger)
        val client = sdk.init(projectKey, resolved, deviceProperties(context), if (debug) "development" else "production", platform)
        if (sdk.currentClient {} == null) return client
        if (runCatching(isDebugger).getOrDefault(false)) client.markDebugged()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        val handler =
            if (options.captureErrors) {
                Thread
                    .UncaughtExceptionHandler { thread, error ->
                        try {
                            if (error !is CancellationException) client.captureCrash(error)
                        } finally {
                            previous?.uncaughtException(thread, error)
                        }
                    }.also { Thread.setDefaultUncaughtExceptionHandler(it) }
            } else {
                null
            }
        active = sdk
        client.onReset { platform.reset() }
        (context.applicationContext as? Application)?.let { app ->
            if (resolved.frustration) {
                val taps = Taps(app, client)
                if (context is Activity) onMain { taps.onActivityResumed(context) }
                client.onClosed { onMain { taps.close() } }
            }
            val screenshots = if (options.attachScreenshot && Build.VERSION.SDK_INT >= 26) Screenshots(app) else null
            if (screenshots != null) {
                if (context is Activity && context is LifecycleOwner) {
                    Handler(Looper.getMainLooper()).post {
                        val state = runCatching { context.lifecycle.currentState }.getOrNull()
                        if (state == Lifecycle.State.RESUMED) screenshots.onActivityResumed(context)
                    }
                }
            }
            if (screenshots != null || options.attachLogs) {
                client.attachmentSource(
                    object : AttachmentSource {
                        override fun screenshot(mask: Boolean) = screenshots?.screenshot(mask)

                        override fun log() = if (options.attachLogs) readLog(runLogcat) else null
                    },
                )
                client.onClosed {
                    client.attachmentSource(null)
                    screenshots?.close()
                }
            }
            val coldCandidate =
                options.performance.appStart &&
                    context !is Activity &&
                    runCatching {
                        !ProcessLifecycleOwner
                            .get()
                            .lifecycle.currentState
                            .isAtLeast(Lifecycle.State.STARTED) &&
                            foregroundAtLaunch()
                    }.getOrDefault(false)
            val measuring = Measuring(app, client, options.performance, clock, processStart, coldCandidate, isDebugger)
            measuring.start(platform::consent)
            client.onClosed { onMain { measuring.stop() } }
        } ?: client.onConsent(platform::consent)
        client.onClosed {
            synchronized(this) {
                runCatching<Unit> { native?.uninstall() }.getOrElse { Unit }
                active = null
                if (handler != null && Thread.getDefaultUncaughtExceptionHandler() === handler) {
                    Thread.setDefaultUncaughtExceptionHandler(previous)
                }
            }
        }
        onMain {
            val lifecycle = ProcessLifecycleOwner.get().lifecycle
            val observer =
                LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_START -> client.foreground()
                        Lifecycle.Event.ON_STOP -> client.background()
                        else -> Unit
                    }
                }
            lifecycle.addObserver(observer)
            client.onClosed { onMain { lifecycle.removeObserver(observer) } }
        }
        return client
    }

    private fun onMain(action: () -> Unit) {
        val main = Looper.getMainLooper()
        if (Looper.myLooper() == main) action() else Handler(main).post(action)
    }

    @Suppress("DEPRECATION")
    private fun PackageInfo.buildNumber(): Long = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun packageInfo(context: Context): PackageInfo? =
        try {
            context.packageManager.getPackageInfo(context.packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }

    @Suppress("DEPRECATION")
    private fun deviceProperties(context: Context): Map<String, String> {
        val metrics = DisplayMetrics()
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        if (display == null) metrics.setTo(context.resources.displayMetrics) else display.getMetrics(metrics)
        val width = (metrics.widthPixels / metrics.density).roundToInt()
        val height = (metrics.heightPixels / metrics.density).roundToInt()
        return mapOf(
            "\$platform" to "android",
            "\$os" to "android",
            "\$os_version" to Build.VERSION.RELEASE,
            "\$device_model" to Build.MODEL,
            "\$screen" to "${width}x$height",
        )
    }
}

@OptIn(DuckpanelInternal::class)
private class AndroidPlatform(
    private val context: Context,
    private val directory: File,
    private val native: NativeCrashes?,
    private val warn: (String) -> Unit,
) : io.duckpanel.Platform {
    override val pid = Process.myPid()

    private val current = directory.resolve("$pid.crash")
    private var lastContext: ByteArray? = null
    private var optedOut = true

    private fun clean(keep: Set<File> = emptySet()) {
        directory.listFiles()?.forEach {
            if (it.extension == "crash" && it !in keep) it.delete()
        }
    }

    override fun nativeCrash(previousPid: Int): io.duckpanel.NativeCrash? {
        val previous = directory.resolve("$previousPid.crash")
        clean(setOf(current, previous))
        val info = context.applicationInfo
        val sourceDir = info.sourceDir.orEmpty()
        val nativeLibraryDir = info.nativeLibraryDir.orEmpty()
        val record =
            NativeRecord(sourceDir, nativeLibraryDir, inode = { runCatching { Os.stat(it).st_ino }.getOrNull() })
                .read(previous, previousPid) ?: return null
        val crash = record.crash
        // Android's own record (API 31+) has the deeper stack; it is used only when it is the same death as ours.
        return runCatching {
            val (_, trace) = ExitRecords(context).nativeTrace(previousPid) ?: return crash
            val system = Tombstone.read(trace, sourceDir, nativeLibraryDir) ?: return crash
            if (system.pid != previousPid || system.tid != record.tid || system.signal != record.signal) return crash
            io.duckpanel.NativeCrash(crash.type, system.message(crash.message), crash.time, system.frames, system.modules, crash.context)
        }.getOrDefault(crash)
    }

    // Our handler left no record (it did not run, or the library is excluded): Android's record alone, in the new run's context.
    override fun systemCrash(
        previousPid: Int,
        previousStart: Long,
    ): io.duckpanel.NativeCrash? =
        runCatching {
            val (time, trace) = ExitRecords(context).nativeTrace(previousPid, previousStart) ?: return null
            val info = context.applicationInfo
            val system = Tombstone.read(trace, info.sourceDir.orEmpty(), info.nativeLibraryDir.orEmpty()) ?: return null
            if (system.pid != previousPid) return null
            val (type, message) = signalError(system.signal, system.code) ?: return null
            io.duckpanel.NativeCrash(type, system.message(message), time, system.frames, system.modules, JsonObject(emptyMap()))
        }.getOrNull()

    private fun install() {
        val handler = native ?: return
        if (optedOut) return
        runCatching {
            directory.mkdirs()
            if (handler.install(current.path)) lastContext?.let(handler::setContext)
        }.getOrElse { warn("duckpanel: native crash capture unavailable") }
    }

    private fun clear() {
        lastContext = null
        runCatching<Unit> { native?.uninstall() }.getOrElse { Unit }
        clean()
    }

    fun consent(choice: Boolean) {
        optedOut = choice
        runCatching { if (choice) clear() else install() }.getOrElse { Unit }
    }

    fun reset() {
        runCatching {
            if (optedOut) return@runCatching clean()
            clear()
            install()
        }.getOrElse { Unit }
    }

    override fun exitRecord(
        previousPid: Int,
        previousStart: Long,
    ) = ExitRecords(context).read(previousPid, previousStart)

    override fun finished(previousPid: Int) {
        directory.resolve("$previousPid.crash").delete()
    }

    override fun crashContext(json: String) {
        val bytes = json.encodeToByteArray()
        lastContext = bytes
        native?.setContext(bytes)
    }
}

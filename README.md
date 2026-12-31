# Duckpanel for Kotlin and Java on the JVM and Android

The official Kotlin and Java SDK for [duckpanel](https://duckpanel.io), simple and affordable product analytics.

## Quick start

Enable Maven Central in your Gradle repositories and choose one dependency in your module's `build.gradle.kts`.

```kotlin
repositories { mavenCentral() }

dependencies {
    // Android
    implementation("io.duckpanel:duckpanel-android:0.2.0")

    // Standalone JVM applications use this instead
    // implementation("io.duckpanel:duckpanel-core:0.2.0")
}
```

For [Android setup](android/README.md#initialize-once), call
`io.duckpanel.android.Duckpanel.init(this, projectKey)` in `Application.onCreate()`.
On the JVM, initialize with just your project key and keep the client for the life of the application.

```kotlin
import io.duckpanel.Duckpanel

val client = Duckpanel().init(projectKey)
client.track("document_opened")
```

Both modules use `Duckpanel.DEFAULT_ENDPOINT` (`https://ingest.duckpanel.io`) by default.

## Modules

Meets Duckpanel contract 1.3. See the [conformance report](docs/conformance/contract-1.3.txt).

- [Android](android/README.md) supports API 24 and later, app-private storage, background flushing and optional uncaught exception capture.
- The `io.duckpanel.android` Gradle plugin [registers the release](android/README.md#releases) and uploads unstripped [native symbols](android/README.md#readable-native-crashes) and [R8 mapping files](android/README.md#obfuscated-builds-r8) after release builds. Upload failures never fail the build.
- The JVM 17 core supports manual error capture. JVM applications manage lifecycle callbacks. The instructions below cover the standalone core.

By default, Android reports uncaught exceptions, native crashes, hang errors, ANRs and abnormal exits. To turn off automatic reporting, pass `DuckpanelOptions(captureErrors = false)`. This option has no effect on the plain JVM core, which supports only manual capture.

## Track events with properties

For the JVM examples below, add `implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")`
to your dependencies to build JSON objects.

```kotlin
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

client.track("document_opened", buildJsonObject { put("format", "csv") })
```

The `track` future completes after the local save attempt. The client batches and retries delivery. Use `client.flush()` to start sending pending events. At shutdown, wait for `client.close().join()` off the UI thread.

### Session and build details

The first event queued in each session carries `$session_start: true`. A new session starts after 30 idle minutes or a call to `reset()`. Summaries and reports about earlier runs never get this flag.

Pass `DuckpanelOptions(release = "2.1", updateId = "patch-3", environment = "staging")` to label every event, including errors, performance events and summaries. Nonempty labels set `$release` and `$update_id`. Error reports include `$environment` even in production. Other events include it only outside production. Event properties can override these fields. Android defaults to `<versionName> (<versionCode>)` when the app version is available. Reports about earlier runs use the build details and accounts saved with those runs.

The SDK reserves `$session_start`, `$groups`, `$referrer_host`, `$utm_source`, `$utm_medium`, `$utm_campaign`, `$utm_term` and `$utm_content`. It drops these properties with a warning in `track` and `register` and silently skips them in saved super properties. Calling `track` with the event name `$group_set` or `$frustration` also warns and sends nothing.

## Self-hosting

Pass an absolute HTTP or HTTPS base URL as `endpoint`. The SDK never reads
environment variables implicitly. To use one on the JVM, pass it explicitly.

```kotlin
import io.duckpanel.Duckpanel
import io.duckpanel.DuckpanelOptions

val client = Duckpanel().init(
    projectKey,
    DuckpanelOptions(endpoint = System.getenv("DUCKPANEL_ENDPOINT")),
)
```

A missing, null or blank endpoint selects hosted ingest. The SDK removes trailing
slashes and keeps path prefixes, so `https://x.example/duckpanel/` sends batches
to `https://x.example/duckpanel/v1/batch`.

An invalid explicit endpoint, including a URL with a query or fragment, produces this warning.

```text
duckpanel: invalid endpoint; expected an http(s) base URL without query or fragment
```

The client stays uninitialised, ignores calls and sends nothing. It never falls
back to hosted ingest. Call `init` again with a valid endpoint and use the returned client.

## Identity and opt-out

Call `client.identify(userId)` at sign-in and `client.reset()` at sign-out.
Use `client.optOut()` to stop collection and clear pending events. Read the saved choice with `client.hasOptedOut().thenAccept { optedOut -> println(optedOut) }`. Call `client.optIn()` to resume.

## Accounts

Call `client.group(type, id)` to remember one account per type across launches. Pass an optional JSON object to update the account as well.

```kotlin
client.group("workspace", "w42", buildJsonObject { put("plan", "team") })
client.track("document_shared")
client.group("workspace", null) // Forget this workspace.
```

The example queues a `$group_set` event with `$group_type`, `$group_id` and `$set`. Ordinary events and `$error` include a `$groups` map of remembered types to IDs while any are set. Performance events, summaries and rage taps omit it.

Use up to five types matching `[a-z0-9_]{1,40}` and nonempty IDs of at most 255 characters. Invalid calls warn without changing accounts or sending an event. `reset()` clears all accounts. Opting out keeps them and ignores new `group` calls until you opt back in.

## Event lifetime

To set a three-month default, pass `DuckpanelOptions(ttl = buildJsonObject { put("months", 3) })` as the second argument to `init`. Use whole months, weeks or days totaling 1–3650 days. Months follow the UTC calendar. The shorter of the default and event lifetimes wins.

```kotlin
client.track("preview_opened", ttl = buildJsonObject { put("days", 7) })
```

## Custom timings

Use the same name to start and stop a timer. Pass optional properties when you stop it.

```kotlin
client.time("import")
importDocument()
val props = buildJsonObject { put("format", "csv") }
client.timeEnd("import", props)
```

The SDK measures elapsed time in whole milliseconds on a monotonic clock. It drops timings over 24 hours with a warning. Up to 100 timers can run at once. Starting a duplicate restarts it with a warning. Starting a 101st timer or stopping an unknown timer warns and does nothing.

## Screens

Call `client.screen(name)` when the screen changes. While a screen is set, error reports and ordinary events (`track`, `$identify`, `$set`, `$set_once`, `$add` and `$group_set`) include its name as `$screen_name`. Event properties can override it. Performance events keep their own screen fields. The SDK sends names as given, so keep IDs out of them. It shortens names longer than 200 characters and ignores empty names.

Android reports [rage taps](android/README.md#rage-taps) by default. Use `Duckpanel.noFrustration(view)` from the Android entry point to exclude a view or `DuckpanelOptions(frustration = false)` to disable reporting.

## Performance options

In `DuckpanelOptions`, set `performance` to a `PerformanceOptions` instance. Its switches (`appStart`, `screenLoad`, `webVitals`, `hangs`, `frames`, `network`) default to `true`. The `performanceSampleRate` option ranges from 0 to 1 and defaults to 1. See [Android performance](android/README.md#performance) for automatic measurements and OkHttp setup. Neither option affects custom timings.

## Manual error capture

Pass the caught exception and optional context. Manual capture works independently of the automatic capture setting and waits for a local save attempt.

```kotlin
try {
    importDocument()
} catch (error: java.io.IOException) {
    client.captureError(error, buildJsonObject { put("operation", "import") })
}
```

The error's message is sent as it is. To remove anything private from it, edit `$error_message` in `beforeSend`.

## Screenshots and logs

Device logs can send text your app writes off the device, so `attachLogs` has its own switch, off by default. Use `beforeAttachment` to edit or reject the lines. Android screenshots (`attachScreenshot`) are also off by default. Each attachment requires both the corresponding app switch and the project owner's server switch before its contents can leave the device. The plain JVM core attaches nothing.

In `Application.onCreate()`, pass options to the Android SDK. This example removes lines containing “token” and rejects both kinds of attachment on the Payment screen.

```kotlin
import io.duckpanel.DuckpanelOptions
import io.duckpanel.android.Duckpanel

// Inside onCreate()
val options = DuckpanelOptions(
    attachScreenshot = true,
    attachLogs = true,
    noScreenshotOn = listOf("Login", "Checkout*"),
    beforeAttachment = { info ->
        info.lines?.removeAll { it.contains("token", ignoreCase = true) }
        info.screenName != "Payment"
    },
)
Duckpanel.init(this, projectKey, options)
```

By default, only unhandled or fatal exceptions qualify. Set `attachOn = AttachOn.ALL` (`io.duckpanel.AttachOn`) to include handled exceptions. Automatic crash attachments require error capture, which is on by default on Android. Screenshots and logs stay off by default. On a crash, Android saves the report first, then stores attachments beside it, and the crashed process sends nothing more. At the next start, the SDK can send them if the report is still queued, the switches remain on and the attachments are at most 24 hours old. It uploads only the attachments the server requests by ID and token.

`beforeAttachment` runs separately for each kind on the reporting thread, before taking a screenshot or after reading log lines. Returning `false` or throwing drops only that attachment. The SDK reads up to 500 recent logcat lines from your app's process, limits each line to 2,048 UTF-8 bytes and the total to 256 KiB, then compresses the edited text with gzip.

### Screenshot privacy

On Android API 26 and later, the SDK attempts at most one screenshot every two seconds. It copies only the resumed Activity's window, excluding dialogs, popups and the keyboard. It never copies a `FLAG_SECURE` window. Pending draws, a timeout or a masking failure can leave the report without a screenshot.

`noScreenshotOn` matches the entire screen name, case-sensitively. Only `*` is special and matches zero or more characters. For example, `Checkout*` excludes both `Checkout` and `CheckoutDetails`. A nonempty list also blocks screenshots when the screen name is unknown.

With `mask = true` (the default), the SDK covers visible `TextView` (including `EditText` and `Button`), `ImageView`, `WebView`, `SurfaceView` and `TextureView` bounds in black. It covers the **whole Compose area**, including all composables. While `attachScreenshot` is on, the SDK walks the view tree on each draw to record bounds. This adds a small per-frame cost and lets the SDK mask both the last drawn and current positions after movement.

Use these calls from Kotlin or Java with `io.duckpanel.android.Duckpanel`. Pass `false` as the second argument to clear a mark.

```java
Duckpanel.mask(customChart);      // Cover this view when masking is enabled.
Duckpanel.unmask(publicLabel);   // Skip masking this view and its subtree.
Duckpanel.noCapture(pinPad);     // Skip the entire screenshot while this view is shown.
```

In XML, put a tag inside the view. Use `@id/duckpanel_unmask` or `@id/duckpanel_no_capture` for the other two marks.

```xml
<tag android:id="@id/duckpanel_mask" android:value="true" />
```

# Duckpanel for Kotlin and Java on the JVM and Android

## Quick start

Enable Maven Central in your Gradle repositories and choose one dependency in your module's `build.gradle.kts`.

```kotlin
repositories { mavenCentral() }

dependencies {
    // Android
    implementation("io.duckpanel:duckpanel-android:0.1.0")

    // Standalone JVM applications use this instead
    // implementation("io.duckpanel:duckpanel-core:0.1.0")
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
- The JVM 17 core supports manual error capture. JVM applications manage lifecycle callbacks. The instructions below cover the standalone core.

## Track events with properties

For the JVM examples below, add `implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")`
to your dependencies to build JSON objects.

```kotlin
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

client.track("document_opened", buildJsonObject { put("format", "csv") })
```

The `track` future completes after the local save attempt. The client batches and retries delivery. Use `client.flush()` to start sending pending events. At shutdown, wait for `client.close().join()` off the UI thread.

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

Call `client.screen(name)` when the screen changes. Error reports include the current name as `$screen_name`. The SDK sends names as given, so keep IDs out of them. It shortens names longer than 200 characters and ignores empty names.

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

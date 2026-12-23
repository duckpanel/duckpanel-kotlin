# Duckpanel for Android

Requires Android 7.0 (API 24) or later because the core's public API returns
`java.util.concurrent.CompletableFuture`, available from API 24.

## Install from Maven Central

Enable Google and Maven Central in `settings.gradle.kts`.

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
```

In the app module's `build.gradle.kts`, target JVM 17 and add

```kotlin
dependencies {
    implementation("io.duckpanel:duckpanel-android:0.1.0")
}
```

Duckpanel needs no extra R8 or ProGuard keep rules. It uses direct calls
and reads stack traces without looking up classes by name.

## Initialize once

Declare the Internet permission and register your application class in
`AndroidManifest.xml`. Merge these entries into the existing manifest.

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <uses-permission android:name="android.permission.INTERNET" />
    <application android:name=".App" />
</manifest>
```

Define your project key in the `duckpanel_project_key` string resource.
Hosted ingest uses `Duckpanel.DEFAULT_ENDPOINT` (`https://ingest.duckpanel.io`).
In your app's package, use the Android entry point in `Application.onCreate`.

```kotlin
import android.app.Application
import io.duckpanel.DuckpanelClient
import io.duckpanel.android.Duckpanel

class App : Application() {
    lateinit var analytics: DuckpanelClient
        private set

    override fun onCreate() {
        super.onCreate()
        analytics = Duckpanel.init(
            context = this,
            projectKey = getString(R.string.duckpanel_project_key),
        )
    }
}
```

Reuse the client for calls such as `analytics.track("document_opened")`.
While it is active, a second `init` returns the same client and ignores
the new key and options. Starting with `captureErrors = false` and then
calling `init` with `true` leaves the crash handler uninstalled.

## Self-hosting

Define the optional `duckpanel_endpoint` string resource and pass
`options = DuckpanelOptions(endpoint = getString(R.string.duckpanel_endpoint))`
to the first `init` call. Import `io.duckpanel.DuckpanelOptions`.
See [endpoint rules](../README.md#self-hosting).

## Events and delivery

- Events include a distinct ID, timestamp, session ID, locale, Android
  platform and OS, OS release, device model and screen size in dp (width
  x height, e.g. `360x800`). `appVersion` overrides the package's
  `versionName`. Without either, the SDK omits `$app_version`.
- Android stores state per project under `filesDir/duckpanel`, overriding
  `storageDirectory`. Each accepted `track` waits for a disk write to an
  append-only journal so events can survive process death. The SDK worker
  writes the file. A main-thread caller still blocks until the save attempt
  finishes, even if StrictMode reports no main-thread disk write. Keep
  StrictMode enabled and call `track` off the UI thread for sensitive paths.
- Defaults are `flushAt = 50`, `flushInterval = 10000` milliseconds and
  `maxQueuedEvents = 10000`. Use `ttl` for an optional event lifetime.
  On process lifecycle `ON_STOP`, the SDK waits for a local save and starts
  an asynchronous flush. Network delivery runs off the main thread.

## Performance

In `DuckpanelOptions`, use `performance = PerformanceOptions(...)` to
control the measurements below. All switches default to `true`.
`performanceSampleRate` (0 to 1, default 1) selects a fraction of installs
for screen loads, frames and network summaries. App starts and hangs
are always measured when enabled. `webVitals` has no effect on Android.

| Switch | Event | What Android measures |
| --- | --- | --- |
| `appStart` | `$app_start` | Cold starts run from foreground process start to the first Activity's first frame. Warm starts run from return from the background to the first frame. Rotation doesn't count. Starts over 60 seconds are dropped. |
| `screenLoad` | `$screen_load` | Time from each automatic or manual `screen()` to the next drawn frame in the foreground. A new call replaces a pending measurement. Loads over 60 seconds are dropped. The limit is 60 in any 60 seconds. |
| `frames` | `$frame_stats` | Frame times from each Activity window's `FrameMetrics`, summarized once a minute per screen. After 10 screens, additional screens share `other`. Frames whose metrics Android drops are excluded. The listener runs only on sampled installs. |
| `network` | `$network_stats` | OkHttp call times until response headers arrive or the call throws, summarized once a minute by endpoint and method. After 50 pairs, additional pairs share `other`. |
| `hangs` | `$hang` | A foreground watchdog records the delay when the main thread responds again, at most once every 10 seconds. Set `hangs = false` to disable the watchdog. |

`DuckpanelOptions.hangThresholdMs` defaults to 500 ms, with a minimum of
250 ms. The duration is a lower bound accurate to about 100 ms. Only
the number is reported. Hang stacks, ANRs and exit records will come later.

### Screens

On Activity creation or resume, Duckpanel uses the Activity class's simple
name when it changes. Rotation and returning to the same Activity add no
breadcrumb. A manual `analytics.screen()` name lasts until the Activity changes.

For Jetpack Navigation or Compose Navigation, register a listener yourself.
A Compose app with one Activity should add this, or every screen is the
Activity's name.

```kotlin
import io.duckpanel.routeName

navController.addOnDestinationChangedListener { _, d, _ ->
    d.route?.let { analytics.screen(routeName(it)) }
}
```

For Fragments, call `analytics.screen(routeName(route))` in `onResume()`
with the Fragment's route. Duckpanel doesn't hook Fragments automatically.

### OkHttp

Import `io.duckpanel.android.DuckpanelInterceptor` and add this line to
each OkHttp client builder you want to measure.
Use `addInterceptor` to register an application interceptor so a redirected
or retried call counts once. Avoid `addNetworkInterceptor`, which runs for
each network exchange.

```kotlin
.addInterceptor(DuckpanelInterceptor(analytics))
```

This covers OkHttp 4 and 5 and anything using that client, including
Retrofit, Coil, Apollo and Ktor's OkHttp engine. It misses other OkHttp
clients, `HttpURLConnection` (including Volley's default stack), Cronet,
Ktor CIO, WebView traffic and native code.

Bodies and headers are never read. The SDK's own calls are never counted.
The interceptor passes requests and responses through unchanged and
rethrows the same exception. Calls with no response or a status of 500
or higher count toward `$failed`.

Only HTTP and HTTPS URLs with a host are named. The default name uses
the lowercase host, any nonstandard port and the path, replacing ID-like
segments with `*`. It excludes user info, query, fragment and headers.

Use `networkName` to group calls or skip them. For example, to skip
health checks and group order requests, pass these options to `init`.

```kotlin
DuckpanelOptions(
    networkName = { _, method, name ->
        when {
            name.endsWith("/health") -> null
            method == "GET" && name.endsWith("/orders/*") -> "order details"
            else -> name
        }
    },
)
```

The callback receives the URL, method and default name. Return a nonempty
name to rename the endpoint or `null` to skip the call. An empty string or
exception triggers one warning and falls back to the default name.

Members marked `@DuckpanelInternal` are not part of the supported API.

## Errors and consent

Automatic capture defaults to off. With `options = DuckpanelOptions(captureErrors = true)`, the default
uncaught exception handler waits for a fatal report to be saved locally,
then calls the previous handler even if saving fails. The app still crashes
normally. On the next launch, initialization retries pending delivery.
Use `analytics.captureError(error)` for handled exceptions even when
automatic capture is off.

Reports include exception type, message, stack frames, recent event trail,
handled and fatal flags, and environment. Debuggable apps default to
`development`, others to `production`. Set `environment` to override this
or `release` to label a build. Use `beforeSend` to redact a report or
return `null` to discard it.

Set `optOutByDefault = true` to wait for consent when no choice is saved.
`analytics.optOut()` persists the choice, clears queued work and stops
event and error collection, including manual reports. Check the saved
choice with `hasOptedOut()` and resume with `optIn()`.

## Development

The included build supplies the Android library and core from source.
Use JDK 21 and Android SDK platform 37. With this checkout beside your app
as `duckpanel-kotlin`, add the following to the app's `settings.gradle.kts`.
Enable Google and Maven Central in the app's dependency repositories.

```kotlin
includeBuild("../duckpanel-kotlin") {
    dependencySubstitution {
        substitute(module("io.duckpanel:duckpanel-android")).using(project(":android"))
    }
}
```

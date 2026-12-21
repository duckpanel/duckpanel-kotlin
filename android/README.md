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

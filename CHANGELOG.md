# Changelog

## Unreleased

- Android can now attach masked screenshots and app process logs to exception reports. Both are off by default. Crash attachments are saved for the next launch and uploaded only when the server requests them.
- Android's crash handler no longer reports an uncaught CancellationException; it still passes it to the previous handler.
- Android now names screens automatically from Activities and measures `$app_start`, `$screen_load`, `$frame_stats` and `$hang` (duration only). Set `hangThresholdMs` to adjust the threshold.
- Add `DuckpanelInterceptor` to OkHttp clients for `$network_stats`. Use `networkName` to rename endpoints or exclude calls.
- Measure custom timings with `time` and `timeEnd`.
- Set the current screen with `screen`. Error reports now include `$mechanism` and, when available, `$screen_name`.
- `track` now refuses `$timing`, `$app_start`, `$screen_load`, `$web_vitals`, `$hang`, `$frame_stats` and `$network_stats` alongside `$error`.
- Members marked `@DuckpanelInternal` are not part of the supported API.
- Added `performance`, `performanceSampleRate`, `hangThresholdMs`, `networkName`, `attachScreenshot`, `attachLogs`, `attachOn`, `noScreenshotOn`, `mask` and `beforeAttachment` before `logger` in `DuckpanelOptions`. Recompile Kotlin code built against 0.1.0 because the generated constructor and `copy` signatures changed.

## 0.1.0 (2026-12-21)

- The JVM core supports persistent event batching, retries, identity and user properties, device opt-out, event lifetimes and manual error capture.
- Under contract 1.2, an omitted or blank endpoint uses the hosted default exposed by `Duckpanel.DEFAULT_ENDPOINT`. An invalid explicit endpoint produces a warning and leaves the client uninitialised.
- `io.duckpanel:duckpanel-android` supports Android API 24 and later. It collects device and app properties automatically, saves and flushes events in the background, and can report fatal exceptions on the next launch.
- `DuckpanelOptions.storageDirectory` accepts a `java.io.File`. JVM callers can use `path.toFile()`. Android supplies an app-private directory automatically.
- For API 24 compatibility, the core uses `java.io.File`, `HttpURLConnection` and `GregorianCalendar` without requiring `java.nio.file`, `java.net.http` or `java.time`.
- Fixed event loss on restart when a torn journal entry was followed by a failed snapshot and a new event.
- The build uses Gradle 9.6.0, Android Gradle Plugin 9.5.3 and Kotlin 2.5.0. Local checks include Robolectric tests, Android lint and Animal Sniffer checks against API 24 signatures.

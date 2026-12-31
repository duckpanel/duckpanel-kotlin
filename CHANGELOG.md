# Changelog

## 0.2.0 (2026-12-31)

This release moves the JVM and Android SDK to contract 1.3. You can time your own operations, name the current screen, attach accounts to events with groups, and have every event carry its release and environment. Android gains native crash, ANR and hang reports, optional screenshots and logs, and a new Gradle plugin (`io.duckpanel.android`) that uploads native symbols and registers releases. Android events without a `release` option now carry `<versionName> (<versionCode>)`. One source change: `DuckpanelOptions` has new parameters, so code passing every argument by position needs updating. The details follow.

- The Android Gradle plugin now sends commit details when registering releases. Set `DUCKPANEL_UPLOAD_COMMITS=false` to skip the list.
- Android events without a `release` option now carry `$release` "<versionName> (<versionCode>)", $error included.
- Debuggable Android builds now send `$environment` "development" on every event (was only on errors).
- DuckpanelOptions gains `updateId` and `frustration` just before `logger`. Kotlin callers using named arguments or a trailing logger lambda need no change; code passing every argument by position, and Java code calling the full constructor, must add the two arguments before `logger`. Recompile code built against the previous version.
- Set `release`, `updateId` and a non-production `environment` to include `$release`, `$update_id` and `$environment` on every event. Reports about earlier runs use that run's build details and accounts.
- `group(type, id)` remembers up to five accounts across launches and adds `$groups` to ordinary events and errors. Pass properties to update an account, or a null ID to forget it.
- The first event in each session carries `$session_start: true`. Ordinary events now include `$screen_name` when a screen is set.
- Android reports rage taps as `$frustration` by default. Use `Duckpanel.noFrustration(view)` to exclude a view and its descendants or set `frustration = false` to disable reporting.
- `track` now refuses `$group_set` and `$frustration`. Both `track` and `register` warn and drop reserved properties (`$session_start`, `$groups`, `$referrer_host`, `$utm_source`, `$utm_medium`, `$utm_campaign`, `$utm_term` and `$utm_content`).

- **Notable: On Android, error capture is now on by default**: uncaught exceptions, native crashes, hang errors, ANRs and exit reports are sent without setting an option. To keep the old behaviour, pass `DuckpanelOptions(captureErrors = false)`. Screenshots and logs stay off by default.
- **Notable: the Android library now contains a small native library**. Stripped sizes are 17,632 bytes for arm64-v8a, 11,496 for armeabi-v7a, 13,756 for x86 and 15,168 for x86_64. Use `packaging { jniLibs { excludes += "**/libduckpanel.so" } }` inside `android` to omit it. Without it, native crash stacks are available only on Android 12 and later.
- Android API 24 and later can record native crashes with a signal handler and report them on the next launch. Reports include native frames (full frame-pointer stack on arm64; return addresses signed by arm64 pointer authentication are stripped on the device), modules, ELF build IDs and the newest breadcrumbs that fit in about 12 KiB of context. Native crashes were checked on arm64 emulators with API 30 and API 37 only; API 24–29, API 31–36 and real devices are untested.
- On Android 12 and later, native crash reports now use Android's own record for deeper stacks and system function names. `SIGABRT` reports include the abort message when available. If Duckpanel's handler recorded nothing, a usable Android stack turns a frameless `CRASH_NATIVE` exit report into a `signal` report with frames.
- Existing native crash issues keep their grouping when Duckpanel's handler already reached the first five in-app frames. Both records give the same frames and offsets. Issues re-group once after updating in three cases:
  - For `SIGABRT` with no in-app frame, the abort message replaces “Abort” in grouping.
  - Crashes previously reported as `exit` with type `CRASH_NATIVE` now use `signal` when Android supplies a stack.
  - The handler stopped before reaching five in-app frames and Android's record adds more.
- On 32-bit arm, return addresses into Thumb code in Duckpanel's own native crash record no longer carry the Thumb bit, so the server names the calling line instead of the next instruction. 32-bit arm was not run on a device or emulator.
- Native crash issues from Android 11 and older whose in-app frames included the app's compiled Java code (`base.odex`, `base.vdex`) re-group once after updating, because only the app's native libraries are in-app now.
- Reports sent on the next launch about a crash, hang or exit now carry the crashed run's app version, release, environment and session, also after an app update, and take no value or breadcrumb from the new run. Exit reports send an empty trail and fatal hangs send the hang's own trail. Values the crashed run did not save, for example after updating from an older version, are left out.
- With error capture on, a freeze reaching `hangErrorMs` (default 2,000 ms) can report a `Hang` error with the main thread's stack on recovery or a fatal `Hang` on the next launch if the process dies. Set `performance.hangs = false` to disable both hang errors and `$hang`. Hang errors are untested on device.
- Stack frames from Android and Kotlin platform and library packages (`android.`, `androidx.`, `com.android.`, `dalvik.`, `libcore.`, `kotlinx.`) and from the SDK itself are no longer marked in-app, so issues and hangs point to the app's own code. Issues group by their first five in-app frames. After updating, issues that had a platform frame among those five and hangs blamed on a system function such as `MessageQueue.nativePollOnce` will re-group once.
- With error capture on, Android 11 and later reports ANRs, low-memory kills of visible or more important processes, crashes missed by the handlers, excessive resource usage and initialization failures. Only runs that reached `Duckpanel.init` qualify for exit reports. A captured crash takes precedence over an exit record, which takes precedence over a saved hang. ANRs, OOM and exit records are untested on real devices; only `CRASH` and `CRASH_NATIVE` exit reports were checked, on an arm64 API 30 emulator.
- The `io.duckpanel.android` Gradle plugin now registers the release after release builds. It includes the commit, branch and repository address when available.
- The `io.duckpanel.android` Gradle plugin uploads unstripped native symbols after release builds and the R8 mapping file of minified builds. It supports the configuration cache. Upload failures never fail the build. Disable uploads with `duckpanel { uploadSymbols = false }` or `DUCKPANEL_UPLOAD_SYMBOLS=false`.
- Android can now attach masked screenshots and app process logs to exception reports. Both are off by default. Crash attachments are saved for the next launch and uploaded only when the server requests them.
- Android's crash handler no longer reports an uncaught CancellationException; it still passes it to the previous handler.
- Android now names screens automatically from Activities and measures `$app_start`, `$screen_load`, `$frame_stats` and `$hang`. Set `hangThresholdMs` to adjust the threshold.
- Add `DuckpanelInterceptor` to OkHttp clients for `$network_stats`. Use `networkName` to rename endpoints or exclude calls.
- Measure custom timings with `time` and `timeEnd`.
- Set the current screen with `screen`. Error reports now include `$mechanism` and, when available, `$screen_name`.
- `track` now refuses `$timing`, `$app_start`, `$screen_load`, `$web_vitals`, `$hang`, `$frame_stats` and `$network_stats` alongside `$error`.
- Members marked `@DuckpanelInternal` are not part of the supported API.
- Added `performance`, `performanceSampleRate`, `hangThresholdMs`, `hangErrorMs`, `networkName`, `attachScreenshot`, `attachLogs`, `attachOn`, `noScreenshotOn`, `mask` and `beforeAttachment` before `logger` in `DuckpanelOptions`. Recompile Kotlin code built against 0.1.0 because the generated constructor and `copy` signatures changed.

## 0.1.0 (2026-12-21)

- The JVM core supports persistent event batching, retries, identity and user properties, device opt-out, event lifetimes and manual error capture.
- Under contract 1.2, an omitted or blank endpoint uses the hosted default exposed by `Duckpanel.DEFAULT_ENDPOINT`. An invalid explicit endpoint produces a warning and leaves the client uninitialised.
- `io.duckpanel:duckpanel-android` supports Android API 24 and later. It collects device and app properties automatically, saves and flushes events in the background, and can report fatal exceptions on the next launch.
- `DuckpanelOptions.storageDirectory` accepts a `java.io.File`. JVM callers can use `path.toFile()`. Android supplies an app-private directory automatically.
- For API 24 compatibility, the core uses `java.io.File`, `HttpURLConnection` and `GregorianCalendar` without requiring `java.nio.file`, `java.net.http` or `java.time`.
- Fixed event loss on restart when a torn journal entry was followed by a failed snapshot and a new event.
- The build uses Gradle 9.6.0, Android Gradle Plugin 9.5.3 and Kotlin 2.5.0. Local checks include Robolectric tests, Android lint and Animal Sniffer checks against API 24 signatures.

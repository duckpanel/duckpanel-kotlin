# Duckpanel for Android

The official Android SDK for [duckpanel](https://duckpanel.io), simple and affordable product analytics.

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
    implementation("io.duckpanel:duckpanel-android:0.2.0")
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
- Every event, including `$error`, defaults to `$release` formatted as
  `<versionName> (<versionCode>)` using `longVersionCode` on API 28 and later.
  Without an app version there is no default. A nonblank `release` overrides it.
  Set `updateId` to a nonempty string to include `$update_id`. Debuggable
  builds default to `$environment` set to `development` on every event.
  By default, production builds omit `$environment` on ordinary and performance
  events but include it as `production` on `$error`. Set `environment` to override.
- The first queued event after 30 idle minutes or a reset starts a new
  session with `$session_start: true`, just like the first event at launch.
  Summaries and reports about previous runs never carry this flag.
- Use `analytics.group("workspace", "w42")` to include the account in
  `$groups` on ordinary events and errors across launches. See
  [Accounts](../README.md#accounts) for updates and removal. Reports about
  earlier runs use the accounts and build details saved with those runs.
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

## Rage taps

By default, Duckpanel reports three or more taps within 30 dp of the first
tap when each follows the previous tap within one second. After a second
without another tap, it sends one `$frustration` event with `$kind` set to
`rage_click`. It includes the tap count (`$count`), position (`$x` and `$y`
in thousandths), current `$screen_name` when available and `$target` (the
fully qualified view class name plus `#` and the resource entry name when
available, such as `android.widget.Button#save`). It excludes super properties
and `$groups`.

Duckpanel skips drags, multi-touch gestures, text editors and `TextView`
instances with selected text. Call `Duckpanel.noFrustration(view)` to
exclude a view and its descendants. Pass `false` as the second argument
to clear the mark. A tap on a Compose UI reports
`androidx.compose.ui.platform.AndroidComposeView` without an ID, and
`noFrustration` cannot mark a composable.

Duckpanel sends at most 10 reports per session and one per target every
five seconds. Opting out stops collection. To disable rage taps alone,
pass `DuckpanelOptions(frustration = false)` at initialization.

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
| `hangs` | `$hang` | A foreground watchdog records the delay when the main thread responds again, at most once every 10 seconds. Set `hangs = false` to disable both `$hang` and hang errors. |

`DuckpanelOptions.hangThresholdMs` defaults to 500 ms, with a minimum of
250 ms. The duration is a lower bound accurate to about 100 ms. With error
capture on, a freeze reaching `hangErrorMs` can also send a
[`Hang` error](#hang-errors) with the main thread's stack.

### Screens

On Activity creation or resume, Duckpanel uses the Activity class's simple
name when it changes. Rotation and returning to the same Activity add no
breadcrumb. A manual `analytics.screen()` name lasts until the Activity changes.

Ordinary events include this name as `$screen_name` unless you override it
in the event properties.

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

Automatic error capture is on by default. To turn it off, pass
`DuckpanelOptions(captureErrors = false)`. The default uncaught exception
handler waits for a fatal report to be saved locally, then calls the
previous handler even if saving fails. The app still crashes normally.
On the next launch, initialization retries pending delivery. Use
`analytics.captureError(error)` for handled exceptions even with
`captureErrors = false`.

Reports include exception type, message, stack frames, recent event trail,
handled and fatal flags, and environment. Debuggable apps default to
`development`, others to `production`. Set `environment` to override this
or `release` to label a build. Use `beforeSend` to redact a report or
return `null` to discard it.

The error's message is sent as it is. To remove anything private from it, edit `$error_message` in `beforeSend`.

By default, Android also reports native crashes, hang errors, ANRs and abnormal exits.
Only exception reports can include screenshots or logs. Native crashes,
hangs, ANRs and exit reports never include either.

Set `optOutByDefault = true` to wait for consent when no choice is saved.
`analytics.optOut()` persists the choice, clears queued work and stops
event and error collection, including manual reports. Check the saved
choice with `hasOptedOut()` and resume with `optIn()`.

Opting out removes the native handler and deletes saved crash, hang and
run records from the project's private storage. Opting in reinstalls the
handler when enabled. Reset clears these records and starts an empty
native record for this run.

## Native crashes

Native crashes are **untested on real devices**. They were checked on arm64
emulators with API 30 and API 37 only; API 24 to 29 and 31 to 36 are
untested. On API 24 and later, the AAR's
`libduckpanel.so` installs an async-signal-safe C handler for `SIGSEGV`,
`SIGBUS`, `SIGFPE`, `SIGILL`, `SIGABRT`, `SIGTRAP` and `SIGSYS` on any
thread. It writes a record at the crash. On the next launch, Duckpanel
saves the report before deleting the record and sends `native` frames
and `$modules` with available ELF build IDs. Frames and modules use
library names without paths.

On Android 12 (API 31) and later, Duckpanel reads Android's own crash
record (the tombstone in `ApplicationExitInfo`) on the next launch.
Its stack can reach through the Android runtime and system libraries
and includes the function names the device knows. Duckpanel uses that
stack only if the process, thread and signal match its handler's record.
On older versions, or if the tombstone is missing, unreadable or doesn't
match, Duckpanel uses the handler's stack. One crash gives one report.
With error capture off, Duckpanel reads neither crash record.

Only the app's own native libraries are marked in-app. Duckpanel sends
Java and Kotlin frames in a native stack with their available names but
leaves them out of grouping so the same crash can group into one issue
across Android versions.

For `SIGABRT`, Duckpanel uses the abort message from the tombstone as
`$error_message` when present. The process can set it through libc++ or
a failed check. Like any error message, it's sent as is. You can edit
it in `beforeSend`.

| ABI | Stack captured by Duckpanel's handler |
| --- | --- |
| `arm64-v8a` | Full frame-pointer stack |
| `armeabi-v7a` | Full frame-pointer stack in ARM mode only. Thumb code (the NDK default) keeps its frame pointer in r7, but the handler follows r11, so on 32-bit ARM devices below Android 12 native stacks are expected to be very short: usually only the crashing program counter and the link register. Extra frames may be wrong. Android 12 and later normally use Android's own record and are unaffected. Duckpanel clears the Thumb bit from return addresses. 32-bit arm has not been run on a device or emulator. |
| `x86`, `x86_64` | Only the crashing program counter |

Even when Android supplies the stack, the crashed run's screen, session,
app version, release, environment and newest whole breadcrumbs come from Duckpanel's
record. They share about 12 KiB. Missing or invalid context gives an empty
`$trail`. A session, app version, release or environment missing from the record comes
from the run file Duckpanel wrote for that run, or is left out. If `distinct_id` changes before relaunch, the report uses the
current ID.

Duckpanel installs a 64 KiB alternate signal stack (`sigaltstack`) only on
the thread that initializes the SDK. A stack overflow on another
thread without an alternate stack can leave no handler record. The same
applies if the library is excluded or fails to load.

Without a handler record, Android 12 and later can still supply a usable
tombstone. Duckpanel then sends frames with `$mechanism` set to `signal`.
The report has no screen and an empty `$trail`, but it carries the
crashed run's session, app version, release and environment if that run saved them.
Otherwise, as on Android 11, a matching
`CRASH_NATIVE` [exit record](#anrs-and-exit-records) gives an `exit`
report without frames. Below Android 11, the crash goes unreported.

Duckpanel never reports a crash before `Duckpanel.init`, so call it first
in `Application.onCreate`.

While a debugger is attached, Duckpanel captures nothing because the
debugger gets the signal first and Duckpanel skips hang errors and exit
records for the debugged run. Native crash reports include no screenshot
or log attachment.

If another SDK installs a handler later, it receives Duckpanel's handler
as the previous one. Duckpanel runs only if that SDK calls through.
On close, Duckpanel restores the previous handlers where its own are
still installed and leaves replacements in place.

## Hang errors

Hang errors are **untested on device**. In `DuckpanelOptions`,
`hangErrorMs` follows `hangThresholdMs` and defaults to 2,000 ms. Set it
to zero or less to disable hang errors. A positive value below the
effective `hangThresholdMs` is raised to that threshold with the warning
`duckpanel: hangErrorMs clamped to <n>`. Setting `performance.hangs = false`
disables both the `$hang` duration and hang errors.

With error capture on, when the watchdog sees a main-thread freeze last
at least `hangErrorMs`, it saves the main thread's stack. On recovery it
sends a `Hang` error with mechanism `hang`, `handled = false` and
`fatal = false`. If the process dies during the freeze, Duckpanel reports
a fatal `Hang` on the next launch unless a crash or exit record takes
precedence. A freeze just over the threshold that ends before the next
100 ms watchdog check sends only the `$hang` duration.

While a debugger is connected, the watchdog takes no stack and sends
neither report. Duckpanel marks the run if it sees a debugger at startup
or on any watchdog check. On the next launch it neither reads nor sends
that run's saved hang or exit record.

## ANRs and exit records

ANRs, out-of-memory kills (OOM) and exit records are **untested on real
devices**. Only `CRASH` and `CRASH_NATIVE` exit reports were checked, on an
arm64 API 30 emulator.
The emulator can't confirm OOM reporting. On Android 11 (API 30) and
later, with error capture on, Duckpanel checks `ApplicationExitInfo`
only for the previous run's process ID and process name, at or after
that run's start. Only `Duckpanel.init` writes the run file used for this
match.

- An application not responding (ANR) report includes the main thread's
  stack from the system trace at any process importance.
- A low-memory kill counts as OOM only if the process was visible or more
  important at death. Background low-memory kills are normal on Android.
- `CRASH` and `CRASH_NATIVE` produce exit reports only when Duckpanel
  didn't mark a crash of its own. On Android 12 and later, a usable
  `CRASH_NATIVE` tombstone gives a [native crash](#native-crashes)
  report with frames instead.
- `EXCESSIVE_RESOURCE_USAGE` and `INITIALIZATION_FAILURE` also produce
  exit reports. For all four exit reasons, `$mechanism` is `exit` and
  `$error_type` is the Android reason name.
- Duckpanel ignores `REASON_SIGNALED` and all other reasons, including
  self exits, user requests or stops, permission changes, dependency
  deaths, package updates, freezer kills and unknown reasons.

For exit reports, `$error_message` uses the record's description or, if absent, the reason
name. Exit reports and fatal `Hang` reports carry the crashed run's app
version, release, environment and session. Exit reports have an empty `$trail`. Fatal
`Hang` reports carry the breadcrumbs from when the hang was saved. These
reports never take a value from the new run. A value the crashed run did
not save, for example after updating from an older version, is left out.
Each death produces at most one report. A captured crash takes
precedence over an exit record, which takes precedence over a saved hang.
Below Android 11, only the watchdog can report a freeze. There are no
ANR, OOM or exit records.

## Releases

After `assemble<Variant>` or `bundle<Variant>`, the `io.duckpanel.android`
Gradle plugin registers the release with the server in the task
`duckpanelRegisterRelease<Variant>`. It runs for the build
types in `duckpanel.buildTypes` (default `release`), never for `debug`.
For each variant, including flavored builds, it registers each distinct
release name once across all splits.
It writes nothing into the app.

The default name is `<versionName> (<versionCode>)`, the same text the SDK
sends as `$release`. To register another name, set `DUCKPANEL_RELEASE` in
the build environment. If you pass your own `release` or `appVersion` to
`init`, you must set `DUCKPANEL_RELEASE` to the exact `$release` the app
sends or the names won't match. With only `appVersion`, include the build
number in parentheses. Names over 200 characters aren't registered.
Without a `versionName` and without `DUCKPANEL_RELEASE`, nothing is
registered and the build prints
`duckpanel: no version name, release not registered`.

Set `DUCKPANEL_UPLOAD_TOKEN` in the build environment. The plugin never
prints the token. As with symbol uploads, the plugin checks
`duckpanel { url = "..." }` first, then `DUCKPANEL_URL`, then uses the
hosted default. Neither `uploadSymbols = false` nor
`DUCKPANEL_UPLOAD_SYMBOLS=false` stops registration.

The plugin sends the commit, branch and repository address with the name.
It reads them from `git` at task execution time, using the `origin` remote,
only if the repository tracks the root project folder. A root project in a
subfolder of its repository works.
Without Git data, it uses CI variables such as `GITHUB_SHA` or `CI_COMMIT_SHA`.
A detached checkout has no current branch, so the plugin looks for
`GITHUB_HEAD_REF` or `CI_COMMIT_BRANCH` among other variables. It leaves out
missing details and removes credentials from the remote address before sending.

With an upload token and a project tracked by Git, registration also sends
commits since the last registered release on the branch. This includes commit
IDs, author names and email addresses, timestamps, messages up to 4,000
characters and changed file names. It never sends file contents or diffs.
The server keeps only a hash of each email address. Set
`DUCKPANEL_UPLOAD_COMMITS=false` to omit the list. A problem sending the
list never fails the build.

The plugin allows five seconds to look up the previous release and read Git
history, then five seconds to register with the list. If it cannot send the
list, it warns and registers without it. Plain registration has a ten-second
limit. A registration failure prints a warning and never fails the build. A successful registration looks like this.

```text
duckpanel: release 1.4.0 (212) registered
```

Without a token the registration task sends nothing and prints one line.

```text
duckpanel: no DUCKPANEL_UPLOAD_TOKEN, release not registered
```

## Readable native crashes

To see function names for your own libraries, apply the Gradle plugin in
the app module alongside `com.android.application`. Without the Android
application plugin it warns once and does nothing.

```kotlin
plugins {
    id("com.android.application")
    id("io.duckpanel.android") version "0.2.0"
}
```

By default the plugin runs only for the `release` build type, after
`assemble<Variant>` or `bundle<Variant>`. To select other build types,
use `duckpanel { buildTypes = setOf("release", "staging") }`. Disable symbol uploads
with `duckpanel { uploadSymbols = false }` or the environment variable
`DUCKPANEL_UPLOAD_SYMBOLS=false`.

Symbol uploads use the JVM proxy settings and do not support proxy authentication.

Set `DUCKPANEL_UPLOAD_TOKEN` in the build environment. The plugin reads
the token only from there at execution time and never prints it, even
with `--info` or `--debug`. Without a token it reads no symbol files,
continues the build and prints one line.

```text
duckpanel: no DUCKPANEL_UPLOAD_TOKEN, symbol files not uploaded
```

The upload URL comes from `duckpanel { url = "..." }`, then
`DUCKPANEL_URL`, then `https://ingest.duckpanel.io`. The plugin reads
the variant's merged, unstripped native libraries. With none, it prints
one line and sends no native libraries. Files must start with the ELF
signature and contain `.symtab`, `.debug_info` or `.zdebug_info`. The
plugin explains why it skips stripped files and skips files over 2 GiB.

The plugin uploads unstripped libraries for every ABI the build produces.
It skips the published AAR's `libduckpanel.so` and reports that it's already
stripped, which costs you nothing because its frames are outside your code
and almost never appear in a report.

It checks SHA-256 fingerprints before streaming missing files with gzip
compression and respects `Retry-After`. Upload failures warn and never
fail the build. The plugin supports Gradle's configuration cache.

Alternatively, use the Node CLI, `duckpanel symbols upload <path…>`.
On Android 12 and later, frames from Android's crash record include the
function names the device knows, even for system libraries. On Android 11
and earlier, the server shows only the library and offset for system frames.

## Obfuscated builds (R8)

For selected build types with `isMinifyEnabled = true`, the same Gradle
plugin task also uploads the variant's R8 mapping file (`mapping.txt`)
after `assemble<Variant>` or `bundle<Variant>`. With minification off,
it sends no mapping file.

The task uses the same `DUCKPANEL_UPLOAD_TOKEN` and upload URL.
Either `uploadSymbols = false` or `DUCKPANEL_UPLOAD_SYMBOLS=false`
disables both uploads. The mapping file holds your real class and
method names. It goes only to the Duckpanel server you upload to.

The plugin checks the fingerprint first and prints
`duckpanel: mapping.txt uploaded` or
`duckpanel: mapping.txt already there (<state>)`. Upload failures never
fail the build.

Matching needs no configuration. R8 writes a `# pg_map_id:` line in the
mapping file's header. By default it sets every class's source file name
to `r8-map-id-<that id>`. The SDK sends that name as it is, so each frame
identifies its build's mapping. Without a `# pg_map_id:` line, the plugin
skips the file and prints `duckpanel: mapping.txt skipped (no pg_map_id)`.

Using `-keepattributes SourceFile` together with
`-renamesourcefileattribute` breaks matching, whether you pass
`SourceFile` or no argument. Either rule alone is fine. Android Studio's
default `proguard-rules.pro` has both lines commented out. Leave
`-renamesourcefileattribute` commented out.

Until the build's mapping is uploaded, reports show R8's short names and
the file `r8-map-id-…`. Once it is uploaded, that build's earlier reports
are mapped as well.

## Native code in your app

Even apps with no native code of their own gain `lib/<abi>/libduckpanel.so`
in the APK. An App Bundle delivers one ABI per device. Installs are limited
to the four ABIs below. There is no `riscv64` build.

| ABI | Stripped library (bytes) |
| --- | ---: |
| `arm64-v8a` | 17,632 |
| `armeabi-v7a` | 11,496 |
| `x86` | 13,756 |
| `x86_64` | 15,168 |

The release AAR grew from 47,325 to 121,852 bytes and the core JAR from
130,660 to 156,291 bytes. The prebuilt libraries are aligned for 16 KB
pages. Apps need no NDK, CMake, manifest change or extra permission.
Without an NDK, an Android Gradle plugin warning about being unable to
strip the library is harmless because it's already stripped.

To ship without native code from Duckpanel, add this inside `android`
in the app module's `build.gradle.kts`.

```kotlin
packaging { jniLibs { excludes += "**/libduckpanel.so" } }
```

With error capture enabled, Duckpanel then warns once with
`duckpanel: native crash capture unavailable`. On Android 12 and later,
you still get native crash stacks from Android's record when available.
On Android 11, Duckpanel still sends an `exit` report of type
`CRASH_NATIVE` without frames. On older versions, Duckpanel sends no
native crash report. Java crashes, hangs, ANRs and exit records still work.

## Development

The included build supplies the Android library and core from source.
Use JDK 21, Android SDK platform 37, NDK 27.1.12297006 and CMake 3.22.1
to build the AAR. With this checkout beside your app
as `duckpanel-kotlin`, add the following to the app's `settings.gradle.kts`.
Enable Google and Maven Central in the app's dependency repositories.

```kotlin
includeBuild("../duckpanel-kotlin") {
    dependencySubstitution {
        substitute(module("io.duckpanel:duckpanel-android")).using(project(":android"))
    }
}
```

`./scripts/check.sh` includes the Gradle plugin tests. The offline Android
TestKit test skips when `ANDROID_HOME` is unset.

Run `scripts/native-test.sh` separately with one connected arm64 device
or emulator. It builds and runs the device test, prints PASS or FAIL for
each case and exits nonzero on failure. Without a device it prints
`no device; skipped` and exits successfully.

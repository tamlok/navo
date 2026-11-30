# One Android app for phone, tablet, and TV

Navo uses one Android application module (`:apps:android`) and one release package ID
(`cn.com.letalk.navo`, from `APPLICATION_ID`). There are no phone/TV product flavors. Android's UI-mode configuration
selects the shared Standard or Television surface at runtime. Both launcher entries, the TV banner,
and optional leanback/touchscreen declarations live in the same manifest.

The former “Naviamp TV” setup/restoration text was product copy inside that shared app, not a
separate application. The shared translated setup copy now calls it Navo. Debug builds use
`cn.com.letalk.navo.v2test` and “Navo v2 Test” so they can coexist with the installed release;
that distinction applies equally to phone and TV. Benchmark/profileable variants are development
tools, not device-specific distributions.

This LeTalk fork has a new signing and installation identity. It does not update upstream
`app.naviamp.android` installations or inherit their app data or Google Play listing. Existing
data stays untouched; import shared settings and reconnect accounts deliberately. Historical
verification below describes upstream artifacts, not acceptance of this fork's packages.
The final `APPLICATION_ID` also creates fresh app-data and credential namespaces rather than updating
previous local `cn.com.letalk.naviamp` builds (including their `.v2test` variant). No previous local
settings or credentials are read or automatically migrated. The existing fork signing key is retained;
`APPLICATION_NAME` remains Navo. This is an installation-ID change, not only a display-name change.

For Navo 2.1.1 release gates and distribution status, see the [readiness record](releases/v2.1.1-readiness.md).
The dated verification sections below describe upstream builds, not this fork's release acceptance.

## Now-playing publication for Android Automotive OS

The Android playback service publishes Core's now-playing state through its existing standard
`MediaSessionCompat`. An AAOS system media host or OEM instrument-cluster consumer can observe
that framework session with `MediaSessionManager` and `MediaController`; Naviamp does not need
privileged cluster permissions or a manufacturer-specific broadcast.

- Metadata includes media ID, track title, artist, canonical album title, known duration, and
  local artwork `content://` URIs. Album metadata excludes the UI's formatted year suffix.
  Replacing the metadata clears previous artwork, album, and duration when unavailable.
- Playback state, position, queue selection, and supported controls follow the shared external
  playback bridge. Changing tracks refreshes the playback clock even at the same queue position;
  normal progress ticks do not repeatedly rebuild metadata or reset that clock.
- Artwork continues through Naviamp's existing content provider and provider-aware cache, rather
  than exposing authenticated remote artwork URLs as session metadata.

This is the publication contract, not a dedicated AAOS distribution or Google Play Automotive
qualification. The current package still has the phone/tablet/TV launcher and Android Auto
declarations. Whether media appears behind the steering wheel, its layout, and artwork support
remain the vehicle manufacturer's responsibility. See
[AOSP's cluster media-status integration](https://source.android.com/docs/automotive/displays/monitor#media-status).

Regression coverage: `NaviampCoreExternalPlaybackBridgeTest` exercises publication timing in
common code; `AndroidExternalPlaybackPublicationInstrumentedTest` exercises metadata replacement
and delivery through real framework controller callbacks without an account or network. A phone
or tablet emulator can run the latter, but cannot verify a vehicle's AAOS cluster display.

## Standalone car-pad music controls

Navo advertises Android's `APP_MUSIC` category so standard music-app selectors can open it.
Hardware media keys use the existing active media session and shared Core playback commands.
The manifest-registered `AndroidNaviampMediaButtonReceiver` delegates to AndroidX and forwards explicitly delivered media-button events
through the existing media-browser service; service-delivered `ACTION_MEDIA_BUTTON` intents also
dispatch through the same session callbacks. The receiver does not require a separate service
`MEDIA_BUTTON` filter or a new foreground-service startup path.

These declarations do not select Navo as the default player or override a head unit's app allowlist.
If steering-wheel controls still launch the built-in player, check the head unit's default music
app and steering-wheel app settings. Manufacturer-specific routing requires testing on that device;
standard Android intent/session coverage is not physical vehicle acceptance or a guarantee of
playback resumption after the app has been stopped.

`AndroidExternalPlaybackPublicationInstrumentedTest` covers launching via `APP_MUSIC`;
the opt-in `AndroidTvPlaybackAcceptanceInstrumentedTest` covers background media-button delivery.

Explicit pause keeps the existing audio-focus request while releasing the playback wake lock.
Resuming a retained request preserves any active navigation duck until focus is regained. Stop,
active preview stop, engine release, completion, errors, and permanent focus loss still yield focus;
explicit pause and permanent loss do not permit automatic resumption. Track completion still releases
focus before advancing, as before. The pause/resume correction was confirmed on a BYD DiLink5.0
head unit running Android 12/API 32; that does not establish support for other vehicle firmware.

Manual Next/Previous and queue jumps retire the outgoing main stream and prepared work without a
terminal Stop or audio-focus handoff. Core publishes Loading immediately while resolving the new
stream, and keeps the existing media session active. Old audio is still silenced promptly; this is
not a promise of zero network buffering. A real Stop during resolution cancels the replacement,
and a failed replacement remains a terminal error. Automatic/gapless advancement and genuine
natural completion keep their existing behavior. An already-admitted native completion or failure
is not retroactively cancelled by a manual skip. The manual-transition change still needs a car retest.

Audio-focus policy and transport actions share a serialized common owner. Native callbacks enqueue
work on a shared worker dispatcher without waiting for a lock held by a BASS operation. Callback
generations reject obsolete focus requests and playback sessions, and a late Playing sample cannot
undo explicit pause/stop intent. This addresses callback concurrency; it is not evidence that the
reported foreground-switch sound glitch is fixed on a physical head unit.

### APK-only media-input diagnostics

For head units without ADB access, build an opt-in diagnostic APK:

```powershell
./gradlew.bat :apps:android:assembleDebug "-Pnaviamp.android.mediaInputDiagnostics=true" "-Pkotlin.native.enableKlibsCrossCompilation=false"
```

Install `apps/android/build/outputs/apk/debug/android-debug.apk` as **Navo v2 Test**
(`cn.com.letalk.navo.v2test`). It does not update or inherit settings from the release app;
connect the test app to the same music source. Do not uninstall the release or erase its data.
The diagnostic flag defaults to false in every build variant and is not a synced setting.

While parked, start a song in the test app, press steering-wheel Next, Previous, and Play/Pause,
then use notification Play/Pause as a known-working comparison. Open **My → Settings → Debugging →
Stats for Nerds → Save** and choose Downloads or a USB document provider. Send the saved
`navo-media-input.json`, not a settings export. Save freezes the trace at the tap, shows success
only after the write completes, and survives opening/closing the dialog and Activity recreation.
Cancelling the picker is not a successful save; a failed write shows Error and can be retried.

The in-memory trace retains the latest 128 events, with sequence numbers, epoch and monotonic
recording timestamps, numeric recording-thread IDs, eviction and capture-failure counts. JSON schema
2 preserves the key/session fields and adds typed audio-focus events and a separate `currentFocus`
snapshot. Focus events cover request results, abandonment, handled gain/loss/duck callbacks, ignored
obsolete callbacks, playback-state changes, and selected pause/resume/volume operations. Focus
capture uses cached media facts; it does not query Core or MediaSession from a native audio callback.
Activity Foreground/Background/Destroy records distinguish window restoration from transport Stop.

While parked, play a song, switch to another app and return, then save the trace immediately using
the same Stats for Nerds flow. Compare focus actions and playback-state changes with the foreground
event. A selected native action is not proof it succeeded: inspect the subsequent playback state.
Focus timestamps describe serialized handling/recording, not raw Android event delivery. Android
can automatically duck or mute playback without delivering a focus callback, so an empty callback
interval does not rule out system-side audio policy. The trace cannot identify another app's focus
ownership or prove an audio underrun; ADB/system audio evidence is still useful when available.
`musicActive` remains Android's global music-stream probe, not the identity of the playing app or
the audio-focus holder. Later media publications or keys do not erase the latest focus snapshot.
Position-only session publications do not consume history. Restarting the process starts a new trace.
The export includes only fixed app/OS/device-model facts and typed input/session facts: no server URL,
credentials, song metadata, intent extras, typed characters, serial number, fingerprint or filesystem path.
The capture layer does not consume/remap keys or change transport commands, and requests no additional
permissions. Current test builds also include the shared pause and track-transition corrections described above.
Activity key capture observes the public `Window.Callback` boundary and delegates every event and
dispatch result to the original callback. Normal release builds do not install this diagnostic wrapper.

`AndroidMediaInputDiagnosticsInstrumentedTest` includes an opt-in `focusDiagnosticFixture=true`
case for an idle/paused test installation. It plays a temporary muted WAV through the real Android
focus/BASS adapter, checks transient loss/gain and continued progress across Activity background and
restore without another focus request, then stops only its own stream. It does not release the
process-wide BASS device or change accounts/queues. The existing document-picker test verifies the
schema-2 trace is frozen at Save and written after Activity recreation. These checks verify native
wiring and export, not audible quality or OEM automatic-ducking behavior.

Missing events mean no matching callback was recorded in the retained interval; they do not identify
which OEM component received a button. The debug package differs from the release, so a successful
test does not prove release-package routing. Neither an emulator run nor an exported trace establishes
physical BYD/DiLink compatibility; test both pause and resume on the actual head unit.
`AndroidMediaInputDiagnosticsInstrumentedTest` checks native capture with non-transport keys without
changing an existing profile's playback intent.

## Build and distribute

Run `./gradlew :apps:android:stageReleaseArtifacts` to produce the installable formats and their
diagnostic artifacts from the same release:

- `apps/android/build/release-artifacts/Navo-<version>-android.apk` for direct installation on
  phones, tablets, and TVs.
- `apps/android/build/release-artifacts/Navo-<version>-android.aab` for Google Play.
- `apps/android/build/release-artifacts/Navo-<version>-android-mapping.txt` for retracing
  obfuscated JVM/Kotlin crash reports.
- `apps/android/build/release-artifacts/Navo-<version>-android-native-debug-symbols.zip` for
  symbolizing native crash reports.

Release APKs and bundles use R8 full-mode code optimization, obfuscation, and optimized resource
shrinking. The project uses `proguard-android-optimize.txt` plus a narrow rule that preserves the
name-based Android BASS JNI bridge. Release native symbols use `SYMBOL_TABLE`; the packaged native
libraries remain stripped while the separate symbols archive retains function names for crash
diagnostics. Keep the mapping and native-symbol files with the exact APK/AAB that produced them.

`make android-release` uses this same task. `make android-play-release` additionally requires the
release signing environment before invoking it. `stageReleaseApk` remains a compatibility alias. The tag release workflow
requires the existing signing environment and builds both formats in one Android job. Only the APK
is attached to the public draft release; the AAB, mapping and native symbols are retained in the
`android-publishing-support` Actions artifact. Local outputs without configured release signing are
not publishable signed releases. The workflow does not upload to or publish on Google Play.

## Historical Android Gradle Plugin 9 evaluation

Naviamp remains on AGP 8.13 for this release. [AGP 9 enables built-in Kotlin and replaces the legacy
Kotlin Multiplatform Android integration](https://developer.android.com/build/releases/agp-9-0-0-release-notes).
Naviamp currently has eight shared modules that apply both
`org.jetbrains.kotlin.multiplatform` and `com.android.library`, plus Android application/library
modules that apply `org.jetbrains.kotlin.android`. Moving to AGP 9 therefore requires a coordinated
KMP Android-plugin migration across Core, providers, tests, SQLDelight, and Compose rather than a
safe packaging-only update. [R8 full mode is already the AGP 8 default](https://developer.android.com/agents/skills/performance/r8-analyzer/references/CONFIGURATION), and
`android.r8.optimizedResourceShrinking=true` enables the optimized shrinker available in AGP 8.13.
Re-evaluate AGP 9 after the shared modules can adopt the new KMP Android library plugin together.

## Release optimization baseline — #93, September 15, 2026

Measurements use fresh local `stageReleaseArtifacts` outputs from the same source tree before and
after enabling R8. Sizes are raw bytes from the APK/AAB ZIP and DEX entries; they are independent of
filesystem display-unit rounding.

| Measurement | Before | Optimized | Reduction |
| --- | ---: | ---: | ---: |
| APK | 37,543,199 bytes | 24,987,117 bytes | 33.4% |
| AAB | 28,542,710 bytes | 21,757,046 bytes | 23.8% |
| Uncompressed DEX | 43,897,240 bytes (4 files) | 7,109,332 bytes (1 file) | 83.8% |
| APK resources | 112,231 bytes | 71,020 bytes | 36.7% |

`verifyReleaseOptimization` rebuilds the staged release in pull-request verification and checks
that optimized DEX remains below 20 MB, R8 reports removed code, the JNI class name remains stable,
and both diagnostic files are nonempty. All 18 arm64-v8a native libraries in the optimized APK were
also inspected with NDK `llvm-readelf`; every load segment retains 16 KB (`0x4000`) alignment.

For Google Play, use one Naviamp listing and package with TV support enabled. Supply the TV
listing assets and complete its quality review. Separate TV tracks are optional; the unified
bundle can serve TV through the mobile track. See [Google Play's form-factor distribution guide](https://support.google.com/googleplay/android-developer/answer/13295490?hl=en).

Before shipping, install the same built APK on phone and TV, verify automatic surface selection
and D-pad/touch interaction, and complete the pending real-device performance and recovery checks.

## Verification — #82, September 14, 2026

- All 366 shared UI JVM tests passed, including maintained-translation parity. Shared UI compiled
  for Android, JVM, iOS ARM64, and iOS Simulator ARM64; the architecture guard passed.
- `stageReleaseArtifacts` produced both versioned release formats. The APK declares package
  `app.naviamp.android`, label `Naviamp`, and both launcher categories. Both APK and AAB contain
  arm64-v8a, armeabi-v7a, x86, and x86_64 native libraries. Local release outputs were unsigned;
  the release workflow continues to require signing credentials.
- `bundleDebug`, now included in CI verification, passed. Both changed workflow files parsed as
  valid YAML, and both Make release shortcuts resolve to `stageReleaseArtifacts`.
- Installed the exact same debug APK on the Pixel 10a and Android TV ARM64 emulator, preserving
  their data. Pixel opened the standard touch interface; TV opened the television setup interface
  with the heading “Set up Naviamp.” TV D-pad navigation moved focus to Show pairing code.
  The emulator initially showed a black window; waking/restarting the test app restored its UI.
- Tested APK SHA-256: `a8d469c149dd0c79293f6121ec52a73dc802e4defdc2d6972729fff923e5f860`.

This verifies packaging and automatic interface selection. It does not replace the pending physical
TV performance/recovery pass or Google Play qualification. No platform production Kotlin changed;
the Android changes are packaging configuration and shared localized copy.

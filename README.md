# ragbaz-bridge-android

Tiny debuggable Android bridge for remote-android. Exposes a documented broadcast to send SMS and returns a JSON receipt.

## Build (debug)
- Requires Android SDK (`ANDROID_HOME` or `$HOME/Android/Sdk`), Gradle 8.7 and
  JDK 17 or 21. This `gradlew` delegates to the installed Gradle; JDK 25 is not
  compatible with that Gradle version. Java/Kotlin bytecode targets remain 17.
- ./gradlew :app:assembleDebug
- APK: app/build/outputs/apk/debug/app-debug.apk

## Install
adb install -r app/build/outputs/apk/debug/app-debug.apk

## Call-history read permission

The bridge declares `android.permission.READ_CALL_LOG`. For a sideloaded debug
build, explicitly grant it after installation (choose a serial with `adb devices`):

```sh
adb -s SERIAL shell pm grant com.ragbaz.bridge android.permission.READ_CALL_LOG
```

This is a restricted permission on recent Android versions: the installer must
allowlist it; device policy may still deny the grant. Declaring/granting it does
not itself add a bridge call-history API or make the app the default dialer.
The permission does not allow placing calls or modifying the call log.

On devices that permit shell access, list call history directly:

```sh
adb -s SERIAL shell 'content query --uri content://call_log/calls --projection number:date:duration:type --sort "date DESC"'
```

`date` is Unix milliseconds and `duration` is seconds; common types are incoming
(`1`), outgoing (`2`), and missed (`3`). Keep call-history output private.

## OSHI and dependency inventories

OSHI uses the published Java-8-compatible `com.github.oshi:oshi-core:6.9.3`
artifact. JNA and JNA-platform are pinned to the same `5.18.1` version; the
desktop JNA JAR is excluded in favor of the Android AAR so the APK contains
`libjnidispatch.so`. Duplicate JNA license resources are merged, not discarded.
`OshiReceiver` uses OSHI's actual `oshi.*` API. Unsupported native metrics report
an error receipt rather than taking down the bridge. Load average is not reported
as CPU utilization. The OSHI broadcast requires the same sender permission as other exported receivers.

Generate the APK and **resolved transitive** CycloneDX 1.6 dependency inventories:

```sh
JAVA_HOME=/path/to/jdk-17-or-21 ANDROID_HOME=/path/to/Android/Sdk ./gradlew sbom
python3 scripts/verify_sbom.py
# For release, instead: ./gradlew sbom -PsbomVariant=release
```

- `sbom/build.cdx.json`: Gradle buildscript/plugin graph, compile classpath,
  Kotlin compiler/plugin and annotation-processor configurations, Gradle,
  executing JDK, Android SDK platform and build-tools versions.
- `sbom/runtime.cdx.json`: selected variant's runtime classpath and Android
  minimum/target API requirements. Build-only plugins are not labeled runtime.

Both reports include dependency edges, selected Maven versions/artifact SHA-256
properties, generation timestamp/variant, and the SHA-256 of the assembled APK.
They are inventories, not license-compliance or vulnerability-clearance claims.
Regenerate them whenever dependencies, tooling or the APK change. Variant-specific
reports overwrite these two files; archive them alongside the matching APK when
publishing. Local paths, keys, contacts and call history are not recorded.

## Usage (send SMS)
adb shell am broadcast -a com.ragbaz.bridge.SEND_SMS --es to "+46762868969" --es body "hello" [--ei slot 0]

Each exported receiver (`SEND_SMS`, `CONTACTS`, `FIND_PHONE`, `OSHI`, and the runtime) requires
`android.permission.DUMP`. The adb shell user holds it, so the commands above
keep working; other apps installed on the phone cannot obtain it and so cannot
send SMS, read contacts or ring the phone through the bridge.
On Android 12 and later, an explicit SIM slot must resolve to a valid subscription.
An unavailable slot returns `invalid_slot` without sending. The lookup does not
require listing subscriptions or adding a phone-state permission.

## Receipt
/data/local/tmp/ragbaz-bridge-last.json (and app external/filesDir/bridge-last.json)

## Indra debug link

The debug application opens a full-duplex JSON-lines listener on
`127.0.0.1:8769` while the user-visible `BridgeService` runs. Start the activity once, use
`python3 -m debug.pair --serial SERIAL` from Indra to provision a per-pair key,
then use `adb forward tcp:8769 tcp:8769`, and run `python3 -m debug` from the Indra
checkout. The protocol is documented in `indra/docs/android-debug-link.md`.
Messages have sender UTC/monotonic timestamps and per-connection sequence
numbers. Android sends unsolicited hello/heartbeat events and timestamped
receipts; `DebugServer.publish()` can send additional events independently.
Queues and frames are bounded. This endpoint does not dispatch SMS commands.

The endpoint requires mutual nonce-based HMAC-SHA256 authentication before
accepting traffic. The key is stored only in the app's private
`files/indra-debug.key`; it is provisioned via adb `run-as`, never via TCP.
All frames have direction-separated session MACs and increasing sequences.
Unpaired/wrong-key peers and forged frames are disconnected. No unauthenticated
fallback is provided. `python3 -m debug --heartbeat` measures latency and clock
offset relative to the host and an NTP reference without changing either clock.

## Autonomous runtime

Launch the activity once after installation. The foreground service owns the
authenticated debug listener independently of the activity. It accepts up to
four connections. Release APKs do not open the listener.

On boot after unlock and after a package update, the private receiver restores
persisted JobScheduler work from SQLite. On Android 14 and earlier it also
requests the foreground service. On Android 15 and later, launch the activity
for network events and the listener. The receiver skips the service start to
respect [Android's boot restrictions](https://developer.android.com/about/versions/15/behavior-changes-15#fgs-boot-completed).
Force-stop and device battery restrictions can prevent startup.

Run typed operations over the mutually authenticated JSON link. Set
`kind` to `command` and put the operation in `payload`. A correlated
`result` precedes the receipt. The shell helper offers the same operations.

```sh
python3 scripts/bridge.py --serial SERIAL '{"op":"status"}'
python3 scripts/bridge.py --serial SERIAL '{"op":"schedule.add","when":"now","command":{"op":"download","url":"https://example.org/","filename":"example.html"}}'
python3 scripts/bridge.py --serial SERIAL '{"op":"schedule.list"}'
python3 scripts/bridge.py --serial SERIAL '{"op":"schedule.cancel","uuid":"SCHEDULE-UUID"}'
```

The explicit `RuntimeReceiver` requires `android.permission.DUMP`. The helper
quotes the remote arguments, uses per-request UUID receipts and reads them
with debug-only `run-as`. Requests trigger cleanup of receipts older than a day.

### Schedule examples

| `when` | Execution |
| --- | --- |
| `now` | As soon as JobScheduler permits |
| `19:50` | Once at the next 19:50 |
| `50 19 * * *` | Daily at 19:50 |
| `*/15 9-17 * * 1-5` | Every 15 minutes during hours 09 through 17 on weekdays |
| `0 3 * * 0` | Sunday at 03:00 |

Set `"timezone":"Europe/Stockholm"` or omit it to capture the phone's
current timezone when creating a schedule. Five-field cron supports wildcards,
numeric lists, ranges, steps, Sunday 0/7 and the day-of-month/day-of-week OR
rule. Cron skips nonexistent minutes and can run twice in repeated hours.
`HH:mm` uses Android Calendar's resolution for ambiguous and nonexistent times.

Jobs are **inexact**. The bridge asks JobScheduler for a one-minute batching
window after the due time. Android may defer dispatch. A response with
`armed:false` means the SQLite change was saved but the scheduler could not
be updated. Service startup, boot and package replacement retry scheduling.
Past-due work runs once after recovery. Missed cron occurrences are coalesced.
Cron retains one schedule UUID, with a separate information UUID per occurrence.
Cancellation stops future submissions. Already queued downloads continue.
Only `download` commands are implemented. HTTPS and safe basename destinations
are required. Downloads stay in app external files and are never installed or
executed automatically. DownloadManager handles retries/network changes and
continues after bridge process death. Metered and roaming access default off.
Use `"allow_metered":true` to opt in to metered networks. Track progress with the
download class procedure below. Recurring schedules can overlap slow downloads.
Use public URLs only. The command, URL and receipt can persist in shell history,
Android's download records and bridge storage.

Each occurrence has a stable inventory UUID. After an interrupted submission,
the job checks Android for a single matching URL and occurrence marker or
destination. It reuses that ID and commits inventory, annotation, schedule
state and the submission event together. If no unique match exists, the
schedule enters `error` for inspection. Check Android's downloads before
creating a replacement schedule to avoid duplication.

### SQLite information, classes and events

The private `databases/bridge.db` stores inventory UUIDs, UTC timestamps, file
metadata, per-class JSON, schedule state and the last 10,000 events. The bridge
keeps the feature branch's SQLite v4 schema and upgrades v1–3 databases. The
runtime does not expose credential or plugin operations.

Each line below is a separate request.

```jsonl
{"op":"inventory.register","information":{"class":"file","filename":"note.txt","title":"A note","description":"Context"}}
{"op":"inventory.list"}
{"op":"class.call","uuid":"INFORMATION-UUID","procedure":"annotate","class":"model","data":{"quantization":"Q4_K_M"}}
{"op":"class.call","uuid":"INFORMATION-UUID","procedure":"describe"}
{"op":"class.call","uuid":"DOWNLOAD-INFORMATION-UUID","procedure":"download.status"}
{"op":"event.list","after":0}
{"op":"event.receive","kind":"external.example","payload":{"source":"trusted-client"}}
```

The registry accepts `file`, `model` and `download` and rejects duplicate
UUIDs. Use `annotate` to attach metadata and `describe` to read it. Only the
scheduler can write the download annotation. Metadata cannot run code.
`download.status` queries DownloadManager for the attached ID. Status values
are 1 pending, 2 running, 4 paused, 8 successful and 16 failed.

The service records validated default-network changes as `network.up` and
`network.down` and publishes them to authenticated debug clients. The first
observation after each start has `"initial":true`. Only later observations
represent transitions. Clients can replay stored events with `event.list` and
should check for gaps in IDs after retention. External events require an
`external.*` name. The service cannot reconstruct changes while stopped.

### Verification

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleRelease sbom
python3 scripts/test_manifest.py
python3 scripts/verify_sbom.py
python3 scripts/smoke-runtime.py --serial SERIAL
```

The smoke test writes synthetic metadata and events, then adds and cancels
future schedules. It leaves radios alone and sends no messages.

For the reboot test, install the debug APK on a **disposable API 34 AOSP
emulator** with `sqlite3` and internet access. This test disables Wi-Fi and
mobile data, simulates interrupted submissions using synthetic SQLite rows,
reboots, checks automatic startup, restores connectivity and verifies two
downloads from `https://example.org/`. It enables both radios on exit.

```sh
python3 scripts/test-emulator.py --serial emulator-5584 --disposable-avd YOUR_AVD_NAME
```

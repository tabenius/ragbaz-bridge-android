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
as CPU utilization. No new OSHI broadcast endpoint is enabled by this change.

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

The foreground service owns the listener independently of the activity. Android
13 starts it on boot (after first unlock) and package replacement. Persisted
JobScheduler work is restored as well. The app must have been launched once;
force-stop, Samsung sleeping-app policy and battery restrictions can prevent
startup. A physical reboot has **not** been verified. Android 15+ does not
boot-start this `dataSync` foreground service; a new service/lifecycle design is
needed there rather than bypassing platform restrictions. Fresh installation
still needs one user launch. Release APKs do not open the debug TCP listener.

Run typed operations through the existing mutually authenticated JSON link with
`kind: "command"` and an operation object as `payload` (a correlated `result`
precedes the receipt), or through the shell-only helper:

```sh
python3 scripts/bridge.py --serial SERIAL '{"op":"status"}'
python3 scripts/bridge.py --serial SERIAL '{"op":"schedule.add","when":"now","command":{"op":"download","url":"https://example.org/model.gguf","filename":"model.gguf"}}'
python3 scripts/bridge.py --serial SERIAL '{"op":"schedule.list"}'
python3 scripts/bridge.py --serial SERIAL '{"op":"schedule.cancel","uuid":"SCHEDULE-UUID"}'
```

The explicit `RuntimeReceiver` requires `android.permission.DUMP`: adb shell is
authorized, ordinary apps are not. The helper quotes the entire remote argv,
uses per-request UUID receipts and reads them with debug-only `run-as`. Receipts
expire after one day when the next request arrives. No arbitrary shell commands,
SQL, class names as code, or executable downloads are dispatched.

### Schedule suggestions

* `now`: enqueue as soon as JobScheduler permits.
* `19:50`: **one-shot**, next 19:50 in the specified timezone (phone default if omitted).
* `50 19 * * *`: daily 19:50.
* `*/15 9-17 * * 1-5`: every 15 minutes during weekday working hours.
* `0 3 * * 0`: Sunday 03:00; use `"allow_metered":false` for large downloads.

Set `"timezone":"Europe/Stockholm"` explicitly for schedules that should not
follow travel. Five-field cron supports wildcards, numeric lists/ranges/steps,
Sunday 0/7, and cron's day-of-month/day-of-week OR rule. DST is timezone-aware;
cron skips nonexistent minutes and can run twice in repeated hours. `HH:mm`
uses Android Calendar's resolution for ambiguous/nonexistent times.

These are **inexact**, battery-aware jobs, not guaranteed exact alarms. Past-due
work runs once after recovery; missed cron occurrences are coalesced, not replayed.
Cron retains one schedule UUID, with a separate information UUID per occurrence.
Cancellation stops future submissions, **not already-enqueued downloads**.
Only `download` commands are implemented. HTTPS and safe basename destinations
are required; downloads stay in app external files and are never installed or
executed automatically. DownloadManager handles retries/network changes and
continues after bridge process death. Metered and roaming access default off;
`allow_metered:true` is explicit opt-in. Submission is not completion: use the
download class procedure below. `submitting` after a crash is ambiguous and
requires inspection rather than automatic duplicate enqueue. Recurring schedules
can overlap slow downloads; no deduplication/content quota is implemented yet.

### SQLite information, classes and events

Private `databases/bridge.db` contains:

* `information`: UUID, UTC registered datetime, filename, class, title, description.
* `class_data`: `(uuid,class)` key, JSON metadata, FK to the information piece.
* `schedules`: durable schedule definition, timezone, due time and submission state.
* `events`: ordered event IDs, UTC datetime, kind and JSON payload; last 10,000 retained.
* `services` (schema v2): origin/type/UUID metadata and Keystore-encrypted credentials; never returned by inventory APIs.

Operations:

```json
{"op":"inventory.register","information":{"class":"file","filename":"note.txt","title":"A note","description":"Context"}}
{"op":"inventory.list"}
{"op":"class.call","uuid":"INFORMATION-UUID","procedure":"annotate","class":"model","data":{"quantization":"Q4_K_M"}}
{"op":"class.call","uuid":"INFORMATION-UUID","procedure":"describe"}
{"op":"class.call","uuid":"DOWNLOAD-INFORMATION-UUID","procedure":"download.status"}
{"op":"event.list","after":0}
{"op":"event.receive","kind":"external.example","payload":{"source":"trusted-client"}}
```

Initial classes are `file`, `model`, `download`. `annotate` attaches namespaced
metadata classes without changing the UUID; `describe` reads all attached data;
`download.status` dispatches only for an attached download class and queries
DownloadManager (1=pending, 2=running, 4=paused, 8=success, 16=failed). New
executable procedures must be explicitly added to the Kotlin registry, not
downloaded from a class record. Existing UUID registration refuses overwrite.

The service observes validated **default-network** changes (`network.up` and
`network.down`), not mere Wi-Fi association. Initial observation has
`payload.initial:true`; it is not proof of an observed transition. Events are
persisted and network events are also published to authenticated debug clients.
`event.list` provides bounded replay; clients must detect gaps after retention.
External inputs must use `external.*`, so they cannot spoof network events.
Events received while the service is stopped cannot be reconstructed. Down/up
transitions have not been tested by disrupting the live host connection.

Checks:

```sh
JAVA_HOME=/path/to/jdk-21 ANDROID_HOME=/path/to/sdk ./gradlew :app:testDebugUnitTest :app:assembleDebug
python3 scripts/smoke-runtime.py --serial SERIAL
```

The second command deliberately writes synthetic test metadata/events and adds
then cancels future test schedules. It does not toggle radios or send messages.

### Service credentials and login

The bridge accepts a tuple **(URL, API key, service type)** through the typed
`service.put` operation. For example, `falcon.ragbaz.cc` normalizes to the origin
`https://falcon.ragbaz.cc`, with type `falcon`. Initial service metadata has its
own stable UUID; the same normalized URL/type replaces its key rather than
creating a duplicate. URLs must be HTTPS origins on port 443, not paths,
query strings, fragments or embedded usernames/passwords.

Provision from a private local key file (only the filename enters argv):

```sh
python3 scripts/provision-service.py --serial SERIAL \
  --url falcon.ragbaz.cc --type falcon \
  --key-file "$HOME/.config/ragbaz/falcon/api-token" --login
```

Omit `--key-file` for a non-echoing prompt. The equivalent API input is:

```json
{"op":"service.put","url":"falcon.ragbaz.cc","key":"<secret>","type":"falcon"}
```

Send that JSON through `scripts/bridge.py --serial SERIAL --stdin`, **not as a
shell argument**. The helper sends secret-bearing JSON via adb stdin to a mode
0600 app-private request file, broadcasts only its UUID, and removes the file
after use/failure. The receiver consumes/deletes it before storing the key.
No key value is included in receipts, SQLite metadata, inventory or events.

The current debug protocol authenticates/MACs messages but **does not encrypt
them**. Therefore `service.put` is refused on that TCP transport and on ordinary
inline-broadcast requests; the private adb provisioning path is required for
now. Command receipts no longer echo any command payload. Use trusted USB adb
or properly secured wireless debugging, not legacy unauthenticated adb TCP.
Provisioning requires the debug app's `run-as`; release remote provisioning
needs a separately designed encrypted/authenticated transport.

Other operations contain no key and work through the normal authorized APIs:

```json
{"op":"service.list"}
{"op":"service.login","uuid":"SERVICE-UUID"}
{"op":"service.remove","uuid":"SERVICE-UUID"}
```

`service.list` returns only UUID, origin, service type and registration/update
times. There is **no key-export/read endpoint**. `service.remove` removes the
encrypted entry, not any remote service/account data. Secrets live in a
dedicated `services` SQLite table (schema v2; migration preserves previous
inventory/schedules/events), encrypted with AES-256-GCM using an Android
Keystore key. Origin and service type are authenticated as associated data.
The master key is non-exportable through the application API; hardware backing
depends on the phone. Encryption is tested for tampering, wrong keys, origin
swaps and fresh nonces. Backup is disabled. Reinstallation, key invalidation or
lost app data can require re-provisioning; ciphertext copied to another device
is not a usable credential backup.

Background operation deliberately does not require a fresh biometric/unlock
prompt per API call. This protects stored files, **not** a compromised running
app, root or a trusted debugger; the current APK is debuggable. Plaintext exists
briefly in memory and the private staging file during provisioning. Temporary
byte buffers are cleared where practical, but JVM Strings cannot be securely
erased. Never place credentials in the generic information/class metadata store.

The first login adapter is **Falcon bearer authentication**: it calls the stored
origin's `/api/v0/` over normal certificate-validated HTTPS, with
`Authorization: Bearer <stored key>`, and checks HTTP 200 plus Falcon's service
identifier. Redirects are refused (no key forwarding); response size and time
are bounded. Results expose only UUID/type, HTTP status and authenticated/error
state, never raw response bodies or exception text. Other service types can
already store keys, but login reports an unsupported adapter until implemented.
OAuth/browser login, refresh tokens, cookies and arbitrary authenticated file
operations are **not** implemented by this first credential-store slice.

Tests:

```sh
python3 -m unittest discover -s scripts -p test_bridge.py
JAVA_HOME=/path/to/jdk-21 ANDROID_HOME=/path/to/sdk ./gradlew :app:testDebugUnitTest
```

### Local LLM integration direction

Prefer a native Android `llama.cpp` runtime for an unrooted arm64 phone. Official
Ollama Linux arm64 archives require a compatible **glibc Linux userspace**;
they are not native Android/Bionic APKs. A Termux/proot Debian setup is an
alternative, with overhead and additional lifecycle work. Do not run the Linux
installer as though Android were a systemd host. Upstream:
[llama.cpp Android docs](https://github.com/ggml-org/llama.cpp/blob/master/docs/android.md),
[Ollama releases](https://github.com/ollama/ollama/releases).

Recommended next bounded slice (design, **not implemented bridge operations**):

1. Own an NDK/JNI engine inside the foreground service; expose allowlisted
   `model.load(uuid)`, `model.unload`, `model.status`, `llm.chat`, `llm.cancel`.
   Resolve only verified inventory files; one loaded model and bounded queue/context.
2. Start small: 1.5B Q4_K_M, 1–2K context, four CPU threads. Measure temperature,
   memory and battery; unload on memory/thermal pressure and idle timeout.
3. If keeping an external server, bind `127.0.0.1` only, require a per-pair API
   key, and never expose unauthenticated Ollama/llama-server to tethering clients.
   Android app SELinux cannot simply execute adb's `/data/local/tmp` programs;
   the tested adb-launched CLI is not app-owned lifecycle integration.
4. Use an explicit backend policy: `local_only` (default), `online_only`, or
   `prefer_local` with **separate consent** for cloud fallback. A network.up event
   changes availability, not permission to send prompts. Never silently retry
   sensitive input online. Keep API keys in Keystore-backed private storage.
5. Normalize local/Ollama/OpenAI-compatible replies at the bridge boundary and
   audit backend/model, latency and errors without logging prompts by default.
   For Ollama, `keep_alive:0` unloads after a request; native JNI should release
   context/model handles explicitly.

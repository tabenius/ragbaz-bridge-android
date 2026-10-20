# ragbaz-bridge-android

Android bridge for remote-android. Exposes a broadcast for SMS, a debug JSON-lines link (Indra), an autonomous foreground service runtime, encrypted service credentials, phone identity, an internal loopback MCP server, Falcon integration (login/sync/services), and a versioned plugin catalog sync.

## Build (debug)
- Requires Android SDK (`ANDROID_HOME` or `$HOME/Android/Sdk`), Gradle 8.7, JDK 17 or 21. JDK 25 is not compatible. Kotlin/Java bytecode targets remain 17.
- `JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ANDROID_HOME=/srv/users/xyzzy/Android/Sdk ./gradlew :app:assembleDebug`
- APK: `app/build/outputs/apk/debug/app-debug.apk`

## Install
```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Call-history read permission
Declare `android.permission.READ_CALL_LOG`. For sideloaded debug builds, grant explicitly:
```sh
adb -s SERIAL shell pm grant com.ragbaz.bridge android.permission.READ_CALL_LOG
```
Restricted permission; device policy may deny. Declaring/granting does not add a call-history API or make the app default dialer.

## OSHI and dependency inventories (SBOM)
Uses `com.github.oshi:oshi-core:6.9.3`, JNA/JNA-platform `5.18.1`. Generate resolved CycloneDX 1.6 inventories:
```sh
JAVA_HOME=/path/to/jdk-17-or-21 ANDROID_HOME=/path/to/Android/Sdk ./gradlew sbom
python3 scripts/verify_sbom.py
```
- `sbom/build.cdx.json`: buildscript/plugins, compile classpath, Kotlin compiler/plugins/AP, Gradle/JDK/SDK.
- `sbom/runtime.cdx.json`: runtime classpath + Android min/target API. Regenerate on dependency/tool/APK changes.

## Usage (send SMS)
```sh
adb shell am broadcast -a com.ragbaz.bridge.SEND_SMS --es to "+46762868969" --es body "hello" [--ei slot 0]
```
Receipt: `/data/local/tmp/ragbaz-bridge-last.json` and app external/filesDir/bridge-last.json

## Indra debug link
Foreground service exposes authenticated JSON-lines on `127.0.0.1:8769` (mutual nonce-based HMAC-SHA256). Provision key via `python3 -m debug.pair` (uses adb run-as), forward with `adb forward tcp:8769 tcp:8769`, connect with `python3 -m debug` from Indra. No unauthenticated fallback; frames MAC/session protected. Key stored only in private `files/indra-debug.key`. Release APKs do not open the debug listener.

## Autonomous runtime
Foreground service starts on boot (after first unlock) and package replacement; persists JobScheduler work. Android 15+ may need different lifecycle for `dataSync`. Fresh install requires one user launch. Force-stop/battery restrictions can prevent startup.

Typed operations via debug link or helper:
```sh
python3 scripts/bridge.py --serial SERIAL '{"op":"status"}'
python3 scripts/bridge.py --serial SERIAL '{"op":"schedule.add","when":"now","command":{"op":"download","url":"https://example.org/model.gguf","filename":"model.gguf"}}'
python3 scripts/bridge.py --serial SERIAL '{"op":"schedule.list"}'
python3 scripts/bridge.py --serial SERIAL '{"op":"schedule.cancel","uuid":"SCHEDULE-UUID"}'
```
`RuntimeReceiver` requires `android.permission.DUMP` (adb only). Receipts expire after 1 day; no arbitrary shell/SQL/class execution.

### Schedules
`now`, `HH:mm` (next occurrence in timezone), or 5-field cron. DST/timezone-aware; past-due runs once; missed cron coalesced. Battery-aware/inexact. Only `download` implemented (HTTPS + safe basename, app external files). Cancellation stops future submissions, not already-enqueued downloads. DownloadManager handles retries/network changes. `allow_metered` default false (explicit opt-in).

### SQLite (information/classes/events/schedules/services)
Schema v2 includes `services` (Keystore-encrypted credentials). Operations: `inventory.*`, `class.call` (`file`/`model`/`download`; `download.status` queries DownloadManager), `event.list/receive`, schedules. External events must use `external.*` prefix. Network events published to authenticated debug clients.

Tests: `python3 -m unittest discover -s scripts -p test_bridge.py`, `JAVA_HOME=/path/to/jdk-21 ANDROID_HOME=/path/to/sdk ./gradlew :app:testDebugUnitTest`.

## Service credentials and login (Falcon)
Store (URL, API key, service type) via `service.put`. URLs normalized to HTTPS origin (no paths/queries/fragments/userinfo). Provisioning **must** use the private adb path (secret in run-as file, consumed before storage). Debug TCP/broadcast inline are refused for `service.put`. Keys encrypted with AES-256-GCM in Android Keystore (AAD = origin/type), non-exportable; backup disabled. 

Falcon adapter: `service.login` calls stored origin `/api/v0/` with `Authorization: Bearer <key>`, checks HTTP 200 and Falcon service identifier, refuses redirects, bounds response/time; results redacted (no bodies/exceptions). 
Operations: `service.put`, `service.list` (UUID/origin/type/times only), `service.login`, `service.remove`. No key export endpoint.

Provision example:
```sh
python3 scripts/provision-service.py --serial SERIAL \
  --url falcon.ragbaz.cc --type falcon \
  --key-file "$HOME/.config/ragbaz/falcon/api-token" --login
```

## Phone identity, internal MCP, Falcon sync
- `phone.identity`: random UUID in SharedPreferences (survives updates, not reinstall/data clear). Not IMEI/serial/Android ID.
- Every Falcon request includes `X-Falcon-Phone-Id` (login/catalog/services). Response must echo matching identity if present.
- Internal MCP server on `127.0.0.1:8770/mcp` (Streamable-HTTP JSON 2025-06-18, tools only). Auth required via per-install 64-hex bearer token in private `files/mcp-token` (separate from Falcon key). Loopback-only, no SSE/resources/prompts, small caps/queues/timeouts. Use `Accept: application/json, text/event-stream`. Reach via adb forward.

**Tool catalog (13 tools):**
- `phone.identity`, `phone.status`, `phone.capabilities` (availability+granted for MICROPHONE/CAMERA/STORAGE/NETWORK; STORAGE.scope=app-private; never grants OS permissions)
- `inventory.list`, `inventory.describe(uuid)`
- `event.list(after)`
- `schedule.list`
- `service.list` (redacted)
- `falcon.services` (discover enabled services for phone)
- `falcon.sync` (publish tool catalog to configured Falcon origins)
- `plugins.list`, `plugins.sync(d, cursor)` (incremental/delta sync from Falcon catalog)
- `plugins.version(plugin_id, selector)` (request `latest`, `latest-1`, `latest-2`, or exact version; uses retained-3 cache)
- `falcon_get_plugin_version` is exposed via Falcon MCP; bridge exposes `plugins.version` locally.

Notes: `tools/list` mirrors schemas published to Falcon. Catalog publication sends only phone ID and tool schemas (no inventory/keys/messages/contacts). Falcon grants do not auto-create phone MCP tools. Verified with official MCP SDK 1.32.1 (init/all tools/ping; invalid token/Origin/Host/version rejected). 

## Plugin catalog sync (bridge)
- Store schema v4: `plugin_versions`, `latest_version`, `last_version_updated_datetime` (plus plugin catalog state). Key replacement (`service.put` for same service/type) clears that service’s plugin cache/watermark.
- `plugins.sync(d, cursor)`: fetch pages from Falcon (max 100). Monotonic watermark advancement; `d=0` triggers full sync/wipe. Bridge advances watermark only on final page. Handles revocation markers (`deleted`/`revoked`) from `falcon_plugin_deliveries`. Locked/revoked plugins removed from cache; unlocked plugins cached per retained policy.
- `plugins.version(plugin_id, selector)`: resolves via cache/requests; honors `latest/latest-1/latest-2/exact`. Dependencies/capabilities recorded in manifest (client-enforced). Artifacts retrieved as served by Falcon (metadata-only catalog in this phase; no download/install/execute of plugin code yet).
- `phone.capabilities` reports availability+granted status for `MICROPHONE`, `CAMERA`, `STORAGE`, `NETWORK` (never grants OS permissions). 

## Local LLM integration (direction)
Prefer native `llama.cpp` (NDK/JNI) for arm64. Ollama Linux arm64 requires glibc (not native Android/Bionic). Design direction: allowlisted ops (`model.load/unload/status`, `llm.chat`, `llm.cancel`), single model, bounded queue/context, small Q4 start, unload on pressure/idle, Keystore keys, backend policy (`local_only` default), normalize outputs, audit without prompt logging. Not implemented.

## Tests
```sh
python3 -m unittest discover -s scripts -p test_bridge.py
JAVA_HOME=/path/to/jdk-21 ANDROID_HOME=/path/to/sdk ./gradlew :app:testDebugUnitTest :app:assembleDebug
```
SBOM: `./gradlew sbom` and `python3 scripts/verify_sbom.py`.

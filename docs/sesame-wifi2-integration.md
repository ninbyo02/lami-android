# SESAME / WiFi Module 2 integration

## Scope

LAMI connects to the official CANDY HOUSE SESAME OS3 Web API from the Android app.
The first version supports one registered lock, manual status updates, explicit lock,
and explicit unlock after Android device authentication. It does not require a running
language model or a separate home server.

This implementation was prepared against `main` at
`7d55ce0d44f0d94f9b4fc389b84ae1313c23dc83` on 2026-12-14.
The user's bridge was identified as WiFi Module 2. The lock body model and real
account connectivity still require confirmation in the official app.

## Setup and use

1. Pair the lock and WiFi Module 2 in the official SESAME app and confirm the official
   app can reach the intended lock remotely.
2. In LAMI, open **Settings → セサミの鍵**.
3. Enter a display name, the **lock body's UUID**, and the CANDY HOUSE API key.
   The WiFi Module 2 identifier is not the lock UUID.
4. Optionally enter the lock's 32-hex-digit secret key. Without a secret key, this
   registration is read-only.
5. Save, then use **状態を更新** to fetch the cloud state.
6. **施錠** opens a confirmation naming the target lock. **本人確認して解錠**
   opens the same explicit confirmation and then Android strong biometric or
   device PIN/password/pattern authentication.

The setting screen links to the [official Web API guide](https://candy-house.github.io/API_document/ja/SesameOS3/webapi).
Enter credentials only in the native setting fields. They are not needed in chat.

For the same UUID, leaving either credential field empty preserves its stored value.
Changing the UUID requires entering an API key again and does not reuse the previous
device's secret. To downgrade an existing registration to read-only, remove that
registration and register it again without a secret key.

**登録を解除** removes LAMI's local configuration; it does not delete the lock from
the official account or send any lock command. If the stored configuration cannot be
read, the editor offers **保存した設定を解除してやり直す** with a separate confirmation.

## Chat entry points

The normal text composer recognizes a small, explicit set of requests and opens the
same native panel before model execution. For example:

| Request | Behavior |
| --- | --- |
| セサミ | Open the panel; no network request |
| セサミの設定 | Open the panel |
| 玄関の鍵の状態を教えて | Fetch status and show the panel |
| セサミの電池残量を教えて | Fetch status and show the panel |
| 玄関の鍵を閉めて | Open lock confirmation |
| 玄関の鍵を開けて | Open unlock confirmation; authenticate before sending |

The actual configured display name is shown before a command can be sent. This
version has only one registration. A request explicitly naming 玄関 is only prepared
when the registration name is exactly 玄関. Otherwise, the panel explains the mismatch
and requires the user to choose an operation manually for the displayed lock.
Quoted requests, negatives, future schedules, and compound commands do not enter this
direct path. Arbitrary model output cannot invoke SESAME. Text requests containing
images/attachments and web-search mode continue through their existing routes.
Normal microphone transcription uses the text-composer path; dedicated live
conversation tool dispatch and hands-free unlock are not implemented.

The chat history records only that the panel opened. State and operation results are
displayed in the native panel, not persisted as authoritative status messages.

## State and completion semantics

The panel displays lock position, battery percentage/voltage when available, optional
WiFi connection status, the timestamp supplied by the cloud, and LAMI's receive time.

- Lock state is separate from whether the door is open or closed. No door sensor is
  inferred from the lock position.
- A fresh HTTP response does not make an old cloud observation current. Missing,
  stale, or future observation timestamps cannot establish operation completion.
- An observation is fresh for at most 60 seconds. The display clock changes freshness
  without polling the network. Reopening the panel clears the cached observation, so an
  earlier unknown result cannot turn into an apparently confirmed state on reopen.
- Missing `wm2State` is unknown, not evidence of a connected bridge. An explicit
  `false` blocks commands.
- A successful pre-command GET is required. An old cloud observation by itself does
  not prevent an explicitly confirmed command. A fresh observation already matching
  the requested position can avoid an unnecessary POST.
- HTTP 2xx for a command means request acknowledgement. LAMI checks status separately,
  up to three GET attempts within six seconds.
- Completion requires the requested position, current timestamps, an observation at
  or after the command's second, and a receive time after dispatch. This confirms the
  observed position, not which actor caused it.
- Timeout, transport failure, cancellation after dispatch, or unconfirmed readback
  remains an unknown result. LAMI never automatically resends the command.

## Operation and credential boundaries

`SesameController` binds each confirmation to a random one-use ID, the exact action,
the full current configuration, a registration revision, and a 60-second monotonic
deadline. Concurrent operations are rejected instead of queued. Authentication
failure, cancellation, changed credentials, expiry, and screen disposal revoke the
confirmation. There is no persisted command queue or process-restart replay.

Backgrounding while confirming or operating cancels the panel, except for the OS
authentication flow, which must return to a resumed Activity before it can continue.
An idle setup form is retained in memory while the user visits the official app to
copy registration values. No command is resumed on returning to that form.

Configuration is encrypted with AES-256-GCM using an Android Keystore key and written
atomically under `noBackupFilesDir`. Secret fields are masked, not prefilled or saved
with Compose state restoration, and the dialog uses `SecureOn`. Network errors and
controller messages discard response bodies and exception causes. Credentials are
not included in public controller state, model prompts, or chat messages.

## API details

Only the fixed HTTPS host `app.candyhouse.co` is used.

- GET `/api/sesame2/{lockUUID}` with `x-api-key`.
- POST `/api/sesame2/{lockUUID}/cmd` with command 82 (lock) or 83 (unlock).
- No toggle, restart, device-management, bulk, or unattended automation endpoint.
- AES-CMAC signs bytes 1–3 of the 4-byte little-endian Unix-seconds value. The official
  example time `1621854456` becomes signing input `88ab60`. The REST request uses
  the full 16-byte MAC, expressed as 32 hex digits.
- The fixed history marker is `LAMI` (Base64 `TEFNSQ==`).
- Network retries and redirects are disabled. The POST request body is also marked
  one-shot to prevent OkHttp follow-ups from replaying it.
- Status JSON is bounded to 64 KiB and parsed with type checks. Timestamp examples in
  the official guide use seconds despite a millisecond label; this client accepts
  integral seconds or milliseconds without replacing them with the receive time.

References:
[official Web API](https://candy-house.github.io/API_document/ja/SesameOS3/webapi),
[RFC 4493](https://www.rfc-editor.org/rfc/rfc4493),
[Android BiometricPrompt](https://developer.android.com/reference/android/hardware/biometrics/BiometricPrompt),
[Android Keystore](https://developer.android.com/privacy-and-security/keystore).

## Validation

The SESAME tests use public cryptographic vectors, fake HTTP calls, fake clocks,
in-memory stores, and a Robolectric file-store fixture with an injected AES-GCM cipher.
They do not use a real API key, contact CANDY HOUSE, or operate a lock.

Targeted host test command:

```sh
./gradlew --no-daemon --max-workers=2 \
  -Dorg.gradle.jvmargs="-Xmx4096m -XX:MaxMetaspaceSize=1024m -Dfile.encoding=UTF-8" \
  -Pkotlin.compiler.execution.strategy=in-process \
  -Plami.allowMissingQairt244Jni=true \
  :app:testStandardDebugUnitTest --tests 'io.github.ninbyo02.lami.sesame.*'
```

### Host validation results

The complete Standard Debug unit suite, lint, app APK, and GenieX engine APK builds
completed successfully with Java 21, two Gradle workers, and an 8 GiB Gradle heap.

| Check | Result |
| --- | --- |
| Full app unit suite | 4,663 tests: 4,657 passed, 6 skipped, 0 failures/errors |
| SESAME tests (six classes) | 71 passed, 0 skipped/failures/errors |
| Standard Debug lint | 0 errors; project-wide warnings/hints remain |
| Standard Debug app APK | Built successfully |
| GenieX engine Debug APK | Built successfully |
| Real SESAME API / phone / physical lock | Not exercised |

Lint reports `GetInstance` for the AES/ECB primitive inside RFC 4493 CMAC. That
single-block primitive is used only to compute the protocol MAC; stored credentials
use AES-GCM. The cryptographic tests include the RFC's published CMAC vectors.

The combined validation used `-Plami.allowMissingQairt244Jni=true` and the tasks
`:app:testStandardDebugUnitTest :app:lintStandardDebug :app:assembleStandardDebug
:geniex-engine:assembleDebug`. It does not validate a complete NPU distribution.

Physical lock behavior, the user's actual API permissions, Android Keystore hardware
behavior, and device biometric/PIN lifecycle behavior are not established by host
unit tests. A supervised device check remains a separate step.

## Not included in this version

Multiple locks, BLE/local offline operation, automatic arrival/departure actions,
scheduled or autonomous unlocking, background status polling, widgets, official
SESAME MCP integration, and live-conversation tool execution are outside this first
implementation. Remote operation depends on the official cloud API and the user's
network/bridge setup.

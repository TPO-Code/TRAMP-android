# Device handle lifecycle repair — 2026-12-14

## Cause and corrected behaviour

P45 Controller reproduced `STALE_SESSION: handle is closed` when switching away from and back to an endpoint after closing its logical device object. `TrampDevice.closeInternal()` sent `handle.close` and removed the local object, but the client retained the endpoint's cached server handle ID. A new object therefore sent requests using that terminal server handle. The local object also remained in the device cache until the remote close finished, allowing concurrent `device(id)` calls to receive an already-closing object.

The client now caches server registrations by owning `TrampDevice`, with the owning `ProtocolConnection` recorded alongside the ID. Close first marks the object terminal, then atomically detaches only that object's cached registration and device-cache entry before best-effort remote cleanup. Cleanup uses the captured registration's original connection. Delayed old cleanup cannot invalidate a replacement object or send a close to a new session, even if server handle IDs repeat between sessions.

Registration and detachment share the existing handle-registration lock. The closed check is repeated before registering, so an operation racing close cannot register a new handle after detachment. Close collects an already-running registration before it returns. Existing cached handles retain their fast lookup and do not wait for registration IPC for unrelated endpoints. Callback and native MIDI behaviour are unchanged.

`close()` remains terminal and idempotent. A later `client.device(id)` creates a fresh logical object without IPC or hardware acquisition; the next requested operation registers the fresh server handle. `disconnect()` continues to release access while preserving the same reusable object and registration. Failed remote close still invalidates local state; server-side lease/session cleanup remains the fallback for resources whose release cannot be confirmed. No MIDI write is retried.

The strict test server now retires closed registrations and rejects operations using them rather than silently accepting an unknown handle. This exposed the original bug without Android or physical MIDI.

## Automated verification

Before the production fix, the five initial lifecycle tests produced three failures: close/reopen reused a stale handle, failed remote close reused the old registration, and a delayed close returned the terminal object as its own replacement.

The completed suite has 52 passing JVM tests, including eight lifecycle regressions:

- Close and reopen with fresh read/write access, old resource release and another endpoint remaining unaffected.
- Unused logical close performs no server operation.
- Failed remote close still invalidates the cached registration.
- Disconnect retains the reusable object and server handle.
- Close during an in-flight registration collects that registration without leaking it.
- Closed objects remain terminal across control-session recovery.
- A delayed close cannot remove or close its replacement.
- Delayed cleanup across two control sessions cannot touch the new session, including reused `handle-1` IDs.

Executed independently in this repository, with Android SDK platform 36:

```sh
ANDROID_HOME=/home/aceofjohn/.local/share/crone/toolchains/android-sdk ./gradlew \
  :lib:testDebugUnitTest :lib:assembleDebug :lib:lintDebug
```

Build and lint passed; lint reports zero errors and two existing dependency/toolchain warnings. No protocol/API contract revision or server change is needed: this restores the existing close/disconnect contract.

## Independent consumer and phone verification

Copied the independently built AAR into P45 Controller's existing vendored file, using the documented temporary development distribution procedure. No build/runtime dependency on sibling source trees was added. The filename/version remains `tramp-android-0.3.0-dev.aar` / module 0.3.0, specification 0.6.0, wire 1.0. No release was published.

- AAR SHA-256: `4463d7b1b04debdc57e0bc6111c6a8a9ea4d505763dc021007f3bc273aaf50de`.
- P45 now closes the previous logical device after its existing safe routing/resource cleanup, then obtains a fresh object for the selected endpoint. The earlier disconnect-only switching workaround has been removed from these paths.
- P45 assembleDebug, testDebugUnitTest (65 tests), lintDebug and assembleDebugAndroidTest passed.
- Emulator DeviceChoicesTest, StudioUiTest and PresetStorageTest passed (13 tests).
- Installed both updated APKs on Samsung SM_G996U1 (`10.94.40.84:5555`). Three focused instrumentation tests passed: five real Binder close/reopen cycles on WIDI Uhost with fresh native read leases and zero remaining read leases after each close; reselection during active routing with a fresh stream and preserved settings; remembered automatic reconnection after process restart.
- The five-cycle direct diagnostic sent no MIDI writes. No new audible, latency, multi-device or device-power-cycle claim is made.
- Installed P45 APK: `app/build/outputs/apk/debug/app-debug.apk`, SHA-256 `abc7bef823b4a6c90a5934fce485a9b15ab012776a811e3c5b85a1074c5bb445`.

TRAMP Server, desktop clients and consumer musical processing are unchanged. No commits, pushes, tags or publication.

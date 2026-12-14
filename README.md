# TRAMP-android

A reusable Kotlin Android library for applications that use **TRAMP** (Transport-independent
Remote Android MIDI Proxy) on the same phone. It binds to the local TRAMP server over its
documented Binder interface and exposes devices, leases, reads, subscriptions and writes.

The library never touches MIDI or Bluetooth hardware: the server is the only component that opens
native devices. It is not a server, not a companion app and not an instrument application.

- **Protocol specification:** revision **0.6.0**, wire protocol **1.0** (canonical source:
  `TRAMP-Server/docs/protocol.md`). The revision is recorded in `dev.tramp.protocol.Protocol`
  and exposed as `Tramp.SPEC_REVISION`.
- **IPC:** `dev.tramp.server.ITrampService`, bound at `dev.tramp.service.TrampService` (the
  component name is configurable through `IpcTransportConfig`).
- **Consumable as:** an AAR (`lib/build/outputs/aar/tramp-android-debug.aar`); the library version
  is `0.3.0` (`group = dev.tramp`), matching the 0.6.0 protocol specification it implements.

## Build and test

```sh
./gradlew :lib:assembleDebug :lib:testDebugUnitTest
```

Requirements: a JDK from 17 to 25 for the Gradle build (verified with JDK 25) and Android SDK
platform 36. The module uses AGP 9.3.0's built-in Kotlin support; adding
`org.jetbrains.kotlin.android` would break the build.

The wrapper pins Gradle 9.8.2, which starts on JDK 17 through 27: the same wrapper works with a
17–25 system JDK and with a newer one (verified with JDK 25 and JDK 27).

## Consuming the AAR

Copy the AAR into the application's `libs/` directory and declare:

```kotlin
dependencies {
    implementation(files("libs/tramp-android-debug.aar"))
}
```

The library declares the `dev.tramp.permission.USE_TRAMP` permission and ships the AIDL
interfaces it needs. Applications signed with the server's certificate are authorized
automatically; other applications must declare `dev.tramp.permission.USE_TRAMP` in their
manifest and be allowed in the server activity's *Authorized local applications* list.

## Minimal example

```kotlin
import dev.tramp.android.MidiEvent
import dev.tramp.android.MidiListener
import dev.tramp.android.MidiPayload
import dev.tramp.android.Tramp
import dev.tramp.android.TrampException
import dev.tramp.protocol.Format
import dev.tramp.protocol.PortDirection

val client = Tramp.client(context)          // nothing happens yet
try {
    client.connect()                        // binds and negotiates
    val devices = client.devices()          // discovery only: no device is opened
    val device = client.device(devices.first().id)

    val metadata = device.metadata()        // format, protocol, ports
    val input = metadata.ports?.firstOrNull { it.direction == PortDirection.INPUT }
    val output = metadata.ports?.firstOrNull { it.direction == PortDirection.OUTPUT }

    if (input != null) {
        val payload = if (metadata.format == Format.UMP) {
            MidiPayload.Words(intArrayOf(0x20903C64, 0))
        } else {
            MidiPayload.Bytes(byteArrayOf(0x90.toByte(), 0x3C, 0x64))
        }
        val receipt = device.write(input.id, payload)    // accepted, not yet delivered
        val outcome = receipt.await(5_000)               // terminal state
    }

    if (output != null) {
        val subscription = device.subscribe(output.id, object : MidiListener {
            override fun onEvent(event: MidiEvent) { /* event.payload, event.timestampNs */ }
            override fun onError(error: TrampException) { /* structured failure */ }
            override fun onClosed(reason: String) { /* expired, stopped or disconnected */ }
        })
        subscription.close()
    }

    device.close()                          // releases this client's access; terminal
} finally {
    client.close()                          // unbinds and cancels workers
}
```

All blocking calls have `...Async` companions and throw `IllegalStateException` when invoked on
the Android main thread. Callbacks run on the library's own worker threads, never on the Binder
thread and never under an internal lock.

## Lifecycle without polling

`client.monitorDevices { event -> ... }` returns a `DeviceSnapshot` (complete initial list,
revision and `Closeable` subscription) and then reports `DISCOVERED`, `UPDATED` (with the changed
categories) and `REMOVED` in event order. `client.watchDeviceEvents` observes later changes
without a snapshot. A removed device leaves existing `TrampDevice` handles valid; operations
report the server's unavailable/unknown error until it reappears.

`client.watchConnection { event -> ... }` reports `CONNECTING`, `CONNECTED`, `RECONNECTING`,
`FAILED`, `SERVER_UNAVAILABLE`, `AUTHORIZATION_REQUIRED`, `LOST`, `DISCONNECTED` and `CLOSED`, with
`reasonCode`, message, server id/name, attempt, transport and an `expected` flag. The initial state
is delivered synchronously; later callbacks run on the client event thread. Unexpected loss is
detected by the protocol heartbeat deadline even when no MIDI data flows.

`ClientConfig.lifecycle` controls maintenance. `LifecyclePolicy(autoReconnect = true, ...)`
enables bounded automatic local Binder recovery: the client handles `onBindingDied`,
`onNullBinding`, `onServiceDisconnected` and a refused send, backs off exponentially, creates a
fresh session, repeats `hello`, refreshes the device and identity snapshots, and only then reports
`CONNECTED`. `disconnect()` is non-terminal and cancels recovery; `close()` is terminal. Recovery
never acquires a MIDI port, restores a stream or lease, replays a write or resumes managed mode.

`SERVER_UNAVAILABLE` is the accurate failure for a server that is stopped or disabled. Binding never
starts or enables it.

## Persistent identities and resolution

`DeviceInfo.id` is the current endpoint; `DeviceInfo.identity?.key` is the persistent hardware
identity (for example `usb:0499:160f`). Applications persist `(serverId, identityKey)`, never an
endpoint id.

```kotlin
val records = client.identities()                 // remembered + observed, no hardware opened
val resolution = client.resolve("usb:0499:160f")  // RESOLVED / AMBIGUOUS / UNAVAILABLE
when (resolution.state) {
    ResolutionState.RESOLVED -> resolution.endpoint?.let { endpoint -> /* one instrument */ }
    // Several identical instruments: choose one of resolution.endpoints; never merged.
    ResolutionState.AMBIGUOUS -> showChooser(resolution.endpoints)
    // Remembered but not connected: keep configuration, offer recovery.
    ResolutionState.UNAVAILABLE -> showUnavailable()
}
client.rememberIdentity("usb:0499:160f")
client.forgetIdentity("usb:0499:160f")
```

`client.instrument(identityKey)` returns a `TrampInstrument`: an identity-scoped logical handle that
resolves the current endpoint, selects the sole input/output port automatically when only one exists,
remembers an explicit endpoint/port choice while it stays valid, and never silently retargets a
connected handle. Resolution and port selection claim no hardware; `connect()` does.

## Device close and replacement

`device.close()` is terminal and idempotent. A later `client.device(id)` creates a fresh logical
object, without opening hardware. Its next operation registers a fresh server handle; it cannot
reuse the closed handle's ID. `disconnect()` instead releases access while leaving the same
object reusable. Closing one device does not invalidate another endpoint or a replacement object.
Cached server handles belong to the owning device object and control session, so delayed old
cleanup cannot close a replacement. See [the lifecycle regression and verification](docs/device-handle-lifecycle.md).

## Behaviour you can rely on

- **Handles are logical.** `client.device(id)` performs no IPC and claims no hardware. Access is
  requested by `connect`, `read`, `subscribe` and `write`; an expired lease is reacquired on
  demand, and an explicitly closed handle is terminal.
- **Independent readers.** Every poll or subscription has its own bounded queue. A slow consumer
  overflows its own queue and is told `BUFFER_OVERFLOW`; other readers are unaffected.
- **Writes are never replayed.** Acceptance is not delivery. `WriteReceipt.await()` returns
  `SUBMITTED`, `FAILED`, `CANCELLED` or `UNCERTAIN`; a broken connection yields `UNCERTAIN`.
- **No hidden reconnection.** A handle survives a reconnect and reacquires access on its next
  operation; the library does not reconnect hardware or the server on its own.
- **Heartbeats renew listening only.** Active read streams renew their read leases; an idle write
  lease expires as the protocol specifies.
- **Both MIDI formats.** Byte streams and UMP words are distinct typed payloads; payloads larger
  than the negotiated chunk size are staged automatically.

## Testing

```sh
./gradlew :lib:testDebugUnitTest
```

`lib/src/test` runs on the JVM against a scripted server-side implementation of the protocol
(`FakeServer`) plus the shared conformance fixtures. 52 tests cover device close/replacement (including failed/delayed close and concurrent registration), negotiation, discovery,
handle creation, leases, byte and UMP reads, independent readers, overflow, immediate/UMP/staged
writes, uncertain writes, error mapping, subscriptions, lease expiry, clock sync and reconnection.
The Binder transport itself needs an Android device and is not exercised by these tests; the
end-to-end verification in this workspace used the server's network transport with the desktop
client.

## Project layout

| Path | Contents |
| --- | --- |
| `lib/src/main/java/dev/tramp/protocol` | Protocol copy (strict JSON, wire codec, MIDI validation) |
| `lib/src/main/java/dev/tramp/android/Tramp.kt` | Entry point and constants |
| `lib/src/main/java/dev/tramp/android/TrampClient.kt` | Connection, requests, events, discovery |
| `lib/src/main/java/dev/tramp/android/TrampDevice.kt` | Device handle, streams, writes, subscriptions |
| `lib/src/main/java/dev/tramp/android/ProtocolConnection.kt` | Request correlation, heartbeat, dispatch |
| `lib/src/main/java/dev/tramp/android/Transport.kt` | `TrampTransport` interface and the Binder implementation |
| `lib/src/main/aidl/dev/tramp/server` | AIDL interfaces (versioned copy, no server source dependency) |
| `lib/src/test/java/dev/tramp/...` | Conformance and client behaviour tests |

## Known limitations

- No `snapshot()`: the protocol revision does not define an observed-state snapshot.
- One client connection per `TrampClient`; no automatic reconnect.
- The AAR is a debug variant; publish a release variant for distribution.
- No physical MIDI hardware has been used to verify the library end to end.

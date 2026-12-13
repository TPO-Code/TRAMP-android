# TRAMP-android — Agent instructions

Read the workspace-level `AGENTS.md` before changing this project. This repository provides a reusable Android client library for applications communicating with TRAMP-Server on the same Android device. It is not the server, a companion app or a MIDI instrument application.

## Deliverable and boundaries

- Implement an idiomatic Kotlin Android library, packaged as an independently consumable AAR. Provide a documented public API usable from Android applications; preserve reasonable Java interoperability where practical.
- Communicate with the local server through its documented Android IPC interface (AIDL/Binder is the intended initial approach). No direct use of native MIDI or Bluetooth APIs to discover, open or claim hardware on behalf of the application. No fallback that silently bypasses TRAMP.
- The library must not embed a second proxy server, manage a physical MIDI device, scan BLE, request unrelated hardware permissions, maintain per-application device configuration or depend on any specific instrument or consumer app.
- Do not depend on `TRAMP-Server` source files or APK internals at build/runtime beyond the documented public service/IPC contract. Package any necessary IPC definitions in a versioned, independently buildable manner.

## Public API and behaviour

Provide a client/session interface for binding to the service, querying capabilities and protocol compatibility, listing known/discoverable devices, observing status changes and constructing a logical device handle by identifier. A missing or stopped server must produce a documented failure, not a hang or silent fallback.

The device handle exposes metadata/status and selected ports, plus the shared `connect`, `disconnect`, `read`, `subscribe`, `write` and `close` semantics. Include the documented optional observed-state snapshot only if supported. Application code chooses the device, ports, protocol-aware MIDI data and access direction. Constructing a handle does not open native hardware.

- Support byte-stream MIDI and UMP as distinct, typed payload formats, with timestamps and port identity. Preserve full message contents, including system messages and SysEx. The consuming application is expected to inspect metadata and adapt to MIDI 1.0 and MIDI 2.0. No silent conversion, guessed protocol or channel remapping.
- Reflect device-relative port directions and per-port availability/ownership accurately. Keep native device state separate from this client's lease state.
- `connect` and actual read/write/subscription operations request only the necessary access. Expired but open handles can acquire access on a later operation. No automatic hardware connection or reconnection in the background.
- Maintain heartbeats for explicit active listening sessions as required by the protocol. Do not renew idle write leases merely because the library is bound or a handle exists.
- Provide independent incoming buffers/subscriptions with documented ordering, overflow and cancellation behaviour. Do not invoke user callbacks while holding internal state locks. Do not block Android's main thread on IPC, discovery, I/O or reconnect attempts.
- Report structured errors, including service unavailable, version mismatch, external device busy, device unavailable, unsupported format, permission denied, timeout, session expiry and transport failure. Preserve uncertain-write outcomes; do not silently resend MIDI after a lost response.

## Lifecycle

Use explicit `close()` and Kotlin/Java `Closeable` or equivalent lifecycle support. Release a device's sessions and subscriptions when closed; `disconnect()` releases access without making an otherwise open handle unusable. Close must be idempotent. Close/unbind the client and cancel internal workers when no longer required. Do not rely on garbage collection or an Android Activity's destructor for deterministic cleanup.

Handle Binder death, service restart and client cancellation. Invalidate stale sessions and notify applications without silently reconnecting hardware. Restore the logical server connection only on explicit client action or demand from an operation; acquiring a physical device remains demand-driven. Server leases are the final safeguard against client process death.

## Protocol compatibility and tests

Follow `TRAMP-Server/docs/protocol.md` as the canonical contract. Record the supported protocol/IPC revision in this repository and keep public semantics aligned with the desktop client. Coordinate changes across all three TRAMP repositories; do not create Android-only device semantics or alternate wire/API contracts.

Provide automated tests using a mock service and, where practical, instrumentation tests against the real server's simulated backend. Cover discovery without opening, metadata with unknown protocols, multiple devices/ports, read-only versus write-only access, concurrent clients, message fidelity for both formats, status updates, idle expiry and demand reacquisition, external busy errors, service absence/death, explicit close, cancellation and bounded buffers. Verify no main-thread blocking for potentially long-running operations.

Document Gradle build/test commands, AAR publication/consumption, service/permission prerequisites, supported Android API levels and a minimal example covering discovery, selecting a device, querying its MIDI format/protocol, writing/reading and deterministic closing. Keep examples generic and independent of Prima Vista and other consumers. Do not claim hardware or inter-process tests passed when only mocks were exercised.

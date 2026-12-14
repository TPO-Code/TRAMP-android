package dev.tramp.android

import dev.tramp.protocol.DeviceInfo
import dev.tramp.protocol.IdentityInfo
import dev.tramp.protocol.ResolutionState
import java.io.Closeable

/**
 * The connection states reported to [TrampClient.watchConnection] subscribers.
 *
 * The states distinguish an idle client from a failed one and from a terminal one:
 *
 * - [DISCONNECTED] — no session; the client is usable and may be asked to connect again.
 * - [CONNECTING] — a first connection attempt is in progress.
 * - [CONNECTED] — negotiated and usable.
 * - [RECONNECTING] — an established session was lost and recovery is in progress.
 * - [AUTHORIZATION_REQUIRED] — the server refused this caller's identity.
 * - [SERVER_UNAVAILABLE] — the local server is not installed, not running or not enabled.
 * - [FAILED] — the current attempt failed; the client remains usable.
 * - [LOST] — an established session ended unexpectedly.
 * - [CLOSED] — the client was closed; this is terminal.
 */
enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    AUTHORIZATION_REQUIRED,
    SERVER_UNAVAILABLE,
    FAILED,
    LOST,
    CLOSED,
}

/**
 * One connection lifecycle notification.
 *
 * [reasonCode] is a [TrampErrorCode] name or `RELEASED` for an explicit close or disconnect.
 * Callbacks are delivered on the client's event thread; they never run on the Android main
 * thread. [epoch] identifies the server session that was lost or established, so an application
 * can tell a reconnection to the same server from a restart that invalidated every handle.
 */
data class ConnectionEvent(
    val state: ConnectionState,
    val reasonCode: String = "",
    val message: String = "",
    val serverId: String = "",
    val serverName: String = "",
    val epoch: String = "",
    /** `local` for Android Binder IPC; a remote transport reports `network`, `bluetooth` or `usb`. */
    val transport: String = "local",
    val expected: Boolean = false,
    /** Which recovery attempt produced this event; zero outside a recovery sequence. */
    val attempt: Int = 0,
) {
    val isFailure: Boolean
        get() = state == ConnectionState.FAILED ||
            state == ConnectionState.LOST ||
            state == ConnectionState.SERVER_UNAVAILABLE ||
            state == ConnectionState.AUTHORIZATION_REQUIRED

    val isTerminal: Boolean get() = state == ConnectionState.CLOSED
}

/** The kind of device lifecycle notification. */
enum class DeviceEventType {
    DISCOVERED,
    UPDATED,
    REMOVED,
}

/** What changed on an updated device. */
enum class DeviceChangeKind {
    AVAILABILITY,
    METADATA,
    NATIVE_CONNECTION,
    PORTS,
    OWNERSHIP,
    ACCESS,
}

/**
 * A complete device lifecycle notification.
 *
 * [device] is null only for [DeviceEventType.REMOVED]. Logical [TrampDevice] handles remain
 * usable after removal; operations report the server's unavailable/unknown error until the
 * device reappears.
 */
data class DeviceEvent(
    val type: DeviceEventType,
    val deviceId: String,
    val revision: Long = 0,
    val device: DeviceInfo? = null,
    val changes: Set<DeviceChangeKind> = emptySet(),
    /** The persistent identity of the endpoint, when the server reports one. */
    val identityKey: String? = null,
)

/** What changed on a persistent identity record. */
enum class IdentityChangeKind {
    DISCOVERED,
    UPDATED,
    AVAILABILITY,
    REMEMBERED,
    REMOVED,
}

/**
 * A persistent identity notification. [identity] is null only for [IdentityChangeKind.REMOVED].
 *
 * [resolution] is always current for that identity, so a consumer never has to derive
 * availability itself.
 */
data class IdentityEvent(
    val type: IdentityChangeKind,
    val identityKey: String,
    val identity: IdentityInfo?,
    val resolution: InstrumentResolution,
)

/**
 * The atomic result of registering for device lifecycle events.
 *
 * [devices] is the registry at [revision]; every later event is newer, so a consumer can install
 * this list and then apply events without a gap. Close [subscription] to stop delivery.
 */
data class DeviceSnapshot(
    val revision: Long,
    val devices: List<DeviceInfo>,
    val subscription: Closeable,
)

/** The atomic result of registering for identity lifecycle events. */
data class IdentitySnapshot(
    val revision: Long,
    val identities: List<IdentityInfo>,
    val subscription: Closeable,
)

/**
 * A saved reference to one persistent hardware identity on one server.
 *
 * Applications persist this instead of an endpoint id. The endpoint id is transient and changes
 * whenever Android assigns a new native MIDI id; the identity key survives reconnection, an
 * application restart, a TRAMP restart and a phone reboot.
 */
data class DeviceReference(
    val serverId: String,
    val identityKey: String,
    val name: String = "",
)

/**
 * The result of resolving a persistent identity to a current endpoint.
 *
 * [RESOLVED] means exactly one endpoint matched and [endpoint] is usable. [AMBIGUOUS] means
 * several identical instruments are present: [endpoints] lists each independently selectable
 * endpoint and no endpoint is chosen. [UNAVAILABLE] means none is currently present; the
 * remembered identity and its configuration are unaffected.
 */
data class InstrumentResolution(
    val state: ResolutionState,
    val identityKey: String,
    val endpoint: DeviceInfo?,
    val endpoints: List<DeviceInfo>,
) {
    val isResolved: Boolean get() = state == ResolutionState.RESOLVED && endpoint != null
    val isAmbiguous: Boolean get() = state == ResolutionState.AMBIGUOUS
    val isUnavailable: Boolean get() = state == ResolutionState.UNAVAILABLE
}

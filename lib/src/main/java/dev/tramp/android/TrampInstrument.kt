package dev.tramp.android

import dev.tramp.protocol.Availability
import dev.tramp.protocol.DeviceInfo
import dev.tramp.protocol.Format
import dev.tramp.protocol.LeaseInfo
import dev.tramp.protocol.PortDirection
import dev.tramp.protocol.PortInfo
import java.io.Closeable

/**
 * A logical instrument selected by its persistent hardware identity.
 *
 * An application saves a [DeviceReference] (server id plus identity key) rather than an endpoint
 * id. This object resolves that identity to whichever endpoint is currently present, so a USB
 * reconnect, an application restart, a TRAMP restart or a phone reboot needs no re-selection.
 *
 * Everything here is deliberately hardware-free until [connect], [write], [read] or [subscribe]
 * is called:
 *
 * - [resolution] and the port helpers only read metadata;
 * - [connect] acquires exactly the ports the caller asked for;
 * - nothing reopens a stream or replays a write after a reconnection.
 *
 * Blocking operations refuse to run on the Android main thread, like the rest of the library.
 */
class TrampInstrument internal constructor(
    private val client: TrampClient,
    val identityKey: String,
    val name: String = "",
) : Closeable {
    private val lock = Any()
    @Volatile private var lastResolution: InstrumentResolution? = null
    @Volatile private var endpointSelection: String? = null
    @Volatile private var inputSelection: String? = null
    @Volatile private var outputSelection: String? = null
    @Volatile private var format: Format? = null
    @Volatile private var closed = false

    /** The reference an application persists. It contains no endpoint id and no native MIDI id. */
    val reference: DeviceReference
        get() = client.referenceFor(identityKey, name)

    /** The endpoint explicitly chosen when the identity is ambiguous, if any. */
    val selectedEndpointId: String? get() = endpointSelection

    /** Restricts resolution to one native payload format, or null for any. */
    var requiredFormat: Format?
        get() = format
        set(value) {
            format = value
            synchronized(lock) { lastResolution = null }
        }

    /**
     * Resolves the identity against the server's current endpoint list.
     *
     * Never opens hardware. The result is cached for [cachedResolution] and for the port helpers.
     */
    fun resolution(): InstrumentResolution {
        checkNotMainThread("resolution")
        checkOpen()
        val resolution = client.resolve(identityKey, format)
        synchronized(lock) {
            lastResolution = resolution
            // An explicit endpoint choice survives while that endpoint is still present.
            val selected = endpointSelection
            if (selected != null && resolution.endpoints.none { it.id == selected }) {
                endpointSelection = null
            }
        }
        return resolution
    }

    fun resolutionAsync(callback: (Result<InstrumentResolution>) -> Unit) {
        client.submit({ resolution() }, callback)
    }

    /** The most recent resolution observed, or null before the first [resolution] call. */
    fun cachedResolution(): InstrumentResolution? = lastResolution

    /**
     * The endpoint this instrument currently addresses.
     *
     * An explicit selection wins while it remains available. Otherwise exactly one resolved
     * endpoint is used. An ambiguous identity returns null: several identical instruments are
     * never merged or guessed.
     */
    fun endpoint(): DeviceInfo? {
        val resolution = lastResolution ?: return null
        endpointSelection?.let { selected ->
            resolution.endpoints.firstOrNull { it.id == selected }?.let { return it }
        }
        return resolution.endpoint
    }

    /**
     * Chooses one endpoint explicitly when an identity resolves to several identical instruments.
     *
     * The choice is kept while that endpoint remains available; it never retargets a handle that
     * was opened on another endpoint.
     */
    fun selectEndpoint(deviceId: String) {
        val resolution = lastResolution
            ?: throw TrampException(
                TrampErrorCode.DEVICE_UNAVAILABLE,
                "resolve the instrument before selecting an endpoint",
            )
        if (resolution.endpoints.none { it.id == deviceId }) {
            throw TrampException(
                TrampErrorCode.UNKNOWN_DEVICE,
                "endpoint '$deviceId' is not currently available for this identity",
            )
        }
        synchronized(lock) {
            endpointSelection = deviceId
            inputSelection = null
            outputSelection = null
        }
    }

    fun clearEndpointSelection() {
        synchronized(lock) {
            endpointSelection = null
            inputSelection = null
            outputSelection = null
        }
    }

    /**
     * The device input port this instrument writes to.
     *
     * An explicit selection is honoured while the port is still present and available. When the
     * endpoint publishes exactly one available input port it is selected automatically; otherwise
     * the caller must choose. No port is claimed.
     */
    fun inputPort(): PortInfo? = suitablePort(PortDirection.INPUT, inputSelection)

    /** The device output port this instrument reads from, resolved like [inputPort]. */
    fun outputPort(): PortInfo? = suitablePort(PortDirection.OUTPUT, outputSelection)

    fun selectInputPort(portId: String) {
        requirePort(portId, PortDirection.INPUT)
        inputSelection = portId
    }

    fun selectOutputPort(portId: String) {
        requirePort(portId, PortDirection.OUTPUT)
        outputSelection = portId
    }

    fun clearPortSelections() {
        inputSelection = null
        outputSelection = null
    }

    /**
     * Acquires exactly the currently resolved ports.
     *
     * This is the first operation that may open native hardware. It never starts a read stream
     * and never writes MIDI; those remain separate explicit calls.
     */
    fun connect(): List<LeaseInfo> {
        checkNotMainThread("connect")
        val endpoint = endpoint()
            ?: throw TrampException(
                TrampErrorCode.DEVICE_UNAVAILABLE,
                if ((lastResolution?.isAmbiguous == true)) {
                    "several identical instruments are available; choose one endpoint"
                } else {
                    "the selected instrument is not currently available"
                },
            )
        val ports = listOfNotNull(inputPort()?.id, outputPort()?.id)
        if (ports.isEmpty()) {
            throw TrampException(
                TrampErrorCode.METADATA_UNKNOWN,
                "the endpoint has no resolved ports yet",
            )
        }
        return deviceFor(endpoint).connect(ports)
    }

    fun connectAsync(callback: (Result<List<LeaseInfo>>) -> Unit) {
        client.submit({ connect() }, callback)
    }

    fun disconnect(portIds: List<String>? = null) {
        checkNotMainThread("disconnect")
        endpoint()?.let { client.device(it.id).disconnect(portIds) }
    }

    /** Writes one complete transaction to the resolved input port. */
    fun write(payload: MidiPayload, atNanos: Long? = null): WriteReceipt {
        checkNotMainThread("write")
        val endpoint = requireEndpoint()
        val port = inputPort()
            ?: throw TrampException(
                TrampErrorCode.UNKNOWN_PORT,
                "no device input port is currently selected for writing",
            )
        return deviceFor(endpoint).write(port.id, payload, atNanos)
    }

    fun writeAsync(payload: MidiPayload, atNanos: Long? = null, callback: (Result<WriteReceipt>) -> Unit) {
        client.submit({ write(payload, atNanos) }, callback)
    }

    /** Reads from the resolved output port; an empty result is a timeout, not a failure. */
    fun read(timeoutMs: Long = 0, maxItems: Int = 16): List<MidiEvent> {
        checkNotMainThread("read")
        val endpoint = requireEndpoint()
        val port = outputPort()
            ?: throw TrampException(
                TrampErrorCode.UNKNOWN_PORT,
                "no device output port is currently selected for reading",
            )
        return deviceFor(endpoint).read(port.id, timeoutMs, maxItems)
    }

    /** Starts an explicit subscription on the resolved output port. */
    fun subscribe(listener: MidiListener): Subscription {
        checkNotMainThread("subscribe")
        val endpoint = requireEndpoint()
        val port = outputPort()
            ?: throw TrampException(
                TrampErrorCode.UNKNOWN_PORT,
                "no device output port is currently selected for reading",
            )
        return deviceFor(endpoint).subscribe(port.id, listener)
    }

    fun stopRead() {
        checkNotMainThread("stopRead")
        endpoint()?.let { current ->
            val port = outputPort() ?: return@let
            client.device(current.id).stopRead(port.id)
        }
    }

    /** The logical device handle of the current endpoint; creating it opens nothing. */
    fun device(): TrampDevice? = endpoint()?.let { client.device(it.id) }

    /** Observes this instrument's availability and selected ports. */
    fun watch(listener: (InstrumentState) -> Unit): Closeable {
        val subscription = client.watchIdentities { event ->
            if (event.identityKey != identityKey) return@watchIdentities
            synchronized(lock) { lastResolution = event.resolution }
            listener(state())
        }
        return subscription
    }

    /** A consistent view of availability and selected ports for display. */
    fun state(): InstrumentState = InstrumentState(
        identityKey = identityKey,
        resolution = lastResolution,
        endpointId = endpoint()?.id,
        inputPortId = inputPort()?.id,
        outputPortId = outputPort()?.id,
    )

    /** Releases this instrument's leases. The identity reference stays valid. */
    override fun close() {
        if (closed) return
        closed = true
        runCatching { disconnect() }
        synchronized(lock) {
            endpointSelection = null
            inputSelection = null
            outputSelection = null
        }
    }

    private fun deviceFor(endpoint: DeviceInfo): TrampDevice = client.device(endpoint.id)

    private fun requireEndpoint(): DeviceInfo =
        endpoint() ?: throw TrampException(
            TrampErrorCode.DEVICE_UNAVAILABLE,
            "the selected instrument is not currently available",
        )

    private fun suitablePort(direction: PortDirection, explicit: String?): PortInfo? {
        val ports = endpoint()?.ports ?: return null
        val matching = ports.filter { it.direction == direction }
        if (explicit != null) {
            matching.firstOrNull { it.id == explicit && it.availability == Availability.AVAILABLE }
                ?.let { return it }
        }
        val available = matching.filter { it.availability == Availability.AVAILABLE }
        return available.singleOrNull()
    }

    private fun requirePort(portId: String, direction: PortDirection) {
        val ports = endpoint()?.ports
            ?: throw TrampException(TrampErrorCode.METADATA_UNKNOWN, "the endpoint ports are not known yet")
        val port = ports.firstOrNull { it.id == portId && it.direction == direction }
            ?: throw TrampException(
                TrampErrorCode.UNKNOWN_PORT,
                "port '$portId' is not a ${direction.wire} port of the selected endpoint",
            )
        if (port.availability != Availability.AVAILABLE) {
            throw TrampException(TrampErrorCode.DEVICE_UNAVAILABLE, "port '$portId' is not available")
        }
    }

    private fun checkOpen() {
        if (closed) throw TrampException(TrampErrorCode.CLOSED, "the instrument reference is closed")
    }

    private fun checkNotMainThread(operation: String) {
        val looper = android.os.Looper.myLooper() ?: return
        if (looper == android.os.Looper.getMainLooper()) {
            throw IllegalStateException(
                "$operation blocks; call it from a worker thread or use its Async variant",
            )
        }
    }
}

/** Availability and current port resolution of one [TrampInstrument]. */
data class InstrumentState(
    val identityKey: String,
    val resolution: InstrumentResolution?,
    val endpointId: String?,
    val inputPortId: String?,
    val outputPortId: String?,
) {
    val isReady: Boolean
        get() = resolution?.isResolved == true && inputPortId != null && outputPortId != null
}

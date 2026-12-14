package dev.tramp.android

import android.content.Context
import dev.tramp.protocol.DeviceInfo
import dev.tramp.protocol.Format
import dev.tramp.protocol.IdentityInfo
import dev.tramp.protocol.Json
import dev.tramp.protocol.ResolutionState
import dev.tramp.protocol.Payload
import dev.tramp.protocol.Protocol
import dev.tramp.protocol.U64
import dev.tramp.protocol.asArray
import dev.tramp.protocol.asObj
import dev.tramp.protocol.asString
import dev.tramp.protocol.optionalString
import dev.tramp.protocol.required
import dev.tramp.protocol.requiredArray
import dev.tramp.protocol.requiredString
import java.io.Closeable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * A TRAMP client session.
 *
 * A client is a conversation with one server: it negotiates the protocol, lists devices, and
 * creates logical device handles. It never opens MIDI hardware and never talks to a device
 * directly. Every blocking method refuses to run on the Android main thread; use the `Async`
 * variants or a worker thread.
 */
class TrampClient internal constructor(
    internal val config: ClientConfig,
    private val transport: TrampTransport,
) : Closeable {
    private val lock = Any()
    private val handleLock = Any()

    private var connection: ProtocolConnection? = null
    private var serverInfo: ServerInfo? = null
    private var closed = false
    /** True while the lifecycle policy asks the library to keep the control connection. */
    @Volatile private var maintain = false
    /** True after an intentional disconnect, which cancels every pending recovery attempt. */
    @Volatile private var userDisconnect = false
    @Volatile private var reconnectAttempt = 0
    @Volatile private var reconnectScheduled = false
    private val reconnectScheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "tramp-client-reconnect").apply { isDaemon = true }
    }

    private val devices = ConcurrentHashMap<String, TrampDevice>()
    private val deviceCache = ConcurrentHashMap<String, DeviceInfo>()
    private val identityCache = LinkedHashMap<String, IdentityInfo>()
    private val identityLock = Any()
    private val identityWatchers = CopyOnWriteArrayList<(IdentityEvent) -> Unit>()
    private val watchers = CopyOnWriteArrayList<(DeviceChange) -> Unit>()
    private val eventWatchers = CopyOnWriteArrayList<(DeviceEvent) -> Unit>()
    private val connectionWatchers = CopyOnWriteArrayList<(ConnectionEvent) -> Unit>()
    private val deviceWatchLock = Any()
    private val deviceRevision = AtomicLong(0)
    @Volatile private var established = false
    internal data class DeviceHandle(val connection: ProtocolConnection, val id: String)
    private val handles = ConcurrentHashMap<TrampDevice, DeviceHandle>()
    private val streams = ConcurrentHashMap<String, StreamOwner>()
    private val pendingWrites = ConcurrentHashMap<String, CompletableFuture<WriteOutcome>>()
    private val earlyCompletions = ConcurrentHashMap<String, WriteOutcome>()
    private val writeCompletionLock = Any()
    private val pendingScans = ConcurrentHashMap<String, CompletableFuture<Unit>>()
    private val completedScans = HashSet<String>()
    private val scanLock = Any()
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "tramp-client-dispatch").apply { isDaemon = true }
    }
    private val eventExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tramp-client-events").apply { isDaemon = true }
    }

    /** The supported specification revision, for diagnostics and compatibility checks. */
    val specRevision: String get() = Protocol.SPEC_REVISION

    val isConnected: Boolean
        get() = connection?.closed == false

    /**
     * Binds to the local server and negotiates the protocol. Safe to call repeatedly; an
     * established session is returned unchanged. Never reconnects implicitly afterwards.
     */
    /**
     * Binds to the local server and negotiates the protocol.
     *
     * Safe to call repeatedly; an established session is returned unchanged. When
     * [ClientConfig.lifecycle] asks for automatic recovery, the connection is then maintained
     * across Binder death, service restarts and server restarts until [disconnect] or [close].
     */
    fun connect(): ServerInfo {
        checkNotMainThread("connect")
        if (closed) throw TrampException(TrampErrorCode.CLOSED, "the client is closed")
        synchronized(lock) {
            if (closed) throw TrampException(TrampErrorCode.CLOSED, "the client is closed")
            serverInfo?.let { if (established) return it }
            userDisconnect = false
            emitConnection(ConnectionEvent(ConnectionState.CONNECTING, message = "Connecting to TRAMP"))
            val info = try {
                openSession()
            } catch (e: TrampException) {
                emitConnection(failureEvent("connect", e))
                throw e
            } catch (e: Throwable) {
                val failure = TrampException(
                    TrampErrorCode.SERVICE_UNAVAILABLE,
                    e.message ?: "the TRAMP service could not be reached",
                    cause = e,
                )
                emitConnection(failureEvent("connect", failure))
                throw failure
            }
            maintain = config.lifecycle.autoReconnect
            reconnectAttempt = 0
            emitConnection(
                ConnectionEvent(
                    ConnectionState.CONNECTED,
                    message = "Connected to TRAMP",
                    serverId = info.serverId,
                    serverName = info.serverName,
                    epoch = info.epoch,
                    transport = "local",
                ),
            )
            return info
        }
    }

    /** Runs [connect] on a worker thread; the callback runs on that worker. */
    fun connectAsync(callback: (Result<ServerInfo>) -> Unit) {
        submit({ connect() }, callback)
    }

    /**
     * Establishes one session. The caller owns [lock].
     *
     * Negotiation is always repeated on a fresh transport, so a reconnection is a new session
     * with new handles, leases and streams. Nothing from the previous session is replayed.
     */
    private fun openSession(): ServerInfo {
        val listener = object : TransportListener {
            override fun onRecord(record: ByteArray) {
                connection?.onRecord(record)
            }

            override fun onClosed(reason: String) {
                val current = connection
                if (current != null) {
                    current.close(reason, TrampErrorCode.TRANSPORT_FAILURE)
                } else {
                    handleConnectionClosed(reason, TrampErrorCode.TRANSPORT_FAILURE)
                }
            }
        }
        val transportConnection = transport.open(listener)
        val protocol = ProtocolConnection(
            transportConnection = transportConnection,
            requestTimeoutMs = config.requestTimeoutMs,
            heartbeatMs = HEARTBEAT_MS,
            heartbeatDeadlineMs = config.lifecycle.heartbeatTimeoutMs
                ?: minOf(HEARTBEAT_MS, CONNECTION_IDLE_FALLBACK_MS),
            listener = object : ProtocolConnection.Listener {
                override fun onEvent(event: String, body: Json.Obj) = dispatchEvent(event, body)

                override fun onClosed(reason: String, code: TrampErrorCode) =
                    handleConnectionClosed(reason, code)
            },
        )
        connection = protocol
        protocol.start()
        return try {
            val body = protocol.request("hello", helloBody())
            val parsed = ServerInfo.parse(body)
            val previousEpoch = serverInfo?.epoch
            serverInfo = parsed
            established = true
            // A new session never inherits server-scoped identifiers.
            handles.clear()
            streams.clear()
            if (previousEpoch != null && previousEpoch != parsed.epoch) {
                deviceCache.clear()
            }
            parsed
        } catch (e: Throwable) {
            protocol.close(
                "negotiation failed",
                (e as? TrampException)?.code ?: TrampErrorCode.TRANSPORT_FAILURE,
            )
            throw e
        }
    }

    private fun failureEvent(operation: String, failure: TrampException): ConnectionEvent =
        ConnectionEvent(
            state = when (failure.code) {
                TrampErrorCode.UNAUTHORIZED -> ConnectionState.AUTHORIZATION_REQUIRED
                TrampErrorCode.SERVICE_UNAVAILABLE -> ConnectionState.SERVER_UNAVAILABLE
                else -> ConnectionState.FAILED
            },
            reasonCode = failure.code.name,
            message = failure.message ?: "$operation failed",
            serverId = serverInfo?.serverId ?: "",
            serverName = serverInfo?.serverName ?: "",
            epoch = serverInfo?.epoch ?: "",
            transport = "local",
            attempt = reconnectAttempt,
        )

    /**
     * Schedules one bounded recovery attempt after an unexpected loss.
     *
     * Recovery is only scheduled when the application enabled it. An intentional
     * [disconnect] or a terminal [close] cancels it, and an exhausted budget reports a terminal
     * failure instead of pretending the connection is merely slow.
     */
    private fun scheduleRecovery() {
        val policy = config.lifecycle
        if (closed || userDisconnect || !maintain || !policy.autoReconnect) return
        if (reconnectScheduled) return
        val attempt = ++reconnectAttempt
        if (policy.maxAttempts > 0 && attempt > policy.maxAttempts) {
            reconnectAttempt = 0
            emitConnection(
                ConnectionEvent(
                    state = ConnectionState.SERVER_UNAVAILABLE,
                    reasonCode = TrampErrorCode.SERVICE_UNAVAILABLE.name,
                    message = "the TRAMP server did not become available after ${policy.maxAttempts} attempts",
                    serverId = serverInfo?.serverId ?: "",
                    epoch = serverInfo?.epoch ?: "",
                    attempt = attempt - 1,
                ),
            )
            return
        }
        val delay = backoffMs(attempt, policy)
        reconnectScheduled = true
        emitConnection(
            ConnectionEvent(
                ConnectionState.RECONNECTING,
                message = "Reconnecting to TRAMP (attempt $attempt)",
                serverId = serverInfo?.serverId ?: "",
                epoch = serverInfo?.epoch ?: "",
                attempt = attempt,
            ),
        )
        try {
            reconnectScheduler.schedule({ attemptRecovery(attempt) }, delay, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            reconnectScheduled = false
        }
    }

    private fun attemptRecovery(attempt: Int) {
        reconnectScheduled = false
        if (closed || userDisconnect || !maintain) return
        synchronized(lock) {
            if (closed || userDisconnect || established) return
            try {
                val info = openSession()
                reconnectAttempt = 0
                // Refresh before announcing, so an application that reacts to Connected already
                // sees the current endpoints and identities.
                refreshAfterReconnect()
                emitConnection(
                    ConnectionEvent(
                        ConnectionState.CONNECTED,
                        message = "Reconnected to TRAMP",
                        serverId = info.serverId,
                        serverName = info.serverName,
                        epoch = info.epoch,
                        attempt = attempt,
                    ),
                )
            } catch (e: Throwable) {
                val failure = e as? TrampException
                    ?: TrampException(
                        TrampErrorCode.SERVICE_UNAVAILABLE,
                        e.message ?: "the TRAMP service could not be reached",
                        cause = e,
                    )
                emitConnection(
                    ConnectionEvent(
                        state = if (failure.code == TrampErrorCode.UNAUTHORIZED) {
                            ConnectionState.AUTHORIZATION_REQUIRED
                        } else {
                            ConnectionState.RECONNECTING
                        },
                        reasonCode = failure.code.name,
                        message = failure.message ?: "reconnection failed",
                        epoch = serverInfo?.epoch ?: "",
                        attempt = attempt,
                    ),
                )
                if (failure.code == TrampErrorCode.UNAUTHORIZED) {
                    maintain = false
                    return
                }
                scheduleRecovery()
            }
        }
    }

    private fun backoffMs(attempt: Int, policy: LifecyclePolicy): Long {
        val base = policy.initialBackoffMs.coerceAtLeast(1)
        val cap = policy.maxBackoffMs.coerceAtLeast(base)
        var value = base
        repeat((attempt - 1).coerceAtMost(10)) {
            value = (value * 2).coerceAtMost(cap)
            if (value >= cap) return cap
        }
        return value.coerceAtMost(cap)
    }

    /**
     * Refreshes the device and identity snapshots after a successful reconnection.
     *
     * The application receives discovered/updated notifications for every visible device and
     * identity. No handle, lease, stream, write or managed mode is restored.
     */
    private fun refreshAfterReconnect() {
        try {
            val list = requestDevices()
            publishDeviceSnapshot(list)
        } catch (e: Throwable) {
            // A reconnect that cannot enumerate is still connected; the next event fixes it.
        }
        try {
            val list = requestIdentities()
            publishIdentitySnapshot(list)
        } catch (e: Throwable) {
            // Older servers do not implement identity listing; the connection is still usable.
        }
    }

    fun serverInfo(): ServerInfo? = serverInfo

    /** Lists known endpoints; this is a discovery read and never opens hardware. */
    fun devices(): List<DeviceInfo> {
        checkNotMainThread("devices")
        return requestDevices()
    }

    fun devicesAsync(callback: (Result<List<DeviceInfo>>) -> Unit) {
        submit({ devices() }, callback)
    }

    internal fun requestDevices(): List<DeviceInfo> {
        val body = requireConnection().request("devices.list")
        val list = body.requiredArray("devices").map { DeviceInfo.fromJson(it.asObj("device")) }
        val revision = U64.parseSigned(body.optionalString("revision") ?: "") ?: 0L
        if (revision > 0) {
            deviceRevision.accumulateAndGet(revision) { current, update -> maxOf(current, update) }
        }
        for (device in list) {
            deviceCache[device.id] = device
            devices[device.id]?.onDeviceInfo(device)
        }
        return list
    }

    /**
     * Lists remembered and observed hardware identities.
     *
     * A record with `availableEndpoints == 0` is a remembered instrument that is not connected.
     * This never opens hardware and never creates a handle.
     */
    fun identities(): List<IdentityInfo> {
        checkNotMainThread("identities")
        return requestIdentities()
    }

    fun identitiesAsync(callback: (Result<List<IdentityInfo>>) -> Unit) {
        submit({ identities() }, callback)
    }

    internal fun requestIdentities(): List<IdentityInfo> {
        val body = requireConnection().request("devices.identities")
        val list = body.requiredArray("identities").map { IdentityInfo.fromJson(it.asObj("identity")) }
        synchronized(identityLock) {
            identityCache.clear()
            for (identity in list) identityCache[identity.key] = identity
        }
        return list
    }

    /**
     * Resolves a persistent identity to its currently available endpoint.
     *
     * Never opens hardware. A [ResolutionState.AMBIGUOUS] result lists every matching endpoint
     * and deliberately does not choose one.
     */
    fun resolve(
        identityKey: String,
        format: Format? = null,
        requireInput: Boolean = false,
        requireOutput: Boolean = false,
    ): InstrumentResolution {
        checkNotMainThread("resolve")
        val fields = linkedMapOf<String, Json>("identity_key" to Json.str(identityKey))
        format?.let { fields["format"] = Json.str(it.wire) }
        if (requireInput) fields["require_input"] = Json.bool(true)
        if (requireOutput) fields["require_output"] = Json.bool(true)
        val body = requireConnection().request("devices.resolve", Json.obj(fields))
        return InstrumentResolution(
            state = ResolutionState.fromWire(body.requiredString("state"))
                ?: throw TrampException(TrampErrorCode.INTERNAL_ERROR, "unknown resolution state"),
            identityKey = body.requiredString("identity_key"),
            endpoint = (body.fields["endpoint"] as? Json.Obj)?.let { DeviceInfo.fromJson(it) },
            endpoints = body.requiredArray("endpoints").map { DeviceInfo.fromJson(it.asObj("endpoint")) },
        )
    }

    fun resolveAsync(
        identityKey: String,
        format: Format? = null,
        requireInput: Boolean = false,
        requireOutput: Boolean = false,
        callback: (Result<InstrumentResolution>) -> Unit,
    ) {
        submit({ resolve(identityKey, format, requireInput, requireOutput) }, callback)
    }

    /** Marks an identity as explicitly remembered, so it survives restarts until forgotten. */
    fun rememberIdentity(identityKey: String) {
        checkNotMainThread("rememberIdentity")
        requireConnection().request("devices.remember", Json.obj("identity_key" to Json.str(identityKey)))
    }

    /** Forgets a remembered identity and its record. Currently connected endpoints stay usable. */
    fun forgetIdentity(identityKey: String) {
        checkNotMainThread("forgetIdentity")
        requireConnection().request("devices.forget", Json.obj("identity_key" to Json.str(identityKey)))
        var removed: IdentityInfo? = null
        synchronized(identityLock) {
            removed = identityCache.remove(identityKey)
        }
        dispatchToWorkers {
            val event = IdentityEvent(
                type = IdentityChangeKind.REMOVED,
                identityKey = identityKey,
                identity = null,
                resolution = unavailableResolution(identityKey),
            )
            for (watcher in identityWatchers) {
                try {
                    watcher(event)
                } catch (e: Throwable) {
                    // Application callbacks never affect connection state.
                }
            }
        }
        removed?.let { }
    }

    /**
     * Creates a logical, identity-scoped instrument object.
     *
     * The object performs no hardware operation and stays valid across reconnection. Saving
     * [DeviceReference] (rather than an endpoint id) is what makes a selection survive Android
     * assigning a new native MIDI id.
     */
    fun instrument(reference: DeviceReference): TrampInstrument =
        TrampInstrument(this, reference.identityKey, reference.name)

    fun instrument(identityKey: String, name: String = ""): TrampInstrument =
        TrampInstrument(this, identityKey, name)

    /**
     * Saves the current selection as a reference an application can persist.
     *
     * The reference contains the verified server id and the opaque identity key. It contains no
     * endpoint id, no native MIDI id and no port.
     */
    fun referenceFor(identityKey: String, name: String = ""): DeviceReference =
        DeviceReference(
            serverId = serverInfo?.serverId ?: "",
            identityKey = identityKey,
            name = name,
        )

    /** Observes persistent identity lifecycle events. Callbacks run on the client event thread. */
    fun watchIdentities(listener: (IdentityEvent) -> Unit): Closeable {
        identityWatchers.add(listener)
        return Closeable { identityWatchers.remove(listener) }
    }

    /**
     * Returns the identity records and registers a lifecycle subscriber atomically.
     *
     * Every event delivered after this call is newer than [IdentitySnapshot.revision].
     */
    fun monitorIdentities(listener: (IdentityEvent) -> Unit): IdentitySnapshot {
        checkNotMainThread("monitorIdentities")
        synchronized(identityLock) {
            val list = requestIdentities()
            identityWatchers.add(listener)
            return IdentitySnapshot(
                revision = deviceRevision.get(),
                identities = list,
                subscription = Closeable { identityWatchers.remove(listener) },
            )
        }
    }

    /**
     * Ends the current session without making the client terminal.
     *
     * Every pending recovery attempt is cancelled and the application is told the client is
     * [ConnectionState.DISCONNECTED]. A later [connect] creates a new session; nothing from the
     * old one is restored.
     */
    fun disconnect() {
        userDisconnect = true
        maintain = false
        reconnectAttempt = 0
        synchronized(lock) {
            val current = connection
            connection = null
            serverInfo = null
            established = false
            handles.clear()
            streams.clear()
            current?.close("client disconnected", TrampErrorCode.DISCONNECTED)
        }
        for (future in pendingWrites.values) {
            future.complete(
                WriteOutcome(
                    WriteState.UNCERTAIN,
                    TrampException(TrampErrorCode.WRITE_UNCERTAIN, "the client disconnected before the write completed"),
                ),
            )
        }
        pendingWrites.clear()
        pendingScans.values.forEach {
            it.completeExceptionally(TrampException(TrampErrorCode.DISCONNECTED, "the client disconnected"))
        }
        pendingScans.clear()
        emitConnection(
            ConnectionEvent(
                ConnectionState.DISCONNECTED,
                reasonCode = "RELEASED",
                message = "Client disconnected by the application",
                serverId = "",
                expected = true,
            ),
        )
    }

    fun disconnectAsync(callback: (Result<Unit>) -> Unit) {
        submit({ disconnect() }, callback)
    }

    internal fun unavailableResolution(identityKey: String): InstrumentResolution =
        InstrumentResolution(
            state = ResolutionState.UNAVAILABLE,
            identityKey = identityKey,
            endpoint = null,
            endpoints = emptyList(),
        )


    /** Requests a bounded discovery pass; resolves when the server reports it finished. */
    fun scan(durationMs: Int = 3000) {
        checkNotMainThread("scan")
        val protocol = requireConnection()
        val future = CompletableFuture<Unit>()
        val body = protocol.request("devices.scan", Json.obj("duration_ms" to Json.num(durationMs.toLong())))
        val scanId = body.requiredString("scan_id")
        val alreadyFinished = synchronized(scanLock) {
            if (completedScans.remove(scanId)) {
                true
            } else {
                pendingScans[scanId] = future
                false
            }
        }
        if (alreadyFinished) return
        protocol.await(future, durationMs.toLong() + config.requestTimeoutMs)
        synchronized(scanLock) { pendingScans.remove(scanId) }
    }

    fun scanAsync(durationMs: Int = 3000, callback: (Result<Unit>) -> Unit) {
        submit({ scan(durationMs) }, callback)
    }

    /** Latest cached metadata for a device, or null when it has not been seen. */
    fun cachedDevice(deviceId: String): DeviceInfo? = deviceCache[deviceId]

    /**
     * Creates a logical device object. This performs no server or hardware operation; the handle
     * is registered lazily on first use.
     */
    fun device(deviceId: String): TrampDevice {
        if (closed) throw TrampException(TrampErrorCode.CLOSED, "the client is closed")
        return devices.compute(deviceId) { _, current ->
            current?.takeUnless { it.isClosed } ?: TrampDevice(this, deviceId)
        }!!
    }

    /** Observes device status changes. Callbacks run on a worker thread. */
    fun watchDevices(listener: (DeviceChange) -> Unit): Closeable {
        synchronized(deviceWatchLock) { watchers.add(listener) }
        return Closeable { watchers.remove(listener) }
    }

    /**
     * Observes the complete device lifecycle, including removal.
     *
     * Callbacks run on the client's single event thread in event order. A removed device leaves
     * existing [TrampDevice] handles valid; their operations report the server's error until the
     * device is offered again.
     */
    fun watchDeviceEvents(listener: (DeviceEvent) -> Unit): Closeable {
        synchronized(deviceWatchLock) { eventWatchers.add(listener) }
        return Closeable { eventWatchers.remove(listener) }
    }

    /**
     * Returns the device registry and registers a lifecycle subscriber atomically.
     *
     * Every event delivered after this call is newer than [DeviceSnapshot.revision], so a
     * consumer can replace its device list with [DeviceSnapshot.devices] and then apply events
     * without missing one. Blocks on IPC; call from a worker thread.
     */
    fun monitorDevices(listener: (DeviceEvent) -> Unit): DeviceSnapshot {
        checkNotMainThread("monitorDevices")
        synchronized(deviceWatchLock) {
            val list = devices()
            eventWatchers.add(listener)
            return DeviceSnapshot(
                revision = deviceRevision.get(),
                devices = list,
                subscription = Closeable { eventWatchers.remove(listener) },
            )
        }
    }

    /** Observes connection lifecycle transitions. Callbacks run on the client event thread. */
    fun watchConnection(listener: (ConnectionEvent) -> Unit): Closeable {
        connectionWatchers.add(listener)
        emitConnection(
            ConnectionEvent(
                state = when {
                    closed -> ConnectionState.CLOSED
                    established -> ConnectionState.CONNECTED
                    userDisconnect -> ConnectionState.DISCONNECTED
                    reconnectScheduled || reconnectAttempt > 0 -> ConnectionState.RECONNECTING
                    else -> ConnectionState.DISCONNECTED
                },
                serverId = serverInfo?.serverId ?: "",
                serverName = serverInfo?.serverName ?: "",
                epoch = serverInfo?.epoch ?: "",
                transport = "local",
                expected = !established && !closed,
                attempt = reconnectAttempt,
                reasonCode = if (closed) "RELEASED" else "",
            ),
        )
        return Closeable { connectionWatchers.remove(listener) }
    }

    /**
     * Estimates the offset between this process's monotonic clock and the server's MIDI clock.
     * Samples with the lowest round-trip delay are preferred, and the reported uncertainty is at
     * least half of the observed delay.
     */
    fun syncClock(samples: Int = 5): ClockEstimate {
        checkNotMainThread("syncClock")
        val protocol = requireConnection()
        var bestOffset = 0L
        var bestDelay = Long.MAX_VALUE
        repeat(samples.coerceAtLeast(1)) {
            val sendLocal = System.nanoTime()
            val body = protocol.request(
                "clock.sync",
                Json.obj("client_send_ns" to Json.str(sendLocal.toULong().toString())),
            )
            val receiveLocal = System.nanoTime()
            val serverReceive = U64.parseSigned(body.requiredString("server_receive_ns")) ?: return@repeat
            val serverSend = U64.parseSigned(body.requiredString("server_send_ns")) ?: return@repeat
            val offset = ((serverReceive - sendLocal) + (serverSend - receiveLocal)) / 2
            val delay = (receiveLocal - sendLocal) - (serverSend - serverReceive)
            if (delay >= 0 && delay < bestDelay) {
                bestDelay = delay
                bestOffset = offset
            }
        }
        if (bestDelay == Long.MAX_VALUE) {
            throw TrampException(TrampErrorCode.TIMEOUT, "no usable clock sample was obtained")
        }
        return ClockEstimate(
            offsetNanos = bestOffset,
            roundTripNanos = bestDelay,
            uncertaintyNanos = maxOf(bestDelay / 2, 1_000_000L),
        )
    }

    fun syncClockAsync(samples: Int = 5, callback: (Result<ClockEstimate>) -> Unit) {
        submit({ syncClock(samples) }, callback)
    }

    /** Runs [block] on the client's worker and delivers the result to [callback]. */
    fun <T> submit(block: () -> T, callback: (Result<T>) -> Unit) {
        executor.execute { callback(runCatching(block)) }
    }

    /**
     * Makes the client terminal.
     *
     * Pending recovery is cancelled here and never occurs again. [close] is idempotent; use
     * [disconnect] for a session that may later be re-established.
     */
    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            maintain = false
            userDisconnect = true
            established = false
        }
        reconnectScheduled = false
        try {
            reconnectScheduler.shutdownNow()
        } catch (e: Throwable) {
            // Never throw from close.
        }
        emitConnection(
            ConnectionEvent(
                ConnectionState.CLOSED,
                reasonCode = "RELEASED",
                message = "Client closed by the application",
                serverId = serverInfo?.serverId ?: "",
                serverName = serverInfo?.serverName ?: "",
                epoch = serverInfo?.epoch ?: "",
                transport = "local",
                expected = true,
            ),
        )
        val snapshot = synchronized(lock) {
            val current = devices.values.toList()
            for (device in current) {
                device.closeInternal()
            }
            devices.clear()
            handles.clear()
            connection?.close("client closed", TrampErrorCode.CLOSED)
            connection = null
            serverInfo = null
            current
        }
        pendingWrites.values.forEach {
            it.complete(
                WriteOutcome(
                    WriteState.UNCERTAIN,
                    TrampException(TrampErrorCode.WRITE_UNCERTAIN, "the client closed before the write completed"),
                ),
            )
        }
        pendingWrites.clear()
        pendingScans.values.forEach { it.completeExceptionally(TrampException(TrampErrorCode.CLOSED, "client closed")) }
        pendingScans.clear()
        watchers.clear()
        eventWatchers.clear()
        identityWatchers.clear()
        synchronized(identityLock) { identityCache.clear() }
        executor.shutdownNow()
        // Allow the queued Closed notification to run, then release the event thread.
        eventExecutor.shutdown()
        if (snapshot.isNotEmpty()) {
            // Devices were closed above while the connection was still usable.
        }
    }


    // -------------------------------------------------------------------------------------
    // Internals shared with TrampDevice
    // -------------------------------------------------------------------------------------

    internal fun requireConnection(): ProtocolConnection =
        connection?.takeIf { !it.closed }
            ?: throw TrampException(
                TrampErrorCode.DISCONNECTED,
                "not connected to TRAMP; call connect() first",
            )

    internal fun requireConnectionOrNull(): ProtocolConnection? = connection?.takeIf { !it.closed }

    /** Detach only this object's registration before any best-effort remote cleanup.
     * A replacement may be created while the old handle.close response is still pending.
     */
    internal fun detachDevice(device: TrampDevice): DeviceHandle? = synchronized(handleLock) {
        devices.remove(device.id, device)
        handles.remove(device)
    }

    internal fun limits(): ServerLimits = serverInfo?.limits
        ?: throw TrampException(TrampErrorCode.DISCONNECTED, "not connected to TRAMP")

    internal fun handleFor(device: TrampDevice): String {
        device.checkNotClosed()
        val protocol = requireConnection()
        // Existing endpoints must not wait behind another endpoint's registration IPC.
        handles[device]?.takeIf { it.connection === protocol }?.let { return it.id }
        return synchronized(handleLock) {
            // A caller can pass its initial closed check before another thread closes it.
            // Registration and detachment share this lock, so close collects in-flight opens.
            device.checkNotClosed()
            val current = requireConnection()
            handles[device]?.takeIf { it.connection === current }?.let { return@synchronized it.id }
            val body = current.request("handle.open", Json.obj("device_id" to Json.str(device.id)))
            val info = DeviceInfo.fromJson(body.required("device").asObj("device"))
            deviceCache[info.id] = info
            val handleId = body.requiredString("handle_id")
            handles[device] = DeviceHandle(current, handleId)
            handleId
        }
    }

    internal fun registerStream(streamId: String, owner: StreamOwner) {
        streams[streamId] = owner
    }

    internal fun unregisterStream(streamId: String) {
        streams.remove(streamId)
    }

    internal fun registerWrite(writeId: String, future: CompletableFuture<WriteOutcome>) {
        val early = synchronized(writeCompletionLock) {
            earlyCompletions.remove(writeId).also { outcome ->
                if (outcome == null) pendingWrites[writeId] = future
            }
        }
        // Completing a future may invoke application callbacks; never do so under the lock.
        if (early != null) future.complete(early)
    }

    internal fun cancelWriteTracking(writeId: String) {
        pendingWrites.remove(writeId)
    }

    internal fun updateCache(info: DeviceInfo) {
        deviceCache[info.id] = info
    }

    private fun helloBody(): Json.Obj = Json.obj(
        "versions" to Json.arr(
            listOf(Json.obj("major" to Json.num(Protocol.WIRE_VERSION.major.toLong()), "minor" to Json.num(Protocol.WIRE_VERSION.minor.toLong()))),
        ),
        "client_name" to Json.str(config.clientName),
        "formats" to Json.arr(listOf(Json.str("midi1_bytes"), Json.str("ump"))),
    )

    private fun checkNotMainThread(operation: String) {
        val looper = android.os.Looper.myLooper() ?: return
        if (looper == android.os.Looper.getMainLooper()) {
            throw IllegalStateException(
                "$operation blocks; call it from a worker thread, or use its Async variant",
            )
        }
    }

    private fun dispatchEvent(event: String, body: Json.Obj) {
        try {
            when (event) {
                "device.changed" -> {
                    val device = DeviceInfo.fromJson(body.required("device").asObj("device"))
                    val revision = U64.parseSigned(body.optionalString("revision") ?: "") ?: 0L
                    synchronized(deviceWatchLock) {
                        val previous = deviceCache[device.id]
                        if (revision != 0L && revision <= deviceRevision.get() && previous != null) {
                            return
                        }
                        deviceCache[device.id] = device
                        if (revision > 0) {
                            deviceRevision.accumulateAndGet(revision) { current, update ->
                                maxOf(current, update)
                            }
                        }
                        val changes = if (previous == null) {
                            emptySet()
                        } else {
                            classifyChanges(previous, device)
                        }
                        if (previous != null && changes.isEmpty()) return
                        val event = DeviceEvent(
                            type = if (previous == null) {
                                DeviceEventType.DISCOVERED
                            } else {
                                DeviceEventType.UPDATED
                            },
                            deviceId = device.id,
                            revision = revision,
                            device = device,
                            changes = changes,
                            identityKey = device.identity?.key,
                        )
                        val change = DeviceChange(device)
                        val currentEventWatchers = eventWatchers.toList()
                        dispatchToWorkers {
                            devices[device.id]?.onDeviceInfo(device)
                            for (watcher in watchers) watcher(change)
                            for (watcher in currentEventWatchers) watcher(event)
                        }
                    }
                    publishResolutionFor(device.identity?.key)
                }
                "device.removed" -> {
                    val deviceId = body.requiredString("device_id")
                    val revision = U64.parseSigned(body.optionalString("revision") ?: "") ?: 0L
                    val removedIdentity = synchronized(deviceWatchLock) {
                        deviceCache[deviceId]?.identity?.key
                    }
                    synchronized(deviceWatchLock) {
                        if (revision != 0L && revision <= deviceRevision.get() &&
                            deviceCache[deviceId] == null
                        ) {
                            return
                        }
                        deviceCache.remove(deviceId)
                        if (revision > 0) {
                            deviceRevision.accumulateAndGet(revision) { current, update ->
                                maxOf(current, update)
                            }
                        }
                        val event = DeviceEvent(
                            type = DeviceEventType.REMOVED,
                            deviceId = deviceId,
                            revision = revision,
                            device = null,
                            changes = setOf(DeviceChangeKind.AVAILABILITY),
                            identityKey = removedIdentity,
                        )
                        val currentEventWatchers = eventWatchers.toList()
                        dispatchToWorkers {
                            for (watcher in currentEventWatchers) watcher(event)
                        }
                    }
                    publishResolutionFor(removedIdentity)
                }
                "identity.changed" -> {
                    val identity = IdentityInfo.fromJson(body.required("identity").asObj("identity"))
                    val previous = synchronized(identityLock) {
                        identityCache.put(identity.key, identity)
                    }
                    val type = when {
                        previous == null -> IdentityChangeKind.DISCOVERED
                        previous.remembered != identity.remembered -> IdentityChangeKind.REMEMBERED
                        previous.endpointIds != identity.endpointIds -> IdentityChangeKind.AVAILABILITY
                        else -> IdentityChangeKind.UPDATED
                    }
                    emitIdentityEvent(
                        IdentityEvent(
                            type = type,
                            identityKey = identity.key,
                            identity = identity,
                            resolution = resolutionFor(identity),
                        ),
                    )
                }
                "identity.removed" -> {
                    val identityKey = body.requiredString("identity_key")
                    synchronized(identityLock) { identityCache.remove(identityKey) }
                    emitIdentityEvent(
                        IdentityEvent(
                            type = IdentityChangeKind.REMOVED,
                            identityKey = identityKey,
                            identity = null,
                            resolution = unavailableResolution(identityKey),
                        ),
                    )
                }
                "midi.data" -> {
                    val streamId = body.requiredString("stream_id")
                    val owner = streams[streamId] ?: return
                    val sequence = body.requiredString("sequence").toLongOrNull() ?: return
                    val timestamp = body.fields["timestamp_ns"]?.let { value ->
                        if (value is Json.Null) null else U64.parseSigned(value.asString("timestamp_ns"))
                    }
                    val format = Format.fromWire(body.optionalString("format")) ?: return
                    val payload = try {
                        MidiPayload.from(Payload.decode(format, body))
                    } catch (e: Exception) {
                        return
                    }
                    owner.onMidiData(sequence, timestamp, payload)
                }
                "stream.ended" -> {
                    val streamId = body.requiredString("stream_id")
                    val reason = body.requiredString("reason")
                    streams.remove(streamId)?.onStreamEnded(reason)
                }
                "lease.ended" -> {
                    val leaseId = body.requiredString("lease_id")
                    val reason = body.requiredString("reason")
                    for (device in devices.values) device.onLeaseEnded(leaseId, reason)
                }
                "write.completed" -> {
                    val writeId = body.requiredString("write_id")
                    val state = WriteState.fromWire(body.requiredString("state")) ?: WriteState.UNCERTAIN
                    val error = (body.fields["error"] as? Json.Obj)?.let { errorObj ->
                        TrampException(
                            TrampErrorCode.fromWire((errorObj.fields["code"] as? Json.Str)?.value),
                            (errorObj.fields["message"] as? Json.Str)?.value ?: "write failed",
                            errorObj.fields["details"] as? Json.Obj,
                        )
                    }
                    val outcome = WriteOutcome(state, error)
                    val future = synchronized(writeCompletionLock) {
                        pendingWrites.remove(writeId).also { pending ->
                            if (pending == null) {
                                if (earlyCompletions.size > 256) earlyCompletions.clear()
                                earlyCompletions[writeId] = outcome
                            }
                        }
                    }
                    future?.complete(outcome)
                }

                "client.read_lease_expired" -> {
                    val ids = body.requiredArray("lease_ids").mapNotNull { (it as? Json.Str)?.value }.toSet()
                    for (device in devices.values) device.onLeasesExpired(ids)
                }
                "scan.finished" -> {
                    val scanId = body.requiredString("scan_id")
                    val ok = (body.fields["ok"] as? Json.Bool)?.value ?: false
                    val future = synchronized(scanLock) {
                        pendingScans.remove(scanId) ?: run {
                            if (completedScans.size > 64) completedScans.clear()
                            completedScans.add(scanId)
                            null
                        }
                    }
                    if (future != null) {
                        if (ok) {
                            future.complete(Unit)
                        } else {
                            future.completeExceptionally(
                                TrampException(TrampErrorCode.NATIVE_FAILURE, "the discovery scan failed"),
                            )
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            // A malformed event must not kill the transport reader thread.
        }
    }

    private fun dispatchToWorkers(block: () -> Unit) {
        try {
            eventExecutor.execute(block)
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            // The client is closing.
        }
    }

    // -------------------------------------------------------------------------------------
    // Identity view
    // -------------------------------------------------------------------------------------

    private val resolutionSignatures = ConcurrentHashMap<String, String>()

    /**
     * Derives the current resolution of one identity from the observed endpoint cache.
     *
     * This mirrors the server's own rule: exactly one available matching endpoint resolves, none
     * is unavailable and several are ambiguous. Different native formats are separate endpoints,
     * so a format-specific request is a filter, never a merge.
     */
    internal fun resolutionFor(identity: IdentityInfo, format: Format? = null): InstrumentResolution {
        val matches = deviceCache.values.filter { device ->
            device.identity?.key == identity.key &&
                device.availability == dev.tramp.protocol.Availability.AVAILABLE &&
                (format == null || device.format == format)
        }.sortedBy { it.id }
        val state = when {
            matches.isEmpty() -> dev.tramp.protocol.ResolutionState.UNAVAILABLE
            matches.size == 1 -> dev.tramp.protocol.ResolutionState.RESOLVED
            else -> dev.tramp.protocol.ResolutionState.AMBIGUOUS
        }
        return InstrumentResolution(
            state = state,
            identityKey = identity.key,
            endpoint = matches.singleOrNull(),
            endpoints = matches,
        )
    }

    /**
     * Emits an identity availability change when the resolution actually changed.
     *
     * Called after any device event, so an application watching a remembered instrument sees it
     * become unavailable and available again without polling.
     */
    internal fun publishResolutionFor(identityKey: String?) {
        if (identityKey == null) return
        val identity = synchronized(identityLock) { identityCache[identityKey] } ?: return
        val resolution = resolutionFor(identity)
        val signature = resolution.state.wire + "|" + resolution.endpoints.joinToString(",") { it.id }
        if (resolutionSignatures.put(identityKey, signature) == signature) return
        emitIdentityEvent(
            IdentityEvent(
                type = IdentityChangeKind.AVAILABILITY,
                identityKey = identityKey,
                identity = identity,
                resolution = resolution,
            ),
        )
    }

    private fun emitIdentityEvent(event: IdentityEvent) {
        if (identityWatchers.isEmpty()) return
        dispatchToWorkers {
            for (watcher in identityWatchers) {
                try {
                    watcher(event)
                } catch (e: Throwable) {
                    // Application callbacks never affect connection state.
                }
            }
        }
    }

    /** Publishes a freshly enumerated endpoint list as discovered/updated notifications. */
    private fun publishDeviceSnapshot(list: List<DeviceInfo>) {
        for (device in list) {
            val event = DeviceEvent(
                type = DeviceEventType.DISCOVERED,
                deviceId = device.id,
                revision = device.revision.toLong(),
                device = device,
                identityKey = device.identity?.key,
            )
            dispatchToWorkers {
                devices[device.id]?.onDeviceInfo(device)
                for (watcher in watchers) watcher(DeviceChange(device))
                for (watcher in eventWatchers) watcher(event)
            }
        }
    }

    /** Publishes a freshly enumerated identity list. */
    private fun publishIdentitySnapshot(list: List<IdentityInfo>) {
        for (identity in list) {
            val event = IdentityEvent(
                type = IdentityChangeKind.DISCOVERED,
                identityKey = identity.key,
                identity = identity,
                resolution = resolutionFor(identity),
            )
            emitIdentityEvent(event)
        }
    }

    private fun emitConnection(event: ConnectionEvent) {
        dispatchToWorkers {
            if (connectionWatchers.isEmpty()) return@dispatchToWorkers
            for (watcher in connectionWatchers) {
                try {
                    watcher(event)
                } catch (e: Throwable) {
                    // Application callbacks never affect connection state.
                }
            }
        }
    }

    private fun classifyChanges(previous: DeviceInfo, current: DeviceInfo): Set<DeviceChangeKind> {
        val changes = linkedSetOf<DeviceChangeKind>()
        if (previous.availability != current.availability) {
            changes.add(DeviceChangeKind.AVAILABILITY)
        }
        if (previous.name != current.name ||
            previous.identityStability != current.identityStability ||
            previous.metadataState != current.metadataState ||
            previous.transport != current.transport ||
            previous.format != current.format ||
            previous.defaultProtocol != current.defaultProtocol ||
            previous.activeProtocol != current.activeProtocol ||
            previous.nativeProtocolCode != current.nativeProtocolCode
        ) {
            changes.add(DeviceChangeKind.METADATA)
        }
        if (previous.nativeConnection != current.nativeConnection) {
            changes.add(DeviceChangeKind.NATIVE_CONNECTION)
        }
        if (previous.trampOpen != current.trampOpen) changes.add(DeviceChangeKind.ACCESS)
        val beforePorts = previous.ports
        val afterPorts = current.ports
        if ((beforePorts == null) != (afterPorts == null)) {
            changes.add(DeviceChangeKind.PORTS)
        } else if (beforePorts != null && afterPorts != null) {
            if (beforePorts.size != afterPorts.size) changes.add(DeviceChangeKind.PORTS)
            for (index in beforePorts.indices) {
                val before = beforePorts.getOrNull(index) ?: continue
                val after = afterPorts.getOrNull(index) ?: continue
                if (before.id != after.id ||
                    before.direction != after.direction ||
                    before.number != after.number ||
                    before.name != after.name ||
                    before.availability != after.availability
                ) {
                    changes.add(DeviceChangeKind.PORTS)
                }
                if (before.occupancy != after.occupancy ||
                    before.trampLeases != after.trampLeases
                ) {
                    changes.add(DeviceChangeKind.OWNERSHIP)
                }
            }
        }
        return changes
    }

    /**
     * Handles the end of a session, from any cause.
     *
     * Every server-scoped identifier is discarded: handles, leases, streams and pending write
     * results become invalid immediately and no MIDI is replayed. The logical device references
     * the application holds stay valid. When the lifecycle policy allows it, one bounded
     * recovery attempt is scheduled.
     */
    private fun handleConnectionClosed(reason: String, code: TrampErrorCode) {
        val wasEstablished = established
        val info = serverInfo
        val snapshot = synchronized(lock) {
            if (closed) {
                connection = null
                return@synchronized emptyList<TrampDevice>()
            }
            connection = null
            serverInfo = null
            established = false
            handles.clear()
            streams.clear()
            devices.values.toList()
        }
        for (future in pendingWrites.values) {
            future.complete(
                WriteOutcome(
                    WriteState.UNCERTAIN,
                    TrampException(TrampErrorCode.WRITE_UNCERTAIN, "the connection ended; delivery is unknown"),
                ),
            )
        }
        pendingWrites.clear()
        pendingScans.values.forEach {
            it.completeExceptionally(TrampException(code, "the connection ended: $reason"))
        }
        pendingScans.clear()
        for (device in snapshot) {
            device.onConnectionClosed(reason, code)
        }
        if (closed) return
        // An intentional disconnect has already reported itself and cancelled recovery.
        if (userDisconnect) return
        if (wasEstablished) {
            emitConnection(
                ConnectionEvent(
                    ConnectionState.LOST,
                    reasonCode = code.name,
                    message = reason,
                    serverId = info?.serverId ?: "",
                    serverName = info?.serverName ?: "",
                    epoch = info?.epoch ?: "",
                    transport = "local",
                ),
            )
        } else {
            emitConnection(
                ConnectionEvent(
                    state = when (code) {
                        TrampErrorCode.UNAUTHORIZED -> ConnectionState.AUTHORIZATION_REQUIRED
                        TrampErrorCode.SERVICE_UNAVAILABLE -> ConnectionState.SERVER_UNAVAILABLE
                        else -> ConnectionState.FAILED
                    },
                    reasonCode = code.name,
                    message = reason,
                ),
            )
        }
        // Refresh the identity view: a lost session cannot claim any endpoint is available.
        publishAllIdentitiesUnavailable()
        scheduleRecovery()
    }

    /** Marks every cached identity unavailable after a session loss, without touching storage. */
    private fun publishAllIdentitiesUnavailable() {
        val keys = synchronized(identityLock) { identityCache.keys.toList() }
        if (keys.isEmpty()) return
        dispatchToWorkers {
            for (key in keys) {
                val identity = synchronized(identityLock) { identityCache[key] } ?: continue
                val event = IdentityEvent(
                    type = IdentityChangeKind.AVAILABILITY,
                    identityKey = key,
                    identity = identity.copy(endpointIds = emptyList()),
                    resolution = unavailableResolution(key),
                )
                for (watcher in identityWatchers) {
                    try {
                        watcher(event)
                    } catch (e: Throwable) {
                        // Application callbacks never affect connection state.
                    }
                }
            }
        }
    }


    companion object {
        private const val HEARTBEAT_MS = 2000L
        /** Fallback idle bound used when a lifecycle policy does not override the deadline. */
        private const val CONNECTION_IDLE_FALLBACK_MS = 10000L

        /** Creates a client for the local TRAMP service. */
        fun local(context: Context, config: ClientConfig = ClientConfig()): TrampClient =
            TrampClient(config, IpcTransport(context.applicationContext, config))
    }
}

/** Anything that receives MIDI records for one stream. */
internal interface StreamOwner {
    fun onMidiData(sequence: Long, timestampNs: Long?, payload: MidiPayload)
    fun onStreamEnded(reason: String)
}

/** The result of a clock synchronisation sample set. */
data class ClockEstimate(
    val offsetNanos: Long,
    val roundTripNanos: Long,
    val uncertaintyNanos: Long,
) {
    /** Converts a local monotonic time into the server's MIDI clock. */
    fun toServerTime(localNanos: Long): Long = localNanos + offsetNanos

    /** Converts a server MIDI timestamp into this process's monotonic clock. */
    fun toLocalTime(serverNanos: Long): Long = serverNanos - offsetNanos
}

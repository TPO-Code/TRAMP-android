package dev.tramp.android

import dev.tramp.protocol.DeviceInfo
import dev.tramp.protocol.Format
import dev.tramp.protocol.Json
import dev.tramp.protocol.LeaseInfo
import dev.tramp.protocol.Payload
import dev.tramp.protocol.Ump
import dev.tramp.protocol.asArray
import dev.tramp.protocol.asObj
import dev.tramp.protocol.asString
import dev.tramp.protocol.required
import dev.tramp.protocol.requiredArray
import dev.tramp.protocol.requiredString
import dev.tramp.protocol.splitPayload
import java.io.Closeable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/**
 * A logical MIDI device handle.
 *
 * The object is created without any server or hardware operation and stays usable across access
 * expiry and temporary unavailability: each operation requests only the access it needs, and the
 * server decides whether that access can be granted. Closing the object is terminal.
 */
class TrampDevice internal constructor(
    private val client: TrampClient,
    val id: String,
) : Closeable {
    private val lock = Any()
    private val statusListeners = CopyOnWriteArrayList<(DeviceInfo) -> Unit>()
    private val readers = ConcurrentHashMap<String, PortReader>()
    private var info: DeviceInfo? = client.cachedDevice(id)
    @Volatile private var closed = false
    internal val isClosed: Boolean get() = closed

    // ---------------------------------------------------------------------------------------
    // Metadata and status
    // ---------------------------------------------------------------------------------------

    /**
     * Metadata as last observed. Fetches it once when the device has not been seen yet; an
     * explicit [probe] is required to refresh unknown native metadata.
     */
    fun metadata(): DeviceInfo {
        checkNotClosed()
        info?.let { return it }
        return fetchMetadata()
    }

    fun metadataAsync(callback: (Result<DeviceInfo>) -> Unit) {
        client.submit({ metadata() }, callback)
    }

    /** Refreshes the cached view from `device.get`. */
    fun refreshMetadata(): DeviceInfo {
        checkNotMainThread("refreshMetadata")
        checkNotClosed()
        return fetchMetadata()
    }

    private fun fetchMetadata(): DeviceInfo {
        val body = client.requireConnection().request("device.get", Json.obj("device_id" to Json.str(id)))
        val device = DeviceInfo.fromJson(body.required("device").asObj("device"))
        info = device
        client.updateCache(device)
        return device
    }

    /** Asks the server to refresh unknown metadata with a bounded, hardware-free-returning probe. */
    fun probe(): DeviceInfo {
        checkNotMainThread("probe")
        checkNotClosed()
        val handle = client.handleFor(this)
        val body = client.requireConnection().request("handle.probe", Json.obj("handle_id" to Json.str(handle)))
        val device = DeviceInfo.fromJson(body.required("device").asObj("device"))
        info = device
        client.updateCache(device)
        return device
    }

    fun probeAsync(callback: (Result<DeviceInfo>) -> Unit) {
        client.submit({ probe() }, callback)
    }

    /** The device's own description plus this client's leases. */
    fun status(): DeviceStatus {
        checkNotMainThread("status")
        checkNotClosed()
        val handle = client.handleFor(this)
        val body = client.requireConnection().request("handle.status", Json.obj("handle_id" to Json.str(handle)))
        val device = DeviceInfo.fromJson(body.required("device").asObj("device"))
        info = device
        client.updateCache(device)
        val leases = body.requiredArray("leases").map { LeaseInfo.fromJson(it.asObj("lease")) }
        return DeviceStatus(device, leases)
    }

    fun statusAsync(callback: (Result<DeviceStatus>) -> Unit) {
        client.submit({ status() }, callback)
    }

    /** Observes metadata/status updates for this device. Callbacks run on a worker thread. */
    fun watch(listener: (DeviceInfo) -> Unit): Closeable {
        statusListeners.add(listener)
        return Closeable { statusListeners.remove(listener) }
    }

    // ---------------------------------------------------------------------------------------
    // Access
    // ---------------------------------------------------------------------------------------

    /**
     * Acquires access to the requested ports. This is the only operation besides reads and writes
     * that can claim native hardware, and it claims only the named ports.
     */
    fun connect(portIds: List<String>): List<LeaseInfo> {
        checkNotMainThread("connect")
        checkNotClosed()
        if (portIds.isEmpty()) {
            throw TrampException(TrampErrorCode.INVALID_REQUEST, "at least one port id is required")
        }
        val handle = client.handleFor(this)
        val body = client.requireConnection().request(
            "lease.acquire",
            Json.obj(
                "handle_id" to Json.str(handle),
                "port_ids" to Json.arr(portIds.map { Json.str(it) }),
            ),
        )
        return body.requiredArray("leases").map { LeaseInfo.fromJson(it.asObj("lease")) }
    }

    fun connectAsync(portIds: List<String>, callback: (Result<List<LeaseInfo>>) -> Unit) {
        client.submit({ connect(portIds) }, callback)
    }

    /** Releases access to the given ports, or to every leased port when omitted. */
    fun disconnect(portIds: List<String>? = null) {
        checkNotMainThread("disconnect")
        checkNotClosed()
        val handle = client.handleFor(this)
        val body = LinkedHashMap<String, Json>()
        body["handle_id"] = Json.str(handle)
        if (portIds != null) body["port_ids"] = Json.arr(portIds.map { Json.str(it) })
        client.requireConnection().request("lease.release", Json.obj(body))
        val affected = portIds ?: readers.keys.toList()
        for (portId in affected) {
            readers.remove(portId)?.stop()
        }
    }

    fun disconnectAsync(portIds: List<String>? = null, callback: (Result<Unit>) -> Unit) {
        client.submit({ disconnect(portIds) }, callback)
    }

    // ---------------------------------------------------------------------------------------
    // Reading
    // ---------------------------------------------------------------------------------------

    /**
     * Reads up to [maxItems] records, waiting at most [timeoutMs] for the first one.
     *
     * The stream starts implicitly. An empty result means "no data yet", which is not a device
     * failure. Data is delivered independently to every reader.
     */
    fun read(portId: String, timeoutMs: Long = 0, maxItems: Int = 16): List<MidiEvent> {
        checkNotMainThread("read")
        checkNotClosed()
        require(maxItems > 0) { "maxItems must be positive" }
        val reader = readerFor(portId)
        reader.ensureStarted()
        val sink = reader.pollingSink(client.config.readQueueRecords)
        return sink.drain(timeoutMs, maxItems)
    }

    fun readAsync(portId: String, timeoutMs: Long = 0, maxItems: Int = 16, callback: (Result<List<MidiEvent>>) -> Unit) {
        client.submit({ read(portId, timeoutMs, maxItems) }, callback)
    }

    /**
     * Starts a subscription with its own bounded queue. Each subscription receives every record
     * independently of other readers; callbacks never run under an internal lock or on the
     * transport thread.
     */
    fun subscribe(portId: String, listener: MidiListener): Subscription {
        checkNotMainThread("subscribe")
        checkNotClosed()
        val reader = readerFor(portId)
        reader.ensureStarted()
        val sink = CallbackSink(portId, client.config.callbackQueueRecords, listener)
        reader.addSink(sink)
        sink.start()
        return Subscription {
            reader.removeSink(sink)
            sink.close()
        }
    }

    /** Stops the stream for a port and releases its read lease. */
    fun stopRead(portId: String) {
        checkNotClosed()
        readers.remove(portId)?.stop()
    }

    // ---------------------------------------------------------------------------------------
    // Writing
    // ---------------------------------------------------------------------------------------

    /**
     * Writes one complete transaction.
     *
     * [atNanos] is a server MIDI-clock timestamp; null means immediate. A successful return means
     * the server accepted and validated the transaction, not that the instrument received it -
     * observe [WriteReceipt.await] for the terminal outcome. Writes are never retried.
     */
    fun write(portId: String, payload: MidiPayload, atNanos: Long? = null): WriteReceipt {
        checkNotMainThread("write")
        checkNotClosed()
        val expectedFormat = endpointFormat()
        if (expectedFormat != Format.UNKNOWN && payload.format != expectedFormat) {
            throw TrampException(
                TrampErrorCode.UNSUPPORTED_FORMAT,
                "the endpoint uses ${expectedFormat.wire}, the payload is ${payload.format.wire}",
            )
        }
        val handle = client.handleFor(this)
        val limits = client.limits()
        if (payload.sizeBytes > limits.writeBytes) {
            throw TrampException(
                TrampErrorCode.RESOURCE_LIMIT,
                "transaction of ${payload.sizeBytes} bytes exceeds write_bytes (${limits.writeBytes})",
            )
        }
        if (atNanos != null && !client.serverInfo()!!.supportsScheduledWrite) {
            throw TrampException(TrampErrorCode.UNSUPPORTED_OPERATION, "the server does not support scheduled writes")
        }
        val accepted = if (payload.sizeBytes <= limits.chunkBytes) {
            client.requireConnection().request("write.send", transactionBody(handle, portId, payload, atNanos))
        } else {
            stagedWrite(handle, portId, payload, atNanos, limits.chunkBytes)
        }
        val writeId = accepted.requiredString("write_id")
        val state = WriteState.fromWire(accepted.requiredString("state")) ?: WriteState.ACCEPTED
        val completion = CompletableFuture<WriteOutcome>()
        client.registerWrite(writeId, completion)
        return WriteReceipt(writeId, state, completion)
    }

    fun writeAsync(portId: String, payload: MidiPayload, atNanos: Long? = null, callback: (Result<WriteReceipt>) -> Unit) {
        client.submit({ write(portId, payload, atNanos) }, callback)
    }

    private fun stagedWrite(
        handle: String,
        portId: String,
        payload: MidiPayload,
        atNanos: Long?,
        chunkBytes: Int,
    ): Json.Obj {
        val protocol = client.requireConnection()
        val beginBody = LinkedHashMap<String, Json>()
        beginBody["handle_id"] = Json.str(handle)
        beginBody["port_id"] = Json.str(portId)
        beginBody["format"] = Json.str(payload.format.wire)
        beginBody["total_bytes"] = Json.num(payload.sizeBytes.toLong())
        beginBody["at_ns"] = atNanos?.let { Json.str(it.toULong().toString()) } ?: Json.Null
        val begin = protocol.request("write.begin", Json.obj(beginBody))
        val writeId = begin.requiredString("write_id")
        var offset = 0
        try {
            for (chunk in splitPayload(payload.format, payload.toPayload(), chunkBytes)) {
                val chunkBody = LinkedHashMap<String, Json>()
                chunkBody["write_id"] = Json.str(writeId)
                chunkBody["offset_bytes"] = Json.num(offset.toLong())
                chunk.writeJsonBody(chunkBody)
                protocol.request("write.chunk", Json.obj(chunkBody))
                offset += chunk.sizeBytes
            }
            if (offset != payload.sizeBytes) {
                throw TrampException(
                    TrampErrorCode.RESOURCE_LIMIT,
                    "the transaction cannot be split within chunk_bytes",
                )
            }
            return protocol.request("write.commit", Json.obj("write_id" to Json.str(writeId)))
        } catch (e: Throwable) {
            runCatching { protocol.request("write.cancel", Json.obj("write_id" to Json.str(writeId))) }
            throw e
        }
    }

    private fun transactionBody(handle: String, portId: String, payload: MidiPayload, atNanos: Long?): Json.Obj {
        val body = LinkedHashMap<String, Json>()
        body["handle_id"] = Json.str(handle)
        body["port_id"] = Json.str(portId)
        body["format"] = Json.str(payload.format.wire)
        payload.toPayload().writeJsonBody(body)
        body["at_ns"] = atNanos?.let { Json.str(it.toULong().toString()) } ?: Json.Null
        return Json.obj(body)
    }

    // ---------------------------------------------------------------------------------------
    // Lifetime
    // ---------------------------------------------------------------------------------------

    /** Releases this client's access and marks the object terminal. Idempotent. */
    override fun close() {
        closeInternal()
    }

    internal fun closeInternal() {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        val handle = client.detachDevice(this)
        for (reader in readers.values.toList()) {
            reader.stop()
        }
        readers.clear()
        statusListeners.clear()
        if (handle != null) {
            runCatching {
                handle.connection.request("handle.close", Json.obj("handle_id" to Json.str(handle.id)))
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Internal event sinks
    // ---------------------------------------------------------------------------------------

    internal fun onDeviceInfo(device: DeviceInfo) {
        info = device
        for (listener in statusListeners) {
            runCatching { listener(device) }
        }
    }

    internal fun onLeaseEnded(leaseId: String, reason: String) {
        for (reader in readers.values) {
            if (reader.leaseId == leaseId) {
                reader.remoteEnded(reason)
            }
        }
    }

    internal fun onLeasesExpired(leaseIds: Set<String>) {
        for (reader in readers.values) {
            val lease = reader.leaseId ?: continue
            if (leaseIds.contains(lease)) {
                reader.remoteEnded("LEASE_EXPIRED")
            }
        }
    }

    internal fun onConnectionClosed(reason: String, code: TrampErrorCode) {
        for (reader in readers.values.toList()) {
            reader.localClosed(reason)
        }
        readers.clear()
    }

    private fun endpointFormat(): Format {
        info?.let { return it.format }
        return runCatching { metadata().format }.getOrDefault(Format.UNKNOWN)
    }

    internal fun checkNotClosed() {
        if (closed) throw TrampException(TrampErrorCode.CLOSED, "the device object is closed")
    }

    private fun checkNotMainThread(operation: String) {
        val looper = android.os.Looper.myLooper() ?: return
        if (looper == android.os.Looper.getMainLooper()) {
            throw IllegalStateException(
                "$operation blocks; call it from a worker thread, or use its Async variant",
            )
        }
    }

    private fun readerFor(portId: String): PortReader = readers.computeIfAbsent(portId) { PortReader(it) }

    // ---------------------------------------------------------------------------------------

    /** One stream per port, with independent delivery to every local consumer. */
    private inner class PortReader(val portId: String) : StreamOwner {
        @Volatile var streamId: String? = null
        @Volatile var leaseId: String? = null
        @Volatile var format: Format = Format.UNKNOWN
        private val sinks = CopyOnWriteArrayList<ReadSink>()
        private var pollingSink: QueueSink? = null
        @Volatile private var overflow: TrampException? = null
        @Volatile private var endedReason: String? = null

        fun ensureStarted() {
            if (streamId != null) return
            synchronized(this) {
                if (streamId != null) return
                val handle = client.handleFor(this@TrampDevice)
                val body = client.requireConnection().request(
                    "read.start",
                    Json.obj("handle_id" to Json.str(handle), "port_id" to Json.str(portId)),
                )
                val newStreamId = body.requiredString("stream_id")
                streamId = newStreamId
                format = Format.fromWire(body.requiredString("format")) ?: Format.UNKNOWN
                leaseId = (body.fields["lease"] as? Json.Obj)?.let { lease ->
                    (lease.fields["lease_id"] as? Json.Str)?.value
                }
                leaseId?.let { client.requireConnection().registerReadLease(it) }
                client.registerStream(newStreamId, this)
            }
        }

        fun pollingSink(capacity: Int): QueueSink {
            synchronized(this) {
                pollingSink?.let { return it }
                val sink = QueueSink(portId, capacity)
                sinks.add(sink)
                pollingSink = sink
                return sink
            }
        }

        fun addSink(sink: ReadSink) {
            sinks.add(sink)
        }

        fun removeSink(sink: ReadSink) {
            sinks.remove(sink)
            if (sink === pollingSink) pollingSink = null
            if (sinks.isEmpty()) {
                // The application stopped every consumer for this port.
                readers.remove(portId)
                stop()
            }
        }

        override fun onMidiData(sequence: Long, timestampNs: Long?, payload: MidiPayload) {
            val event = MidiEvent(portId, sequence, timestampNs, payload)
            for (sink in sinks) {
                if (!sink.offer(event)) {
                    markOverflow()
                    return
                }
            }
        }

        override fun onStreamEnded(reason: String) {
            remoteEnded(reason)
        }

        fun remoteEnded(reason: String) {
            if (endedReason != null) return
            endedReason = reason
            val current = streamId
            streamId = null
            if (current != null) client.unregisterStream(current)
            releaseLease()
            for (sink in sinks) sink.onClosed(reason)
            sinks.clear()
        }

        fun localClosed(reason: String) {
            if (endedReason != null) return
            endedReason = reason
            streamId = null
            releaseLease()
            for (sink in sinks) sink.onClosed(reason)
            sinks.clear()
        }

        fun markOverflow() {
            if (overflow != null) return
            val error = TrampException(
                TrampErrorCode.BUFFER_OVERFLOW,
                "the local read queue for port $portId overflowed",
            )
            overflow = error
            for (sink in sinks) sink.onError(error)
            stop()
        }

        fun stop() {
            val current = synchronized(this) {
                val value = streamId
                streamId = null
                value
            }
            if (current != null) {
                client.unregisterStream(current)
                runCatching {
                    client.requireConnection().request("read.stop", Json.obj("stream_id" to Json.str(current)))
                }
            }
            releaseLease()
            for (sink in sinks) sink.onClosed("stopped")
            sinks.clear()
        }

        private fun releaseLease() {
            val lease = leaseId ?: return
            leaseId = null
            client.requireConnectionOrNull()?.unregisterReadLease(lease)
        }

        internal fun overflowError(): TrampException? = overflow
    }

    private interface ReadSink {
        fun offer(event: MidiEvent): Boolean
        fun onError(error: TrampException)
        fun onClosed(reason: String)
    }

    /** Bounded queue for polling readers. */
    private class QueueSink(val portId: String, private val capacity: Int) : ReadSink {
        private val monitor = Object()
        private val queue = ArrayDeque<MidiEvent>()
        private var error: TrampException? = null
        private var closedReason: String? = null

        override fun offer(event: MidiEvent): Boolean = synchronized(monitor) {
            if (queue.size >= capacity) return false
            queue.addLast(event)
            monitor.notifyAll()
            true
        }

        override fun onError(error: TrampException) {
            synchronized(monitor) {
                this.error = error
                monitor.notifyAll()
            }
        }

        override fun onClosed(reason: String) {
            synchronized(monitor) {
                closedReason = reason
                monitor.notifyAll()
            }
        }

        fun drain(timeoutMs: Long, maxItems: Int): List<MidiEvent> {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            synchronized(monitor) {
                while (queue.isEmpty() && error == null && closedReason == null) {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0) break
                    monitor.wait(maxOf(1L, TimeUnit.NANOSECONDS.toMillis(remaining)))
                }
                error?.let { throw it }
                if (queue.isEmpty() && closedReason != null) {
                    throw TrampException(TrampErrorCode.DISCONNECTED, "the stream ended: $closedReason")
                }
                val result = ArrayList<MidiEvent>(maxItems)
                while (result.size < maxItems && queue.isNotEmpty()) {
                    result.add(queue.removeFirst())
                }
                return result
            }
        }
    }

    /** Bounded queue with a dedicated delivery thread for subscriptions. */
    private class CallbackSink(
        private val portId: String,
        private val capacity: Int,
        private val listener: MidiListener,
    ) : ReadSink {
        private val monitor = Object()
        private val queue = ArrayDeque<MidiEvent>()
        private var error: TrampException? = null
        private var closedReason: String? = null
        private var stopped = false
        private val worker = thread(start = false, isDaemon = true, name = "tramp-subscription-$portId") {
            deliverLoop()
        }

        fun start() {
            worker.start()
        }

        override fun offer(event: MidiEvent): Boolean = synchronized(monitor) {
            if (stopped) return true
            if (queue.size >= capacity) return false
            queue.addLast(event)
            monitor.notifyAll()
            true
        }

        override fun onError(error: TrampException) {
            synchronized(monitor) {
                if (stopped) return
                this.error = error
                monitor.notifyAll()
            }
        }

        override fun onClosed(reason: String) {
            synchronized(monitor) {
                if (stopped) return
                closedReason = reason
                monitor.notifyAll()
            }
        }

        fun close() {
            synchronized(monitor) {
                stopped = true
                queue.clear()
                monitor.notifyAll()
            }
        }

        private fun deliverLoop() {
            while (true) {
                var event: MidiEvent? = null
                var failure: TrampException? = null
                var closed: String? = null
                synchronized(monitor) {
                    while (!stopped && queue.isEmpty() && error == null && closedReason == null) {
                        monitor.wait()
                    }
                    if (stopped) return
                    event = queue.removeFirstOrNull()
                    if (event == null) {
                        failure = error
                        closed = closedReason
                        stopped = true
                    }
                }
                try {
                    when {
                        event != null -> listener.onEvent(event!!)
                        failure != null -> {
                            listener.onError(failure!!)
                            return
                        }
                        else -> {
                            listener.onClosed(closed ?: "ended")
                            return
                        }
                    }
                } catch (e: Throwable) {
                    // A consumer exception must not kill the delivery thread silently.
                    return
                }
            }
        }
    }
}

/** A device's description together with this client's leases. */
data class DeviceStatus(
    val device: DeviceInfo,
    val leases: List<LeaseInfo>,
)

/** An active subscription. Closing it stops only this consumer. */
class Subscription internal constructor(
    private val onClose: () -> Unit,
) : Closeable {
    @Volatile private var closed = false

    val isClosed: Boolean get() = closed

    override fun close() {
        if (closed) return
        closed = true
        onClose()
    }
}

/** The acceptance receipt of a write transaction. */
class WriteReceipt internal constructor(
    val writeId: String,
    val acceptedState: WriteState,
    private val completion: CompletableFuture<WriteOutcome>,
) {
    /** Waits for the terminal outcome. A timeout is not a delivery failure, only an unknown one. */
    fun await(timeoutMs: Long = 30000): WriteOutcome {
        try {
            return completion.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            throw TrampException(
                TrampErrorCode.TIMEOUT,
                "no terminal write state within $timeoutMs ms; delivery is unknown",
            )
        } catch (e: Exception) {
            throw TrampException(TrampErrorCode.WRITE_UNCERTAIN, "the write outcome is unknown", cause = e)
        }
    }

    /** Observes the terminal outcome without blocking; the callback runs on a worker. */
    fun onCompleted(callback: (WriteOutcome) -> Unit) {
        completion.whenComplete { outcome, error ->
            callback(
                outcome ?: WriteOutcome(
                    WriteState.UNCERTAIN,
                    TrampException(TrampErrorCode.WRITE_UNCERTAIN, error?.message ?: "the write outcome is unknown"),
                ),
            )
        }
    }

    val isTerminal: Boolean get() = completion.isDone
}

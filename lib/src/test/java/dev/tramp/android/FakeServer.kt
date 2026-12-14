package dev.tramp.android

import dev.tramp.protocol.Availability
import dev.tramp.protocol.DeviceInfo
import dev.tramp.protocol.DeviceIdentity
import dev.tramp.protocol.ErrorCode
import dev.tramp.protocol.Format
import dev.tramp.protocol.IdentityInfo
import dev.tramp.protocol.IdentityScope
import dev.tramp.protocol.IdentityStability
import dev.tramp.protocol.Json
import dev.tramp.protocol.LeaseState
import dev.tramp.protocol.MetadataState
import dev.tramp.protocol.MidiProtocol
import dev.tramp.protocol.NativeConnection
import dev.tramp.protocol.PortDirection
import dev.tramp.protocol.PortInfo
import dev.tramp.protocol.PortOccupancy
import dev.tramp.protocol.Protocol
import dev.tramp.protocol.Record
import dev.tramp.protocol.Wire
import dev.tramp.protocol.WireError
import dev.tramp.protocol.asArray
import dev.tramp.protocol.asObj
import dev.tramp.protocol.asString
import dev.tramp.protocol.asLong
import dev.tramp.protocol.required
import dev.tramp.protocol.requiredString
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A scripted server-side implementation of the documented contract, used to test the client
 * library without Android and without the server repository. It is deliberately minimal: it
 * answers the operations under test and records what the client sent.
 */
internal class FakeServer : TrampTransport {
    val requests = CopyOnWriteArrayList<Request>()
    var listener: TransportListener? = null
    var closed = false
    var failNext: Pair<String, WireError>? = null
    var completeWritesImmediately = true
    var silent = false
    var helloFormats = listOf(Format.MIDI1_BYTES, Format.UMP)
    var simulatedBackend = true
    var beforeCloseReply: (() -> Unit)? = null
    var beforeOpenReply: (() -> Unit)? = null

    private var handleCounter = 0
    private var leaseCounter = 0
    private var streamCounter = 0
    private var writeCounter = 0
    val leases = java.util.concurrent.ConcurrentHashMap<String, Lease>()
    val streams = java.util.concurrent.ConcurrentHashMap<String, Stream>()
    val handleDevices = java.util.concurrent.ConcurrentHashMap<String, String>()
    val writeRequests = CopyOnWriteArrayList<WriteRequest>()
    val clockOffsetNanos = 5_000_000L

    data class Request(val op: String, val body: Json.Obj)
    data class Lease(val leaseId: String, val handleId: String, val portId: String, val direction: PortDirection)
    data class Stream(val streamId: String, val handleId: String, val portId: String, val leaseId: String)
    data class WriteRequest(val writeId: String, val portId: String, val format: Format, val bytes: ByteArray)

    val devices = listOf(
        deviceInfo(
            id = "dev:bytes",
            name = "Byte synth",
            format = Format.MIDI1_BYTES,
            protocol = MidiProtocol.MIDI1,
            ports = listOf(PortDirection.INPUT, PortDirection.OUTPUT),
            identityKey = "usb:0499:160f",
        ),
        deviceInfo(
            id = "dev:ump",
            name = "UMP synth",
            format = Format.UMP,
            protocol = MidiProtocol.MIDI2,
            ports = listOf(PortDirection.INPUT, PortDirection.OUTPUT),
            identityKey = "usb:0499:160f",
        ),
    )

    /** Availability overrides used by identity-resolution tests. */
    private val availability = java.util.concurrent.ConcurrentHashMap<String, Availability>()

    /** Identity records the fake server remembers. */
    val identities = java.util.concurrent.CopyOnWriteArrayList<IdentityInfo>(
        listOf(
            IdentityInfo(
                key = "usb:0499:160f",
                scope = IdentityScope.MODEL,
                stable = true,
                remembered = true,
                name = "Digital Piano",
                manufacturer = "Yamaha Corporation",
                model = "Digital Piano",
                vendorId = 0x0499,
                productId = 0x160F,
                serialPresent = false,
                collision = false,
                lastSeenNs = 1uL,
                endpointIds = emptyList(),
            ),
        ),
    )

    fun setAvailability(deviceId: String, value: Availability) {
        availability[deviceId] = value
    }

    private fun effectiveAvailability(device: DeviceInfo): Availability =
        availability[device.id] ?: device.availability

    private fun identityRecords(): List<IdentityInfo> = identities.map { record ->
        record.copy(endpointIds = identifiers(record.key).map { it.id })
    }

    private fun identifiers(key: String): List<DeviceInfo> =
        devices.filter { it.identity?.key == key && effectiveAvailability(it) == Availability.AVAILABLE }

    override fun open(listener: TransportListener): TransportConnection {
        this.listener = listener
        closed = false
        return object : TransportConnection {
            override fun send(record: ByteArray) = handle(record)

            override fun close() {
                closed = true
            }
        }
    }

    private fun handle(record: ByteArray) {
        if (closed) return
        if (silent) return
        val decoded = Wire.decode(String(record, Charsets.UTF_8))
        if (decoded !is Record.Request) return
        requests.add(Request(decoded.op, decoded.body))
        val injected = failNext
        if (injected != null && injected.first == decoded.op) {
            failNext = null
            error(decoded.id, injected.second)
            return
        }
        val handleId = (decoded.body.fields["handle_id"] as? Json.Str)?.value
        if (handleId != null && decoded.op != "handle.close" && !handleDevices.containsKey(handleId)) {
            error(decoded.id, WireError(ErrorCode.STALE_SESSION, "handle is closed"))
            return
        }
        when (decoded.op) {
            "hello" -> ok(decoded.id, helloBody())
            "devices.list" -> ok(
                decoded.id,
                Json.obj(
                    "revision" to Json.str("3"),
                    "devices" to Json.arr(devices.map { it.toJson() }),
                ),
            )
            "devices.scan" -> {
                val scanId = "scan-1"
                ok(decoded.id, Json.obj("scan_id" to Json.str(scanId)))
                emit(
                    "scan.finished",
                    Json.obj("scan_id" to Json.str(scanId), "ok" to Json.bool(true), "error" to Json.Null),
                )
            }
            "devices.identities" -> ok(
                decoded.id,
                Json.obj(
                    "revision" to Json.str("3"),
                    "identities" to Json.arr(identityRecords().map { it.toJson() }),
                ),
            )
            "devices.resolve" -> {
                val key = decoded.body.requiredString("identity_key")
                val record = identityRecords().firstOrNull { it.key == key }
                if (record == null) {
                    error(decoded.id, WireError(ErrorCode.UNKNOWN_DEVICE, "unknown identity"))
                } else {
                    val wireFormat = decoded.body.fields["format"]?.let { (it as? dev.tramp.protocol.Json.Str)?.value }
                    val matches = identifiers(key).filter { device ->
                        wireFormat == null || device.format.wire == wireFormat
                    }
                    val state = when {
                        matches.isEmpty() -> "unavailable"
                        matches.size == 1 -> "resolved"
                        else -> "ambiguous"
                    }
                    ok(
                        decoded.id,
                        Json.obj(
                            "identity_key" to Json.str(key),
                            "state" to Json.str(state),
                            "endpoint" to (matches.singleOrNull()?.let { it.toJson() } ?: Json.Null),
                            "endpoints" to Json.arr(matches.map { it.toJson() }),
                        ),
                    )
                }
            }
            "devices.remember", "devices.forget" -> ok(decoded.id, Json.obj())
            "device.get" -> {
                val id = decoded.body.requiredString("device_id")
                val device = devices.firstOrNull { it.id == id }
                if (device == null) {
                    error(decoded.id, WireError(ErrorCode.UNKNOWN_DEVICE, "unknown device"))
                } else {
                    ok(decoded.id, Json.obj("device" to device.toJson()))
                }
            }
            "handle.open" -> {
                val id = decoded.body.requiredString("device_id")
                val device = devices.firstOrNull { it.id == id }
                if (device == null) {
                    error(decoded.id, WireError(ErrorCode.UNKNOWN_DEVICE, "unknown device"))
                } else {
                    handleCounter++
                    handleDevices["handle-$handleCounter"] = id
                    beforeOpenReply?.invoke()
                    ok(
                        decoded.id,
                        Json.obj(
                            "handle_id" to Json.str("handle-$handleCounter"),
                            "device" to device.toJson(),
                        ),
                    )
                }
            }
            "handle.status" -> {
                val handleId = decoded.body.requiredString("handle_id")
                val held = leases.values.filter { it.handleId == handleId }
                val deviceId = handleDevices[handleId] ?: devices.first().id
                ok(
                    decoded.id,
                    Json.obj(
                        "device" to devices.first { it.id == deviceId }.toJson(),
                        "leases" to Json.arr(held.map { leaseJson(it) }),
                    ),
                )
            }
            "handle.probe" -> {
                val handleId = decoded.body.requiredString("handle_id")
                val deviceId = handleDevices[handleId] ?: devices.first().id
                ok(decoded.id, Json.obj("device" to devices.first { it.id == deviceId }.toJson()))
            }
            "handle.close" -> {
                val handleId = decoded.body.requiredString("handle_id")
                leases.entries.removeIf { it.value.handleId == handleId }
                streams.entries.removeIf { it.value.handleId == handleId }
                handleDevices.remove(handleId)
                beforeCloseReply?.invoke()
                ok(decoded.id, Json.obj())
            }
            "lease.acquire" -> {
                val handleId = decoded.body.requiredString("handle_id")
                val portIds = decoded.body.required("port_ids").asArray("port_ids").map { it.asString("port_id") }
                val acquired = portIds.map { portId ->
                    val existing = leases.values.firstOrNull { it.handleId == handleId && it.portId == portId }
                    if (existing != null) {
                        existing
                    } else {
                        leaseCounter++
                        val direction = if (portId.startsWith("in")) PortDirection.INPUT else PortDirection.OUTPUT
                        Lease("lease-$leaseCounter", handleId, portId, direction).also { leases[it.leaseId] = it }
                    }
                }
                ok(decoded.id, Json.obj("leases" to Json.arr(acquired.map { leaseJson(it) })))
            }
            "lease.release" -> {
                val handleId = decoded.body.requiredString("handle_id")
                val portIds = (decoded.body.fields["port_ids"] as? Json.Arr)?.items?.mapNotNull { (it as? Json.Str)?.value }
                leases.entries.removeIf { entry ->
                    entry.value.handleId == handleId && (portIds == null || portIds.contains(entry.value.portId))
                }
                ok(decoded.id, Json.obj())
            }
            "heartbeat" -> {
                val ids = decoded.body.required("read_lease_ids").asArray("read_lease_ids").map { it.asString("lease") }
                val active = ids.mapNotNull { leases[it] }
                val expired = ids.filter { !leases.containsKey(it) }
                ok(
                    decoded.id,
                    Json.obj(
                        "leases" to Json.arr(active.map { leaseJson(it) }),
                        "expired_lease_ids" to Json.arr(expired.map { Json.str(it) }),
                    ),
                )
            }
            "read.start" -> {
                val handleId = decoded.body.requiredString("handle_id")
                val portId = decoded.body.requiredString("port_id")
                val existing = streams.values.firstOrNull { it.handleId == handleId && it.portId == portId }
                val stream = existing ?: run {
                    leaseCounter++
                    val lease = Lease("lease-$leaseCounter", handleId, portId, PortDirection.OUTPUT)
                    leases[lease.leaseId] = lease
                    streamCounter++
                    Stream("stream-$streamCounter", handleId, portId, lease.leaseId).also { streams[it.streamId] = it }
                }
                val device = devices.first { it.id == (handleDevices[handleId] ?: devices.first().id) }
                ok(
                    decoded.id,
                    Json.obj(
                        "stream_id" to Json.str(stream.streamId),
                        "lease" to leaseJson(leases[stream.leaseId]!!),
                        "format" to Json.str(device.format.wire),
                    ),
                )
            }
            "read.stop" -> {
                val streamId = decoded.body.requiredString("stream_id")
                val stream = streams.remove(streamId)
                if (stream != null) leases.remove(stream.leaseId)
                ok(decoded.id, Json.obj())
            }
            "write.send" -> {
                writeCounter++
                val writeId = "write-$writeCounter"
                val format = Format.fromWire(decoded.body.requiredString("format")) ?: Format.MIDI1_BYTES
                writeRequests.add(
                    WriteRequest(
                        writeId,
                        decoded.body.requiredString("port_id"),
                        format,
                        bytesOf(decoded.body),
                    ),
                )
                ok(decoded.id, Json.obj("write_id" to Json.str(writeId), "state" to Json.str("accepted")))
                if (completeWritesImmediately) completeWrite(writeId, "submitted", null)
            }
            "write.begin" -> {
                writeCounter++
                val writeId = "write-$writeCounter"
                pendingWrites[writeId] = ByteArray(decoded.body.required("total_bytes").asLong("total_bytes").toInt())
                pendingOffsets[writeId] = 0
                pendingMeta[writeId] = decoded.body.requiredString("port_id") to
                    (Format.fromWire(decoded.body.requiredString("format")) ?: Format.MIDI1_BYTES)
                ok(decoded.id, Json.obj("write_id" to Json.str(writeId)))
            }
            "write.chunk" -> {
                val writeId = decoded.body.requiredString("write_id")
                val offset = decoded.body.required("offset_bytes").asLong("offset_bytes").toInt()
                val chunk = bytesOf(decoded.body)
                val buffer = pendingWrites[writeId] ?: ByteArray(0)
                System.arraycopy(chunk, 0, buffer, offset, chunk.size)
                pendingOffsets[writeId] = offset + chunk.size
                ok(decoded.id, Json.obj("received_bytes" to Json.num(pendingOffsets[writeId]!!.toLong())))
            }
            "write.commit" -> {
                val writeId = decoded.body.requiredString("write_id")
                val buffer = pendingWrites.remove(writeId) ?: ByteArray(0)
                pendingOffsets.remove(writeId)
                val (portId, format) = pendingMeta.remove(writeId) ?: ("in0" to Format.MIDI1_BYTES)
                writeRequests.add(WriteRequest(writeId, portId, format, buffer))
                ok(decoded.id, Json.obj("write_id" to Json.str(writeId), "state" to Json.str("accepted")))
                if (completeWritesImmediately) completeWrite(writeId, "submitted", null)
            }
            "write.cancel" -> ok(decoded.id, Json.obj("state" to Json.str("cancelled")))
            "write.status" -> ok(
                decoded.id,
                Json.obj(
                    "write_id" to Json.str(decoded.body.requiredString("write_id")),
                    "state" to Json.str("submitted"),
                    "error" to Json.Null,
                ),
            )
            "clock.sync" -> {
                val clientSend = decoded.body.requiredString("client_send_ns").toLong()
                ok(
                    decoded.id,
                    Json.obj(
                        "client_send_ns" to Json.str(clientSend.toString()),
                        "server_receive_ns" to Json.str((clientSend + clockOffsetNanos).toString()),
                        "server_send_ns" to Json.str((clientSend + clockOffsetNanos + 1000).toString()),
                    ),
                )
            }
            else -> error(decoded.id, WireError(ErrorCode.UNSUPPORTED_OPERATION, "unsupported ${decoded.op}"))
        }
    }

    private val pendingWrites = HashMap<String, ByteArray>()
    private val pendingOffsets = HashMap<String, Int>()
    private val pendingMeta = HashMap<String, Pair<String, Format>>()

    private fun bytesOf(body: Json.Obj): ByteArray {
        val raw = (body.fields["bytes"] as? Json.Str)?.value
        if (raw != null) return java.util.Base64.getDecoder().decode(raw)
        val words = (body.fields["words"] as? Json.Arr)?.items?.map { (it as Json.Num).value.toInt() } ?: emptyList()
        val bytes = ByteArray(words.size * 4)
        words.forEachIndexed { index, word ->
            bytes[index * 4] = (word ushr 24).toByte()
            bytes[index * 4 + 1] = (word ushr 16).toByte()
            bytes[index * 4 + 2] = (word ushr 8).toByte()
            bytes[index * 4 + 3] = word.toByte()
        }
        return bytes
    }

    private fun deviceIdOfPort(portId: String): String = if (portId.contains("ump")) "dev:ump" else "dev:bytes"

    private fun helloBody(): Json.Obj = Json.obj(
        "version" to Protocol.versionJson(Protocol.WIRE_VERSION),
        "server_id" to Json.str("server-fake"),
        "epoch" to Json.str("epoch-fake"),
        "connection_id" to Json.str("connection-fake"),
        "formats" to Json.arr(helloFormats.map { Json.str(it.wire) }),
        "capabilities" to Json.obj(
            "scheduled_write" to Json.bool(true),
            "snapshot" to Json.bool(false),
            "device_watch" to Json.bool(true),
            "simulated_backend" to Json.bool(simulatedBackend),
        ),
        "limits" to Json.obj(
            "frame_bytes" to Json.num(262144),
            "chunk_bytes" to Json.num(64),
            "write_bytes" to Json.num(4096),
            "read_queue_bytes" to Json.num(1024),
            "read_queue_records" to Json.num(64),
            "max_handles" to Json.num(16),
            "max_pending_requests" to Json.num(64),
            "max_writes_per_connection" to Json.num(16),
            "max_staging_bytes" to Json.num(8192),
            "max_schedule_ahead_ms" to Json.num(30000),
        ),
        "timers" to Json.obj(
            "heartbeat_ms" to Json.num(2000),
            "connection_idle_ms" to Json.num(10000),
            "read_lease_ms" to Json.num(10000),
            "write_idle_ms" to Json.num(3000),
            "acquire_timeout_ms" to Json.num(5000),
            "staging_idle_ms" to Json.num(5000),
            "staging_max_ms" to Json.num(30000),
        ),
    )

    private fun leaseJson(lease: Lease): Json.Obj = Json.obj(
        "lease_id" to Json.str(lease.leaseId),
        "handle_id" to Json.str(lease.handleId),
        "port_id" to Json.str(lease.portId),
        "direction" to Json.str(lease.direction.wire),
        "state" to Json.str(LeaseState.ACTIVE.wire),
        "remaining_ms" to Json.num(5000),
    )

    private fun ok(id: String, body: Json.Obj) {
        listener?.onRecord(Wire.okResponse(id, body).toByteArray(Charsets.UTF_8))
    }

    private fun error(id: String, error: WireError) {
        listener?.onRecord(Wire.errorResponse(id, error).toByteArray(Charsets.UTF_8))
    }

    fun emit(event: String, body: Json.Obj) {
        listener?.onRecord(Wire.event(event, body).toByteArray(Charsets.UTF_8))
    }

    fun completeWrite(writeId: String, state: String, error: Json.Obj?) {
        emit(
            "write.completed",
            Json.obj(
                "write_id" to Json.str(writeId),
                "state" to Json.str(state),
                "error" to (error ?: Json.Null),
            ),
        )
    }

    fun emitMidi(streamId: String, sequence: Long, timestampNs: Long?, payload: dev.tramp.protocol.Payload) {
        val fields = LinkedHashMap<String, Json>()
        fields["stream_id"] = Json.str(streamId)
        fields["sequence"] = Json.str(sequence.toString())
        fields["timestamp_ns"] = timestampNs?.let { Json.str(it.toString()) } ?: Json.Null
        fields["format"] = Json.str(payload.format.wire)
        payload.writeJsonBody(fields)
        emit("midi.data", Json.obj(fields))
    }

    fun kill() {
        closed = true
        listener?.onClosed("fake server died")
    }

    fun ops(): List<String> = requests.map { it.op }

    private fun deviceInfo(
        id: String,
        name: String,
        format: Format,
        protocol: MidiProtocol,
        ports: List<PortDirection>,
        identityKey: String? = null,
    ): DeviceInfo = DeviceInfo(
        id = id,
        name = name,
        identityStability = IdentityStability.PERSISTENT,
        availability = Availability.AVAILABLE,
        nativeConnection = NativeConnection.UNKNOWN,
        trampOpen = false,
        lastSeenNs = 1uL,
        metadataState = MetadataState.COMPLETE,
        revision = 1uL,
        transport = "simulated",
        format = format,
        defaultProtocol = protocol,
        activeProtocol = MidiProtocol.UNKNOWN,
        nativeProtocolCode = null,
        simulated = true,
        ports = buildList {
            var inputs = 0
            var outputs = 0
            for (direction in ports) {
                val number = if (direction == PortDirection.INPUT) inputs++ else outputs++
                add(
                    PortInfo(
                        id = (if (direction == PortDirection.INPUT) "in" else "out") + number,
                        direction = direction,
                        number = number,
                        name = null,
                        availability = Availability.AVAILABLE,
                        occupancy = PortOccupancy.FREE,
                        trampLeases = 0,
                    ),
                )
            }
        },
        identity = identityKey?.let { key ->
            DeviceIdentity(
                key = key,
                scope = IdentityScope.MODEL,
                stable = true,
                vendorId = 0x0499,
                productId = 0x160F,
                serialPresent = false,
                manufacturer = "Yamaha Corporation",
                model = name,
            )
        },
    )
}

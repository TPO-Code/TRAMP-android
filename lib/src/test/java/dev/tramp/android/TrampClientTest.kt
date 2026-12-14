package dev.tramp.android

import dev.tramp.protocol.DeviceInfo
import dev.tramp.protocol.Availability
import dev.tramp.protocol.ErrorCode
import dev.tramp.protocol.Format
import dev.tramp.protocol.Json
import dev.tramp.protocol.Payload
import dev.tramp.protocol.WireError
import dev.tramp.protocol.asArray
import dev.tramp.protocol.asObj
import dev.tramp.protocol.asString
import dev.tramp.protocol.encode
import dev.tramp.protocol.required
import dev.tramp.protocol.requiredString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Behavioural tests of the client library against a scripted server-side implementation of the
 * protocol. They cover negotiation, discovery, handles, leases, readers, subscriptions, writes,
 * error mapping, reconnection and deterministic closure without Android or hardware.
 */
class TrampClientTest {
    private fun newClient(
        server: FakeServer = FakeServer(),
        config: ClientConfig = ClientConfig(requestTimeoutMs = 2000),
    ): Pair<TrampClient, FakeServer> {
        val client = TrampClient(config, server)
        return client to server
    }

    private fun connected(
        server: FakeServer = FakeServer(),
        config: ClientConfig = ClientConfig(requestTimeoutMs = 2000),
    ): Pair<TrampClient, FakeServer> {
        val pair = newClient(server, config)
        pair.first.connect()
        return pair
    }

    private fun ops(server: FakeServer) = server.requests.map { it.op }

    @Test
    fun connectNegotiatesTheProtocol() {
        val (client, server) = connected()
        val info = client.serverInfo()
        assertNotNull(info)
        assertEquals("server-fake", info!!.serverId)
        assertEquals("epoch-fake", info.epoch)
        assertEquals(setOf(Format.MIDI1_BYTES, Format.UMP), info.formats)
        assertTrue(info.capabilities.simulatedBackend)
        assertTrue(info.supportsScheduledWrite)
        assertEquals(64, info.limits.chunkBytes)
        assertEquals("hello", ops(server).first())
        assertEquals(Tramp.SPEC_REVISION, client.specRevision)
        client.close()
    }

    @Test
    fun versionMismatchIsReportedAndCloses() {
        val server = FakeServer()
        server.failNext = "hello" to WireError(ErrorCode.VERSION_MISMATCH, "no common version")
        val (client, _) = newClient(server)
        try {
            client.connect()
            fail("connect must fail")
        } catch (e: TrampException) {
            assertEquals(TrampErrorCode.VERSION_MISMATCH, e.code)
        }
        client.close()
    }

    @Test
    fun silentServerTimesOut() {
        val server = FakeServer()
        server.silent = true
        val (client, _) = newClient(server, ClientConfig(requestTimeoutMs = 200))
        try {
            client.connect()
            fail("connect must time out")
        } catch (e: TrampException) {
            assertEquals(TrampErrorCode.TIMEOUT, e.code)
        }
        client.close()
    }

    @Test
    fun unavailableServiceIsReported() {
        val transport = object : TrampTransport {
            override fun open(listener: TransportListener): TransportConnection {
                throw TrampException(TrampErrorCode.SERVICE_UNAVAILABLE, "no service")
            }
        }
        val client = TrampClient(ClientConfig(), transport)
        try {
            client.connect()
            fail("connect must fail")
        } catch (e: TrampException) {
            assertEquals(TrampErrorCode.SERVICE_UNAVAILABLE, e.code)
        }
        client.close()
    }

    @Test
    fun creatingADeviceTouchesNothing() {
        val (client, server) = connected()
        val before = ops(server).size
        val device = client.device("dev:bytes")
        assertEquals(before, ops(server).size)
        assertEquals("dev:bytes", device.id)
        client.close()
    }

    @Test
    fun discoveryListsDevicesWithoutOpeningThem() {
        val (client, server) = connected()
        val devices = client.devices()
        assertEquals(2, devices.size)
        assertEquals(Format.MIDI1_BYTES, devices[0].format)
        assertEquals(Format.UMP, devices[1].format)
        assertTrue(devices.all { it.simulated })
        assertFalse(ops(server).contains("handle.open"))
        client.close()
    }

    @Test
    fun accessIsAcquiredOnlyForTheRequestedPorts() {
        val (client, server) = connected()
        val device = client.device("dev:bytes")
        val leases = device.connect(listOf("in0"))
        assertEquals(1, leases.size)
        assertEquals("in0", leases.first().portId)
        assertEquals(1, server.leases.size)
        val acquire = server.requests.first { it.op == "lease.acquire" }
        assertEquals(
            listOf("in0"),
            acquire.body.required("port_ids").asArray("port_ids").map { (it as Json.Str).value },
        )
        device.disconnect(listOf("in0"))
        assertTrue(server.leases.isEmpty())
        client.close()
    }

    @Test
    fun metadataAndStatusAreAvailable() {
        val (client, _) = connected()
        val device = client.device("dev:bytes")
        val info = device.metadata()
        assertEquals("Byte synth", info.name)
        assertEquals(2, info.ports!!.size)
        val status = device.status()
        assertEquals("dev:bytes", status.device.id)
        assertTrue(status.leases.isEmpty())
        val probed = device.probe()
        assertEquals("dev:bytes", probed.id)
        client.close()
    }

    @Test
    fun pollingReaderReceivesByteStreamData() {
        val (client, server) = connected()
        val device = client.device("dev:bytes")
        device.connect(listOf("out0"))
        assertTrue(device.read("out0", 0).isEmpty())
        val streamId = server.streams.keys.single()
        server.emitMidi(streamId, 1, 1234L, Payload.Bytes(byteArrayOf(0x90.toByte(), 0x3C, 0x64)))
        val events = device.read("out0", 1000)
        assertEquals(1, events.size)
        assertEquals(1L, events[0].sequence)
        assertEquals(1234L, events[0].timestampNs)
        assertEquals("903c64", TestHex.of((events[0].payload as MidiPayload.Bytes).bytes))
        assertEquals("out0", events[0].portId)
        client.close()
    }

    @Test
    fun pollingReaderReceivesUmpData() {
        val (client, server) = connected()
        val device = client.device("dev:ump")
        device.connect(listOf("out0"))
        device.read("out0", 0)
        val streamId = server.streams.keys.single()
        server.emitMidi(
            streamId,
            1,
            null,
            Payload.Words(intArrayOf(1083194368, -65536)),
        )
        val events = device.read("out0", 1000)
        assertEquals(1, events.size)
        val words = (events[0].payload as MidiPayload.Words).words.toList()
        assertEquals(listOf(1083194368, -65536), words)
        assertNull(events[0].timestampNs)
        client.close()
    }

    @Test
    fun everyReaderGetsItsOwnCopy() {
        val (client, server) = connected()
        val device = client.device("dev:bytes")
        device.connect(listOf("out0"))
        device.read("out0", 0)
        val latch = CountDownLatch(1)
        val received = AtomicReference<MidiEvent>()
        val subscription = device.subscribe("out0", object : MidiListener {
            override fun onEvent(event: MidiEvent) {
                received.set(event)
                latch.countDown()
            }

            override fun onError(error: TrampException) = Unit
            override fun onClosed(reason: String) = Unit
        })
        val streamId = server.streams.keys.single()
        server.emitMidi(streamId, 5, 9L, Payload.Bytes(byteArrayOf(0x80.toByte(), 0x3C, 0x40)))
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals(5L, received.get().sequence)
        val polled = device.read("out0", 1000)
        assertEquals(1, polled.size)
        assertEquals(5L, polled[0].sequence)
        subscription.close()
        client.close()
    }

    @Test
    fun readQueueOverflowTerminatesTheStream() {
        val (client, server) = connected(config = ClientConfig(requestTimeoutMs = 2000, readQueueRecords = 1))
        val device = client.device("dev:bytes")
        device.connect(listOf("out0"))
        device.read("out0", 0)
        val streamId = server.streams.keys.single()
        server.emitMidi(streamId, 1, 0L, Payload.Bytes(byteArrayOf(0x90.toByte(), 0x3C, 0x64)))
        server.emitMidi(streamId, 2, 0L, Payload.Bytes(byteArrayOf(0x90.toByte(), 0x3E, 0x64)))
        try {
            device.read("out0", 100)
            fail("overflow must be reported")
        } catch (e: TrampException) {
            assertEquals(TrampErrorCode.BUFFER_OVERFLOW, e.code)
        }
        assertTrue("the client must stop the server stream", ops(server).contains("read.stop"))
        client.close()
    }

    @Test
    fun subscriptionOverflowIsReportedToTheListener() {
        val (client, server) = connected(config = ClientConfig(requestTimeoutMs = 2000, callbackQueueRecords = 1))
        val device = client.device("dev:bytes")
        device.connect(listOf("out0"))
        val failure = CountDownLatch(1)
        val release = CountDownLatch(1)
        val code = AtomicReference<TrampErrorCode>()
        device.subscribe("out0", object : MidiListener {
            override fun onEvent(event: MidiEvent) {
                release.await(2, TimeUnit.SECONDS)
            }

            override fun onError(error: TrampException) {
                code.set(error.code)
                failure.countDown()
            }

            override fun onClosed(reason: String) = Unit
        })
        val streamId = server.streams.keys.single()
        server.emitMidi(streamId, 1, 0L, Payload.Bytes(byteArrayOf(0x90.toByte(), 0x3C, 0x64)))
        server.emitMidi(streamId, 2, 0L, Payload.Bytes(byteArrayOf(0x90.toByte(), 0x3E, 0x64)))
        server.emitMidi(streamId, 3, 0L, Payload.Bytes(byteArrayOf(0x90.toByte(), 0x40, 0x64)))
        release.countDown()
        assertTrue(failure.await(2, TimeUnit.SECONDS))
        assertEquals(TrampErrorCode.BUFFER_OVERFLOW, code.get())
        client.close()
    }

    @Test
    fun immediateWriteIsAcceptedAndCompleted() {
        val (client, server) = connected()
        val device = client.device("dev:bytes")
        device.connect(listOf("in0"))
        val receipt = device.write("in0", MidiPayload.Bytes(byteArrayOf(0x90.toByte(), 0x3C, 0x64)))
        assertEquals(WriteState.ACCEPTED, receipt.acceptedState)
        val outcome = receipt.await(2000)
        assertEquals(WriteState.SUBMITTED, outcome.state)
        assertNull(outcome.error)
        assertEquals(1, server.writeRequests.size)
        assertEquals("903c64", TestHex.of(server.writeRequests[0].bytes))
        client.close()
    }

    @Test
    fun umpWritePreservesWords() {
        val (client, server) = connected()
        val device = client.device("dev:ump")
        device.connect(listOf("in0"))
        val receipt = device.write("in0", MidiPayload.Words(intArrayOf(546323556)))
        assertEquals(WriteState.SUBMITTED, receipt.await(2000).state)
        assertEquals("20903c64", TestHex.of(server.writeRequests[0].bytes))
        assertEquals(Format.UMP, server.writeRequests[0].format)
        client.close()
    }

    @Test
    fun formatMismatchIsRejectedLocally() {
        val (client, server) = connected()
        val device = client.device("dev:ump")
        device.connect(listOf("in0"))
        try {
            device.write("in0", MidiPayload.Bytes(byteArrayOf(0x90.toByte(), 0x3C, 0x64)))
            fail("a byte payload must not be sent to a UMP endpoint")
        } catch (e: TrampException) {
            assertEquals(TrampErrorCode.UNSUPPORTED_FORMAT, e.code)
        }
        assertTrue(server.writeRequests.isEmpty())
        client.close()
    }

    @Test
    fun largeWriteIsStagedWithContiguousOffsets() {
        val (client, server) = connected()
        val device = client.device("dev:bytes")
        device.connect(listOf("in0"))
        val bytes = ByteArray(160) { 0x40 } // 160 bytes, chunk_bytes is 64 in the fake server
        val receipt = device.write("in0", MidiPayload.Bytes(bytes))
        assertEquals(WriteState.SUBMITTED, receipt.await(2000).state)
        val operations = ops(server)
        assertTrue(operations.contains("write.begin"))
        assertTrue(operations.contains("write.chunk"))
        assertTrue(operations.contains("write.commit"))
        val offsets = server.requests.filter { it.op == "write.chunk" }
            .map { it.body.required("offset_bytes").let { value -> (value as Json.Num).value.toInt() } }
        assertEquals(listOf(0, 64, 128), offsets)
        assertTrue(server.writeRequests.single().bytes.contentEquals(bytes))
        client.close()
    }

    @Test
    fun writesAreNeverReplayedAndBecomeUncertainWhenTheConnectionDies() {
        val server = FakeServer()
        server.completeWritesImmediately = false
        val (client, _) = connected(server)
        val device = client.device("dev:bytes")
        device.connect(listOf("in0"))
        val receipt = device.write("in0", MidiPayload.Bytes(byteArrayOf(0x90.toByte(), 0x3C, 0x64)))
        server.kill()
        val outcome = receipt.await(2000)
        assertEquals(WriteState.UNCERTAIN, outcome.state)
        assertEquals(TrampErrorCode.WRITE_UNCERTAIN, outcome.error!!.code)
        assertEquals("exactly one transmission", 1, server.writeRequests.size)
        client.close()
    }

    @Test
    fun serverErrorsKeepTheirCodeAndDetails() {
        val server = FakeServer()
        val (client, _) = connected(server)
        val device = client.device("dev:bytes")
        server.failNext = "lease.acquire" to WireError(
            ErrorCode.DEVICE_BUSY,
            "input port is externally owned",
            mapOf("port_id" to Json.str("in0")),
        )
        try {
            device.connect(listOf("in0"))
            fail("the failure must surface")
        } catch (e: TrampException) {
            assertEquals(TrampErrorCode.DEVICE_BUSY, e.code)
            assertEquals("in0", e.detail("port_id"))
        }
        client.close()
    }

    @Test
    fun explicitCloseIsTerminal() {
        val (client, server) = connected()
        val device = client.device("dev:bytes")
        device.connect(listOf("in0"))
        device.close()
        assertTrue(ops(server).contains("handle.close"))
        try {
            device.metadata()
            fail("a closed device is terminal")
        } catch (e: TrampException) {
            assertEquals(TrampErrorCode.CLOSED, e.code)
        }
        device.close() // idempotent
        client.close()
        client.close()
    }

    @Test
    fun clientCloseReleasesDevicesAndConnection() {
        val (client, server) = connected()
        val device = client.device("dev:bytes")
        device.connect(listOf("in0", "out0"))
        client.close()
        assertTrue(server.closed)
        assertTrue(ops(server).contains("handle.close"))
        assertFalse(client.isConnected)
    }

    @Test
    fun leaseEndedStopsTheSubscription() {
        val (client, server) = connected()
        val device = client.device("dev:bytes")
        device.connect(listOf("out0"))
        val closed = CountDownLatch(1)
        val reason = AtomicReference<String>()
        device.subscribe("out0", object : MidiListener {
            override fun onEvent(event: MidiEvent) = Unit
            override fun onError(error: TrampException) = Unit

            override fun onClosed(closedReason: String) {
                reason.set(closedReason)
                closed.countDown()
            }
        })
        val stream = server.streams.values.single()
        server.emit(
            "lease.ended",
            Json.obj(
                "lease_id" to Json.str(stream.leaseId),
                "handle_id" to Json.str(stream.handleId),
                "port_id" to Json.str("out0"),
                "reason" to Json.str("LEASE_EXPIRED"),
            ),
        )
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        assertEquals("LEASE_EXPIRED", reason.get())
        client.close()
    }

    @Test
    fun deviceChangesAreDeliveredToWatchers() {
        val (client, server) = connected()
        val latch = CountDownLatch(1)
        val seen = AtomicReference<DeviceInfo>()
        val watcher = client.watchDevices { change ->
            seen.set(change.device)
            latch.countDown()
        }
        val updated = DeviceInfo.fromJson(
            Json.parse(
                server.devices[0].toJson().encode().replace("\"availability\":\"available\"", "\"availability\":\"unavailable\""),
            ) as Json.Obj,
        )
        server.emit(
            "device.changed",
            Json.obj("revision" to Json.str("9"), "device" to updated.toJson()),
        )
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals("dev:bytes", seen.get().id)
        assertEquals("unavailable", seen.get().availability.wire)
        watcher.close()
        client.close()
    }

    @Test
    fun clockSyncEstimatesTheServerOffset() {
        val (client, server) = connected()
        val estimate = client.syncClock(samples = 3)
        assertTrue("offset ${estimate.offsetNanos} should be near ${server.clockOffsetNanos}", estimate.offsetNanos > 0)
        assertTrue(estimate.uncertaintyNanos > 0)
        assertEquals(estimate.offsetNanos, estimate.toServerTime(0))
        client.close()
    }

    @Test
    fun aDeviceObjectSurvivesAReconnect() {
        val server = FakeServer()
        val (client, _) = connected(server)
        val device = client.device("dev:bytes")
        device.connect(listOf("in0"))
        server.kill()
        assertFalse(client.isConnected)
        client.connect()
        val status = device.status()
        assertEquals("dev:bytes", status.device.id)
        val leases = device.connect(listOf("in0"))
        assertEquals(1, leases.size)
        client.close()
    }

    @Test
    fun deviceLifecycleSnapshotRemovalAndReappearanceAreReported() {
        val (client, server) = connected()
        val events = java.util.concurrent.CopyOnWriteArrayList<DeviceEvent>()
        var next = CountDownLatch(1)
        val snapshot = client.monitorDevices { event ->
            events.add(event)
            next.countDown()
        }
        assertEquals(3L, snapshot.revision)
        assertEquals(2, snapshot.devices.size)

        val unavailable = server.devices.first().copy(
            availability = Availability.UNAVAILABLE,
            revision = 4u,
        )
        server.emit(
            "device.changed",
            Json.obj(
                "revision" to Json.str("4"),
                "device" to unavailable.toJson(),
            ),
        )
        assertTrue(next.await(2, TimeUnit.SECONDS))
        val updated = events.last()
        assertEquals(DeviceEventType.UPDATED, updated.type)
        assertTrue(updated.changes.contains(DeviceChangeKind.AVAILABILITY))

        // A stale revision is not applied after the snapshot.
        next = CountDownLatch(1)
        val stale = server.devices.first().copy(revision = 3u)
        server.emit(
            "device.changed",
            Json.obj("revision" to Json.str("3"), "device" to stale.toJson()),
        )
        assertFalse(next.await(300, TimeUnit.MILLISECONDS))

        val removedLatch = CountDownLatch(1)
        val removedWatcher = client.watchDeviceEvents { event ->
            if (event.type == DeviceEventType.REMOVED) removedLatch.countDown()
        }
        server.emit(
            "device.removed",
            Json.obj("revision" to Json.str("5"), "device_id" to Json.str("dev:bytes")),
        )
        // Removal uses its own latch so the earlier countdown cannot satisfy it.
        assertTrue(removedLatch.await(2, TimeUnit.SECONDS))
        val removed = events.last { it.type == DeviceEventType.REMOVED }
        assertEquals("dev:bytes", removed.deviceId)
        assertNull(removed.device)
        // The logical handle remains valid after the physical device disappears.
        assertEquals("dev:bytes", client.device("dev:bytes").id)

        removedWatcher.close()
        snapshot.subscription.close()
        val afterClose = events.size
        server.emit(
            "device.removed",
            Json.obj("revision" to Json.str("6"), "device_id" to Json.str("dev:ump")),
        )
        Thread.sleep(150)
        assertEquals(afterClose, events.size)
        client.close()
    }

    @Test
    fun connectionLifecycleReportsConnectedLossAndExplicitClose() {
        val (client, server) = newClient()
        val events = java.util.concurrent.CopyOnWriteArrayList<ConnectionEvent>()
        var connected = CountDownLatch(1)
        var lost = CountDownLatch(1)
        val subscription = client.watchConnection { event ->
            events.add(event)
            if (event.state == ConnectionState.CONNECTED) connected.countDown()
            if (event.state == ConnectionState.LOST) lost.countDown()
        }
        client.connect()
        assertTrue(connected.await(2, TimeUnit.SECONDS))
        server.kill()
        assertTrue(lost.await(2, TimeUnit.SECONDS))
        val loss = events.last { it.state == ConnectionState.LOST }
        assertEquals(TrampErrorCode.TRANSPORT_FAILURE.name, loss.reasonCode)
        subscription.close()
        client.close()

        val (second, _) = connected()
        val closed = CountDownLatch(1)
        second.watchConnection { event ->
            if (event.state == ConnectionState.CLOSED && event.expected) closed.countDown()
        }
        second.close()
        assertTrue(closed.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun failedConnectionAttemptIsReported() {
        val transport = object : TrampTransport {
            override fun open(listener: TransportListener): TransportConnection {
                throw TrampException(TrampErrorCode.SERVICE_UNAVAILABLE, "no service")
            }
        }
        val client = TrampClient(ClientConfig(), transport)
        val failed = CountDownLatch(1)
        val reasons = java.util.concurrent.CopyOnWriteArrayList<String>()
        val states = java.util.concurrent.CopyOnWriteArrayList<ConnectionState>()
        client.watchConnection { event ->
            if (event.state == ConnectionState.SERVER_UNAVAILABLE) {
                states.add(event.state)
                reasons.add(event.reasonCode)
                failed.countDown()
            }
        }
        try {
            client.connect()
            fail("connect must fail")
        } catch (e: TrampException) {
            assertEquals(TrampErrorCode.SERVICE_UNAVAILABLE, e.code)
        }
        assertTrue(failed.await(2, TimeUnit.SECONDS))
        assertEquals(ConnectionState.SERVER_UNAVAILABLE, states.single())
        assertEquals(TrampErrorCode.SERVICE_UNAVAILABLE.name, reasons.last())
        client.close()
    }

    private object TestHex {
        fun of(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}

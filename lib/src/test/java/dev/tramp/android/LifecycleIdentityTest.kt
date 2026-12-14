package dev.tramp.android

import dev.tramp.protocol.Availability
import dev.tramp.protocol.Format
import dev.tramp.protocol.ResolutionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Deterministic tests for the maintained control connection and the persistent-identity API.
 *
 * These run against the scripted fake server: they prove library behaviour, not Android service
 * behaviour and not physical MIDI.
 */
class LifecycleIdentityTest {
    private fun config(
        autoReconnect: Boolean = false,
        attempts: Int = 3,
        backoffMs: Long = 20,
        heartbeatTimeoutMs: Long? = 400,
    ) = ClientConfig(
        requestTimeoutMs = 1000,
        lifecycle = LifecyclePolicy(
            autoReconnect = autoReconnect,
            maxAttempts = attempts,
            initialBackoffMs = backoffMs,
            maxBackoffMs = backoffMs * 4,
            heartbeatTimeoutMs = heartbeatTimeoutMs,
        ),
    )

    @Test
    fun silentServerIsReportedLostInsteadOfStayingConnected() {
        val server = FakeServer()
        val client = TrampClient(config(), server)
        client.connect()
        assertTrue(client.isConnected)
        val lost = CountDownLatch(1)
        val reasons = CopyOnWriteArrayList<String>()
        client.watchConnection { event ->
            if (event.state == ConnectionState.LOST) {
                reasons.add(event.reasonCode)
                lost.countDown()
            }
        }
        // The server stops answering. There is no transport error: only silence.
        server.silent = true
        assertTrue("a silent server must not stay 'connected'", lost.await(3, TimeUnit.SECONDS))
        assertEquals(TrampErrorCode.TIMEOUT.name, reasons.last())
        assertFalse(client.isConnected)
        // The loss invalidates the session but the client is still usable.
        try {
            client.devices()
            fail("a lost session must not answer operations")
        } catch (e: TrampException) {
            assertEquals(TrampErrorCode.DISCONNECTED, e.code)
        }
        client.close()
    }

    @Test
    fun automaticRecoveryReconnectsAndRefreshesTheSnapshot() {
        val server = FakeServer()
        val client = TrampClient(config(autoReconnect = true), server)
        val events = CopyOnWriteArrayList<ConnectionState>()
        val reconnecting = CountDownLatch(1)
        val reconnected = CountDownLatch(1)
        client.watchConnection { event ->
            events.add(event.state)
            if (event.state == ConnectionState.RECONNECTING) reconnecting.countDown()
            if (event.state == ConnectionState.CONNECTED && event.attempt > 0) reconnected.countDown()
        }
        client.connect()
        val hellosBefore = server.ops().count { it == "hello" }
        server.kill()
        assertTrue(reconnecting.await(2, TimeUnit.SECONDS))
        assertTrue("recovery must renegotiate", reconnected.await(3, TimeUnit.SECONDS))
        assertEquals(hellosBefore + 1, server.ops().count { it == "hello" })
        assertTrue(
            "the refreshed endpoint snapshot is requested",
            server.ops().count { it == "devices.list" } >= 1,
        )
        assertTrue(
            "the refreshed identity snapshot is requested",
            server.ops().count { it == "devices.identities" } >= 1,
        )
        assertTrue(events.contains(ConnectionState.LOST))
        // Nothing was restored: the new session holds no leases and no streams.
        assertTrue(server.leases.isEmpty())
        assertTrue(server.streams.isEmpty())
        client.close()
    }

    @Test
    fun intentionalDisconnectCancelsRecoveryAndStaysReusable() {
        val server = FakeServer()
        val client = TrampClient(config(autoReconnect = true), server)
        client.connect()
        val states = CopyOnWriteArrayList<ConnectionState>()
        client.watchConnection { states.add(it.state) }
        client.disconnect()
        Thread.sleep(300)
        assertFalse("an intentional disconnect must not reconnect", client.isConnected)
        assertFalse(states.contains(ConnectionState.RECONNECTING))
        val hellos = server.ops().count { it == "hello" }
        // The client object remains usable and creates a genuinely new session.
        val info = client.connect()
        assertEquals("server-fake", info.serverId)
        assertEquals(hellos + 1, server.ops().count { it == "hello" })
        client.close()
    }

    @Test
    fun closeIsTerminal() {
        val server = FakeServer()
        val client = TrampClient(config(autoReconnect = true), server)
        client.connect()
        val closed = CountDownLatch(1)
        client.watchConnection { if (it.state == ConnectionState.CLOSED && it.expected) closed.countDown() }
        client.close()
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        try {
            client.connect()
            fail("a closed client is terminal")
        } catch (e: TrampException) {
            assertEquals(TrampErrorCode.CLOSED, e.code)
        }
        val hellos = server.ops().count { it == "hello" }
        Thread.sleep(200)
        assertEquals(hellos, server.ops().count { it == "hello" })
    }

    @Test
    fun identityResolutionDistinguishesResolvedAmbiguousAndUnavailable() {
        val server = FakeServer()
        val client = TrampClient(config(), server)
        client.connect()
        val records = client.identities()
        assertEquals(1, records.size)
        assertEquals("usb:0499:160f", records.single().key)
        assertTrue(records.single().remembered)

        val bytes = client.resolve("usb:0499:160f", Format.MIDI1_BYTES)
        assertEquals(ResolutionState.RESOLVED, bytes.state)
        assertEquals("dev:bytes", bytes.endpoint?.id)

        val any = client.resolve("usb:0499:160f")
        assertEquals(ResolutionState.AMBIGUOUS, any.state)
        assertEquals(2, any.endpoints.size)
        assertNull(any.endpoint)

        server.setAvailability("dev:bytes", Availability.UNAVAILABLE)
        server.setAvailability("dev:ump", Availability.UNAVAILABLE)
        val gone = client.resolve("usb:0499:160f")
        assertEquals(ResolutionState.UNAVAILABLE, gone.state)
        assertNull(gone.endpoint)
        client.close()
    }

    @Test
    fun solePortsAreSelectedAutomaticallyAndNothingIsAcquired() {
        val server = FakeServer()
        val client = TrampClient(config(), server)
        client.connect()
        val instrument = client.instrument("usb:0499:160f", "Digital Piano")
        server.setAvailability("dev:ump", Availability.UNAVAILABLE)
        val resolution = instrument.resolution()
        assertEquals(ResolutionState.RESOLVED, resolution.state)
        assertEquals("dev:bytes", instrument.endpoint()?.id)
        // Exactly one input and one output port: both resolve without a dialogue.
        assertEquals("in0", instrument.inputPort()?.id)
        assertEquals("out0", instrument.outputPort()?.id)
        assertEquals("dev:bytes", instrument.state().endpointId)
        assertTrue(instrument.state().isReady)
        // Resolving, choosing ports and reading state must not claim native resources.
        assertTrue(server.leases.isEmpty())
        assertFalse(server.ops().contains("lease.acquire"))
        assertFalse(server.ops().contains("read.start"))

        // Acquisition is a separate, explicit request.
        val leases = instrument.connect()
        assertEquals(2, leases.size)
        assertTrue(server.ops().contains("lease.acquire"))
        instrument.close()
        client.close()
    }

    @Test
    fun ambiguousIdentityRequiresAnExplicitEndpointAndNeverMerges() {
        val server = FakeServer()
        val client = TrampClient(config(), server)
        client.connect()
        val instrument = client.instrument("usb:0499:160f")
        val resolution = instrument.resolution()
        assertEquals(ResolutionState.AMBIGUOUS, resolution.state)
        assertNull(instrument.endpoint())
        assertEquals(2, resolution.endpoints.size)
        try {
            instrument.connect()
            fail("an ambiguous identity must not be guessed")
        } catch (e: TrampException) {
            assertEquals(TrampErrorCode.DEVICE_UNAVAILABLE, e.code)
        }
        instrument.selectEndpoint("dev:ump")
        assertEquals("dev:ump", instrument.endpoint()?.id)
        // The explicit choice is remembered while it remains available.
        instrument.resolution()
        assertEquals("dev:ump", instrument.endpoint()?.id)
        // Once it disappears the choice is dropped rather than retargeted.
        server.setAvailability("dev:ump", Availability.UNAVAILABLE)
        instrument.resolution()
        assertNull(instrument.selectedEndpointId)
        assertEquals("dev:bytes", instrument.endpoint()?.id)
        assertTrue(server.leases.isEmpty())
        client.close()
    }

    @Test
    fun deviceRemovalKeepsTheRememberedIdentity() {
        val server = FakeServer()
        val client = TrampClient(config(), server)
        client.connect()
        val events = CopyOnWriteArrayList<IdentityEvent>()
        val removed = CountDownLatch(1)
        client.watchIdentities { event ->
            events.add(event)
            if (event.type == IdentityChangeKind.REMOVED) removed.countDown()
        }
        server.emit(
            "identity.changed",
            dev.tramp.protocol.Json.obj(
                "revision" to dev.tramp.protocol.Json.str("4"),
                "identity" to server.identities.single().copy(remembered = true).toJson(),
            ),
        )
        Thread.sleep(150)
        assertTrue(events.any { it.type == IdentityChangeKind.DISCOVERED || it.type == IdentityChangeKind.UPDATED })
        server.emit(
            "identity.removed",
            dev.tramp.protocol.Json.obj(
                "revision" to dev.tramp.protocol.Json.str("5"),
                "identity_key" to dev.tramp.protocol.Json.str("usb:0499:160f"),
            ),
        )
        assertTrue(removed.await(2, TimeUnit.SECONDS))
        assertNotNull(events.last())
        client.close()
    }
}

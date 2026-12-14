package dev.tramp.android

import dev.tramp.protocol.ErrorCode
import dev.tramp.protocol.WireError
import dev.tramp.protocol.requiredString
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

class DeviceHandleLifecycleTest {
    private fun client(server:FakeServer) = TrampClient(ClientConfig(requestTimeoutMs=2000),server).also { it.connect() }
    private fun closed(action:()->Unit) {
        try { action();fail("The old object must remain terminal") }
        catch(e:TrampException) { assertEquals(TrampErrorCode.CLOSED,e.code) }
    }

    @Test fun closeThenReopenUsesFreshServerHandleAndPreservesOtherDevice() {
        val server=FakeServer()
        client(server).use { c ->
            val old=c.device("dev:bytes")
            old.connect(listOf("in0"));old.read("out1")
            val oldHandle=server.handleDevices.keys.single()
            val other=c.device("dev:ump")
            other.connect(listOf("in0"))
            val otherLeases=other.status().leases
            old.close()
            assertTrue(server.leases.values.none { it.handleId==oldHandle })
            assertTrue(server.streams.values.none { it.handleId==oldHandle })
            val afterClose=server.requests.size
            old.close()
            assertEquals(afterClose,server.requests.size)
            closed { old.connect(listOf("in0")) }
            val replacement=c.device("dev:bytes")
            assertNotSame(old,replacement)
            assertEquals("Construction remains hardware/IPC free",afterClose,server.requests.size)
            replacement.connect(listOf("in0"));replacement.read("out1")
            assertEquals(3,server.requests.count { it.op=="handle.open" })
            assertNotEquals(oldHandle,server.requests.last { it.op=="lease.acquire" }.body.requiredString("handle_id"))
            assertEquals(otherLeases,other.status().leases)
            old.close()
            replacement.status()
        }
    }

    @Test fun closingUnusedObjectDoesNotRegisterAHandle() {
        val server=FakeServer()
        client(server).use { c ->
            val old=c.device("dev:bytes")
            val before=server.requests.size
            old.close();old.close()
            assertEquals(before,server.requests.size)
            val fresh=c.device("dev:bytes")
            assertNotSame(old,fresh)
            closed { old.status() }
            fresh.status()
            assertEquals(1,server.requests.count { it.op=="handle.open" })
        }
    }

    @Test fun failedRemoteCloseStillInvalidatesLocalHandle() {
        val server=FakeServer()
        client(server).use { c ->
            val old=c.device("dev:bytes")
            old.status()
            server.failNext="handle.close" to WireError(ErrorCode.STALE_SESSION,"already expired")
            old.close()
            val fresh=c.device("dev:bytes")
            fresh.status()
            assertEquals(2,server.requests.count { it.op=="handle.open" })
            closed { old.status() }
        }
    }

    @Test fun disconnectRetainsReusableLogicalAndServerHandles() {
        val server=FakeServer()
        client(server).use { c ->
            val d=c.device("dev:bytes")
            d.connect(listOf("in0"));d.disconnect()
            assertSame(d,c.device("dev:bytes"))
            assertTrue(server.leases.isEmpty())
            d.connect(listOf("in0"))
            assertEquals(1,server.requests.count { it.op=="handle.open" })
            assertEquals(0,server.requests.count { it.op=="handle.close" })
        }
    }

    @Test fun closeWaitsForInflightRegistrationAndDoesNotLeakIt() {
        val server=FakeServer()
        val opening=CountDownLatch(1)
        val release=CountDownLatch(1)
        val workers=Executors.newFixedThreadPool(2)
        client(server).use { c ->
            try {
                val old=c.device("dev:bytes")
                server.beforeOpenReply={ opening.countDown();assertTrue(release.await(2,TimeUnit.SECONDS)) }
                val operation=workers.submit { old.status() }
                assertTrue(opening.await(2,TimeUnit.SECONDS))
                val done=workers.submit { old.close() }
                val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
                while(!old.isClosed && System.nanoTime()<deadline)Thread.sleep(1)
                assertTrue("Close must become terminal before waiting for registration",old.isClosed)
                val fresh=c.device("dev:bytes")
                assertNotSame(old,fresh)
                release.countDown()
                done.get(2,TimeUnit.SECONDS)
                try { operation.get(2,TimeUnit.SECONDS) } catch(e:ExecutionException) {
                    assertTrue(e.cause is TrampException)
                    assertTrue((e.cause as TrampException).code in setOf(TrampErrorCode.CLOSED,TrampErrorCode.STALE_SESSION))
                }
                assertTrue("The registration completed during close must also be closed",server.handleDevices.isEmpty())
                server.beforeOpenReply=null
                fresh.status()
                assertEquals(2,server.requests.count { it.op=="handle.open" })
                assertEquals(1,server.requests.count { it.op=="handle.close" })
                closed { old.status() }
            } finally {
                release.countDown();server.beforeOpenReply=null;workers.shutdownNow()
            }
        }
    }

    @Test fun closedObjectStaysTerminalAcrossControlSessionRecovery() {
        val server=FakeServer()
        client(server).use { c ->
            val old=c.device("dev:bytes")
            old.status();old.close()
            server.kill()
            c.connect()
            val fresh=c.device("dev:bytes")
            fresh.connect(listOf("in0"))
            closed { old.status() }
            assertNotSame(old,fresh)
            assertEquals(2,server.requests.count { it.op=="handle.open" })
        }
    }

    @Test fun delayedOldCloseCannotAffectAReplacementInAnotherControlSession() {
        val first=FakeServer()
        val second=FakeServer()
        val closing=CountDownLatch(1)
        val release=CountDownLatch(1)
        val worker=Executors.newSingleThreadExecutor()
        var sessions=0
        val transport=object:TrampTransport {
            override fun open(listener:TransportListener):TransportConnection =
                (if(sessions++==0)first else second).open(listener)
        }
        TrampClient(ClientConfig(requestTimeoutMs=2000),transport).use { c ->
            try {
                c.connect()
                val old=c.device("dev:bytes")
                old.status()
                first.beforeCloseReply={ closing.countDown();assertTrue(release.await(2,TimeUnit.SECONDS)) }
                val done=worker.submit { old.close() }
                assertTrue(closing.await(2,TimeUnit.SECONDS))
                first.kill();c.connect()
                val fresh=c.device("dev:bytes")
                fresh.status() // Both fake sessions deliberately start their IDs at handle-1.
                release.countDown();done.get(2,TimeUnit.SECONDS)
                fresh.connect(listOf("in0"))
                assertEquals(0,second.requests.count { it.op=="handle.close" })
                assertEquals(1,second.requests.count { it.op=="handle.open" })
                closed { old.status() }
            } finally { release.countDown();first.beforeCloseReply=null;worker.shutdownNow() }
        }
    }

    @Test fun delayedOldCloseCannotRemoveOrCloseItsReplacement() {
        val server=FakeServer()
        val closing=CountDownLatch(1)
        val release=CountDownLatch(1)
        val worker=Executors.newSingleThreadExecutor()
        client(server).use { c ->
            try {
                val old=c.device("dev:bytes")
                old.status()
                server.beforeCloseReply={ closing.countDown();assertTrue(release.await(2,TimeUnit.SECONDS)) }
                val done=worker.submit { old.close() }
                assertTrue(closing.await(2,TimeUnit.SECONDS))
                val fresh=c.device("dev:bytes")
                assertNotSame("A closing object cannot be returned as its replacement",old,fresh)
                fresh.status()
                release.countDown();done.get(2,TimeUnit.SECONDS)
                assertSame(fresh,c.device("dev:bytes"))
                fresh.connect(listOf("in0"))
                assertEquals(2,server.requests.count { it.op=="handle.open" })
                assertEquals(1,server.requests.count { it.op=="handle.close" })
            } finally {
                release.countDown();server.beforeCloseReply=null;worker.shutdownNow()
            }
        }
    }
}

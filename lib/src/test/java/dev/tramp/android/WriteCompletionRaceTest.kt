package dev.tramp.android

import dev.tramp.protocol.Json
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import kotlin.concurrent.thread

class WriteCompletionRaceTest {
    @Test fun completionDuringReceiptRegistrationCannotBeLost() {
        val server=FakeServer()
        val client=TrampClient(ClientConfig(requestTimeoutMs=1000),server)
        client.connect()
        val eventLookedUpPending=CountDownLatch(1)
        val allowEventToContinue=CountDownLatch(1)
        val registered=CountDownLatch(1)
        // Deterministically pause the event after it finds no registered receipt. This is
        // exactly the interleaving missed by two unsynchronised map checks.
        val map=object:ConcurrentHashMap<String,CompletableFuture<WriteOutcome>>() {
            override fun remove(key:String):CompletableFuture<WriteOutcome>? {
                val result=super.remove(key)
                if(Thread.currentThread().name=="completion-race-event" && key=="race-write") {
                    eventLookedUpPending.countDown()
                    check(allowEventToContinue.await(3,TimeUnit.SECONDS))
                }
                return result
            }
        }
        val field=TrampClient::class.java.getDeclaredField("pendingWrites").apply{isAccessible=true}
        field.set(client,map)
        val future=CompletableFuture<WriteOutcome>()
        val event=thread(name="completion-race-event") {
            server.emit("write.completed",Json.obj("write_id" to Json.str("race-write"),"state" to Json.str("submitted"),"error" to Json.Null))
        }
        assertTrue(eventLookedUpPending.await(2,TimeUnit.SECONDS))
        val registration=thread(name="completion-race-registration") {
            client.registerWrite("race-write",future)
            registered.countDown()
        }
        try {
            val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
            while(registered.count!=0L && registration.state!=Thread.State.BLOCKED && System.nanoTime()<deadline)Thread.yield()
            // Fixed implementation blocks on the same lock. Old implementation finishes
            // registration here, then strands the completion in its early-result map.
            allowEventToContinue.countDown()
            event.join(2000);registration.join(2000)
            assertEquals(WriteState.SUBMITTED,future.get(1,TimeUnit.SECONDS).state)
        } finally {
            allowEventToContinue.countDown()
            client.close()
        }
    }
}

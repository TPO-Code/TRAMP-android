package dev.tramp.android

import dev.tramp.protocol.Json
import dev.tramp.protocol.ProtocolError
import dev.tramp.protocol.Record
import dev.tramp.protocol.Wire
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

/**
 * One logical protocol connection above a transport.
 *
 * Responsibilities kept here, and nowhere else: request IDs and response correlation, server
 * event dispatch, the heartbeat that keeps active listeners alive, and failing every outstanding
 * operation when the transport dies. It never touches MIDI hardware.
 */
internal class ProtocolConnection(
    private val transportConnection: TransportConnection,
    private val requestTimeoutMs: Long,
    heartbeatMs: Long,
    /** How long a heartbeat may stay unanswered before the session is declared lost. */
    private val heartbeatDeadlineMs: Long = heartbeatMs,
    private val listener: Listener,
) {
    interface Listener {
        fun onEvent(event: String, body: Json.Obj)
        fun onClosed(reason: String, code: TrampErrorCode)
    }

    private val pending = ConcurrentHashMap<String, CompletableFuture<Json.Obj>>()
    private val readLeases = ConcurrentHashMap.newKeySet<String>()
    private val counter = AtomicLong(0)
    private val heartbeatInterval = heartbeatMs
    private val scheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "tramp-client-heartbeat").apply { isDaemon = true }
        }

    @Volatile
    var closed: Boolean = false
        private set

    @Volatile
    var closedReason: String = ""
        private set

    /** True once this layer declared a loss, so the caller does not report it twice. */
    @Volatile
    var lost: Boolean = false
        private set

    fun start() {
        scheduler.scheduleWithFixedDelay(
            {
                try {
                    heartbeat()
                } catch (e: Throwable) {
                    // A failed heartbeat is reported through the transport itself.
                }
            },
            heartbeatInterval,
            heartbeatInterval,
            TimeUnit.MILLISECONDS,
        )
    }

    fun onRecord(record: ByteArray) {
        if (closed) return
        val decoded = try {
            Wire.decode(String(record, Charsets.UTF_8))
        } catch (e: Exception) {
            close("unreadable record from the server", TrampErrorCode.TRANSPORT_FAILURE)
            return
        }
        when (decoded) {
            is Record.Response -> {
                val future = pending.remove(decoded.id) ?: return
                if (decoded.ok) {
                    future.complete(decoded.body ?: Json.obj())
                } else {
                    future.completeExceptionally(decoded.error.toException())
                }
            }
            is Record.Event -> listener.onEvent(decoded.event, decoded.body)
            is Record.Request -> Unit // clients never receive requests
        }
    }

    fun request(op: String, body: Json.Obj = Json.obj(), timeoutMs: Long = requestTimeoutMs): Json.Obj =
        await(requestAsync(op, body), timeoutMs)

    fun requestAsync(op: String, body: Json.Obj = Json.obj()): CompletableFuture<Json.Obj> {
        if (closed) {
            throw TrampException(TrampErrorCode.DISCONNECTED, "the connection to TRAMP is closed")
        }
        val id = "r${counter.incrementAndGet()}"
        val future = CompletableFuture<Json.Obj>()
        pending[id] = future
        try {
            transportConnection.send(Wire.request(id, op, body).toByteArray(Charsets.UTF_8))
        } catch (e: Throwable) {
            pending.remove(id)
            future.completeExceptionally(
                e as? TrampException
                    ?: TrampException(TrampErrorCode.TRANSPORT_FAILURE, e.message ?: "send failed", cause = e),
            )
        }
        return future
    }

    fun <T> await(future: CompletableFuture<T>, timeoutMs: Long = requestTimeoutMs): T {
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            throw TrampException(TrampErrorCode.TIMEOUT, "no response from the TRAMP service within $timeoutMs ms")
        } catch (e: ExecutionException) {
            throw (e.cause as? TrampException)
                ?: TrampException(TrampErrorCode.TRANSPORT_FAILURE, e.cause?.message ?: "request failed", cause = e.cause)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw TrampException(TrampErrorCode.TRANSPORT_FAILURE, "interrupted while waiting for the server")
        }
    }

    fun registerReadLease(leaseId: String) {
        readLeases.add(leaseId)
    }

    fun unregisterReadLease(leaseId: String) {
        readLeases.remove(leaseId)
    }

    private fun heartbeat() {
        if (closed) return
        val ids = readLeases.toList()
        val future = try {
            requestAsync(
                "heartbeat",
                Json.obj("read_lease_ids" to Json.arr(ids.map { Json.str(it) })),
            )
        } catch (e: TrampException) {
            // The transport reports its own death; nothing else to do here.
            return
        }
        future.whenComplete { body, error ->
            if (closed) return@whenComplete
            if (error != null) {
                lost = true
                close(
                    (error as? TrampException)?.message ?: "the TRAMP server heartbeat failed",
                    (error as? TrampException)?.code ?: TrampErrorCode.TIMEOUT,
                )
                return@whenComplete
            }
            if (body == null) return@whenComplete
            val expired = (body.fields["expired_lease_ids"] as? Json.Arr)?.items?.mapNotNull { item ->
                (item as? Json.Str)?.value
            } ?: emptyList()
            if (expired.isNotEmpty()) {
                listener.onEvent(
                    "client.read_lease_expired",
                    Json.obj("lease_ids" to Json.arr(expired.map { Json.str(it) })),
                )
            }
        }
        // A silent server must surface as a lost session, not as a connection that still claims
        // to be connected. The deadline follows the negotiated timers, not a client invention.
        scheduler.schedule(
            {
                if (!closed && !future.isDone) {
                    lost = true
                    close(
                        "the TRAMP server did not answer a heartbeat within $heartbeatDeadlineMs ms",
                        TrampErrorCode.TIMEOUT,
                    )
                }
            },
            heartbeatDeadlineMs,
            TimeUnit.MILLISECONDS,
        )
    }

    fun close(reason: String, code: TrampErrorCode = TrampErrorCode.DISCONNECTED) {
        if (closed) return
        closed = true
        closedReason = reason
        scheduler.shutdownNow()
        val error = TrampException(code, reason)
        for (future in pending.values) {
            future.completeExceptionally(error)
        }
        pending.clear()
        try {
            transportConnection.close()
        } catch (e: Throwable) {
            // The transport is already gone.
        }
        listener.onClosed(reason, code)
    }

    private fun ProtocolError?.toException(): TrampException {
        if (this == null) {
            return TrampException(TrampErrorCode.INTERNAL_ERROR, "the server reported an error without a code")
        }
        return TrampException(
            TrampErrorCode.fromWire(code),
            message ?: code,
            details,
        )
    }
}

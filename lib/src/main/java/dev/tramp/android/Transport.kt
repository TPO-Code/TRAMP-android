package dev.tramp.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import dev.tramp.protocol.Protocol
import dev.tramp.server.ITrampService
import dev.tramp.server.ITrampServiceCallback
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The transport boundary of the client library.
 *
 * Everything above this interface - request correlation, handles, leases, streams, writes - is
 * independent of how records reach the server. The initial implementation is the local Binder
 * binding; a future desktop-style transport would implement the same interface without changing
 * the public device API.
 */
internal interface TransportListener {
    fun onRecord(record: ByteArray)
    fun onClosed(reason: String)
}

internal interface TransportConnection {
    fun send(record: ByteArray)
    fun close()
}

internal interface TrampTransport {
    fun open(listener: TransportListener): TransportConnection
}

/** Configuration for a client. Nothing here is device- or instrument-specific. */
data class ClientConfig(
    /** Package of the TRAMP server application. */
    val servicePackage: String = "dev.tramp.server",
    /** Fully qualified class of its foreground service. */
    val serviceClass: String = "dev.tramp.service.TrampService",
    val connectTimeoutMs: Long = 5000,
    val requestTimeoutMs: Long = 10000,
    /** Records kept by a polling reader before it reports overflow. */
    val readQueueRecords: Int = 256,
    /** Records kept by a subscription callback queue before it reports overflow. */
    val callbackQueueRecords: Int = 256,
    val clientName: String = "TRAMP Android client",
    /**
     * How the control connection is maintained.
     *
     * Nothing reconnects unless the application asks for it here: recovery is never implicit.
     */
    val lifecycle: LifecyclePolicy = LifecyclePolicy(),
)

/**
 * The connection lifecycle an application asks the library to maintain.
 *
 * Automatic recovery re-establishes the *control connection*. It never reopens a MIDI stream,
 * replays a write, restores a lease or reactivates managed keyboard mode; those remain explicit
 * application decisions.
 */
data class LifecyclePolicy(
    /** Maintain the control connection across Binder death, service restart and server restart. */
    val autoReconnect: Boolean = false,
    /** Bounded attempts; `0` retries until [TrampClient.disconnect] or [TrampClient.close]. */
    val maxAttempts: Int = 5,
    val initialBackoffMs: Long = 300,
    val maxBackoffMs: Long = 8_000,
    /**
     * Silence after which an unanswered heartbeat means the server is unreachable.
     * `null` derives it from the negotiated timers (`min(heartbeat_ms, connection_idle_ms)`).
     */
    val heartbeatTimeoutMs: Long? = null,
)

/**
 * Binds to the local TRAMP service and speaks the documented AIDL interface.
 *
 * The binding is deliberate: the library never falls back to direct MIDI access, and a missing or
 * stopped server is reported as `SERVICE_UNAVAILABLE`.
 */
internal class IpcTransport(
    private val context: Context,
    private val config: ClientConfig,
) : TrampTransport {
    override fun open(listener: TransportListener): TransportConnection {
        val latch = CountDownLatch(1)
        var service: ITrampService? = null
        var refusal: TrampException? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder == null) {
                    refusal = TrampException(
                        TrampErrorCode.SERVICE_UNAVAILABLE,
                        "the TRAMP service returned no binder",
                    )
                    latch.countDown()
                    return
                }
                service = ITrampService.Stub.asInterface(binder)
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                // The process is gone. A bound session is lost; the client library decides whether
                // its lifecycle policy allows recovery.
                listener.onClosed("the TRAMP service disconnected")
            }

            override fun onBindingDied(name: ComponentName?) {
                if (latch.count > 0) {
                    refusal = TrampException(
                        TrampErrorCode.SERVICE_UNAVAILABLE,
                        "the TRAMP service binding died while connecting",
                    )
                    latch.countDown()
                } else {
                    listener.onClosed("the TRAMP service binding died")
                }
            }

            override fun onNullBinding(name: ComponentName?) {
                // The service is installed but is not serving: either the operator stopped TRAMP
                // or the platform refused to run it. Binding must never enable it silently.
                refusal = TrampException(
                    TrampErrorCode.SERVICE_UNAVAILABLE,
                    "the TRAMP server is not running or is disabled; start TRAMP on the phone",
                )
                latch.countDown()
            }
        }
        val intent = Intent().setClassName(config.servicePackage, config.serviceClass)
        val bound = try {
            context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (e: SecurityException) {
            throw TrampException(
                TrampErrorCode.UNAUTHORIZED,
                e.message ?: "the TRAMP service refused the binding",
                cause = e,
            )
        }
        if (!bound) {
            throw TrampException(
                TrampErrorCode.SERVICE_UNAVAILABLE,
                "the TRAMP service is not installed or cannot be bound",
            )
        }
        if (!latch.await(config.connectTimeoutMs, TimeUnit.MILLISECONDS)) {
            runCatching { context.unbindService(connection) }
            throw TrampException(
                TrampErrorCode.SERVICE_UNAVAILABLE,
                "timed out binding to the TRAMP service after ${config.connectTimeoutMs} ms",
            )
        }
        refusal?.let { failure ->
            runCatching { context.unbindService(connection) }
            throw failure
        }
        val remote = service ?: run {
            runCatching { context.unbindService(connection) }
            throw TrampException(TrampErrorCode.SERVICE_UNAVAILABLE, "the TRAMP service returned no binder")
        }
        verifyRevision(remote)
        val callback = object : ITrampServiceCallback.Stub() {
            override fun onRecord(record: ByteArray?) {
                if (record != null) listener.onRecord(record)
            }
        }
        val connectionId = try {
            remote.open(callback)
        } catch (e: SecurityException) {
            runCatching { context.unbindService(connection) }
            throw TrampException(
                TrampErrorCode.UNAUTHORIZED,
                e.message ?: "this application is not authorized to use TRAMP",
                cause = e,
            )
        } catch (e: RemoteException) {
            runCatching { context.unbindService(connection) }
            throw TrampException(TrampErrorCode.SERVICE_UNAVAILABLE, "the TRAMP service is not reachable", cause = e)
        } catch (e: IllegalStateException) {
            runCatching { context.unbindService(connection) }
            throw TrampException(
                TrampErrorCode.SERVICE_UNAVAILABLE,
                e.message ?: "the TRAMP service is not running",
                cause = e,
            )
        }
        val deathRecipient = IBinder.DeathRecipient {
            listener.onClosed("the TRAMP service process died")
        }
        try {
            remote.asBinder().linkToDeath(deathRecipient, 0)
        } catch (e: RemoteException) {
            runCatching { context.unbindService(connection) }
            throw TrampException(TrampErrorCode.SERVICE_UNAVAILABLE, "the TRAMP service died while connecting")
        }
        var closed = false
        return object : TransportConnection {
            override fun send(record: ByteArray) {
                if (closed) throw TrampException(TrampErrorCode.DISCONNECTED, "the connection is closed")
                try {
                    remote.send(connectionId, record)
                } catch (e: RemoteException) {
                    if (!closed) {
                        closed = true
                        listener.onClosed("the TRAMP service is no longer reachable")
                    }
                    throw TrampException(TrampErrorCode.TRANSPORT_FAILURE, "IPC send failed", cause = e)
                } catch (e: SecurityException) {
                    throw TrampException(TrampErrorCode.UNAUTHORIZED, e.message ?: "IPC send was refused", cause = e)
                } catch (e: IllegalStateException) {
                    // The server closed this connection (stopped service or timeout).
                    if (!closed) {
                        closed = true
                        listener.onClosed(e.message ?: "the TRAMP service closed the connection")
                    }
                    throw TrampException(
                        TrampErrorCode.DISCONNECTED,
                        e.message ?: "the TRAMP service closed the connection",
                        cause = e,
                    )
                }
            }

            override fun close() {
                if (closed) return
                closed = true
                runCatching { remote.asBinder().unlinkToDeath(deathRecipient, 0) }
                runCatching { remote.close(connectionId) }
                runCatching { context.unbindService(connection) }
            }
        }
    }


    private fun verifyRevision(remote: ITrampService) {
        val binderVersion = try {
            remote.binderVersion
        } catch (e: RemoteException) {
            throw TrampException(TrampErrorCode.SERVICE_UNAVAILABLE, "the TRAMP service version could not be read", cause = e)
        }
        if (binderVersion < BINDER_VERSION) {
            throw TrampException(
                TrampErrorCode.VERSION_MISMATCH,
                "the installed TRAMP service exposes AIDL version $binderVersion, this library needs $BINDER_VERSION",
            )
        }
        val revision = try {
            remote.protocolRevision
        } catch (e: RemoteException) {
            throw TrampException(TrampErrorCode.SERVICE_UNAVAILABLE, "the TRAMP service revision could not be read", cause = e)
        }
        val major = revision?.substringBefore('.')?.toIntOrNull() ?: return
        val supportedMajor = Protocol.SPEC_REVISION.substringBefore('.').toInt()
        if (major != supportedMajor) {
            throw TrampException(
                TrampErrorCode.VERSION_MISMATCH,
                "the installed TRAMP service implements specification $revision, this library supports ${Protocol.SPEC_REVISION}",
            )
        }
    }

    companion object {
        const val BINDER_VERSION: Int = 1
    }
}

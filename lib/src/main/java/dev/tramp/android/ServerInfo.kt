package dev.tramp.android

import dev.tramp.protocol.Format
import dev.tramp.protocol.Json
import dev.tramp.protocol.Version
import dev.tramp.protocol.asArray
import dev.tramp.protocol.asBool
import dev.tramp.protocol.asLong
import dev.tramp.protocol.asObj
import dev.tramp.protocol.asString
import dev.tramp.protocol.optionalString
import dev.tramp.protocol.required
import dev.tramp.protocol.requiredString

/** What the server reported during negotiation. */
data class ServerInfo(
    val version: Version,
    val serverId: String,
    val epoch: String,
    val connectionId: String,
    val formats: Set<Format>,
    val capabilities: ServerCapabilities,
    val limits: ServerLimits,
    val timers: ServerTimers,
    /** Human-readable display name; never an identity. */
    val serverName: String = "",
) {
    /** True when the server can execute writes at a requested server-clock time. */
    val supportsScheduledWrite: Boolean get() = capabilities.scheduledWrite

    internal companion object {
        fun parse(body: Json.Obj): ServerInfo {
            val version = body.required("version").asObj("version")
            val formats = body.required("formats").asArray("formats").mapNotNull { item ->
                Format.fromWire((item as? Json.Str)?.value)
            }.toSet()
            return ServerInfo(
                version = Version(
                    version.required("major").asLong("major").toInt(),
                    version.required("minor").asLong("minor").toInt(),
                ),
                serverId = body.requiredString("server_id"),
                epoch = body.requiredString("epoch"),
                connectionId = body.requiredString("connection_id"),
                formats = formats,
                capabilities = ServerCapabilities.parse(body.required("capabilities").asObj("capabilities")),
                limits = ServerLimits.parse(body.required("limits").asObj("limits")),
                timers = ServerTimers.parse(body.required("timers").asObj("timers")),
                serverName = body.optionalString("server_name") ?: "",
            )
        }
    }
}

data class ServerCapabilities(
    val scheduledWrite: Boolean,
    val snapshot: Boolean,
    val deviceWatch: Boolean,
    val simulatedBackend: Boolean,
) {
    internal companion object {
        fun parse(obj: Json.Obj) = ServerCapabilities(
            scheduledWrite = obj.required("scheduled_write").asBool("scheduled_write"),
            snapshot = obj.required("snapshot").asBool("snapshot"),
            deviceWatch = obj.required("device_watch").asBool("device_watch"),
            simulatedBackend = obj.required("simulated_backend").asBool("simulated_backend"),
        )
    }
}

/** Effective resource limits. The library refuses to build a request that would exceed them. */
data class ServerLimits(
    val frameBytes: Int,
    val chunkBytes: Int,
    val writeBytes: Int,
    val readQueueBytes: Int,
    val readQueueRecords: Int,
    val maxHandles: Int,
    val maxPendingRequests: Int,
    val maxWritesPerConnection: Int,
    val maxStagingBytes: Int,
    val maxScheduleAheadMs: Long,
) {
    internal companion object {
        fun parse(obj: Json.Obj) = ServerLimits(
            frameBytes = obj.required("frame_bytes").asLong("frame_bytes").toInt(),
            chunkBytes = obj.required("chunk_bytes").asLong("chunk_bytes").toInt(),
            writeBytes = obj.required("write_bytes").asLong("write_bytes").toInt(),
            readQueueBytes = obj.required("read_queue_bytes").asLong("read_queue_bytes").toInt(),
            readQueueRecords = obj.required("read_queue_records").asLong("read_queue_records").toInt(),
            maxHandles = obj.required("max_handles").asLong("max_handles").toInt(),
            maxPendingRequests = obj.required("max_pending_requests").asLong("max_pending_requests").toInt(),
            maxWritesPerConnection = obj.required("max_writes_per_connection").asLong("max_writes_per_connection").toInt(),
            maxStagingBytes = obj.required("max_staging_bytes").asLong("max_staging_bytes").toInt(),
            maxScheduleAheadMs = obj.required("max_schedule_ahead_ms").asLong("max_schedule_ahead_ms"),
        )
    }
}

/** The server's expiry policy. The library follows it instead of inventing its own. */
data class ServerTimers(
    val heartbeatMs: Long,
    val connectionIdleMs: Long,
    val readLeaseMs: Long,
    val writeIdleMs: Long,
    val acquireTimeoutMs: Long,
    val stagingIdleMs: Long,
    val stagingMaxMs: Long,
) {
    internal companion object {
        fun parse(obj: Json.Obj) = ServerTimers(
            heartbeatMs = obj.required("heartbeat_ms").asLong("heartbeat_ms"),
            connectionIdleMs = obj.required("connection_idle_ms").asLong("connection_idle_ms"),
            readLeaseMs = obj.required("read_lease_ms").asLong("read_lease_ms"),
            writeIdleMs = obj.required("write_idle_ms").asLong("write_idle_ms"),
            acquireTimeoutMs = obj.required("acquire_timeout_ms").asLong("acquire_timeout_ms"),
            stagingIdleMs = obj.required("staging_idle_ms").asLong("staging_idle_ms"),
            stagingMaxMs = obj.required("staging_max_ms").asLong("staging_max_ms"),
        )
    }
}

/** A device notification delivered to [TrampClient.watchDevices] and [TrampDevice.watch]. */
data class DeviceChange(
    val device: dev.tramp.protocol.DeviceInfo,
)

package dev.tramp.android

import dev.tramp.protocol.ErrorCode
import dev.tramp.protocol.Json

/**
 * Every failure the library reports. Protocol codes are preserved verbatim; the additional codes
 * describe client-side conditions the server never sees.
 */
enum class TrampErrorCode {
    INVALID_REQUEST,
    VERSION_MISMATCH,
    UNAUTHORIZED,
    PERMISSION_DENIED,
    UNKNOWN_DEVICE,
    UNKNOWN_PORT,
    DEVICE_UNAVAILABLE,
    DEVICE_BUSY,
    STALE_SESSION,
    LEASE_EXPIRED,
    UNSUPPORTED_FORMAT,
    UNSUPPORTED_OPERATION,
    METADATA_UNKNOWN,
    MALFORMED_MIDI,
    BUFFER_OVERFLOW,
    RESOURCE_LIMIT,
    TIME_IN_PAST,
    SCHEDULE_RANGE,
    UNKNOWN_WRITE,
    TIMEOUT,
    CANCELLED,
    NATIVE_FAILURE,
    WRITE_UNCERTAIN,
    DISCONNECTED,
    TRANSPORT_FAILURE,
    SERVICE_UNAVAILABLE,
    INTERNAL_ERROR,

    /** The object has been closed; no further operation is possible. */
    CLOSED;

    companion object {
        internal fun fromWire(value: String?): TrampErrorCode =
            ErrorCode.fromWire(value ?: "")?.let { code ->
                entries.firstOrNull { it.name == code.wire }
            } ?: INTERNAL_ERROR
    }
}

/** A structured TRAMP failure carrying its protocol code and diagnostic details. */
class TrampException(
    val code: TrampErrorCode,
    message: String,
    val details: Json.Obj? = null,
    cause: Throwable? = null,
) : Exception(message, cause) {
    override fun toString(): String = "TrampException($code): $message"
}

/** Convenience access to a detail string, for example a failing port id. */
fun TrampException.detail(name: String): String? =
    (details?.fields?.get(name) as? Json.Str)?.value

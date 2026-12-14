package dev.tramp.android

import dev.tramp.protocol.Format
import dev.tramp.protocol.Payload

/**
 * A MIDI payload in its native format.
 *
 * Byte streams and UMP words are distinct types; the library never converts one into the other,
 * because a conversion would change what the instrument receives.
 */
sealed class MidiPayload {
    abstract val format: Format
    abstract val sizeBytes: Int

    class Bytes(val bytes: ByteArray) : MidiPayload() {
        override val format: Format get() = Format.MIDI1_BYTES
        override val sizeBytes: Int get() = bytes.size
        override fun equals(other: Any?): Boolean = other is Bytes && bytes.contentEquals(other.bytes)
        override fun hashCode(): Int = bytes.contentHashCode()
        override fun toString(): String = "MidiPayload.Bytes(${bytes.size} bytes)"
    }

    class Words(val words: IntArray) : MidiPayload() {
        override val format: Format get() = Format.UMP
        override val sizeBytes: Int get() = words.size * 4
        override fun equals(other: Any?): Boolean = other is Words && words.contentEquals(other.words)
        override fun hashCode(): Int = words.contentHashCode()
        override fun toString(): String = "MidiPayload.Words(${words.size} words)"
    }

    internal fun toPayload(): Payload = when (this) {
        is Bytes -> Payload.Bytes(bytes)
        is Words -> Payload.Words(words)
    }

    companion object {
        internal fun from(payload: Payload): MidiPayload = when (payload) {
            is Payload.Bytes -> Bytes(payload.bytes)
            is Payload.Words -> Words(payload.words)
        }
    }
}

/** One received MIDI record: a chunk of a byte stream, or one or more complete UMP packets. */
data class MidiEvent(
    val portId: String,
    val sequence: Long,
    val timestampNs: Long?,
    val payload: MidiPayload,
) {
    val format: Format get() = payload.format
}

/** Receives events for one subscription. Callbacks run on an internal worker, never on Binder. */
interface MidiListener {
    fun onEvent(event: MidiEvent)

    /** The stream could not continue; the subscription is finished. */
    fun onError(error: TrampException)

    /** The stream ended normally or because its access ended. */
    fun onClosed(reason: String)
}

/** States of a write transaction, as reported by the server. */
enum class WriteState(val wire: String) {
    ACCEPTED("accepted"),
    SUBMITTING("submitting"),
    SUBMITTED("submitted"),
    CANCELLED("cancelled"),
    FAILED("failed"),
    UNCERTAIN("uncertain");

    companion object {
        fun fromWire(value: String?): WriteState? = entries.firstOrNull { it.wire == value }
    }
}

data class WriteOutcome(
    val state: WriteState,
    val error: TrampException?,
)

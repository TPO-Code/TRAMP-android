package dev.tramp.android

import android.content.Context
import dev.tramp.protocol.Protocol
import dev.tramp.protocol.Version

/**
 * Entry point of the reusable TRAMP Android client library.
 *
 * The library talks to the local TRAMP service over its documented Binder interface. It never
 * opens MIDI hardware, scans Bluetooth devices or bypasses the server.
 */
object Tramp {
    /** The protocol specification revision implemented by this library. */
    const val SPEC_REVISION: String = Protocol.SPEC_REVISION

    /** The wire protocol version offered during negotiation. */
    val WIRE_VERSION: Version = Protocol.WIRE_VERSION

    /**
     * Declare this permission in the consuming application's manifest so the server activity can
     * offer explicit authorization. Applications signed with the server's certificate are trusted
     * without it.
     */
    const val CLIENT_PERMISSION: String = "dev.tramp.permission.USE_TRAMP"

    /** Creates a client. Nothing happens until [TrampClient.connect] is called. */
    fun client(context: Context, config: ClientConfig = ClientConfig()): TrampClient =
        TrampClient.local(context, config)
}

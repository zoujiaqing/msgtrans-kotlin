package msgtrans.transport

import neton.io.core.IoStream
import neton.io.net.peerAddress

/**
 * A transport stream whose peer is not reachable through the socket's `getpeername`: QUIC sessions
 * and WebSocket handshakes terminate the address elsewhere (a UDP path or a proxy header), so the
 * transport exposes it here instead. [Connection.remoteAddress] prefers this over the socket query.
 */
interface RemoteAddressStream {
    /** The peer's IP address, `SocketAddress.ipString()` form (no port); null when unknown. */
    val remoteAddress: String?
}

/** Resolve a stream's peer IP: [RemoteAddressStream] first, then neton-io's socket `peerAddress`. */
internal fun remoteAddressOf(stream: IoStream): String? {
    (stream as? RemoteAddressStream)?.remoteAddress?.let { return it }
    return runCatching { stream.peerAddress?.toCanonical()?.ipString() }.getOrNull()
}

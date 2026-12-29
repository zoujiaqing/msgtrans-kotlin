package msgtrans.transport

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import neton.io.net.runReactor
import msgtrans.core.Compression
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

// Test ports are deliberately below 32768, outside the kernel's ephemeral range
// (/proc/sys/net/ipv4/ip_local_port_range, typically 32768-60999). A fixed listen port
// inside that range intermittently loses the bind to some other process's outbound
// connection, which SO_REUSEADDR does not help with — it surfaces as a flaky EADDRINUSE.
/**
 * P0/v1 acceptance for the actor transport: request/response, one-way events, and server push
 * over real TCP with the msgtrans wire codec on the neton-io reactor.
 */
class RequestResponseTest {
    @Test
    fun metadataAcrossTcp() = runReactor {
        val port = 19689
        val server = Transport.bind(this, "127.0.0.1", port) { peer ->
            peer.onRequestMessage { request ->
                Message(request.bizType, request.metadata, request.payload)
            }
            peer.launch {
                val event = peer.events().first()
                peer.send(event.payload, metadata = event.metadata)
            }
        }
        val job = launch { server.acceptLoop() }
        val client = Transport.connect(this, "127.0.0.1", port)
        try {
            val meta = byteArrayOf(0, -1, 42)
            val body = "compressed".encodeToByteArray()
            val reply = client.requestMessage(body, 7, compression = Compression.Zlib, metadata = meta)
            assertEquals(7, reply.bizType)
            assertContentEquals(meta, reply.payload)
            assertContentEquals(body, reply.metadata)
            client.send(body, metadata = meta)
            assertContentEquals(meta, client.events().first().metadata)
        } finally {
            client.close()
            job.cancelAndJoin()
            server.close()
        }
    }


    @Test
    fun requestResponse() = runReactor {
        val port = 19500
        val server = Transport.bind(this, "127.0.0.1", port) { conn ->
            conn.onRequest { payload, _ -> ("reply:" + payload.decodeToString()).encodeToByteArray() }
        }
        val serverJob = launch { server.acceptLoop() }

        val conn = Transport.connect(this, "127.0.0.1", port)
        val response = conn.request("ping".encodeToByteArray(), bizType = 7)
        assertEquals("reply:ping", response.decodeToString())

        conn.close()
        serverJob.cancelAndJoin()
        server.close()
    }

    @Test
    fun oneWayEvents() = runReactor {
        val port = 19501
        val received = mutableListOf<String>()
        val server = Transport.bind(this, "127.0.0.1", port) { conn ->
            conn.onRequest { payload, _ -> payload.decodeToString().uppercase().encodeToByteArray() }
            conn.launch { conn.events().collect { received.add(it.payload.decodeToString()) } }
        }
        val serverJob = launch { server.acceptLoop() }

        val conn = Transport.connect(this, "127.0.0.1", port)
        assertEquals("A", conn.request("a".encodeToByteArray()).decodeToString())
        conn.send("notify".encodeToByteArray(), bizType = 1)
        // A round-trip ensures the one-way was processed before we assert.
        conn.request("z".encodeToByteArray())
        assertEquals(listOf("notify"), received)

        conn.close()
        serverJob.cancelAndJoin()
        server.close()
    }

    @Test
    fun reverseRequestDoesNotDeadlock() = runReactor {
        val port = 19503
        // The server handler answers by making a reverse request back to the client on the same
        // connection. With an inline read loop this deadlocks; with the decoupled handler it works.
        val server = Transport.bind(this, "127.0.0.1", port) { conn ->
            conn.onRequest { payload, _ ->
                val back = conn.request("who?".encodeToByteArray())
                ("server-got:" + back.decodeToString()).encodeToByteArray()
            }
        }
        val serverJob = launch { server.acceptLoop() }

        val conn = Transport.connect(this, "127.0.0.1", port)
        conn.onRequest { payload, _ -> ("client-saw:" + payload.decodeToString()).encodeToByteArray() }

        val reply = conn.request("hi".encodeToByteArray())
        assertEquals("server-got:client-saw:who?", reply.decodeToString())

        conn.close()
        serverJob.cancelAndJoin()
        server.close()
    }

    @Test
    fun serverPush() = runReactor {
        val port = 19502
        val server = Transport.bind(this, "127.0.0.1", port) { conn ->
            conn.launch { conn.send("welcome".encodeToByteArray(), bizType = 9) }
        }
        val serverJob = launch { server.acceptLoop() }

        val conn = Transport.connect(this, "127.0.0.1", port)
        val push = conn.events().first()
        assertEquals("welcome", push.payload.decodeToString())
        assertEquals(9, push.bizType)

        conn.close()
        serverJob.cancelAndJoin()
        server.close()
    }

    @Test
    fun compressedTrafficIsPlaintextAtEveryApplicationBoundary() = runReactor {
        val port = 19504
        val requestBody = "request-body:".repeat(1_000).encodeToByteArray()
        val eventBody = "event-body:".repeat(1_000).encodeToByteArray()
        val receivedEvents = mutableListOf<ByteArray>()
        val server = Transport.bind(
            this,
            "127.0.0.1",
            port,
            ConnectionConfig(responseCompression = Compression.Zlib),
        ) { conn ->
            conn.onRequest { payload, _ ->
                assertContentEquals(requestBody, payload)
                payload
            }
            conn.launch { conn.events().collect { receivedEvents += it.payload } }
        }
        val serverJob = launch { server.acceptLoop() }

        val conn = Transport.connect(this, "127.0.0.1", port)
        val response = conn.request(requestBody, bizType = 7, compression = Compression.Zstd)
        assertContentEquals(requestBody, response)
        conn.send(eventBody, bizType = 8, compression = Compression.Zlib)
        conn.request(requestBody, compression = Compression.Zstd) // ordering barrier
        assertContentEquals(eventBody, receivedEvents.single())

        conn.close()
        serverJob.cancelAndJoin()
        server.close()
    }

    @Test
    fun decompressionLimitClosesOnlyTheOffendingConnection() = runReactor {
        val port = 19505
        var handlerRan = false
        val server = Transport.bind(
            this,
            "127.0.0.1",
            port,
            ConnectionConfig(maxDecompressedPayloadLength = 1_024),
        ) { conn ->
            conn.onRequest { payload, _ -> handlerRan = true; payload }
        }
        val serverJob = launch { server.acceptLoop() }
        val conn = Transport.connect(this, "127.0.0.1", port)

        assertFailsWith<ConnectionClosedException> {
            conn.request(ByteArray(2_048) { 1 }, compression = Compression.Zstd)
        }
        assertFalse(handlerRan)

        serverJob.cancelAndJoin()
        server.close()
    }
}

# msgtrans-kotlin

> Development builds use Kotlin 2.5.0 and Gradle 9.7.1. Native consumers need a compatible 2.5 compiler. macOS builds target Apple Silicon. Published releases retain their original compiler versions.

A Kotlin/Native implementation of the [msgtrans](https://github.com/zoujiaqing/msgtrans) wire
protocol and transport, built on the [neton-io](../io) reactor.

It is the language mapping of the msgtrans Rust surface and the TypeScript client: same Packet
semantics, same request/response correlation, same wire bytes. The wire format is the single
source of truth and cross-language conformance is the contract.

## Metadata in the Rust 2.1 API

**Fixed header (16 bytes) → metadata → payload.** Like HTTP headers, metadata
carries context such as an application version, language, time zone or trace ID.
The peers agree on the encoding. MsgTrans passes these bytes through unchanged
and compresses only the payload. Responses can carry independent metadata.

Wire v1 is unchanged. At byte offset 8, a big-endian unsigned 16-bit integer
gives the metadata length (0–65,535 bytes). Zero means the payload starts at
byte 16. Reserved flags remain separate.

This checkout replaces `Packet.extHeader` with `Packet.metadata`. Recompile Kotlin
callers and update named arguments. Published releases keep their original APIs.

```kotlin
// Same application-defined language TLV as the Rust and TypeScript examples.
val metadata = byteArrayOf(2, 0, 5) + "zh-CN".encodeToByteArray()
val body = """{"text":"hello"}""".encodeToByteArray()
connection.send(body, metadata = metadata)
val reply = connection.requestMessage(body, metadata = metadata)
println(reply.metadata.size)
```

`request()` still returns the payload. Use `events()` for one-way messages and
`onRequestMessage { req -> Message(req.bizType, result, responseMetadata) }`
for metadata-aware handlers. Registering either request handler replaces the other.
For packets use `packet.withMetadata(bytes)` and `packet.metadataLength`.
Configure `ConnectionConfig.maxMetadataSize` for both directions.

## Architecture

The **contracts** (stable) and the **current implementation** (replaceable) are kept separate on
purpose, so the execution model can change without touching callers.

Contracts:
- **Single ownership.** A connection and all its state (pending-request registry, id counters,
  send queue) are owned by one reactor thread and touched only there — no locks. Calling a
  connection's I/O from another thread is rejected, not silently raced.
- **Handler off the read path.** Inbound requests are handled off the read loop, so a slow or
  reentrant handler (e.g. one issuing a reverse request) never blocks response completion or
  deadlocks.
- **Finite everything.** The outbound queue is byte-bounded (senders suspend), in-flight requests
  are count-bounded, and every request has a timeout. Memory cannot grow without bound; a request
  cannot wait forever.
- **One response per request.** The registry is the sole arbiter; the request id is per-session
  and monotonic, one-way messages use a separate counter.
- **Terminal states release once.** close, peer EOF, socket error, timeout and cancellation each
  free the registry, queues and waiters exactly once (see the class doc on `Connection`).
- **Compression is normalized at one boundary.** Outbound zstd/zlib is applied before framing;
  compressed input may expand to at most 16 MiB and is decompressed before any handler or pending
  request. Uncompressed input keeps the existing frame-size limit.

Current implementation (a per-connection actor with coroutines; may be replaced if a benchmark
justifies it — the contracts above will not change):

```
Connection
├── read loop    → Response → complete pending; Request → handler queue; OneWay → events
├── handler loop → drain request queue → onRequest → enqueue reply   (off the read path)
├── write path   → CHANNEL: mailbox + write coroutine (default) | INLINE: single-writer (experiment)
└── registry     → messageId → pending response (+ in-flight cap, timeouts)
        │
   neton-io reactor (kqueue / epoll / poll / io_uring), single thread
```

## Public API and compatibility

The public surface is `Transport`, `Connection`, `ConnectionConfig`, `Message`, the exceptions,
and neton-io's `runReactor` / `IoStream` / `Buffer`. It deliberately exposes **no** file
descriptor, `Channel`, `CompletableDeferred`, reactor or driver type, so the internal execution
model and buffer implementation can be replaced without a source change for callers. `WriteMode`
is an experimental performance knob and may change or disappear.

Toolchain boundary: during development neton-io is consumed as a sibling `includeBuild` under the
same coordinates it is published with, so both compile with one Kotlin/Native version. KLIB binary
compatibility across Kotlin versions is not guaranteed; a consumer pins the Kotlin version of the
release it depends on.

## Modules

One published artifact, `com.netonstream:msgtrans`, the way the Rust crate is one crate:

- package `msgtrans.core` — `Packet`, `PacketCodec` (wire-exact, big-endian), zstd/zlib payload
  codecs, types.
- package `msgtrans.transport` — the `Connection` session, `Transport` client/server, the
  `ClientTransport`/`ServerTransport` protocol seam (TCP here). Runs on the neton-io reactor.

`com.netonstream:msgtrans-quic` (native targets and the JVM) adds QUIC: `QuicClientTransport` /
`QuicServerTransport` on `com.netonstream:quic`, wire-compatible with msgtrans-rust's QUIC transport
(see [QUIC](#quic)). It is a separate artifact because it brings QUIC and OpenSSL, which TCP users and
the JVM / Android artifact do not need. Likewise `com.netonstream:msgtrans-websocket` (native targets and the JVM):
`WebSocketClientTransport` / `WebSocketServerTransport` on `com.netonstream:websocket`, wire-compatible
with msgtrans-rust's WebSocket transport (see [WebSocket](#websocket)). The RPC layer will be an add-on
module too; nothing needs the codec without the session, so those two are not split.
`msgtrans-bench` (the harness behind `bench/run.sh`) is not published.

```kotlin
dependencies { implementation("com.netonstream:msgtrans:0.5.0") }
```

Consumers must compile with the same Kotlin version as the release (2.4.20 from 0.3.0 on; 0.2.0 was built with 2.4.0):
the artifacts are klibs, and klib binary compatibility is bound to the compiler version.

**0.5.0** (2026-10-20), with **msgtrans-quic 0.2.0** and **msgtrans-websocket 0.2.0**: the JVM and Android
targets (desktop and Android apps; JVM sources compiled at language 2.2 so Kotlin 2.1 hosts can read the metadata),
QUIC and WebSocket transports in common code, bounded WebSocket admission and hardened connection cleanup; on io
0.4, quic 0.3.0, websocket and tls-websocket 0.3.0.

**0.4.0** (2026-10-10), with **msgtrans-websocket 0.1.0** and **msgtrans-quic 0.1.1**: WebSocket, interoperable with
msgtrans-rust ([WebSocket](#websocket)); the declared `WebSocketClientTransport` stub left this artifact.
msgtrans-quic 0.1.1 is 0.1.0 on msgtrans 0.4.0.

**0.3.0** (2026-10-09), with **msgtrans-quic 0.1.0**: QUIC, interoperable with msgtrans-rust ([QUIC](#quic)); a
transport declares how packets are delimited on its stream (`Framing`, `LengthPrefixedPacketCodec`), and the declared
`QuicClientTransport` stub left this artifact; zstd compression of incompressible payloads larger than about 1 KB
failed in 0.2.0 (zstd-kmp misreports the input consumed when a call starts past index 0) and works now; io 0.3.3.

## Usage

The API mirrors the Rust msgtrans surface: pick a transport, then use the same `send` / `request`
over it: TCP here, QUIC in `msgtrans-quic`, WebSocket in `msgtrans-websocket`; the session API is the
same over each.

```kotlin
runReactor {
    val server = Transport.bind(this, TcpServerTransport("0.0.0.0", 9000)) { conn ->
        conn.onRequest { payload, _ -> ("reply:" + payload.decodeToString()).encodeToByteArray() }
    }
    launch { server.acceptLoop() }

    val conn = Transport.connect(this, TcpClientTransport("127.0.0.1", 9000),
        ConnectionConfig(requestTimeoutMillis = 5_000, maxInFlightRequests = 256))

    conn.send("hello".encodeToByteArray(), compression = Compression.Zstd)

    val reply = conn.request(
        "ping".encodeToByteArray(), bizType = 7, compression = Compression.Zlib,
    )
    // request throws RequestTimeoutException on timeout, ConnectionClosedException on close;
    // requestOrNull returns null on timeout (mirrors Rust `request(...).data: Option`):
    val data: ByteArray? = conn.requestOrNull("what time is it?".encodeToByteArray())
    if (data != null) println(data.decodeToString()) else println("request timed out")

    conn.events().collect { msg -> /* inbound one-way / server push */ }
}
```

`Transport.connect(scope, host, port, …)` / `bind(scope, host, port, …)` remain as TCP
conveniences. `Connection` is callable from any thread — a call off the owning reactor is posted to
it — so a connection reference can be shared with worker threads safely.

### QUIC

```kotlin
dependencies { implementation("com.netonstream:msgtrans-quic:0.2.0") }

runReactor {
    val serverTransport = QuicServerTransport("0.0.0.0", 9443, Certificates.pem(certPem), PrivateKey.pem(keyPem))
    val server = Transport.bind(this, serverTransport) { conn -> conn.onRequest { payload, _ -> payload } }
    launch { server.acceptLoop() }

    val client = QuicClientTransport("example.com", 9443, Certificates.system())   // or the server's CA
    val conn = Transport.connect(this, client)
    conn.request("ping".encodeToByteArray())
}
```

The wire matches Rust MsgTrans 2.0: standard QUIC with TLS 1.3, one
bidirectional stream, and a four-byte big-endian length before each Packet.
Both sides prefer ALPN `msgtrans/2`. For that ALPN only, the client writes
`MSGTRANS` followed by byte `0x02` before any Packet. The server consumes
that preface before exposing the session, so it can send first, and the client
does not wait for a readiness reply. When a 2.0 beta negotiates `msgtrans/1`,
there is no preface: the client must send the first Packet.

Defaults are 30 s idle, 15 s keep-alive, and 10 s connect timeout. The server's
certificate is verified against the selected trust anchors and name. Address
attempts are staggered so an unreachable IPv6 address does not delay IPv4
until the full handshake timeout.

Interop with msgtrans-rust 2.1.0 is verified both ways (`interop/run-quic-interop.sh` with
`interop/rust-peer`, in CI on Linux with epoll and io_uring): requests of 0 B to 3 MB, zstd and zlib,
64 concurrent requests, one-way echo with metadata, a server-initiated request answered by the client, and the
refusal of a server certificate from another CA in each direction.

### WebSocket

```kotlin
dependencies { implementation("com.netonstream:msgtrans-websocket:0.2.0") }

runReactor {
    val serverTransport = WebSocketServerTransport("0.0.0.0", 8080, path = "/")
    val server = Transport.bind(this, serverTransport) { conn -> conn.onRequest { payload, _ -> payload } }
    launch { server.acceptLoop() }

    val conn = Transport.connect(this, WebSocketClientTransport("ws://example.com:8080/"))
    conn.request("ping".encodeToByteArray())
}
```

The wire is msgtrans-rust's (`WebSocketAdapter`): one binary message per packet (a text message, or a
binary one that is not exactly one packet, ends the session), subprotocol `msgtrans.v1` offered by the
client and echoed by the server (a client offering none is accepted), upgrades only on the server's
`path` (404 otherwise). Defaults follow msgtrans-rust (`WebSocketTransportOptions`): a ping every 30 s,
the session ended when one is not answered within 10 s, a 10 s handshake timeout; handshakes run beside
the accept loop. `wss://`: the client takes a `TlsConnector` (`WssConnector` from
`com.netonstream:tls-websocket`), the server a `tlsAcceptor` (`{ tlsAccept(it, context) }` from
`com.netonstream:tls`; msgtrans-rust's WebSocket server has no TLS of its own).

Interop with msgtrans-rust 2.1.0 is verified (`interop/run-websocket-interop.sh`, in CI on Linux
with epoll and io_uring): the same checklist as QUIC over `ws://` in both directions and with the Rust
client over `wss://` to the Kotlin server, plus a client on another path (404) and a client trusting
another CA refused.

### Test against an unpacked Rust 2.1.0 candidate

```bash
interop/build-rust-candidate.sh /path/to/unpacked/msgtrans-2.1.0 /tmp/msgtrans-interop-peer
(cd interop && ./gen-certs.sh)
MSGTRANS_INTEROP_SERVER_FIRST=1 interop/run-quic-interop.sh \
  msgtrans-quic/build/bin/macosArm64/debugTest/test.kexe /tmp/msgtrans-interop-peer/target/release/peer
interop/run-websocket-interop.sh \
  msgtrans-websocket/build/bin/macosArm64/debugTest/test.kexe /tmp/msgtrans-interop-peer/target/release/peer
```

The QUIC check requires a server message before the client sends any Packet in
both directions. CI pins the Rust peer to `bc3f58e` until the 2.1.0 crate is published.
Both peers verify the one-way metadata bytes independently of the payload.

## Build and test

```bash
./gradlew :msgtrans:macosArm64Test              # codec + request/response over real TCP
./gradlew :msgtrans-quic:macosArm64Test         # the session over QUIC
./gradlew :msgtrans-websocket:macosArm64Test    # the session over WebSocket
(cd interop/rust-peer && cargo build --release) && (cd interop && ./gen-certs.sh) && \
  interop/run-quic-interop.sh msgtrans-quic/build/bin/macosArm64/debugTest/test.kexe interop/rust-peer/target/release/peer
interop/run-websocket-interop.sh msgtrans-websocket/build/bin/macosArm64/debugTest/test.kexe interop/rust-peer/target/release/peer
./gradlew :msgtrans:linkDebugTestLinuxX64       # cross-compile for Linux
./gradlew :msgtrans:linkDebugTestAndroidNativeArm64
adb push msgtrans/build/bin/androidNativeArm64/debugTest/test.kexe /data/local/tmp/
adb shell /data/local/tmp/test.kexe              # on an arm64 device or emulator
```

## Status

Wire-exact Packet codec (verified against the exact byte layout), zstd/zlib compression, and transport
(request/response with timeouts and an in-flight cap, one-way events, server push) with the
contracts above. Request timeouts use the neton-io reactor timer.

Verified (2026-09-15), reproducible: `msgtrans:linuxX64Test` — 22 cases (ContractTest 8,
FaultIsolation 1, OutboundBudget 3, RequestDeadline 2, RequestResponse 6, WriteMode 2) — passes
with 0 failures on a Rocky Linux 9.8 / kernel 5.14 / x86_64 host under **epoll**; the codec cases
passes there too, and macOS (kqueue) passes the same cases. The pre-compression 20-case suite also
passed under io_uring and io_uring at SQ depth 8 on that host on 2026-09-13; the host currently has
io_uring disabled at the kernel level, so the two new compression transport cases have not been
re-run with that driver. This is test-case pass over the
contracts (dual call entry incl. a request issued from another thread, timeout incl. the in-flight
slot wait, terminal-state cleanup, backpressure, the transport binding, requestOrNull), not a
guarantee of every path or of scalability/tail-latency/memory behaviour under sustained load.

Cross-language wire interop with the **Rust** msgtrans (2026-09-13, reproducible): verified both
directions against the Rust `echo_server` example in passive mode (byte-for-byte echo, biz_type/id
preserved) over TCP. Kotlin client -> Rust server: `benchClient mode=framed|rpc host=127.0.0.1
port=18091` — 30k+ request/responses, 0 errors, and the framed layer checks type/id/biz_type/payload
exactly. Rust client -> Kotlin server: the Rust `echo_client_tcp` example against `benchServer
mode=rpc port=8001` receives the correct echoed responses. This exercises encode/decode in both
languages. Reproduce with `scripts/interop-rust.sh` (builds the Rust echo
example and both Kotlin bench binaries, runs both directions, asserts 0 errors). Still open: a shared **fixture-based** conformance suite (the Rust repo has
`wire_format_fixtures`; running the same vectors in a Kotlin test is the remaining gate), and TS
interop. API/toolchain boundary above covers the supported range (TCP, QUIC and WebSocket).

Compression interoperability is verified in both directions against msgtrans-rust with `flate2`
and `zstd`: Rust fixtures decode in Kotlin, and Kotlin output decodes in Rust. The zstd codec is
Square's native KMP packaging of libzstd on Apple and Linux; it publishes no Android Native variant,
so the four `androidNative*` targets compile the vendored upstream zstd 1.5.7
(`src/nativeInterop/zstd`, built with the NDK's clang and embedded in the klib) behind the same
streaming calls. zlib uses the platform library through the deflate/inflate stream API, whose
counters have one width on every target.

JVM (2026-10-03): the transport is common code over neton-io's NIO reactor; zstd comes from zstd-kmp's JVM
artifact and zlib from `java.util.zip`. The full suite (44 cases, moved to commonTest) passes on JDK 17
(`./gradlew :msgtrans:jvmTest`) as on macOS. Bytecode 1.8, so an Android library can depend on it.

Android apps (2026-10-11) use the JVM artifacts, plus OpenSSL's Android libraries for QUIC and wss:

```kotlin
android {
    defaultConfig {
        minSdk = 24                                          // the stack's floor
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }  // the ABIs openssl-android-natives has
    }
    packaging { resources { excludes += "META-INF/native/**" } }  // the openssl jar's desktop libraries
}
dependencies {
    implementation("com.netonstream:msgtrans-quic:<version>")
    implementation("com.netonstream:openssl-android-natives:<openssl version>")
}
```

- **Kotlin 2.1 hosts.** The metadata 2.2 compatibility path applies to older releases only.
  The development branch uses Kotlin 2.5.0 for both Native and JVM. The older consumer fixtures
  below do not establish compatibility with this branch.
- **R8.** The keep rules ship inside the jars (`META-INF/proguard`). msgtrans's jar also covers zstd-kmp:
  zstd-kmp ships no rules, and once R8 renames its classes, the first zstd call aborts the app.
- **zstd.** zstd works in apps: AGP picks zstd-kmp's Android variant, which carries its own libraries.
- **minSdk 24.** This comes from the bytecode: `interop/android-min-api.py` checks every platform reference
  against the SDK's `api-versions.xml`. The API 26 references are unsigned arithmetic, which D8 backports.
- **What is checked.**
  - `interop/consumer-kotlin21` compiles against staged artifacts with Kotlin 2.1.21 and runs QUIC, ws
    and wss echo on a desktop JVM.
  - `interop/android-app-smoke.sh` builds `interop/android-app-kotlin21` and runs it on a device.
    That app is Kotlin 2.1.21, built with AGP as an R8 release, and runs the same three echoes inside
    an app, plus zstd- and zlib-compressed requests.
  - Both passed against staged artifacts on 2026-10-11, on Android 16 (API 36) and Android 7.0
    (API 24), both arm64-v8a emulators.
  - x86_64 is built but has not been run.
  - These are protocol smokes in ART, not device or network qualification.

Android Native (2026-10-03): the full suite (44 cases, including the Rust fixtures and compressed
transport) passes on an arm64-v8a emulator (API 36) running the test binary under adb; armeabi-v7a,
x86 and x86_64 compile and link. Building those targets needs an NDK (`ANDROID_NDK_HOME`, or the
newest under `<sdk>/ndk`). The zlib compressor moved from `compress2` to deflate streaming at the
same default level for that width reason; Kotlin-to-Rust zlib decoding has not been re-run since. Next: the remaining wire
fixtures against Rust/TS, WebSocket transport, and the metadata/route-tag path.

## Benchmark

`bench/run.sh` measures three comparable layers with one harness (`bench/README.md`): `raw`
(neton-io byte echo), `framed` (msgtrans wire over neton-io `Framed`/`serve`, no actor) and `rpc`
(the full `Connection` actor). Same connection count, same payload, one outstanding request per
connection; connect / warmup / measure / exit are timed separately; every response is validated and
a failure is counted as an error, never as throughput. Raw results plus host, load, driver, git
revisions and binary checksums are stored under `bench/results/<stamp>-<label>/`.

Same-host macOS kqueue (Apple M1 Pro, release, 64 B, 1 in-flight/conn, 3 repeats, median):

| conns | raw | framed | rpc | results dir |
|---|---|---|---|---|
| 50 | 106,712 req/s (p99 0.64 ms) | 97,452 (p99 1.05 ms) | 82,752 (p99 1.54 ms) | `20260912T202440Z-macos-kqueue-c50-rerun` |
| 200 | 106,087 (p99 3.0 ms) | 98,931 (p99 4.1 ms) | 91,436 (p99 3.1 ms) | `20260912T202222Z-macos-kqueue-c200-rerun` |
| 500 | 99,088 (p99 7.9 ms) | 96,429 (p99 9.2 ms) | 87,367 (p99 8.7 ms) | `20260912T202330Z-macos-kqueue-c500-rerun` |

All runs validated every response (0 errors, 0 timeouts). Server RSS at 500 connections: 47–57 MiB.

Limitations: the host carried unrelated load throughout (load average ~7.5 on 10 cores during the
`-rerun` directories, 11–43 during the earlier ones). In the earlier directories the 200-connection
`rpc` and 500-connection `raw` runs collapsed with both processes mostly idle; host load is a
plausible cause and the reruns were tight, but the cause is **not confirmed** (an idle-both-sides
collapse is also what a wakeup/wait defect looks like). Those runs are kept with a `NOTE.md` as
anomalous runs of unconfirmed cause; the harness now records per-connection progress so a stuck
connection can be told from a global slowdown next time. Check `load_avg_at_start` in `meta.json`
before reading any directory. What these numbers support: under this load and cadence (1 in-flight,
not saturated) `rpc` throughput is below `framed` and the reported p99 values are close. They do not
isolate the actor, the request table or client-side cost, and say nothing about tail latency near
saturation. No Linux
(epoll / io_uring) numbers were produced with this harness yet; the previous README table (Linux,
`requestClient`) used a different client and is not comparable.

What the gaps mean: `framed − raw` is the combined cost of the 16-byte header, encode/decode and
`Packet` allocation; `rpc − framed` is the combined cost of the actor (pending registry,
`CompletableDeferred`, request queue, outbound mailbox, three coroutines per connection). The gap
locates cost; it does not attribute it to any single queue or object — that needs a controlled A/B.

An earlier "does not complete at ~200 connections" observation was an io_uring SQ-ring overflow in
neton-io (fixed there); the previous engineer reports the neton-io 400-connection regression passing
at ring depth 4/8. That report has not been re-run here.

### Execution-model experiments

Single-variable A/B runs, interleaved per repeat (`bench/run.sh --ab`), same host and cadence as above.

**B1 — outbound path: bounded Channel + write coroutine (A) vs inline single-writer state machine
(`MSGTRANS_WRITE_MODE=inline`).** Read loop, serial handler loop, pending registry and
`CompletableDeferred` unchanged; one packet per socket write in both.

| conns | A channel (5 runs, median, min..max) | B1 inline | dir |
|---|---|---|---|
| 50 | 91,139 (86,478..92,616) | 89,647 (84,287..92,483) | `20260912T205624Z-ab-b1-c50` |
| 200 | 89,478 (79,897..92,470) | 89,063 (86,927..91,603) | `20260912T205740Z-ab-b1-c200` |

Result: **no stable benefit** at 1 in-flight per connection; the difference is inside the run-to-run
spread. B1 stays available behind `WriteMode` for other cadences (pipelined sends, many senders per
connection) but is not adopted as default.

**CPU samples** (`sample(1)`, `bench/results/20260912T2100Z-hotspots-macos/`): most reactor-thread
samples sit in `recvfrom`/`sendto`/`kevent`, Kotlin user code is the small remainder, in both
`framed` and `rpc`. Caveat: a sample stopped in `kevent` may be *waiting* (same-host, 1 in-flight,
the peer's turn), so these shares are not CPU shares and the earlier reading that `rpc` "doubles
the kevent calls" was not supported — the reactor drains all tasks before it polls, so extra
coroutine hops do not add polls. Syscall behaviour is now **counted** instead (`NETON_IO_STATS=1`,
per-request table in `summary.md`): e.g. 2 `recv` per request on the client, one of them EAGAIN
(speculative read before readiness), 1 `send`, and ~0.3 `kevent` at 8 connections. The next
single-variable experiment is the reactor's local task budget (`NETON_IO_TASK_BUDGET`), compared
on poll count, throughput and tail latency; arm-once / edge-triggered is a separate experiment
because it changes the event contract. B2 remains a candidate if a profile shows user-space
dominating.

**Cost of the request-timeout contract** (`MSGTRANS_REQUEST_TIMEOUT_MS`, dir
`20260912T220422Z-rpc-timeout-cost-c50`, 6 interleaved repeats, host load ~9): wrapping every
request in `withTimeout` (default 30s) costs about 12% throughput and raises p99.

| rpc, 50 conns | timeout off | timeout 30s (default) |
|---|---|---|
| throughput req/s (median) | 90,040 | 79,202 |
| p99 (us) | 999 | 1,475 |

The timeout is on by default because "a request cannot wait forever" is a contract. It first
used `withTimeout` (a TimeoutCoroutine per request); replacing that with one deadline registered
directly on the reactor timer closed the gap to within the run-to-run spread:

| rpc, 50 conns | timeout off | timeout 30s |
|---|---|---|
| withTimeout (old) | 90,040 | 79,202 |
| direct deadline (now) | 84,612 | 83,821 |

(`20260912T220833Z-rpc-timeout-cheap-c50`; rpc-0 vs the earlier run differs by host-load noise, but
the on-vs-off gap is what the interleaved pair isolates.) The knob still lets an application drop
the guarantee explicitly.

**Reactor counters and the task-budget experiment** (`NETON_IO_STATS=1`, `NETON_IO_TASK_BUDGET`;
dirs `20260912T211609Z-stats-overhead-c50`, `…-budget-c50-stats`, `…-budget-c200-stats`, host load
17–82 during these runs, so only the counters and the interleaved pairs are meaningful):

| per request (medians, client and server alike) | framed | rpc |
|---|---|---|
| recv calls / of which EAGAIN | 2.00 / 1.00 | 2.00 / 1.00 |
| send calls | 1.00 | 1.00 |
| kevent calls (50 conns, server) | 0.18 | 0.08 |
| dispatched tasks | 1.00 | 3.00 |
| zero-timeout polls (budget 0) | 0 | 0 |

- The actor costs exactly two extra continuation dispatches per request on each side; it does not
  add polls (the loop drains every task before polling, zero-timeout polls are 0).
- Every request pays one `recv` that returns EAGAIN: the reactor reads speculatively before
  arming readiness, and at 1 in-flight the response is never there yet. That is the one clearly
  wasted syscall per request in this cadence; changing the read-before-arm policy is a candidate
  single-variable experiment (it trades that syscall for latency when data is already present).
- Task budget 64 vs unbounded: adds zero-timeout polls (0.03–0.05/req) and no stable throughput or
  tail-latency benefit within the spread; default stays unbounded.
- Enabling the counters: no measurable throughput cost within the spread (5 interleaved pairs).

The optimization stays benchmark-driven (see SPEC): one variable per experiment, results kept under
`bench/results/`, contracts (ordering, backpressure, cancellation, close) checked by tests in both
variants.

## License

[Apache License 2.0](LICENSE).

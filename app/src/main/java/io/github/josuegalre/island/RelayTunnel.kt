package io.github.josuegalre.island

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.net.URI
import java.nio.ByteBuffer
import java.security.*
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// End-to-end encrypted private relay client matching OpenChamber's relay wire protocol
// (ECDH P-256, HKDF-SHA-256, AES-256-GCM) with multiplexed HTTP, SSE, and WebSocket streams.

private val base64UrlEncoder = Base64.getUrlEncoder().withoutPadding()
private val base64UrlDecoder = Base64.getUrlDecoder()

internal fun ByteArray.toBase64Url(): String = base64UrlEncoder.encodeToString(this)
internal fun decodeBase64Url(text: String): ByteArray? = runCatching { base64UrlDecoder.decode(text) }.getOrNull()

data class RelayConfig(
    val relayUrl: String,
    val serverId: String,
    val hostKeyX: ByteArray,
    val hostKeyY: ByteArray,
) {
    init {
        relayHttpUrl(relayUrl)
        require(identifier.matches(serverId))
        require(hostKeyX.size == 32 && hostKeyY.size == 32)
        RelayCrypto.publicKey(hostKeyX, hostKeyY)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RelayConfig) return false
        return relayUrl == other.relayUrl && serverId == other.serverId &&
            hostKeyX.contentEquals(other.hostKeyX) && hostKeyY.contentEquals(other.hostKeyY)
    }

    override fun hashCode(): Int {
        var result = relayUrl.hashCode()
        result = 31 * result + serverId.hashCode()
        result = 31 * result + hostKeyX.contentHashCode()
        result = 31 * result + hostKeyY.contentHashCode()
        return result
    }

    fun toJson(): JsonObject = JsonObject().apply {
        addProperty("relayUrl", relayUrl)
        addProperty("serverId", serverId)
        addProperty("x", hostKeyX.toBase64Url())
        addProperty("y", hostKeyY.toBase64Url())
    }

    companion object {
        fun fromCandidate(record: JsonObject): RelayConfig? = runCatching {
            val url = record.text("relayUrl") ?: return null
            val serverId = record.text("serverId") ?: return null
            val jwk = record.obj("hostEncPubJwk") ?: return null
            if (jwk.text("kty") != "EC" || jwk.text("crv") != "P-256") return null
            val x = jwk.text("x")?.let(::decodeBase64Url) ?: return null
            val y = jwk.text("y")?.let(::decodeBase64Url) ?: return null
            RelayConfig(url.trim(), serverId, x, y)
        }.getOrNull()

        fun fromStored(record: JsonObject): RelayConfig? = runCatching {
            val url = record.text("relayUrl") ?: return null
            val serverId = record.text("serverId") ?: return null
            val x = record.text("x")?.let(::decodeBase64Url) ?: return null
            val y = record.text("y")?.let(::decodeBase64Url) ?: return null
            RelayConfig(url.trim(), serverId, x, y)
        }.getOrNull()
    }
}

internal fun relayHttpUrl(input: String): HttpUrl {
    val trimmed = input.trim()
    val uri = URI(trimmed)
    val scheme = uri.scheme?.lowercase()
    require(scheme == "wss" || scheme == "ws")
    require(uri.userInfo == null && uri.fragment == null && !uri.host.isNullOrBlank())
    val mapped = (if (scheme == "wss") "https" else "http") + trimmed.substring(scheme.length)
    val httpUrl = mapped.toHttpUrl()
    require(httpUrl.isHttps || isLocalHost(httpUrl.host))
    require(httpUrl.username.isEmpty() && httpUrl.password.isEmpty() && httpUrl.fragment == null)
    return httpUrl
}

sealed class RelayError(message: String) : IOException(message) {
    class Closed(val code: Int, val reason: String) : RelayError("Relay closed ($code${if (reason.isEmpty()) "" else ": $reason"})") {
        val isDuplicateClient get() = code == 4002
    }
    class HandshakeTimeout : RelayError("Relay handshake timed out")
    class KeepaliveTimeout : RelayError("Relay keepalive timed out")
    class RequestTimeout : RelayError("Relay request timed out")
    class StreamAborted(val reason: String) : RelayError("Relay stream aborted: $reason")
    class ProtocolViolation(detail: String) : RelayError("Relay protocol error: $detail")
}

internal object RelayCrypto {
    private val hkdfInfo = "openchamber-relay-v1".toByteArray(Charsets.UTF_8)
    const val FRAME_VERSION: Byte = 1

    private val p256Params: ECParameterSpec by lazy {
        val params = AlgorithmParameters.getInstance("EC")
        params.init(ECGenParameterSpec("secp256r1"))
        params.getParameterSpec(ECParameterSpec::class.java)
    }

    fun generateKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        generateKeyPair()
    }

    fun publicKey(x: ByteArray, y: ByteArray): ECPublicKey {
        require(x.size == 32 && y.size == 32)
        val spec = p256Params
        val px = BigInteger(1, x)
        val py = BigInteger(1, y)
        val field = spec.curve.field as java.security.spec.ECFieldFp
        val p = field.p
        require(px < p && py < p)
        // Verify point lies on secp256r1: y^2 = x^3 + a*x + b (mod p)
        val lhs = py.multiply(py).mod(p)
        val rhs = px.pow(3).add(spec.curve.a.multiply(px)).add(spec.curve.b).mod(p)
        require(lhs == rhs)
        val factory = KeyFactory.getInstance("EC")
        return factory.generatePublic(ECPublicKeySpec(ECPoint(px, py), spec)) as ECPublicKey
    }

    fun jwk(key: ECPublicKey): JsonObject = JsonObject().apply {
        addProperty("kty", "EC")
        addProperty("crv", "P-256")
        addProperty("x", key.w.affineX.toUnsigned32().toBase64Url())
        addProperty("y", key.w.affineY.toUnsigned32().toBase64Url())
    }

    fun sessionKeys(own: PrivateKey, peer: PublicKey, nonce: ByteArray): Pair<ByteArray, ByteArray> {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(own)
        agreement.doPhase(peer, true)
        val shared = agreement.generateSecret()
        val material = hkdfSha256(shared, nonce, hkdfInfo, 64)
        return material.copyOfRange(0, 32) to material.copyOfRange(32, 64)
    }

    internal fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(effectiveSalt, ikm)
        val out = ByteArrayOutputStream(length)
        var t = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            out.write(t)
            counter++
        }
        return out.toByteArray().copyOf(length)
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    internal fun BigInteger.toUnsigned32(): ByteArray {
        val raw = toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size == 33 && raw[0] == 0.toByte() -> raw.copyOfRange(1, 33)
            raw.size < 32 -> ByteArray(32).also { System.arraycopy(raw, 0, it, 32 - raw.size, raw.size) }
            else -> throw IllegalArgumentException("Coordinate exceeds 32 bytes")
        }
    }
}

internal class FrameSealer(
    key: ByteArray,
    private val prefix: ByteArray = ByteArray(4).also { SecureRandom().nextBytes(it) },
) {
    private val secret = SecretKeySpec(key, "AES")
    private var counter: ULong = 0uL

    init {
        require(key.size == 32 && prefix.size == 4)
    }

    @Synchronized
    fun seal(plaintext: ByteArray): ByteArray {
        counter += 1uL
        val iv = ByteArray(12)
        System.arraycopy(prefix, 0, iv, 0, 4)
        ByteBuffer.wrap(iv, 4, 8).putLong(counter.toLong())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret, GCMParameterSpec(128, iv))
        val sealed = cipher.doFinal(plaintext)
        val frame = ByteArray(1 + 12 + sealed.size)
        frame[0] = RelayCrypto.FRAME_VERSION
        System.arraycopy(iv, 0, frame, 1, 12)
        System.arraycopy(sealed, 0, frame, 13, sealed.size)
        return frame
    }
}

internal class FrameOpener(key: ByteArray) {
    private val secret = SecretKeySpec(key, "AES")
    private var lastCounter: ULong = 0uL

    init {
        require(key.size == 32)
    }

    @Synchronized
    fun open(frame: ByteArray): ByteArray {
        if (frame.size < 1 + 12 + 16) throw RelayError.ProtocolViolation("encrypted frame too short")
        if (frame[0] != RelayCrypto.FRAME_VERSION) throw RelayError.ProtocolViolation("unknown frame version")
        val iv = frame.copyOfRange(1, 13)
        val counter = ByteBuffer.wrap(frame, 5, 8).long.toULong()
        if (counter <= lastCounter) throw RelayError.ProtocolViolation("frame counter went backwards")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, iv))
        val plaintext = try {
            cipher.doFinal(frame, 13, frame.size - 13)
        } catch (e: GeneralSecurityException) {
            throw RelayError.ProtocolViolation("authentication failed")
        }
        lastCounter = counter
        return plaintext
    }
}

internal enum class TunnelFrameType(val code: Int) {
    HTTP_REQUEST(1),
    HTTP_BODY(2),
    HTTP_RESPONSE(3),
    STREAM_END(4),
    STREAM_ABORT(5),
    WS_OPEN(6),
    WS_OPENED(7),
    WS_TEXT(8),
    WS_BINARY(9),
    WS_CLOSE(10),
    PING(11),
    PONG(12),
    DELIVERY_ACK(13);

    companion object {
        fun fromCode(code: Int): TunnelFrameType? = entries.firstOrNull { it.code == code }
    }
}

internal data class TunnelFrame(
    val type: TunnelFrameType,
    val stream: Int,
    val payload: ByteArray = ByteArray(0),
    val hasMore: Boolean = false,
) {
    fun encode(): ByteArray {
        val out = ByteArray(5 + payload.size)
        out[0] = (if (hasMore) type.code or FRAGMENT_FLAG else type.code).toByte()
        ByteBuffer.wrap(out, 1, 4).putInt(stream)
        System.arraycopy(payload, 0, out, 5, payload.size)
        return out
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TunnelFrame) return false
        return type == other.type && stream == other.stream && hasMore == other.hasMore && payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = type.hashCode()
        result = 31 * result + stream
        result = 31 * result + hasMore.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }

    companion object {
        const val FRAGMENT_FLAG = 0x80
        const val MAX_PAYLOAD = 64 * 1024 - 5 - 5

        fun decode(data: ByteArray): TunnelFrame {
            if (data.size < 5) throw RelayError.ProtocolViolation("tunnel frame too short")
            val first = data[0].toInt() and 0xff
            val code = first and FRAGMENT_FLAG.inv()
            val type = TunnelFrameType.fromCode(code)
                ?: throw RelayError.ProtocolViolation("unknown tunnel frame type $code")
            val stream = ByteBuffer.wrap(data, 1, 4).int
            return TunnelFrame(type, stream, data.copyOfRange(5, data.size), (first and FRAGMENT_FLAG) != 0)
        }

        fun chunks(payload: ByteArray): List<ByteArray> {
            if (payload.isEmpty()) return listOf(ByteArray(0))
            val parts = mutableListOf<ByteArray>()
            var offset = 0
            while (offset < payload.size) {
                val end = minOf(offset + MAX_PAYLOAD, payload.size)
                parts.add(payload.copyOfRange(offset, end))
                offset = end
            }
            return parts
        }
    }
}

internal data class RelayHttpResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
)

class RelayTunnel(
    val config: RelayConfig,
    private val handshakeTimeoutMs: Long = 30_000L,
    private val keepaliveIntervalMs: Long = 30_000L,
    private val keepaliveGraceMs: Long = 15_000L,
    private val requestTimeoutMs: Long = 15_000L,
    private val sseIdleTimeoutMs: Long = 55_000L,
) {
    private sealed interface WireEvent {
        data object Opened : WireEvent
        data class Text(val text: String) : WireEvent
        data class Binary(val bytes: ByteArray) : WireEvent
        data class Closed(val code: Int, val reason: String) : WireEvent
        data class Failed(val error: Throwable) : WireEvent
    }

    private class PendingRequest(val deferred: CompletableDeferred<RelayHttpResponse>) {
        @Volatile var status: Int? = null
        @Volatile var headers: Map<String, String> = emptyMap()
        val body = ByteArrayOutputStream()
    }

    private class PendingSse(
        val status: CompletableDeferred<Int>,
        val chunks: Channel<ByteArray>,
    )

    private class PendingSocket(val messages: Channel<String>) {
        val fragments = ByteArrayOutputStream()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wire = Channel<WireEvent>(Channel.UNLIMITED)
    private val sendLock = Any()
    private val nextStream = AtomicInteger(1)
    private val lastReceivedAt = AtomicLong(0L)
    private val requests = ConcurrentHashMap<Int, PendingRequest>()
    private val sseStreams = ConcurrentHashMap<Int, PendingSse>()
    private val sockets = ConcurrentHashMap<Int, PendingSocket>()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var sealer: FrameSealer? = null
    @Volatile private var opener: FrameOpener? = null
    @Volatile private var failure: Throwable? = null
    @Volatile private var readerJob: Job? = null
    @Volatile private var keepaliveJob: Job? = null

    val isClosed: Boolean get() = failure != null

    suspend fun connect(appVersion: String = BuildConfig.VERSION_NAME) {
        val base = relayHttpUrl(config.relayUrl)
        val dialUrl = base.newBuilder()
            .addQueryParameter("v", "1")
            .addQueryParameter("role", "client")
            .addQueryParameter("serverId", config.serverId)
            .addQueryParameter("appId", "openchamber")
            .addQueryParameter("appVersion", "island-$appVersion")
            .addQueryParameter("platform", "android")
            .build()
        val client = (if (base.isHttps) relayHttpsClient else relayLocalClient)
        val ws = client.newWebSocket(Request.Builder().url(dialUrl).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                wire.trySend(WireEvent.Opened)
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                wire.trySend(WireEvent.Text(text))
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                wire.trySend(WireEvent.Binary(bytes.toByteArray()))
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
                wire.trySend(WireEvent.Closed(code, reason))
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                wire.trySend(WireEvent.Closed(code, reason))
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                wire.trySend(WireEvent.Failed(t))
            }
        })
        socket = ws

        val ephemeral = RelayCrypto.generateKeyPair()
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val hello = JsonObject().apply {
            addProperty("t", "hello")
            addProperty("v", 1)
            add("clientPubJwk", RelayCrypto.jwk(ephemeral.public as ECPublicKey))
            addProperty("nonce", nonce.toBase64Url())
        }.toString()

        var helloJob: Job? = null
        try {
            val ready = withTimeoutOrNull(handshakeTimeoutMs) {
                while (true) {
                    when (val event = wire.receive()) {
                        is WireEvent.Opened -> {
                            helloJob = scope.launch {
                                while (isActive) {
                                    ws.send(hello)
                                    delay(1_000)
                                }
                            }
                        }
                        is WireEvent.Text -> {
                            retireFrom(event.text)?.let { throw it }
                            val obj = parseJson(event.text)
                            if (obj?.text("t") == "ready" && obj.number("v") == 1L) return@withTimeoutOrNull true
                        }
                        is WireEvent.Binary -> throw RelayError.ProtocolViolation("encrypted frame before handshake finished")
                        is WireEvent.Closed -> throw RelayError.Closed(event.code, event.reason)
                        is WireEvent.Failed -> throw event.error
                    }
                }
            }
            if (ready != true) throw RelayError.HandshakeTimeout()
        } catch (e: Throwable) {
            helloJob?.cancel()
            fail(e)
            throw e
        } finally {
            helloJob?.cancel()
        }

        val peerPub = RelayCrypto.publicKey(config.hostKeyX, config.hostKeyY)
        val (clientToHost, hostToClient) = RelayCrypto.sessionKeys(ephemeral.private, peerPub, nonce)
        sealer = FrameSealer(clientToHost)
        opener = FrameOpener(hostToClient)
        lastReceivedAt.set(System.currentTimeMillis())
        readerJob = scope.launch { readLoop() }
        keepaliveJob = scope.launch { keepaliveLoop() }
    }

    fun close() {
        fail(RelayError.Closed(1000, "closed"))
    }

    internal suspend fun request(
        method: String,
        path: String,
        query: String,
        headers: Map<String, String>,
        body: ByteArray?,
    ): RelayHttpResponse {
        failure?.let { throw it }
        val stream = allocateStream()
        val deferred = CompletableDeferred<RelayHttpResponse>()
        requests[stream] = PendingRequest(deferred)
        val head = JsonObject().apply {
            addProperty("method", method)
            addProperty("path", path)
            addProperty("query", query)
            add("headers", JsonObject().apply {
                for ((k, v) in headers) addProperty(k.lowercase(), v)
            })
            addProperty("hasBody", body != null)
        }
        send(TunnelFrame(TunnelFrameType.HTTP_REQUEST, stream, head.toString().toByteArray(Charsets.UTF_8)))
        if (body != null) {
            for (chunk in TunnelFrame.chunks(body)) {
                send(TunnelFrame(TunnelFrameType.HTTP_BODY, stream, chunk))
            }
        }
        send(TunnelFrame(TunnelFrameType.STREAM_END, stream))
        return try {
            withTimeout(requestTimeoutMs) { deferred.await() }
        } catch (e: TimeoutCancellationException) {
            requests.remove(stream)
            abortStream(stream, "timeout")
            throw RelayError.RequestTimeout()
        } catch (e: CancellationException) {
            requests.remove(stream)
            abortStream(stream, "cancelled")
            throw e
        }
    }

    internal fun sse(path: String, query: String, headers: Map<String, String>): Flow<String> = callbackFlow {
        failure?.let { throw it }
        val stream = allocateStream()
        val statusDeferred = CompletableDeferred<Int>()
        val chunks = Channel<ByteArray>(Channel.UNLIMITED)
        sseStreams[stream] = PendingSse(statusDeferred, chunks)

        val head = JsonObject().apply {
            addProperty("method", "GET")
            addProperty("path", path)
            addProperty("query", query)
            add("headers", JsonObject().apply {
                for ((k, v) in headers) addProperty(k.lowercase(), v)
                addProperty("accept", "text/event-stream")
            })
            addProperty("hasBody", false)
        }
        send(TunnelFrame(TunnelFrameType.HTTP_REQUEST, stream, head.toString().toByteArray(Charsets.UTF_8)))
        send(TunnelFrame(TunnelFrameType.STREAM_END, stream))

        val reader = launch {
            try {
                val status = withTimeout(requestTimeoutMs) { statusDeferred.await() }
                if (status !in 200..299) {
                    close(HttpFailure(status))
                    return@launch
                }
                val buffer = StringBuilder()
                val dataLines = mutableListOf<String>()
                fun flushEvent() {
                    if (dataLines.isNotEmpty()) {
                        val payload = dataLines.joinToString("\n")
                        dataLines.clear()
                        if (trySend(payload).isFailure) throw IOException("SSE consumer closed")
                    }
                }
                while (true) {
                    val chunk = withTimeoutOrNull(sseIdleTimeoutMs) { chunks.receiveCatching() }
                        ?: throw IOException("SSE stream went silent")
                    if (chunk.isClosed) {
                        val cause = chunk.exceptionOrNull()
                        close(cause ?: IOException("SSE stream ended"))
                        return@launch
                    }
                    buffer.append(String(chunk.getOrThrow(), Charsets.UTF_8))
                    while (true) {
                        val nl = buffer.indexOf("\n")
                        if (nl < 0) break
                        var line = buffer.substring(0, nl)
                        buffer.delete(0, nl + 1)
                        if (line.endsWith("\r")) line = line.dropLast(1)
                        when {
                            line.isEmpty() -> flushEvent()
                            line.startsWith(":") -> Unit
                            line.startsWith("data:") -> {
                                val value = line.substring(5)
                                dataLines.add(if (value.startsWith(" ")) value.substring(1) else value)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                close(e)
            }
        }
        awaitClose {
            reader.cancel()
            val removed = sseStreams.remove(stream)
            removed?.chunks?.close()
            if (failure == null) abortStream(stream, "cancelled")
        }
    }

    internal fun webSocket(path: String, query: String): Flow<String> = callbackFlow {
        failure?.let { throw it }
        val stream = allocateStream()
        val messages = Channel<String>(Channel.UNLIMITED)
        sockets[stream] = PendingSocket(messages)
        val open = JsonObject().apply {
            addProperty("path", path)
            addProperty("query", query)
        }
        send(TunnelFrame(TunnelFrameType.WS_OPEN, stream, open.toString().toByteArray(Charsets.UTF_8)))
        val forward = launch {
            try {
                for (message in messages) {
                    if (trySend(message).isFailure) break
                }
                close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                close(e)
            }
        }
        awaitClose {
            forward.cancel()
            if (sockets.remove(stream) != null && failure == null) {
                val payload = JsonObject().apply {
                    addProperty("code", 1000)
                    addProperty("reason", "")
                }.toString().toByteArray(Charsets.UTF_8)
                send(TunnelFrame(TunnelFrameType.WS_CLOSE, stream, payload))
            }
            messages.close()
        }
    }

    private fun allocateStream(): Int = nextStream.getAndAdd(2)

    private fun abortStream(stream: Int, reason: String) {
        val payload = JsonObject().apply { addProperty("reason", reason) }.toString().toByteArray(Charsets.UTF_8)
        send(TunnelFrame(TunnelFrameType.STREAM_ABORT, stream, payload))
    }

    private fun send(frame: TunnelFrame) {
        synchronized(sendLock) {
            if (failure != null) return
            val activeSealer = sealer ?: return
            val activeSocket = socket ?: return
            try {
                val sealed = activeSealer.seal(frame.encode())
                if (!activeSocket.send(sealed.toByteString())) {
                    fail(IOException("Relay socket send queue failed"))
                }
            } catch (e: Throwable) {
                fail(e)
            }
        }
    }

    private suspend fun readLoop() {
        try {
            while (failure == null) {
                when (val event = wire.receive()) {
                    is WireEvent.Opened -> Unit
                    is WireEvent.Text -> {
                        retireFrom(event.text)?.let { throw it }
                        val obj = parseJson(event.text)
                        if (obj?.text("t") == "ready") continue
                        throw RelayError.ProtocolViolation("plaintext after handshake")
                    }
                    is WireEvent.Binary -> {
                        val activeOpener = opener ?: return
                        val plaintext = activeOpener.open(event.bytes)
                        lastReceivedAt.set(System.currentTimeMillis())
                        handle(TunnelFrame.decode(plaintext))
                    }
                    is WireEvent.Closed -> throw RelayError.Closed(event.code, event.reason)
                    is WireEvent.Failed -> throw event.error
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            fail(e)
        }
    }

    private suspend fun keepaliveLoop() {
        while (failure == null && currentCoroutineContext().isActive) {
            delay(keepaliveIntervalMs)
            if (failure != null) return
            val elapsed = System.currentTimeMillis() - lastReceivedAt.get()
            if (elapsed < keepaliveIntervalMs) continue
            val pingedAt = System.currentTimeMillis()
            send(TunnelFrame(TunnelFrameType.PING, 0))
            delay(keepaliveGraceMs)
            if (failure == null && lastReceivedAt.get() < pingedAt) {
                fail(RelayError.KeepaliveTimeout())
                return
            }
        }
    }

    private fun handle(frame: TunnelFrame) {
        when (frame.type) {
            TunnelFrameType.PING -> send(TunnelFrame(TunnelFrameType.PONG, frame.stream))
            TunnelFrameType.PONG -> Unit
            TunnelFrameType.HTTP_RESPONSE -> {
                val head = parseJson(String(frame.payload, Charsets.UTF_8))
                val status = head?.number("status")?.toInt() ?: 502
                val headers = buildMap {
                    head?.obj("headers")?.entrySet()?.forEach { (k, v) ->
                        v.string()?.let { put(k.lowercase(), it) }
                    }
                }
                requests[frame.stream]?.let {
                    it.status = status
                    it.headers = headers
                }
                sseStreams[frame.stream]?.status?.complete(status)
            }
            TunnelFrameType.HTTP_BODY -> {
                requests[frame.stream]?.body?.write(frame.payload)
                sseStreams[frame.stream]?.chunks?.trySend(frame.payload)
            }
            TunnelFrameType.STREAM_END -> {
                requests.remove(frame.stream)?.let { pending ->
                    pending.deferred.complete(RelayHttpResponse(pending.status ?: 502, pending.headers, pending.body.toByteArray()))
                }
                sseStreams.remove(frame.stream)?.let { sse ->
                    sse.status.complete(502)
                    sse.chunks.close()
                }
            }
            TunnelFrameType.STREAM_ABORT -> {
                val reason = parseJson(String(frame.payload, Charsets.UTF_8))?.text("reason") ?: "aborted"
                val error = RelayError.StreamAborted(reason)
                requests.remove(frame.stream)?.deferred?.completeExceptionally(error)
                sseStreams.remove(frame.stream)?.let { sse ->
                    sse.status.completeExceptionally(error)
                    sse.chunks.close(error)
                }
                sockets.remove(frame.stream)?.messages?.close(error)
            }
            TunnelFrameType.WS_OPENED -> Unit
            TunnelFrameType.WS_TEXT -> {
                val pending = sockets[frame.stream] ?: return
                pending.fragments.write(frame.payload)
                if (frame.hasMore) {
                    if (pending.fragments.size() > 16 * 1024 * 1024) {
                        throw RelayError.ProtocolViolation("websocket message too large")
                    }
                    return
                }
                val text = String(pending.fragments.toByteArray(), Charsets.UTF_8)
                pending.fragments.reset()
                pending.messages.trySend(text)
            }
            TunnelFrameType.WS_CLOSE -> {
                sockets.remove(frame.stream)?.messages?.close()
            }
            TunnelFrameType.WS_BINARY, TunnelFrameType.HTTP_REQUEST,
            TunnelFrameType.WS_OPEN, TunnelFrameType.DELIVERY_ACK -> {
                throw RelayError.ProtocolViolation("unexpected ${frame.type} frame")
            }
        }
    }

    private fun fail(error: Throwable) {
        synchronized(sendLock) {
            if (failure != null) return
            failure = error
        }
        readerJob?.cancel()
        keepaliveJob?.cancel()
        for (stream in requests.keys.toList()) {
            requests.remove(stream)?.deferred?.completeExceptionally(error)
        }
        for (stream in sseStreams.keys.toList()) {
            sseStreams.remove(stream)?.let { sse ->
                sse.status.completeExceptionally(error)
                sse.chunks.close(error)
            }
        }
        for (stream in sockets.keys.toList()) {
            sockets.remove(stream)?.messages?.close(error)
        }
        socket?.cancel()
        socket = null
        scope.cancel()
    }

    companion object {
        private val relayHttpsClient by lazy {
            baseHttp.newBuilder().callTimeout(0, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS).build()
        }
        private val relayLocalClient by lazy {
            localHttp.newBuilder().callTimeout(0, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS).build()
        }

        private fun parseJson(text: String): JsonObject? =
            runCatching { JsonParser.parseString(text).takeIf { it.isJsonObject }?.asJsonObject }.getOrNull()

        internal fun retireFrom(text: String): RelayError.Closed? {
            val obj = parseJson(text) ?: return null
            if (obj.text("type") != "relay-retire") return null
            val code = obj.number("code")?.toInt() ?: return null
            return RelayError.Closed(code, obj.text("reason").orEmpty())
        }
    }
}

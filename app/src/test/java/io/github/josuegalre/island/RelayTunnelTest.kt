package io.github.josuegalre.island

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.*
import org.junit.Test
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RelayTunnelTest {
    private fun relayConfig(url: String, hostPub: ECPublicKey, serverId: String = "srv_1"): RelayConfig {
        val jwk = RelayCrypto.jwk(hostPub)
        return RelayConfig(
            relayUrl = url,
            serverId = serverId,
            hostKeyX = requireNotNull(decodeBase64Url(jwk.text("x")!!)),
            hostKeyY = requireNotNull(decodeBase64Url(jwk.text("y")!!)),
        )
    }

    @Test fun relayCryptoMatchesRfcAndRejectsTamperingOrReplay() {
        val client = RelayCrypto.generateKeyPair()
        val host = RelayCrypto.generateKeyPair()
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }

        val (c2hClient, h2cClient) = RelayCrypto.sessionKeys(client.private, host.public, nonce)
        val (c2hHost, h2cHost) = RelayCrypto.sessionKeys(host.private, client.public, nonce)
        assertArrayEquals(c2hClient, c2hHost)
        assertArrayEquals(h2cClient, h2cHost)
        assertFalse(c2hClient.contentEquals(h2cClient))

        val sealer = FrameSealer(c2hClient)
        val opener = FrameOpener(c2hHost)
        val f1 = sealer.seal("hello".toByteArray())
        val f2 = sealer.seal("world".toByteArray())
        assertEquals("hello", String(opener.open(f1)))
        assertEquals("world", String(opener.open(f2)))

        // Replay and backwards counters are rejected.
        assertThrows(RelayError.ProtocolViolation::class.java) { opener.open(f2) }
        assertThrows(RelayError.ProtocolViolation::class.java) { opener.open(f1) }

        // Flipping a ciphertext byte fails GCM authentication.
        val f3 = sealer.seal("secret".toByteArray())
        val tampered = f3.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte() }
        assertThrows(RelayError.ProtocolViolation::class.java) { opener.open(tampered) }

        // Wrong frame version is rejected.
        val wrongVersion = f3.copyOf().also { it[0] = 2 }
        assertThrows(RelayError.ProtocolViolation::class.java) { opener.open(wrongVersion) }

        // Off-curve P-256 point is rejected.
        assertThrows(IllegalArgumentException::class.java) {
            RelayCrypto.publicKey(ByteArray(32) { 1 }, ByteArray(32) { 1 })
        }

        // TunnelFrame fragmentation & chunking.
        val big = ByteArray(TunnelFrame.MAX_PAYLOAD + 123) { (it % 251).toByte() }
        val chunks = TunnelFrame.chunks(big)
        assertEquals(2, chunks.size)
        assertEquals(TunnelFrame.MAX_PAYLOAD, chunks[0].size)
        assertEquals(123, chunks[1].size)
        val encoded = TunnelFrame(TunnelFrameType.WS_TEXT, 7, "part".toByteArray(), hasMore = true).encode()
        val decoded = TunnelFrame.decode(encoded)
        assertEquals(TunnelFrameType.WS_TEXT, decoded.type)
        assertEquals(7, decoded.stream)
        assertTrue(decoded.hasMore)
        assertEquals("part", String(decoded.payload))
    }

    @Test fun relayRoutesEncodeDecodeAndValidateUrls() = runBlocking {
        val host = RelayCrypto.generateKeyPair()
        val hostPub = host.public as ECPublicKey
        // Reject public cleartext ws:// relays; allow wss:// and local ws://.
        assertThrows(IllegalArgumentException::class.java) {
            relayConfig("ws://relay.example.com/ws", hostPub)
        }
        val publicCfg = relayConfig("wss://relay.openchamber.dev/ws", hostPub, "srv_abc")
        val primary = Hub(hubAddress("http://192.168.1.20:4097"), "oc_client_tok")
        val routes = HubRoutes(primary, tailscaleAddress("http://100.64.0.5:4097", primary.url), "srv_abc", publicCfg)
        val encoded = routes.encode()
        assertTrue(encoded.decodeToString().startsWith("v2:"))
        val decoded = HubRoutes.decode(encoded)
        assertEquals(primary.url, decoded.primary.url)
        assertEquals(primary.token, decoded.primary.token)
        assertEquals(routes.tailscale, decoded.tailscale)
        assertEquals("srv_abc", decoded.serverId)
        assertEquals(publicCfg, decoded.relay)

        // Legacy 2-line and 4-line encodings still decode cleanly.
        val legacy2 = HubRoutes.decode("http://192.168.1.20:4097\ntok".toByteArray())
        assertNull(legacy2.relay)
        assertNull(legacy2.tailscale)

        // Relay candidate discovery from /api/client-auth/connection/candidates.
        val jwk = RelayCrypto.jwk(hostPub)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"label":"workstation","serverId":"srv_abc","candidates":[
                {"type":"lan","url":"http://192.168.1.20:4097","priority":10},
                {"type":"relay","relayUrl":"wss://relay.openchamber.dev/ws","serverId":"srv_abc","hostEncPubJwk":$jwk,"priority":30}
            ]}"""))
            val discovered = Hub(server.url("/"), "tok").relayCandidate()
            assertEquals(publicCfg, discovered)
        }
    }

    @Test fun relayTunnelMultiplexesHttpSseAndWebSocketEndToEnd() = runBlocking {
        val hostKeys = RelayCrypto.generateKeyPair()
        val hostPub = hostKeys.public as ECPublicKey
        val receivedPaths = CopyOnWriteArrayList<String>()
        val abortedStreams = CopyOnWriteArrayList<Int>()
        val pongLatch = CountDownLatch(1)
        val wsClosedLatch = CountDownLatch(1)

        MockWebServer().use { relayServer ->
            var hostSealer: FrameSealer? = null
            var hostOpener: FrameOpener? = null
            val httpBuffers = mutableMapOf<Int, Pair<JsonObject, java.io.ByteArrayOutputStream>>()

            fun sendHost(ws: WebSocket, frame: TunnelFrame) {
                val sealed = requireNotNull(hostSealer).seal(frame.encode())
                ws.send(sealed.toByteString())
            }

            relayServer.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val obj = JsonParser.parseString(text).asJsonObject
                    if (obj.text("t") == "hello") {
                        val jwk = obj.obj("clientPubJwk")!!
                        val clientPub = RelayCrypto.publicKey(
                            decodeBase64Url(jwk.text("x")!!)!!,
                            decodeBase64Url(jwk.text("y")!!)!!,
                        )
                        val nonce = decodeBase64Url(obj.text("nonce")!!)!!
                        val (c2h, h2c) = RelayCrypto.sessionKeys(hostKeys.private, clientPub, nonce)
                        hostOpener = FrameOpener(c2h)
                        hostSealer = FrameSealer(h2c)
                        webSocket.send("""{"t":"ready","v":1}""")
                        // Also test host -> client keepalive ping.
                        sendHost(webSocket, TunnelFrame(TunnelFrameType.PING, 0))
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val plain = requireNotNull(hostOpener).open(bytes.toByteArray())
                    val frame = TunnelFrame.decode(plain)
                    when (frame.type) {
                        TunnelFrameType.PONG -> pongLatch.countDown()
                        TunnelFrameType.HTTP_REQUEST -> {
                            val head = JsonParser.parseString(String(frame.payload)).asJsonObject
                            httpBuffers[frame.stream] = head to java.io.ByteArrayOutputStream()
                        }
                        TunnelFrameType.HTTP_BODY -> {
                            httpBuffers[frame.stream]?.second?.write(frame.payload)
                        }
                        TunnelFrameType.STREAM_END -> {
                            val (head, bodyBuf) = httpBuffers.remove(frame.stream) ?: return
                            val path = head.text("path")!!
                            val method = head.text("method")!!
                            receivedPaths.add("$method $path")
                            when (path) {
                                "/api/sessions/status" -> {
                                    sendHost(webSocket, TunnelFrame(TunnelFrameType.HTTP_RESPONSE, frame.stream,
                                        """{"status":200,"headers":{"content-type":"application/json"}}""".toByteArray()))
                                    sendHost(webSocket, TunnelFrame(TunnelFrameType.HTTP_BODY, frame.stream,
                                        """{"complete":true,"sessions":{"ses_1":{"status":"busy","turnStartedAt":1000}},"pending":{}}""".toByteArray()))
                                    sendHost(webSocket, TunnelFrame(TunnelFrameType.STREAM_END, frame.stream))
                                }
                                "/auth/url-token" -> {
                                    sendHost(webSocket, TunnelFrame(TunnelFrameType.HTTP_RESPONSE, frame.stream,
                                        """{"status":200,"headers":{"content-type":"application/json"}}""".toByteArray()))
                                    sendHost(webSocket, TunnelFrame(TunnelFrameType.HTTP_BODY, frame.stream,
                                        """{"token":"relayed_ticket"}""".toByteArray()))
                                    sendHost(webSocket, TunnelFrame(TunnelFrameType.STREAM_END, frame.stream))
                                }
                                "/api/session/ses_1/message" -> {
                                    sendHost(webSocket, TunnelFrame(TunnelFrameType.HTTP_RESPONSE, frame.stream,
                                        """{"status":200,"headers":{"content-type":"application/json"}}""".toByteArray()))
                                    sendHost(webSocket, TunnelFrame(TunnelFrameType.HTTP_BODY, frame.stream,
                                        """{"data":[]}""".toByteArray()))
                                    sendHost(webSocket, TunnelFrame(TunnelFrameType.STREAM_END, frame.stream))
                                }
                                "/api/session/ses_1/interrupt" -> {
                                    assertEquals("{}", String(bodyBuf.toByteArray()))
                                    sendHost(webSocket, TunnelFrame(TunnelFrameType.HTTP_RESPONSE, frame.stream,
                                        """{"status":200,"headers":{"content-type":"application/json"}}""".toByteArray()))
                                    sendHost(webSocket, TunnelFrame(TunnelFrameType.HTTP_BODY, frame.stream,
                                        """{"interrupted":true}""".toByteArray()))
                                    sendHost(webSocket, TunnelFrame(TunnelFrameType.STREAM_END, frame.stream))
                                }
                                "/api/notifications/stream" -> {
                                    sendHost(webSocket, TunnelFrame(TunnelFrameType.HTTP_RESPONSE, frame.stream,
                                        """{"status":200,"headers":{"content-type":"text/event-stream"}}""".toByteArray()))
                                    sendHost(webSocket, TunnelFrame(TunnelFrameType.HTTP_BODY, frame.stream,
                                        ":heartbeat\n\ndata: {\"type\":\"openchamber:notification-stream-ready\"}\n\n".toByteArray()))
                                    // Split an SSE event across two encrypted HTTP_BODY chunks.
                                    sendHost(webSocket, TunnelFrame(TunnelFrameType.HTTP_BODY, frame.stream,
                                        "data: {\"type\":\"openchamber:notification\",\"properties\":{\"kind\":\"ready\",".toByteArray()))
                                    sendHost(webSocket, TunnelFrame(TunnelFrameType.HTTP_BODY, frame.stream,
                                        "\"sessionId\":\"ses_1\",\"body\":\"Listo por relay\"}}\n\n".toByteArray()))
                                }
                            }
                        }
                        TunnelFrameType.STREAM_ABORT -> abortedStreams.add(frame.stream)
                        TunnelFrameType.WS_OPEN -> {
                            val open = JsonParser.parseString(String(frame.payload)).asJsonObject
                            receivedPaths.add("WS ${open.text("path")}?${open.text("query")}")
                            sendHost(webSocket, TunnelFrame(TunnelFrameType.WS_OPENED, frame.stream))
                            // Fragment a WS text frame across two encrypted chunks.
                            val msg = """{"type":"event","payload":{"type":"session.tool.input.started","data":{"sessionID":"ses_1","id":"c1","name":"bash"}}}"""
                            val half = msg.length / 2
                            sendHost(webSocket, TunnelFrame(TunnelFrameType.WS_TEXT, frame.stream,
                                msg.substring(0, half).toByteArray(), hasMore = true))
                            sendHost(webSocket, TunnelFrame(TunnelFrameType.WS_TEXT, frame.stream,
                                msg.substring(half).toByteArray(), hasMore = false))
                        }
                        TunnelFrameType.WS_CLOSE -> wsClosedLatch.countDown()
                        else -> Unit
                    }
                }
            }))

            val wsUrl = relayServer.url("/ws").toString().replaceFirst("http://", "ws://")
            val cfg = relayConfig(wsUrl, hostPub, "srv_relay")
            val tunnel = RelayTunnel(cfg)
            tunnel.connect("0.6.0")
            try {
                val dialPath = requireNotNull(relayServer.takeRequest(1, TimeUnit.SECONDS)?.path)
                assertTrue(dialPath, dialPath.contains("serverId=srv_relay"))
                assertTrue(dialPath, dialPath.contains("platform=android"))
                assertTrue(pongLatch.await(3, TimeUnit.SECONDS))

                val hub = Hub(hubAddress("http://127.0.0.1:4097"), "oc_client_tok", relay = tunnel)
                assertTrue(hub.isRelayed)

                // 1. Encrypted HTTP GET (/api/sessions/status).
                val st = hub.status()
                assertEquals(setOf("ses_1"), st.running.keys)

                // 2. Encrypted streaming SSE (/api/notifications/stream) + clean STREAM_ABORT on cancel.
                val events = withTimeout(5_000) { hub.events().take(2).toList() }
                assertEquals(Update(), events[0])
                assertEquals(ResultNotice("ses_1", "Listo por relay", false), events[1].notice)
                // Give STREAM_ABORT a moment to reach host.
                withTimeout(2_000) {
                    while (abortedStreams.isEmpty()) kotlinx.coroutines.delay(20)
                }
                assertTrue(abortedStreams.isNotEmpty())

                // 3. Encrypted inner WebSocket (/api/global/event/ws) with fragmented WS_TEXT.
                val session = Session("ses_1", "Build", "/app", "workstation")
                val live = withTimeout(5_000) {
                    hub.tools(listOf(session)).first { it["ses_1"]?.name == "bash" }
                }
                assertEquals(Tool("c1", "bash"), live["ses_1"])
                assertTrue(wsClosedLatch.await(3, TimeUnit.SECONDS))
                assertTrue(receivedPaths.any { it == "WS /api/global/event/ws?oc_url_token=relayed_ticket" })
            } finally {
                tunnel.close()
            }
        }

        // Duplicate client retire code 4002 detection.
        val retire = RelayTunnel.retireFrom("""{"type":"relay-retire","code":4002,"reason":"replaced"}""")
        assertNotNull(retire)
        assertTrue(retire!!.isDuplicateClient)
    }
}

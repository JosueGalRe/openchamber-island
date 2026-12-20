package io.github.josuegalre.island

import com.google.gson.JsonParser
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

class HubTest {
    private val permission = """{"id":"p1","sessionID":"ses_1","action":"bash","resources":["git status"]}"""
    private val form = """{"id":"f1","sessionID":"ses_1","fields":[{"type":"string","key":"env",
        "description":"¿Dónde?","options":[{"label":"Local","value":"dev"},{"value":"stage"}]}]}"""
    private val status = """{"complete":true,"sessions":{"ses_1":{"status":"retry"},"ses_2":{"status":"busy"},
        "ses_3":{"status":"idle"}},"pending":{"ses_1":{"permissions":[$permission],"forms":[$form],
        "pages":[{"sessionID":"ses_1","id":"page1"}]}}}"""
    private val detail = """{"data":{"id":"ses_1","title":"Build","location":{"directory":"/nodes/aabbccddeeff/app ui"}}}"""
    private val nodes = """{"nodes":[{"id":"aabbccddeeff","name":"QA"}]}"""
    private val session = Session("ses_1", "Build", "/nodes/aabbccddeeff/app ui", "QA")
    private fun parse(body: String) = parseStatus(JsonParser.parseString(body).asJsonObject)

    @Test fun snapshotKeepsAllDecisionsWithoutDoubleCountingSessions() {
        val state = parse(status)
        assertEquals(setOf("ses_1", "ses_2"), state.ids)
        val (ask, question, page) = state.pending
        assertEquals("""{"decision":"once"}""", ask.answer("once").toString())
        assertEquals("""{"decision":"reject"}""", ask.answer("reject").toString())
        assertThrows(IllegalArgumentException::class.java) { ask.answer("always") }
        assertEquals("Local", question.choices.first().label)
        assertEquals("""{"answer":{"env":"dev"}}""", question.answer("dev").toString())
        assertTrue(page.choices.isEmpty())
        assertThrows(Incomplete::class.java) { parse(status.replace("true", "false")) }
        assertThrows(Incomplete::class.java) { parse("{}") }
    }

    @Test fun lineNamesTheLeadProjectAndHidesItWhenDisconnected() {
        val local = Session("ses_2", "Login", "C:\\src\\web\\", "aurora")
        val board = Board(listOf(local, session), result = ResultNotice(session.id, "OK", false))
        assertEquals("app ui", board.lineEnd)
        assertEquals("web", board.copy(pending = listOf(parse(status).pending.first().copy(session = local.id))).lineEnd)
        assertEquals("aurora", Board(listOf(local.copy(directory = "/"))).lineEnd)
        assertEquals("OpenChamber", board.copy(problem = "Offline").lineEnd)
    }

    @Test fun optionDetailsAndCustomAnswersDoNotChangeTheReply() {
        val original = parse(status).pending[1]
        val question = parse(status.replace("\"options\":", "\"custom\":true,\"options\":")
            .replace("\"label\":\"Local\"", "\"label\":\"Local\",\"description\":\"En tu máquina\"")).pending[1]
        assertFalse(original.allowCustom)
        assertTrue(question.allowCustom)
        assertEquals("En tu máquina", question.choices.first().description)
        assertNull(question.choices.last().description)
        assertEquals(original.answer("dev"), question.answer("dev"))
        assertThrows(IllegalArgumentException::class.java) { question.answer("other") }
    }

    @Test fun ambiguousOrHeldRequestsHaveNoQuickAnswer() {
        for (unsafe in listOf(
            permission.replace("git status", "git status\\ncat file"),
            permission.replace("git status", "git\\u202e status"),
            permission.replace("git status", "x".repeat(141)),
            permission.replace("git status", "git status\",\"cat file"),
            permission.replace("bash", "edit"),
            permission.dropLast(1) + ""","message":"Requires review"}""",
            permission.dropLast(1) + ""","metadata":{"command":"git status && more"}}""",
        )) assertTrue(parse(status.replace(permission, unsafe)).pending.first().choices.isEmpty())
        assertTrue(parse(status.replace("\"type\":\"string\"", "\"type\":\"array\"")).pending[1].choices.isEmpty())
        assertTrue(parse(status.replace("p1", "../bad")).pending.none { it.kind == "permission" })
    }

    @Test fun streamOnlyConsumesActivityAndNotices() {
        fun event(type: String, properties: String) = parseEvent("""{"type":"$type","properties":$properties}""")
        assertNull(event("message.part.delta", "{}"))
        assertNull(event("openchamber:session-activity", """{"phase":"idle"}"""))
        assertNotNull(event("openchamber:session-activity", """{"phase":"busy"}"""))
        assertNotNull(event("openchamber:session-status", "{}"))
        assertEquals(Update(), event("openchamber:notification", """{"kind":"permission","sessionId":"ses_1"}"""))
        assertEquals(ResultNotice("ses_1", "Falló", true),
            event("openchamber:notification", """{"kind":"error","sessionId":"ses_1","body":"Falló"}""")?.notice)
    }

    @Test fun allowsExplicitHttpForLocalHubs() {
        for (host in listOf("10.0.2.2", "192.168.1.21", "172.16.0.1", "172.31.255.254", "127.0.0.1",
            "100.64.0.1", "100.127.255.254", "[::1]", "[fd00::2]", "hub", "hub.local", "hub.lan")) {
            val url = "http://$host:4097/oc"
            assertEquals(url, hubAddress(url).toString())
        }
        assertEquals("https://example.com/path", hubAddress(" https://example.com/path ").toString())
    }

    @Test fun rejectsPublicHttpAndUnsafeHubUrls() {
        for (url in listOf("http://example.com", "http://8.8.8.8", "http://[2001:db8::1]", "http://172.15.1.1",
            "http://172.32.1.1", "http://100.63.1.2", "http://100.128.0.1", "http://192.168.1.1.example.com",
            "http://10.0.0.256", "http://10.0.0.1@public.example", "http://u:p@hub.local", "https://a:b@host",
            "https://host/?token=test", "https://host/#id", "192.168.1.1:4097"))
            assertThrows(url, IllegalArgumentException::class.java) { hubAddress(url) }
    }

    @Test fun cleartextDnsOnlyReturnsLocalRoutes() {
        assertTrue(LocalDns.lookup("127.0.0.1").single().isLoopbackAddress)
        assertTrue(LocalDns.lookup("192.168.1.2").single().isSiteLocalAddress)
        assertThrows(UnknownHostException::class.java) { LocalDns.lookup("8.8.8.8") }
        assertThrows(UnknownHostException::class.java) { LocalDns.lookup("2001:db8::1") }
    }

    private fun MockWebServer.serve(vararg bodies: String) {
        bodies.forEach { enqueue(MockResponse().setBody(it)) }
    }
    private fun MockWebServer.next() = requireNotNull(takeRequest(1, TimeUnit.SECONDS))

    @Test fun expandedResultRestoresOnlyTheMatchingPreviewsLineBreaks() = runBlocking {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            val notice = parseEvent("""{"type":"openchamber:notification","properties":{
                "kind":"ready","sessionId":"ses_1","messageId":"msg_1","body":"Listo. Cambios: Uno Dos..."}}""")!!.notice!!
            val detail = """{"data":{"id":"msg_1","type":"assistant","content":[
                {"type":"reasoning","text":"hidden"},{"type":"text","text":"**Listo.**\n\n[Cambios](https://example.com):"},
                {"type":"text","text":"- Uno\n- Dos más"}]}}"""
            server.serve(detail, detail.replace("msg_1", "msg_2"), detail.replace("Listo", "Otro"))
            assertEquals("Listo.\n\nCambios:\nUno\nDos...", hub.resultText(session, notice))
            val request = server.next()
            assertEquals("/api/session/ses_1/message/msg_1", request.path)
            assertEquals("%2Fnodes%2Faabbccddeeff%2Fapp%20ui", request.getHeader("x-opencode-directory"))
            repeat(2) { assertEquals(notice.message, hub.resultText(session, notice)) }
            server.enqueue(MockResponse().setResponseCode(404))
            assertEquals(notice.message, hub.resultText(session, notice))
            assertEquals(notice.message, hub.resultText(session, notice.copy(messageId = null)))
            assertEquals("Ya\nestá", hub.resultText(session, notice.copy(message = "Ya\nestá")))
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun localNameFallsBackToAddressWhenUnavailable() = runBlocking {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            server.serve("""{"complete":true,"sessions":{"ses_1":{"status":"busy"}},"pending":{}}""",
                """{"data":{"id":"ses_1","directory":"/app"}}""")
            server.enqueue(MockResponse().setResponseCode(403))
            assertEquals(hub.url.host, hub.board(null).sessions.single().machine)
        }
    }

    @Test fun signsInAndRoutesRepliesToTheRightMachine() = runBlocking {
        MockWebServer().use { server ->
            server.serve("""{"clientToken":"oc_client_qa"}""", detail, nodes, status, "true", detail, status, "true")
            val hub = Hub(server.url("/hub"), "").login("test")
            val login = server.next()
            assertEquals("/hub/auth/session", login.path)
            assertNull(login.getHeader("Authorization"))
            assertTrue(JsonParser.parseString(login.body.readUtf8()).asJsonObject["issueClientToken"].asBoolean)
            val (ask, question) = parse(status).pending
            hub.reply(session, ask, "once") { true }
            hub.reply(session, question, "dev") { true }
            val calls = List(7) { server.next() }
            assertTrue(calls.all { it.getHeader("Authorization") == "Bearer oc_client_qa" })
            assertEquals("/hub/api/session/ses_1/permission/p1/reply", calls[3].path)
            assertEquals("%2Fnodes%2Faabbccddeeff%2Fapp%20ui", calls[3].getHeader("x-opencode-directory"))
            assertEquals("""{"decision":"once"}""", calls[3].body.readUtf8())
            assertEquals("/hub/api/session/ses_1/form/f1/reply", calls.last().path)
            assertEquals("""{"answer":{"env":"dev"}}""", calls.last().body.readUtf8())
        }
    }

    @Test fun neverPostAfterExternalAnswerChangeLockOrMove() = runBlocking {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            server.serve(detail, nodes, status.replace(permission, ""), detail, status.replace("git status", "ls"),
                detail, status, detail.replace("app ui", "elsewhere"))
            val ask = parse(status).pending.first()
            repeat(4) { attempt ->
                try {
                    hub.reply(session, ask, "once") { attempt != 2 }
                    fail("Expected changed request")
                } catch (_: Changed) {}
            }
            assertEquals(8, server.requestCount)
            repeat(8) { assertEquals("GET", server.next().method) }
        }
    }

    @Test fun reconnectReadsANewSnapshotAndKeepsOneSessionPerMachine() = runBlocking {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            repeat(2) { attempt ->
                server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody(":heartbeat\n\ndata: {\"type\":\"openchamber:notification-stream-ready\"}\n\n"))
                assertEquals(Update(), withTimeout(3_000) { hub.events().first() })
                assertEquals("/api/notifications/stream", server.next().path)
                if (attempt == 0) {
                    server.serve(status, detail, nodes, """{"data":{"id":"ses_2","directory":"/app"}}""",
                        """{"label":"aurora.local"}""")
                    val board = hub.board(null)
                    assertEquals(2, board.active.size)
                    assertEquals(session, board.sessions.first())
                    assertEquals("aurora", board.sessions.last().machine)
                    repeat(4) { server.next() }
                    assertEquals("/api/client-auth/connection/candidates", server.next().path)
                } else {
                    server.serve("""{"complete":true,"sessions":{},"pending":{}}""")
                    assertEquals(Board(), hub.board(null))
                    assertEquals("/api/sessions/status", server.next().path)
                }
            }
        }
    }

    @Test fun refusesRedirects() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/other"))
            try {
                Hub(server.url("/"), "test").status()
                fail("Expected redirect refusal")
            } catch (e: HttpFailure) {
                assertEquals(302, e.code)
            }
            assertEquals(1, server.requestCount)
        }
    }
}

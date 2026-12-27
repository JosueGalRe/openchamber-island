package io.github.josuegalre.island

import com.google.gson.JsonParser
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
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
    private val busy = """{"complete":true,"serverTime":81000,"sessions":{
        "ses_1":{"status":"busy","turnStartedAt":5000}},"pending":{}}"""
    private fun parse(body: String) = parseStatus(JsonParser.parseString(body).asJsonObject)

    @Test fun snapshotKeepsAllDecisionsWithoutDoubleCountingSessions() {
        val state = parse(status)
        assertEquals(setOf("ses_1", "ses_2"), state.ids)
        val (ask, question, page) = state.pending
        assertEquals("""{"decision":"once"}""", ask.answer(ask.pick("once")).toString())
        assertEquals("""{"decision":"reject"}""", ask.answer(ask.pick("reject")).toString())
        assertThrows(IllegalArgumentException::class.java) { ask.answer(Answers(decision = "always")) }
        assertEquals("Local", question.choices.first().label)
        assertEquals("""{"answer":{"env":"dev"}}""", question.answer(question.pick("dev")).toString())
        assertTrue(page.choices.isEmpty())
        assertThrows(Incomplete::class.java) { parse(status.replace("true", "false")) }
        assertThrows(Incomplete::class.java) { parse("{}") }
    }

    @Test fun lineNamesTheLeadProjectAndHidesItWhenDisconnected() {
        val local = Session("ses_2", "Login", "C:\\src\\web\\", "workstation")
        val board = Board(listOf(local, session), result = ResultNotice(session.id, "OK", false))
        assertEquals("app ui", board.lineEnd)
        assertEquals("web", board.copy(pending = listOf(parse(status).pending.first().copy(session = local.id))).lineEnd)
        assertEquals("workstation", Board(listOf(local.copy(directory = "/"))).lineEnd)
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
        assertEquals(original.answer(original.pick("dev")), question.answer(question.pick("dev")))
        assertThrows(IllegalArgumentException::class.java) { question.pick("other") }
        val custom = Answers(mapOf("env" to ResponseField(text = "  Otro entorno  ")))
        assertThrows(IllegalArgumentException::class.java) { original.answer(custom) }
        assertEquals("""{"answer":{"env":"Otro entorno"}}""", question.answer(custom).toString())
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
        assertEquals(Update(questionsChanged = true), event("openchamber:session-status", """{"status":"idle"}"""))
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

    @Test fun loadsSingleAddressSettingsAndRoundTripsTheOptionalRoute() = runBlocking {
        val legacy = "http://192.168.1.20:4097/\noc_client_qa".toByteArray()
        val original = HubRoutes.decode(legacy)
        assertArrayEquals(legacy, original.encode())
        assertSame(original.primary, original.select())
        val tail = tailscaleAddress("http://100.92.0.1:4097", original.primary.url)
        val updated = HubRoutes.decode(HubRoutes(original.primary, tail, "qa").encode())
        assertEquals(tail, updated.tailscale)
        assertEquals("qa", updated.serverId)
        assertEquals(original.primary.token, updated.primary.token)
        assertArrayEquals(legacy, HubRoutes(updated.primary).encode())
    }

    @Test fun restrictsAlternateAddressesToTailscaleAndPreservesHttps() {
        val lan = hubAddress("http://hub.local")
        for (host in listOf("100.64.0.1", "100.127.255.254", "[fd7a:115c:a1e0::1]", "hub.tail.ts.net")) {
            val input = "http://$host:4097/oc"
            assertEquals(hubAddress(input), tailscaleAddress(input, lan))
        }
        for (input in listOf("http://100.63.1.1", "https://100.128.0.1", "http://192.168.1.2",
            "http://[fd00::1]", "https://evil.test", "http://name.ts.net.example", "https://100.70.0.1@host.ts.net",
            "http://100.90.0.1?secret=1", "http://100.90.0.1#part")) {
            assertThrows(input, IllegalArgumentException::class.java) { tailscaleAddress(input, lan) }
        }
        val https = hubAddress("https://hub.local")
        assertThrows(IllegalArgumentException::class.java) { tailscaleAddress("http://100.64.0.1", https) }
        assertEquals("hub.tail.ts.net", tailscaleAddress("https://hub.tail.ts.net", https).host)
    }

    @Test fun suggestsOnlyADirectTailscaleCandidate() = runBlocking {
        MockWebServer().use { server ->
            server.serve("""{"candidates":[null,{"type":"lan","url":"http://10.1.1.1"},
                {"type":"relay","url":"https://relay.ts.net"},{"type":"lan","url":"http://100.80.0.1:4097"}]}""")
            assertEquals(hubAddress("http://100.80.0.1:4097"), Hub(server.url("/hub"), "test").tailscaleCandidate())
            assertEquals("/hub/api/client-auth/connection/candidates", server.next().path)
        }
    }

    @Test fun changingRoutesWhileCheckingAPermissionCancelsTheReply() = runBlocking {
        MockWebServer().use { server ->
            val routes = HubRoutes(Hub(server.url("/lan"), "test"), server.url("/tail"), "qa")
            val health = """{"serverId":"qa"}"""
            server.serve(health, "{}", health)
            val previous = routes.select()
            val current = routes.select()
            assertEquals("/tail", current.url.encodedPath)
            try {
                val ask = parse(status).pending.first()
                previous.reply(session, ask, ask.pick("once")) { previous === current }
                fail("Expected a stale connection")
            } catch (_: Changed) {}
            assertEquals(3, server.requestCount)
            repeat(3) { assertEquals("GET", server.next().method) }
        }
    }

    @Test fun switchesOnlyAfterAnAnonymousIdentityCheckAndPrefersLanOnReturn() = runBlocking {
        MockWebServer().use { lan -> MockWebServer().use { tail ->
            val routes = HubRoutes(Hub(lan.url("/hub"), "test"), tail.url("/ts"), "qa")
            val match = """{"serverId":"qa"}"""
            lan.enqueue(MockResponse().setResponseCode(503))
            tail.serve(match, busy)
            val remote = routes.select()
            remote.status()
            assertNull(lan.next().getHeader("Authorization"))
            val probe = tail.next()
            assertEquals("/ts/health", probe.path)
            assertNull(probe.getHeader("Authorization"))
            assertEquals("Bearer test", tail.next().getHeader("Authorization"))

            lan.serve(match)
            lan.enqueue(MockResponse().setResponseCode(401))
            val local = routes.select()
            assertEquals(routes.primary.url, local.url)
            try {
                local.status()
                fail("Expected authentication failure")
            } catch (e: HttpFailure) {
                assertEquals(401, e.code)
            }
            assertEquals(2, tail.requestCount)
            assertEquals("/hub/health", lan.next().path)
            assertEquals("/hub/api/sessions/status", lan.next().path)
        } }
    }

    @Test fun unrelatedOrUnidentifiedMachinesReceiveNoCredentialsOrPosts() = runBlocking {
        MockWebServer().use { lan -> MockWebServer().use { tail ->
            val routes = HubRoutes(Hub(lan.url("/"), "test"), tail.url("/"), "qa")
            lan.serve("""{"serverId":"other"}""")
            tail.serve("""{"status":"ok"}""")
            try {
                routes.select()
                fail("Expected both routes to be rejected")
            } catch (_: IOException) {}
            for (server in listOf(lan, tail)) {
                assertEquals(1, server.requestCount)
                val probe = server.next()
                assertEquals("GET", probe.method)
                assertEquals("/health", probe.path)
                assertNull(probe.getHeader("Authorization"))
            }
        } }
    }

    private fun MockWebServer.serve(vararg bodies: String) {
        bodies.forEach { enqueue(MockResponse().setBody(it)) }
    }
    private fun MockWebServer.next() = requireNotNull(takeRequest(1, TimeUnit.SECONDS))

    private val target = Finished(session, ResultNotice(session.id, "Listo", false, "msg_1"))
    private val tail = """{"data":[{"type":"idle"},{"type":"assistant","id":"msg_1"}]}"""

    private fun json(value: String) = JsonParser.parseString(value).asJsonObject
    private val idle = busy.replace("\"busy\"", "\"idle\"")
    private val fields = """{"id":"f1","sessionID":"ses_1","fields":[
        {"key":"tests","type":"multiselect","custom":true,"required":true,"minItems":2,"maxItems":2,
         "options":[{"label":"A","value":"a"},{"label":"B","value":"b"}],"default":["a"]},
        {"key":"count","type":"integer","minimum":1,"maximum":5,"required":true,"default":3},
        {"key":"scale","type":"number","minimum":0,"maximum":1},
        {"key":"report","type":"boolean","default":false},{"key":"note","type":"string"}]}"""

    @Test fun sendsTypedAnswersWithDefaultsAndOnlyValidValues() {
        val ask = parse(status.replace(form, fields)).pending[1]
        assertTrue(ask.choices.isEmpty())
        val defaults = ask.fields.associate { it.key to it.initial }
        val values = defaults + mapOf("tests" to defaults.getValue("tests").copy(text = " UI "),
            "scale" to ResponseField(text = "0.75"))
        assertEquals(json("""{"answer":{"tests":["a","UI"],"count":3,"scale":0.75,"report":false}}"""),
            ask.answer(Answers(values)))
        for ((key, bad) in listOf(
            "tests" to ResponseField(), "tests" to ResponseField(listOf("a"), "a"),
            "tests" to ResponseField(listOf("a", "b"), "UI"), "tests" to ResponseField(listOf("a", "c")),
            "count" to ResponseField(text = "0"), "count" to ResponseField(text = "3.5"),
            "scale" to ResponseField(text = "NaN"), "scale" to ResponseField(text = "1e-500"),
            "report" to ResponseField(text = "false"), "unknown" to ResponseField(text = "hello")
        )) assertThrows(IllegalArgumentException::class.java) { ask.answer(Answers(values + (key to bad))) }
    }

    @Test fun neverPartiallyAnswerHiddenConditionalSecretOrAmbiguousFields() {
        for (change in listOf(""""hidden":true""", """"secret":true""", """"when":[{}]""",
            """"format":"password"""", """"minLength":2""")) {
            assertNull(formFields(json(fields.replace("\"key\":\"note\"", "\"key\":\"note\",$change"))))
        }
        assertNull(formFields(json(fields.replace("note", "count"))))
        assertNull(formFields(json(fields.replace("\"value\":\"b\"", "\"value\":\"a\""))))
        assertNull(formFields(json(fields.replace("boolean", "password"))))
    }

    @Test fun rechecksWholeFormBeforeSendingEvenWhenTheIdIsUnchanged() = runBlocking {
        val snapshot = status.replace(form, fields)
        val ask = parse(snapshot).pending[1]
        val answer = Answers(ask.fields.associate { it.key to it.initial } +
            ("tests" to ResponseField(listOf("a", "b"))))
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            server.serve(detail, nodes, snapshot.replace("\"maximum\":5", "\"maximum\":4"),
                detail, snapshot.replace("\"complete\":true", "\"complete\":false"))
            assertTrue(runCatching { hub.reply(session, ask, answer) { true } }.exceptionOrNull() is Changed)
            assertTrue(runCatching { hub.reply(session, ask, answer) { true } }.exceptionOrNull() is Incomplete)
            assertEquals(5, server.requestCount)
            repeat(5) { assertEquals("GET", server.next().method) }
        }
    }

    private val page = parse(status).pending.last()
    private fun render(ui: String, later: Boolean = false) = json("""{"type":"assistant","content":[
        {"type":"tool","id":"page1","name":"openchamber_render","state":{"input":{"parameters":{
        "${if (later) "answerLater" else "awaitAnswer"}":true,"ui":${com.google.gson.JsonPrimitive(ui)}}}}}]}""")

    @Test fun openUIKeepsNotesAndButtonValuesAndRejectsAmbiguousControls() {
        val code = """root = Stack([a,b,c])
            a = Choice("target", [{label:"Local",description:"En casa"},"CI"], "¿Dónde?",false,"CI")
            b = Input("extra","Comentario","",true,"texto")
            c = Button("Listo","primary","ok")"""
        val message = render(code)
        val ask = requireNotNull(page.rendered(listOf(message)))
        assertEquals("En casa", ask.fields.first().options.first().description)
        val inputs = ask.fields.associate { it.key to it.initial }.toMutableMap()
        inputs["target"] = inputs.getValue("target").copy(note = " Después ")
        inputs[""] = ResponseField(listOf("Listo"))
        assertEquals(json("""{"values":{"target":"CI","extra":"texto"},"notes":{"target":"Después"},
            "button":"Listo","value":"ok","note":"OK"}"""), ask.answer(Answers(inputs, "OK"))["data"])
        assertThrows(IllegalArgumentException::class.java) { ask.answer(Answers(note = "x".repeat(16000))) }
        assertNull(page.rendered(listOf(message, message)))
        assertNull(page.rendered(listOf(render(code, later = true))))
        assertNull(page.rendered(listOf(json(message.toString().replace("openchamber_render", "openchamber_secret")))))
        for (bad in listOf("a = Stack([a])", """a = Input("extra")""", """a = Slider("n","N",0,2)""",
            """a = Choice("x",["a","a"])""", "a = Stack([missing])")) {
            val fallback = requireNotNull(page.rendered(listOf(render("root = Stack([a,b])\n$bad\nb = Input(\"extra\")"))))
            assertEquals("note", fallback.fields.single().type)
            assertThrows(IllegalArgumentException::class.java) { fallback.answer(Answers(inputs, "OK")) }
        }
    }

    @Test fun onlyVerifiedRenderPagesAcceptStandaloneNotesAndNeverSubmitHiddenValues() = runBlocking {
        val html = render("<h1>Destino</h1>").toString().replace("\"ui\":", "\"html\":")
        val ask = requireNotNull(page.rendered(listOf(json(html))))
        assertEquals("note", ask.fields.single().type)
        assertNull(page.rendered(listOf(json(html.replace("openchamber_render", "openchamber_secret")))))
        assertNull(page.rendered(listOf(json(html.replace("\"html\":", "\"share\":{},\"html\":")))))
        assertNull(page.rendered(listOf(json(html.replace("\"html\":", "\"ui\":\"other\",\"html\":")))))
        assertThrows(IllegalArgumentException::class.java) { ask.answer(Answers()) }
        assertThrows(IllegalArgumentException::class.java) { ask.answer(Answers(mapOf("note" to ResponseField(text = "OK")))) }
        val answer = Answers(note = " QA ")
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            val history = """{"data":[$html]}"""
            server.serve(detail, nodes, status, history.replace("Destino", "Otro"))
            assertTrue(runCatching { hub.reply(session, ask, answer) { true } }.exceptionOrNull() is Changed)
            repeat(4) { assertEquals("GET", server.next().method) }
            server.serve(detail, status, history, "{}")
            hub.reply(session, ask, answer) { true }
            repeat(3) { server.next() }
            val post = server.next()
            assertEquals("/api/openchamber/render/answer", post.path)
            assertEquals(json("""{"sessionId":"ses_1","callId":"page1","data":{"values":{},"note":"QA"},"summary":"QA"}"""),
                json(post.body.readUtf8()))
        }
    }

    @Test fun deferredPageNeedsExactNestedCallAndOpenStatus() = runBlocking {
        val row = json("""{"callID":"child","sessionID":"ses_1","status":"open"}""")
        val tool = json("""{"type":"assistant","content":[{"type":"tool","name":"execute","id":"parent",
            "state":{"metadata":{"toolCalls":[{"tool":"openchamber_render","metadata":{"openchamberCallID":"child"},
            "input":{"parameters":{"answerLater":true,"ui":"root = Stack([Input(\"name\")])"}}}]}}}]}""")
        val ask = requireNotNull(Ask("ses_1","child","later","OpenChamber",source = row).rendered(listOf(tool)))
        assertNull(ask.copy(id = "parent").rendered(listOf(tool)))
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            val later = """{"pages":[$row]}"""
            server.serve(detail, nodes, idle, later.replace("open", "answered"))
            val answer = Answers(note = "Revisar")
            assertTrue(runCatching { hub.reply(session, ask, answer) { true } }.exceptionOrNull() is Changed)
            repeat(4) { assertEquals("GET", server.next().method) }
            server.serve(detail, idle, later, """{"data":[],"cursor":{"next":"older"}}""", """{"data":[$tool]}""", "{}")
            hub.reply(session, ask, answer) { true }
            repeat(4) { server.next() }
            assertEquals("/api/session/ses_1/message?cursor=older&limit=50", server.next().path)
            val post = server.next()
            assertEquals("/api/openchamber/render/answer", post.path)
            assertEquals("child", json(post.body.readUtf8()).text("callId"))
        }
    }

    @Test fun workflowRequiresSameSessionRunAttemptQuestionAndDirectory() = runBlocking {
        val run = """{"id":"run","parentSessionId":"ses_1","state":"waiting","directory":"${session.directory}",
            "attempt":1,"questions":[{"key":"ask-1","question":"¿Sigo?","choices":["Sí","No"]}]}"""
        val snapshot = status.replace("page1", "workflow:run:ask-1")
        val request = parse(snapshot).pending.last()
        val ask = requireNotNull(request.workflow(json(run), session.directory))
        assertNull(request.workflow(json(run.replace("ses_1", "ses_2")), session.directory))
        assertNull(request.workflow(json(run), "/another"))
        assertThrows(IllegalArgumentException::class.java) { ask.answer(Answers(note = "a".repeat(5001))) }
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            val response = """{"runs":[$run]}"""
            server.serve(detail, nodes, snapshot, response.replace("\"attempt\":1", "\"attempt\":2"))
            val value = Answers(mapOf("ask-1" to ResponseField(listOf("Sí"))), "Ahora")
            assertTrue(runCatching { hub.reply(session, ask, value) { true } }.exceptionOrNull() is Changed)
            repeat(4) { assertEquals("GET", server.next().method) }
            server.serve(detail, snapshot, response, "{}")
            hub.reply(session, ask, value) { true }
            repeat(2) { server.next() }
            assertEquals("/api/openchamber/workflows?sessionId=ses_1", server.next().path)
            val post = server.next()
            assertEquals("/api/openchamber/workflows/run/answer", post.path)
            assertEquals(json("""{"key":"ask-1","choice":"Sí","note":"Ahora"}"""), json(post.body.readUtf8()))
        }
    }

    @Test fun panelWorkflowWithoutParentAcceptsANoteOnlyOnce() = runBlocking {
        val run = json("""{"id":"run","origin":"panel","name":"Build","parentSessionId":null,"directory":"/app",
            "state":"running","questions":[{"key":"q","question":"¿Dónde?","choices":null},{"key":"old","answer":{"note":"no"}}]}""")
        val ask = run.standaloneQuestions().single()
        assertEquals("workflow:panel:run:q", ask.id)
        val owner = Session(ask.session, "Build", "/app", "QA")
        val event = parseEvent("""{"type":"openchamber:notification","properties":{
            "kind":"question","workflowRunId":"run","directory":"/app"}}""")
        assertEquals("/app", event?.workflowDirectory)
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            server.serve(idle, """{"runs":[$run]}""", "{}")
            val answer = Answers(note = "Local")
            hub.reply(owner, ask, answer) { true }
            assertTrue(runCatching { hub.reply(owner, ask, answer) { true } }.exceptionOrNull() is Changed)
            assertEquals(3, server.requestCount)
            server.next()
            assertEquals("/api/openchamber/workflows?directory=%2Fapp", server.next().path)
            assertEquals(json("""{"key":"q","note":"Local"}"""), json(server.next().body.readUtf8()))
        }
    }

    @Test fun chatCardsKeepUtf16KeysPartialPicksAndRequireTheSameLastMessage() = runBlocking {
        val code = "root = Stack([a,b])\na = Card(\"📱\",[Button(\"Sí\",\"primary\",\"📱\")])\nb = Card(\"Web\",[Button(\"No\")])\n"
        val content = com.google.gson.JsonPrimitive("```openui-lang\n$code```")
        val messages = """{"data":[{"type":"idle"},{"type":"assistant","id":"msg_1","content":[{"type":"text","text":$content}]}]}"""
        val ask = requireNotNull(inlineAsk(session.id, json(messages).objects("data")))
        assertEquals("msg_1:jy2796", ask.id)
        val answer = Answers(mapOf("📱" to ResponseField(listOf("Sí"), "Android")))
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            server.serve(detail, nodes, idle, messages.replace("msg_1", "msg_2"))
            assertTrue(runCatching { hub.reply(session, ask, answer) { true } }.exceptionOrNull() is Changed)
            repeat(4) { assertEquals("GET", server.next().method) }
            server.serve(detail, idle, messages, "{}")
            hub.reply(session, ask, answer) { true }
            repeat(3) { server.next() }
            val post = server.next()
            assertEquals("/api/session/ses_1/synthetic", post.path)
            val body = json(post.body.readUtf8())
            assertTrue(body.flag("resume"))
            assertEquals(json("""{"messageId":"msg_1","block":"jy2796","answer":{"values":{},
                "picks":[{"value":"📱","button":"Sí","note":"Android"}],"skipped":["Web"]}}"""),
                body.obj("metadata")?.obj("openchamberUiBlockAnswer"))
        }
    }

    @Test fun stalePagesDoNotCountDeletedArchivedOrInactiveSessions() = runBlocking {
        val snapshot = """{"complete":true,"sessions":{"ses_old":{"status":"idle"},"ses_archived":{"status":"busy"},
            "ses_gone":{"status":"idle"}},"pending":{}}"""
        val pages = """{"pages":[
            {"sessionID":"ses_gone","callID":"one","status":"open"},
            {"sessionID":"ses_gone","callID":"two","status":"open"},
            {"sessionID":"ses_archived","callID":"three","status":"open"},
            {"sessionID":"ses_old","callID":"four","status":"open"},
            {"sessionID":"ses_inactive","callID":"page1","status":"open"}]}"""
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = when (request.path) {
                    "/api/sessions/status" -> MockResponse().setBody(snapshot)
                    "/api/openchamber/render/later" -> MockResponse().setBody(pages)
                    "/api/session/ses_inactive" -> MockResponse().setBody(detail.replace("ses_1", "ses_inactive"))
                    "/api/session/ses_inactive/message?order=desc&limit=50" ->
                        MockResponse().setBody("""{"data":[${render("root = Stack([Input(\"a\")])", later = true)}]}""")
                    "/api/session/ses_archived", "/api/session/ses_old" -> {
                        val id = request.path!!.substringAfterLast('/')
                        val time = if (id == "ses_archived") """{"archived":100}""" else """{"idle":100}"""
                        MockResponse().setBody("""{"data":{"id":"$id","title":"Old","location":{"directory":"/app"},"time":$time}}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val board = Hub(server.url("/"), "test").board(null, refreshQuestions = true)
            assertEquals("No active sessions", board.summary)
            assertTrue(board.pending.isEmpty())
            assertTrue(board.active.isEmpty())
            assertTrue(board.turns.isEmpty())
            val paths = List(server.requestCount) { server.next().path }
            assertEquals(1, paths.count { it == "/api/session/ses_gone" })
            assertFalse(paths.any { it!!.contains("ses_inactive") || it.contains("ses_archived/message") })
        }
    }

    @Test fun verifiedPagesSurviveIdleButNotArchiveOrRemovalFromTheSnapshot() = runBlocking {
        val tool = render("root = Stack([Input(\"name\")])", later = true)
        val entry = """{"sessionID":"ses_1","callID":"page1","status":"open"}"""
        val row = json(detail).obj("data")!!
        var snapshot = idle
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setBody(when (request.path) {
                    "/api/sessions/status" -> snapshot
                    "/api/session?limit=200" -> """{"data":[$row]}"""
                    "/api/session/ses_1" -> """{"data":$row}"""
                    "/api/openchamber/nodes" -> nodes
                    "/api/openchamber/render/later" -> """{"pages":[$entry,${entry.replace("page1", "page2")}]}"""
                    "/api/session/ses_1/message?order=desc&limit=50" -> """{"data":[$tool,${tool.toString().replace("page1", "page2")}]}"""
                    else -> error("Unexpected request: ${request.path}")
                })
            }
            val hub = Hub(server.url("/"), "test")
            val board = hub.board(null, refreshQuestions = true)
            assertEquals(listOf("page1", "page2"), board.pending.map { it.id })
            assertEquals(listOf(session), board.active)
            val ask = board.pending.first()
            suspend fun rejected() {
                val result = runCatching { hub.reply(session, ask, Answers(note = "QA")) { true } }
                assertTrue(result.exceptionOrNull() is Changed)
            }
            snapshot = idle.replace("true", "false")
            assertTrue(runCatching { hub.board(null, refreshQuestions = true) }.exceptionOrNull() is Incomplete)
            snapshot = idle
            assertEquals(board.pending, hub.board(null).pending)
            snapshot = """{"complete":true,"sessions":{},"pending":{}}"""
            rejected()
            assertTrue(hub.board(null).pending.isEmpty())
            snapshot = idle
            assertEquals(board.pending, hub.board(null, refreshQuestions = true).pending)
            row.add("metadata", json("""{"openchamber":{"work":{"state":"done"}}}"""))
            rejected()
            val done = hub.board(null, pin = session.id, refreshQuestions = true)
            assertTrue(done.pending.isEmpty())
            assertEquals(session.id, done.pinned?.id)
            row.remove("metadata")
            row.add("time", json("""{"archived":120,"idle":110}"""))
            row.addProperty("outcome", "succeeded")
            rejected()
            val archived = hub.board(null, pin = session.id, refreshQuestions = true)
            assertTrue(archived.pending.isEmpty())
            assertTrue(archived.active.isEmpty())
            assertNull(archived.pinned)
            assertTrue(hub.completed(100, 130).isEmpty())
            repeat(server.requestCount) { assertEquals("GET", server.next().method) }
        }
    }

    @Test fun aMissingRenderDoesNotUnlockASecondSubmission() = runBlocking {
        val tool = render("root = Stack([Input(\"name\")])", later = true)
        var readable = true
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setBody(when (request.path) {
                    "/api/sessions/status" -> idle
                    "/api/session?limit=200" -> """{"data":[]}"""
                    "/api/session/ses_1" -> detail
                    "/api/openchamber/nodes" -> nodes
                    "/api/openchamber/render/later" -> """{"pages":[{"sessionID":"ses_1","callID":"page1","status":"open"}]}"""
                    "/api/session/ses_1/message?order=desc&limit=50" -> if (readable) """{"data":[$tool]}""" else """{"data":[]}"""
                    "/api/openchamber/render/answer" -> "{}"
                    else -> error("Unexpected request: ${request.path}")
                })
            }
            val hub = Hub(server.url("/"), "test")
            val ask = hub.board(null, refreshQuestions = true).pending.single()
            val answer = Answers(note = "QA")
            hub.reply(session, ask, answer) { true }
            readable = false
            assertTrue(hub.board(null, refreshQuestions = true).pending.isEmpty())
            readable = true
            assertTrue(runCatching { hub.reply(session, ask, answer) { true } }.exceptionOrNull() is Changed)
            assertEquals(1, List(server.requestCount) { server.next() }.count { it.method == "POST" })
        }
    }

    @Test fun archivedSessionsCannotReceiveBlockingRepliesPromptsOrInterrupts() = runBlocking {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            val archived = detail.replace("\"title\"", """"time":{"archived":150},"title"""")
            val ask = parse(status).pending.first()
            val target = Finished(session, ResultNotice(session.id, "Done", false, "msg_1"))
            server.serve(archived, archived, archived)
            assertTrue(runCatching { hub.reply(session, ask, ask.pick("once")) { true } }.exceptionOrNull() is Changed)
            assertTrue(runCatching { hub.interrupt(session, 5000) { true } }.exceptionOrNull() is TurnChanged)
            assertTrue(runCatching { hub.prompt(target, "Seguí") { true } }.exceptionOrNull() is TurnChanged)
            assertEquals(3, server.requestCount)
            repeat(3) { assertEquals("GET", server.next().method) }
        }
    }

    @Test fun unnamedSessionsUseTheProjectAndManagedChatsHideTemporaryFolderNames() {
        val directory = "/home/qa/.config/openchamber/chats/2026-12-01/session-1234abcd-1111-2222-3333-555555555555"
        val chat = Session("ses_1", "Verificar los cambios", directory, "QA")
        assertEquals("Chats · QA", chat.origin)
        assertEquals("Chats", Board(listOf(chat)).lineEnd)
        assertEquals("Chats", projectName(directory.replace('/', '\\')))
        assertEquals("session-1234abcd", projectName("/src/session-1234abcd"))
        assertEquals("app", json("""{"id":"ses_1","title":"ses_1","directory":"/src/app"}""").sessionTitle())
        assertEquals("OpenChamber", json("""{"id":"ses_1"}""").sessionTitle())
    }

    @Test fun activeSessionKeepsNameProjectAndMachineDuringDetailFailure() = runBlocking {
        val listing = """{"data":[${json(detail)["data"]}]}"""
        val snapshot = busy.replace("\"pending\":{}", """"pending":{"ses_1":{"forms":[$form]}}""")
        var record: String? = null
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = when (request.path) {
                    "/api/sessions/status" -> MockResponse().setBody(snapshot)
                    "/api/session?limit=200" -> MockResponse().setBody(listing)
                    "/api/session/ses_1" -> record?.let { MockResponse().setBody(it) } ?: MockResponse().setResponseCode(503)
                    "/api/session/ses_1/form/f1/reply" -> MockResponse().setBody("true")
                    "/api/openchamber/nodes" -> MockResponse().setBody(nodes)
                    else -> MockResponse().setResponseCode(503)
                }
            }
            val active = Hub(server.url("/"), "test").board(null, refreshQuestions = true).active.single()
            assertEquals(session, active)
            assertEquals("app ui · QA", active.origin)
            val hub = Hub(server.url("/"), "test")
            val unnamed = detail.replace("Build", session.id)
            record = unnamed
            val board = hub.board(null, refreshQuestions = true)
            val target = board.active.single()
            assertEquals(session, target)
            val ask = board.pending.single()
            record = unnamed.replace("app ui", "elsewhere")
            assertTrue(runCatching { hub.reply(target, ask, ask.pick("dev")) { true } }.exceptionOrNull() is Changed)
            record = unnamed
            hub.reply(target, ask, ask.pick("dev")) { true }
            assertEquals(1, List(server.requestCount) { server.next() }.count { it.method == "POST" })
        }
    }

    @Test fun recoversChatCardWithoutNoticeAndDropsItWhenTheNextTurnStarts() = runBlocking {
        val row = json(detail).obj("data")!!.apply {
            add("time", json("""{"idle":110}"""))
            addProperty("outcome", "succeeded")
        }
        val content = com.google.gson.JsonPrimitive("```openui-lang\nroot = Stack([Input(\"env\")])\n```")
        val card = tail.replace("\"msg_1\"", """"msg_1","content":[{"type":"text","text":$content}]""")
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                val snapshots = listOf(idle, busy).iterator()
                override fun dispatch(request: RecordedRequest) = MockResponse().setBody(when (request.path) {
                    "/api/sessions/status" -> snapshots.next()
                    "/api/session?limit=200" -> """{"data":[$row]}"""
                    "/api/openchamber/render/later" -> """{"pages":[]}"""
                    "/api/session/ses_1/message?order=desc&limit=2" -> card
                    "/api/session/ses_1" -> detail
                    "/api/openchamber/nodes" -> nodes
                    else -> error("Unexpected request: ${request.path}")
                })
            }
            val hub = Hub(server.url("/"), "test")
            val board = hub.board(null, refreshQuestions = true)
            assertEquals("inline", board.pending.single().kind)
            assertEquals(session, board.active.single())
            assertEquals(session.id, hub.completed(100, 120).single().id)
            val running = hub.board(null)
            assertTrue(running.pending.isEmpty())
            assertEquals(session, running.active.single())
            assertEquals(8, server.requestCount)
            val calls = List(8) { server.next() }
            assertTrue(calls.all { it.method == "GET" })
            assertEquals("/api/session/ses_1", calls.last().path)
        }
    }

    @Test fun activeLeadOnlyRemovesConfirmedRevisionsWhenSavingAPartialSetFails() = runBlocking {
        val row = json(detail).obj("data")!!
        row.add("metadata", json("""{"openchamber":{"lead":{"digest":{"questions":[
            {"id":"a","question":"A","at":1},{"id":"b","question":"B","at":2}]}}}}"""))
        val listing = """{"data":[$row],"pages":[]}"""
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            val record = """{"data":$row}"""
            server.serve(busy, listing, listing, record, nodes, record, busy,
                """{"sessionId":"ses_1","answered":["other@1","a@1"]}""", "{}")
            val ask = hub.board(null, refreshQuestions = true).pending.single()
            val answer = Answers(ask.fields.associate { it.key to ResponseField(text = "OK") })
            assertTrue(runCatching { hub.reply(session.copy(isLead = true), ask, answer) { true } }.exceptionOrNull() is Changed)
            assertEquals(9, server.requestCount)
            repeat(7) { assertEquals("GET", server.next().method) }
            val calls = List(2) { server.next() }
            assertTrue(calls.all { it.path == "/api/openchamber/control" })
            assertEquals(json("""{"sessionId":"ses_1","remove":["a@1"]}"""), json(calls.last().body.readUtf8()).obj("input"))
        }
    }

    @Test fun lostConnectionAfterMarkingLeadPreventsDeliveryOnTheOldRoute() = runBlocking {
        val row = json(detail).obj("data")!!
        row.add("metadata", json("""{"openchamber":{"lead":{"digest":{"questions":[
            {"id":"a","question":"Destino","at":1}]}}}}"""))
        val ask = requireNotNull(leadAsk(row))
        val answer = Answers(mapOf("a" to ResponseField(text = "QA")))
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            server.serve("""{"data":$row}""", nodes, busy, """{"sessionId":"ses_1","answered":["a@1"]}""")
            val result = runCatching { hub.reply(session.copy(isLead = true), ask, answer) { server.requestCount < 4 } }
            assertTrue(result.exceptionOrNull() is Changed)
            assertEquals(4, server.requestCount)
            repeat(3) { assertEquals("GET", server.next().method) }
            assertEquals("/api/openchamber/control", server.next().path)
        }
    }

    @Test fun leadRevalidatesRevisionsSkipsInheritedDigestsAndRollsBackFailedDelivery() = runBlocking {
        val lead = json(detail).obj("data")!!
        lead.add("metadata", json("""{"openchamber":{"lead":{"answered":["done@2"],"digest":{"questions":[
            {"id":"done","question":"Resuelta","at":2},{"id":"env","question":"Destino","at":7,"options":[{"label":"QA"}]}]}}}}"""))
        val ask = requireNotNull(leadAsk(lead))
        assertEquals("env@7", ask.id)
        assertNull(leadAsk(lead.deepCopy().apply { addProperty("parentID", "ses_parent") }))
        val answer = Answers(mapOf("env" to ResponseField(listOf("QA"), "Hoy")))
        val record = """{"data":$lead}"""
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            server.serve(record.replace("\"at\":7", "\"at\":8"), nodes, idle)
            assertTrue(runCatching { hub.reply(session.copy(isLead = true), ask, answer) { true } }.exceptionOrNull() is Changed)
            repeat(3) { assertEquals("GET", server.next().method) }
            server.serve(record, idle, """{"sessionId":"ses_1","answered":["env@7"]}""")
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            server.serve("{}")
            assertTrue(runCatching { hub.reply(session.copy(isLead = true), ask, answer) { true } }.exceptionOrNull() is HttpFailure)
            repeat(2) { server.next() }
            val add = server.next()
            assertEquals("/api/openchamber/control", add.path)
            val mark = """{"action":"lead.answer","input":{"sessionId":"ses_1","add":["env@7"]}}"""
            assertEquals(json(mark), json(add.body.readUtf8()))
            val send = server.next()
            assertEquals("/api/session/ses_1/synthetic", send.path)
            assertEquals(json("""{"answers":[{"id":"env","at":7,"question":"Destino","answer":"QA","note":"Hoy"}],
                "suggestions":[]}"""), json(send.body.readUtf8()).obj("metadata")?.obj("openchamberLeadAnswer"))
            assertEquals(json(mark.replace("add","remove")), json(server.next().body.readUtf8()))
        }
    }

    @Test fun quickReplyValidatesTheLatestTurnAndPostsTextOnlyOnce() = runBlocking {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            server.serve(detail, nodes, busy.replace("busy", "idle"), tail)
            server.enqueue(MockResponse().setResponseCode(204))
            hub.prompt(target, "  Revisá el login  ") { true }
            assertTrue(runCatching { hub.prompt(target, "Otro") { true } }.exceptionOrNull() is TurnChanged)
            assertEquals(5, server.requestCount)
            repeat(3) { assertEquals("GET", server.next().method) }
            assertEquals("/api/session/ses_1/message?order=desc&limit=2", server.next().path)
            val post = server.next()
            assertEquals("POST", post.method)
            assertEquals("/api/session/ses_1/prompt", post.path)
            assertEquals("%2Fnodes%2Faabbccddeeff%2Fapp%20ui", post.getHeader("x-opencode-directory"))
            assertEquals("""{"text":"Revisá el login"}""", post.body.readUtf8())
        }
    }

    @Test fun staleAmbiguousOrLockedQuickRepliesNeverPost() = runBlocking {
        val idle = busy.replace("busy", "idle")
        for ((info, snapshot, messages) in listOf(
            Triple(detail.replace("app ui", "moved"), idle, tail),
            Triple(detail, busy, tail), Triple(detail, idle.replace("idle", "unknown"), tail),
            Triple(detail, idle.replace("true", "false"), tail),
            Triple(detail, status.replace("retry", "idle"), tail),
            Triple(detail, idle, tail.replace("msg_1", "msg_2")),
            Triple(detail, idle, tail.replace("idle", "user")),
            Triple(detail, idle, tail.replace("assistant", "user")),
            Triple(detail, idle, tail)
        )) MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            server.serve(info, nodes, snapshot, messages, "{}")
            var unlocked = true
            val lock = info == detail && snapshot == idle && messages == tail
            val result = runCatching { hub.prompt(target, "Continuá.") { unlocked.also { if (lock) unlocked = false } } }
            assertTrue(result.isFailure)
            repeat(server.requestCount) { assertEquals("GET", server.next().method) }
        }
    }

    @Test fun ambiguousPromptFailurePreventsReplayingTheSameMessage() = runBlocking {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            server.serve(detail, nodes, busy.replace("busy", "idle"), tail)
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            server.serve("{}")
            assertTrue(runCatching { hub.prompt(target, "Continuá.") { true } }.exceptionOrNull() is HttpFailure)
            assertTrue(runCatching { hub.prompt(target, "Continuá.") { true } }.exceptionOrNull() is TurnChanged)
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun focusKeepsAllRequestsButOnlyShowsMatchingResultsWarningsAndRecap() {
        val other = Session("other", "Otro", "/nodes/b/app ui", "PC")
        val peer = session.copy(id = "peer")
        val ask = parse(status).pending.first().copy(session = other.id)
        val done = Completion(session.id, session.title, "succeeded", 100, session.directory)
        val recap = Recap(listOf(done, done.copy(id = other.id, directory = other.directory)), setOf(ask.key))
        val outside = other.copy(id = "outside")
        val board = Board(listOf(session, peer, other, outside), listOf(ask), target.notice.copy(session = outside.id),
            pinned = outside, recent = listOf(target), warnings = mapOf(outside.id to Warning.QUIET))
        val focus = Focus.forProject(session.directory)
        assertFalse(focus.key.contains(session.directory))
        val visible = board.focused(focus)
        assertEquals(listOf(session, peer, other), visible.active)
        assertEquals(listOf(ask), visible.pending)
        assertTrue(visible.warnings.isEmpty())
        assertNull(visible.pinned)
        assertNull(visible.result)
        assertEquals(Recap(listOf(done), setOf(ask.key)), recap.current(visible, focus))
        val single = board.focused(Focus(peer.id))
        assertEquals(listOf(peer, other), single.active)
        assertTrue(single.recent.isEmpty())
        assertSame(board, board.focused(null))
    }

    @Test fun agentsOnlyCountConfirmedChildrenOfTheCurrentTurn() {
        val child = session.copy(id = "busy", parent = session.id)
        val board = Board(listOf(session, child), turns = mapOf(session.id to Turn(100)))
        val page = listedSessions(JsonParser.parseString("""{"data":[
            {"id":"busy","parentID":"ses_1","time":{"idle":110},"outcome":"succeeded"},
            {"id":"old","parentID":"ses_1","time":{"idle":99},"outcome":"succeeded"},
            {"id":"bad","parentID":"ses_1","time":{"idle":200}},
            {"id":"done","parentID":"ses_1","time":{"idle":120},"outcome":"failed"},
            {"id":"linked","metadata":{"openchamber":{"kind":"operator-child","parentID":"ses_1"}},
             "time":{"idle":130},"outcome":"succeeded"}
        ]}""").asJsonObject)
        val group = board.agents(page).getValue(session.id)
        assertEquals(listOf("busy", "done", "linked"), group.map { it.id })
        assertEquals(2, group.count { it.completed != null })
        assertEquals(listOf("busy"), board.agents(emptyList()).getValue(session.id).map { it.id })
        val waiting = board.copy(sessions = listOf(child), turns = mapOf(child.id to Turn(105)))
        val parent = ListedSession(session.id, session.title, null, session.directory, null)
        assertEquals(listOf(child.id), waiting.agents(page + parent).getValue(session.id).map { it.id })
        assertTrue(waiting.agents(page).isEmpty())
    }

    @Test fun pinSurvivesIdleAndUsesTheProjectModelWithoutASecondCompactSession() = runBlocking {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            val snapshot = busy.replace("\"pending\"", """"context":{"ses_1":{"state":"measured","tokens":128000}},"pending"""")
            server.serve(snapshot, detail.replace("\"title\"", """"model":{"providerID":"qa","id":"m"},"title""""), nodes,
                """{"data":[{"providerID":"other","id":"m","name":"Wrong"},
                   {"providerID":"qa","id":"m","name":"Model","limit":{"context":200000}}]}""",
                snapshot.replace("busy", "idle").replace("measured", "compacted"))
            val board = hub.board(null, pin = session.id)
            assertEquals(session, board.pinned)
            assertEquals(listOf(session), board.active)
            val model = board.models.getValue(session.id)
            val catalog = hub.catalog(session.directory)
            assertEquals("Model", catalog[model.key]?.name)
            assertEquals(64, model.percent(catalog[model.key]?.limit))
            assertNull(model.percent(0))
            assertSame(catalog, hub.catalog(session.directory))
            val idle = hub.board(null, pin = session.id)
            assertEquals(session, idle.pinned)
            assertTrue(idle.active.isEmpty())
            assertNull(idle.lead)
            assertNull(idle.models.getValue(session.id).tokens)
            repeat(3) { server.next() }
            val call = server.next()
            assertEquals("/api/model", call.path)
            assertEquals("%2Fnodes%2Faabbccddeeff%2Fapp%20ui", call.getHeader("x-opencode-directory"))
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun liveStepUsesTheReportedTotalOrTheWholeBreakdown() {
        fun step(tokens: String) = progressEvent("""{"type":"event","payload":{"type":"session.step.ended",
            "data":{"sessionID":"ses_1","tokens":$tokens}}}""")!!.tokens
        assertEquals(42L, step("""{"total":42,"input":20}"""))
        assertEquals(45L, step("""{"input":10,"output":8,"reasoning":2,"cache":{"read":20,"write":5}}"""))
        assertNull(step("{}"))
        assertNull(progressEvent("""{"type":"event","payload":{"type":"session.viewed","data":{"sessionID":"ses_1"}}}"""))
    }

    @Test fun quotaWindowsIncludeEachModelAndSurviveAnUnavailableProvider() = runBlocking {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            server.serve("""{"providers":["a","b","a","../bad","github-copilot-addon"]}""",
                """{"ok":true,"providerName":"A","usage":{
                  "windows":{"5h":{"remainingPercent":17.9,"resetAt":1800000000000},"credits":{"valueLabel":"20 USD"}},
                  "models":{"Pro":{"windows":{"7d":{"usedPercent":99,"resetAt":"2026-12-20T00:00:00Z"}}}}}}""")
            server.enqueue(MockResponse().setResponseCode(503))
            assertEquals(listOf("a", "b"), hub.quotaProviders())
            val quota = hub.quota("a")
            assertEquals("A", quota.provider)
            assertEquals(Window("5h", 18, null, 1800000000000), quota.windows.first())
            assertEquals("20 USD", quota.windows[1].value)
            assertEquals(Window("Pro · 7d", 1, null, 1797724800000), quota.windows.last())
            assertTrue(hub.quota("b").windows.isEmpty())
            assertEquals(listOf("/api/quota/providers", "/api/quota/a", "/api/quota/b"), List(3) { server.next().path })
        }
    }

    @Test fun recapUsesOnlyConfirmedOutcomesInTheLockIntervalAndStillPendingRequests() = runBlocking {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            server.serve("""{"data":[{"id":"old","outcome":"succeeded","time":{"idle":100}},
                {"id":"ok","outcome":"succeeded","time":{"idle":110}},
                {"id":"error","outcome":"failed","time":{"idle":200}},
                {"id":"ok","outcome":"interrupted","time":{"idle":105}},
                {"id":"unknown","time":{"updated":150}},{"id":"../bad","outcome":"failed","time":{"idle":150}},
                {"id":"new","outcome":"succeeded","time":{"idle":201}}]}""")
            val done = hub.completed(100, 200)
            assertEquals(listOf("error", "ok"), done.map { it.id })
            assertEquals("succeeded", done.last().outcome)
            assertEquals("/api/session?limit=200", server.next().path)
            val asks = parse(status).pending
            val recap = Recap(done, setOf(asks.first().key))
            assertEquals(recap, recap.current(Board(pending = asks)))
            assertEquals(emptySet<String>(), recap.current(Board())?.requests)
            assertNull(recap.copy(completed = emptyList()).current(Board()))
        }
    }

    @Test fun inactivityUsesRecentWorkAndCommandDeadlineUsesTheRunningCall() {
        val last = JsonParser.parseString("""{"type":"assistant","time":{"created":5000,"streamed":123000},"content":[
            {"type":"tool","name":"bash","time":{"ran":6000,"completed":8000},"state":{"status":"completed"}},
            {"type":"tool","name":"read","time":{"ran":8000},"state":{"status":"running"}},
            {"type":"tool","name":"bash","time":{"ran":20000},"state":{"status":"running"}}]}""").asJsonObject
        val reading = requireNotNull(progress(last, Turn(5000), 0))
        assertNull(reading.warning(422999))
        assertEquals(Warning.QUIET, reading.warning(423000))
        assertEquals(620000L, reading.nextCheck(423000))
        assertEquals(Warning.COMMAND, reading.warning(620000))
        assertNull(reading.nextCheck(620000))
        assertNull(progress(last, Turn(5000), 500000)?.warning(550000))
        assertEquals(Warning.COMMAND, progress(last, Turn(5000), 619999)?.warning(620000))
        assertNull(progress(last, Turn(10000), 0))
        assertNull(progress(last, Turn(null), 0))
    }

    @Test fun aHubStatusConfirmationDoesNotRestartTheInactivityTimer() {
        val snapshot = busy.replace("\"turnStartedAt\"", "\"lastUpdateAt\":304000,\"turnStartedAt\"")
        val turn = parse(snapshot).running.getValue(session.id)
        val prompt = JsonParser.parseString("""{"type":"user","time":{"created":5000}}""").asJsonObject
        assertEquals(Warning.QUIET, progress(prompt, turn, 0)?.warning(305000))
    }

    @Test fun waitingForFirstTokenCountsFromThePromptAndHonorsActivityDuringLookup() = runBlocking {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            val prompt = """{"data":[{"type":"user","time":{"created":1000}}]}"""
            server.serve(prompt, prompt, """{"data":[{"type":"idle","time":{"created":1000}}]}""")
            assertEquals(Warning.QUIET, hub.progress(session, Turn(1000)) { 0 }?.warning(301000))
            assertNull(hub.progress(session, Turn(1000)) { 300000 }?.warning(301000))
            assertNull(hub.progress(session, Turn(1000)) { 0 })
            repeat(3) {
                val request = server.next()
                assertEquals("/api/session/ses_1/message?order=desc&limit=1", request.path)
                assertEquals("v1", request.getHeader("x-openchamber-part-shells"))
            }
        }
    }

    @Test fun tracksServerTimeAndRecentResultsWithoutKeepingTheCompactCellAlive() = runBlocking {
        val state = parse(busy.replace("busy", "retry"))
        assertEquals(Turn(5000, true), state.running[session.id])
        assertEquals(81000L, state.serverTime)
        assertNull(parse(busy.replace("5000", "\"5000\"")).running[session.id]?.startedAt)
        val history = (1..12).fold(emptyList<ResultNotice>()) { list, i ->
            list.record(ResultNotice("ses_$i", "ok", false))
        }.record(ResultNotice("ses_8", "error", true))
        assertEquals(10, history.size)
        assertTrue(history.first().failed)
        assertEquals(1, history.count { it.session == "ses_8" })
        assertEquals("ses_3", history.last().session)
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            val result = ResultNotice(session.id, "Listo", false)
            server.serve(busy, detail, nodes, busy.replace("busy", "idle"))
            val active = hub.board(result, listOf(result))
            assertEquals(listOf(session), active.active)
            assertNull(active.result)
            assertTrue(System.currentTimeMillis() + active.clockOffset in 81000..84000)
            val expired = hub.board(null, listOf(result))
            assertNull(expired.lead)
            assertEquals(listOf(Finished(session, result)), expired.recent)
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun toolEventsPairInputsWithNamesAndRestoreParallelCalls() {
        val message = JsonParser.parseString("""{"type":"assistant","content":[
            {"type":"tool","id":"old","name":"read","state":{"status":"completed"}},
            {"type":"tool","id":"a","name":"bash","state":{"status":"running","input":{"command":"pnpm test"}}}]}""")
        val initial = runningTools(message.asJsonObject)
        assertEquals(listOf(Tool("a", "bash", "pnpm test")), initial)
        fun event(type: String, fields: String) = progressEvent("""{"type":"event","payload":{
            "type":"session.tool.$type","data":{"sessionID":"ses_1","id":"b",$fields}}}""")?.tool
        assertNull(event("input.delta", """"delta":"ignore""""))
        val started = initial.applyEvent(event("input.started", """"name":"edit"""")!!)
        val called = started.applyEvent(event("called", """"input":{"filePath":"C:\\src\\Panel.kt"}""")!!)
        assertEquals(Tool("b", "edit", "Panel.kt"), called.last())
        for (end in listOf("success", "failed")) {
            assertEquals(initial, called.applyEvent(event(end, """"content":[]""")!!))
        }
    }

    @Test fun initialActivityKeepsOnlyTheLastSixteenRunningTools() {
        val parts = (1..18).joinToString(",") { """{"type":"tool","id":"$it","name":"read","state":{"status":"running"}}""" }
        val message = JsonParser.parseString("""{"type":"assistant","content":[$parts,{"type":"tool","state":null}]}""").asJsonObject
        assertEquals((3..18).map { it.toString() }, runningTools(message).map { it.id })
    }

    @Test fun liveToolsUseAShortLivedTicketAndIgnoreOtherSessions() = runBlocking {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/hub"), "client")
            server.serve("""{"token":"short+lived"}""")
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    for (id in listOf("other", "ses_1")) {
                        webSocket.send("""{"type":"event","payload":{"type":"session.tool.input.started",
                            "data":{"sessionID":"$id","id":"call","name":"read"}}}""")
                    }
                }
            }))
            server.serve("""{"data":[]}""")
            val tools = withTimeout(3_000) { hub.tools(listOf(session)).first { it.values.any { tool -> tool != null } } }
            assertEquals(mapOf(session.id to Tool("call", "read")), tools)
            val ticket = server.next()
            assertEquals("/hub/auth/url-token", ticket.path)
            assertEquals("Bearer client", ticket.getHeader("Authorization"))
            val socket = server.next()
            assertEquals("/hub/api/global/event/ws?oc_url_token=short%2Blived", socket.path)
            assertNull(socket.getHeader("Authorization"))
            assertEquals(server.url("/").toString().trimEnd('/'), socket.getHeader("Origin"))
        }
    }

    @Test fun diffUsesTheMatchingHistoricalTurnAcrossPagesAndRoutesToItsMachine() = runBlocking {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            val notice = ResultNotice(session.id, "ok", false, "msg_old")
            server.serve("""{"data":[{"type":"user","id":"msg_new"},{"type":"idle"},
                {"type":"assistant","id":"msg_old"}],"cursor":{"next":"cursor+"}}""",
                """{"data":[{"type":"user","id":"msg_start"}]}""",
                """{"data":[{"file":"a.kt","additions":4,"deletions":1,"patch":"content"}]}""")
            assertEquals(listOf(FileChange("a.kt", 4, 1)), hub.changes(session, notice))
            val calls = List(3) { server.next() }
            assertTrue(calls.all { it.getHeader("x-opencode-directory") == "%2Fnodes%2Faabbccddeeff%2Fapp%20ui" })
            assertEquals("v1", calls.first().getHeader("x-openchamber-part-shells"))
            assertEquals("desc", calls.first().requestUrl?.queryParameter("order"))
            assertNull(calls[1].requestUrl?.queryParameter("order"))
            assertEquals("cursor+", calls[1].requestUrl?.queryParameter("cursor"))
            assertEquals("/api/session/ses_1/diff?from=msg_start&context=0", calls.last().path)
        }
    }

    @Test fun unavailableResultsNeverFallBackToTheLatestDiff() = runBlocking {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            val notice = ResultNotice(session.id, "error", true, "msg_old")
            server.serve("""{"data":[{"type":"user","id":"msg_new"}]}""",
                """{"data":[{"type":"assistant","id":"msg_old"},{"type":"idle"},{"type":"user","id":"msg_before"}]}""")
            assertNull(hub.changes(session, notice.copy(messageId = null)))
            repeat(2) { assertNull(hub.changes(session, notice)) }
            assertEquals(2, server.requestCount)
            repeat(2) { assertTrue(server.next().path!!.contains("/message?")) }
        }
    }

    @Test fun interruptRequiresTheSameRunningTurnAndSendsOnlyOnce() = runBlocking {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/hub"), "test")
            server.serve(detail, nodes, busy, """{"interrupted":true}""", busy.replace("5000", "null"), detail, busy)
            hub.interrupt(session, 5000) { true }
            assertNull(hub.board(null).turns[session.id]?.startedAt)
            try {
                hub.interrupt(session, 5000) { true }
                fail("Duplicate stop")
            } catch (_: TurnChanged) {}
            assertEquals(6, server.requestCount)
            val post = List(server.requestCount) { server.next() }.single { it.method == "POST" }
            assertEquals("/hub/api/session/ses_1/interrupt", post.path)
            assertEquals("%2Fnodes%2Faabbccddeeff%2Fapp%20ui", post.getHeader("x-opencode-directory"))
            assertEquals("{}", post.body.readUtf8())
        }
    }

    @Test fun neverInterruptAfterTurnChangePendingDecisionMoveLockOrPartialSnapshot() = runBlocking {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            val pending = busy.replace("\"pending\":{}", """"pending":{"ses_1":{"permissions":[$permission]}}""")
            server.serve(detail, nodes, busy.replace("5000", "9000"), detail, busy.replace("busy", "idle"),
                detail, pending, detail.replace("app ui", "elsewhere"), detail, busy, detail, busy.replace("true", "false"))
            repeat(6) { attempt ->
                var checks = 0
                try {
                    hub.interrupt(session, 5000) { attempt != 4 || ++checks == 1 }
                    fail("Stale stop")
                } catch (_: TurnChanged) {
                    assertNotEquals(5, attempt)
                } catch (_: Incomplete) {
                    assertEquals(5, attempt)
                }
            }
            assertEquals(12, server.requestCount)
            repeat(12) { assertEquals("GET", server.next().method) }
        }
    }

    @Test fun neverRetryAnInterruptEvenIfTheServerRequestsImmediateReplay() = runBlocking {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            server.serve(detail, nodes, busy)
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            server.serve("""{"interrupted":true}""")
            try {
                hub.interrupt(session, 5000) { true }
                fail("Replayed POST")
            } catch (e: HttpFailure) {
                assertEquals(503, e.code)
            }
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun unrecognizedPendingRequestsBlockInterruptAndOpenInTheFullClient() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            val pending = busy.replace("\"pending\":{}", """"pending":{"ses_1":{"permissions":[{"id":"../bad","sessionID":"ses_1"}]}}""")
            assertTrue(parse(busy.replace("\"pending\":{}", """"pending":{"ses_1":{"permissions":[]}}""")).pending.isEmpty())
            server.serve(detail, nodes, pending, """{"interrupted":true}""")
            try {
                hub.interrupt(session, 5000) { true }
                fail("Interrupted with an unrecognized decision pending")
            } catch (_: TurnChanged) {}
            assertEquals(3, server.requestCount)
            repeat(3) { assertEquals("GET", server.next().method) }
            val request = parse(pending).pending.single()
            assertEquals(session.id, request.session)
            assertTrue(request.choices.isEmpty())
            assertThrows(IllegalArgumentException::class.java) { request.answer(Answers(decision = "once")) }
        }
    }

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
            hub.reply(session, ask, ask.pick("once")) { true }
            hub.reply(session, question, question.pick("dev")) { true }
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
                    hub.reply(session, ask, ask.pick("once")) { attempt != 2 || server.requestCount < 7 }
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
                        """{"label":"workstation.local"}""", """{"data":[]}""")
                    val board = hub.board(null)
                    assertEquals(2, board.active.size)
                    assertEquals(session, board.sessions.first())
                    assertEquals("workstation", board.sessions.last().machine)
                    repeat(4) { server.next() }
                    assertEquals("/api/client-auth/connection/candidates", server.next().path)
                    assertEquals("/api/session/ses_1/message?order=desc&limit=50", server.next().path)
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

    @Test fun leadAutonomousWakesStayQuietAndUserRepliesAppearAsLeadUpdates() = runBlocking {
        val other = """{"id":"ses_other","title":"Otro","location":{"directory":"/nodes/aabbccddeeff/app ui"}}"""
        var leadMeta = """{"openchamber":{"lead":{"at":100}}}"""
        var turnMessages = """{"data":[{"type":"idle"},{"type":"assistant","id":"m1"},
            {"type":"synthetic","metadata":{"source":"openchamber-wait"}},{"type":"idle"},{"type":"user","id":"u0"}]}"""
        val snapshot = """{"complete":true,"sessions":{"ses_1":{"status":"idle"},"ses_other":{"status":"idle"}},"pending":{}}"""
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setBody(when (request.path) {
                    "/api/sessions/status" -> snapshot
                    "/api/openchamber/render/later" -> """{"pages":[]}"""
                    "/api/openchamber/nodes" -> nodes
                    "/api/session?limit=200" -> {
                        val leadRow = json(detail).obj("data")!!.apply { add("metadata", json(leadMeta)) }
                        """{"data":[$leadRow,$other]}"""
                    }
                    "/api/session/ses_1" -> {
                        val leadRow = json(detail).obj("data")!!.apply { add("metadata", json(leadMeta)) }
                        """{"data":$leadRow}"""
                    }
                    "/api/session/ses_other" -> """{"data":$other}"""
                    "/api/session/ses_1/message?order=desc&limit=50" -> turnMessages
                    "/api/session/ses_1/message?order=desc&limit=2" -> """{"data":[{"type":"idle"},{"type":"assistant","id":"m1"}]}"""
                    "/api/session/ses_other/message?order=desc&limit=2" -> """{"data":[{"type":"idle"},{"type":"assistant","id":"mo"}]}"""
                    else -> error("Unexpected request: ${request.path}")
                })
            }
            val hub = Hub(server.url("/"), "test")
            val existing = ResultNotice("ses_other", "Terminó", false, "mo")
            val auto = ResultNotice("ses_1", "CI sigue corriendo", false, "m1")

            // 1. Autonomous wake stays quiet and never replaces another session's active notice.
            var savedNotice: ResultNotice? = existing
            var savedHistory = listOf(existing)
            var notified = true
            val kept = hub.board(savedNotice, savedHistory, refreshQuestions = true, arrived = listOf(auto)) { n, h, fresh ->
                savedNotice = n; savedHistory = h; notified = fresh
            }
            assertFalse(notified)
            assertEquals(existing, savedNotice)
            assertEquals(listOf(existing), savedHistory)
            assertEquals(existing, kept.result)
            assertEquals("Done", kept.summary)

            // 2. User prompt turns the lead's reply into a blue lead update in result and Recent.
            turnMessages = """{"data":[{"type":"idle"},{"type":"assistant","id":"m2"},{"type":"user","id":"u1"}]}"""
            val reply = ResultNotice("ses_1", "Two branches merged.", false, "m2")
            val updated = hub.board(savedNotice, savedHistory, refreshQuestions = true, arrived = listOf(reply)) { n, h, fresh ->
                savedNotice = n; savedHistory = h; notified = fresh
            }
            assertTrue(notified)
            assertEquals(reply, savedNotice)
            assertEquals(listOf(reply, existing), savedHistory)
            assertEquals(reply, updated.result)
            assertTrue(updated.latest!!.isUpdate)
            assertEquals("Update", updated.summary)
            assertTrue(updated.recent.first().isUpdate)

            // Cached by (session, messageId): a follow-up snapshot does not re-read message history.
            val beforeCache = server.requestCount
            val cached = hub.board(savedNotice, savedHistory)
            assertEquals(reply, cached.result)
            assertEquals(beforeCache + 1, server.requestCount)

            // 3. A subsequent autonomous wake clears the lead's prior update and stays silent.
            turnMessages = """{"data":[{"type":"idle"},{"type":"assistant","id":"m3"},
                {"type":"synthetic","metadata":{"source":"openchamber-session"}},{"type":"idle"},{"type":"user","id":"u1"}]}"""
            val auto2 = ResultNotice("ses_1", "Subagent finished.", false, "m3")
            val silent = hub.board(savedNotice, savedHistory, refreshQuestions = true, arrived = listOf(auto2)) { n, h, fresh ->
                savedNotice = n; savedHistory = h; notified = fresh
            }
            assertFalse(notified)
            assertNull(savedNotice)
            assertEquals(listOf(existing), savedHistory)
            assertNull(silent.result)
            assertEquals(listOf("ses_other"), silent.recent.map { it.session.id })

            // 4. An autonomous failure still announces as an error without inspecting message history.
            val failure = ResultNotice("ses_1", "Quota exceeded", true, "m4")
            val beforeFail = server.requestCount
            val failed = hub.board(savedNotice, savedHistory, refreshQuestions = true, arrived = listOf(failure)) { n, h, fresh ->
                savedNotice = n; savedHistory = h; notified = fresh
            }
            assertTrue(notified)
            assertEquals(failure, failed.result)
            assertFalse(failed.latest!!.isUpdate)
            assertEquals("Failed", failed.summary)
            val failPaths = List(server.requestCount - beforeFail) { server.next().path }
            assertFalse(failPaths.any { it!!.contains("/message?order=desc&limit=50") })

            // 5. Removing the lead mark turns it back into an ordinary session.
            leadMeta = """{"openchamber":{}}"""
            val ordinary = ResultNotice("ses_1", "Finished", false, "m5")
            val done = hub.board(savedNotice, savedHistory, refreshQuestions = true, arrived = listOf(ordinary)) { n, h, fresh ->
                savedNotice = n; savedHistory = h; notified = fresh
            }
            assertTrue(notified)
            assertFalse(done.sessions.single { it.id == "ses_1" }.isLead)
            assertFalse(done.latest!!.isUpdate)
            assertEquals("Done", done.summary)
        }
    }

    @Test fun leadUserSyntheticsAndNewDigestQuestionsFollowDropletRules() = runBlocking {
        for (meta in listOf(
            """{"openchamberLeadAnswer":{"answers":[]}}""",
            """{"openchamberUiBlockAnswer":{"messageId":"m","block":"b"}}""",
            """{"openchamberContext":{"kind":"file"}}""",
            """{"source":"openchamber-page-answer"}""",
            """{"source":"openchamber-lead-handover"}""",
        )) assertTrue(meta, isUserSynthetic(json(meta)))
        for (meta in listOf(
            """{}""",
            """{"openchamberLeadAnswer":null}""",
            """{"source":"openchamber-wait"}""",
            """{"source":"openchamber-session"}""",
        )) assertFalse(meta, isUserSynthetic(json(meta)))
        assertFalse(isUserSynthetic(null))

        // Child and owned sessions inheriting lead metadata are never leads.
        val base = json(detail).obj("data")!!.apply { add("metadata", json("""{"openchamber":{"lead":{"at":1}}}""")) }
        assertTrue(base.isLead())
        assertFalse(base.deepCopy().apply { addProperty("parentID", "ses_parent") }.isLead())
        assertFalse(base.deepCopy().apply {
            obj("metadata")!!.obj("openchamber")!!.addProperty("kind", "operator-child")
        }.isLead())
        assertFalse(base.deepCopy().apply {
            obj("metadata")!!.obj("openchamber")!!.addProperty("kind", "workflow-agent")
        }.isLead())

        var questions = "[]"
        var snapshot = idle
        var turnMessages = """{"data":[{"type":"idle"},{"type":"assistant","id":"m1"},
            {"type":"synthetic","metadata":{"openchamberLeadAnswer":{"answers":[{"question":"¿Sigo?","answer":"Sí"}]}}},
            {"type":"idle"}]}"""
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setBody(when (request.path) {
                    "/api/sessions/status" -> snapshot
                    "/api/openchamber/render/later" -> """{"pages":[]}"""
                    "/api/openchamber/nodes" -> nodes
                    "/api/session?limit=200", "/api/session/ses_1" -> {
                        val row = json(detail).obj("data")!!.apply {
                            add("metadata", json("""{"openchamber":{"lead":{"at":1,"digest":{"questions":$questions}}}}"""))
                        }
                        if (request.path!!.contains("limit=200")) """{"data":[$row]}""" else """{"data":$row}"""
                    }
                    "/api/session/ses_1/message?order=desc&limit=50" -> turnMessages
                    else -> error("Unexpected request: ${request.path}")
                })
            }
            val hub = Hub(server.url("/"), "test")
            // Digest answer counts as a user turn and produces a lead update.
            val r1 = ResultNotice("ses_1", "Avanzando.", false, "m1")
            var notified = false
            val first = hub.board(null, refreshQuestions = true, arrived = listOf(r1)) { _, _, fresh -> notified = fresh }
            assertTrue(notified)
            assertEquals(r1, first.result)
            assertTrue(first.latest!!.isUpdate)

            // Opening a new digest question during a user turn suppresses the redundant update notice.
            snapshot = busy
            hub.board(null, refreshQuestions = true)
            questions = """[{"id":"auth","at":1,"question":"¿OAuth o API key?"}]"""
            snapshot = idle
            turnMessages = """{"data":[{"type":"idle"},{"type":"assistant","id":"m2"},{"type":"user","id":"u2"},{"type":"idle"}]}"""
            val r2 = ResultNotice("ses_1", "Agregué una pregunta.", false, "m2")
            var savedHistory = emptyList<ResultNotice>()
            val asked = hub.board(null, savedHistory, refreshQuestions = true, arrived = listOf(r2)) { _, h, fresh ->
                savedHistory = h; notified = fresh
            }
            assertFalse(notified)
            assertEquals("auth@1", asked.pending.single().id)
            assertNull(asked.result)
            assertTrue(asked.recent.isEmpty())

            // A later user turn leaving auth@1 untouched keeps the update in Recent while auth@1 stays pending.
            snapshot = busy.replace("5000", "9000")
            hub.board(null, refreshQuestions = true)
            snapshot = idle
            turnMessages = """{"data":[{"type":"idle"},{"type":"assistant","id":"m3"},{"type":"user","id":"u3"},{"type":"idle"}]}"""
            val r3 = ResultNotice("ses_1", "Está en fix/auth.", false, "m3")
            val untouched = hub.board(null, savedHistory, refreshQuestions = true, arrived = listOf(r3)) { _, h, fresh ->
                savedHistory = h; notified = fresh
            }
            assertTrue(notified)
            assertEquals("auth@1", untouched.pending.single().id)
            assertNull(untouched.result)
            assertEquals(listOf(r3), savedHistory)
            assertTrue(untouched.recent.single().isUpdate)
        }
    }

    @Test fun leadTurnLookupPaginatesAndStopsAtTurnBoundaries() = runBlocking {
        val lead = session.copy(isLead = true)
        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            // Multi-page user turn.
            server.serve(
                """{"data":[{"type":"idle"},{"type":"assistant","id":"m2"}],"cursor":{"next":"p2"}}""",
                """{"data":[{"type":"assistant","id":"m1"},{"type":"user","id":"u1"},{"type":"idle"}]}"""
            )
            assertEquals(true, hub.turnFromUser(lead, "m2"))
            // Interrupted user turn followed by autonomous turn stops at idle.
            server.serve("""{"data":[{"type":"idle"},{"type":"assistant","id":"m3"},
                {"type":"synthetic","metadata":{"source":"openchamber-wait"}},{"type":"idle"},
                {"type":"assistant","id":"m_old"},{"type":"user","id":"u1"}]}""")
            assertEquals(false, hub.turnFromUser(lead, "m3"))
            // Newly queued user message above the idle marker does not leak into the previous autonomous turn.
            server.serve("""{"data":[{"type":"user","id":"u_next"},{"type":"idle"},{"type":"assistant","id":"m4"},
                {"type":"synthetic","metadata":{"source":"openchamber-session"}},{"type":"idle"},{"type":"user","id":"u0"}]}""")
            assertEquals(false, hub.turnFromUser(lead, null))
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun unlockRecapSkipsAutonomousLeadWakesAndMarksUserLeadRepliesAsUpdates() = runBlocking {
        val listing = """{"data":[
            {"id":"lead_auto","title":"Lead auto","location":{"directory":"/app"},"outcome":"succeeded","time":{"idle":120},
             "metadata":{"openchamber":{"lead":{"at":1}}}},
            {"id":"lead_user","title":"Lead reply","location":{"directory":"/app"},"outcome":"succeeded","time":{"idle":150},
             "metadata":{"openchamber":{"lead":{"at":2}}}},
            {"id":"lead_fail","title":"Lead fail","location":{"directory":"/app"},"outcome":"failed","time":{"idle":160},
             "metadata":{"openchamber":{"lead":{"at":3}}}},
            {"id":"normal","title":"Normal","location":{"directory":"/app"},"outcome":"succeeded","time":{"idle":170}}
        ]}"""
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setBody(when (request.path) {
                    "/api/session?limit=200" -> listing
                    "/api/session/lead_auto/message?order=desc&limit=50" ->
                        """{"data":[{"type":"idle"},{"type":"assistant","id":"a1"},
                            {"type":"synthetic","metadata":{"source":"openchamber-wait"}},{"type":"idle"},{"type":"user","id":"u0"}]}"""
                    "/api/session/lead_user/message?order=desc&limit=50" ->
                        """{"data":[{"type":"idle"},{"type":"assistant","id":"a2"},{"type":"user","id":"u1"},{"type":"idle"}]}"""
                    else -> error("Unexpected request: ${request.path}")
                })
            }
            val done = Hub(server.url("/"), "test").completed(100, 200)
            assertEquals(listOf("normal", "lead_fail", "lead_user"), done.map { it.id })
            assertFalse(done[0].isUpdate)
            assertFalse(done[1].isUpdate)
            assertTrue(done[1].isLead)
            assertTrue(done[2].isUpdate)
            assertTrue(done[2].isLead)
            // Failed leads and ordinary sessions do not trigger message lookups.
            assertEquals(3, server.requestCount)
        }
    }
}

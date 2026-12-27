package io.github.josuegalre.island

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class ParityTest {
    private fun json(raw: String) = JsonParser.parseString(raw).asJsonObject
    private fun MockWebServer.next() = requireNotNull(takeRequest(1, TimeUnit.SECONDS))

    @Test fun machinesParseMarksMergeDetailsAndBlockUnheardActions() = runBlocking {
        assertEquals("aabbccddeeff" to "/home/me/app", MachinePath.split("/nodes/aabbccddeeff/home/me/app"))
        assertEquals("aabbccddeeff" to "C:/app", MachinePath.split("/nodes/aabbccddeeff/C:/app"))
        assertEquals("aabbccddeeff" to "/", MachinePath.split("/nodes/aabbccddeeff"))
        assertNull(MachinePath.split("/Users/me/app"))
        assertEquals("/nodes/aabbccddeeff@settings", MachinePath.settings("aabbccddeeff"))

        val nodeId = "aabbccddeeff"
        val dir = "/nodes/$nodeId/app"
        val permission = """{"id":"p1","sessionID":"ses_1","action":"bash","resources":["git status"]}"""
        val status = """{"complete":true,"sessions":{"ses_1":{"status":"busy","turnStartedAt":5000}},
            "pending":{"ses_1":{"permissions":[$permission],"forms":[],"pages":[]}}}"""
        val listing = """{"data":[{"id":"ses_1","title":"Build","location":{"directory":"$dir"}}],
            "nodes":[{"id":"$nodeId","name":"build-pc","reach":"unreachable","route":"relay","state":"stale"}]}"""
        val nodesDetail = """{"nodes":[{"id":"$nodeId","name":"build-pc","reach":"unreachable","lastSeenAt":"2026-12-26T10:00:00Z","error":"timeout"}]}"""

        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setBody(when (request.path) {
                    "/api/sessions/status" -> status
                    "/api/openchamber/render/later" -> """{"pages":[]}"""
                    "/api/session?limit=200" -> listing
                    "/api/openchamber/nodes" -> nodesDetail
                    else -> error("Unexpected request: ${request.path}")
                })
            }
            val hub = Hub(server.url("/"), "test")
            val board = hub.board(null, refreshQuestions = true)
            val machine = requireNotNull(board.machines[nodeId])
            assertEquals("build-pc", machine.name)
            assertEquals(MachineReach.UNREACHABLE, machine.reach)
            assertTrue(machine.isUnheard)
            assertTrue(machine.isOutOfDate)
            assertNotNull(machine.lastSeenAt)
            assertEquals("timeout", machine.error)

            val session = board.sessions.single()
            assertTrue(board.isUnheard(session))
            val ask = board.pending.single()
            val before = server.requestCount

            // Every mutating action must throw MachineUnheard with zero POST requests.
            assertThrows(MachineUnheard::class.java) {
                runBlocking { hub.reply(session, ask, ask.pick("once")) { true } }
            }
            assertThrows(MachineUnheard::class.java) {
                runBlocking { hub.interrupt(session, 5000) { true } }
            }
            assertThrows(MachineUnheard::class.java) {
                runBlocking { hub.queue(session, 5000, "hacé esto") { true } }
            }
            assertThrows(MachineUnheard::class.java) {
                runBlocking { hub.prompt(Finished(session, ResultNotice(session.id, "ok", false, "m1")), "seguí") { true } }
            }
            assertEquals(before, server.requestCount)
        }
    }

    @Test fun ownedChildSessionsStayOutOfBannerRecentAndRecap() = runBlocking {
        val listing = """{"data":[
            {"id":"ses_parent","title":"Parent","location":{"directory":"/app"},"outcome":"succeeded","time":{"idle":150}},
            {"id":"ses_sub","title":"Sub","parentID":"ses_parent","location":{"directory":"/app"},"outcome":"succeeded","time":{"idle":160}},
            {"id":"ses_op","title":"Child op","location":{"directory":"/app"},"outcome":"failed","time":{"idle":170},
             "metadata":{"openchamber":{"kind":"operator-child","parentID":"ses_parent"}}},
            {"id":"ses_wf","title":"Workflow agent","location":{"directory":"/app"},"outcome":"succeeded","time":{"idle":180},
             "metadata":{"openchamber":{"kind":"workflow-agent"}}}
        ]}"""
        val idle = """{"complete":true,"sessions":{"ses_parent":{"status":"idle"},"ses_sub":{"status":"idle"},
            "ses_op":{"status":"idle"},"ses_wf":{"status":"idle"}},"pending":{}}"""

        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setBody(when (request.path) {
                    "/api/sessions/status" -> idle
                    "/api/openchamber/render/later" -> """{"pages":[]}"""
                    "/api/openchamber/workflows?directory=%2Fapp" -> """{"runs":[]}"""
                    "/api/client-auth/connection/candidates" -> """{"label":"workstation.local","candidates":[]}"""
                    "/api/session?limit=200" -> listing
                    "/api/session/ses_parent/message?order=desc&limit=2" -> """{"data":[{"type":"idle"}]}"""
                    else -> error("Unexpected request: ${request.path}")
                })
            }
            val hub = Hub(server.url("/"), "test")
            var notified = true
            var savedNotice: ResultNotice? = null
            var savedHistory = emptyList<ResultNotice>()
            val board = hub.board(
                notice = null,
                refreshQuestions = true,
                arrived = listOf(
                    ResultNotice("ses_sub", "Sub listo", false, "m1"),
                    ResultNotice("ses_op", "Falló", true, "m2"),
                    ResultNotice("ses_wf", "Agente listo", false, "m3"),
                ),
            ) { n, h, fresh -> savedNotice = n; savedHistory = h; notified = fresh }

            assertFalse(notified)
            assertNull(savedNotice)
            assertTrue(savedHistory.isEmpty())
            assertNull(board.result)
            assertTrue(board.recent.isEmpty())

            val recap = hub.completed(100, 200)
            assertEquals(listOf("ses_parent"), recap.map { it.id })
        }
    }

    @Test fun safetyNetHoldReasonsParseAndKeepZeroQuickChoices() {
        val kinds = mapOf(
            "read_only" to SafetyHold.READ_ONLY,
            "writes_project" to SafetyHold.WRITES_PROJECT,
            "git_history" to SafetyHold.GIT_HISTORY,
            "deletes_data" to SafetyHold.DELETES_DATA,
            "system_change" to SafetyHold.SYSTEM_CHANGE,
            "external_side_effect" to SafetyHold.EXTERNAL_SIDE_EFFECT,
            "data_exfiltration" to SafetyHold.DATA_EXFILTRATION,
        )
        for ((wire, expected) in kinds) {
            val statusJson = json("""{"complete":true,"sessions":{"ses_1":{"status":"busy"}},"pending":{"ses_1":{
                "permissions":[{"id":"p1","sessionID":"ses_1","action":"bash","resources":["rm -rf /tmp/x"],
                "message":"Held by safety net · $wire"}],"forms":[],"pages":[]}}}""")
            val ask = parseStatus(statusJson).pending.single()
            assertEquals(expected, ask.holdReason)
            assertTrue(ask.choices.isEmpty())
            assertEquals("rm -rf /tmp/x", ask.description)
        }
        val genericStatus = json("""{"complete":true,"sessions":{"ses_1":{"status":"busy"}},"pending":{"ses_1":{
            "permissions":[{"id":"p2","sessionID":"ses_1","action":"bash","resources":["curl https://a.test"],
            "message":"Held by safety net"}],"forms":[],"pages":[]}}}""")
        val genericAsk = parseStatus(genericStatus).pending.single()
        assertEquals(SafetyHold.GENERIC, genericAsk.holdReason)
        assertTrue(genericAsk.choices.isEmpty())

        val heldEvent = parseEvent("""{"type":"openchamber:routing.permission-held","properties":{
            "sessionId":"ses_1","permissionId":"p1","kind":"git_history"}}""")
        assertEquals(PermissionHoldEvent("ses_1", "p1", SafetyHold.GIT_HISTORY), heldEvent?.permissionHold)
        val skippedEvent = parseEvent("""{"type":"openchamber:routing.safety-skipped","properties":{
            "sessionId":"ses_1","permissionId":"p2"}}""")
        assertEquals(PermissionHoldEvent("ses_1", "p2", SafetyHold.SKIPPED), skippedEvent?.permissionHold)
    }

    @Test fun loopingWarningTriggersOnThirdFailureClearsOnSuccessAndSortsPriority() {
        val twoFails = listOf(
            FinishedTool("bash", "swift test", "swift test", failed = true),
            FinishedTool("bash", "swift test", "swift test", failed = true),
        )
        assertNull(repeatedFailure(twoFails))
        val threeFails = twoFails + FinishedTool("bash", "swift test", "cd /repo && swift test --filter A", failed = true)
        assertEquals(LoopDetail("swift test", 3), repeatedFailure(threeFails))
        val recovered = threeFails + FinishedTool("bash", "swift test", "swift test", failed = false)
        assertNull(repeatedFailure(recovered))

        val message = json("""{"type":"assistant","time":{"created":5000,"streamed":10000},"content":[
            {"type":"tool","name":"bash","time":{"ran":6000,"completed":7000},"state":{"status":"error","input":{"command":"pytest -q"}}},
            {"type":"tool","name":"bash","time":{"ran":7500,"completed":8000},"state":{"status":"error","input":{"command":"pytest -q"}}},
            {"type":"tool","name":"bash","time":{"ran":8500,"completed":9000},"state":{"status":"error","input":{"command":"pytest -q"}}}
        ]}""")
        val reading = requireNotNull(progress(message, Turn(5000), 9000))
        assertEquals(Warning.LOOPING, reading.warning(12_000))
        assertEquals(LoopDetail("pytest", 3), reading.looping)

        assertTrue(testsFailedInCalls(threeFails))
        assertFalse(testsFailedInCalls(recovered))
        assertTrue(testsFailedInCalls(listOf(FinishedTool("bash", "./gradlew :app:test", "./gradlew :app:test", failed = true))))
        assertTrue(testsFailedInCalls(emptyList(), "2 tests failed"))

        val sHealthy = Session("s1", "Healthy", "/a", "mac")
        val sWarn = Session("s2", "Looping", "/b", "mac")
        val sPending = Session("s3", "Pending", "/c", "mac")
        val sRetry = Session("s4", "Retry", "/d", "mac")
        val board = Board(
            sessions = listOf(sHealthy, sRetry, sWarn, sPending),
            pending = listOf(Ask("s3", "p1", "permission", "ls")),
            turns = mapOf("s1" to Turn(1000), "s2" to Turn(2000), "s4" to Turn(3000, retrying = true)),
            warnings = mapOf("s2" to Warning.LOOPING),
        )
        assertEquals(listOf("s3", "s2", "s4", "s1"), sortActiveSessions(board.active, board).map { it.id })
    }

    @Test fun workflowsAwaitApprovalShowProgressAnnounceEndAndBlockStaleActions() = runBlocking {
        var runState = "awaiting-approval"
        val dir = "/app"
        val idle = """{"complete":true,"sessions":{"ses_1":{"status":"idle"}},"pending":{}}"""
        val sessionRow = """{"id":"ses_1","title":"Audit","location":{"directory":"$dir"}}"""
        fun runsPayload() = """{"runs":[{"id":"run_1","name":"Auditar rutas","parentSessionId":"ses_1",
            "directory":"$dir","state":"$runState","phases":["Buscar","Auditar"],"currentPhase":"Buscar",
            "agents":[{"state":"completed"},{"state":"running"}],"resultPreview":"Todo OK"}]}"""
        val posts = mutableListOf<String>()

        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "POST") posts.add(request.path!!)
                    return MockResponse().setBody(when (request.path) {
                        "/api/sessions/status" -> idle
                        "/api/openchamber/render/later" -> """{"pages":[]}"""
                        "/api/client-auth/connection/candidates" -> """{"label":"workstation.local","candidates":[]}"""
                        "/api/session?limit=200" -> """{"data":[$sessionRow]}"""
                        "/api/session/ses_1" -> """{"data":$sessionRow}"""
                        "/api/session/ses_1/message?order=desc&limit=2" -> """{"data":[{"type":"idle"}]}"""
                        "/api/openchamber/workflows?directory=%2Fapp",
                        "/api/openchamber/workflows?sessionId=ses_1" -> runsPayload()
                        "/api/openchamber/workflows/run_1/approve" -> """{"ok":true}"""
                        else -> error("Unexpected request: ${request.path}")
                    })
                }
            }
            val hub = Hub(server.url("/"), "test")
            val board = hub.board(null, refreshQuestions = true)
            val ask = board.pending.single()
            assertEquals("workflow-approval", ask.kind)
            assertEquals("run_1", ask.id)
            assertEquals(listOf("decline", "approve"), ask.choices.map { it.value })
            assertEquals("Buscar → Auditar", ask.context)
            assertTrue(board.workflows.isEmpty())

            val target = board.sessions.single()
            // Stale workflow state blocks POST completely.
            runState = "declined"
            assertThrows(Changed::class.java) {
                runBlocking { hub.reply(target, ask, ask.pick("approve")) { true } }
            }
            assertTrue(posts.isEmpty())

            // Valid awaiting-approval state posts once and blocks duplicate submission.
            runState = "awaiting-approval"
            hub.reply(target, ask, ask.pick("approve")) { true }
            assertEquals(listOf("/api/openchamber/workflows/run_1/approve"), posts)
            assertThrows(Changed::class.java) {
                runBlocking { hub.reply(target, ask, ask.pick("approve")) { true } }
            }
            assertEquals(1, posts.size)

            // Running workflow appears in Board.workflows; completing it emits news.
            runState = "running"
            val runningBoard = hub.board(null, refreshQuestions = true)
            val wf = runningBoard.workflows.single()
            assertEquals(1, wf.phaseIndex)
            assertEquals(2, wf.agentsTotal)
            assertEquals(1, wf.agentsDone)

            runState = "completed"
            val emitted = mutableListOf<NewsNotice>()
            val doneBoard = hub.board(null, refreshQuestions = true, onWorkflowNews = { emitted.add(it) })
            assertTrue(doneBoard.workflows.isEmpty())
            assertEquals(1, emitted.size)
            assertEquals(NewsKind.WORKFLOW_DONE, emitted.single().kind)
            assertEquals("Todo OK", emitted.single().body)
        }
    }

    @Test fun perMachineQuotasScopeOnlineMachinesAndDeduplicateCopilotAddon() = runBlocking {
        val nodeOnline = "aabbccddeeff"
        val nodeOffline = "112233445566"
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setBody(when (request.path) {
                    "/api/client-auth/connection/candidates" -> """{"label":"workstation.local","candidates":[]}"""
                    "/api/openchamber/nodes" -> """{"nodes":[
                        {"id":"$nodeOnline","name":"build-pc","reach":"online"},
                        {"id":"$nodeOffline","name":"Lab","reach":"unreachable"}
                    ]}"""
                    "/api/quota/providers" -> {
                        val dir = request.getHeader("x-opencode-directory")
                        if (dir == "%2Fnodes%2F$nodeOnline%40settings") """{"providers":["anthropic"]}"""
                        else """{"providers":["openai"]}"""
                    }
                    "/api/quota/anthropic" -> """{"ok":true,"providerName":"Claude","usage":{"windows":{"5h":{"remainingPercent":80}}}}"""
                    "/api/quota/openai" -> """{"ok":true,"providerName":"OpenAI","usage":{"windows":{"5h":{"remainingPercent":60}}}}"""
                    else -> error("Unexpected request: ${request.path}")
                })
            }
            val hub = Hub(server.url("/"), "test")
            val scopes = hub.quotaScopes()
            assertEquals(listOf(QuotaScope("workstation", null), QuotaScope("build-pc", "/nodes/$nodeOnline@settings")), scopes)
            assertEquals(listOf("openai"), hub.quotaProviders(scopes[0].directory))
            assertEquals(listOf("anthropic"), hub.quotaProviders(scopes[1].directory))
            val remoteQuota = hub.quota("anthropic", scopes[1].directory, scopes[1].machine)
            assertEquals("Claude", remoteQuota.provider)
            assertEquals("build-pc", remoteQuota.machine)
            assertEquals(80, remoteQuota.windows.single().remaining)
        }

        val w = listOf(Window("5h", 90, null, null))
        val dup = listOf(
            Quota("Copilot", w, providerId = "github-copilot", machine = "workstation"),
            Quota("Copilot Addon", w, providerId = "github-copilot-addon", machine = "workstation"),
            Quota("Copilot Addon", w, providerId = "github-copilot-addon", machine = "build-pc"),
        )
        assertEquals(2, distinctQuotas(dup).size)
    }

    @Test fun contextualQuickReplyPresetsAdaptToDiffTestsAndLeadUpdates() {
        assertEquals(
            listOf(R.string.preset_fix_tests_label, R.string.preset_diagnose_label, R.string.retry_action),
            quickReplyPresets(failed = false, isUpdate = false, hasChanges = true, testsFailed = true).map { it.labelRes },
        )
        assertEquals(
            listOf(R.string.retry_action, R.string.preset_diagnose_label),
            quickReplyPresets(failed = true, isUpdate = false, hasChanges = true, testsFailed = false).map { it.labelRes },
        )
        assertEquals(
            listOf(R.string.preset_commit_label, R.string.preset_tests_label, R.string.preset_review_label),
            quickReplyPresets(failed = false, isUpdate = false, hasChanges = true, testsFailed = false).map { it.labelRes },
        )
        assertEquals(
            listOf(R.string.preset_summarize_label, R.string.preset_next_steps_label, R.string.continue_action),
            quickReplyPresets(failed = false, isUpdate = false, hasChanges = false, testsFailed = false).map { it.labelRes },
        )
        assertTrue(quickReplyPresets(failed = false, isUpdate = true, hasChanges = true, testsFailed = false).isEmpty())
        assertEquals(
            listOf(R.string.retry_action, R.string.preset_diagnose_label),
            quickReplyPresets(failed = true, isUpdate = false, hasChanges = false, testsFailed = false).map { it.labelRes },
        )
    }

    @Test fun queuePromptRevalidatesRunningTurnAndBlocksStaleOrDuplicate() = runBlocking {
        val session = Session("ses_1", "Build", "/app", "workstation")
        val record = """{"data":{"id":"ses_1","title":"Build","location":{"directory":"/app"}}}"""
        val busy = """{"complete":true,"sessions":{"ses_1":{"status":"busy","turnStartedAt":5000}},"pending":{}}"""
        val idle = """{"complete":true,"sessions":{"ses_1":{"status":"idle"}},"pending":{}}"""

        MockWebServer().use { server ->
            val hub = Hub(server.url("/"), "test")
            server.enqueue(MockResponse().setBody(record))
            server.enqueue(MockResponse().setBody("""{"label":"workstation.local"}"""))
            server.enqueue(MockResponse().setBody(busy))
            server.enqueue(MockResponse().setResponseCode(204))

            hub.queue(session, 5000, "  revisá el log  ") { true }
            repeat(3) { server.next() }
            val post = server.next()
            assertEquals("POST", post.method)
            assertEquals("/api/session/ses_1/prompt", post.path)
            assertEquals("%2Fapp", post.getHeader("x-opencode-directory"))
            assertEquals("""{"text":"revisá el log","delivery":"queue"}""", post.body.readUtf8())

            // Duplicate of same (startedAt, text) makes zero HTTP calls.
            val beforeDup = server.requestCount
            assertThrows(TurnChanged::class.java) {
                runBlocking { hub.queue(session, 5000, "revisá el log") { true } }
            }
            assertEquals(beforeDup, server.requestCount)

            // Idle session or changed startedAt makes zero POSTs.
            server.enqueue(MockResponse().setBody(record))
            server.enqueue(MockResponse().setBody(idle))
            assertThrows(TurnChanged::class.java) {
                runBlocking { hub.queue(session, 5000, "otro mensaje") { true } }
            }
            assertEquals("GET", server.next().method)
            assertEquals("GET", server.next().method)

            // 503 with Retry-After: 0 must never be retried.
            server.enqueue(MockResponse().setBody(record))
            server.enqueue(MockResponse().setBody(busy))
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            assertThrows(HttpFailure::class.java) {
                runBlocking { hub.queue(session, 5000, "sin reintento") { true } }
            }
            assertEquals(3, server.requestCount - beforeDup - 2)
        }
    }

    @Test fun failoverScheduledAndPullRequestNoticesParseCleanly() {
        val modelFailover = parseEvent("""{"type":"openchamber:limit-failover","properties":{
            "kind":"model","sessionId":"ses_1","providerId":"openai","modelId":"gpt-5","toProviderId":"anthropic","toModelId":"claude-4"}}""")
        assertEquals(NewsKind.FAILOVER, modelFailover?.news?.kind)
        assertEquals("Model switched", modelFailover?.news?.title)
        assertEquals(R.string.news_model_failover, modelFailover?.news?.titleRes)
        assertEquals("gpt-5 → anthropic/claude-4", modelFailover?.news?.body)

        val accountFailover = parseEvent("""{"type":"openchamber:limit-failover","properties":{
            "kind":"account","sessionId":"ses_1","providerId":"openai","fromAccount":"A","toAccount":"B"}}""")
        assertEquals("Account switched", accountFailover?.news?.title)
        assertEquals(R.string.news_account_failover, accountFailover?.news?.titleRes)
        assertEquals("openai · A → B", accountFailover?.news?.body)

        val wsFailover = progressEvent("""{"type":"event","payload":{"type":"openchamber:limit-failover","properties":{
            "kind":"account","sessionId":"ses_1","providerId":"openai","toAccount":"Backup"}}}""")
        assertEquals("openai · Backup", wsFailover?.news?.body)

        val prFailed = parseEvent("""{"type":"openchamber:notification","properties":{
            "kind":"pull-request","title":"Pull request checks failed","body":"org/repo#42",
            "tag":"pull-request-abc-checks-failed","itemUrl":"https://github.com/org/repo/pull/42"}}""")
        assertEquals(NewsKind.PULL_REQUEST, prFailed?.news?.kind)
        assertTrue(prFailed?.news?.failed == true)
        assertEquals("https://github.com/org/repo/pull/42", prFailed?.news?.url)

        val prUnsafeUrl = parseEvent("""{"type":"openchamber:notification","properties":{
            "kind":"pull-request","title":"Pull request merged","body":"org/repo#43",
            "tag":"pull-request-def-merged","itemUrl":"javascript:alert(1)"}}""")
        assertFalse(prUnsafeUrl?.news?.failed == true)
        assertNull(prUnsafeUrl?.news?.url)

        val schedErr = parseEvent("""{"type":"openchamber:scheduled-task-ran","properties":{
            "projectId":"p1","taskId":"nightly-tests","status":"error","ranAt":1000,"sessionId":"ses_9"}}""")
        assertEquals(NewsKind.SCHEDULED, schedErr?.news?.kind)
        assertTrue(schedErr?.news?.failed == true)
        assertEquals("nightly-tests", schedErr?.news?.body)

        val schedOk = parseEvent("""{"type":"openchamber:scheduled-task-ran","properties":{
            "projectId":"p1","taskId":"nightly-tests","status":"sent","ranAt":1000}}""")
        assertNull(schedOk?.news)

        assertTrue(json("""{"id":"s1","metadata":{"openchamber":{"kind":"scheduled"}}}""").isScheduled())
        assertEquals(0, quietMinutesLeft(1000L, now = 1000L))
        assertEquals(1, quietMinutesLeft(1001L, now = 1000L))
        assertEquals(30, quietMinutesLeft(1_800_000L, now = 0L))
    }

    @Test fun compactLayoutHeightPaginationAndMetaFormatting() {
        // Tall portrait phones reach 520dp for lists and 480dp for forms/keyboard views.
        assertEquals(520, panelMaxHeightDp(screenHeightDp = 997, chromeDp = 64f, forForm = false))
        assertEquals(480, panelMaxHeightDp(screenHeightDp = 997, chromeDp = 64f, forForm = true))
        // Compact phones scale proportionally; landscape clamps at 240dp floor.
        assertEquals(407, panelMaxHeightDp(screenHeightDp = 730, chromeDp = 60f, forForm = false))
        assertEquals(348, panelMaxHeightDp(screenHeightDp = 730, chromeDp = 60f, forForm = true))
        assertEquals(240, panelMaxHeightDp(screenHeightDp = 411, chromeDp = 40f, forForm = false))
        assertEquals(520, panelMaxHeightDp(screenHeightDp = 0, chromeDp = 0f, forForm = false))
        assertEquals(480, panelMaxHeightDp(screenHeightDp = 0, chromeDp = 0f, forForm = true))

        // Without overflow, capacity skips pager overhead; with overflow, pager overhead is deducted.
        assertEquals(5, pageCapacity(maxHeightDp = 520, overheadDp = 120, rowHeightDp = 68, pagerHeightDp = 58, totalItems = 5))
        assertEquals(5, pageCapacity(maxHeightDp = 520, overheadDp = 120, rowHeightDp = 68, pagerHeightDp = 58, totalItems = 7))
        assertEquals(1, pageCapacity(maxHeightDp = 240, overheadDp = 220, rowHeightDp = 80, pagerHeightDp = 58, totalItems = 4))

        assertEquals(1, pageCount(0, 5))
        assertEquals(1, pageCount(5, 5))
        assertEquals(2, pageCount(6, 5))
        assertEquals(listOf(1, 2, 3), pageSlice((1..7).toList(), page = -1, pageSize = 3))
        assertEquals(listOf(4, 5, 6), pageSlice((1..7).toList(), page = 1, pageSize = 3))
        assertEquals(listOf(7), pageSlice((1..7).toList(), page = 99, pageSize = 3))
        assertTrue(pageSlice(emptyList<Int>(), page = 0, pageSize = 5).isEmpty())

        // Healthy machines merge origin + model + free slots; unheard/stale machines surface status before model.
        assertEquals(
            "webapp · build-pc · GPT-6.3 · 2 free",
            compactRowMeta("webapp · build-pc", null, "2 free", "GPT-6.3", highlightMachine = false),
        )
        assertEquals(
            "webapp · build-pc · Scheduled · Unreachable · 5m ago · GPT-6.3",
            compactRowMeta("webapp · build-pc", "Scheduled", "Unreachable · 5m ago", "GPT-6.3", highlightMachine = true),
        )
        assertEquals(
            "webapp",
            compactRowMeta("webapp", null, null, null, highlightMachine = false),
        )

        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTag(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTag(""))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromTag("en"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromTag("en-US"))
        assertEquals(AppLanguage.SPANISH, AppLanguage.fromTag("es"))
        assertEquals(AppLanguage.SPANISH, AppLanguage.fromTag("es-419"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromTag("fr"))
    }
}

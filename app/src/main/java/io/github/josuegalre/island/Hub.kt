package io.github.josuegalre.island

import android.content.Context
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import okio.BufferedSink
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

class HttpFailure(val code: Int) : IOException("HTTP $code")
class Changed : Exception()
class TurnChanged : Exception()

fun Exception.explanation() = when (this) {
    is Changed -> "The request changed or was already answered."
    is Incomplete -> "The hub is still syncing."
    is MachineUnheard -> when (reach) {
        MachineReach.REFUSED -> "$machine refused the hub connection."
        MachineReach.NEEDS_UPDATE -> "$machine requires an OpenChamber update."
        else -> "$machine is not responding on the hub."
    }
    is RelayError.Closed -> if (isDuplicateClient) "Another device took over the Relay connection." else "Relay connection closed."
    is RelayError.HandshakeTimeout -> "The hub did not respond over Relay."
    is RelayError -> "No Relay connection to the hub."
    is HttpFailure -> if (code == 401 || code == 403) "Check your hub credentials." else "The hub returned HTTP $code."
    is IOException -> "Cannot reach the hub."
    else -> "Could not verify status."
}

fun Exception.explanation(context: Context): String = when (this) {
    is Changed -> context.getString(R.string.err_changed)
    is Incomplete -> context.getString(R.string.err_incomplete)
    is MachineUnheard -> when (reach) {
        MachineReach.REFUSED -> context.getString(R.string.err_machine_refused, machine)
        MachineReach.NEEDS_UPDATE -> context.getString(R.string.err_machine_update, machine)
        else -> context.getString(R.string.err_machine_unheard, machine)
    }
    is RelayError.Closed -> context.getString(if (isDuplicateClient) R.string.err_relay_duplicate else R.string.err_relay_closed)
    is RelayError.HandshakeTimeout -> context.getString(R.string.err_relay_timeout)
    is RelayError -> context.getString(R.string.err_relay_generic)
    is HttpFailure -> if (code == 401 || code == 403) context.getString(R.string.err_http_auth)
        else context.getString(R.string.err_http_code, code)
    is IOException -> context.getString(R.string.err_no_connection)
    else -> context.getString(R.string.err_unknown)
}

fun hubAddress(input: String): HttpUrl {
    val url = input.trim().toHttpUrl()
    require(url.isHttps || isLocalHost(url.host))
    require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
    return url
}

private fun InetAddress.isLocalHub(): Boolean {
    if (isLoopbackAddress || isSiteLocalAddress) return true
    val bytes = address
    // Shared address space used by Tailscale (100.64/10) and IPv6 unique local addresses (fc00::/7).
    return if (bytes.size == 4) bytes[0].toInt() == 100 && bytes[1].toInt() in 64..127
    else (bytes[0].toInt() and 0xfe) == 0xfc
}

internal fun tailscaleAddress(input: String, primary: HttpUrl): HttpUrl {
    val url = hubAddress(input)
    require(url != primary && (!primary.isHttps || url.isHttps))
    val host = url.host
    require(host.endsWith(".ts.net") || host.startsWith("fd7a:115c:a1e0:") ||
        (host.startsWith("100.") && host.all { it.isDigit() || it == '.' } && isLocalHost(host)))
    return url
}

internal fun isLocalHost(host: String): Boolean {
    // HttpUrl has already parsed IPv6 literals. Never resolve a hostname on the UI thread.
    if (':' in host) return InetAddress.getByName(host).isLocalHub()
    if (host.any { it.isLetter() }) return '.' !in host || host.endsWith(".local") ||
        host.endsWith(".lan") || host.endsWith(".home.arpa") || host.endsWith(".ts.net")
    val parts = host.split('.')
    if (parts.size != 4) return false
    val bytes = ByteArray(4) { i ->
        parts[i].toIntOrNull()?.takeIf { it in 0..255 }?.toByte() ?: return false
    }
    return InetAddress.getByAddress(bytes).isLocalHub()
}

// Check the actual routes on every new HTTP connection, including SSE reconnects.
internal object LocalDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        Dns.SYSTEM.lookup(hostname).filter { it.isLocalHub() }.ifEmpty { throw UnknownHostException(hostname) }
}

internal val baseHttp = OkHttpClient.Builder()
    .followRedirects(false).followSslRedirects(false)
    .callTimeout(15, TimeUnit.SECONDS).build()
internal val localHttp = baseHttp.newBuilder().proxy(Proxy.NO_PROXY).dns(LocalDns).build()

class Hub(val url: HttpUrl, val token: String, internal val relay: RelayTunnel? = null) {
    val isRelayed get() = relay != null
    private val http = if (url.isHttps) baseHttp else localHttp
    // Let reads replace a stale pooled connection. Never replay a decision or sign-in.
    private val posts = http.newBuilder().retryOnConnectionFailure(false).build()
    private val stream = EventSources.createFactory(http.newBuilder()
        .callTimeout(0, TimeUnit.SECONDS).readTimeout(55, TimeUnit.SECONDS).build())
    private val known = mutableMapOf<String, Session>()
    private val models = mutableMapOf<String, SessionModel>()
    private var turns = emptyMap<String, Turn>()
    private val catalogs = linkedMapOf<String, Map<String, CatalogModel>>()
    private val reads = Semaphore(3)
    private val stopping = mutableMapOf<String, Long>()
    private val prompted = mutableMapOf<String, String>()
    private val queued = mutableMapOf<String, Pair<Long, String>>()
    private val replied = mutableSetOf<String>()
    private var extraQuestions = emptyList<Ask>()
    private val pages = mutableMapOf<Ask, Ask>()
    private val checkedTurns = mutableMapOf<String, Long>()
    private val userTurns = linkedMapOf<Pair<String, String>, Boolean>()
    private val turnTestsFailed = linkedMapOf<Pair<String, String>, Boolean>()
    private val leadQuestions = mutableMapOf<String, Set<String>>()
    private val askedThisTurn = mutableSetOf<String>()
    private val permissionHolds = mutableMapOf<String, SafetyHold>()
    private var recentOverview: List<ListedSession>? = null
    private val nodes = mutableMapOf<String, String>()
    private val machineMarks = mutableMapOf<String, MachineMark>()
    private val activeWorkflows = linkedMapOf<String, WorkflowRun>()
    private var localName: String? = null

    fun close() {
        relay?.close()
    }

    private fun request(path: String, query: List<Pair<String, String>> = emptyList()) = Request.Builder()
        .url(url.newBuilder().addPathSegments(path).apply {
            query.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build())
        .apply { if (token.isNotEmpty()) header("Authorization", "Bearer $token") }

    private fun encodedQuery(query: List<Pair<String, String>>): String {
        if (query.isEmpty()) return ""
        return url.newBuilder().apply {
            query.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build().encodedQuery.orEmpty()
    }

    private fun authHeaders(): Map<String, String> =
        if (token.isNotEmpty()) mapOf("authorization" to "Bearer $token") else emptyMap()

    private suspend fun json(path: String, body: JsonObject? = null, directory: String? = null,
                             query: List<Pair<String, String>> = emptyList(), discard: Boolean = false): JsonObject {
        val tunnel = relay
        if (tunnel != null) {
            val headers = mutableMapOf("accept" to "application/json")
            if (token.isNotEmpty()) headers["authorization"] = "Bearer $token"
            if (path.endsWith("/message")) headers["x-openchamber-part-shells"] = "v1"
            if (directory != null) headers["x-opencode-directory"] = URLEncoder.encode(directory, "UTF-8").replace("+", "%20")
            val payload = body?.toString()?.toByteArray(Charsets.UTF_8)
            if (payload != null) headers["content-type"] = "application/json"
            val response = tunnel.request(
                method = if (body == null) "GET" else "POST",
                path = "/" + path.trimStart('/'),
                query = encodedQuery(query),
                headers = headers,
                body = payload,
            )
            if (response.status !in 200..299) throw HttpFailure(response.status)
            if (discard) {
                if (response.headers["content-type"]?.contains("html", ignoreCase = true) == true) throw IOException()
                return JsonObject()
            }
            return JsonParser.parseString(String(response.body, Charsets.UTF_8)).asJsonObject
        }
        val builder = request(path, query).header("Accept", "application/json")
        if (path.endsWith("/message")) builder.header("x-openchamber-part-shells", "v1")
        if (directory != null) builder.header("x-opencode-directory", URLEncoder.encode(directory, "UTF-8").replace("+", "%20"))
        if (body != null) builder.post(object : RequestBody() {
            private val bytes = body.toString().toByteArray()
            override fun contentType() = "application/json".toMediaType()
            override fun contentLength() = bytes.size.toLong()
            // retryOnConnectionFailure alone still replays a 503 with Retry-After: 0.
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
        })
        val call = (if (body == null) http else posts).newCall(builder.build())
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) {
                    continuation.resumeWith(runCatching {
                        response.use {
                            if (!it.isSuccessful) throw HttpFailure(it.code)
                            if (discard) {
                                if (it.body?.contentType()?.subtype == "html") throw IOException()
                                return@use JsonObject()
                            }
                            JsonParser.parseReader(requireNotNull(it.body).charStream()).asJsonObject
                        }
                    })
                }
            })
        }
    }

    suspend fun login(password: String): Hub {
        val reply = json("auth/session", JsonObject().apply {
            addProperty("password", password)
            addProperty("trustDevice", true)
            addProperty("issueClientToken", true)
            addProperty("clientLabel", "OpenChamber Island")
            addProperty("clientKind", "android")
        })
        return Hub(url, requireNotNull(reply.text("clientToken")), relay)
    }

    fun events(): Flow<Update> {
        val tunnel = relay
        if (tunnel != null) {
            return flow {
                tunnel.sse("/api/notifications/stream", "", authHeaders()).collect { data ->
                    parseEvent(data)?.let { emit(it) }
                }
            }
        }
        return callbackFlow {
            val source = stream.newEventSource(request("api/notifications/stream").build(), object : EventSourceListener() {
                override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                    try {
                        parseEvent(data)?.let { if (trySend(it).isFailure) close(IOException()) }
                    } catch (e: Exception) {
                        close(e)
                    }
                }
                override fun onClosed(eventSource: EventSource) { close(IOException()) }
                override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                    close(if (response != null && !response.isSuccessful) HttpFailure(response.code) else t ?: IOException())
                }
            })
            awaitClose { source.cancel() }
        }
    }

    suspend fun status() = parseStatus(json("api/sessions/status"))

    internal companion object {
        suspend fun serverId(url: HttpUrl) = Hub(url, "").displayData("health")
            ?.text("serverId")?.takeIf(identifier::matches)
    }

    internal suspend fun tailscaleCandidate(): HttpUrl? =
        displayData("api/client-auth/connection/candidates")?.get("candidates")
            ?.takeIf { it.isJsonArray }?.asJsonArray?.firstNotNullOfOrNull {
                val candidate = it.takeIf { entry -> entry.isJsonObject }?.asJsonObject ?: return@firstNotNullOfOrNull null
                val address = candidate.text("url") ?: return@firstNotNullOfOrNull null
                if (candidate.text("type") != "lan") return@firstNotNullOfOrNull null
                runCatching { tailscaleAddress(address, url) }.getOrNull()
            }

    internal suspend fun relayCandidate(): RelayConfig? =
        displayData("api/client-auth/connection/candidates")?.get("candidates")
            ?.takeIf { it.isJsonArray }?.asJsonArray?.firstNotNullOfOrNull {
                val candidate = it.takeIf { entry -> entry.isJsonObject }?.asJsonObject ?: return@firstNotNullOfOrNull null
                if (candidate.text("type") != "relay") return@firstNotNullOfOrNull null
                RelayConfig.fromCandidate(candidate)
            }

    // Bound optional lookups and keep their failures out of the stream's connection state.
    private suspend fun displayData(path: String, directory: String? = null,
                                    query: List<Pair<String, String>> = emptyList()): JsonObject? = try {
        withTimeoutOrNull(1_500) { json(path, directory = directory, query = query) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun messages(session: Session, limit: Int, cursor: String? = null) =
        displayData("api/session/${session.id}/message", session.directory, listOf(
            (if (cursor == null) "order" to "desc" else "cursor" to cursor), "limit" to limit.toString()))

    internal suspend fun catalog(directory: String): Map<String, CatalogModel> {
        if (directory.isBlank()) return emptyMap()
        catalogs[directory]?.let { return it }
        val data = reads.withPermit { displayData("api/model", directory) } ?: return emptyMap()
        val catalog = buildMap {
            for (entry in data["data"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyMap()) {
                val model = entry.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val provider = model.text("providerID") ?: continue
                val id = model.text("id") ?: continue
                put("$provider/$id", CatalogModel(model.text("name") ?: id, model.obj("limit")?.number("context")))
            }
        }
        if (catalogs.size >= 8) catalogs.remove(catalogs.keys.first())
        catalogs[directory] = catalog
        return catalog
    }

    internal suspend fun quotaScopes(): List<QuotaScope> {
        if (localName == null) {
            localName = displayData("api/client-auth/connection/candidates")?.text("label")
                ?.removeSuffix(".local")?.takeIf { it.isNotBlank() } ?: url.host
        }
        if (machineMarks.isEmpty()) refreshNodes()
        val remote = machineMarks.values
            .map { it.toStatus() }
            .filterNot { it.isUnheard }
            .sortedBy { it.name.lowercase() }
            .map { QuotaScope(it.name, MachinePath.settings(it.id)) }
        val hubLabel = if (remote.isEmpty()) null else localName ?: url.host
        return listOf(QuotaScope(hubLabel, null)) + remote
    }

    internal suspend fun quotaProviders(directory: String? = null): List<String>? {
        val providers = displayData("api/quota/providers", directory = directory)
            ?.get("providers")?.takeIf { it.isJsonArray } ?: return null
        return providers.asJsonArray.mapNotNull {
            when {
                it.isJsonPrimitive && it.asJsonPrimitive.isString -> it.asString
                it.isJsonObject -> it.asJsonObject.text("id") ?: it.asJsonObject.text("providerId")
                else -> null
            }?.takeIf(identifier::matches)
        }.distinct().filterNot { it == "github-copilot-addon" }
    }

    internal suspend fun quota(id: String, directory: String? = null, machine: String? = null): Quota {
        require(identifier.matches(id))
        val data = reads.withPermit { displayData("api/quota/$id", directory = directory) }
        return data?.quota(id, machine = machine, directory = directory)
            ?: Quota(id, emptyList(), providerId = id, machine = machine, directory = directory)
    }

    private suspend fun recentSessions() = displayData("api/session", query = listOf("limit" to "200"))

    internal suspend fun overview() = recentSessions()?.let(::listedSessions).orEmpty()

    internal suspend fun completed(since: Long, until: Long): List<Completion> = coroutineScope {
        completions(recentOverview ?: overview(), since, until).map { item ->
            async {
                if (!item.isUpdate) return@async item
                // Autonomous lead wakes stay out of the unlock recap unless they failed.
                val target = Session(item.id, item.title, item.directory, "", isLead = true)
                if (turnFromUser(target) == true) item else null
            }
        }.mapNotNull { it.await() }
    }

    internal suspend fun turnFromUser(session: Session, messageId: String? = null): Boolean? {
        if (session.directory.isBlank()) return false
        var cursor: String? = null
        var matched = messageId == null
        var began = false
        repeat(4) {
            val page = reads.withPermit { messages(session, 50, cursor) } ?: return null
            val data = runCatching { page.objects("data") }.getOrNull() ?: return null
            for (message in data) {
                val type = message.text("type") ?: return null
                if (!matched) {
                    if (type == "assistant" && message.text("id") == messageId) {
                        matched = true
                        began = true
                    }
                    continue
                }
                when (type) {
                    "assistant" -> began = true
                    "user" -> if (began) return true
                    "synthetic" -> if (began && isUserSynthetic(message.obj("metadata"))) return true
                    "idle" -> if (began) return false
                }
            }
            cursor = page.obj("cursor")?.text("next") ?: return false
        }
        return false
    }

    private suspend fun isUserTurn(session: Session, messageId: String?): Boolean {
        val key = messageId?.let { session.id to it }
        if (key != null) userTurns[key]?.let { return it }
        val result = turnFromUser(session, messageId) ?: return false
        if (key != null) {
            if (userTurns.size >= 64) userTurns.remove(userTurns.keys.first())
            userTurns[key] = result
        }
        return result
    }

    internal suspend fun progress(session: Session, turn: Turn, observed: () -> Long): Progress? {
        val page = reads.withPermit { messages(session, 1) } ?: return null
        return runCatching { progress(page.objects("data").first(), turn, observed()) }.getOrNull()
    }

    private suspend fun promptFor(session: Session, messageId: String): Pair<String, Boolean>? {
        var cursor: String? = null
        var matched = false
        val turnCalls = mutableListOf<FinishedTool>()
        repeat(4) {
            val page = messages(session, 50, cursor) ?: return null
            for (message in page.objects("data")) {
                val type = message.text("type") ?: return null
                if (!matched) {
                    if (type == "assistant" && message.text("id") == messageId) {
                        matched = true
                        turnCalls.addAll(0, finishedTools(message))
                    }
                    continue
                }
                // An older notification must never inherit another turn's diff.
                if (type == "idle") return null
                if (type == "assistant") turnCalls.addAll(0, finishedTools(message))
                if (type == "user") {
                    val promptId = message.text("id")?.takeIf(identifier::matches) ?: return null
                    return promptId to testsFailedInCalls(turnCalls)
                }
            }
            cursor = page.getAsJsonObject("cursor")?.text("next") ?: return null
        }
        return null
    }

    suspend fun changes(session: Session, notice: ResultNotice): List<FileChange>? {
        val id = notice.messageId ?: return null
        if (notice.session != session.id || session.directory.isBlank()) return null
        return try {
            val (prompt, failedTests) = withTimeoutOrNull(1_500) { promptFor(session, id) } ?: return null
            val cacheKey = session.id to id
            if (turnTestsFailed.size >= 64) turnTestsFailed.remove(turnTestsFailed.keys.first())
            turnTestsFailed[cacheKey] = failedTests || testsFailedInCalls(emptyList(), notice.message.takeIf { notice.failed })
            val reply = displayData("api/session/${session.id}/diff", session.directory,
                listOf("from" to prompt, "context" to "0")) ?: return null
            if (!reply.has("data")) return null
            reply.objects("data").map {
                FileChange(it.text("file") ?: return null,
                    it.number("additions")?.takeIf { n -> n in 0..Int.MAX_VALUE }?.toInt() ?: return null,
                    it.number("deletions")?.takeIf { n -> n in 0..Int.MAX_VALUE }?.toInt() ?: return null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    internal fun testsFailed(session: Session, notice: ResultNotice): Boolean {
        val id = notice.messageId
        if (id != null) {
            turnTestsFailed[session.id to id]?.let { return it }
        }
        return notice.failed && testsFailedInCalls(emptyList(), notice.message)
    }

    internal fun notePermissionHold(event: PermissionHoldEvent) {
        permissionHolds[event.permissionId] = event.reason
    }

    internal fun noteWorkflowRun(run: WorkflowRun): NewsNotice? {
        val previous = activeWorkflows[run.id]
        return if (run.isActive) {
            activeWorkflows[run.id] = run
            null
        } else {
            activeWorkflows.remove(run.id)
            if (previous != null || run.state == WorkflowState.COMPLETED || run.state == WorkflowState.FAILED) {
                parseWorkflowNews(run)
            } else null
        }
    }

    // The notification SSE carries status only. The extra socket belongs to the visible list.
    internal fun tools(
        sessions: List<Session>,
        onProgress: (ProgressEvent) -> Unit = {},
        onLoopChange: (String, LoopDetail?) -> Unit = { _, _ -> },
    ) = callbackFlow {
        val ids = sessions.map { it.id }.toSet()
        val deltas = mutableMapOf<String, Long>()
        val calls = mutableMapOf<String, List<Tool>>()
        val details = mutableMapOf<String, String>()
        val finished = mutableMapOf<String, MutableList<FinishedTool>>()
        val loopState = mutableMapOf<String, LoopDetail?>()

        fun checkLoop(sessionId: String) {
            val detail = repeatedFailure(finished[sessionId].orEmpty())
            if (loopState[sessionId] != detail) {
                loopState[sessionId] = detail
                launch { onLoopChange(sessionId, detail) }
            }
        }

        fun update(id: String, event: ToolEvent? = null, initial: List<Tool> = emptyList(), initialFinished: List<FinishedTool> = emptyList()) {
            synchronized(calls) {
                // A tool can finish while its initial message is still in flight.
                if (event == null && id in calls) return
                if (event == null) {
                    calls[id] = initial
                    finished[id] = initialFinished.toMutableList()
                    checkLoop(id)
                } else {
                    val active = calls[id].orEmpty()
                    if (!event.ended) {
                        val name = event.name ?: active.find { it.id == event.id }?.name
                        if (name != null) toolDetail(name, event.input)?.let { details[event.id] = it }
                    } else {
                        val existing = active.find { it.id == event.id }
                        val built = existing ?: event.name?.let { tool(event.id, it, event.input) }
                        val rawDetail = details.remove(event.id) ?: built?.let { toolDetail(it.name, event.input) }
                        if (built != null) {
                            val list = finished.getOrPut(id) { mutableListOf() }
                            list.add(FinishedTool(built.name, built.target, rawDetail, event.failed))
                            if (list.size > 32) list.removeAt(0)
                            checkLoop(id)
                        }
                    }
                    calls[id] = active.applyEvent(event)
                }
                trySend(calls.mapValues { it.value.lastOrNull() })
            }
        }

        fun handleFrame(text: String) {
            val event = runCatching { progressEvent(text) }.getOrNull() ?: return
            if (event.permissionHold != null || event.workflowRun != null || event.news != null) {
                event.permissionHold?.let(::notePermissionHold)
                launch { onProgress(event) }
                return
            }
            if (event.session !in ids) return
            if (event.delta) {
                val now = System.currentTimeMillis()
                if (now - (deltas[event.session] ?: 0) < 1_000) return
                deltas[event.session] = now
            }
            event.tool?.let { update(it.session, it) }
            launch {
                event.model?.let { models[event.session] = it }
                onProgress(event)
            }
        }

        fun seedInitial() {
            for (session in sessions.take(6)) launch {
                val last = messages(session, 1)?.objects("data")?.firstOrNull() ?: return@launch
                update(session.id, initial = runningTools(last), initialFinished = finishedTools(last))
            }
        }

        val ticket = withTimeoutOrNull(1_500) { json("auth/url-token", JsonObject()).text("token") }
            ?: throw IOException()
        val tunnel = relay
        if (tunnel != null) {
            seedInitial()
            val collector = launch {
                try {
                    tunnel.webSocket("/api/global/event/ws", "oc_url_token=${URLEncoder.encode(ticket, "UTF-8")}")
                        .collect { handleFrame(it) }
                    close()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    close(e)
                }
            }
            awaitClose { collector.cancel() }
        } else {
            val request = request("api/global/event/ws", listOf("oc_url_token" to ticket))
                .removeHeader("Authorization")
                .header("Origin", url.newBuilder().encodedPath("/").build().toString().removeSuffix("/")).build()
            val socket = http.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { seedInitial() }
                override fun onMessage(webSocket: WebSocket, text: String) { handleFrame(text) }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { close() }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { close(t) }
            })
            awaitClose { socket.cancel() }
        }
    }

    suspend fun resultText(session: Session, notice: ResultNotice): String {
        val id = notice.messageId ?: return notice.message
        if (session.id != notice.session || session.directory.isBlank() || '\n' in notice.message) return notice.message
        val data = displayData("api/session/${session.id}/message/$id", session.directory)?.get("data")
            ?.takeIf { it.isJsonObject }?.asJsonObject ?: return notice.message
        if (data.text("id") != id || data.text("type") != "assistant") return notice.message
        val content = data["content"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return notice.message
        val text = buildString {
            for (part in content) {
                if (!part.isJsonObject || part.asJsonObject.text("type") != "text") continue
                val value = part.asJsonObject.text("text") ?: continue
                if (isNotEmpty()) append('\n')
                append(value.take(4000 - length))
                if (length == 4000) break
            }
        }
        return restoreLineBreaks(notice.message, text)
    }

    private suspend fun refreshNodes() {
        val list = displayData("api/openchamber/nodes")?.objects("nodes") ?: return
        for (machine in list) {
            val mark = parseMachineMark(machine) ?: continue
            if (mark.name.isNotBlank() && mark.name != mark.id) nodes[mark.id] = mark.name
            val existing = machineMarks[mark.id]
            machineMarks[mark.id] = mark.adding(existing)
        }
    }

    private fun updateNodesFromListing(listing: JsonObject?) {
        val list = listing?.get("nodes")?.takeIf { it.isJsonArray }?.asJsonArray ?: return
        val seen = mutableSetOf<String>()
        for (entry in list) {
            val obj = entry.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val mark = parseMachineMark(obj) ?: continue
            seen.add(mark.id)
            if (mark.name.isNotBlank() && mark.name != mark.id) nodes[mark.id] = mark.name
            machineMarks[mark.id] = mark.adding(machineMarks[mark.id])
        }
        if (seen.isNotEmpty()) machineMarks.keys.retainAll(seen)
    }

    private fun checkMachineReachable(directory: String) {
        val nodeId = MachinePath.nodeId(directory) ?: return
        val status = machineMarks[nodeId]?.toStatus() ?: return
        if (status.isUnheard) throw MachineUnheard(status.name, status.reach)
    }

    private suspend fun session(id: String, withModel: Boolean = false, record: JsonObject? = null): Session? {
        val data = record ?: sessionData(id) ?: return null
        if (data.text("id") != id || data.archived()) return null
        if (withModel) data.sessionModel()?.let { models[id] = it }
        val dir = data.directory()
        val node = if (dir.startsWith("/nodes/")) dir.removePrefix("/nodes/").substringBefore('/') else null
        if (node == null && localName == null) {
            localName = displayData("api/client-auth/connection/candidates")?.text("label")
                ?.removeSuffix(".local")?.takeIf { it.isNotBlank() } ?: url.host
        }
        if (node != null && node !in nodes) refreshNodes()
        val machineName = if (node == null) localName ?: url.host
            else machineMarks[node]?.name?.takeIf { it != node } ?: nodes[node] ?: url.host
        return Session(
            id = id,
            title = data.sessionTitle(recentOverview),
            directory = dir,
            machine = machineName,
            parent = data.parentId(),
            workDone = data.workDone(),
            isLead = data.isLead(),
            owned = data.isOwnedKind(),
            scheduled = data.isScheduled(),
        )
    }

    private suspend fun sessionData(id: String) = try {
        json("api/session/$id").obj("data")
    } catch (e: HttpFailure) {
        if (e.code == 404 || e.code == 410) null else throw e
    }

    private suspend fun later(): List<Ask>? {
        val data = displayData("api/openchamber/render/later") ?: return null
        return runCatching {
            data.objects("pages").mapNotNull { entry ->
                if (entry.text("status") != "open") return@mapNotNull null
                val id = entry.text("callID")?.takeIf(identifier::matches) ?: return@mapNotNull null
                val session = entry.text("sessionID")?.takeIf(identifier::matches) ?: return@mapNotNull null
                Ask(session, id, "later", "OpenChamber", source = entry)
            }
        }.getOrNull()
    }

    private suspend fun loadPage(session: Session, ask: Ask): Ask? {
        if (session.directory.isBlank()) return null
        val runId = workflowPage.matchEntire(ask.id)?.groupValues?.get(1)
        if (runId != null) {
            val data = displayData("api/openchamber/workflows", session.directory, listOf("sessionId" to session.id))
            return runCatching {
                val run = data?.objects("runs")?.singleOrNull { it.text("id") == runId } ?: return null
                ask.workflow(run, session.directory)
            }.getOrNull()
        }
        var cursor: String? = null
        repeat(if (ask.kind == "later") 4 else 1) {
            val page = messages(session, 50, cursor) ?: return null
            val items = runCatching { page.objects("data") }.getOrNull() ?: return null
            ask.rendered(items)?.let { return it }
            cursor = page.obj("cursor")?.text("next") ?: return null
        }
        return null
    }

    private data class WorkflowScan(val questions: List<Ask>, val runs: List<WorkflowRun>)

    private suspend fun scanWorkflows(directories: List<String>): WorkflowScan? {
        if (directories.isEmpty()) return WorkflowScan(emptyList(), emptyList())
        val data = displayData("api/openchamber/workflows", query = directories.take(100).map { "directory" to it })
            ?: return null
        return runCatching {
            val rawRuns = data.objects("runs").filter { it.directory() in directories }
            val questions = rawRuns.flatMap { it.standaloneQuestions() }
            val parsed = rawRuns.mapNotNull { parseWorkflowRun(it, localName ?: url.host) }
            WorkflowScan(questions, parsed)
        }.getOrNull()
    }

    private suspend fun discover(
        workflowDirectory: String?,
        state: Status,
        notice: ResultNotice?,
        onWorkflowNews: (NewsNotice) -> Unit = {},
    ) = coroutineScope {
        val deferred = async { later() }
        val listing = recentSessions()
        val hasListingNodes = listing?.get("nodes")?.isJsonArray == true
        updateNodesFromListing(listing)
        val nodeDetails = if (hasListingNodes) async { refreshNodes() } else null
        val rows = runCatching { listing?.objects("data") }.getOrNull()
        val records = rows.orEmpty().associateBy { it.text("id") }
        recentOverview = listing?.let(::listedSessions)
        val directories = (listOfNotNull(workflowDirectory) +
            extraQuestions.filter { it.kind in listOf("workflow", "workflow-approval") }.map { it.source.directory() } +
            activeWorkflows.values.map { it.directory } +
            rows.orEmpty().map { it.directory() }).filter { it.isNotBlank() && !it.startsWith("/nodes/") }.distinct()
        val workflows = async { scanWorkflows(directories) }
        // A ready notice may have arrived while the screen was off. Only inspect recent idle turns.
        val idle = state.idle - state.ids
        val latest = rows.orEmpty().filter { it.text("id") in idle && it.acceptsChatAnswer() &&
            it.text("outcome") == "succeeded" && it.obj("time")?.number("idle") != null }
            .sortedByDescending { it.obj("time")?.number("idle") }.take(3).associateBy { it.text("id")!! }
        val activeCards = extraQuestions.filter { it.kind == "inline" && it.session in idle }.associateBy { it.session }
        checkedTurns.keys.retainAll(latest.keys)
        val ready = notice?.takeIf { !it.failed && it.session in idle }
        val cards = (latest.keys + activeCards.keys + listOfNotNull(ready?.session)).map { id ->
            async {
                val row = records[id]
                    ?: displayData("api/session/$id")?.obj("data")?.takeIf { it.text("id") == id } ?: return@async null
                if (!row.acceptsChatAnswer() || row.directory().isBlank()) return@async null
                val at = row.obj("time")?.number("idle")
                val previous = activeCards[id]
                if (at != null && checkedTurns[id] == at) return@async null
                val target = Session(id, id, row.directory(), "")
                val tail = reads.withPermit { messages(target, 2) } ?: return@async previous
                val messages = runCatching { tail.objects("data") }.getOrNull() ?: return@async previous
                val ask = inlineAsk(id, messages)
                if (at != null && ask == null && messages.firstOrNull()?.text("type") == "idle") checkedTurns[id] = at
                ask
            }
        }
        nodeDetails?.await()
        val open = deferred.await()
        val scan = workflows.await()
        val inline = cards.mapNotNull { it.await() }
        val previous = extraQuestions
        val workflowApprovals = if (scan != null) {
            val previousActive = activeWorkflows.toMap()
            activeWorkflows.clear()
            for (run in scan.runs) {
                if (run.isActive) {
                    activeWorkflows[run.id] = run
                } else if (run.id in previousActive) {
                    parseWorkflowNews(run)?.let(onWorkflowNews)
                }
            }
            scan.runs.mapNotNull { it.approvalAsk() }
        } else {
            previous.filter { it.kind == "workflow-approval" }
        }
        extraQuestions = (rows?.mapNotNull(::leadAsk) ?: previous.filter { it.kind == "lead" }) +
            (open ?: previous.filter { it.kind == "later" }) +
            (scan?.questions ?: previous.filter { it.kind == "workflow" }) +
            workflowApprovals + inline
        records
    }

    suspend fun board(
        notice: ResultNotice?,
        history: List<ResultNotice> = emptyList(),
        pin: String? = null,
        refreshQuestions: Boolean = false,
        workflowDirectory: String? = null,
        arrived: List<ResultNotice> = emptyList(),
        onWorkflowNews: (NewsNotice) -> Unit = {},
        onNotices: (ResultNotice?, List<ResultNotice>, Boolean) -> Unit = { _, _, _ -> },
    ): Board {
        val state = status()
        val ready = arrived.lastOrNull { !it.failed } ?: notice
        val records = if (refreshQuestions) discover(workflowDirectory, state, ready, onWorkflowNews) else emptyMap()
        val active = state.ids
        extraQuestions = extraQuestions.filter {
            when (it.kind) {
                "inline" -> it.session in state.idle && it.session !in active
                "later", "lead" -> state.tracks(it.session)
                else -> true
            }
        }
        val statePending = state.pending.map { ask ->
            if (ask.kind == "permission" && ask.holdReason == null) {
                val hold = permissionHolds[ask.id]
                if (hold != null) ask.copy(permissions = emptyList(), holdReason = hold) else ask
            } else ask
        }
        permissionHolds.keys.retainAll(statePending.filter { it.kind == "permission" }.map { it.id }.toSet())
        val requests = (statePending + extraQuestions).distinct()
        val offset = state.serverTime?.minus(System.currentTimeMillis()) ?: 0L
        val pinned = pin?.takeIf(identifier::matches)
        val allIds = requests.map { it.session }.toSet() + state.running.keys +
            listOfNotNull(notice?.session, pinned) + history.map { it.session } + arrived.map { it.session }
        prompted.keys.retainAll(allIds)
        queued.keys.retainAll(state.running.keys)
        for ((id, turn) in state.running) {
            val previous = turns[id]
            if (previous == null || (turn.startedAt != null && previous.startedAt != turn.startedAt)) {
                askedThisTurn.remove(id)
                if (turn.startedAt != null && previous?.startedAt != turn.startedAt) known.remove(id)
            }
        }
        turns = state.running
        models.keys.retainAll(known.keys)
        stopping.keys.retainAll(state.running.keys)
        suspend fun lookup(id: String): Session? {
            if (id.startsWith("workflow-run:")) {
                val info = requests.first { it.session == id }.source
                return Session(id, info.text("name") ?: id.removePrefix("workflow-run:"), info.directory(), localName ?: url.host)
            }
            val cached = known[id]
            if (!refreshQuestions && cached != null) return cached
            val row = records[id]
            if (row?.archived() == true) return null
            val data = try {
                if (cached != null && row != null) row else sessionData(id) ?: return null
            } catch (_: IOException) {
                row ?: return cached ?: if (id in active) Session(id, "OpenChamber", "", url.host) else null
            }
            return session(id, withModel = true, record = data)
        }
        val resolved = allIds.mapNotNull { lookup(it) }.associateBy { it.id }
        known.clear()
        known.putAll(resolved.filterValues { !it.standalone && it.directory.isNotBlank() })
        models.keys.retainAll(resolved.keys)
        val available = requests.filter {
            val target = resolved[it.session] ?: return@filter false
            !target.workDone || it.kind !in listOf("later", "lead", "inline")
        }
        if (refreshQuestions) pages.clear() else pages.keys.retainAll(requests.toSet())
        val pending = coroutineScope {
            val unresolved = available.filter { (it.kind == "page" || it.kind == "later") && it !in pages }
            val details = unresolved.associateWith { ask ->
                async {
                    val target = resolved.getValue(ask.session)
                    reads.withPermit { loadPage(target, ask) } ?: ask
                }
            }
            for ((ask, detail) in details) pages[ask] = detail.await()
            // An open entry can outlive its session. Only the original render call confirms it.
            available.map { pages[it] ?: it }.filterNot { it.kind == "later" && it.fields.isEmpty() }
        }
        if (refreshQuestions) {
            fun leadKeys(ask: Ask?) = ask?.fields?.map { "${it.key}@${it.revision}" }?.toSet().orEmpty()
            for ((id, session) in resolved) {
                if (!session.isLead) {
                    leadQuestions.remove(id)
                    askedThisTurn.remove(id)
                }
            }
            val leadIds = resolved.values.filter { it.isLead }.map { it.id }.toSet() +
                records.values.filter { it.isLead() && !it.archived() }.mapNotNull { it.text("id") }
            for (id in leadIds) {
                val current = if (id in resolved) leadKeys(pending.firstOrNull { it.session == id && it.kind == "lead" })
                    else leadKeys(records[id]?.let(::leadAsk))
                val previous = leadQuestions[id]
                val notifiedNow = arrived.any { it.session == id } || notice?.session == id
                if (previous != null && (current - previous).isNotEmpty()) askedThisTurn.add(id)
                else if (previous == null && current.isNotEmpty() && notifiedNow) askedThisTurn.add(id)
                leadQuestions[id] = current
            }
        }
        suspend fun accepts(session: Session, candidate: ResultNotice): Boolean {
            if (session.isOwned) return false
            if (candidate.failed || !session.isLead) return true
            if (session.id in askedThisTurn) return false
            return isUserTurn(session, candidate.messageId)
        }
        var activeNotice = notice
        var activeHistory = history
        var notified = false
        for (item in arrived) {
            val target = resolved[item.session] ?: continue
            if (accepts(target, item)) {
                activeHistory = activeHistory.record(item)
                activeNotice = item
                notified = true
            } else {
                activeHistory = activeHistory.filterNot { it.session == item.session }
                if (activeNotice?.session == item.session) activeNotice = null
            }
            if (item.session !in state.running) askedThisTurn.remove(item.session)
        }
        if (activeNotice != null) {
            val target = resolved[activeNotice.session]
            if (target != null && !accepts(target, activeNotice)) activeNotice = null
        }
        activeHistory = activeHistory.filter { item ->
            val target = resolved[item.session] ?: return@filter true
            accepts(target, item)
        }
        for (id in askedThisTurn.toList()) {
            if (id !in state.running) askedThisTurn.remove(id)
        }
        onNotices(activeNotice, activeHistory, notified)
        // A temporary failure reading a page must not unlock a second submission.
        replied.retainAll((requests + pending).map { it.key }.toSet())
        val working = pending.map { it.session }.toSet() + state.running.keys
        val result = activeNotice?.takeIf { it.session in resolved && it.session !in working }
        val visible = working + listOfNotNull(result?.session)
        val sessions = visible.mapNotNull { resolved[it] }
        val recent = activeHistory.mapNotNull { entry -> resolved[entry.session]?.let { Finished(it, entry) } }
        val fixed = pinned?.let { resolved[it] }
        val runningWorkflows = activeWorkflows.values
            .filter { it.state == WorkflowState.RUNNING || it.state == WorkflowState.WAITING }
            .sortedBy { it.name.lowercase() }
        val visibleNodes = (sessions + recent.map { it.session } + listOfNotNull(fixed))
            .mapNotNull { it.nodeId }.toSet()
        val statuses = machineMarks.filter { (id, mark) -> mark.reachKnown && id in visibleNodes }
            .mapValues { it.value.toStatus() }
        return Board(
            sessions = sessions,
            pending = pending,
            result = result,
            turns = state.running.filterKeys { it in resolved },
            clockOffset = offset,
            recent = recent,
            pinned = fixed,
            models = models.mapValues { (id, model) -> model.copy(tokens = state.context[id]) },
            machines = statuses,
            workflows = runningWorkflows,
        )
    }

    internal suspend fun prompt(target: Finished, text: String, stillActive: () -> Boolean) {
        val (session, notice) = target
        val id = session.id
        val messageId = notice.messageId ?: throw TurnChanged()
        require(text.isNotBlank() && text.length <= 500)
        checkMachineReachable(session.directory)
        if (!target.canPrompt || !stillActive() || prompted[id] == messageId || session(id) != session)
            throw TurnChanged()
        val state = status()
        if (id !in state.idle || id in state.ids) throw TurnChanged()
        // The latest turn must still end at the exact reply the user read.
        val tail = messages(session, 2)?.objects("data") ?: throw TurnChanged()
        if (tail.size != 2 || tail[0].text("type") != "idle" ||
            tail[1].text("type") != "assistant" || tail[1].text("id") != messageId ||
            !stillActive() || prompted[id] == messageId) throw TurnChanged()
        checkMachineReachable(session.directory)
        prompted[id] = messageId
        json("api/session/$id/prompt", JsonObject().apply { addProperty("text", text.trim()) },
            session.directory, discard = true)
    }

    internal suspend fun queue(session: Session, startedAt: Long, text: String, stillActive: () -> Boolean) {
        val id = session.id
        val trimmed = text.trim()
        require(trimmed.isNotBlank() && text.length <= 500)
        checkMachineReachable(session.directory)
        if (startedAt <= 0 || !identifier.matches(id) || session.directory.isBlank() ||
            !stillActive() || queued[id] == (startedAt to trimmed) || session(id) != session) throw TurnChanged()
        val state = status()
        if (state.running[id]?.startedAt != startedAt || !stillActive() || queued[id] == (startedAt to trimmed))
            throw TurnChanged()
        checkMachineReachable(session.directory)
        queued[id] = startedAt to trimmed
        json("api/session/$id/prompt", JsonObject().apply {
            addProperty("text", trimmed)
            addProperty("delivery", "queue")
        }, session.directory, discard = true)
    }

    suspend fun interrupt(session: Session, startedAt: Long, stillActive: () -> Boolean) {
        val id = session.id
        checkMachineReachable(session.directory)
        if (startedAt <= 0 || !identifier.matches(id) || session.directory.isBlank() ||
            !stillActive() || stopping[id] == startedAt || session(id) != session) throw TurnChanged()
        val state = status()
        if (state.running[id]?.startedAt != startedAt || state.pending.any { it.session == id } ||
            !stillActive() || stopping[id] == startedAt) throw TurnChanged()
        checkMachineReachable(session.directory)
        stopping[id] = startedAt
        val result = json("api/session/$id/interrupt", JsonObject(), session.directory)
        val interrupted = requireNotNull(result["interrupted"])
        require(interrupted.isJsonPrimitive && interrupted.asJsonPrimitive.isBoolean)
        if (!interrupted.asBoolean) throw TurnChanged()
    }

    suspend fun reply(session: Session, ask: Ask, answers: Answers, stillActive: () -> Boolean) {
        val body = ask.answer(answers)
        val id = session.id
        checkMachineReachable(session.directory)
        if (id != ask.session || session.directory.isBlank() || ask.key in replied || !stillActive()) throw Changed()
        if (ask.kind == "workflow-approval") {
            val decision = answers.decision ?: throw Changed()
            if (!session.standalone) {
                if (!identifier.matches(id)) throw Changed()
                val data = sessionData(id) ?: throw Changed()
                if (session(id, record = data) != session) throw Changed()
            } else if (session.directory != ask.source.directory()) {
                throw Changed()
            }
            val runsData = if (session.standalone) {
                displayData("api/openchamber/workflows", query = listOf("directory" to session.directory))
            } else {
                displayData("api/openchamber/workflows", session.directory, listOf("sessionId" to id))
            } ?: throw Changed()
            val currentRun = runsData.objects("runs")
                .mapNotNull { parseWorkflowRun(it, session.machine) }
                .singleOrNull { it.id == ask.id && it.directory == session.directory && it.state == WorkflowState.AWAITING_APPROVAL }
                ?: throw Changed()
            if (currentRun.sessionKey != id || !stillActive() || !replied.add(ask.key)) throw Changed()
            checkMachineReachable(session.directory)
            json("api/openchamber/workflows/${ask.id}/$decision", body, session.directory, discard = true)
            extraQuestions = extraQuestions.filterNot { it.key == ask.key }
            activeWorkflows.remove(ask.id)
            return
        }
        val record = if (session.standalone) {
            if (ask.kind != "workflow" || session.directory != ask.source.directory() ||
                session.title != ask.source.text("name")) throw Changed()
            null
        } else {
            if (!identifier.matches(id)) throw Changed()
            val data = sessionData(id) ?: throw Changed()
            if (session(id, record = data) != session) throw Changed()
            data
        }
        val state = status()
        if (ask.kind in listOf("later", "lead") && (!state.tracks(id) || record?.workDone() == true)) throw Changed()
        val pending = state.pending.singleOrNull { it.session == id && it.id == ask.id &&
            it.kind == (if (ask.kind == "workflow") "page" else ask.kind) }
        val current = when (ask.kind) {
            "form", "permission" -> pending
            "workflow", "page" -> if (session.standalone)
                scanWorkflows(listOf(session.directory))?.questions?.singleOrNull { it.key == ask.key }
            else pending?.let { loadPage(session, it) }
            "later" -> later()?.singleOrNull { it.key == ask.key }?.let { loadPage(session, it) }
            "lead" -> record?.let(::leadAsk)
            "inline" -> if (id in state.idle && id !in state.ids && record?.acceptsChatAnswer() == true) messages(session, 2)?.let {
                inlineAsk(id, it.objects("data"))
            } else null
            else -> null
        }
        if (current != ask || !stillActive() || !replied.add(ask.key)) throw Changed()
        checkMachineReachable(session.directory)
        val path = when (ask.kind) {
            "page", "later" -> "api/openchamber/render/answer"
            "workflow" -> "api/openchamber/workflows/${ask.id.split(':').takeLast(2).first()}/answer"
            "inline", "lead" -> {
                // OpenChamber reads the input timestamp from the first 12 hex digits.
                val stamp = ((System.currentTimeMillis() shl 12) and 0xffffffffffffL).toString(16).padStart(12, '0')
                body.addProperty("id", "msg_$stamp" + UUID.randomUUID().toString().replace("-", "").take(14))
                "api/session/$id/synthetic"
            }
            else -> "api/session/$id/${ask.kind}/${ask.id}/reply"
        }
        suspend fun mark(change: String, keys: List<String>) =
            json("api/openchamber/control", JsonObject().apply {
                addProperty("action", "lead.answer")
                add("input", JsonObject().apply {
                    addProperty("sessionId", id)
                    add(change, keys.array())
                })
            }, session.directory)
        var marked = emptyList<String>()
        try {
            if (ask.kind == "lead") {
                val revisions = ask.fields.filter { it.value(answers.values[it.key] ?: ResponseField()) != null }
                    .map { "${it.key}@${it.revision}" }
                val saved = mark("add", revisions)
                if (saved.text("sessionId") != id) throw Changed()
                val confirmed = saved.getAsJsonArray("answered")?.map { it.string() }.orEmpty()
                marked = revisions.filter { it in confirmed }
                if (marked != revisions || !stillActive()) throw Changed()
            }
            json(path, body, session.directory, discard = true)
        } catch (e: Exception) {
            if (marked.isNotEmpty() && e !is CancellationException && stillActive()) mark("remove", marked)
            throw e
        }
        extraQuestions = extraQuestions.filterNot { it.key == ask.key }
    }
}

package io.github.josuegalre.island

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

class HttpFailure(val code: Int) : IOException("HTTP $code")
class Changed : Exception()

fun Exception.explanation() = when (this) {
    is Changed -> "La solicitud cambió o ya se respondió."
    is Incomplete -> "El hub sigue sincronizando."
    is HttpFailure -> if (code == 401 || code == 403) "Revisá el acceso al hub." else "El hub respondió HTTP $code."
    is IOException -> "Sin conexión con el hub."
    else -> "No se pudo verificar el estado."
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

private fun isLocalHost(host: String): Boolean {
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

private val baseHttp = OkHttpClient.Builder()
    .followRedirects(false).followSslRedirects(false)
    .callTimeout(15, TimeUnit.SECONDS).build()
private val localHttp = baseHttp.newBuilder().proxy(Proxy.NO_PROXY).dns(LocalDns).build()

class Hub(val url: HttpUrl, val token: String) {
    private val http = if (url.isHttps) baseHttp else localHttp
    // Let reads replace a stale pooled connection. Never replay a decision or sign-in.
    private val posts = http.newBuilder().retryOnConnectionFailure(false).build()
    private val stream = EventSources.createFactory(http.newBuilder()
        .callTimeout(0, TimeUnit.SECONDS).readTimeout(55, TimeUnit.SECONDS).build())
    private val known = mutableMapOf<String, Session>()
    private val nodes = mutableMapOf<String, String>()
    private var localName: String? = null

    private fun request(path: String) = Request.Builder()
        .url(url.newBuilder().addPathSegments(path).build())
        .apply { if (token.isNotEmpty()) header("Authorization", "Bearer $token") }

    private suspend fun json(path: String, body: JsonObject? = null, directory: String? = null): JsonObject {
        val builder = request(path).header("Accept", "application/json")
        if (directory != null) builder.header("x-opencode-directory", URLEncoder.encode(directory, "UTF-8").replace("+", "%20"))
        if (body != null) builder.post(body.toString().toRequestBody("application/json".toMediaType()))
        val call = (if (body == null) http else posts).newCall(builder.build())
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) {
                    continuation.resumeWith(runCatching {
                        response.use {
                            if (!it.isSuccessful) throw HttpFailure(it.code)
                            if (body != null && directory != null) return@use JsonObject()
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
        return Hub(url, requireNotNull(reply.text("clientToken")))
    }

    fun events() = callbackFlow {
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

    suspend fun status() = parseStatus(json("api/sessions/status"))

    // Bound optional lookups and keep their failures out of the stream's connection state.
    private suspend fun displayData(path: String, directory: String? = null): JsonObject? = try {
        withTimeoutOrNull(1_500) { json(path, directory = directory) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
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

    private suspend fun session(id: String): Session {
        val data = json("api/session/$id").getAsJsonObject("data")
        require(data.text("id") == id)
        val dir = data.getAsJsonObject("location")?.text("directory") ?: data.text("directory").orEmpty()
        val node = if (dir.startsWith("/nodes/")) dir.removePrefix("/nodes/").substringBefore('/') else null
        if (node == null && localName == null) {
            localName = displayData("api/client-auth/connection/candidates")?.text("label")
                ?.removeSuffix(".local")?.takeIf { it.isNotBlank() } ?: url.host
        }
        if (node != null && node !in nodes) {
            try {
                for (machine in json("api/openchamber/nodes").objects("nodes")) {
                    machine.text("id")?.let { nodes[it] = machine.text("name") ?: it }
                }
            } catch (_: IOException) {
                nodes[node] = node
            }
        }
        return Session(id, data.text("title") ?: id, dir, if (node == null) localName ?: url.host else nodes[node] ?: node)
    }

    suspend fun board(notice: ResultNotice?): Board {
        val state = status()
        val result = notice?.takeUnless { it.session in state.ids }
        val ids = state.ids + listOfNotNull(result?.session)
        known.keys.retainAll(ids)
        val sessions = ids.map { id ->
            known[id] ?: try {
                session(id).also { known[id] = it }
            } catch (_: IOException) {
                Session(id, id, "", "Sin identificar")
            }
        }
        return Board(sessions, state.pending, result)
    }

    suspend fun reply(session: Session, ask: Ask, value: String, stillActive: () -> Boolean) {
        val body = ask.answer(value)
        if (session.directory.isBlank() || session.id != ask.session ||
            session(session.id) != session || status().pending.singleOrNull { it.key == ask.key } != ask ||
            !stillActive()) throw Changed()
        json("api/session/${session.id}/${ask.kind}/${ask.id}/reply", body, session.directory)
    }
}

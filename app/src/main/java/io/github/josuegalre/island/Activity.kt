package io.github.josuegalre.island

import com.google.gson.JsonObject
import com.google.gson.JsonParser

internal fun JsonObject.text(key: String) = get(key)?.takeIf {
    it.isJsonPrimitive && it.asJsonPrimitive.isString
}?.asString?.takeIf { it.isNotBlank() }

internal fun JsonObject.objects(key: String) = getAsJsonArray(key)?.map { it.asJsonObject }.orEmpty()
internal fun JsonObject.obj(key: String) = get(key)?.takeIf { it.isJsonObject }?.asJsonObject
internal fun JsonObject.number(key: String) = get(key)?.takeIf {
    it.isJsonPrimitive && it.asJsonPrimitive.isNumber
}?.asString?.toLongOrNull()
internal val identifier = Regex("[a-zA-Z0-9_-]{1,160}")
private val unsafe = Regex("[\\p{Cc}\\p{Cf}]")
private val chatDirectory = Regex("""(?:^|/)openchamber/chats/(?:\d{4}-\d{2}-\d{2}/)?session-[\da-fA-F-]+$""")

internal fun projectName(directory: String): String {
    val path = directory.replace('\\', '/').trimEnd('/')
    return if (chatDirectory.containsMatchIn(path)) "Chats" else path.substringAfterLast('/')
}

data class Session(val id: String, val title: String, val directory: String, val machine: String,
                   val parent: String? = null, val workDone: Boolean = false) {
    val project get() = projectName(directory)
    val origin get() = listOf(project, machine).filter { it.isNotBlank() && it != title }.joinToString(" · ")
    val standalone get() = id.startsWith("workflow-run:")
}

data class Choice(val label: String, val value: String, val description: String? = null,
                  val recommended: Boolean = label.contains("(recommended)", ignoreCase = true),
                  val buttonValue: String? = null)

data class Ask(
    val session: String,
    val id: String,
    val kind: String,
    val description: String,
    val permissions: List<Choice> = emptyList(),
    val source: JsonObject = JsonObject(),
    val fields: List<Question> = emptyList(),
    val context: String? = null,
    val messageId: String? = null,
) {
    val key get() = "$session/$kind/$id"
    val choices get() = if (kind == "permission") permissions else fields.singleOrNull()
        ?.takeIf { kind == "form" && it.type == "string" && it.options.size in 2..5 }?.options.orEmpty()
    val allowCustom get() = fields.singleOrNull()?.custom == true
    val title get() = when (kind) {
        "permission" -> "Permiso"
        "form" -> "Pregunta"
        else -> if (fields.isNotEmpty()) "Pregunta" else "Revisar en OpenChamber"
    }

    fun pick(value: String): Answers {
        require(choices.any { it.value == value })
        return if (kind == "permission") Answers(decision = value)
        else Answers(mapOf(fields.single().key to ResponseField(listOf(value))))
    }
}

private fun reviewAsk(session: String, id: String, kind: String, data: JsonObject) =
    Ask(session, id, kind, "Abrí la sesión para revisar la solicitud.", emptyList(), source = data)

internal val workflowPage = Regex("workflow:(?:panel:)?([a-zA-Z0-9_-]{1,160}):([a-zA-Z0-9_-]{1,160})")

private fun parseAsk(session: String, kind: String, data: JsonObject): Ask? {
    val id = data.text("id")?.takeIf { identifier.matches(it) || kind == "page" && workflowPage.matches(it) } ?: return null
    if (data.text("sessionID") != session) return null
    fun review() = reviewAsk(session, id, kind, data)
    if (kind == "permission") {
        val action = data.text("action") ?: return review()
        val resource = data.getAsJsonArray("resources")?.singleOrNull()
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: return review()
        val command = data.getAsJsonObject("metadata")?.text("command")
        // Keep held, multiline and ambiguous requests in the full client.
        if (action != "bash" || data.text("message") != null || resource.isBlank() ||
            (command != null && command != resource) ||
            resource.length > 140 || unsafe.containsMatchIn(resource)) return review()
        return Ask(session, id, kind, resource, listOf(
            Choice("Rechazar", "reject"), Choice("Permitir una vez", "once")
        ), source = data)
    }
    if (kind == "form") {
        val fields = formFields(data) ?: return review()
        return Ask(session, id, kind, fields.first().title, source = data, fields = fields)
    }
    return review()
}

data class Turn(val startedAt: Long?, val retrying: Boolean = false)

data class Status(val running: Map<String, Turn>, val pending: List<Ask>, val serverTime: Long?,
                  val context: Map<String, Long> = emptyMap(), val idle: Set<String> = emptySet()) {
    val ids get() = pending.map { it.session }.toSet() + running.keys
    fun tracks(id: String) = id in running || id in idle || pending.any { it.session == id }
}

class Incomplete : Exception()

fun parseStatus(json: JsonObject): Status {
    if (json["complete"]?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean } != true) throw Incomplete()
    val idle = mutableSetOf<String>()
    val running = buildMap {
        for ((id, value) in json.getAsJsonObject("sessions").entrySet()) {
            val state = value.asJsonObject
            val status = state.text("status")
            if (identifier.matches(id) && status == "idle") idle.add(id)
            if (identifier.matches(id) && (status == "busy" || status == "retry")) {
                put(id, Turn(state.number("turnStartedAt")?.takeIf { it > 0 }, status == "retry"))
            }
        }
    }
    val pending = json.getAsJsonObject("pending").entrySet().flatMap { (id, value) ->
        if (!identifier.matches(id)) return@flatMap emptyList()
        val entry = value.asJsonObject
        listOf("permission", "form", "page").flatMap { kind ->
            entry.objects("${kind}s").mapNotNull { parseAsk(id, kind, it) }
        }.ifEmpty {
            // An unreadable request still blocks interrupting this session.
            if (entry.entrySet().any { !it.value.isJsonArray || it.value.asJsonArray.size() > 0 })
                listOf(reviewAsk(id, "", "review", entry)) else emptyList()
        }
    }
    val context = buildMap {
        for ((id, entry) in json.obj("context")?.entrySet().orEmpty()) {
            val reading = entry.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            if (reading.text("state") == "measured") reading.number("tokens")?.takeIf { it > 0 }?.let { put(id, it) }
        }
    }
    return Status(running, pending, json.number("serverTime"), context, idle)
}

data class ResultNotice(val session: String, val message: String, val failed: Boolean, val messageId: String? = null)
data class Finished(val session: Session, val notice: ResultNotice) {
    val canPrompt get() = session.id == notice.session && session.directory.isNotBlank() &&
        identifier.matches(session.id) && notice.messageId?.matches(identifier) == true
}
data class FileChange(val path: String, val additions: Int, val deletions: Int)

internal fun List<ResultNotice>.record(notice: ResultNotice) =
    (listOf(notice) + filterNot { it.session == notice.session }).take(10)

data class Update(val notice: ResultNotice? = null, val questionsChanged: Boolean = false,
                  val workflowDirectory: String? = null)

private val markdownLink = Regex("""!?\[([^\]]*)]\([^)]*\)""")

// The hub flattens Markdown and may redact or truncate it. Only put whitespace back into the preview.
internal fun restoreLineBreaks(preview: String, source: String): String {
    val layout = source.replace(markdownLink, "$1").filter { it.isLetterOrDigit() || it == '\n' }.trimStart('\n')
    var index = 0
    return buildString {
        for (char in preview) {
            if (char.isLetterOrDigit() && layout.getOrNull(index++) != char) return preview
            if (char == ' ' && layout.getOrNull(index) == '\n') {
                val start = index
                while (layout.getOrNull(index) == '\n') index++
                append(if (index - start > 1) "\n\n" else "\n")
            } else append(char)
        }
    }
}

fun parseEvent(data: String): Update? {
    val event = JsonParser.parseString(data).asJsonObject
    return when (event.text("type")) {
        "openchamber:notification-stream-ready" -> Update()
        "openchamber:session-status" -> Update(questionsChanged = event.obj("properties")?.text("status") == "idle")
        "openchamber:render-later.updated", "openchamber:workflow-run",
        "openchamber:page-waiting", "openchamber:page-settled" -> Update(questionsChanged = true)
        "openchamber:session-activity" -> if (event.getAsJsonObject("properties").text("phase") == "idle") null else Update()
        "openchamber:notification" -> {
            val info = event.getAsJsonObject("properties")
            val kind = info.text("kind")
            if (kind == "question") return Update(questionsChanged = true,
                workflowDirectory = info.text("directory")?.takeIf { info.text("workflowRunId") != null })
            val id = info.text("sessionId")?.takeIf(identifier::matches) ?: return Update()
            if (kind != "ready" && kind != "error") return Update()
            val body = info.text("body")
            val messageId = info.text("messageId")?.takeIf(identifier::matches)
            Update(ResultNotice(id, (body ?: info.text("title").orEmpty()).take(500), kind == "error",
                messageId.takeIf { body != null }))
        }
        else -> null
    }
}

data class Board(
    val sessions: List<Session> = emptyList(),
    val pending: List<Ask> = emptyList(),
    val result: ResultNotice? = null,
    val problem: String? = null,
    val turns: Map<String, Turn> = emptyMap(),
    val clockOffset: Long = 0,
    val recent: List<Finished> = emptyList(),
    val pinned: Session? = null,
    val models: Map<String, SessionModel> = emptyMap(),
    val warnings: Map<String, Warning> = emptyMap(),
) {
    val active get() = sessions.filter { it.id != result?.session }
    val latest get() = result?.let { notice ->
        sessions.find { it.id == notice.session }?.let { Finished(it, notice) }
    }
    val lead get() = pending.firstOrNull()?.session ?: result?.session ?: active.firstOrNull()?.id
    val lineEnd: String get() {
        if (problem != null) return "OpenChamber"
        val id = lead
        val session = sessions.find { it.id == id } ?: return "OpenChamber"
        return session.project.ifBlank { session.machine }.take(80)
    }
    val summary get() = when {
        problem != null -> problem
        pending.isNotEmpty() -> "${pending.size} por responder"
        result != null -> if (result.failed) "Error" else "Listo"
        active.isEmpty() -> "Sin sesiones activas"
        active.size == 1 -> "1 sesión activa"
        else -> "${active.size} sesiones activas"
    }
}

package io.github.josuegalre.island

import com.google.gson.JsonObject
import com.google.gson.JsonParser

internal fun JsonObject.text(key: String) = get(key)?.takeIf {
    it.isJsonPrimitive && it.asJsonPrimitive.isString
}?.asString?.takeIf { it.isNotBlank() }

internal fun JsonObject.objects(key: String) = getAsJsonArray(key)?.map { it.asJsonObject }.orEmpty()
private val identifier = Regex("[a-zA-Z0-9_-]{1,160}")
private val unsafe = Regex("[\\p{Cc}\\p{Cf}]")

data class Session(val id: String, val title: String, val directory: String, val machine: String) {
    val project get() = directory.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
}

data class Choice(val label: String, val value: String, val description: String? = null)

data class Ask(
    val session: String,
    val id: String,
    val kind: String,
    val description: String,
    val choices: List<Choice>,
    val field: String? = null,
    val source: JsonObject = JsonObject(),
    val allowCustom: Boolean = false,
) {
    val key get() = "$session/$kind/$id"
    val title get() = when (kind) {
        "permission" -> "Permiso"
        "form" -> "Pregunta"
        else -> "Revisar en OpenChamber"
    }

    fun answer(value: String): JsonObject {
        require(choices.any { it.value == value })
        return JsonObject().apply {
            if (kind == "permission") addProperty("decision", value)
            else add("answer", JsonObject().apply { addProperty(requireNotNull(field), value) })
        }
    }
}

private fun parseAsk(session: String, kind: String, data: JsonObject): Ask? {
    val id = data.text("id")?.takeIf(identifier::matches) ?: return null
    if (data.text("sessionID") != session) return null
    fun review() = Ask(session, id, kind, "Abrí la sesión para revisar la solicitud.", emptyList(), source = data)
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
        val field = data.objects("fields").singleOrNull() ?: return review()
        val key = field.text("key") ?: return review()
        val question = field.text("description") ?: field.text("title") ?: return review()
        val options = field.objects("options")
        if (field.text("type") != "string" || options.size !in 2..5) return review()
        val choices = options.map {
            val value = it.text("value") ?: return review()
            Choice(it.text("label") ?: value, value, it.text("description"))
        }
        if (choices.distinctBy { it.label }.size != choices.size) return review()
        val custom = field["custom"]?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean }
        return Ask(session, id, kind, question, choices, key, data, allowCustom = custom == true)
    }
    return review()
}

data class Status(val running: Set<String>, val pending: List<Ask>) {
    val ids get() = pending.map { it.session }.toSet() + running
}

class Incomplete : Exception()

fun parseStatus(json: JsonObject): Status {
    if (json["complete"]?.asBoolean != true) throw Incomplete()
    val running = json.getAsJsonObject("sessions").entrySet().filter { (id, state) ->
        identifier.matches(id) && state.asJsonObject.text("status") in setOf("busy", "retry")
    }.map { it.key }.toSet()
    val pending = json.getAsJsonObject("pending").entrySet().flatMap { (id, value) ->
        if (!identifier.matches(id)) return@flatMap emptyList()
        listOf("permission", "form", "page").flatMap { kind ->
            value.asJsonObject.objects("${kind}s").mapNotNull { parseAsk(id, kind, it) }
        }
    }
    return Status(running, pending)
}

data class ResultNotice(val session: String, val message: String, val failed: Boolean, val messageId: String? = null)
data class Update(val notice: ResultNotice? = null)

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
        "openchamber:notification-stream-ready", "openchamber:session-status" -> Update()
        "openchamber:session-activity" -> if (event.getAsJsonObject("properties").text("phase") == "idle") null else Update()
        "openchamber:notification" -> {
            val info = event.getAsJsonObject("properties")
            val id = info.text("sessionId")?.takeIf(identifier::matches) ?: return Update()
            val kind = info.text("kind")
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
) {
    val active get() = sessions.filter { it.id != result?.session }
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

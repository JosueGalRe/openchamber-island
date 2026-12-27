package io.github.josuegalre.island

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.math.BigDecimal

internal fun JsonElement?.string() = this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
internal fun JsonObject.flag(key: String) = get(key)?.let {
    require(it.isJsonPrimitive && it.asJsonPrimitive.isBoolean)
    it.asBoolean
} ?: false

internal fun List<String>.array() = JsonArray().also { result -> forEach(result::add) }

data class ResponseField(val picks: List<String> = emptyList(), val text: String = "", val note: String = "")
data class Answers(val values: Map<String, ResponseField> = emptyMap(), val note: String = "", val decision: String? = null)

data class Question(
    val key: String, val title: String, val options: List<Choice> = emptyList(),
    val type: String = "string", val custom: Boolean = false, val required: Boolean = false,
    val minItems: Int = 0, val maxItems: Int? = null,
    val minimum: BigDecimal? = null, val maximum: BigDecimal? = null,
    val initial: ResponseField = ResponseField(), val revision: Long? = null,
    val acceptsNote: Boolean = false,
) {
    val multiple get() = type == "multiselect"
    val numeric get() = type == "number" || type == "integer"
    val buttons get() = type == "buttons"
    val canCombine get() = multiple || revision != null || buttons

    init {
        require((buttons || key.isNotBlank()) && title.isNotBlank())
        require(options.distinctBy { it.label }.size == options.size && options.distinctBy { it.value }.size == options.size)
        require(minItems >= 0 && (maxItems == null || maxItems >= minItems))
        require(!multiple || minItems <= options.size + (if (custom) 1 else 0) && (!required || maxItems != 0))
        require(minimum == null || maximum == null || minimum <= maximum)
    }

    fun value(input: ResponseField): JsonElement? {
        val picks = input.picks
        val text = input.text.trim()
        require(picks.distinct().size == picks.size && picks.all { pick -> options.any { it.value == pick } })
        require((custom || text.isEmpty()) && (acceptsNote || input.note.isBlank()))
        if (picks.isEmpty() && text.isEmpty()) {
            require(!required)
            return null
        }
        if (multiple) {
            val all = if (text.isEmpty() || text in picks) picks else picks + text
            require(all.size >= minItems && (maxItems == null || all.size <= maxItems))
            return all.array()
        }
        require(picks.size <= 1 && (picks.isEmpty() || text.isEmpty() || canCombine))
        if (numeric) {
            val number = text.toBigDecimalOrNull() ?: throw IllegalArgumentException()
            val finite = number.toDouble()
            require(finite.isFinite() && number.compareTo(BigDecimal.valueOf(finite)) == 0)
            require(minimum == null || number >= minimum)
            require(maximum == null || number <= maximum)
            if (type == "integer") {
                val integer = text.toLongOrNull() ?: throw IllegalArgumentException()
                require(integer in -9007199254740991..9007199254740991)
                return JsonPrimitive(integer)
            }
            return JsonPrimitive(number)
        }
        if (type == "boolean") return JsonPrimitive(picks.single().toBooleanStrict())
        return JsonPrimitive(picks.singleOrNull() ?: text)
    }
}

internal fun initialAnswer(default: JsonElement?, options: List<Choice>, custom: Boolean): ResponseField {
    if (default == null || default.isJsonNull) return ResponseField()
    val values = if (default.isJsonArray) default.asJsonArray.map { requireNotNull(it.string()) }
        else listOf(requireNotNull(default.string()))
    val (picks, extra) = values.partition { value -> options.any { it.value == value } }
    require(extra.isEmpty() || custom && extra.size == 1)
    return ResponseField(picks, extra.firstOrNull().orEmpty())
}

internal fun formFields(data: JsonObject): List<Question>? = runCatching {
    data.objects("fields").map { field ->
        val key = requireNotNull(field.text("key"))
        val title = field.text("description") ?: field.text("title") ?: key
        val type = field.text("type")
        require(type in setOf("string", "multiselect", "boolean", "integer", "number"))
        require(!field.flag("hidden") && !field.flag("sensitive") && !field.flag("secret") && !field.flag("password"))
        require(!field.has("when") || field["when"].asJsonArray.size() == 0)
        require(!field.has("pattern") && !field.has("format") && !field.has("minLength") && !field.has("maxLength"))
        val options = field.objects("options").map {
            val value = requireNotNull(it.text("value"))
            Choice(it.text("label") ?: value, value, it.text("description"))
        }.sortedByDescending { it.recommended }
        val required = field.flag("required")
        val default = field["default"]?.takeUnless { it.isJsonNull }
        fun bound(name: String) = field[name]?.let {
            require(it.isJsonPrimitive && it.asJsonPrimitive.isNumber)
            it.asBigDecimal
        }
        fun count(name: String) = field[name]?.let {
            require(it.isJsonPrimitive && it.asJsonPrimitive.isNumber)
            it.asString.toInt()
        }
        when (type) {
            "boolean" -> {
                require(options.isEmpty() && (default == null || default.asJsonPrimitive.isBoolean))
                Question(key, title, listOf(Choice("true", "true"), Choice("false", "false")), type, required = required,
                    initial = ResponseField(listOfNotNull(default?.asString)))
            }
            "number", "integer" -> {
                require(options.isEmpty() && (default == null || default.asJsonPrimitive.isNumber))
                Question(key, title, type = type, custom = true, required = required,
                    minimum = bound("minimum"), maximum = bound("maximum"),
                    initial = ResponseField(text = default?.asString.orEmpty()))
            }
            else -> {
                require(type == "string" || options.isNotEmpty())
                require(default == null || if (type == "string") default.string() != null else default.isJsonArray)
                val custom = field.flag("custom") || options.isEmpty()
                Question(key, title, options, requireNotNull(type), custom, required,
                    count("minItems") ?: 0, count("maxItems"), initial = initialAnswer(default, options, custom))
            }
        }
    }.also { fields ->
        require(fields.isNotEmpty() && fields.distinctBy { it.key }.size == fields.size)
    }
}.getOrNull()

// Child sessions can inherit their parent's digest, but cannot answer for it.
internal fun JsonObject.acceptsChatAnswer() = text("parentID") == null && !archived() && !workDone() &&
    obj("metadata")?.obj("openchamber")?.text("kind") !in listOf("operator-child", "workflow-agent")

internal fun leadAsk(session: JsonObject): Ask? = runCatching {
    if (!session.acceptsChatAnswer()) return null
    val id = session.text("id")?.takeIf(identifier::matches) ?: return null
    val lead = session.obj("metadata")?.obj("openchamber")?.obj("lead") ?: return null
    val answered = lead.getAsJsonArray("answered")?.map { requireNotNull(it.string()) }.orEmpty()
    val fields = lead.obj("digest")?.objects("questions")?.mapNotNull { question ->
        val key = requireNotNull(question.text("id"))
        val at = requireNotNull(question.number("at"))
        if ("$key@$at" in answered) return@mapNotNull null
        val title = requireNotNull(question.text("question") ?: question.text("title"))
        val choices = question.objects("options").map {
            val label = requireNotNull(it.text("label"))
            Choice(label, label, it.text("effect"), label == question.text("recommended"))
        }
        Question(key, title, choices, custom = true, revision = at)
    }.orEmpty()
    if (fields.isEmpty() || fields.distinctBy { it.key }.size != fields.size) return null
    Ask(id, fields.joinToString(",") { "${it.key}@${it.revision}" }, "lead", fields.first().title,
        source = JsonObject().apply { add("questions", lead.obj("digest")!!["questions"]) }, fields = fields)
}.getOrNull()

internal fun JsonObject.standaloneQuestions(): List<Ask> = runCatching {
    val id = text("id")?.takeIf(identifier::matches) ?: return emptyList()
    val directory = text("directory") ?: return emptyList()
    if (text("origin") != "panel" || get("parentSessionId")?.isJsonNull != true) return emptyList()
    val source = JsonObject().apply {
        addProperty("directory", directory)
        addProperty("name", this@standaloneQuestions.text("name") ?: id)
    }
    objects("questions").mapNotNull {
        val key = it.text("key") ?: return@mapNotNull null
        Ask("workflow-run:$id", "workflow:panel:$id:$key", "page", "", source = source).workflow(this, directory)
    }
}.getOrDefault(emptyList())

internal fun Ask.workflow(run: JsonObject, directory: String): Ask? = runCatching {
    val (runId, key) = workflowPage.matchEntire(id)?.destructured ?: return null
    val parent = run.text("parentSessionId") ?: "workflow-run:$runId"
    if (run.text("id") != runId || parent != session || run.text("directory") != directory ||
        (run.text("origin") == "panel") != id.startsWith("workflow:panel:") ||
        run.text("state") !in setOf("running", "waiting")) return null
    val pending = run.objects("questions").singleOrNull { it.text("key") == key } ?: return null
    if (pending.has("answer") || pending.has("answeredAt")) return null
    val title = requireNotNull(pending.text("question"))
    val options = pending["choices"]?.takeUnless { it.isJsonNull }?.asJsonArray?.map {
        val label = requireNotNull(it.string()?.takeIf(String::isNotBlank))
        Choice(label, label)
    }.orEmpty()
    val request = source.deepCopy().apply {
        add("question", pending)
        add("attempt", run["attempt"])
    }
    copy(kind = "workflow", description = title, source = request, fields = listOf(Question(key, title, options)))
}.getOrNull()

internal val Ask.acceptsNote get() = kind == "page" || kind == "later" || kind == "workflow"

internal fun Ask.answer(answers: Answers): JsonObject {
    if (kind == "permission") {
        require(choices.any { it.value == answers.decision } && answers.values.isEmpty() && answers.note.isEmpty())
        return JsonObject().apply { addProperty("decision", answers.decision) }
    }
    if (kind == "workflow-approval") {
        require(answers.decision in setOf("approve", "decline") && answers.values.isEmpty() && answers.note.isEmpty())
        return JsonObject()
    }
    require(answers.decision == null && fields.isNotEmpty() && answers.values.keys.all { key -> fields.any { it.key == key } })
    val note = answers.note.trim()
    require(note.isEmpty() || acceptsNote)
    val values = JsonObject()
    val notes = JsonObject()
    val entries = JsonArray()
    val skipped = JsonArray()
    val lines = mutableListOf<String>()
    val data = JsonObject().apply { add("values", values) }
    for (field in fields) {
        val input = answers.values[field.key] ?: ResponseField()
        val value = field.value(input)
        if (input.note.isNotBlank()) {
            notes.addProperty(field.key, input.note.trim())
            lines.add("${field.title} · Nota: ${input.note.trim()}")
        }
        if (value == null) {
            if (field.buttons) skipped.add(field.key)
            continue
        }
        val pick = input.picks.firstOrNull()
        val text = input.text.trim()
        val label = (input.picks + listOfNotNull(text.takeIf { it.isNotEmpty() && it !in input.picks })).joinToString(", ")
        lines.add("${field.title}: $label")
        when {
            kind == "lead" -> entries.add(JsonObject().apply {
                addProperty("id", field.key)
                addProperty("at", field.revision)
                addProperty("question", field.title)
                if (pick != null) addProperty("answer", pick)
                if (text.isNotEmpty()) addProperty("note", text)
            })
            field.buttons && kind == "inline" -> entries.add(JsonObject().apply {
                if (field.key.isNotBlank()) addProperty("value", field.key)
                if (pick != null) addProperty("button", pick)
                if (text.isNotEmpty()) addProperty("note", text)
            })
            field.buttons -> {
                data.addProperty("button", pick)
                field.options.single { it.value == pick }.buttonValue?.let { data.addProperty("value", it) }
            }
            else -> values.add(field.key, value)
        }
    }
    require(lines.isNotEmpty() || note.isNotEmpty())
    if (kind == "form") return JsonObject().apply { add("answer", values) }
    if (kind == "workflow") return JsonObject().apply {
        require(note.length <= 5000)
        val key = fields.single().key
        addProperty("key", key)
        values[key]?.let { add("choice", it) }
        addProperty("note", note)
    }
    if (notes.size() > 0) data.add("notes", notes)
    if (note.isNotEmpty()) {
        data.addProperty("note", note)
        lines.add(note)
    }
    if (kind == "page" || kind == "later") return JsonObject().apply {
        require(data.toString().length <= 16000)
        addProperty("sessionId", session)
        addProperty("callId", id)
        add("data", data)
        addProperty("summary", lines.joinToString("\n").take(500).dropLastWhile { it.isHighSurrogate() })
    }
    val metadata = JsonObject()
    if (kind == "inline") {
        data.add("picks", entries)
        data.add("skipped", skipped)
        if (skipped.size() > 0) lines.add("Sin responder: ${skipped.joinToString { it.asString.ifBlank { "acción" } }}")
        metadata.add("openchamberUiBlockAnswer", JsonObject().apply {
            addProperty("messageId", requireNotNull(messageId))
            addProperty("block", id.substringAfter(':'))
            add("answer", data)
        })
    } else {
        require(kind == "lead")
        metadata.add("openchamberLeadAnswer", JsonObject().apply {
            add("answers", entries)
            add("suggestions", JsonArray())
        })
    }
    return JsonObject().apply {
        addProperty("resume", true)
        add("metadata", metadata)
        addProperty("text", lines.joinToString("\n", "Respuestas del usuario:\n"))
    }
}

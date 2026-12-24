package io.github.josuegalre.island

import com.google.gson.JsonObject
import com.google.gson.JsonParser

private val assignment = Regex("""(\w+)\s*=\s*(.+)""")
private val call = Regex("""(\w+)\s*\((.*)\)""")
private val fence = Regex("(?m)^```openui-lang[ \\t]*\\n([\\s\\S]*?\\n)```[ \\t]*$")

// Split only at top-level commas, including when a card contains inline calls.
private fun arguments(body: String): List<String> = buildList {
    var start = 0
    var quoted = false
    var escaped = false
    val stack = ArrayDeque<Char>()
    for ((index, c) in body.withIndex()) {
        when {
            escaped -> escaped = false
            quoted && c == '\\' -> escaped = true
            c == '"' -> quoted = !quoted
            quoted -> continue
            c in "([{" -> {
                require(stack.size < 16)
                stack.addLast(c)
            }
            c in ")]}" -> require(stack.removeLast() == "([{"[")]}".indexOf(c)])
            c == ',' && stack.isEmpty() -> {
                add(body.substring(start, index).trim())
                start = index + 1
            }
        }
    }
    require(!quoted && stack.isEmpty())
    add(body.substring(start).trim())
    require(all(String::isNotEmpty))
}

private fun Ask.openUI(code: String): Ask? = runCatching {
    require(code.length <= 200_000)
    val nodes = mutableMapOf<String, String>()
    for (line in code.lineSequence().filterNot(String::isBlank)) {
        val (name, expression) = requireNotNull(assignment.matchEntire(line.trim().removeSuffix(";"))).destructured
        require(nodes.size < 128 && nodes.put(name, expression) == null)
    }
    val inline = kind == "inline"
    val questions = mutableListOf<Question>()
    val details = mutableListOf<String>()
    val cards = mutableSetOf<String>()
    var visited = 0
    fun visit(ref: String, group: String, depth: Int) {
        require(++visited <= 128 && depth <= 16)
        val expression = if ('(' in ref) ref else requireNotNull(nodes.remove(ref))
        val (component, body) = requireNotNull(call.matchEntire(expression)).destructured
        val args = arguments(body)
        fun string(index: Int) = args.getOrNull(index)?.let {
            require(it.startsWith('"') && it.endsWith('"'))
            requireNotNull(JsonParser.parseString(it).string())
        }
        if (component in listOf("Stack", "Row", "Card")) {
            val card = if (component == "Card") {
                require(args.size == 2)
                val title = requireNotNull(string(0))
                require(title.isNotBlank() && cards.add(title))
                details.add(title)
                title
            } else {
                require(args.size == 1)
                group
            }
            val list = args.last()
            require(list.startsWith('[') && list.endsWith(']'))
            arguments(list.drop(1).dropLast(1)).forEach { visit(it, card, depth + 1) }
            return
        }
        val first = requireNotNull(string(0)?.takeIf(String::isNotBlank))
        when (component) {
            "Text", "Badge", "Callout" -> {
                require(args.size <= when (component) { "Text" -> 1; "Badge" -> 2; else -> 3 })
                string(1)
                if (component == "Callout") string(2)?.let(details::add)
                details.add(first)
            }
            "Input", "Choice" -> {
                val choice = component == "Choice"
                require(args.size <= 5 && (args.size < 4 || args[3] in listOf("true", "false")))
                val multiple = choice && args.getOrNull(3) == "true"
                if (!choice) string(2)
                val options = if (choice) JsonParser.parseString(args[1]).asJsonArray.map { option ->
                    val obj = option.takeIf { it.isJsonObject }?.asJsonObject
                    require(obj == null || obj.keySet().all { it == "label" || it == "description" })
                    val label = requireNotNull(option.string()?.takeIf(String::isNotBlank) ?: obj?.text("label"))
                    Choice(label, label, obj?.text("description"))
                }.also { require(it.isNotEmpty()) } else emptyList()
                val initial = initialAnswer(args.getOrNull(4)?.let(JsonParser::parseString), options, !choice)
                require(multiple || initial.picks.size <= 1)
                val label = string(if (choice) 2 else 1)?.ifBlank { null } ?: first
                questions.add(Question(first, label, options, if (multiple) "multiselect" else "string",
                    custom = !choice, initial = initial, acceptsNote = choice && !multiple))
            }
            "Button" -> {
                require(args.size <= 3)
                val value = string(2)
                val key = if (inline) group.ifEmpty { value.orEmpty() } else ""
                require(string(1) in listOf(null, "primary", "secondary"))
                val option = Choice(first, first, recommended = string(1) == "primary", buttonValue = value)
                val index = questions.indexOfFirst { it.buttons && it.key == key }
                if (index < 0) questions.add(Question(key, group.ifBlank { description }, listOf(option),
                    type = "buttons", custom = inline))
                else questions[index] = questions[index].copy(options = questions[index].options + option)
            }
            else -> error("Unsupported control")
        }
    }
    visit("root", "", 0)
    require(nodes.isEmpty() && questions.isNotEmpty() && questions.distinctBy { it.key }.size == questions.size)
    val context = details.filter { line -> questions.none { it.title == line } }.joinToString("\n")
    copy(fields = questions, context = context.ifBlank { null })
}.getOrNull()

internal fun Ask.rendered(messages: List<JsonObject>): Ask? = runCatching {
    val inputs = mutableListOf<JsonObject>()
    for (message in messages) {
        if (message.text("type") != "assistant") continue
        for (part in message.objects("content")) {
            if (part.text("type") != "tool") continue
            val state = part.obj("state") ?: continue
            when (part.text("name")) {
                "openchamber_render" -> if (part.text("id") == id) inputs.add(requireNotNull(state.obj("input")))
                "execute" -> for (tool in state.obj("metadata")?.objects("toolCalls").orEmpty()) {
                    if (tool.text("tool") == "openchamber_render" && tool.obj("metadata")?.text("openchamberCallID") == id)
                        inputs.add(requireNotNull(tool.obj("input")))
                }
            }
        }
    }
    val input = inputs.singleOrNull() ?: return null
    val args = input.obj("parameters") ?: input
    if (kind !in listOf("page", "later") || args.has("share") || args.flag("answerLater") != (kind == "later") ||
        args.flag("awaitAnswer") != (kind == "page")) return null
    if (args.has("ui") == args.has("html")) return null
    val content = args.text("ui") ?: args.text("html") ?: return null
    if (content.length > 200_000) return null
    val title = args.text("title") ?: source.text("title") ?: "OpenChamber"
    val page = copy(description = title, source = source.deepCopy().apply { add("render", args) })
    // A verified render call accepts a standalone note even when its controls cannot be shown.
    if (args.has("ui")) page.openUI(content)?.let { return it }
    page.copy(fields = listOf(Question("note", title, type = "note")))
}.getOrNull()

internal fun inlineAsk(session: String, messages: List<JsonObject>): Ask? = runCatching {
    if (messages.size != 2 || messages.first().text("type") != "idle") return null
    val assistant = messages.last()
    if (assistant.text("type") != "assistant") return null
    val messageId = assistant.text("id")?.takeIf(identifier::matches) ?: return null
    val text = assistant.objects("content").lastOrNull { it.text("type") == "text" }?.text("text") ?: return null
    if ("```openui-lang" !in text || text.length > 200_000) return null
    val code = fence.findAll(text.replace("\r\n", "\n")).singleOrNull()?.groupValues?.get(1) ?: return null
    // OpenChamber identifies a chat block by its UTF-16 units including the trailing newline.
    val block = code.fold(0x811c9dc5u) { hash, char -> (hash xor char.code.toUInt()) * 0x01000193u }.toString(36)
    Ask(session, "$messageId:$block", "inline", "OpenChamber", source = JsonObject().apply {
        addProperty("code", code)
    }, messageId = messageId).openUI(code)
}.getOrNull()

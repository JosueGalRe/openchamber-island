package io.github.josuegalre.island

import com.google.gson.JsonObject
import com.google.gson.JsonParser

private const val MAX_TOOLS = 16

internal data class Tool(val id: String, val name: String, val target: String? = null)
internal data class ToolEvent(val session: String, val id: String, val name: String?, val input: JsonObject?, val ended: Boolean)

private fun tool(id: String, name: String, input: JsonObject?): Tool {
    val target = when (name) {
        "bash", "shell" -> input?.text("command")?.substringBefore('\n')?.substringBefore('\r')
        "edit", "write", "read", "multiedit", "patch", "apply_patch" ->
            (input?.text("filePath") ?: input?.text("path") ?: input?.text("file_path"))
            ?.substringAfterLast('/')?.substringAfterLast('\\')
        else -> null
    }
    return Tool(id, name.take(60), target?.take(160)?.replace(Regex("[\\p{Cc}\\p{Cf}]"), " "))
}

internal fun runningTools(message: JsonObject): List<Tool> {
    if (message.text("type") != "assistant") return emptyList()
    return message.objects("content").mapNotNull { part ->
        if (part.text("type") != "tool") return@mapNotNull null
        val state = part["state"]?.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
        val status = state.text("status")
        if (status != "running" && status != "streaming") return@mapNotNull null
        tool(part.text("id") ?: return@mapNotNull null, part.text("name") ?: return@mapNotNull null,
            state["input"]?.takeIf { it.isJsonObject }?.asJsonObject)
    }.takeLast(MAX_TOOLS)
}

internal data class ProgressEvent(val session: String, val model: SessionModel?, val tokens: Long?,
                                  val tool: ToolEvent?, val delta: Boolean)

internal fun progressEvent(frame: String): ProgressEvent? {
    if (!frame.contains("session.")) return null
    val envelope = JsonParser.parseString(frame).asJsonObject
    if (envelope.text("type") != "event") return null
    val event = envelope.obj("payload") ?: return null
    val type = event.text("type") ?: return null
    if (!type.startsWith("session.tool.") && !type.startsWith("session.step.") &&
        type != "session.text.delta" && type != "session.reasoning.delta" && type != "session.model.selected") return null
    val data = event.obj("data") ?: return null
    val id = data.text("sessionID") ?: return null
    return ProgressEvent(id, data.sessionModel(), data.tokenCount(), toolEvent(type, data), type.endsWith(".delta"))
}

internal fun JsonObject.tokenCount(): Long? {
    val tokens = obj("tokens") ?: return null
    tokens.number("total")?.takeIf { it > 0 }?.let { return it }
    val cache = tokens.obj("cache")
    return listOfNotNull(tokens.number("input"), tokens.number("output"), tokens.number("reasoning"),
        cache?.number("read"), cache?.number("write")).filter { it > 0 }.sum().takeIf { it > 0 }
}

private fun toolEvent(type: String, data: JsonObject): ToolEvent? {
    val ended = when (type) {
        "session.tool.input.started", "session.tool.called" -> false
        "session.tool.success", "session.tool.failed" -> true
        else -> return null
    }
    return ToolEvent(data.text("sessionID") ?: return null, data.text("id") ?: return null,
        data.text("name"), data["input"]?.takeIf { it.isJsonObject }?.asJsonObject, ended)
}

internal fun List<Tool>.applyEvent(event: ToolEvent): List<Tool> {
    val remaining = filterNot { it.id == event.id }
    if (event.ended) return remaining
    val name = event.name ?: find { it.id == event.id }?.name ?: return remaining
    return (remaining + tool(event.id, name, event.input)).takeLast(MAX_TOOLS)
}

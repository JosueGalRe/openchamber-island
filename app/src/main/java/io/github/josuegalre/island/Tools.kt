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

internal fun toolEvent(frame: String): ToolEvent? {
    if (!frame.contains("session.tool.") || frame.contains("\"session.tool.input.delta\"")) return null
    val envelope = JsonParser.parseString(frame).asJsonObject
    if (envelope.text("type") != "event") return null
    val event = envelope.getAsJsonObject("payload") ?: return null
    val ended = when (event.text("type")) {
        "session.tool.input.started", "session.tool.called" -> false
        "session.tool.success", "session.tool.failed" -> true
        else -> return null
    }
    val data = event.getAsJsonObject("data") ?: return null
    return ToolEvent(data.text("sessionID") ?: return null, data.text("id") ?: return null,
        data.text("name"), data["input"]?.takeIf { it.isJsonObject }?.asJsonObject, ended)
}

internal fun List<Tool>.applyEvent(event: ToolEvent): List<Tool> {
    val remaining = filterNot { it.id == event.id }
    if (event.ended) return remaining
    val name = event.name ?: find { it.id == event.id }?.name ?: return remaining
    return (remaining + tool(event.id, name, event.input)).takeLast(MAX_TOOLS)
}

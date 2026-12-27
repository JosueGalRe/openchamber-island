package io.github.josuegalre.island

import com.google.gson.JsonObject
import com.google.gson.JsonParser

private const val MAX_TOOLS = 16

internal data class Tool(val id: String, val name: String, val target: String? = null)
internal data class ToolEvent(
    val session: String,
    val id: String,
    val name: String?,
    val input: JsonObject?,
    val ended: Boolean,
    val failed: Boolean = false,
)

internal data class FinishedTool(val name: String, val target: String?, val detail: String?, val failed: Boolean)

private val shellSetup = setOf(
    "cd", "export", "source", ".", "set", "pushd", "env", "time", "sudo", "echo", "printf",
    "for", "case", "select", "done", "fi", "esac", "true", "false", ":", "[", "[[",
)
private val shellKeywords = setOf("do", "then", "else", "elif", "if", "while", "until", "!", "{")
private val shellMeta = setOf('|', '<', '>', '&', '$', '(', '`', '"', '\'')
private val standaloneTestRunners = setOf("pytest", "vitest", "jest", "xctest")
private val subcommandTestRunners = setOf("swift", "xcodebuild", "go", "cargo", "npm", "pnpm", "yarn", "bun", "make", "dotnet")
private val testSubcommands = setOf("test", "tests", "vitest", "jest")

internal fun normalizeCommand(line: String): String? {
    val parts = line.split(';', '\n').flatMap { it.split("&&") }.flatMap { it.split("||") }
    for (part in parts) {
        val words = mutableListOf<String>()
        for (token in part.trim().split(' ').filter { it.isNotEmpty() }) {
            if (words.isEmpty() && '=' in token && !token.startsWith("-")) continue
            if (words.isEmpty() && token in shellKeywords) continue
            if (token.startsWith("-") || token.any { it in shellMeta }) break
            words.add(if (words.isEmpty()) token.substringAfterLast('/').substringAfterLast('\\') else token)
            if (words.size == 2) break
        }
        val program = words.firstOrNull() ?: continue
        if (program in shellSetup) continue
        return words.joinToString(" ")
    }
    return null
}

internal fun isTestToolCall(name: String, target: String?, detail: String?): Boolean {
    val tool = name.lowercase().let { if (it.startsWith("mcp__")) it.substringAfterLast("__") else it }
    if (tool !in setOf("bash", "shell", "exec", "run", "terminal")) return false
    val raw = detail ?: target ?: return false
    val command = normalizeCommand(raw) ?: return false
    val words = command.split(' ')
    val program = words.firstOrNull() ?: return false
    if (program in standaloneTestRunners) return true
    if (program == "gradlew" || program == "gradle") {
        return raw.contains(":test") || raw.contains(" test") || words.getOrNull(1)?.contains("test", ignoreCase = true) == true
    }
    if (program in setOf("npm", "pnpm", "yarn", "bun") && words.lastOrNull() == "run") {
        return raw.contains("run test")
    }
    return program in subcommandTestRunners && words.lastOrNull() in testSubcommands
}

internal fun repeatedFailure(calls: List<FinishedTool>): LoopDetail? {
    val last = calls.lastOrNull { it.failed } ?: return null
    val same = calls.filter { it.name == last.name && it.target == last.target }
    val failures = same.count { it.failed }
    if (failures < 3 || same.lastOrNull()?.failed != true) return null
    val label = when {
        last.name in setOf("bash", "shell", "exec", "run", "terminal") ->
            (last.detail ?: last.target)?.let(::normalizeCommand) ?: last.target ?: last.name
        !last.target.isNullOrBlank() -> last.target
        else -> last.name
    }
    return LoopDetail(label.take(80), failures)
}

internal fun testsFailedInCalls(calls: List<FinishedTool>, failureMessage: String? = null): Boolean {
    val lastTest = calls.lastOrNull { isTestToolCall(it.name, it.target, it.detail) }
    if (lastTest != null) return lastTest.failed
    val error = failureMessage?.lowercase().orEmpty()
    return "tests failed" in error || "test failed" in error
}

internal fun toolDetail(name: String, input: JsonObject?): String? = when (name) {
    "bash", "shell" -> input?.text("command")?.take(500)
    "edit", "write", "read", "multiedit", "patch", "apply_patch" ->
        (input?.text("filePath") ?: input?.text("path") ?: input?.text("file_path"))?.take(500)
    else -> null
}

internal fun tool(id: String, name: String, input: JsonObject?): Tool {
    val raw = toolDetail(name, input)
    val target = when (name) {
        "bash", "shell" -> raw?.substringBefore('\n')?.substringBefore('\r')
        "edit", "write", "read", "multiedit", "patch", "apply_patch" ->
            raw?.substringAfterLast('/')?.substringAfterLast('\\')
        else -> null
    }
    return Tool(
        id = id,
        name = name.take(60),
        target = target?.take(160)?.replace(Regex("[\\p{Cc}\\p{Cf}]"), " "),
    )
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

internal fun finishedTools(message: JsonObject): List<FinishedTool> {
    if (message.text("type") != "assistant") return emptyList()
    return message.objects("content").mapNotNull { part ->
        if (part.text("type") != "tool") return@mapNotNull null
        val state = part["state"]?.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
        val status = state.text("status")
        if (status != "completed" && status != "error") return@mapNotNull null
        val name = part.text("name") ?: return@mapNotNull null
        val input = state["input"]?.takeIf { it.isJsonObject }?.asJsonObject
        val built = tool(part.text("id") ?: "", name, input)
        FinishedTool(built.name, built.target, toolDetail(name, input), status == "error")
    }
}

internal data class ProgressEvent(
    val session: String,
    val model: SessionModel?,
    val tokens: Long?,
    val tool: ToolEvent?,
    val delta: Boolean,
    val news: NewsNotice? = null,
    val workflowRun: WorkflowRun? = null,
    val permissionHold: PermissionHoldEvent? = null,
)

internal fun progressEvent(frame: String): ProgressEvent? {
    if (!frame.contains("session.") && !frame.contains("openchamber:")) return null
    val envelope = JsonParser.parseString(frame).asJsonObject
    if (envelope.text("type") != "event") return null
    val event = envelope.obj("payload") ?: return null
    val type = event.text("type") ?: return null
    if (type.startsWith("openchamber:")) {
        val props = event.obj("properties") ?: return null
        return when (type) {
            "openchamber:limit-failover" -> {
                val news = parseFailoverNotice(props) ?: return null
                ProgressEvent(news.sessionId ?: "", null, null, null, false, news = news)
            }
            "openchamber:workflow-run" -> {
                val run = props.obj("run")?.let { parseWorkflowRun(it) } ?: return null
                ProgressEvent(run.sessionKey, null, null, null, false, news = parseWorkflowNews(run), workflowRun = run)
            }
            "openchamber:routing.permission-held", "openchamber:routing.safety-skipped" -> {
                val hold = parsePermissionHoldEvent(type, props) ?: return null
                ProgressEvent(hold.sessionId, null, null, null, false, permissionHold = hold)
            }
            else -> null
        }
    }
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
    return ToolEvent(
        session = data.text("sessionID") ?: return null,
        id = data.text("id") ?: return null,
        name = data.text("name"),
        input = data["input"]?.takeIf { it.isJsonObject }?.asJsonObject,
        ended = ended,
        failed = type == "session.tool.failed",
    )
}

internal fun List<Tool>.applyEvent(event: ToolEvent): List<Tool> {
    val remaining = filterNot { it.id == event.id }
    if (event.ended) return remaining
    val existing = find { it.id == event.id }
    val name = event.name ?: existing?.name ?: return remaining
    val built = tool(event.id, name, event.input)
    val merged = if (built.target == null && existing?.target != null) built.copy(target = existing.target) else built
    return (remaining + merged).takeLast(MAX_TOOLS)
}

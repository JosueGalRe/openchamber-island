package io.github.josuegalre.island

import android.content.Context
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
private val safetyHoldPattern = Regex("^Held by safety net(?: · ([a-z_]+))?$")

internal fun projectName(directory: String): String {
    val path = directory.replace('\\', '/').trimEnd('/')
    return if (chatDirectory.containsMatchIn(path)) "Chats" else path.substringAfterLast('/')
}

data class Session(
    val id: String,
    val title: String,
    val directory: String,
    val machine: String,
    val parent: String? = null,
    val workDone: Boolean = false,
    val isLead: Boolean = false,
    val owned: Boolean = false,
    val scheduled: Boolean = false,
) {
    val project get() = projectName(directory)
    val origin get() = listOf(project, machine).filter { it.isNotBlank() && it != title }.joinToString(" · ")
    val standalone get() = id.startsWith("workflow-run:")
    val isOwned get() = owned || parent != null
    val nodeId get() = MachinePath.nodeId(directory)
}

enum class SafetyHold {
    READ_ONLY,
    WRITES_PROJECT,
    GIT_HISTORY,
    DELETES_DATA,
    SYSTEM_CHANGE,
    EXTERNAL_SIDE_EFFECT,
    DATA_EXFILTRATION,
    SKIPPED,
    GENERIC;

    companion object {
        fun parseKind(kind: String?): SafetyHold = when (kind) {
            "read_only" -> READ_ONLY
            "writes_project" -> WRITES_PROJECT
            "git_history" -> GIT_HISTORY
            "deletes_data" -> DELETES_DATA
            "system_change" -> SYSTEM_CHANGE
            "external_side_effect" -> EXTERNAL_SIDE_EFFECT
            "data_exfiltration" -> DATA_EXFILTRATION
            else -> GENERIC
        }

        fun parseMessage(message: String?): SafetyHold? {
            val match = message?.let(safetyHoldPattern::matchEntire) ?: return null
            return parseKind(match.groupValues[1].ifBlank { null })
        }
    }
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
    val holdReason: SafetyHold? = null,
) {
    val key get() = "$session/$kind/$id"
    val choices get() = if (kind == "permission" || kind == "workflow-approval") permissions else fields.singleOrNull()
        ?.takeIf { kind == "form" && it.type == "string" && it.options.size in 2..5 }?.options.orEmpty()
    val allowCustom get() = fields.singleOrNull()?.custom == true
    val titleRes: Int get() = when (kind) {
        "permission" -> R.string.ask_permission
        "workflow-approval" -> R.string.ask_workflow_approval
        "form" -> R.string.ask_question
        else -> if (fields.isNotEmpty()) R.string.ask_question else R.string.ask_review
    }
    val title get() = when (kind) {
        "permission" -> "Permission"
        "workflow-approval" -> "Approve workflow"
        "form" -> "Question"
        else -> if (fields.isNotEmpty()) "Question" else "Review in OpenChamber"
    }

    fun pick(value: String): Answers {
        require(choices.any { it.value == value })
        return if (kind == "permission" || kind == "workflow-approval") Answers(decision = value)
        else Answers(mapOf(fields.single().key to ResponseField(listOf(value))))
    }
}

private fun reviewAsk(session: String, id: String, kind: String, data: JsonObject,
                      description: String = "",
                      holdReason: SafetyHold? = null) =
    Ask(session, id, kind, description, emptyList(), source = data, holdReason = holdReason)

internal val workflowPage = Regex("workflow:(?:panel:)?([a-zA-Z0-9_-]{1,160}):([a-zA-Z0-9_-]{1,160})")

private fun parseAsk(session: String, kind: String, data: JsonObject): Ask? {
    val id = data.text("id")?.takeIf { identifier.matches(it) || kind == "page" && workflowPage.matches(it) } ?: return null
    if (data.text("sessionID") != session) return null
    fun review(description: String = "", holdReason: SafetyHold? = null) =
        reviewAsk(session, id, kind, data, description, holdReason)
    if (kind == "permission") {
        val hold = SafetyHold.parseMessage(data.text("message"))
        val action = data.text("action") ?: return review(holdReason = hold)
        val resources = data["resources"]?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { it.takeIf { e -> e.isJsonPrimitive && e.asJsonPrimitive.isString }?.asString?.takeIf(String::isNotBlank) }
            .orEmpty()
        val resource = resources.singleOrNull()
        if (hold != null) {
            val preview = resource?.takeIf { !unsafe.containsMatchIn(it) }?.take(140)
                ?: resources.firstOrNull()?.replace(unsafe, " ")?.take(140)
                ?: action
            return review(description = preview, holdReason = hold)
        }
        val command = data.getAsJsonObject("metadata")?.text("command")
        // Keep held, multiline and ambiguous requests in the full client.
        if (action != "bash" || data.text("message") != null || resource == null ||
            (command != null && command != resource) ||
            resource.length > 140 || unsafe.containsMatchIn(resource)) return review()
        return Ask(session, id, kind, resource, listOf(
            Choice("Reject", "reject"), Choice("Allow once", "once")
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
    val isUpdate get() = !notice.failed && session.isLead
    val canPrompt get() = session.id == notice.session && session.directory.isNotBlank() &&
        identifier.matches(session.id) && notice.messageId?.matches(identifier) == true
}
data class FileChange(val path: String, val additions: Int, val deletions: Int)

enum class NewsKind { FAILOVER, PULL_REQUEST, SCHEDULED, WORKFLOW_DONE, WORKFLOW_FAILED }

data class NewsNotice(
    val id: String,
    val kind: NewsKind,
    val title: String,
    val body: String,
    val sessionId: String? = null,
    val url: String? = null,
    val directory: String? = null,
    val failed: Boolean = false,
    val titleRes: Int? = null,
) {
    fun resolvedTitle(context: Context): String =
        titleRes?.let(context::getString) ?: title.ifBlank { context.getString(R.string.news_pull_request) }
}

data class PermissionHoldEvent(val sessionId: String, val permissionId: String, val reason: SafetyHold)

internal fun List<ResultNotice>.record(notice: ResultNotice) =
    (listOf(notice) + filterNot { it.session == notice.session }).take(10)

data class Update(
    val notice: ResultNotice? = null,
    val questionsChanged: Boolean = false,
    val workflowDirectory: String? = null,
    val workflowRun: WorkflowRun? = null,
    val news: NewsNotice? = null,
    val permissionHold: PermissionHoldEvent? = null,
)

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

internal fun parseFailoverNotice(properties: JsonObject): NewsNotice? {
    val sessionId = properties.text("sessionId")?.takeIf(identifier::matches) ?: return null
    val providerId = properties.text("providerId") ?: return null
    return if (properties.text("kind") == "model") {
        val fromModel = properties.text("modelId") ?: return null
        val toModel = properties.text("toModelId") ?: return null
        val toProvider = properties.text("toProviderId")
        val target = if (toProvider != null && toProvider != providerId) "$toProvider/$toModel" else toModel
        NewsNotice(
            id = "failover:model:$sessionId:$toModel",
            kind = NewsKind.FAILOVER,
            title = "Model switched",
            body = "$fromModel → $target",
            sessionId = sessionId,
            titleRes = R.string.news_model_failover,
        )
    } else {
        val toAccount = properties.text("toAccount") ?: return null
        val fromAccount = properties.text("fromAccount")
        val body = if (fromAccount != null) "$providerId · $fromAccount → $toAccount" else "$providerId · $toAccount"
        NewsNotice(
            id = "failover:account:$sessionId:$toAccount",
            kind = NewsKind.FAILOVER,
            title = "Account switched",
            body = body,
            sessionId = sessionId,
            titleRes = R.string.news_account_failover,
        )
    }
}

internal fun parsePermissionHoldEvent(type: String, properties: JsonObject): PermissionHoldEvent? {
    val sessionId = properties.text("sessionId")?.takeIf(identifier::matches) ?: return null
    val permissionId = properties.text("permissionId")?.takeIf(identifier::matches) ?: return null
    val reason = if (type.endsWith("safety-skipped")) SafetyHold.SKIPPED
        else SafetyHold.parseKind(properties.text("kind"))
    return PermissionHoldEvent(sessionId, permissionId, reason)
}

internal fun parseWorkflowNews(run: WorkflowRun): NewsNotice? = when (run.state) {
    WorkflowState.COMPLETED -> NewsNotice(
        id = "workflow:done:${run.id}",
        kind = NewsKind.WORKFLOW_DONE,
        title = "Workflow completed",
        body = run.resultPreview?.take(220) ?: run.name,
        sessionId = run.sessionKey,
        directory = run.directory.takeIf(String::isNotBlank),
        failed = false,
        titleRes = R.string.news_workflow_done,
    )
    WorkflowState.FAILED -> NewsNotice(
        id = "workflow:fail:${run.id}",
        kind = NewsKind.WORKFLOW_FAILED,
        title = "Workflow failed",
        body = run.error?.take(220) ?: run.name,
        sessionId = run.sessionKey,
        directory = run.directory.takeIf(String::isNotBlank),
        failed = true,
        titleRes = R.string.news_workflow_failed,
    )
    else -> null
}

fun parseEvent(data: String): Update? {
    val event = JsonParser.parseString(data).asJsonObject
    return when (val type = event.text("type")) {
        "openchamber:notification-stream-ready" -> Update()
        "openchamber:session-status" -> Update(questionsChanged = event.obj("properties")?.text("status") == "idle")
        "openchamber:render-later.updated", "openchamber:page-waiting", "openchamber:page-settled" ->
            Update(questionsChanged = true)
        "openchamber:workflow-run" -> {
            val run = event.obj("properties")?.obj("run")?.let { parseWorkflowRun(it) }
            Update(questionsChanged = true, workflowDirectory = run?.directory?.takeIf(String::isNotBlank),
                workflowRun = run, news = run?.let(::parseWorkflowNews))
        }
        "openchamber:routing.permission-held", "openchamber:routing.safety-skipped" -> {
            val hold = event.obj("properties")?.let { parsePermissionHoldEvent(type, it) }
            Update(questionsChanged = true, permissionHold = hold)
        }
        "openchamber:limit-failover" -> {
            val news = event.obj("properties")?.let(::parseFailoverNotice) ?: return null
            Update(news = news)
        }
        "openchamber:scheduled-task-ran" -> {
            val props = event.obj("properties") ?: return null
            val status = props.text("status") ?: return null
            val taskId = props.text("taskId") ?: return null
            val sessionId = props.text("sessionId")?.takeIf(identifier::matches)
            if (status == "error") {
                Update(news = NewsNotice(
                    id = "scheduled:error:$taskId:${props.number("ranAt") ?: 0}",
                    kind = NewsKind.SCHEDULED,
                    title = "Scheduled task failed",
                    body = taskId,
                    sessionId = sessionId,
                    failed = true,
                    titleRes = R.string.news_scheduled_failed,
                ))
            } else Update()
        }
        "openchamber:session-activity" -> if (event.getAsJsonObject("properties").text("phase") == "idle") null else Update()
        "openchamber:notification" -> {
            val info = event.getAsJsonObject("properties")
            val kind = info.text("kind")
            if (kind == "question") return Update(questionsChanged = true,
                workflowDirectory = info.text("directory")?.takeIf { info.text("workflowRunId") != null })
            if (kind == "pull-request") {
                val rawTitle = info.text("title")
                val title = rawTitle ?: "Pull request"
                val body = info.text("body").orEmpty()
                val tag = info.text("tag") ?: "pr:$title:$body"
                val url = info.text("itemUrl")?.takeIf { it.startsWith("https://") }
                val failed = tag.endsWith("-checks-failed") ||
                    title.contains("fail", ignoreCase = true) || title.contains("fall", ignoreCase = true)
                return Update(news = NewsNotice(
                    id = tag,
                    kind = NewsKind.PULL_REQUEST,
                    title = title.take(120),
                    body = body.take(240),
                    url = url,
                    directory = info.text("directory"),
                    failed = failed,
                    titleRes = if (rawTitle == null) R.string.news_pull_request else null,
                ))
            }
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
    val loopDetails: Map<String, LoopDetail> = emptyMap(),
    val machines: Map<String, MachineStatus> = emptyMap(),
    val workflows: List<WorkflowRun> = emptyList(),
    val news: NewsNotice? = null,
) {
    val active get() = sessions.filter { it.id != result?.session }
    val latest get() = result?.let { notice ->
        sessions.find { it.id == notice.session }?.let { Finished(it, notice) }
    }
    val lead get() = pending.firstOrNull()?.session ?: result?.session ?: active.firstOrNull()?.id
    val lineEnd: String get() {
        if (problem != null) return "OpenChamber"
        val id = lead
        val session = sessions.find { it.id == id }
        if (session != null) return session.project.ifBlank { session.machine }.take(80)
        news?.let { return it.body.ifBlank { "OpenChamber" }.take(80) }
        return "OpenChamber"
    }
    val summary get() = when {
        problem != null -> problem
        pending.isNotEmpty() -> "${pending.size} waiting for reply"
        result != null -> when {
            result.failed -> "Failed"
            latest?.isUpdate == true -> "Update"
            else -> "Done"
        }
        active.isEmpty() && workflows.isNotEmpty() -> if (workflows.size == 1) "1 active workflow" else "${workflows.size} active workflows"
        active.isEmpty() && news != null -> news.title
        active.isEmpty() -> "No active sessions"
        active.size == 1 -> "1 active session"
        else -> "${active.size} active sessions"
    }

    fun summary(context: Context): String = when {
        problem != null -> problem
        pending.isNotEmpty() -> context.resources.getQuantityString(R.plurals.pending_count, pending.size, pending.size)
        result != null -> context.getString(when {
            result.failed -> R.string.failed
            latest?.isUpdate == true -> R.string.lead_update_short
            else -> R.string.completed
        })
        active.isEmpty() && workflows.isNotEmpty() ->
            context.resources.getQuantityString(R.plurals.active_workflows, workflows.size, workflows.size)
        active.isEmpty() && news != null -> news.resolvedTitle(context)
        active.isEmpty() -> context.getString(R.string.no_active_sessions)
        else -> context.resources.getQuantityString(R.plurals.active_sessions, active.size, active.size)
    }

    fun machineStatus(session: Session): MachineStatus? = session.nodeId?.let { machines[it] }
    fun isUnheard(session: Session): Boolean = machineStatus(session)?.isUnheard == true
}

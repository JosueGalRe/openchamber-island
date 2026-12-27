package io.github.josuegalre.island

import com.google.gson.JsonObject
import java.time.Instant
import kotlin.math.roundToInt

data class SessionModel(val provider: String, val id: String, val tokens: Long? = null) {
    val key get() = "$provider/$id"
    fun percent(limit: Long?): Int? {
        if (tokens == null || tokens <= 0 || limit == null || limit <= 0) return null
        return (100.0 * tokens / limit).coerceAtMost(100.0).roundToInt()
    }
}

internal fun JsonObject.sessionModel(): SessionModel? {
    val model = obj("model") ?: return null
    return SessionModel(model.text("providerID") ?: return null, model.text("id") ?: return null)
}

internal data class CatalogModel(val name: String, val limit: Long?)

internal data class Window(val label: String, val remaining: Int?, val value: String?, val resetAt: Long?)
internal data class Quota(
    val provider: String,
    val windows: List<Window>,
    val providerId: String = provider,
    val machine: String? = null,
    val directory: String? = null,
)
internal data class QuotaScope(val machine: String?, val directory: String?)

internal fun distinctQuotas(quotas: List<Quota>): List<Quota> = quotas.filter { quota ->
    quota.providerId != "github-copilot-addon" || quotas.none {
        it.providerId == "github-copilot" && it.machine == quota.machine && it.windows == quota.windows
    }
}

internal fun JsonObject.quota(id: String, machine: String? = null, directory: String? = null): Quota {
    val usage = obj("usage")?.takeIf { get("ok")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean && it.asBoolean } == true }
    val windows = mutableListOf<Window>()
    fun read(group: JsonObject?, prefix: String = "") {
        for ((name, item) in group?.obj("windows")?.entrySet().orEmpty()) {
            val window = item.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            fun percent(key: String) = window[key]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                ?.asDouble?.takeIf { it.isFinite() }
            val remaining = percent("remainingPercent") ?: percent("usedPercent")?.let { 100 - it }
            val value = window.text("valueLabel")
            if (remaining == null && value == null) continue
            val reset = window.number("resetAt") ?: window.text("resetAt")?.let {
                runCatching { Instant.parse(it).toEpochMilli() }.getOrNull()
            }
            windows += Window(prefix + name, remaining?.coerceIn(0.0, 100.0)?.roundToInt(), value, reset)
        }
    }
    read(usage)
    for ((name, model) in usage?.obj("models")?.entrySet().orEmpty()) {
        if (model.isJsonObject) read(model.asJsonObject, "$name · ")
    }
    return Quota(text("providerName") ?: id, windows, providerId = id, machine = machine, directory = directory)
}

internal data class Completion(
    val id: String,
    val title: String,
    val outcome: String,
    val at: Long,
    val directory: String = "",
    val isLead: Boolean = false,
    val isOwned: Boolean = false,
) {
    val isUpdate get() = isLead && outcome == "succeeded"
}

internal data class Recap(val completed: List<Completion>, val requests: Set<String>) {
    fun current(board: Board, focus: Focus? = null): Recap? {
        val remaining = board.pending.map { it.key }.intersect(requests)
        val visible = if (focus == null) completed else completed.filter { focus.matches(it.id, it.directory) }
        return Recap(visible, remaining).takeIf { visible.isNotEmpty() || remaining.isNotEmpty() }
    }
}

internal fun JsonObject.directory() = obj("location")?.text("directory") ?: text("directory").orEmpty()
internal fun JsonObject.archived() = obj("time")?.number("archived") != null
internal fun JsonObject.workDone() = obj("metadata")?.obj("openchamber")?.obj("work")?.text("state") == "done"
internal fun JsonObject.isOwnedKind() = obj("metadata")?.obj("openchamber")?.text("kind") in listOf("operator-child", "workflow-agent")
internal fun JsonObject.isOwned() = text("parentID") != null || isOwnedKind()
internal fun JsonObject.isScheduled() = obj("metadata")?.obj("openchamber")?.text("kind") == "scheduled"
internal fun JsonObject.isLead() = !isOwned() &&
    obj("metadata")?.obj("openchamber")?.obj("lead") != null

// Matches OpenChamber's USER_SYNTHETIC_* markers plus lead handovers.
internal fun isUserSynthetic(metadata: JsonObject?): Boolean {
    if (metadata == null) return false
    if (listOf("openchamberLeadAnswer", "openchamberUiBlockAnswer", "openchamberContext")
        .any { metadata.get(it)?.let { value -> !value.isJsonNull } == true }) return true
    return metadata.text("source") in setOf("openchamber-page-answer", "openchamber-lead-handover")
}

internal fun JsonObject.sessionTitle(listing: List<ListedSession>? = null): String {
    val id = text("id")
    text("title")?.takeUnless { it == id }?.let { return it }
    val dir = directory()
    return listing?.firstOrNull { it.id == id && it.directory == dir }?.title
        ?: projectName(dir).ifBlank { "OpenChamber" }
}

internal fun JsonObject.parentId(): String? {
    val link = obj("metadata")?.obj("openchamber")
    val owner = link?.takeIf { it.text("kind") == "operator-child" && it.obj("remoteOwner") == null }
    return (text("parentID") ?: owner?.text("parentID"))?.takeIf { identifier.matches(it) && it != text("id") }
}

internal data class ListedSession(val id: String, val title: String, val parent: String?, val directory: String,
                                  val completed: Completion?)

internal fun listedSessions(page: JsonObject): List<ListedSession> =
    page["data"]?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { entry ->
        val session = entry.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
        if (session.archived()) return@mapNotNull null
        val id = session.text("id")?.takeIf(identifier::matches) ?: return@mapNotNull null
        val at = session.obj("time")?.number("idle")
        val outcome = session.text("outcome")
        val title = session.sessionTitle()
        val directory = session.directory()
        val done = if (at != null && at > 0 && outcome != null && outcome in listOf("succeeded", "failed", "interrupted"))
            Completion(id, title, outcome, at, directory, session.isLead(), session.isOwned()) else null
        ListedSession(id, title, session.parentId(), directory, done)
    }.orEmpty()

internal fun completions(list: List<ListedSession>, since: Long, until: Long) =
    list.mapNotNull { it.completed }
        .filter { !it.isOwned && it.at > since && it.at <= until }
        .sortedByDescending { it.at }.distinctBy { it.id }

internal fun Board.agents(list: List<ListedSession>): Map<String, List<ListedSession>> {
    val running = active.associateBy { it.id }
    val parents = list.associateBy { it.id }
    val children = running.values.map { ListedSession(it.id, it.title, it.parent, it.directory, null) }
    return (children + list).distinctBy { it.id }.filter { child ->
        val id = child.parent ?: return@filter false
        val parent = running[id] ?: return@filter child.id in running && id in parents
        if (parent.parent in running || parent.parent in parents) return@filter false
        if (child.id in running) return@filter true
        val start = turns[id]?.startedAt ?: return@filter false
        child.completed != null && child.completed.at >= start
    }.groupBy { requireNotNull(it.parent) }
}

enum class Warning { QUIET, COMMAND, LOOPING }

data class LoopDetail(val target: String, val failures: Int)

internal const val QUIET_MS = 5 * 60_000L
internal const val COMMAND_MS = 10 * 60_000L

internal data class Progress(val last: Long, val command: Long?, val looping: LoopDetail? = null) {
    fun warning(now: Long) = when {
        looping != null -> Warning.LOOPING
        command != null && now - command >= COMMAND_MS -> Warning.COMMAND
        now - last >= QUIET_MS -> Warning.QUIET
        else -> null
    }

    fun nextCheck(now: Long) = listOfNotNull(last + QUIET_MS, command?.plus(COMMAND_MS))
        .filter { it > now }.minOrNull()
}

// The hub can update lastUpdateAt just by checking a remote machine's status.
internal fun progress(message: JsonObject, turn: Turn, observed: Long): Progress? {
    val start = turn.startedAt ?: return null
    if (message.text("type") !in listOf("assistant", "user")) return null
    var last = maxOf(start, observed)
    var command: Long? = null
    fun track(time: JsonObject) {
        for (key in listOf("created", "firstToken", "streamed", "ran", "completed")) {
            last = maxOf(last, time.number(key) ?: 0)
        }
    }
    val time = message.obj("time") ?: return null
    if ((time.number("created") ?: return null) < start) return null
    track(time)
    if (message.text("type") == "user") return Progress(last, null)
    for (part in message.objects("content")) {
        val timing = part.obj("time") ?: continue
        track(timing)
        if (part.text("type") == "tool" && part.text("name") in listOf("bash", "shell") &&
            part.obj("state")?.text("status") == "running" && timing.number("completed") == null) {
            val ran = timing.number("ran") ?: timing.number("created") ?: continue
            if (ran >= start) command = minOf(command ?: ran, ran)
        }
    }
    return Progress(last, command, repeatedFailure(finishedTools(message)))
}

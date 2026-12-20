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
internal data class Quota(val provider: String, val windows: List<Window>)

internal fun JsonObject.quota(id: String): Quota {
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
    return Quota(text("providerName") ?: id, windows)
}

internal data class Completion(val id: String, val title: String, val outcome: String, val at: Long)
internal data class Recap(val completed: List<Completion>, val requests: Set<String>) {
    fun current(board: Board): Recap? {
        val remaining = board.pending.map { it.key }.intersect(requests)
        return copy(requests = remaining).takeIf { completed.isNotEmpty() || remaining.isNotEmpty() }
    }
}

internal fun completions(page: JsonObject, since: Long, until: Long): List<Completion> =
    page["data"]?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { entry ->
        val session = entry.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
        val id = session.text("id")?.takeIf(identifier::matches) ?: return@mapNotNull null
        val at = session.obj("time")?.number("idle") ?: return@mapNotNull null
        val outcome = session.text("outcome") ?: return@mapNotNull null
        if (at <= since || at > until || outcome !in listOf("succeeded", "failed", "interrupted")) return@mapNotNull null
        Completion(id, session.text("title") ?: id, outcome, at)
    }.orEmpty().sortedByDescending { it.at }.distinctBy { it.id }

enum class Warning { QUIET, COMMAND }

internal const val QUIET_MS = 5 * 60_000L
internal const val COMMAND_MS = 10 * 60_000L

internal data class Progress(val last: Long, val command: Long?) {
    fun warning(now: Long) = when {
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
    return Progress(last, command)
}

package io.github.josuegalre.island

import com.google.gson.JsonObject
import java.time.Instant

internal object MachinePath {
    private val pattern = Regex("""^/nodes/([0-9a-f]{12})(/.*)?$""")
    private val drive = Regex("""^[A-Za-z]:(/.*)?$""")

    fun split(directory: String): Pair<String, String>? {
        val match = pattern.matchEntire(directory) ?: return null
        val nodeId = match.groupValues[1]
        val rest = match.groupValues[2]
        if (rest.length <= 1) return nodeId to "/"
        val withoutLeading = rest.substring(1)
        return nodeId to if (drive.matches(withoutLeading)) withoutLeading else rest
    }

    fun nodeId(directory: String): String? = split(directory)?.first

    fun settings(nodeId: String): String = "/nodes/$nodeId@settings"
}

data class MachineSlots(val total: Int, val free: Int)

enum class MachineReach { ONLINE, CHECKING, STALE, UNREACHABLE, REFUSED, NEEDS_UPDATE }

data class MachineMark(
    val id: String,
    val name: String,
    val reach: String = "checking",
    val route: String? = null,
    val state: String = "unknown",
    val slots: MachineSlots? = null,
    val lastSeenAt: Long? = null,
    val error: String? = null,
    val reachKnown: Boolean = false,
) {
    // Merges supplementary details (e.g. from the other endpoint) while keeping this instance's fresh status.
    fun adding(details: MachineMark?): MachineMark {
        if (details == null) return this
        return copy(
            name = name.takeIf { it.isNotBlank() && it != id } ?: details.name,
            reach = if (reachKnown || !details.reachKnown) reach else details.reach,
            reachKnown = reachKnown || details.reachKnown,
            route = route ?: details.route,
            state = if (state != "unknown") state else details.state,
            slots = slots ?: details.slots,
            lastSeenAt = lastSeenAt ?: details.lastSeenAt,
            error = error ?: details.error,
        )
    }

    fun toStatus(): MachineStatus {
        val status = when (reach) {
            "online" -> if (state == "stale") MachineReach.STALE else MachineReach.ONLINE
            "checking" -> MachineReach.CHECKING
            "refused" -> MachineReach.REFUSED
            "needs_update" -> MachineReach.NEEDS_UPDATE
            else -> MachineReach.UNREACHABLE
        }
        return MachineStatus(id, name, status, slots, lastSeenAt, error)
    }
}

data class MachineStatus(
    val id: String,
    val name: String,
    val reach: MachineReach,
    val slots: MachineSlots? = null,
    val lastSeenAt: Long? = null,
    val error: String? = null,
) {
    val isUnheard get() = reach == MachineReach.UNREACHABLE || reach == MachineReach.REFUSED || reach == MachineReach.NEEDS_UPDATE
    val isOutOfDate get() = isUnheard || reach == MachineReach.STALE
}

class MachineUnheard(val machine: String, val reach: MachineReach = MachineReach.UNREACHABLE) : Exception()

internal fun parseMachineMark(record: JsonObject): MachineMark? {
    val id = record.text("id") ?: return null
    val name = record.text("name") ?: id
    val explicitReach = record.text("reach")
    val reach = explicitReach ?: "checking"
    val route = record.text("route")
    val state = record.text("state") ?: "unknown"
    val slotsObj = record.obj("slots")
    val total = slotsObj?.number("total")?.takeIf { it in 0..Int.MAX_VALUE }?.toInt()
    val free = slotsObj?.number("free")?.takeIf { it in 0..Int.MAX_VALUE }?.toInt()
    val slots = if (total != null && free != null) MachineSlots(total, free) else null
    val lastSeenAt = record.number("lastSeenAt") ?: record.text("lastSeenAt")?.let {
        runCatching { Instant.parse(it).toEpochMilli() }.getOrNull()
    }
    val error = record.text("error")
    return MachineMark(id, name, reach, route, state, slots, lastSeenAt, error, reachKnown = explicitReach != null)
}

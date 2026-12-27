package io.github.josuegalre.island

import com.google.gson.JsonObject

enum class WorkflowState(val wire: String) {
    AWAITING_APPROVAL("awaiting-approval"),
    RUNNING("running"),
    WAITING("waiting"),
    COMPLETED("completed"),
    FAILED("failed"),
    STOPPED("stopped"),
    DECLINED("declined");

    companion object {
        fun parse(value: String?): WorkflowState? = entries.firstOrNull { it.wire == value }
    }
}

data class WorkflowRun(
    val id: String,
    val name: String,
    val parentSessionId: String?,
    val directory: String,
    val machine: String = "",
    val state: WorkflowState,
    val phases: List<String> = emptyList(),
    val currentPhase: String? = null,
    val agentsTotal: Int = 0,
    val agentsDone: Int = 0,
    val agentsFailed: Int = 0,
    val error: String? = null,
    val resultPreview: String? = null,
    val origin: String? = null,
    val source: JsonObject = JsonObject(),
) {
    val isActive get() = state == WorkflowState.AWAITING_APPROVAL ||
        state == WorkflowState.RUNNING || state == WorkflowState.WAITING
    val sessionKey get() = parentSessionId ?: "workflow-run:$id"
    val phaseIndex: Int? get() = currentPhase?.let { name -> phases.indexOf(name).takeIf { it >= 0 }?.plus(1) }

    fun approvalAsk(): Ask? {
        if (state != WorkflowState.AWAITING_APPROVAL) return null
        val context = phases.takeIf { it.isNotEmpty() }?.joinToString(" → ")
        return Ask(
            session = sessionKey,
            id = id,
            kind = "workflow-approval",
            description = name,
            permissions = listOf(Choice("Rechazar", "decline"), Choice("Aprobar", "approve")),
            source = source,
            context = context,
        )
    }
}

internal fun parseWorkflowRun(run: JsonObject, machine: String = ""): WorkflowRun? {
    val id = run.text("id")?.takeIf(identifier::matches) ?: return null
    val name = run.text("name") ?: id
    val state = WorkflowState.parse(run.text("state")) ?: return null
    val directory = run.text("directory").orEmpty()
    val parentSessionId = run.text("parentSessionId")?.takeIf(identifier::matches)
    val phases = run["phases"]?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { it.string()?.takeIf(String::isNotBlank) }.orEmpty()
    val agents = run["agents"]?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject?.text("state") }.orEmpty()
    return WorkflowRun(
        id = id,
        name = name,
        parentSessionId = parentSessionId,
        directory = directory,
        machine = machine,
        state = state,
        phases = phases,
        currentPhase = run.text("currentPhase"),
        agentsTotal = agents.size,
        agentsDone = agents.count { it == "completed" },
        agentsFailed = agents.count { it == "failed" },
        error = run.text("error"),
        resultPreview = run.text("resultPreview"),
        origin = run.text("origin"),
        source = run,
    )
}

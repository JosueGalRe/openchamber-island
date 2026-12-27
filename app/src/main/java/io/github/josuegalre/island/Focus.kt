package io.github.josuegalre.island

import java.security.MessageDigest

internal data class Focus(val key: String) {
    val project get() = key.startsWith("project:")

    fun matches(id: String, directory: String) = if (project)
        directory.isNotBlank() && this == forProject(directory) else key == id

    fun matches(session: Session) = matches(session.id, session.directory)

    companion object {
        // Keep the machine-qualified path out of preferences.
        fun forProject(directory: String): Focus {
            val hash = MessageDigest.getInstance("SHA-256").digest(directory.toByteArray())
            return Focus("project:" + hash.toHexString())
        }
    }
}

internal fun Board.focused(focus: Focus?): Board {
    if (focus == null) return this
    val requests = pending.map { it.session }.toSet()
    val visible = sessions.filter { it.id in requests || focus.matches(it) }
    val ids = visible.map { it.id }.toSet()
    val visibleWorkflows = workflows.filter { focus.matches(it.sessionKey, it.directory) }
    val visibleNews = news?.takeIf { item ->
        item.sessionId in ids || (item.directory != null && focus.matches(item.sessionId.orEmpty(), item.directory))
    }
    return copy(
        sessions = visible,
        result = result?.takeIf { it.session in ids },
        recent = recent.filter { focus.matches(it.session) },
        pinned = pinned?.takeIf(focus::matches),
        warnings = warnings.filterKeys { it in ids },
        loopDetails = loopDetails.filterKeys { it in ids },
        turns = turns.filterKeys { it in ids },
        workflows = visibleWorkflows,
        news = visibleNews,
    )
}

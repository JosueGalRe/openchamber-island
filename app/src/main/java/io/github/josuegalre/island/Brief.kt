package io.github.josuegalre.island

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun Pin(session: Session, pinned: Boolean, onPin: (Session?) -> Unit) {
    IconToggleButton(checked = pinned, onCheckedChange = { onPin(if (it) session else null) },
        modifier = Modifier.size(48.dp)) {
        Crossfade(pinned, animationSpec = tween(150), label = "Fijar") {
            Icon(painterResource(if (it) R.drawable.pinned else R.drawable.pin),
                stringResource(if (it) R.string.unpin_session else R.string.pin_session, session.title),
                tint = if (it) Orange else Muted)
        }
    }
}

@Composable
internal fun Outcome(item: Completion) {
    val (label, color) = when {
        item.outcome == "failed" -> R.string.failed to Red
        item.outcome == "interrupted" -> R.string.interrupted to Muted
        item.isUpdate -> R.string.lead_update_short to Blue
        else -> R.string.completed to Green
    }
    Text(stringResource(label), color = color, fontSize = 13.sp)
}

@Composable
internal fun RecapCard(recap: Recap, board: Board, onOpen: (String) -> Unit, onAsk: (Ask) -> Unit,
                       onDismiss: () -> Unit, onPin: ((Session?) -> Unit)?) {
    Column(Modifier.fillMaxWidth().background(Color(0xFF1C1D1F), RoundedCornerShape(16.dp))
        .padding(horizontal = 14.dp).padding(top = 12.dp)) {
        Text(stringResource(R.string.recap), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        for (ask in board.pending.filter { it.key in recap.requests }) {
            val session = board.sessions.find { it.id == ask.session } ?: continue
            Row(Modifier.fillMaxWidth().clickable { onAsk(ask) }.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(session.title, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(session.origin, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(stringResource(ask.titleRes), color = Orange, fontSize = 13.sp)
                if (!session.standalone && onPin != null) Pin(session, board.pinned?.id == session.id, onPin)
            }
        }
        for (item in recap.completed) {
            Row(Modifier.fillMaxWidth().clickable { onOpen(item.id) }.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(item.title, Modifier.weight(1f), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Outcome(item)
            }
        }
        TextButton(onDismiss, Modifier.fillMaxWidth()) { Text(stringResource(R.string.dismiss_recap), color = Muted) }
    }
}

private data class MachineQuotaSection(
    val machine: String?,
    val providers: List<String>?,
    val quotas: List<Quota>,
)

@Composable
internal fun Quotas(hub: Hub?, revision: Int) {
    var loading by remember(hub, revision) { mutableStateOf(true) }
    val sections by produceState<List<MachineQuotaSection>>(emptyList(), hub, revision) {
        if (hub == null) {
            value = listOf(MachineQuotaSection(
                machine = null,
                providers = listOf("OpenAI"),
                quotas = listOf(Quota("OpenAI", listOf(Window("5h", 74, null, System.currentTimeMillis() + 7_200_000)))),
            ))
            loading = false
            return@produceState
        }
        loading = true
        val scopes = hub.quotaScopes()
        value = coroutineScope {
            scopes.map { scope ->
                async {
                    val providers = hub.quotaProviders(scope.directory)
                    val loaded = providers.orEmpty().map { id ->
                        async { hub.quota(id, scope.directory, scope.machine) }
                    }.map { it.await() }
                    MachineQuotaSection(scope.machine, providers, distinctQuotas(loaded))
                }
            }.map { it.await() }
        }
        loading = false
    }
    val formatter = remember { DateTimeFormatter.ofPattern("dd/MM · HH:mm").withZone(ZoneId.systemDefault()) }
    Text(stringResource(R.string.quota_title), color = Muted, fontSize = 13.sp)
    if (loading) {
        Text(stringResource(R.string.quota_loading), fontSize = 14.sp)
        return
    }
    val visible = sections.filterIndexed { idx, section -> idx == 0 || !section.providers.isNullOrEmpty() }
    val showHeaders = visible.size > 1
    if (visible.isEmpty() || (visible.size == 1 && visible.first().providers.isNullOrEmpty())) {
        val first = visible.firstOrNull()
        Text(stringResource(if (first?.providers == null) R.string.quota_missing else R.string.quota_empty), fontSize = 14.sp)
        return
    }
    for (section in visible) {
        if (showHeaders && !section.machine.isNullOrBlank()) {
            Text(section.machine, color = Orange, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 4.dp))
        }
        if (section.providers.isNullOrEmpty()) {
            Text(stringResource(if (section.providers == null) R.string.quota_missing else R.string.quota_empty),
                color = Muted, fontSize = 13.sp)
            continue
        }
        for (entry in section.quotas) key("${section.machine}:${entry.providerId}") {
            Text(entry.provider, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            if (entry.windows.isEmpty()) {
                Text(stringResource(R.string.quota_missing), color = Muted, fontSize = 13.sp)
            }
            for (window in entry.windows) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(window.label, fontSize = 14.sp)
                        window.resetAt?.let {
                            Text(stringResource(R.string.quota_reset, formatter.format(Instant.ofEpochMilli(it))),
                                color = Muted, fontSize = 13.sp)
                        }
                    }
                    val remaining = window.remaining
                    Text(if (remaining == null) window.value.orEmpty() else stringResource(R.string.quota_remaining, remaining),
                        color = if (remaining != null && remaining <= 10) Orange else Color.White,
                        fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                }
            }
        }
    }
}

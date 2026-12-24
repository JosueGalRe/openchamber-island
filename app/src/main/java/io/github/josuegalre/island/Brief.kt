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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    val (label, color) = when (item.outcome) {
        "failed" -> R.string.failed to Red
        "interrupted" -> R.string.interrupted to Muted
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
                    Text(session.title, fontSize = 14.sp)
                    Text(session.origin, color = Muted, fontSize = 13.sp)
                }
                Text(ask.title, color = Orange, fontSize = 13.sp)
                if (!session.standalone && onPin != null) Pin(session, board.pinned?.id == session.id, onPin)
            }
        }
        for (item in recap.completed) {
            Row(Modifier.fillMaxWidth().clickable { onOpen(item.id) }.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(item.title, Modifier.weight(1f), fontSize = 14.sp)
                Outcome(item)
            }
        }
        TextButton(onDismiss, Modifier.fillMaxWidth()) { Text(stringResource(R.string.dismiss_recap), color = Muted) }
    }
}

@Composable
internal fun Quotas(hub: Hub?, revision: Int) {
    var loading by remember(hub, revision) { mutableStateOf(true) }
    val providers by produceState<List<String>?>(null, hub, revision) {
        value = if (hub == null) listOf("OpenAI") else hub.quotaProviders()
        loading = false
    }
    val formatter = remember { DateTimeFormatter.ofPattern("dd/MM · HH:mm").withZone(ZoneId.systemDefault()) }
    Text(stringResource(R.string.quota_title), color = Muted, fontSize = 13.sp)
    if (providers.isNullOrEmpty()) {
        Text(stringResource(when {
            loading -> R.string.quota_loading
            providers == null -> R.string.quota_missing
            else -> R.string.quota_empty
        }), fontSize = 14.sp)
    }
    for (id in providers.orEmpty()) key(id) {
        val quota by produceState<Quota?>(null, hub, revision) {
            value = hub?.quota(id) ?: Quota(id, listOf(Window("5h", 74, null, System.currentTimeMillis() + 7_200_000)))
        }
        val entry = quota
        Text(entry?.provider ?: id, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        if (entry == null || entry.windows.isEmpty()) {
            Text(stringResource(if (entry == null) R.string.quota_loading else R.string.quota_missing),
                color = Muted, fontSize = 13.sp)
        }
        for (window in entry?.windows.orEmpty()) {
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

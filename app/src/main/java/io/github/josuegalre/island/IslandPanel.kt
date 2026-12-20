package io.github.josuegalre.island

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch

val Orange = Color(0xFFFFAE58)
val Green = Color(0xFF71DEA2)
val Red = Color(0xFFFFAAA5)
val Muted = Color(0xFFB7B7BD)
val Wash = Color(0xFF242426)

fun Context.openSession(id: String) {
    val link = Uri.Builder().scheme("openchamber").authority("session").appendPath(id).build()
    try {
        startActivity(Intent(Intent.ACTION_VIEW, link).setPackage("com.openchamber.app")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, "Instalá OpenChamber para abrir la sesión.", Toast.LENGTH_SHORT).show()
    }
}

@Composable
internal fun BriefCard(icon: Int, summary: String, square: Boolean, modifier: Modifier) {
    // Brief fixes wide cards at 64dp. With ellipsis, autoSize alone can clip descenders.
    val density = LocalDensity.current
    val titleSize = with(density) { 22.dp.toSp().value.coerceIn(10f, 15f).sp }
    val summarySize = with(density) { 19.dp.toSp().value.coerceIn(9f, 13f).sp }
    val symbol: @Composable () -> Unit = { Image(painterResource(icon), null, Modifier.size(32.dp)) }
    Row(modifier.padding(horizontal = if (square) 12.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!square) symbol()
        Column {
            if (square) {
                symbol()
                Spacer(Modifier.height(12.dp))
            }
            Text(stringResource(R.string.brief_title), color = Color.White, fontWeight = FontWeight.SemiBold,
                lineHeight = 1.33.em, autoSize = TextAutoSize.StepBased(10.sp, titleSize),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(summary, color = Muted, lineHeight = 1.38.em, autoSize = TextAutoSize.StepBased(9.sp, summarySize),
                maxLines = if (square) 2 else 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun Subject(session: Session) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Image(painterResource(R.drawable.cube), null, Modifier.size(32.dp))
        Column {
            Text(session.title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Text(session.project.ifBlank { session.id }, color = Muted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun Action(label: String, modifier: Modifier = Modifier, accent: Boolean = false,
                   reject: Boolean = false, description: String? = null, onClick: () -> Unit) {
    Button(onClick, modifier.heightIn(min = 48.dp), colors = ButtonDefaults.buttonColors(
        containerColor = if (accent) Orange else Wash,
        contentColor = if (accent) Color.Black else if (reject) Red else Color.White
    ), shape = if (description == null) ButtonDefaults.shape else RoundedCornerShape(16.dp),
        contentPadding = PaddingValues(horizontal = if (description == null) 12.dp else 16.dp, vertical = 8.dp)) {
        if (description == null) Text(label, fontSize = 15.sp)
        else Column(Modifier.fillMaxWidth()) {
            Text(label, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(description, color = Muted, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Normal)
        }
    }
}

@Composable
private fun PanelBody(maxHeight: Dp, padding: Dp, tint: Color, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    fun page(direction: Int) {
        val step = scroll.viewportSize * 4 / 5
        scope.launch { scroll.animateScrollTo((scroll.value + direction * step).coerceIn(0, scroll.maxValue)) }
    }
    Column(Modifier.fillMaxWidth().background(Color.Black)
        .background(Brush.verticalGradient(listOf(Color.Black, tint.copy(alpha = .055f))))
        .padding(bottom = padding)) {
        Column(Modifier.fillMaxWidth().heightIn(max = maxHeight).verticalScroll(scroll)
            .padding(horizontal = padding).padding(top = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
        // Essentials 23.1 consumes swipes and only forwards taps to the remote surface.
        if (scroll.viewportSize > 0 && scroll.maxValue > 0) {
            Row(Modifier.fillMaxWidth().padding(horizontal = padding)) {
                TextButton({ page(-1) }, Modifier.weight(1f), enabled = scroll.canScrollBackward) {
                    Text(stringResource(R.string.scroll_up))
                }
                TextButton({ page(1) }, Modifier.weight(1f), enabled = scroll.canScrollForward) {
                    Text(stringResource(R.string.scroll_down))
                }
            }
        }
    }
}

private data class Stop(val session: Session, val startedAt: Long)

@Composable
private fun activityLabel(tool: Tool?, retrying: Boolean): String {
    if (retrying) return stringResource(R.string.retrying)
    if (tool == null) return stringResource(R.string.session_in_progress)
    val target = tool.target
    return when {
        target.isNullOrBlank() && (tool.name == "patch" || tool.name == "apply_patch") -> stringResource(R.string.editing_files)
        target.isNullOrBlank() -> stringResource(R.string.working_with, tool.name)
        tool.name == "bash" || tool.name == "shell" -> stringResource(R.string.running_command, target)
        tool.name == "read" -> stringResource(R.string.reading_file, target)
        else -> stringResource(R.string.editing_file, target)
    }
}

@Composable
private fun Elapsed(start: Long, offset: Long) {
    val owner = LocalLifecycleOwner.current
    val seconds by produceState(0L, owner, start, offset) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val elapsed = (System.currentTimeMillis() + offset - start).coerceAtLeast(0)
                value = elapsed / 1000
                delay(1000 - elapsed % 1000)
            }
        }
    }
    Text("${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}",
        color = Muted, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
}

@Composable
private fun SessionList(board: Board, hub: Hub?, onRefresh: () -> Unit, onOpen: (String) -> Unit,
                        onAsk: (Ask) -> Unit, onResult: (Finished) -> Unit, onStop: ((Stop) -> Unit)?) {
    val running = board.active.filter { session ->
        session.directory.isNotBlank() && board.pending.none { it.session == session.id }
    }
    var revision by remember { mutableIntStateOf(0) }
    val tools by produceState(emptyMap<String, Tool?>(), hub, running, board.turns, revision) {
        value = emptyMap()
        if (hub != null && running.isNotEmpty()) {
            hub.tools(running).conflate().catch { emit(emptyMap()) }.collect { value = it }
            value = emptyMap()
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(board.summary, Modifier.weight(1f), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        TextButton(onClick = { revision++; onRefresh() }) { Text(stringResource(R.string.refresh), color = Muted) }
    }
    for (entry in board.active) {
        val requests = board.pending.filter { it.session == entry.id }
        for (request in requests.ifEmpty { listOf(null) }) {
            val turn = board.turns[entry.id]
            val start = turn?.startedAt?.takeIf { request == null }
            key(entry.id, request?.key) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).clickable {
                        if (request != null) onAsk(request) else onOpen(entry.id)
                    }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        Image(painterResource(if (request != null) R.drawable.hand else R.drawable.cube),
                            null, Modifier.size(21.dp))
                        Column(Modifier.weight(1f).padding(start = 10.dp)) {
                            Text(entry.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            if (request != null) Text("${entry.machine} · ${request.title}", color = Orange, fontSize = 13.sp)
                            else {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(entry.machine, color = Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
                                    if (start != null) Elapsed(start, board.clockOffset)
                                }
                                Crossfade(activityLabel(tools[entry.id], turn?.retrying == true),
                                    animationSpec = tween(150), label = "Actividad") {
                                    Text(it, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    if (start != null && entry.directory.isNotBlank() && onStop != null) {
                        IconButton(onClick = { onStop(Stop(entry, start)) }) {
                            Icon(painterResource(R.drawable.stop),
                                contentDescription = stringResource(R.string.stop_session, entry.title), tint = Red)
                        }
                    }
                }
            }
        }
    }
    val recent = board.recent.ifEmpty { listOfNotNull(board.latest) }
    if (recent.isNotEmpty()) Text(stringResource(R.string.recent), color = Muted, fontSize = 13.sp)
    for (item in recent) {
        val notice = item.notice
        Row(Modifier.fillMaxWidth().clickable { onResult(item) }.heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(if (notice.failed) R.drawable.failure else R.drawable.success), null, Modifier.size(21.dp))
            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                Text(item.session.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text("${item.session.machine} · ${notice.message}", color = if (notice.failed) Red else Muted,
                    fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun Changes(files: List<FileChange>) {
    val added = files.sumOf { it.additions.toLong() }
    val removed = files.sumOf { it.deletions.toLong() }
    val label = pluralStringResource(R.plurals.files_changed, files.size, files.size, added, removed)
    var expanded by remember { mutableStateOf(false) }
    Action(label, Modifier.fillMaxWidth()) { expanded = !expanded }
    if (expanded) {
        for (file in files) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(file.path, Modifier.weight(1f), fontSize = 13.sp)
                Text(stringResource(R.string.file_delta, file.additions, file.deletions),
                    color = Muted, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

@Composable
fun IslandPanel(
    board: Board,
    padding: Dp = 16.dp,
    onRefresh: () -> Unit,
    onOpen: (String) -> Unit,
    hub: Hub? = null,
    onStop: (suspend (Session, Long) -> Unit)? = null,
    demoChanges: List<FileChange>? = null,
    onReply: suspend (Session, Ask, String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val turnChanged = stringResource(R.string.turn_changed)
    val stopUnknown = stringResource(R.string.stop_unknown)
    // Keep one request pinned: an incoming event must never replace a button under a finger.
    var selected by remember { mutableStateOf(board.pending.firstOrNull()) }
    var finished by remember { mutableStateOf(board.latest.takeIf { selected == null }) }
    var stopping by remember { mutableStateOf<Stop?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val ask = selected
    val result = finished?.notice
    val stop = stopping
    val session = finished?.session ?: board.sessions.find { it.id == ask?.session }
    val tint = when {
        board.problem != null || result?.failed == true || stop != null -> Red
        ask != null -> Orange
        result != null -> Green
        else -> Color.White
    }
    fun list() {
        selected = null
        finished = null
        stopping = null
        feedback = null
        failed = false
    }
    fun submit(action: suspend () -> String) {
        if (sending || feedback != null) return
        sending = true
        scope.launch {
            try {
                feedback = action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                feedback = when {
                    e is TurnChanged -> turnChanged
                    stop != null -> stopUnknown
                    else -> e.explanation()
                }
            } finally {
                sending = false
            }
        }
    }
    fun answer(session: Session, ask: Ask, choice: Choice) = submit {
        onReply(session, ask, choice.value)
        when {
            ask.kind == "form" -> "Respuesta: ${choice.label}"
            choice.value == "once" -> "Permitido una vez"
            else -> "Permiso rechazado"
        }
    }
    MaterialTheme(colorScheme = darkColorScheme(primary = Orange, onPrimary = Color.Black)) {
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            key(ask?.key, finished, stop) {
                val maxHeight = if (ask?.kind == "form") 480.dp else 390.dp
                PanelBody(maxHeight, padding, tint) {
                    if (board.problem != null) {
                        Text(board.problem, color = Red)
                        Action(stringResource(R.string.refresh), Modifier.fillMaxWidth(), onClick = onRefresh)
                    } else if (feedback != null || sending) {
                        Crossfade(feedback, animationSpec = tween(150), label = "Respuesta") {
                            Text(it ?: "Enviando…", color = if (failed) Red else Green, fontWeight = FontWeight.SemiBold)
                        }
                        if (!sending) Action(stringResource(R.string.view_sessions), Modifier.fillMaxWidth(), onClick = ::list)
                    } else if (stop != null && onStop != null) {
                        val stopped = stringResource(R.string.stopped)
                        Text(stringResource(R.string.confirm_stop), fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                        Subject(stop.session)
                        Text(stringResource(R.string.stop_explanation, stop.session.machine), color = Muted, fontSize = 15.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Action(stringResource(R.string.cancel), Modifier.weight(1f), onClick = ::list)
                            Action(stringResource(R.string.stop), Modifier.weight(1f), reject = true) {
                                submit {
                                    onStop(stop.session, stop.startedAt)
                                    stopped
                                }
                            }
                        }
                    } else if (ask != null && (ask !in board.pending || session == null)) {
                        Text("La solicitud ya no está disponible.", color = Muted)
                        Action(stringResource(R.string.view_sessions), Modifier.fillMaxWidth(), onClick = ::list)
                    } else if (session != null && (ask != null || result != null)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val icon = if (ask != null) R.drawable.hand else if (result?.failed == true) R.drawable.failure else R.drawable.success
                            Image(painterResource(icon), null, Modifier.size(19.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(ask?.title ?: if (result?.failed == true) "Error" else "Listo",
                                Modifier.weight(1f), color = tint, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text(session.machine, Modifier.weight(1f), color = Muted, fontSize = 13.sp,
                                textAlign = androidx.compose.ui.text.style.TextAlign.End)
                        }
                        Subject(session)
                        val command = ask?.kind == "permission" && ask.choices.isNotEmpty()
                        val message = if (ask != null) ask.description else {
                            val notice = requireNotNull(result)
                            val text by produceState(notice.message, session) {
                                value = hub?.resultText(session, notice) ?: notice.message
                            }
                            text
                        }
                        Text(message,
                            if (command) Modifier.fillMaxWidth().background(Color(0xFF1C1D1F), RoundedCornerShape(14.dp))
                                .padding(12.dp) else Modifier,
                            fontSize = if (command) 14.sp else 15.sp,
                            fontFamily = if (command) FontFamily.Monospace else FontFamily.Default)
                        if (ask != null && ask.choices.isNotEmpty() && session.directory.isNotBlank()) {
                            if (ask.kind == "permission") {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Action("Rechazar", Modifier.weight(1f), reject = true) { answer(session, ask, ask.choices.first()) }
                                    Action("Permitir una vez", Modifier.weight(1.55f), accent = true) { answer(session, ask, ask.choices.last()) }
                                }
                            } else {
                                ask.choices.forEach { choice ->
                                    Action(choice.label, Modifier.fillMaxWidth(), description = choice.description) {
                                        answer(session, ask, choice)
                                    }
                                }
                                if (ask.allowCustom) {
                                    TextButton(onClick = { onOpen(session.id) }, modifier = Modifier.fillMaxWidth()) {
                                        Text(stringResource(R.string.other_answer))
                                    }
                                }
                            }
                        } else Action(stringResource(R.string.open_session), Modifier.fillMaxWidth()) { onOpen(session.id) }
                        if (board.active.size > 1 || board.pending.size > 1 || result != null || board.recent.isNotEmpty()) {
                            TextButton(onClick = ::list, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.view_sessions), color = Muted)
                            }
                        }
                        if (result != null) {
                            val files by produceState(demoChanges, session) {
                                if (hub != null) value = hub.changes(session, result)
                            }
                            files?.let {
                                if (it.isEmpty()) Text(stringResource(R.string.no_changes), color = Muted, fontSize = 13.sp)
                                else Changes(it)
                            }
                        }
                    } else {
                        SessionList(board, hub, onRefresh, onOpen, { selected = it }, { finished = it },
                            if (onStop == null) null else { target -> stopping = target })
                    }
                }
            }
        }
    }
}

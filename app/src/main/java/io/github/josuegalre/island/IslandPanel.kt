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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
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

@Composable
fun IslandPanel(
    board: Board,
    padding: Dp = 16.dp,
    onRefresh: () -> Unit,
    onOpen: (String) -> Unit,
    loadResult: suspend (Session, ResultNotice) -> String = { _, notice -> notice.message },
    onReply: suspend (Session, Ask, String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    // Keep one request pinned: an incoming event must never replace a button under a finger.
    var selected by remember { mutableStateOf(board.pending.firstOrNull()) }
    var showResult by remember { mutableStateOf(selected == null && board.result != null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val ask = selected
    val result = board.result?.takeIf { showResult && ask == null }
    val session = board.sessions.find { it.id == (ask?.session ?: result?.session) }
    val tint = when {
        board.problem != null || result?.failed == true -> Red
        ask != null -> Orange
        result != null -> Green
        else -> Color.White
    }
    fun list() {
        selected = null
        showResult = false
        feedback = null
        failed = false
    }
    fun submit(session: Session, ask: Ask, choice: Choice) {
        if (sending || feedback != null) return
        sending = true
        scope.launch {
            try {
                onReply(session, ask, choice.value)
                feedback = when {
                    ask.kind == "form" -> "Respuesta: ${choice.label}"
                    choice.value == "once" -> "Permitido una vez"
                    else -> "Permiso rechazado"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                feedback = e.explanation()
            } finally {
                sending = false
            }
        }
    }
    MaterialTheme(colorScheme = darkColorScheme(primary = Orange, onPrimary = Color.Black)) {
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            key(ask?.key, result) {
                val maxHeight = if (ask?.kind == "form") 480.dp else 390.dp
                PanelBody(maxHeight, padding, tint) {
                    if (feedback != null || sending) {
                        Crossfade(feedback, animationSpec = tween(150), label = "Respuesta") {
                            Text(it ?: "Enviando…", color = if (failed) Red else Green, fontWeight = FontWeight.SemiBold)
                        }
                        if (!sending) Action("Ver sesiones", Modifier.fillMaxWidth(), onClick = ::list)
                    } else if (board.problem != null) {
                        Text(board.problem, color = Red)
                        Action("Actualizar", Modifier.fillMaxWidth(), onClick = onRefresh)
                    } else if (ask != null && (ask !in board.pending || session == null)) {
                        Text("La solicitud ya no está disponible.", color = Muted)
                        Action("Ver sesiones", Modifier.fillMaxWidth(), onClick = ::list)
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
                            val text by produceState(notice.message, session) { value = loadResult(session, notice) }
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
                                    Action("Rechazar", Modifier.weight(1f), reject = true) { submit(session, ask, ask.choices.first()) }
                                    Action("Permitir una vez", Modifier.weight(1.55f), accent = true) { submit(session, ask, ask.choices.last()) }
                                }
                            } else {
                                ask.choices.forEach { choice ->
                                    Action(choice.label, Modifier.fillMaxWidth(), description = choice.description) {
                                        submit(session, ask, choice)
                                    }
                                }
                                if (ask.allowCustom) {
                                    TextButton(onClick = { onOpen(session.id) }, modifier = Modifier.fillMaxWidth()) {
                                        Text(stringResource(R.string.other_answer))
                                    }
                                }
                            }
                        } else Action("Abrir en OpenChamber", Modifier.fillMaxWidth()) { onOpen(session.id) }
                        if (board.active.size > 1 || board.pending.size > 1 || result != null) {
                            TextButton(onClick = ::list, modifier = Modifier.fillMaxWidth()) { Text("Ver sesiones", color = Muted) }
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(board.summary, Modifier.weight(1f), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                            TextButton(onClick = onRefresh) { Text("Actualizar", color = Muted) }
                        }
                        for (entry in board.sessions) {
                            val requests = board.pending.filter { it.session == entry.id }
                            for (request in requests.ifEmpty { listOf(null) }) {
                                val done = board.result?.session == entry.id
                                val label = request?.title ?: when {
                                    !done -> "En curso"
                                    board.result?.failed == true -> "Error"
                                    else -> "Listo"
                                }
                                Row(Modifier.fillMaxWidth().clickable {
                                    when {
                                        request != null -> selected = request
                                        done -> showResult = true
                                        else -> onOpen(entry.id)
                                    }
                                }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Image(painterResource(if (request != null) R.drawable.hand else R.drawable.cube),
                                        null, Modifier.size(21.dp))
                                    Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                        Text(entry.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                        Text("${entry.machine} · $label", color = if (request != null) Orange else Muted, fontSize = 13.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

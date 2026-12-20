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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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
                   reject: Boolean = false, onClick: () -> Unit) {
    Button(onClick, modifier.heightIn(min = 48.dp), colors = ButtonDefaults.buttonColors(
        containerColor = if (accent) Orange else Wash,
        contentColor = if (accent) Color.Black else if (reject) Red else Color.White
    ), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
        Text(label, fontSize = 15.sp)
    }
}

@Composable
fun IslandPanel(
    board: Board,
    padding: Dp = 16.dp,
    onRefresh: () -> Unit,
    onOpen: (String) -> Unit,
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
            key(ask?.key, result?.session) {
                Column(Modifier.fillMaxWidth().heightIn(max = 390.dp).background(Color.Black)
                    .background(Brush.verticalGradient(listOf(Color.Black, tint.copy(alpha = .055f))))
                    .verticalScroll(rememberScrollState()).padding(horizontal = padding)
                    .padding(top = 6.dp, bottom = padding), verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
                        Text(ask?.description ?: result!!.message,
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
                                    Action(choice.label, Modifier.fillMaxWidth()) { submit(session, ask, choice) }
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

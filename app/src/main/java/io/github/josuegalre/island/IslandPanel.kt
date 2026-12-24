package io.github.josuegalre.island

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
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
val Yellow = Color(0xFFFFDA70)
internal val Warning.label get() = if (this == Warning.COMMAND) R.string.command_warning else R.string.quiet_warning
val Muted = Color(0xFFB7B7BD)
val Wash = Color(0xFF242426)

private fun sessionLink(id: String) = Uri.Builder().scheme("openchamber").authority("session").appendPath(id).build()

private fun Session.link() = if (standalone) Uri.Builder().scheme("openchamber").authority("workflow-run")
    .appendPath(id.substringAfter(':')).appendQueryParameter("dir", directory).build() else sessionLink(id)

fun Context.openSession(link: Uri) {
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
private fun Subject(session: Session, model: String?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Image(painterResource(R.drawable.cube), null, Modifier.size(32.dp))
        Column {
            Text(session.title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Text(session.project.ifBlank { session.id }, color = Muted, fontSize = 13.sp)
            if (model != null) Text(model, color = Muted, fontSize = 13.sp)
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
    val overflow = scroll.viewportSize > 0 && scroll.maxValue > 0
    Row(Modifier.fillMaxWidth().background(Color.Black)
        .background(Brush.verticalGradient(listOf(Color.Black, tint.copy(alpha = .055f))))
        .padding(bottom = padding, start = padding, end = if (overflow) 4.dp else padding),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).heightIn(max = maxHeight).verticalScroll(scroll)
            .padding(top = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
        // Essentials 23.1 consumes swipes and only forwards taps to the remote surface.
        if (overflow) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                IconButton({ page(-1) }, Modifier.size(48.dp), enabled = scroll.canScrollBackward) {
                    Icon(painterResource(R.drawable.chevron), stringResource(R.string.scroll_up), Modifier.rotate(180f))
                }
                IconButton({ page(1) }, Modifier.size(48.dp), enabled = scroll.canScrollForward) {
                    Icon(painterResource(R.drawable.chevron), stringResource(R.string.scroll_down))
                }
            }
        }
    }
}

private data class Stop(val session: Session, val startedAt: Long)
private enum class Page { SESSIONS, FOCUS, QUOTAS, PROMPT, ANSWER }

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
                        onAsk: (Ask) -> Unit, onResult: (Finished) -> Unit, onStop: ((Stop) -> Unit)?,
                        models: Map<String, String>, brief: Boolean, onPin: (Session?) -> Unit,
                        recap: Recap?, onDismissRecap: () -> Unit, onProgress: (ProgressEvent) -> Unit,
                        focus: Focus?, onPage: (Page) -> Unit, demoAgents: List<ListedSession>) {
    val running = board.active.filter { session ->
        session.directory.isNotBlank() && board.pending.none { it.session == session.id }
    }
    var revision by remember { mutableIntStateOf(0) }
    val tools by produceState(emptyMap<String, Tool?>(), hub, running, board.turns.mapValues { it.value.startedAt }, revision) {
        value = emptyMap()
        if (hub != null && running.isNotEmpty()) {
            hub.tools(running, onProgress).conflate().catch { emit(emptyMap()) }.collect { value = it }
            value = emptyMap()
        }
    }
    val pinned = board.pinned.takeIf { brief }
    val recent = board.recent.ifEmpty { listOfNotNull(board.latest) }
    val active = board.active
    val overview by produceState(demoAgents, hub, board.turns, pinned?.id, revision) {
        if (hub != null) value = if (board.turns.isEmpty() && pinned == null) emptyList() else hub.overview()
    }
    val agents = remember(board.turns, active, overview, focus) {
        board.agents(overview.filter { focus == null || focus.matches(it.id, it.directory) })
    }
    val grouped = agents.values.flatten().map { it.id }.toSet() - board.pending.map { it.session }
    var expanded by remember { mutableStateOf(setOf<String>()) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(board.summary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            if (hub != null) Text(stringResource(R.string.connected), color = Muted, fontSize = 13.sp)
        }
        TextButton(onClick = { revision++; onRefresh() }) { Text(stringResource(R.string.refresh), color = Muted) }
    }
    if (brief || focus != null) {
        if (focus != null) {
            val target = (active + recent.map { it.session } + listOfNotNull(pinned)).find(focus::matches)
            if (target != null) Text(stringResource(R.string.focus_summary,
                if (focus.project) target.project else target.title), color = Orange, fontSize = 14.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Action(stringResource(if (focus == null) R.string.focus else R.string.focus_clear),
                Modifier.weight(1f), accent = focus != null) { onPage(Page.FOCUS) }
            if (brief) Action(stringResource(R.string.quota_short), Modifier.weight(1f)) { onPage(Page.QUOTAS) }
        }
    }
    if (recap != null) RecapCard(recap, board, onOpen, onAsk, onDismissRecap, onPin.takeIf { brief })
    // A parent can go idle while its background agents are still running.
    val waiting = overview.distinctBy { it.id }.filter { item ->
        item.id in agents && item.id != pinned?.id && active.none { it.id == item.id }
    }.map { Session(it.id, it.title, it.directory, "") }
    val roots = listOfNotNull(pinned) + active.filterNot { it.id == pinned?.id || it.id in grouped } + waiting
    val byParent = active.filter { it.id in grouped && it.id != pinned?.id }.groupBy { it.parent }
    val entries = roots.flatMap { root ->
        if (root.id in expanded) listOf(root) + byParent[root.id].orEmpty() else listOf(root)
    }
    for (entry in entries) {
        val requests = board.pending.filter { it.session == entry.id }
        val idle = entry.id == pinned?.id && active.none { it.id == entry.id }
        val previous = recent.find { it.session.id == entry.id && idle }
        val completion = if (idle) recap?.completed?.find { it.id == entry.id }
            ?: overview.find { it.id == entry.id }?.completed else null
        val warning = board.warnings[entry.id]
        for (request in requests.ifEmpty { listOf(null) }) {
            if (request != null && recap?.requests?.contains(request.key) == true) continue
            val turn = board.turns[entry.id]
            val start = turn?.startedAt?.takeIf { request == null }
            key(entry.id, request?.key) {
                val indent = if (entry.id in grouped && entry.id != pinned?.id) 18.dp else 0.dp
                BoxWithConstraints(Modifier.fillMaxWidth().padding(start = indent)) {
                    val controls = if (brief) 96.dp else 48.dp
                    // Android scales sp nonlinearly. Measure at the actual title size.
                    val titleSize = with(LocalDensity.current) { 15.sp.toDp() }
                    val stacked = maxWidth < controls + 31.dp + titleSize * 9
                    val details: @Composable (Modifier) -> Unit = { width ->
                        Row(width.clickable {
                            if (request != null) onAsk(request) else if (previous != null) onResult(previous) else onOpen(entry.id)
                        }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            Image(painterResource(when {
                                request != null -> R.drawable.hand
                                warning != null -> R.drawable.warning
                                previous != null -> if (previous.notice.failed) R.drawable.failure else R.drawable.success
                                completion?.outcome == "succeeded" -> R.drawable.success
                                completion?.outcome == "failed" -> R.drawable.failure
                                else -> R.drawable.cube
                            }), null, Modifier.size(21.dp))
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(entry.title, Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                    if (!stacked && start != null) Elapsed(start, board.clockOffset)
                                }
                                Text(listOf(entry.project, entry.machine).filter { it.isNotBlank() }.joinToString(" · "),
                                    color = Muted, fontSize = 13.sp)
                                models[entry.id]?.let { Text(it, color = Muted, fontSize = 13.sp) }
                                if (request != null) Text(request.title, color = Orange, fontSize = 13.sp)
                                else if (idle) {
                                    if (previous == null && completion != null) Outcome(completion)
                                    else Text(previous?.notice?.message ?: stringResource(R.string.idle),
                                        color = if (previous?.notice?.failed == true) Red else Muted,
                                        fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                } else if (entry !in waiting) {
                                    Crossfade(activityLabel(tools[entry.id], turn?.retrying == true),
                                        animationSpec = tween(150), label = "Actividad") {
                                        Text(it, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    if (warning != null) Text(stringResource(warning.label), color = Yellow, fontSize = 13.sp)
                                }
                            }
                        }
                    }
                    Column {
                        if (stacked) details(Modifier.fillMaxWidth())
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            if (!stacked) details(Modifier.weight(1f))
                            else {
                                Spacer(Modifier.weight(1f))
                                if (start != null) Elapsed(start, board.clockOffset)
                            }
                            if (brief && !entry.standalone && entry !in waiting) Pin(entry, pinned?.id == entry.id, onPin)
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
        }
        val children = agents[entry.id] ?: continue
        val open = entry.id in expanded
        key(entry.id) {
            AgentGroup(entry, children, open, onOpen) {
                expanded = if (open) expanded - entry.id else expanded + entry.id
            }
        }
    }
    val history = recent.filterNot { it.session.id == pinned?.id && it.session !in active }
    if (history.isNotEmpty()) Text(stringResource(R.string.recent), color = Muted, fontSize = 13.sp)
    for (item in history) {
        val notice = item.notice
        Row(Modifier.fillMaxWidth().clickable { onResult(item) }.heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(if (notice.failed) R.drawable.failure else R.drawable.success), null, Modifier.size(21.dp))
            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                Text(item.session.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text("${item.session.machine} · ${notice.message}", color = if (notice.failed) Red else Muted,
                    fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (brief) Pin(item.session, pinned?.id == item.session.id, onPin)
        }
    }
}

@Composable
private fun AgentGroup(parent: Session, children: List<ListedSession>, open: Boolean, onOpen: (String) -> Unit,
                       onToggle: () -> Unit) {
    val done = children.mapNotNull { it.completed }
    val angle by animateFloatAsState(if (open) 180f else 0f, tween(150), label = "Agentes")
    Row(Modifier.fillMaxWidth().clickable(onClick = onToggle).heightIn(min = 48.dp).padding(start = 18.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(painterResource(R.drawable.chevron),
            stringResource(if (open) R.string.collapse_agents else R.string.expand_agents, parent.title),
            Modifier.rotate(angle), tint = Muted)
        Text(pluralStringResource(R.plurals.agents, children.size, done.size, children.size),
            color = Muted, fontSize = 14.sp)
    }
    if (open) for (item in done) {
        Row(Modifier.fillMaxWidth().clickable { onOpen(item.id) }.heightIn(min = 48.dp).padding(start = 24.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(item.title, Modifier.weight(1f), fontSize = 14.sp)
            Outcome(item)
        }
    }
}

@Composable
private fun FocusPicker(board: Board, onFocus: (Focus) -> Unit) {
    Text(stringResource(R.string.focus), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    Text(stringResource(R.string.focus_hint), color = Muted, fontSize = 14.sp)
    val options = (listOfNotNull(board.pinned) + board.active + board.recent.map { it.session })
        .filterNot { it.standalone }.distinctBy { it.id }
    if (options.isEmpty()) Text(stringResource(R.string.focus_empty), fontSize = 14.sp)
    for (session in options) {
        Subject(session, null)
        Text(session.machine, color = Muted, fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Action(stringResource(R.string.focus_session), Modifier.weight(1f)) { onFocus(Focus(session.id)) }
            if (session.directory.isNotBlank()) {
                Action(stringResource(R.string.focus_project), Modifier.weight(1f)) {
                    onFocus(Focus.forProject(session.directory))
                }
            }
        }
    }
}

@Composable
private fun QuickReply(target: Finished, onTextInput: (Boolean) -> Unit, onCancel: () -> Unit, onSend: (String) -> Unit) {
    val preset = stringResource(if (target.notice.failed) R.string.retry_prompt else R.string.continue_prompt)
    var text by remember(target) { mutableStateOf("") }
    DisposableEffect(Unit) {
        onTextInput(true)
        onDispose { onTextInput(false) }
    }
    Subject(target.session, target.session.machine)
    TextButton({ text = preset }) {
        Text(stringResource(if (target.notice.failed) R.string.retry_action else R.string.continue_action))
    }
    OutlinedTextField(text, { if (it.length <= 500) text = it }, Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.instruction)) }, maxLines = 3,
        supportingText = { Text("${text.length}/500") })
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Action(stringResource(R.string.cancel), Modifier.weight(1f), onClick = onCancel)
        Button({ onSend(text) }, Modifier.weight(1f).heightIn(min = 48.dp), enabled = text.isNotBlank()) {
            Text(stringResource(R.string.send))
        }
    }
}

@Composable
private fun QuestionEditor(ask: Ask, session: Session, padding: Dp, onTextInput: (Boolean) -> Unit,
                           onBack: () -> Unit, onOpen: () -> Unit, onSend: (Answers) -> Unit) {
    var index by remember(ask) { mutableIntStateOf(0) }
    var draft by remember(ask) { mutableStateOf(Answers(ask.fields.associate {
        it.key to if (ask.choices.isEmpty()) it.initial else it.initial.copy(picks = emptyList())
    })) }
    val field = ask.fields[index]
    val input = draft.values.getValue(field.key)
    val last = index == ask.fields.lastIndex
    val note = last && ask.acceptsNote
    val valid = runCatching { field.value(input) }.isSuccess
    val ready = valid && (!last || runCatching { ask.answer(draft) }.isSuccess)
    fun change(value: ResponseField) {
        draft = draft.copy(values = draft.values + (field.key to value))
    }
    if (field.custom || field.acceptsNote || note) DisposableEffect(Unit) {
        onTextInput(true)
        onDispose { onTextInput(false) }
    }
    key(index) {
        PanelBody(480.dp, padding, Orange) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.hand), null, Modifier.size(19.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.question_number, index + 1, ask.fields.size),
                    Modifier.weight(1f), color = Orange, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text(session.machine, color = Muted, fontSize = 13.sp)
            }
            Subject(session, null)
            if (index == 0) {
                if (ask.kind in listOf("page", "later") && ask.description != field.title)
                    Text(ask.description, color = Muted, fontSize = 14.sp)
                ask.context?.let { Text(it, color = Muted, fontSize = 14.sp) }
            }
            Text(field.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            if (field.type == "note") Text(stringResource(R.string.page_note_only), color = Muted, fontSize = 14.sp)
            val hints = listOfNotNull(
                if (field.required) stringResource(R.string.required_answer) else null,
                if (field.multiple) stringResource(R.string.multiple_answers) else null,
                if (field.numeric) stringResource(if (field.type == "integer") R.string.integer_answer else R.string.number_answer) else null,
                (field.minimum ?: field.minItems.takeIf { it > 0 })?.let { stringResource(R.string.min_answer, it.toString()) },
                (field.maximum ?: field.maxItems)?.let { stringResource(R.string.max_answer, it.toString()) })
            val invalid = !valid && (input.text.isNotBlank() || input.picks.isNotEmpty())
            if (hints.isNotEmpty()) Text(hints.joinToString(" · "), color = if (invalid) Red else Muted, fontSize = 13.sp)
            if (ask.choices.isEmpty()) for (choice in field.options) {
                val checked = choice.value in input.picks
                val label = if (field.type == "boolean")
                    stringResource(if (choice.value == "true") R.string.yes_answer else R.string.no_answer) else choice.label
                val enabled = checked || !field.multiple || field.maxItems == null || input.picks.size < field.maxItems
                Row(Modifier.fillMaxWidth().background(Wash, RoundedCornerShape(16.dp))
                    .toggleable(checked, enabled, if (field.multiple) Role.Checkbox else Role.RadioButton) {
                        val picks = when {
                            checked -> input.picks - choice.value
                            field.multiple -> input.picks + choice.value
                            else -> listOf(choice.value)
                        }
                        change(input.copy(picks = picks, text = if (field.canCombine) input.text else ""))
                    }.heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (field.multiple) Checkbox(checked, null, enabled = enabled) else RadioButton(checked, null)
                    Column {
                        Text(label, color = if (enabled) Color.White else Muted, fontSize = 15.sp)
                        if (choice.recommended && !label.contains("(recommended)", ignoreCase = true))
                            Text(stringResource(R.string.recommended_answer), color = Orange, fontSize = 13.sp)
                        choice.description?.let { Text(it, color = Muted, fontSize = 13.sp, lineHeight = 18.sp) }
                    }
                }
            }
            if (field.custom) {
                val label = when {
                    field.revision != null || field.buttons -> R.string.answer_note
                    field.options.isEmpty() -> R.string.your_answer
                    else -> R.string.other_answer
                }
                OutlinedTextField(input.text, {
                    change(input.copy(text = it, picks = if (field.canCombine) input.picks else emptyList()))
                }, Modifier.fillMaxWidth(), label = { Text(stringResource(label)) },
                    keyboardOptions = KeyboardOptions(keyboardType = when {
                        field.minimum == null || field.minimum.signum() < 0 -> KeyboardType.Text
                        field.type == "integer" -> KeyboardType.Number
                        else -> KeyboardType.Decimal
                    }), isError = invalid, maxLines = if (field.numeric) 1 else 3)
            }
            if (field.acceptsNote) OutlinedTextField(input.note, { change(input.copy(note = it)) },
                Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.choice_note)) }, maxLines = 3)
            if (note) OutlinedTextField(draft.note, { draft = draft.copy(note = it) },
                Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.answer_note)) }, maxLines = 3)
            if (!ready && valid && (input.text.isNotBlank() || input.picks.isNotEmpty() || draft.note.isNotBlank() || input.note.isNotBlank()))
                Text(stringResource(R.string.long_answer), color = Red, fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Action(stringResource(if (index == 0) R.string.cancel else R.string.previous_question), Modifier.weight(1f)) {
                    if (index == 0) onBack() else index--
                }
                Button({ if (last) onSend(draft) else index++ }, Modifier.weight(1f).heightIn(min = 48.dp), enabled = ready) {
                    Text(stringResource(if (last) R.string.send else R.string.next_question))
                }
            }
            TextButton(onOpen, Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.open_session), color = Muted)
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
internal fun IslandPanel(
    board: Board,
    padding: Dp = 16.dp,
    onRefresh: () -> Unit,
    onOpen: (Uri) -> Unit,
    hub: Hub? = null,
    live: Boolean = true,
    brief: Boolean = false,
    recap: Recap? = null,
    onDismissRecap: () -> Unit = {},
    onPin: (Session?) -> Unit = {},
    onProgress: (ProgressEvent) -> Unit = {},
    onStop: (suspend (Session, Long) -> Unit)? = null,
    focus: Focus? = null,
    onFocus: (Focus?) -> Unit = {},
    privateMode: Boolean = false,
    onTextInput: (Boolean) -> Unit = {},
    onPrompt: (suspend (Finished, String) -> Unit)? = null,
    demoAgents: List<ListedSession> = emptyList(),
    demoChanges: List<FileChange>? = null,
    onReply: suspend (Session, Ask, Answers) -> Unit,
) {
    if (privateMode) {
        PanelBody(390.dp, padding, Color.White) {
            Text(stringResource(R.string.private_mode), color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Text(board.summary, color = Muted, fontSize = 15.sp)
            Text(stringResource(R.string.private_locked), color = Muted, fontSize = 14.sp)
        }
        return
    }
    val scope = rememberCoroutineScope()
    val turnChanged = stringResource(R.string.turn_changed)
    val stopUnknown = stringResource(R.string.stop_unknown)
    val promptUnknown = stringResource(R.string.prompt_unknown)
    val promptChanged = stringResource(R.string.prompt_changed)
    var page by remember { mutableStateOf(Page.SESSIONS) }
    // Keep one request pinned: an incoming event must never replace a button under a finger.
    var selected by remember { mutableStateOf(board.pending.firstOrNull()?.takeUnless { brief || recap?.requests?.contains(it.key) == true }) }
    var finished by remember { mutableStateOf(board.latest.takeIf { board.pending.isEmpty() && !brief }) }
    var stopping by remember { mutableStateOf<Stop?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val ask = selected
    val result = finished?.notice
    val stop = stopping
    val session = finished?.session ?: board.sessions.find { it.id == ask?.session }
    val labels = mutableMapOf<String, String>()
    val entries = when {
        board.problem != null -> emptyList()
        stop != null -> listOf(stop.session)
        session != null -> listOf(session)
        else -> (board.active + listOfNotNull(board.pinned.takeIf { brief })).distinctBy { it.id }
    }
    for ((dir, group) in entries.filter { it.id in board.models }.groupBy { it.directory }) key(dir) {
        val catalog by produceState(emptyMap<String, CatalogModel>(), hub, dir) {
            if (hub != null && board.problem == null) value = hub.catalog(dir)
        }
        for (entry in group) {
            val ref = board.models.getValue(entry.id)
            val model = catalog[ref.key]
            val name = model?.name ?: ref.id
            val percent = ref.percent(if (hub == null && demoChanges != null) 200_000L else model?.limit)
            labels[entry.id] = if (percent == null) name else stringResource(R.string.model_context, name, percent)
        }
    }
    val tint = when {
        board.problem != null || result?.failed == true || stop != null -> Red
        ask != null -> Orange
        result != null -> Green
        else -> Color.White
    }
    fun list() {
        page = Page.SESSIONS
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
                    page == Page.PROMPT -> if (e is TurnChanged || e is Incomplete) promptChanged else promptUnknown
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
        onReply(session, ask, ask.pick(choice.value))
        when {
            ask.kind == "form" -> "Respuesta: ${choice.label}"
            choice.value == "once" -> "Permitido una vez"
            else -> "Permiso rechazado"
        }
    }
    MaterialTheme(colorScheme = darkColorScheme(primary = Orange, onPrimary = Color.Black)) {
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            key(ask?.key, finished, stop, page) {
                val maxHeight = if (ask?.kind == "form") 480.dp else 390.dp
                if (ask != null && ask in board.pending && ask.fields.isNotEmpty() &&
                    (page == Page.ANSWER || ask.choices.isEmpty()) && session != null && session.directory.isNotBlank() &&
                    board.problem == null && feedback == null && !sending) {
                    val sent = stringResource(R.string.answer_sent)
                    QuestionEditor(ask, session, padding, onTextInput,
                        { if (page == Page.ANSWER) page = Page.SESSIONS else list() }, { onOpen(session.link()) }) {
                        submit { onReply(session, ask, it); sent }
                    }
                } else PanelBody(maxHeight, padding, tint) {
                    if (board.problem != null) {
                        Text(board.problem, color = Red)
                        Action(stringResource(R.string.refresh), Modifier.fillMaxWidth(), onClick = onRefresh)
                    } else if (feedback != null || sending) {
                        Crossfade(feedback, animationSpec = tween(150), label = "Respuesta") {
                            Text(it ?: "Enviando…", color = if (failed) Red else Green, fontWeight = FontWeight.SemiBold)
                        }
                        if (!sending) Action(stringResource(R.string.view_sessions), Modifier.fillMaxWidth(), onClick = ::list)
                    } else if (page == Page.FOCUS) {
                        TextButton(onClick = ::list) { Text(stringResource(R.string.view_sessions)) }
                        FocusPicker(board) { onFocus(it); list() }
                    } else if (page == Page.QUOTAS) {
                        var revision by remember { mutableIntStateOf(0) }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = ::list, modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.view_sessions))
                            }
                            TextButton(onClick = { revision++ }, modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.refresh), color = Muted)
                            }
                        }
                        Quotas(hub, revision)
                    } else if (page == Page.PROMPT && onPrompt != null) {
                        val target = requireNotNull(finished)
                        val sent = stringResource(R.string.sent)
                        QuickReply(target, onTextInput, { page = Page.SESSIONS }) { text ->
                            submit { onPrompt(target, text); sent }
                        }
                    } else if (stop != null && onStop != null) {
                        val stopped = stringResource(R.string.stopped)
                        Text(stringResource(R.string.confirm_stop), fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                        Subject(stop.session, labels[stop.session.id])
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
                        Subject(session, labels[session.id])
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
                                    TextButton(onClick = { page = Page.ANSWER }, modifier = Modifier.fillMaxWidth()) {
                                        Text(stringResource(R.string.other_answer))
                                    }
                                }
                            }
                        } else {
                            if (finished?.canPrompt == true && onPrompt != null && board.active.none { it.id == session.id }) {
                                Action(stringResource(R.string.quick_reply), Modifier.fillMaxWidth(), accent = true) {
                                    page = Page.PROMPT
                                }
                            }
                            Action(stringResource(R.string.open_session), Modifier.fillMaxWidth()) { onOpen(session.link()) }
                        }
                        if (brief || recap != null || board.active.size > 1 || board.pending.size > 1 || result != null || board.recent.isNotEmpty()) {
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
                        SessionList(board, hub.takeIf { live }, onRefresh, { onOpen(sessionLink(it)) }, { selected = it }, { finished = it },
                            if (onStop == null) null else { target -> stopping = target },
                            labels, brief, onPin, recap, onDismissRecap, onProgress, focus, {
                                if (it == Page.FOCUS && focus != null) onFocus(null) else page = it
                            }, demoAgents)
                    }
                }
            }
        }
    }
}

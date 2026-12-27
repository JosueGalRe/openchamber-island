package io.github.josuegalre.island

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.net.toUri
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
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
val Blue = Color(0xFF7CC4FF)
val Red = Color(0xFFFFAAA5)
val Yellow = Color(0xFFFFDA70)
internal val Warning.label get() = when (this) {
    Warning.COMMAND -> R.string.command_warning
    Warning.LOOPING -> R.string.loop_warning
    Warning.QUIET -> R.string.quiet_warning
}
internal val SafetyHold.labelRes get() = when (this) {
    SafetyHold.READ_ONLY -> R.string.hold_read_only
    SafetyHold.WRITES_PROJECT -> R.string.hold_writes_project
    SafetyHold.GIT_HISTORY -> R.string.hold_git_history
    SafetyHold.DELETES_DATA -> R.string.hold_deletes_data
    SafetyHold.SYSTEM_CHANGE -> R.string.hold_system_change
    SafetyHold.EXTERNAL_SIDE_EFFECT -> R.string.hold_external_side_effect
    SafetyHold.DATA_EXFILTRATION -> R.string.hold_data_exfiltration
    SafetyHold.SKIPPED -> R.string.hold_skipped
    SafetyHold.GENERIC -> R.string.hold_generic
}
val Muted = Color(0xFFB7B7BD)
val Wash = Color(0xFF242426)

internal data class ReplyPreset(val labelRes: Int, val promptRes: Int)

internal fun quickReplyPresets(
    failed: Boolean,
    isUpdate: Boolean,
    hasChanges: Boolean,
    testsFailed: Boolean,
): List<ReplyPreset> = when {
    isUpdate && !failed -> emptyList()
    testsFailed -> listOf(
        ReplyPreset(R.string.preset_fix_tests_label, R.string.preset_fix_tests_prompt),
        ReplyPreset(R.string.preset_diagnose_label, R.string.preset_diagnose_prompt),
        ReplyPreset(R.string.retry_action, R.string.retry_prompt),
    )
    failed -> listOf(
        ReplyPreset(R.string.retry_action, R.string.retry_prompt),
        ReplyPreset(R.string.preset_diagnose_label, R.string.preset_diagnose_prompt),
    )
    hasChanges -> listOf(
        ReplyPreset(R.string.preset_commit_label, R.string.preset_commit_prompt),
        ReplyPreset(R.string.preset_tests_label, R.string.preset_tests_prompt),
        ReplyPreset(R.string.preset_review_label, R.string.preset_review_prompt),
    )
    else -> listOf(
        ReplyPreset(R.string.preset_summarize_label, R.string.preset_summarize_prompt),
        ReplyPreset(R.string.preset_next_steps_label, R.string.preset_next_steps_prompt),
        ReplyPreset(R.string.continue_action, R.string.continue_prompt),
    )
}

internal fun sortActiveSessions(sessions: List<Session>, board: Board): List<Session> {
    val pendingIds = board.pending.map { it.session }.toSet()
    val failedRecent = board.recent.filter { it.notice.failed }.map { it.session.id }.toSet()
    return sessions.sortedWith(compareBy<Session>(
        { session ->
            when {
                session.id in pendingIds -> 0
                session.id in failedRecent -> 1
                session.id in board.warnings -> 2
                board.turns[session.id]?.retrying == true -> 3
                else -> 4
            }
        },
        { session -> board.turns[session.id]?.startedAt ?: Long.MAX_VALUE },
        { it.id },
    ))
}

internal fun quietMinutesLeft(quietUntil: Long, now: Long = System.currentTimeMillis()): Int {
    val remaining = quietUntil - now
    if (remaining <= 0L) return 0
    return ((remaining + 59_999L) / 60_000L).toInt()
}

internal fun panelMaxHeightDp(
    screenHeightDp: Int,
    chromeDp: Float,
    forForm: Boolean = false,
): Int {
    val ceiling = if (forForm) 480 else 520
    if (screenHeightDp <= 0) return ceiling
    val ratio = if (forForm) 0.56f else 0.64f
    return (screenHeightDp * ratio - chromeDp).toInt().coerceIn(240, ceiling)
}

internal fun pageCount(totalItems: Int, pageSize: Int): Int {
    val size = pageSize.coerceAtLeast(1)
    return if (totalItems <= 0) 1 else (totalItems + size - 1) / size
}

internal fun <T> pageSlice(items: List<T>, page: Int, pageSize: Int): List<T> {
    if (items.isEmpty()) return emptyList()
    val size = pageSize.coerceAtLeast(1)
    val safePage = page.coerceIn(0, pageCount(items.size, size) - 1)
    val from = safePage * size
    return items.subList(from, minOf(from + size, items.size))
}

internal fun pageCapacity(
    maxHeightDp: Int,
    overheadDp: Int,
    rowHeightDp: Int,
    pagerHeightDp: Int,
    totalItems: Int,
): Int {
    val step = rowHeightDp.coerceAtLeast(1)
    val withoutPager = ((maxHeightDp - overheadDp) / step).coerceAtLeast(1)
    if (totalItems <= withoutPager) return totalItems.coerceAtLeast(1)
    return ((maxHeightDp - overheadDp - pagerHeightDp) / step).coerceAtLeast(1)
}

internal fun compactRowMeta(
    origin: String,
    scheduledLabel: String?,
    machineBadge: String?,
    model: String?,
    highlightMachine: Boolean,
): String {
    val parts = if (highlightMachine) {
        listOfNotNull(
            origin.takeIf(String::isNotBlank),
            scheduledLabel,
            machineBadge,
            model,
        )
    } else {
        listOfNotNull(
            origin.takeIf(String::isNotBlank),
            scheduledLabel,
            model,
            machineBadge,
        )
    }
    return parts.joinToString(" · ")
}

private fun sessionLink(id: String) = Uri.Builder().scheme("openchamber").authority("session").appendPath(id).build()

private fun workflowLink(id: String, directory: String) = Uri.Builder().scheme("openchamber").authority("workflow-run")
    .appendPath(id).apply { if (directory.isNotBlank()) appendQueryParameter("dir", directory) }.build()

private fun Session.link() = if (standalone) workflowLink(id.substringAfter(':'), directory) else sessionLink(id)

fun Context.openSession(link: Uri) {
    val intent = Intent(Intent.ACTION_VIEW, link).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (link.scheme != "https") intent.setPackage("com.openchamber.app")
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        val message = getString(if (link.scheme == "https") R.string.no_browser else R.string.install_openchamber)
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun choiceLabel(ask: Ask, choice: Choice): String = when {
    ask.kind == "permission" && choice.value == "reject" -> stringResource(R.string.reject_action)
    ask.kind == "permission" && choice.value == "once" -> stringResource(R.string.allow_once_action)
    ask.kind == "workflow-approval" && choice.value == "decline" -> stringResource(R.string.decline_action)
    ask.kind == "workflow-approval" && choice.value == "approve" -> stringResource(R.string.approve_action)
    else -> choice.label
}

@Composable
private fun machineBadgeText(status: MachineStatus, now: Long): String? = when (status.reach) {
    MachineReach.ONLINE -> status.slots?.let {
        if (it.free > 0) pluralStringResource(R.plurals.machine_slots_free, it.free, it.free)
        else stringResource(R.string.machine_slots_busy, it.total, it.total)
    }
    MachineReach.CHECKING -> stringResource(R.string.machine_checking)
    MachineReach.STALE -> stringResource(R.string.machine_stale)
    MachineReach.REFUSED -> stringResource(R.string.machine_refused)
    MachineReach.NEEDS_UPDATE -> stringResource(R.string.machine_needs_update)
    MachineReach.UNREACHABLE -> {
        val seen = status.lastSeenAt?.let { at ->
            val minutes = ((now - at).coerceAtLeast(0L) / 60_000L).toInt()
            when {
                minutes < 1 -> stringResource(R.string.machine_seen_now)
                minutes < 60 -> stringResource(R.string.machine_seen_min, minutes)
                minutes < 1440 -> stringResource(R.string.machine_seen_hours, minutes / 60)
                else -> stringResource(R.string.machine_seen_days, minutes / 1440)
            }
        }
        if (seen != null) stringResource(R.string.machine_unreachable_seen, seen)
        else stringResource(R.string.machine_unreachable)
    }
}

@Composable
private fun machineWarningNote(status: MachineStatus): String? = when (status.reach) {
    MachineReach.UNREACHABLE -> stringResource(R.string.machine_unheard_note, status.name)
    MachineReach.REFUSED -> stringResource(R.string.machine_refused_note, status.name)
    MachineReach.NEEDS_UPDATE -> stringResource(R.string.machine_update_note, status.name)
    MachineReach.STALE -> stringResource(R.string.machine_stale_note, status.name)
    MachineReach.ONLINE, MachineReach.CHECKING -> null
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
            val subtitle = listOfNotNull(
                session.project.takeIf { it.isNotBlank() && it != session.title },
                if (session.scheduled) stringResource(R.string.scheduled_label) else null,
            ).joinToString(" · ")
            if (subtitle.isNotBlank()) Text(subtitle, color = Muted, fontSize = 13.sp)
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
private fun PanelBody(
    maxHeight: Dp,
    padding: Dp,
    tint: Color,
    scroll: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit,
) {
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
private data class CompactModel(val name: String, val contextLabel: String?)
private enum class Page { SESSIONS, FOCUS, QUOTAS, PROMPT, QUEUE, ANSWER }
private enum class SessionTab { ACTIVE, RECENT }

private sealed interface ActiveRow {
    data class Entry(val session: Session, val request: Ask?, val indented: Boolean) : ActiveRow
    data class AgentToggle(val parent: Session, val children: List<ListedSession>, val open: Boolean) : ActiveRow
    data class AgentDone(val item: Completion) : ActiveRow
    data class Workflow(val run: WorkflowRun) : ActiveRow
}

@Composable
private fun liveActivityLabel(tool: Tool?, retrying: Boolean): String? {
    if (retrying) return stringResource(R.string.retrying)
    if (tool == null) return null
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
private fun SessionTabBar(
    selected: SessionTab,
    activeCount: Int,
    recentCount: Int,
    hasPending: Boolean,
    onSelect: (SessionTab) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(Color(0xFF1C1D1F), RoundedCornerShape(14.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SessionTabButton(
            label = stringResource(R.string.active_tab),
            count = activeCount,
            selected = selected == SessionTab.ACTIVE,
            accentDot = hasPending,
            modifier = Modifier.weight(1f),
            onClick = { onSelect(SessionTab.ACTIVE) },
        )
        SessionTabButton(
            label = stringResource(R.string.recent),
            count = recentCount,
            selected = selected == SessionTab.RECENT,
            accentDot = false,
            modifier = Modifier.weight(1f),
            onClick = { onSelect(SessionTab.RECENT) },
        )
    }
}

@Composable
private fun SessionTabButton(
    label: String,
    count: Int,
    selected: Boolean,
    accentDot: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(11.dp))
            .background(if (selected) Color(0xFF2C2D30) else Color.Transparent)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        if (accentDot && !selected) {
            Box(Modifier.size(6.dp).background(Orange, CircleShape))
        }
        Text(
            label,
            color = if (selected) Color.White else Muted,
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            count.toString(),
            Modifier
                .background(
                    if (selected) Color.White.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.06f),
                    RoundedCornerShape(999.dp),
                )
                .padding(horizontal = 6.dp, vertical = 1.dp),
            color = if (accentDot) Orange else if (selected) Color.White else Muted,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun PagerBar(page: Int, totalPages: Int, onPage: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PagerButton(
            label = stringResource(R.string.previous_question),
            leading = true,
            enabled = page > 0,
            modifier = Modifier.weight(1f),
            onClick = { onPage(page - 1) },
        )
        Text(
            stringResource(R.string.page_indicator, page + 1, totalPages),
            color = Muted,
            fontSize = 13.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        PagerButton(
            label = stringResource(R.string.next_question),
            leading = false,
            enabled = page < totalPages - 1,
            modifier = Modifier.weight(1f),
            onClick = { onPage(page + 1) },
        )
    }
}

@Composable
private fun PagerButton(
    label: String,
    leading: Boolean,
    enabled: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp),
        enabled = enabled,
        colors = ButtonDefaults.buttonColors(
            containerColor = Wash,
            contentColor = Color.White,
            disabledContainerColor = Color(0xFF161719),
            disabledContentColor = Muted.copy(alpha = 0.4f),
        ),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
    ) {
        if (leading) {
            Icon(painterResource(R.drawable.chevron), null, Modifier.size(16.dp).rotate(90f))
            Spacer(Modifier.width(4.dp))
        }
        Text(label, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (!leading) {
            Spacer(Modifier.width(4.dp))
            Icon(painterResource(R.drawable.chevron), null, Modifier.size(16.dp).rotate(-90f))
        }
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
private fun NewsCard(news: NewsNotice, onOpen: (Uri) -> Unit, onDismiss: () -> Unit) {
    val accent = when {
        news.failed -> Red
        news.kind == NewsKind.WORKFLOW_DONE -> Green
        else -> Blue
    }
    val icon = when {
        news.failed -> R.drawable.failure
        news.kind == NewsKind.WORKFLOW_DONE -> R.drawable.success
        else -> R.drawable.update
    }
    val targetUri = when {
        news.url != null -> news.url.toUri()
        news.sessionId != null && news.sessionId.startsWith("workflow-run:") ->
            workflowLink(news.sessionId.removePrefix("workflow-run:"), news.directory.orEmpty())
        news.sessionId != null -> sessionLink(news.sessionId)
        else -> null
    }
    Column(Modifier.fillMaxWidth().background(Color(0xFF1C1D1F), RoundedCornerShape(16.dp))
        .padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val context = LocalContext.current
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Image(painterResource(icon), null, Modifier.size(18.dp))
            Text(news.resolvedTitle(context), Modifier.weight(1f), color = accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            TextButton(onClick = onDismiss, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                Text(stringResource(R.string.dismiss_news), color = Muted, fontSize = 12.sp)
            }
        }
        if (news.body.isNotBlank()) {
            Text(news.body, color = Color.White, fontSize = 14.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        if (targetUri != null) {
            Action(
                stringResource(if (news.url != null) R.string.open_pr else R.string.open_session),
                Modifier.fillMaxWidth(),
            ) { onOpen(targetUri) }
        }
    }
}

@Composable
private fun SessionList(board: Board, hub: Hub?, onRefresh: () -> Unit, onOpen: (Uri) -> Unit,
                        onAsk: (Ask) -> Unit, onResult: (Finished) -> Unit, onStop: ((Stop) -> Unit)?,
                        onQueue: ((Stop) -> Unit)?, models: Map<String, CompactModel>, brief: Boolean,
                        onPin: (Session?) -> Unit, recap: Recap?, onDismissRecap: () -> Unit,
                        onProgress: (ProgressEvent) -> Unit, onLoopChange: (String, LoopDetail?) -> Unit,
                        focus: Focus?, quietUntil: Long, onToggleQuiet: (() -> Unit)?,
                        onDismissNews: () -> Unit, onPage: (Page) -> Unit, demoAgents: List<ListedSession>,
                        maxHeightDp: Int, scrollState: ScrollState) {
    val running = board.active.filter { session ->
        session.directory.isNotBlank() && board.pending.none { it.session == session.id }
    }
    var revision by remember { mutableIntStateOf(0) }
    val tools by produceState(emptyMap<String, Tool?>(), hub, running, board.turns.mapValues { it.value.startedAt }, revision) {
        value = emptyMap()
        if (hub != null && running.isNotEmpty()) {
            hub.tools(running, onProgress, onLoopChange).conflate().catch { emit(emptyMap()) }.collect { value = it }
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
    var selectedTab by remember { mutableStateOf(SessionTab.ACTIVE) }
    var activePage by remember { mutableIntStateOf(0) }
    var recentPage by remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    val now = System.currentTimeMillis() + board.clockOffset
    val quietMinutes = quietMinutesLeft(quietUntil)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(board.summary(context), fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (hub != null) Text(stringResource(if (hub.isRelayed) R.string.connected_relay else R.string.connected), color = Muted, fontSize = 13.sp)
        }
        TextButton(onClick = { revision++; onRefresh() }) { Text(stringResource(R.string.refresh), color = Muted) }
    }
    if (quietMinutes > 0 && onToggleQuiet != null) {
        Row(Modifier.fillMaxWidth().background(Wash, RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.quiet_active, quietMinutes), Modifier.weight(1f), color = Muted, fontSize = 13.sp)
            TextButton(onClick = onToggleQuiet) { Text(stringResource(R.string.quiet_clear), color = Orange, fontSize = 13.sp) }
        }
    }
    val focusTarget = if (focus != null) (active + recent.map { it.session } + listOfNotNull(pinned)).find(focus::matches) else null
    if (brief || focus != null) {
        if (focus != null && focusTarget != null) {
            Text(stringResource(R.string.focus_summary,
                if (focus.project) focusTarget.project else focusTarget.title), color = Orange, fontSize = 14.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Action(stringResource(if (focus == null) R.string.focus else R.string.focus_clear),
                Modifier.weight(1f), accent = focus != null) { onPage(Page.FOCUS) }
            if (brief) Action(stringResource(R.string.quota_short), Modifier.weight(1f)) { onPage(Page.QUOTAS) }
        }
    }
    board.news?.let { NewsCard(it, onOpen, onDismissNews) }
    if (recap != null) RecapCard(recap, board, { onOpen(sessionLink(it)) }, onAsk, onDismissRecap, onPin.takeIf { brief })
    // A parent can go idle while its background agents are still running.
    val waiting = overview.distinctBy { it.id }.filter { item ->
        item.id in agents && item.id != pinned?.id && active.none { it.id == item.id }
    }.map { Session(it.id, it.title, it.directory, "") }
    val waitingIds = waiting.map { it.id }.toSet()
    val ungrouped = sortActiveSessions(active.filterNot { it.id == pinned?.id || it.id in grouped }, board)
    val roots = listOfNotNull(pinned) + ungrouped + waiting
    val byParent = active.filter { it.id in grouped && it.id != pinned?.id }.groupBy { it.parent }
    val entries = roots.flatMap { root ->
        if (root.id in expanded) listOf(root) + byParent[root.id].orEmpty() else listOf(root)
    }
    val activeRows = buildList {
        for (entry in entries) {
            val requests = board.pending.filter { it.session == entry.id }
            val indented = entry.id in grouped && entry.id != pinned?.id
            for (request in requests.ifEmpty { listOf(null) }) {
                if (request != null && recap?.requests?.contains(request.key) == true) continue
                add(ActiveRow.Entry(entry, request, indented))
            }
            val children = agents[entry.id] ?: continue
            val open = entry.id in expanded
            add(ActiveRow.AgentToggle(entry, children, open))
            if (open) {
                for (done in children.mapNotNull { it.completed }) {
                    add(ActiveRow.AgentDone(done))
                }
            }
        }
        for (run in board.workflows) {
            add(ActiveRow.Workflow(run))
        }
    }
    val history = recent.filterNot { it.session.id == pinned?.id && it.session !in active }
    val hasActiveSection = activeRows.isNotEmpty()
    val hasHistory = history.isNotEmpty()
    val showTabs = hasActiveSection && hasHistory
    val effectiveTab = when {
        showTabs -> selectedTab
        hasActiveSection -> SessionTab.ACTIVE
        hasHistory -> SessionTab.RECENT
        else -> SessionTab.ACTIVE
    }
    val activeBadgeCount = maxOf(board.active.size + board.workflows.size, roots.size + board.workflows.size)
    if (showTabs) {
        SessionTabBar(
            selected = effectiveTab,
            activeCount = activeBadgeCount,
            recentCount = history.size,
            hasPending = board.pending.isNotEmpty(),
            onSelect = { selectedTab = it },
        )
    }
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val recapCount = if (recap != null) {
        board.pending.count { it.key in recap.requests } + recap.completed.size
    } else 0
    val overheadDp = (
        8f +
        52f * fontScale +
        (if (quietMinutes > 0 && onToggleQuiet != null) 56f * fontScale else 0f) +
        (if (brief || focus != null) (if (focusTarget != null) 86f else 58f) * fontScale else 0f) +
        (if (board.news != null) 128f * fontScale else 0f) +
        (if (recap != null) (96f + recapCount * 50f) * fontScale else 0f) +
        (if (showTabs) 60f * fontScale else if (!hasActiveSection && hasHistory) 28f * fontScale else 0f)
    ).toInt()
    val pagerHeightDp = (58f * fontScale).toInt()
    val activePageSize = pageCapacity(
        maxHeightDp = maxHeightDp,
        overheadDp = overheadDp,
        rowHeightDp = (68f * fontScale).toInt(),
        pagerHeightDp = pagerHeightDp,
        totalItems = activeRows.size,
    )
    val recentPageSize = pageCapacity(
        maxHeightDp = maxHeightDp,
        overheadDp = overheadDp,
        rowHeightDp = (58f * fontScale).toInt(),
        pagerHeightDp = pagerHeightDp,
        totalItems = history.size,
    )
    val activePages = pageCount(activeRows.size, activePageSize)
    val recentPages = pageCount(history.size, recentPageSize)
    val safeActivePage = activePage.coerceIn(0, activePages - 1)
    val safeRecentPage = recentPage.coerceIn(0, recentPages - 1)
    LaunchedEffect(activePages) {
        if (activePage >= activePages) activePage = activePages - 1
    }
    LaunchedEffect(recentPages) {
        if (recentPage >= recentPages) recentPage = recentPages - 1
    }
    val currentPage = if (effectiveTab == SessionTab.ACTIVE) safeActivePage else safeRecentPage
    LaunchedEffect(effectiveTab, currentPage) {
        scrollState.scrollTo(0)
    }
    if (effectiveTab == SessionTab.ACTIVE) {
        val visibleRows = pageSlice(activeRows, safeActivePage, activePageSize)
        if (visibleRows.isNotEmpty()) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                var showedWorkflowHeader = false
                for (row in visibleRows) {
                    when (row) {
                        is ActiveRow.Entry -> {
                            val entry = row.session
                            val request = row.request
                            val idle = entry.id == pinned?.id && active.none { it.id == entry.id }
                            val previous = recent.find { it.session.id == entry.id && idle }
                            val completion = if (idle) recap?.completed?.find { it.id == entry.id }
                                ?: overview.find { it.id == entry.id }?.completed else null
                            val warning = board.warnings[entry.id]
                            val loop = board.loopDetails[entry.id]
                            val machineStatus = board.machineStatus(entry)
                            val unheard = machineStatus?.isUnheard == true
                            val highlightMachine = unheard || machineStatus?.isOutOfDate == true
                            val turn = board.turns[entry.id]
                            val start = turn?.startedAt?.takeIf { request == null }
                            val canStop = start != null && entry.directory.isNotBlank() && onStop != null && !unheard
                            val canQueue = start != null && entry.directory.isNotBlank() && onQueue != null && !unheard && !entry.standalone
                            val isWaiting = entry.id in waitingIds
                            key("s:${entry.id}:${request?.key}") {
                                val indent = if (row.indented) 12.dp else 0.dp
                                BoxWithConstraints(Modifier.fillMaxWidth().padding(start = indent)) {
                                    val controls = ((if (brief && !entry.standalone && !isWaiting) 48 else 0) +
                                        (if (canQueue) 44 else 0) + (if (canStop) 44 else 0)).dp
                                    // Android scales sp nonlinearly. Measure at the actual title size.
                                    val titleSize = with(LocalDensity.current) { 15.sp.toDp() }
                                    val stacked = maxWidth < controls + 31.dp + titleSize * 9
                                    val details: @Composable (Modifier) -> Unit = { width ->
                                        Row(width.clickable {
                                            if (request != null) onAsk(request) else if (previous != null) onResult(previous) else onOpen(entry.link())
                                        }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Image(painterResource(when {
                                                request != null -> R.drawable.hand
                                                warning != null -> R.drawable.warning
                                                previous != null -> when {
                                                    previous.notice.failed -> R.drawable.failure
                                                    previous.isUpdate -> R.drawable.update
                                                    else -> R.drawable.success
                                                }
                                                completion?.outcome == "succeeded" -> if (completion.isUpdate) R.drawable.update else R.drawable.success
                                                completion?.outcome == "failed" -> R.drawable.failure
                                                else -> R.drawable.cube
                                            }), null, Modifier.size(21.dp))
                                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                                    Text(entry.title, Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                    if (!stacked && start != null) Elapsed(start, board.clockOffset)
                                                }
                                                val badge = machineStatus?.let { machineBadgeText(it, now) }
                                                val scheduledLabel = if (entry.scheduled) stringResource(R.string.scheduled_label) else null
                                                val modelInfo = models[entry.id]
                                                val meta = compactRowMeta(entry.origin, scheduledLabel, badge, modelInfo?.name, highlightMachine)
                                                val contextLabel = modelInfo?.contextLabel
                                                if (meta.isNotBlank() || contextLabel != null) {
                                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                                        if (meta.isNotBlank()) {
                                                            val metaColor = when {
                                                                unheard -> Red
                                                                machineStatus?.isOutOfDate == true -> Yellow
                                                                else -> Muted
                                                            }
                                                            Text(meta, Modifier.weight(1f), color = metaColor, fontSize = 13.sp,
                                                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                        } else {
                                                            Spacer(Modifier.weight(1f))
                                                        }
                                                        if (contextLabel != null) {
                                                            Text(contextLabel, color = Muted, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                                                        }
                                                    }
                                                }
                                                if (request != null) {
                                                    val askLabel = request.holdReason?.let { stringResource(it.labelRes) } ?: stringResource(request.titleRes)
                                                    Text(askLabel, color = if (request.holdReason != null) Yellow else Orange, fontSize = 13.sp,
                                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                } else if (idle) {
                                                    if (previous == null && completion != null) Outcome(completion)
                                                    else Text(previous?.notice?.message ?: stringResource(R.string.idle),
                                                        color = if (previous?.notice?.failed == true) Red else Muted,
                                                        fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                } else if (!isWaiting) {
                                                    val liveActivity = liveActivityLabel(tools[entry.id], turn?.retrying == true)
                                                    if (liveActivity != null && warning != Warning.LOOPING) {
                                                        Crossfade(liveActivity, animationSpec = tween(150), label = "Actividad") {
                                                            Text(it, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                        }
                                                    }
                                                    if (warning != null) {
                                                        val warnText = if (warning == Warning.LOOPING && loop != null)
                                                            stringResource(R.string.loop_warning_detail, loop.failures, loop.target)
                                                        else stringResource(warning.label)
                                                        Text(warnText, color = Yellow, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                    }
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
                                            if (brief && !entry.standalone && !isWaiting) Pin(entry, pinned?.id == entry.id, onPin)
                                            if (canQueue) {
                                                IconButton(
                                                    onClick = { onQueue?.invoke(Stop(entry, requireNotNull(start))) },
                                                    modifier = Modifier.size(width = 44.dp, height = 48.dp),
                                                ) {
                                                    Icon(painterResource(R.drawable.queue),
                                                        contentDescription = stringResource(R.string.queue_session, entry.title), tint = Muted)
                                                }
                                            }
                                            if (canStop) {
                                                IconButton(
                                                    onClick = { onStop?.invoke(Stop(entry, requireNotNull(start))) },
                                                    modifier = Modifier.size(width = 44.dp, height = 48.dp),
                                                ) {
                                                    Icon(painterResource(R.drawable.stop),
                                                        contentDescription = stringResource(R.string.stop_session, entry.title), tint = Red)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        is ActiveRow.AgentToggle -> {
                            key("ag:${row.parent.id}") {
                                AgentGroupToggle(row.parent, row.children, row.open) {
                                    expanded = if (row.open) expanded - row.parent.id else expanded + row.parent.id
                                }
                            }
                        }
                        is ActiveRow.AgentDone -> {
                            key("ad:${row.item.id}") {
                                AgentDoneRow(row.item) { onOpen(sessionLink(it)) }
                            }
                        }
                        is ActiveRow.Workflow -> {
                            if (!showedWorkflowHeader) {
                                showedWorkflowHeader = true
                                Text(stringResource(R.string.workflows_section), color = Muted, fontSize = 13.sp)
                            }
                            val run = row.run
                            key("wf:${run.id}") {
                                Row(Modifier.fillMaxWidth().clickable { onOpen(workflowLink(run.id, run.directory)) }.heightIn(min = 48.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Image(painterResource(R.drawable.cube), null, Modifier.size(21.dp))
                                    Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                        Text(run.name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        val phaseText = if (run.phaseIndex != null && run.currentPhase != null) {
                                            stringResource(R.string.workflow_phase, run.phaseIndex!!, run.phases.size, run.currentPhase)
                                        } else {
                                            stringResource(if (run.state == WorkflowState.WAITING) R.string.workflow_waiting else R.string.workflow_running)
                                        }
                                        val agentsText = when {
                                            run.agentsTotal == 0 -> null
                                            run.agentsFailed > 0 -> pluralStringResource(R.plurals.workflow_agents_failed, run.agentsTotal, run.agentsDone, run.agentsTotal, run.agentsFailed)
                                            else -> pluralStringResource(R.plurals.workflow_agents, run.agentsTotal, run.agentsDone, run.agentsTotal)
                                        }
                                        val detail = listOfNotNull(phaseText, agentsText).joinToString(" · ")
                                        Text(detail, color = if (run.agentsFailed > 0) Yellow else Muted, fontSize = 13.sp,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (activePages > 1) {
            PagerBar(safeActivePage, activePages) { activePage = it }
        }
    } else if (hasHistory) {
        if (!showTabs) Text(stringResource(R.string.recent), color = Muted, fontSize = 13.sp)
        val visibleHistory = pageSlice(history, safeRecentPage, recentPageSize)
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (item in visibleHistory) key("r:${item.session.id}") {
                val notice = item.notice
                Row(Modifier.fillMaxWidth().clickable { onResult(item) }.heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Image(painterResource(when {
                        notice.failed -> R.drawable.failure
                        item.isUpdate -> R.drawable.update
                        else -> R.drawable.success
                    }), null, Modifier.size(21.dp))
                    Column(Modifier.weight(1f).padding(start = 10.dp)) {
                        Text(item.session.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${item.session.machine} · ${notice.message}", color = if (notice.failed) Red else Muted,
                            fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (brief) Pin(item.session, pinned?.id == item.session.id, onPin)
                }
            }
        }
        if (recentPages > 1) {
            PagerBar(safeRecentPage, recentPages) { recentPage = it }
        }
    }
}

@Composable
private fun AgentGroupToggle(parent: Session, children: List<ListedSession>, open: Boolean, onToggle: () -> Unit) {
    val done = children.count { it.completed != null }
    val angle by animateFloatAsState(if (open) 180f else 0f, tween(150), label = "Agentes")
    Row(Modifier.fillMaxWidth().clickable(onClick = onToggle).heightIn(min = 48.dp).padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(painterResource(R.drawable.chevron),
            stringResource(if (open) R.string.collapse_agents else R.string.expand_agents, parent.title),
            Modifier.rotate(angle), tint = Muted)
        Text(pluralStringResource(R.plurals.agents, children.size, done, children.size),
            color = Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun AgentDoneRow(item: Completion, onOpen: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onOpen(item.id) }.heightIn(min = 48.dp).padding(start = 18.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(item.title, Modifier.weight(1f), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Outcome(item)
    }
}

@Composable
private fun FocusPicker(board: Board, quietUntil: Long, onToggleQuiet: (() -> Unit)?, onFocus: (Focus) -> Unit) {
    if (onToggleQuiet != null) {
        val minutes = quietMinutesLeft(quietUntil)
        Action(
            if (minutes > 0) stringResource(R.string.quiet_active, minutes) else stringResource(R.string.quiet_title),
            Modifier.fillMaxWidth(),
            accent = minutes > 0,
            description = stringResource(if (minutes > 0) R.string.quiet_clear else R.string.quiet_hint),
            onClick = onToggleQuiet,
        )
    }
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
private fun QuickReply(
    target: Finished,
    hasChanges: Boolean,
    testsFailed: Boolean,
    onTextInput: (Boolean) -> Unit,
    onCancel: () -> Unit,
    onSend: (String) -> Unit,
) {
    var text by remember(target) { mutableStateOf("") }
    DisposableEffect(Unit) {
        onTextInput(true)
        onDispose { onTextInput(false) }
    }
    Subject(target.session, target.session.machine)
    val presets = quickReplyPresets(target.notice.failed, target.isUpdate, hasChanges, testsFailed)
    if (presets.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (preset in presets) {
                val prompt = stringResource(preset.promptRes)
                SuggestionChip(
                    onClick = { text = prompt },
                    label = { Text(stringResource(preset.labelRes), fontSize = 13.sp) },
                    colors = SuggestionChipDefaults.suggestionChipColors(containerColor = Wash, labelColor = Color.White),
                    border = null,
                )
            }
        }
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
private fun QueueReply(
    target: Stop,
    onTextInput: (Boolean) -> Unit,
    onCancel: () -> Unit,
    onSend: (String) -> Unit,
) {
    var text by remember(target) { mutableStateOf("") }
    DisposableEffect(Unit) {
        onTextInput(true)
        onDispose { onTextInput(false) }
    }
    Subject(target.session, target.session.machine)
    Text(stringResource(R.string.queue_hint), color = Muted, fontSize = 14.sp)
    OutlinedTextField(text, { if (it.length <= 500) text = it }, Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.instruction)) }, maxLines = 3,
        supportingText = { Text("${text.length}/500") })
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Action(stringResource(R.string.cancel), Modifier.weight(1f), onClick = onCancel)
        Button({ onSend(text) }, Modifier.weight(1f).heightIn(min = 48.dp), enabled = text.isNotBlank()) {
            Text(stringResource(R.string.queue_action))
        }
    }
}

@Composable
private fun QuestionEditor(ask: Ask, session: Session, maxHeight: Dp, padding: Dp, onTextInput: (Boolean) -> Unit,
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
        PanelBody(maxHeight, padding, Orange) {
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
    clearance: Dp = 0.dp,
    onRefresh: () -> Unit,
    onOpen: (Uri) -> Unit,
    hub: Hub? = null,
    live: Boolean = true,
    brief: Boolean = false,
    recap: Recap? = null,
    onDismissRecap: () -> Unit = {},
    onPin: (Session?) -> Unit = {},
    onProgress: (ProgressEvent) -> Unit = {},
    onLoopChange: (String, LoopDetail?) -> Unit = { _, _ -> },
    onStop: (suspend (Session, Long) -> Unit)? = null,
    onQueue: (suspend (Session, Long, String) -> Unit)? = null,
    focus: Focus? = null,
    onFocus: (Focus?) -> Unit = {},
    quietUntil: Long = 0L,
    onToggleQuiet: (() -> Unit)? = null,
    onDismissNews: () -> Unit = {},
    privateMode: Boolean = false,
    onTextInput: (Boolean) -> Unit = {},
    onPrompt: (suspend (Finished, String) -> Unit)? = null,
    demoAgents: List<ListedSession> = emptyList(),
    demoChanges: List<FileChange>? = null,
    demoTestsFailed: Boolean = false,
    onReply: suspend (Session, Ask, Answers) -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val chromeDp = clearance.value + padding.value
    val listMaxHeight = panelMaxHeightDp(screenHeightDp, chromeDp, forForm = false).dp
    val formMaxHeight = panelMaxHeightDp(screenHeightDp, chromeDp, forForm = true).dp
    if (privateMode) {
        PanelBody(listMaxHeight, padding, Color.White) {
            Text(stringResource(R.string.private_mode), color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Text(board.summary(context), color = Muted, fontSize = 15.sp)
            Text(stringResource(R.string.private_locked), color = Muted, fontSize = 14.sp)
        }
        return
    }
    val scope = rememberCoroutineScope()
    val turnChanged = stringResource(R.string.turn_changed)
    val stopUnknown = stringResource(R.string.stop_unknown)
    val promptUnknown = stringResource(R.string.prompt_unknown)
    val promptChanged = stringResource(R.string.prompt_changed)
    val queueChanged = stringResource(R.string.queue_changed)
    val queueUnknown = stringResource(R.string.queue_unknown)
    val wfApproved = stringResource(R.string.workflow_approved)
    val wfDeclined = stringResource(R.string.workflow_declined)
    val allowedOnce = stringResource(R.string.allowed_once)
    val permissionRejected = stringResource(R.string.permission_rejected)
    var page by remember { mutableStateOf(Page.SESSIONS) }
    // Keep one request pinned: an incoming event must never replace a button under a finger.
    var selected by remember { mutableStateOf(board.pending.firstOrNull()?.takeUnless { brief || recap?.requests?.contains(it.key) == true }) }
    var finished by remember { mutableStateOf(board.latest.takeIf { board.pending.isEmpty() && !brief }) }
    var stopping by remember { mutableStateOf<Stop?>(null) }
    var queuing by remember { mutableStateOf<Stop?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val ask = selected
    val result = finished?.notice
    val stop = stopping
    val queueTarget = queuing
    val session = finished?.session ?: board.sessions.find { it.id == ask?.session }
    val resultFiles by produceState(demoChanges, finished, hub) {
        val current = finished
        value = if (current != null && hub != null) hub.changes(current.session, current.notice) else demoChanges
    }
    val labels = mutableMapOf<String, String>()
    val compactLabels = mutableMapOf<String, CompactModel>()
    val entries = when {
        board.problem != null -> emptyList()
        stop != null -> listOf(stop.session)
        queueTarget != null -> listOf(queueTarget.session)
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
            compactLabels[entry.id] = CompactModel(name, percent?.let { stringResource(R.string.context_percent_short, it) })
        }
    }
    val tint = when {
        board.problem != null || result?.failed == true || stop != null -> Red
        ask != null -> Orange
        finished?.isUpdate == true -> Blue
        result != null -> Green
        else -> Color.White
    }
    fun list() {
        page = Page.SESSIONS
        selected = null
        finished = null
        stopping = null
        queuing = null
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
                    e is MachineUnheard -> e.explanation(context)
                    page == Page.QUEUE -> if (e is TurnChanged || e is Incomplete) queueChanged else queueUnknown
                    page == Page.PROMPT -> if (e is TurnChanged || e is Incomplete) promptChanged else promptUnknown
                    e is TurnChanged -> turnChanged
                    stop != null -> stopUnknown
                    else -> e.explanation(context)
                }
            } finally {
                sending = false
            }
        }
    }
    fun answer(session: Session, ask: Ask, choice: Choice) = submit {
        onReply(session, ask, ask.pick(choice.value))
        when {
            ask.kind == "workflow-approval" -> if (choice.value == "approve") wfApproved else wfDeclined
            ask.kind == "form" -> resources.getString(R.string.answer_feedback, choice.label)
            choice.value == "once" -> allowedOnce
            else -> permissionRejected
        }
    }
    MaterialTheme(colorScheme = darkColorScheme(primary = Orange, onPrimary = Color.Black)) {
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            key(ask?.key, finished, stop, queueTarget, page) {
                val forText = ask?.kind == "form" || page == Page.PROMPT || page == Page.QUEUE || page == Page.ANSWER
                val maxHeight = if (forText) formMaxHeight else listMaxHeight
                val scrollState = rememberScrollState()
                val sessionUnheard = session != null && board.isUnheard(session)
                if (ask != null && ask in board.pending && ask.fields.isNotEmpty() &&
                    (page == Page.ANSWER || ask.choices.isEmpty()) && session != null && session.directory.isNotBlank() &&
                    !sessionUnheard && board.problem == null && feedback == null && !sending) {
                    val sent = stringResource(R.string.answer_sent)
                    QuestionEditor(ask, session, formMaxHeight, padding, onTextInput,
                        { if (page == Page.ANSWER) page = Page.SESSIONS else list() }, { onOpen(session.link()) }) {
                        submit { onReply(session, ask, it); sent }
                    }
                } else PanelBody(maxHeight, padding, tint, scrollState) {
                    if (board.problem != null) {
                        Text(board.problem, color = Red)
                        Action(stringResource(R.string.refresh), Modifier.fillMaxWidth(), onClick = onRefresh)
                    } else if (feedback != null || sending) {
                        val sendingText = stringResource(R.string.sending)
                        Crossfade(feedback, animationSpec = tween(150), label = "Feedback") {
                            Text(it ?: sendingText, color = if (failed) Red else Green, fontWeight = FontWeight.SemiBold)
                        }
                        if (!sending) Action(stringResource(R.string.view_sessions), Modifier.fillMaxWidth(), onClick = ::list)
                    } else if (page == Page.FOCUS) {
                        TextButton(onClick = ::list) { Text(stringResource(R.string.view_sessions)) }
                        FocusPicker(board, quietUntil, onToggleQuiet) { onFocus(it); list() }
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
                    } else if (page == Page.PROMPT && onPrompt != null && finished != null) {
                        val target = requireNotNull(finished)
                        val sent = stringResource(R.string.sent)
                        val testsFailed = if (hub != null) hub.testsFailed(target.session, target.notice) else demoTestsFailed
                        QuickReply(target, resultFiles?.isNotEmpty() == true, testsFailed, onTextInput, { page = Page.SESSIONS }) { text ->
                            submit { onPrompt(target, text); sent }
                        }
                    } else if (page == Page.QUEUE && onQueue != null && queueTarget != null) {
                        val queuedLabel = stringResource(R.string.queued)
                        QueueReply(queueTarget, onTextInput, ::list) { text ->
                            submit { onQueue(queueTarget.session, queueTarget.startedAt, text); queuedLabel }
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
                        Text(stringResource(R.string.request_unavailable), color = Muted)
                        Action(stringResource(R.string.view_sessions), Modifier.fillMaxWidth(), onClick = ::list)
                    } else if (session != null && (ask != null || result != null)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val icon = when {
                                ask != null -> R.drawable.hand
                                result?.failed == true -> R.drawable.failure
                                finished?.isUpdate == true -> R.drawable.update
                                else -> R.drawable.success
                            }
                            Image(painterResource(icon), null, Modifier.size(19.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(ask?.let { stringResource(it.titleRes) } ?: when {
                                result?.failed == true -> stringResource(R.string.failed)
                                finished?.isUpdate == true -> stringResource(R.string.lead_update)
                                else -> stringResource(R.string.completed)
                            }, Modifier.weight(1f), color = tint, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Spacer(Modifier.width(8.dp))
                            Text(session.machine, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Subject(session, labels[session.id])
                        val machineStatus = board.machineStatus(session)
                        machineStatus?.let { machineWarningNote(it) }?.let { note ->
                            Text(note, color = if (machineStatus.isUnheard) Red else Yellow, fontSize = 13.sp)
                        }
                        ask?.holdReason?.let { hold ->
                            Text(stringResource(hold.labelRes), color = Yellow, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                        if (ask?.kind == "workflow-approval" && !ask.context.isNullOrBlank()) {
                            Text(ask.context, color = Muted, fontSize = 13.sp)
                        }
                        val command = ask?.kind == "permission" && (ask.choices.isNotEmpty() || ask.holdReason != null)
                        val message = if (ask != null) ask.description.ifBlank { stringResource(R.string.open_to_review) } else {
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
                        if (ask != null && ask.choices.isNotEmpty() && session.directory.isNotBlank() && !sessionUnheard) {
                            if (ask.kind == "permission" || ask.kind == "workflow-approval") {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Action(choiceLabel(ask, ask.choices.first()), Modifier.weight(1f), reject = true) {
                                        answer(session, ask, ask.choices.first())
                                    }
                                    Action(choiceLabel(ask, ask.choices.last()), Modifier.weight(1.55f), accent = true) {
                                        answer(session, ask, ask.choices.last())
                                    }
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
                            if (finished?.canPrompt == true && onPrompt != null && !sessionUnheard &&
                                board.active.none { it.id == session.id }) {
                                Action(stringResource(R.string.quick_reply), Modifier.fillMaxWidth(), accent = true) {
                                    page = Page.PROMPT
                                }
                            }
                            Action(stringResource(R.string.open_session), Modifier.fillMaxWidth()) { onOpen(session.link()) }
                        }
                        if (brief || recap != null || board.active.size > 1 || board.pending.size > 1 ||
                            board.workflows.isNotEmpty() || result != null || board.recent.isNotEmpty()) {
                            TextButton(onClick = ::list, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.view_sessions), color = Muted)
                            }
                        }
                        if (result != null) {
                            resultFiles?.let {
                                if (it.isEmpty()) Text(stringResource(R.string.no_changes), color = Muted, fontSize = 13.sp)
                                else Changes(it)
                            }
                        }
                    } else {
                        SessionList(board, hub.takeIf { live }, onRefresh, onOpen, { selected = it }, { finished = it },
                            if (onStop == null) null else { target -> stopping = target },
                            if (onQueue == null) null else { target -> queuing = target; page = Page.QUEUE },
                            compactLabels, brief, onPin, recap, onDismissRecap, onProgress, onLoopChange, focus,
                            quietUntil, onToggleQuiet, onDismissNews, {
                                if (it == Page.FOCUS && focus != null) onFocus(null) else page = it
                            }, demoAgents, maxHeight.value.toInt(), scrollState)
                    }
                }
            }
        }
    }
}

package io.github.josuegalre.island

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.PowerManager
import android.os.RemoteException
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import com.sameerasw.island.sdk.*
import com.sameerasw.island.sdk.compose.ComposeIslandProviderService
import com.sameerasw.island.sdk.compose.islandSnapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlin.random.Random

private const val ITEM = "sessions"

private val Board.failed get() = problem != null || (pending.isEmpty() && result?.failed == true)

private val Board.statusIcon get() = when {
    failed -> R.drawable.failure
    pending.isNotEmpty() -> R.drawable.hand
    result != null -> R.drawable.success
    warnings.isNotEmpty() -> R.drawable.warning
    else -> R.drawable.cube
}

class IslandService : ComposeIslandProviderService() {
    private val main = MainScope()
    private val connection by lazy { Connection(this) }
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val off = intent.action == Intent.ACTION_SCREEN_OFF
            if (off && connection.configured && connection.lockedAt == 0L) connection.lockedAt = System.currentTimeMillis()
            reconcile(off)
        }
    }
    private val settings = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        focus = connection.focus
        privateMode = connection.privateMode
        if (key == "hub" || key == null) {
            stopWatching()
            reconcile()
        } else if (key == "focus" || key == "private") publish()
    }
    private var watch: Job? = null
    private var board by mutableStateOf(Board())
    private var hub by mutableStateOf<Hub?>(null)
    private var refresh: () -> Unit = {}
    private var lastPeek: String? = null
    private var recap by mutableStateOf<Recap?>(null)
    private var announcing by mutableStateOf(false)
    private var privateMode by mutableStateOf(false)
    private var focus by mutableStateOf<Focus?>(null)
    private val visible by derivedStateOf { board.focused(focus) }
    private val visibleRecap by derivedStateOf { recap?.current(visible, focus) }
    private val showRecap get() = announcing && !visibleRecap?.completed.isNullOrEmpty()
    private val observed = mutableMapOf<String, Long>()
    private val briefSummary get() = when {
        visible.problem != null || visible.pending.isNotEmpty() -> visible.summary
        privateMode -> getString(R.string.private_mode)
        showRecap -> recapLabel()
        visible.pinned != null -> getString(R.string.pinned_name, visible.pinned?.title)
        visible.lead == null && visible.recent.isNotEmpty() -> getString(R.string.recent_count, visible.recent.size)
        focus != null -> getString(R.string.focus_summary, visible.summary)
        visible.lead == null -> getString(R.string.connected_idle)
        else -> visible.summary
    }

    private fun recapLabel() = getString(R.string.completed_count, visibleRecap?.completed?.size ?: 0)

    override fun onCreate() {
        super.onCreate()
        focus = connection.focus
        privateMode = connection.privateMode
        ContextCompat.registerReceiver(this, screen, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        connection.preferences.registerOnSharedPreferenceChangeListener(settings)
    }

    override fun onAttached(host: IslandHostHandle, info: HostInfo) {
        main.launch {
            if (this@IslandService.host === host) {
                reconcile()
                publish()
            }
        }
    }

    override fun onHostDetached() {
        super.onHostDetached()
        main.launch { stopWatching() }
    }

    override fun onDestroy() {
        connection.preferences.unregisterOnSharedPreferenceChangeListener(settings)
        unregisterReceiver(screen)
        main.cancel()
        super.onDestroy()
    }

    private fun unlocked() = getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun stopWatching() {
        watch?.cancel()
        watch = null
        refresh = {}
        hub = null
        board = Board()
        observed.clear()
        recap = null
        announcing = false
        lastPeek = null
        MainActivity.pendingLink = null
    }

    private fun reconcile(off: Boolean = false) {
        if (off || host == null || !unlocked() || !connection.configured) {
            stopWatching()
            send { it.publish(IslandPayload()) }
            return
        }
        if (watch?.isActive == true) return
        watch = main.launch {
            val routes = try {
                withContext(Dispatchers.IO) { connection.read() } ?: return@launch
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                board = Board(problem = "Volvé a conectar el hub.")
                publish()
                return@launch
            }
            board = Board(problem = getString(R.string.connecting))
            publish()
            monitor(routes)
        }
    }

    private suspend fun monitor(routes: HubRoutes) = coroutineScope {
        val updates = Channel<Unit>(Channel.CONFLATED)
        var notice: ResultNotice? = null
        var history = emptyList<ResultNotice>()
        var streamProblem: String? = null
        var expiry: Job? = null
        val checks = mutableMapOf<String, Job>()
        val unlockedAt = System.currentTimeMillis()
        var recheck = false
        var refreshQuestions = true
        var workflowDirectory: String? = null
        var loading: Job? = null
        var retries = 0
        refresh = {
            recheck = true
            refreshQuestions = true
            updates.trySend(Unit)
        }
        fun disconnected(message: String) {
            hub = null
            loading?.cancel()
            retries = 0
            streamProblem = message
            checks.values.forEach { it.cancel() }
            checks.clear()
            board = board.copy(problem = message)
            publish()
        }
        suspend fun stream(online: Boolean) {
            if (!online) {
                disconnected(getString(R.string.hub_offline))
                return
            }
            if (hub != null) disconnected(getString(R.string.connecting))
            var retry = 2_000L
            while (isActive) {
                val started = SystemClock.elapsedRealtime()
                try {
                    val client = routes.select()
                    hub = client
                    refreshQuestions = true
                    client.events().collect { update ->
                        streamProblem = null
                        if (update.questionsChanged || update.notice != null) refreshQuestions = true
                        update.workflowDirectory?.let { workflowDirectory = it }
                        if (update.notice != null) {
                            history = history.record(update.notice)
                            notice = update.notice
                            expiry?.cancel()
                            expiry = launch {
                                delay(20_000)
                                notice = null
                                board = board.copy(result = null, sessions = board.active)
                                publish()
                            }
                        }
                        updates.trySend(Unit)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    disconnected(e.explanation())
                    if (e is HttpFailure && e.code in listOf(401, 403)) return
                }
                if (SystemClock.elapsedRealtime() - started >= 60_000) retry = 2_000L
                delay(retry + Random.nextLong(500))
                retry = (retry * 2).coerceAtMost(60_000L)
            }
        }
        launch { connection.networks(routes).collectLatest { stream(it) } }
        suspend fun snapshot(client: Hub) {
            try {
                val previousNotice = notice
                val previousHistory = history
                val pin = connection.pinned
                val questions = refreshQuestions
                refreshQuestions = false
                val next = client.board(previousNotice, previousHistory, pin, questions, workflowDirectory)
                val lockedAt = connection.lockedAt
                val missed = if (lockedAt != 0L) {
                    val completed = client.completed(lockedAt + next.clockOffset, unlockedAt + next.clockOffset)
                    Recap(completed, next.pending.map { it.key }.toSet())
                } else null
                if (previousNotice != notice || previousHistory != history || pin != connection.pinned) {
                    refresh()
                    return
                }
                if (missed != null) {
                    connection.lockedAt = 0
                    if (missed.completed.isNotEmpty()) {
                        announcing = true
                        launch {
                            delay(20_000)
                            announcing = false
                            publish()
                        }
                    }
                }
                recap = (missed ?: recap)?.current(next)
                val trackable = next.active.filter { session ->
                    next.turns[session.id]?.startedAt != null && session.directory.isNotBlank() &&
                        next.pending.none { it.session == session.id } && streamProblem == null
                }
                val unchanged = trackable.map { it.id }.filter { board.turns[it] == next.turns[it] }.toSet()
                observed.keys.removeAll { id -> id !in next.turns || board.turns[id]?.startedAt != next.turns[id]?.startedAt }
                for (id in checks.keys.toList()) {
                    val newStep = id in board.warnings && board.models[id]?.tokens != next.models[id]?.tokens
                    if (recheck || newStep || id !in unchanged) checks.remove(id)?.cancel()
                }
                recheck = false
                val warnings = board.warnings.filterKeys { it in unchanged }
                board = next.copy(problem = streamProblem, warnings = warnings)
                for (session in trackable) {
                    checks.getOrPut(session.id) {
                        launch { checkProgress(client, session, next.turns.getValue(session.id)) }
                    }
                }
                retries = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                board = board.copy(problem = e.explanation())
                if (retries < 3 && (e !is HttpFailure || e.code !in listOf(401, 403))) {
                    val attempt = ++retries
                    launch {
                        delay(2_000L shl attempt)
                        if (retries == attempt) refresh()
                    }
                }
            }
            publish()
        }
        for (signal in updates) {
            delay(180)
            updates.tryReceive()
            val client = hub ?: continue
            loading = launch { snapshot(client) }
            loading.join()
        }
    }

    private suspend fun checkProgress(client: Hub, session: Session, turn: Turn) {
        val id = session.id
        val start = requireNotNull(turn.startedAt)
        fun now() = System.currentTimeMillis() + board.clockOffset
        var due = minOf(maxOf(start, observed[id] ?: 0) + QUIET_MS, start + COMMAND_MS)
        while (true) {
            delay(due - now())
            val progress = client.progress(session, turn) { observed[id] ?: 0 } ?: return
            val at = now()
            val warning = progress.warning(at)
            if (board.warnings[id] != warning) {
                board = board.copy(warnings = if (warning == null) board.warnings - id else board.warnings + (id to warning))
                publish()
            }
            // Only rearm on evidence of newer work or an outstanding command deadline.
            due = progress.nextCheck(at) ?: return
        }
    }

    private fun onProgress(event: ProgressEvent) {
        val id = event.session
        if (id !in board.turns) return
        observed[id] = System.currentTimeMillis() + board.clockOffset
        val model = event.model ?: board.models[id]
        val tokens = event.tokens
        if (model != null && (tokens != null || model.key != board.models[id]?.key)) {
            board = board.copy(models = board.models + (id to model.copy(tokens = tokens)))
        }
        when (board.warnings[id]) {
            Warning.QUIET -> {
                board = board.copy(warnings = board.warnings - id)
                publish()
                refresh()
            }
            Warning.COMMAND -> if (event.tool?.ended == true) refresh()
            null -> Unit
        }
    }

    private fun send(action: (IslandHostHandle) -> Unit) {
        try {
            host?.let(action)
        } catch (_: RemoteException) {
            stopWatching()
        }
    }

    private fun publish() {
        val board = visible
        if (hub == null && board.problem == null || !unlocked()) return
        val ask = board.pending.firstOrNull()
        val result = board.result
        val summary = showRecap && ask == null && result == null
        val warning = board.warnings.entries.firstOrNull()
        val line = when {
            board.failed -> "Error"
            ask != null -> ask.title
            result != null -> "Listo"
            summary -> recapLabel()
            warning != null -> getString(warning.value.label)
            else -> board.summary
        }
        val count = when {
            board.problem != null || (ask == null && result != null) || summary -> null
            ask != null -> board.pending.size.toString()
            else -> board.active.size.toString()
        }
        val item = IslandItemPayload(
            key = ITEM, priority = 35, priorityOverride = if (ask != null && !board.failed) 17 else null,
            compactVisible = (board.lead != null || summary) && board.problem == null,
            compact = listOf(IslandCellPayload("activity", "status", count, IslandTone.NONE)),
            line = IslandLinePayload(line, when {
                privateMode || summary -> getString(R.string.brief_title)
                warning != null && ask == null && result == null && board.problem == null ->
                    board.sessions.find { it.id == warning.key }?.project?.take(80) ?: board.lineEnd
                else -> board.lineEnd
            }, "status", IslandTone.NONE),
            expanded = IslandExpandedPayload(240, scrollable = true),
        )
        val brief = BriefCardPayload("overview", getString(R.string.brief_short_title), briefSummary, "status",
            IslandTone.NONE, pageHeightDp = 240, drawsContent = true)
        val payload = IslandPayload(items = listOf(item), briefCards = listOf(brief))
        val key = ask?.key ?: result?.let { "${it.session}:${it.message}" }
            ?: if (summary) "wake" else warning?.let { "${it.key}:${it.value}" }
        send {
            it.publish(payload, mapOf("status" to requireNotNull(getDrawable(board.statusIcon)).toBitmap(72, 72)))
            if (key != null && key != lastPeek && board.problem == null) it.peek(ITEM, 3_500)
        }
        if (board.problem == null) lastPeek = key
    }

    override fun onSurfaceTouch(itemKey: String, event: MotionEvent) {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) main.launch { send { it.keepAlive(itemKey) } }
        super.onSurfaceTouch(itemKey, event)
    }

    @Composable
    override fun ExpandedContent(itemKey: String) {
        val info = hostInfoState.value ?: return
        if (hub == null && board.problem == null) return
        if (IslandSurfaceKey.isCard(itemKey)) {
            BriefCard(visible.statusIcon, briefSummary, IslandSurfaceKey.cardShape(itemKey) == IslandCardShape.SQUARE,
                Modifier.fillMaxSize().islandSnapshot { bitmap -> send { it.snapshot(itemKey, bitmap) } })
            return
        }
        val density = LocalDensity.current
        LaunchedEffect(Unit) { refresh() }
        val clearance = with(density) { info.cameraClearancePx.toDp() }
        val padding = with(density) { (info.outsetPx + info.expandedPaddingPx).toDp().coerceAtLeast(16.dp) }
        val radius = with(density) { info.cornerPx.toDp() }
        Box(Modifier.fillMaxWidth().wrapContentHeight(align = Alignment.Top, unbounded = true)
            .onSizeChanged { size -> send { it.resize(itemKey, size.height) } }
            .islandSnapshot { bitmap -> send { it.snapshot(itemKey, bitmap) } }
            .clip(RoundedCornerShape(radius))
            .padding(top = clearance)) {
            val current = hub
            key(current, focus, privateMode) {
                val brief = IslandSurfaceKey.isBrief(itemKey)
                IslandPanel(visible, padding, onRefresh = { refresh() }, hub = current, brief = brief,
                    privateMode = privateMode, focus = focus, onFocus = { connection.focus = it },
                    onTextInput = { active -> send { it.setTextInput(itemKey, active) } },
                    onPrompt = { target, text ->
                        send { it.keepAlive(itemKey) }
                        try {
                            requireNotNull(current).prompt(target, text) {
                                hub === current && host != null && unlocked() && !privateMode &&
                                    visible.problem == null && target in visible.recent &&
                                    visible.active.none { it.id == target.session.id }
                            }
                        } finally {
                            refresh()
                        }
                    },
                    recap = visibleRecap, onDismissRecap = {
                        recap = null
                        announcing = false
                        publish()
                    }, onProgress = ::onProgress, onPin = { session ->
                        if (current != null && current === hub && unlocked()) {
                            connection.pinned = session?.id
                            board = board.copy(pinned = session)
                            publish()
                        }
                    },
                    onStop = { session, start ->
                        send { it.keepAlive(itemKey) }
                        try {
                            requireNotNull(current).interrupt(session, start) {
                                hub === current && unlocked() && host != null && !privateMode && board.problem == null &&
                                    board.turns[session.id]?.startedAt == start
                            }
                        } finally {
                            refresh()
                        }
                    }, onOpen = { link ->
                        // Only Essentials can bring our activity to the foreground from a remote surface.
                        MainActivity.pendingLink = link
                        send { it.openApp(itemKey) }
                        main.launch {
                            delay(5_000)
                            if (MainActivity.pendingLink == link) MainActivity.pendingLink = null
                        }
                    }) { session, ask, value ->
                        if (current == null || hub !== current || !unlocked() || board.problem != null || ask !in board.pending) throw Changed()
                        send { it.keepAlive(itemKey) }
                        try {
                            current.reply(session, ask, value) { hub === current && unlocked() && host != null && !privateMode }
                        } finally {
                            refresh()
                        }
                    }
            }
        }
    }
}

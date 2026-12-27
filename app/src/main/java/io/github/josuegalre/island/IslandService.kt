package io.github.josuegalre.island

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.PowerManager
import android.os.RemoteException
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.dp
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

private fun Board.statusIcon(notifications: NotificationPrefs, isQuiet: Boolean): Int {
    val showResult = result != null && !isQuiet && (if (result.failed) notifications.errors else notifications.results)
    val showNews = news != null && !isQuiet && notifications.news
    val showWarnings = warnings.isNotEmpty() && !isQuiet && notifications.warnings
    return when {
        problem != null || (pending.isEmpty() && showResult && result?.failed == true) -> R.drawable.failure
        pending.isNotEmpty() -> R.drawable.hand
        showResult -> if (latest?.isUpdate == true) R.drawable.update else R.drawable.success
        showNews -> when {
            news?.failed == true -> R.drawable.failure
            news?.kind == NewsKind.WORKFLOW_DONE -> R.drawable.success
            else -> R.drawable.update
        }
        showWarnings -> R.drawable.warning
        else -> R.drawable.cube
    }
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
        quietUntil = connection.quietUntil
        notifications = connection.notifications
        language = AppLanguage.read(this)
        scheduleQuietExpiry()
        if (key == "hub" || key == null) {
            stopWatching()
            reconcile()
        } else if (key == "focus" || key == "private" || key == "quietUntil" || key == "language" || key.startsWith("notify_")) {
            if (key == "language") localeRevision++
            if (!notifications.news || isQuiet) clearNews()
            publish()
        }
    }
    private var watch: Job? = null
    private var quietExpiry: Job? = null
    private var newsExpiry: Job? = null
    private var board by mutableStateOf(Board())
    private var hub by mutableStateOf<Hub?>(null)
    private var refresh: () -> Unit = {}
    private var lastPeek: String? = null
    private var recap by mutableStateOf<Recap?>(null)
    private var announcing by mutableStateOf(false)
    private var privateMode by mutableStateOf(false)
    private var focus by mutableStateOf<Focus?>(null)
    private var quietUntil by mutableLongStateOf(0L)
    private var notifications by mutableStateOf(NotificationPrefs())
    private var activeNews by mutableStateOf<NewsNotice?>(null)
    private var language by mutableStateOf(AppLanguage.SYSTEM)
    private var localeRevision by mutableIntStateOf(0)
    private val isQuiet get() = quietUntil > System.currentTimeMillis()
    private val visible by derivedStateOf { board.copy(news = activeNews.takeIf { notifications.news && !isQuiet }).focused(focus) }
    private val visibleRecap by derivedStateOf { recap?.current(visible, focus) }
    private val showRecap get() = announcing && !isQuiet && notifications.results && !visibleRecap?.completed.isNullOrEmpty()
    private val observed = mutableMapOf<String, Long>()
    private fun uiContext(): Context = localized(language)
    private fun briefSummary(ctx: Context): String = when {
        visible.problem != null || visible.pending.isNotEmpty() -> visible.summary(ctx)
        privateMode -> ctx.getString(R.string.private_mode)
        showRecap -> recapLabel(ctx)
        visible.pinned != null -> ctx.getString(R.string.pinned_name, visible.pinned?.title)
        visible.lead == null && isQuiet -> ctx.getString(R.string.quiet_active, quietMinutesLeft(quietUntil))
        visible.lead == null && visible.workflows.isNotEmpty() -> visible.summary(ctx)
        visible.lead == null && visible.recent.isNotEmpty() -> ctx.getString(R.string.recent_count, visible.recent.size)
        focus != null -> ctx.getString(R.string.focus_summary, visible.summary(ctx))
        visible.lead == null -> ctx.getString(R.string.connected_idle)
        else -> visible.summary(ctx)
    }

    private fun recapLabel(ctx: Context): String {
        val items = visibleRecap?.completed.orEmpty()
        val updates = items.count { it.isUpdate }
        return when {
            items.isEmpty() || updates == 0 -> ctx.getString(R.string.completed_count, items.size)
            updates == items.size -> ctx.getString(R.string.updates_count, items.size)
            else -> ctx.getString(R.string.recap_mixed_count, items.size)
        }
    }

    private fun scheduleQuietExpiry() {
        quietExpiry?.cancel()
        quietExpiry = null
        val remaining = quietUntil - System.currentTimeMillis()
        if (remaining > 0L) {
            quietExpiry = main.launch {
                delay(remaining)
                if (connection.quietUntil <= System.currentTimeMillis()) {
                    connection.quietUntil = 0L
                    quietUntil = 0L
                    publish()
                }
            }
        }
    }

    private fun showNews(notice: NewsNotice) {
        if (!notifications.news || isQuiet) return
        activeNews = notice
        newsExpiry?.cancel()
        newsExpiry = main.launch {
            delay(15_000)
            if (activeNews?.id == notice.id) {
                activeNews = null
                publish()
            }
        }
        publish()
    }

    private fun clearNews() {
        newsExpiry?.cancel()
        newsExpiry = null
        activeNews = null
    }

    override fun onCreate() {
        super.onCreate()
        focus = connection.focus
        privateMode = connection.privateMode
        quietUntil = connection.quietUntil
        notifications = connection.notifications
        language = AppLanguage.read(this)
        scheduleQuietExpiry()
        ContextCompat.registerReceiver(this, screen, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        connection.preferences.registerOnSharedPreferenceChangeListener(settings)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        language = AppLanguage.read(this)
        localeRevision++
        publish()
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
        stopWatching()
        quietExpiry?.cancel()
        main.cancel()
        super.onDestroy()
    }

    private fun unlocked() = getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun stopWatching() {
        watch?.cancel()
        watch = null
        refresh = {}
        hub?.close()
        hub = null
        board = Board()
        observed.clear()
        recap = null
        announcing = false
        clearNews()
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
                board = Board(problem = uiContext().getString(R.string.reconnect_hub))
                publish()
                return@launch
            }
            board = Board(problem = uiContext().getString(R.string.connecting))
            publish()
            monitor(routes)
        }
    }

    private suspend fun monitor(routes: HubRoutes) = coroutineScope {
        val updates = Channel<Unit>(Channel.CONFLATED)
        var notice: ResultNotice? = null
        var history = emptyList<ResultNotice>()
        val incoming = mutableListOf<ResultNotice>()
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
            hub?.close()
            hub = null
            loading?.cancel()
            incoming.clear()
            retries = 0
            streamProblem = message
            checks.values.forEach { it.cancel() }
            checks.clear()
            board = board.copy(problem = message)
            publish()
        }
        suspend fun stream(online: Boolean) {
            if (!online) {
                disconnected(uiContext().getString(R.string.hub_offline))
                return
            }
            if (hub != null) disconnected(uiContext().getString(R.string.connecting))
            var retry = 2_000L
            while (isActive) {
                val started = SystemClock.elapsedRealtime()
                var client: Hub? = null
                try {
                    client = routes.select()
                    hub = client
                    refreshQuestions = true
                    client.events().collect { update ->
                        streamProblem = null
                        update.permissionHold?.let { client.notePermissionHold(it) }
                        val workflowNews = update.workflowRun?.let { client.noteWorkflowRun(it) }
                        (update.news ?: workflowNews)?.let { showNews(it) }
                        if (update.questionsChanged || update.notice != null) refreshQuestions = true
                        update.workflowDirectory?.let { workflowDirectory = it }
                        if (update.notice != null) incoming.add(update.notice)
                        updates.trySend(Unit)
                    }
                } catch (e: CancellationException) {
                    client?.close()
                    throw e
                } catch (e: Exception) {
                    client?.close()
                    disconnected(e.explanation(uiContext()))
                    if (e is HttpFailure && e.code in listOf(401, 403)) return
                    if (e is RelayError.Closed && e.isDuplicateClient) {
                        delay(600_000L)
                        continue
                    }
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
                val arrived = incoming.toList()
                val pin = connection.pinned
                val questions = refreshQuestions
                refreshQuestions = false
                var nextNotice = previousNotice
                var nextHistory = previousHistory
                var notified = false
                val next = client.board(
                    notice = previousNotice,
                    history = previousHistory,
                    pin = pin,
                    refreshQuestions = questions,
                    workflowDirectory = workflowDirectory,
                    arrived = arrived,
                    onWorkflowNews = { showNews(it) },
                ) { n, h, fresh ->
                    nextNotice = n
                    nextHistory = h
                    notified = fresh
                }
                val lockedAt = connection.lockedAt
                val missed = if (lockedAt != 0L) {
                    val completed = client.completed(lockedAt + next.clockOffset, unlockedAt + next.clockOffset)
                    Recap(completed, next.pending.map { it.key }.toSet())
                } else null
                if (arrived.isNotEmpty()) incoming.subList(0, arrived.size).clear()
                val changed = incoming.isNotEmpty() || previousNotice != notice || previousHistory != history || pin != connection.pinned
                history = nextHistory
                if (notified) {
                    val allowed = nextNotice != null && !isQuiet &&
                        (if (nextNotice!!.failed) notifications.errors else notifications.results)
                    if (allowed) {
                        notice = nextNotice
                        expiry?.cancel()
                        expiry = launch {
                            delay(20_000)
                            notice = null
                            board = board.copy(result = null, sessions = board.active)
                            publish()
                        }
                    } else if (notice?.session == nextNotice?.session) {
                        notice = null
                        expiry?.cancel()
                    }
                } else if (nextNotice == null && previousNotice != null && notice == previousNotice) {
                    notice = null
                    expiry?.cancel()
                }
                if (changed) {
                    refresh()
                    return
                }
                if (missed != null) {
                    connection.lockedAt = 0
                    if (missed.completed.isNotEmpty() && !isQuiet && notifications.results) {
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
                val loopDetails = board.loopDetails.filterKeys { it in unchanged }
                val displayResult = if (notice != null) next.result else null
                board = next.copy(
                    problem = streamProblem,
                    result = displayResult,
                    sessions = if (displayResult == null) next.active else next.sessions,
                    warnings = warnings,
                    loopDetails = loopDetails,
                )
                for (session in trackable) {
                    checks.getOrPut(session.id) {
                        launch { checkProgress(client, session, next.turns.getValue(session.id)) }
                    }
                }
                retries = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                board = board.copy(problem = e.explanation(uiContext()))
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
            val loop = progress.looping
            if (board.warnings[id] != warning || board.loopDetails[id] != loop) {
                board = board.copy(
                    warnings = if (warning == null) board.warnings - id else board.warnings + (id to warning),
                    loopDetails = if (loop == null) board.loopDetails - id else board.loopDetails + (id to loop),
                )
                publish()
            }
            // Only rearm on evidence of newer work or an outstanding command deadline.
            due = progress.nextCheck(at) ?: return
        }
    }

    private fun onLoopChange(id: String, detail: LoopDetail?) {
        if (id !in board.turns) return
        val current = board.warnings[id]
        if (detail != null) {
            if (current != Warning.LOOPING || board.loopDetails[id] != detail) {
                board = board.copy(
                    warnings = board.warnings + (id to Warning.LOOPING),
                    loopDetails = board.loopDetails + (id to detail),
                )
                publish()
            }
        } else if (current == Warning.LOOPING || id in board.loopDetails) {
            board = board.copy(
                warnings = if (current == Warning.LOOPING) board.warnings - id else board.warnings,
                loopDetails = board.loopDetails - id,
            )
            publish()
        }
    }

    private fun onProgress(event: ProgressEvent) {
        if (event.permissionHold != null || event.workflowRun != null || event.news != null) {
            val workflowNews = event.workflowRun?.let { hub?.noteWorkflowRun(it) }
            (event.news ?: workflowNews)?.let { showNews(it) }
            if (event.permissionHold != null || event.workflowRun != null) refresh()
            return
        }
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
            Warning.LOOPING, null -> Unit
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
        val ctx = uiContext()
        val quiet = isQuiet
        val ask = board.pending.firstOrNull()
        val result = board.result?.takeIf { !quiet && (if (it.failed) notifications.errors else notifications.results) }
        val news = board.news?.takeIf { !quiet && notifications.news }
        val summary = showRecap && ask == null && result == null
        val warning = board.warnings.entries.firstOrNull()?.takeIf { !quiet && notifications.warnings }
        val failed = board.problem != null || (ask == null && result?.failed == true)
        val line = when {
            failed -> ctx.getString(R.string.failed)
            ask != null -> ctx.getString(ask.titleRes)
            result != null -> ctx.getString(if (board.latest?.isUpdate == true) R.string.lead_update_short else R.string.completed)
            summary -> recapLabel(ctx)
            news != null -> news.resolvedTitle(ctx)
            warning != null -> ctx.getString(warning.value.label)
            else -> board.summary(ctx)
        }
        val count = when {
            board.problem != null || (ask == null && (result != null || news != null)) || summary -> null
            ask != null -> board.pending.size.toString()
            board.active.isNotEmpty() -> board.active.size.toString()
            board.workflows.isNotEmpty() -> board.workflows.size.toString()
            else -> null
        }
        val compactVisible = board.problem == null && when {
            ask != null -> true
            quiet -> false
            else -> board.lead != null || board.workflows.isNotEmpty() || news != null || summary
        }
        val item = IslandItemPayload(
            key = ITEM, priority = 35, priorityOverride = if (ask != null && !failed) 17 else null,
            compactVisible = compactVisible,
            compact = listOf(IslandCellPayload("activity", "status", count, IslandTone.NONE)),
            line = IslandLinePayload(line, when {
                privateMode || summary -> ctx.getString(R.string.brief_title)
                news != null && ask == null && result == null && board.problem == null ->
                    news.body.ifBlank { ctx.getString(R.string.brief_title) }.take(80)
                warning != null && ask == null && result == null && board.problem == null ->
                    board.sessions.find { it.id == warning.key }?.project?.take(80) ?: board.lineEnd
                else -> board.lineEnd
            }, "status", IslandTone.NONE),
            expanded = IslandExpandedPayload(240, scrollable = true),
        )
        val icon = board.statusIcon(notifications, quiet)
        val brief = BriefCardPayload("overview", ctx.getString(R.string.brief_short_title), briefSummary(ctx), "status",
            IslandTone.NONE, pageHeightDp = 240, drawsContent = true)
        val payload = IslandPayload(items = listOf(item), briefCards = listOf(brief))
        val key = ask?.key
            ?: result?.let { "${it.session}:${it.message}" }
            ?: if (summary) "wake" else news?.id
            ?: warning?.let { "${it.key}:${it.value}" }
        send {
            it.publish(payload, mapOf("status" to requireNotNull(getDrawable(icon)).toBitmap(72, 72)))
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
        val baseContext = LocalContext.current
        val baseConfig = LocalConfiguration.current
        val localizedContext = remember(baseContext, baseConfig, language, localeRevision) {
            baseContext.localized(language, baseConfig)
        }
        CompositionLocalProvider(
            LocalContext provides localizedContext,
            LocalConfiguration provides localizedContext.resources.configuration,
            LocalResources provides localizedContext.resources,
        ) {
            if (IslandSurfaceKey.isCard(itemKey)) {
                BriefCard(visible.statusIcon(notifications, isQuiet), briefSummary(localizedContext),
                    IslandSurfaceKey.cardShape(itemKey) == IslandCardShape.SQUARE,
                    Modifier.fillMaxSize().islandSnapshot { bitmap -> send { it.snapshot(itemKey, bitmap) } })
                return@CompositionLocalProvider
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
                key(current, focus, privateMode, language, localeRevision) {
                    val brief = IslandSurfaceKey.isBrief(itemKey)
                    IslandPanel(
                        board = visible,
                        padding = padding,
                        clearance = clearance,
                        onRefresh = { refresh() },
                        hub = current,
                        brief = brief,
                        privateMode = privateMode,
                        focus = focus,
                        onFocus = { connection.focus = it },
                        quietUntil = quietUntil,
                        onToggleQuiet = { connection.toggleQuiet() },
                        onDismissNews = {
                            clearNews()
                            publish()
                        },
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
                        onQueue = { session, start, text ->
                            send { it.keepAlive(itemKey) }
                            try {
                                requireNotNull(current).queue(session, start, text) {
                                    hub === current && unlocked() && host != null && !privateMode && board.problem == null &&
                                        board.turns[session.id]?.startedAt == start
                                }
                            } finally {
                                refresh()
                            }
                        },
                        recap = visibleRecap,
                        onDismissRecap = {
                            recap = null
                            announcing = false
                            publish()
                        },
                        onProgress = ::onProgress,
                        onLoopChange = ::onLoopChange,
                        onPin = { session ->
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
                        },
                        onOpen = { link ->
                            // Only Essentials can bring our activity to the foreground from a remote surface.
                            MainActivity.pendingLink = link
                            send { it.openApp(itemKey) }
                            main.launch {
                                delay(5_000)
                                if (MainActivity.pendingLink == link) MainActivity.pendingLink = null
                            }
                        },
                    ) { session, ask, value ->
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
}

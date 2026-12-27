package io.github.josuegalre.island

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.sameerasw.island.sdk.HostGrantStore
import com.sameerasw.island.sdk.IslandSchema
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import okhttp3.HttpUrl

class MainActivity : ComponentActivity() {
    companion object {
        var pendingLink: Uri? = null
    }

    private val connection by lazy { Connection(this) }
    private var granted by mutableStateOf(false)
    private var language by mutableStateOf(AppLanguage.SYSTEM)

    override fun attachBaseContext(newBase: Context) {
        val saved = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) AppLanguage.read(newBase) else AppLanguage.SYSTEM
        super.attachBaseContext(newBase.localized(saved))
    }

    override fun onResume() {
        super.onResume()
        granted = HostGrantStore(this).isAuthorized(IslandSchema.DEFAULT_HOST_PACKAGE)
        language = AppLanguage.read(this)
        pendingLink?.let {
            pendingLink = null
            openSession(it)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        language = AppLanguage.read(this)
        enableEdgeToEdge(SystemBarStyle.dark(0), SystemBarStyle.dark(0))
        if (!BuildConfig.DEBUG) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Orange, onPrimary = Color.Black)) {
                Surface(Modifier.fillMaxSize(), color = Color(0xFF111214), contentColor = Color.White) {
                    Column(Modifier.safeDrawingPadding().imePadding().verticalScroll(rememberScrollState())
                        .padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Image(painterResource(R.drawable.cube), null, Modifier.size(36.dp))
                            Column {
                                Text(stringResource(R.string.app_name), fontSize = 23.sp, fontWeight = FontWeight.SemiBold)
                                Text(stringResource(if (granted) R.string.essentials_authorized else R.string.essentials_unauthorized),
                                    color = if (granted) Green else Muted, fontSize = 14.sp)
                            }
                        }
                        LanguageSelector(language) { picked ->
                            if (picked != language) {
                                language = picked
                                AppLanguage.apply(this@MainActivity, picked)
                                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) recreate()
                            }
                        }
                        Setup()
                    }
                }
            }
        }
    }

    @Composable
    private fun LanguageSelector(selected: AppLanguage, onSelect: (AppLanguage) -> Unit) {
        val options = listOf(
            AppLanguage.ENGLISH to R.string.language_english,
            AppLanguage.SPANISH to R.string.language_spanish,
            AppLanguage.SYSTEM to R.string.language_system,
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.language_label), color = Muted, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                options.forEachIndexed { index, (option, labelRes) ->
                    SegmentedButton(
                        selected = selected == option,
                        onClick = { onSelect(option) },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(labelRes), fontSize = 14.sp, maxLines = 1)
                    }
                }
            }
        }
    }

    @Composable
    private fun Setup() {
        val scope = rememberCoroutineScope()
        var url by remember { mutableStateOf("") }
        var secret by remember { mutableStateOf("") }
        var saved by remember { mutableStateOf(connection.configured) }
        var routes by remember { mutableStateOf<HubRoutes?>(null) }
        var editTailscale by remember { mutableStateOf(false) }
        var editRelay by remember { mutableStateOf(false) }
        var client by remember { mutableStateOf<Hub?>(null) }
        var board by remember { mutableStateOf(Board()) }
        var problem by remember { mutableStateOf<String?>(null) }
        var checking by remember { mutableStateOf(false) }
        var revision by remember { mutableIntStateOf(0) }
        var privateMode by remember { mutableStateOf(connection.privateMode) }
        var focus by remember { mutableStateOf(connection.focus) }
        var quietUntil by remember { mutableLongStateOf(connection.quietUntil) }
        var notifications by remember { mutableStateOf(connection.notifications) }
        DisposableEffect(Unit) {
            val changes = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
                focus = connection.focus
                privateMode = connection.privateMode
                quietUntil = connection.quietUntil
                notifications = connection.notifications
            }
            connection.preferences.registerOnSharedPreferenceChangeListener(changes)
            onDispose {
                connection.preferences.unregisterOnSharedPreferenceChangeListener(changes)
                client?.close()
            }
        }
        LaunchedEffect(saved, revision) {
            if (!saved) return@LaunchedEffect
            val configured = try {
                routes ?: withContext(Dispatchers.IO) { requireNotNull(connection.read()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = e.explanation(this@MainActivity)
                return@LaunchedEffect
            }
            routes = configured
            try {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    connection.networks(configured).collectLatest { online ->
                        client?.close()
                        client = null
                        if (!online) {
                            problem = getString(R.string.hub_offline)
                            return@collectLatest
                        }
                        checking = true
                        var active: Hub? = null
                        try {
                            active = configured.select()
                            board = active.board(null, refreshQuestions = true)
                            client = active
                            problem = null
                        } catch (e: CancellationException) {
                            active?.close()
                            throw e
                        } catch (e: Exception) {
                            active?.close()
                            problem = e.explanation(this@MainActivity)
                        } finally {
                            checking = false
                        }
                    }
                }
            } finally {
                client?.close()
                client = null
            }
        }
        if (!saved) {
            val base = remember(url) { runCatching { hubAddress(url) }.getOrNull() }
            val localHttp = base?.isHttps == false
            Text(stringResource(R.string.connect_hub_hint), color = Muted)
            OutlinedTextField(url, { url = it; problem = null }, Modifier.fillMaxWidth(), enabled = !checking,
                label = { Text(stringResource(R.string.hub_address)) },
                placeholder = { Text(stringResource(R.string.hub_example)) },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            if (localHttp) Text(stringResource(R.string.http_warning), color = Orange, fontSize = 14.sp)
            OutlinedTextField(secret, { secret = it }, Modifier.fillMaxWidth(), enabled = !checking,
                label = { Text(stringResource(R.string.password_or_token)) }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            Button({
                checking = true
                problem = null
                scope.launch {
                    try {
                        if (base == null) {
                            problem = getString(R.string.invalid_hub_address)
                            return@launch
                        }
                        val hub = if (secret.trim().startsWith("oc_client_")) Hub(base, secret.trim())
                            else Hub(base, "").login(secret)
                        try {
                            hub.status()
                        } catch (_: Incomplete) {
                            // Authentication succeeded; the hub is still loading its machines.
                        }
                        val discoveredRelay = hub.relayCandidate()
                        val serverId = discoveredRelay?.serverId ?: Hub.serverId(hub.url)
                        val configured = HubRoutes(hub, serverId = serverId, relay = discoveredRelay)
                        withContext(Dispatchers.IO) { connection.save(configured, replaceHub = true) }
                        routes = configured
                        saved = true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        problem = e.explanation(this@MainActivity)
                    } finally {
                        secret = ""
                        checking = false
                    }
                }
            }, Modifier.fillMaxWidth().heightIn(min = 50.dp), enabled = !checking && secret.isNotBlank() && url.isNotBlank()) {
                Text(stringResource(when {
                    checking -> R.string.verifying
                    localHttp -> R.string.connect_http
                    else -> R.string.connect
                }))
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text((client?.url ?: routes?.primary?.url)?.takeUnless { privateMode }
                    ?.let { if (it.isHttps) it.host else it.toString() } ?: stringResource(R.string.hub_fallback),
                    Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                TextButton(onClick = {
                    client?.close()
                    connection.clear()
                    routes = null
                    client = null
                    board = Board()
                    problem = null
                    saved = false
                }, enabled = !checking) { Text(stringResource(R.string.disconnect), color = Red) }
            }
        }
        if (!saved) problem?.let { Text(it, color = Red) }
        if (saved) {
            ToggleRow(
                title = stringResource(R.string.private_mode),
                subtitle = stringResource(R.string.private_hint),
                checked = privateMode,
                onToggle = { connection.privateMode = it },
            )
            val quietMinutes = quietMinutesLeft(quietUntil)
            ToggleRow(
                title = if (quietMinutes > 0) stringResource(R.string.quiet_active, quietMinutes)
                    else stringResource(R.string.quiet_title),
                subtitle = stringResource(R.string.quiet_hint),
                checked = quietMinutes > 0,
                onToggle = { connection.toggleQuiet() },
            )
            Text(stringResource(R.string.notifications_section), color = Muted, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            ToggleRow(
                title = stringResource(R.string.notify_results_title),
                subtitle = stringResource(R.string.notify_results_hint),
                checked = notifications.results,
                onToggle = { connection.notifyResults = it },
            )
            ToggleRow(
                title = stringResource(R.string.notify_errors_title),
                subtitle = stringResource(R.string.notify_errors_hint),
                checked = notifications.errors,
                onToggle = { connection.notifyErrors = it },
            )
            ToggleRow(
                title = stringResource(R.string.notify_warnings_title),
                subtitle = stringResource(R.string.notify_warnings_hint),
                checked = notifications.warnings,
                onToggle = { connection.notifyWarnings = it },
            )
            ToggleRow(
                title = stringResource(R.string.notify_news_title),
                subtitle = stringResource(R.string.notify_news_hint),
                checked = notifications.news,
                onToggle = { connection.notifyNews = it },
            )
            val configured = routes
            if (configured != null && !privateMode) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { editTailscale = true }, modifier = Modifier.weight(1f)) {
                        Text(stringResource(if (configured.tailscale == null) R.string.add_tailscale else R.string.edit_tailscale))
                    }
                    OutlinedButton(onClick = { editRelay = true }, modifier = Modifier.weight(1f)) {
                        Text(stringResource(if (configured.relay == null) R.string.add_relay else R.string.edit_relay))
                    }
                }
                if (editTailscale) TailscaleDialog(configured, client, { editTailscale = false }) {
                    editTailscale = false
                    routes = it
                    client?.close()
                    client = null
                    revision++
                }
                if (editRelay) RelayDialog(configured, client, { editRelay = false }) {
                    editRelay = false
                    routes = it
                    client?.close()
                    client = null
                    revision++
                }
            }
            if (!granted) Text(stringResource(R.string.essentials_enable_hint), color = Muted)
            OutlinedButton(onClick = {
                val island = Intent(Intent.ACTION_VIEW, Uri.parse("essentials://open/island")).setPackage(IslandSchema.DEFAULT_HOST_PACKAGE)
                val launch = island.takeIf { it.resolveActivity(packageManager) != null }
                    ?: packageManager.getLaunchIntentForPackage(IslandSchema.DEFAULT_HOST_PACKAGE)
                if (launch != null) startActivity(launch) else problem = getString(R.string.install_essentials_first)
            }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(R.string.open_essentials)) }
            Text(when {
                problem != null -> stringResource(R.string.hub_status)
                client == null -> stringResource(R.string.connecting)
                client?.isRelayed == true && !privateMode -> stringResource(R.string.connected_relay)
                configured?.hasRemoteRoute == true && !privateMode -> stringResource(
                    if (client?.url == configured.tailscale) R.string.connected_tailscale else R.string.connected_lan)
                else -> stringResource(R.string.connected)
            }, color = Muted, fontSize = 14.sp)
            Surface(shape = RoundedCornerShape(30.dp), color = Color.Black) {
                val visible = if (client != null) board.focused(focus) else Board(problem = problem ?: stringResource(R.string.connecting))
                IslandPanel(
                    board = visible,
                    onRefresh = { revision++ },
                    onOpen = { openSession(it) },
                    hub = client,
                    live = false,
                    privateMode = privateMode,
                    focus = focus,
                    onFocus = { connection.focus = it },
                    quietUntil = quietUntil,
                    onToggleQuiet = { connection.toggleQuiet() },
                    onQueue = { session, start, text ->
                        try {
                            val current = requireNotNull(client)
                            current.queue(session, start, text) { client === current && !privateMode && hasWindowFocus() }
                        } finally {
                            revision++
                        }
                    },
                    onStop = { session, start ->
                        try {
                            val current = requireNotNull(client)
                            current.interrupt(session, start) { client === current && !privateMode && hasWindowFocus() }
                        } finally {
                            revision++
                        }
                    },
                ) { session, ask, value ->
                    try {
                        val current = requireNotNull(client)
                        current.reply(session, ask, value) { client === current && !privateMode && hasWindowFocus() }
                    } finally {
                        revision++
                    }
                }
            }
        } else Demo()
    }

    @Composable
    private fun ToggleRow(title: String, subtitle: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onToggle),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold)
                Text(subtitle, color = Muted, fontSize = 14.sp)
            }
            Switch(checked, onCheckedChange = null)
        }
    }

    @Composable
    private fun TailscaleDialog(routes: HubRoutes, current: Hub?, dismiss: () -> Unit, saved: (HubRoutes) -> Unit) {
        val scope = rememberCoroutineScope()
        var candidate by remember { mutableStateOf<HttpUrl?>(null) }
        var input by remember { mutableStateOf(routes.tailscale?.toString()) }
        var error by remember { mutableIntStateOf(0) }
        var saving by remember { mutableStateOf(false) }
        LaunchedEffect(current) {
            if (input == null) candidate = current?.tailscaleCandidate()
        }
        val address = input ?: candidate?.toString().orEmpty()
        val url = remember(address) { runCatching { tailscaleAddress(address, routes.primary.url) }.getOrNull() }
        val remove = address.isBlank() && routes.tailscale != null
        AlertDialog(
            onDismissRequest = { if (!saving) dismiss() },
            title = { Text(stringResource(R.string.edit_tailscale)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.tailscale_hint))
                    OutlinedTextField(address, { input = it; error = 0 }, Modifier.fillMaxWidth(),
                        enabled = !saving, singleLine = true, isError = error != 0,
                        label = { Text(stringResource(R.string.tailscale_address)) },
                        placeholder = { Text(stringResource(R.string.tailscale_example)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                    if (error != 0) Text(stringResource(error), color = Red)
                    if (url?.isHttps == false) Text(stringResource(R.string.http_warning), color = Orange, fontSize = 14.sp)
                    if (routes.tailscale != null) Text(stringResource(R.string.remove_tailscale_hint), color = Muted)
                }
            },
            confirmButton = {
                TextButton(enabled = !saving && (remove || address.isNotBlank()), onClick = {
                    saving = true
                    scope.launch {
                        try {
                            val next = when {
                                remove -> HubRoutes(routes.primary, null, routes.relay?.serverId, routes.relay)
                                url == null -> { error = R.string.invalid_tailscale; return@launch }
                                else -> {
                                    val id = routes.serverId ?: Hub.serverId(routes.primary.url)
                                    if (id == null) { error = R.string.lan_required; return@launch }
                                    if (url != candidate && Hub.serverId(url) != id) {
                                        error = R.string.wrong_hub
                                        return@launch
                                    }
                                    HubRoutes(routes.primary, url, id, routes.relay)
                                }
                            }
                            withContext(Dispatchers.IO) { connection.save(next) }
                            saved(next)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            error = R.string.tailscale_save_error
                        } finally {
                            saving = false
                        }
                    }
                }) {
                    Text(stringResource(when {
                        saving -> R.string.verifying
                        remove -> R.string.remove_tailscale
                        url?.isHttps == false -> R.string.save_http
                        else -> R.string.save
                    }))
                }
            },
            dismissButton = {
                TextButton(enabled = !saving, onClick = dismiss) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    @Composable
    private fun RelayDialog(routes: HubRoutes, current: Hub?, dismiss: () -> Unit, saved: (HubRoutes) -> Unit) {
        val scope = rememberCoroutineScope()
        var saving by remember { mutableStateOf(false) }
        var error by remember { mutableIntStateOf(0) }
        val activeRelay = routes.relay
        AlertDialog(
            onDismissRequest = { if (!saving) dismiss() },
            title = { Text(stringResource(R.string.relay_dialog_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.relay_hint))
                    if (activeRelay != null) {
                        val host = remember(activeRelay.relayUrl) {
                            runCatching { relayHttpUrl(activeRelay.relayUrl).host }.getOrDefault(activeRelay.relayUrl)
                        }
                        Text(stringResource(R.string.relay_active_status, host), color = Green, fontSize = 14.sp)
                    }
                    if (error != 0) Text(stringResource(error), color = Red)
                }
            },
            confirmButton = {
                TextButton(enabled = !saving, onClick = {
                    saving = true
                    error = 0
                    scope.launch {
                        try {
                            val candidate = (current ?: routes.primary).relayCandidate()
                            if (candidate == null) {
                                error = R.string.relay_unavailable
                                return@launch
                            }
                            val next = HubRoutes(routes.primary, routes.tailscale, routes.serverId ?: candidate.serverId, candidate)
                            withContext(Dispatchers.IO) { connection.save(next) }
                            saved(next)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            error = R.string.relay_save_error
                        } finally {
                            saving = false
                        }
                    }
                }) {
                    Text(stringResource(if (saving) R.string.verifying else R.string.relay_discover))
                }
            },
            dismissButton = {
                Row {
                    if (activeRelay != null) {
                        TextButton(enabled = !saving, onClick = {
                            saving = true
                            scope.launch {
                                try {
                                    val next = HubRoutes(routes.primary, routes.tailscale,
                                        routes.serverId.takeIf { routes.tailscale != null }, null)
                                    withContext(Dispatchers.IO) { connection.save(next) }
                                    saved(next)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    error = R.string.relay_save_error
                                } finally {
                                    saving = false
                                }
                            }
                        }) { Text(stringResource(R.string.relay_remove), color = Red) }
                    }
                    TextButton(enabled = !saving, onClick = dismiss) { Text(stringResource(R.string.cancel)) }
                }
            },
        )
    }
}

@Composable
private fun Demo() {
    var index by remember { mutableIntStateOf(0) }
    val mac = Session("demo", stringResource(R.string.demo_session_island), "/workspace/mobile", "workstation")
    val pc = Session("test", stringResource(R.string.demo_session_login), "/nodes/aabbccddeeff/web", "build-pc")
    val lead = Session("lead", stringResource(R.string.demo_lead), "/openchamber", "workstation", isLead = true)
    val child = mac.copy(id = "agent", title = stringResource(R.string.demo_agent), parent = mac.id)
    val sessions = listOf(mac, pc)
    val start = remember { System.currentTimeMillis() - 83_000 }
    val demoWorkflow = WorkflowRun(
        id = "wf_demo",
        name = stringResource(R.string.demo_workflow_name),
        parentSessionId = mac.id,
        directory = mac.directory,
        machine = mac.machine,
        state = WorkflowState.RUNNING,
        phases = listOf(
            stringResource(R.string.demo_phase_find),
            stringResource(R.string.demo_phase_audit),
            stringResource(R.string.demo_phase_summarize),
        ),
        currentPhase = stringResource(R.string.demo_phase_audit),
        agentsTotal = 4,
        agentsDone = 2,
    )
    val demo = when (index) {
        0 -> Board(sessions, listOf(Ask(mac.id, "a", "permission", "swift test",
            listOf(Choice(stringResource(R.string.reject_action), "reject"),
                Choice(stringResource(R.string.allow_once_action), "once")))))
        1, 4 -> {
            val field = Question("env", stringResource(R.string.demo_environment),
                listOf(Choice(stringResource(R.string.demo_choice_local), "local", stringResource(R.string.demo_local)),
                    Choice(stringResource(R.string.demo_choice_staging), "staging", stringResource(R.string.demo_staging))),
                custom = true)
            val fields = if (index == 1) listOf(field) else listOf(
                field.copy(type = "multiselect", required = true),
                Question("runs", stringResource(R.string.demo_runs), type = "integer", custom = true,
                    required = true, minimum = 1.toBigDecimal(), maximum = 5.toBigDecimal()))
            Board(sessions, listOf(Ask(pc.id, "b", "form", field.title, fields = fields)))
        }
        2 -> Board(
            sessions = sessions + child,
            turns = mapOf(mac.id to Turn(start), child.id to Turn(start + 5_000), pc.id to Turn(start - 300_000, retrying = true)),
            warnings = mapOf(pc.id to Warning.LOOPING),
            loopDetails = mapOf(pc.id to LoopDetail("swift test", 3)),
            machines = mapOf("aabbccddeeff" to MachineStatus("aabbccddeeff", "build-pc", MachineReach.ONLINE, MachineSlots(4, 2))),
            workflows = listOf(demoWorkflow),
        )
        3 -> Board(sessions, result = ResultNotice(mac.id, stringResource(R.string.demo_result), false, "result"))
        else -> Board(listOf(lead), result = ResultNotice(lead.id, stringResource(R.string.demo_lead_update), false, "lead_msg"))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.demo_preview_offline), Modifier.weight(1f), color = Muted, fontSize = 14.sp)
        TextButton(onClick = { index = (index + 1) % 6 }) { Text(stringResource(R.string.next_question)) }
    }
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(32.dp)).background(Color.Black).padding(top = 14.dp)) {
        key(index) {
            var pin by remember { mutableStateOf<Session?>(null) }
            var focus by remember { mutableStateOf<Focus?>(null) }
            var showRecap by remember { mutableStateOf(index == 2) }
            val done = Completion("done", stringResource(R.string.demo_done), "succeeded", start)
            val agent = Completion("checked", stringResource(R.string.demo_agent_done), "succeeded", start + 20_000, mac.directory)
            val demoRecent = listOf(
                Finished(lead, ResultNotice(lead.id, stringResource(R.string.demo_lead_update), false, "demo_recent")),
            )
            IslandPanel(demo.copy(pinned = pin, recent = if (index == 2) demoRecent else emptyList(),
                models = mapOf(mac.id to SessionModel("openai", "GPT-6.3", 128_000))).focused(focus),
                demoAgents = listOf(ListedSession(agent.id, agent.title, mac.id, mac.directory, agent)),
                focus = focus, onFocus = { focus = it }, onPrompt = { _, _ -> }, onQueue = { _, _, _ -> },
                brief = index == 2, onPin = { pin = it }, onDismissRecap = { showRecap = false },
                recap = if (showRecap) Recap(listOf(done), emptySet()) else null,
                onRefresh = { index = 0 }, onOpen = { index = if (it.lastPathSegment == mac.id) 0 else 1 },
                onStop = { _, _ -> }, demoChanges = listOf(FileChange("IslandPanel.kt", 18, 5))) { _, _, _ -> }
        }
    }
}

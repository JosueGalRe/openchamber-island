package io.github.josuegalre.island

import android.os.Bundle
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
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

    override fun onResume() {
        super.onResume()
        granted = HostGrantStore(this).isAuthorized(IslandSchema.DEFAULT_HOST_PACKAGE)
        pendingLink?.let {
            pendingLink = null
            openSession(it)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
                                Text("OpenChamber Island", fontSize = 23.sp, fontWeight = FontWeight.SemiBold)
                                Text(if (granted) "Autorizado en Essentials" else "Sin autorizar en Essentials",
                                    color = if (granted) Green else Muted, fontSize = 14.sp)
                            }
                        }
                        Setup()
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
        var client by remember { mutableStateOf<Hub?>(null) }
        var board by remember { mutableStateOf(Board()) }
        var problem by remember { mutableStateOf<String?>(null) }
        var checking by remember { mutableStateOf(false) }
        var revision by remember { mutableIntStateOf(0) }
        var privateMode by remember { mutableStateOf(connection.privateMode) }
        var focus by remember { mutableStateOf(connection.focus) }
        DisposableEffect(Unit) {
            val changes = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
                focus = connection.focus
                privateMode = connection.privateMode
            }
            connection.preferences.registerOnSharedPreferenceChangeListener(changes)
            onDispose { connection.preferences.unregisterOnSharedPreferenceChangeListener(changes) }
        }
        LaunchedEffect(saved, revision) {
            if (!saved) return@LaunchedEffect
            val configured = try {
                routes ?: withContext(Dispatchers.IO) { requireNotNull(connection.read()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = e.explanation()
                return@LaunchedEffect
            }
            routes = configured
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                connection.networks(configured).collectLatest { online ->
                    client = null
                    if (!online) {
                        problem = getString(R.string.hub_offline)
                        return@collectLatest
                    }
                    checking = true
                    try {
                        val hub = configured.select()
                        board = hub.board(null, refreshQuestions = true)
                        client = hub
                        problem = null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        problem = e.explanation()
                    } finally {
                        checking = false
                    }
                }
            }
        }
        if (!saved) {
            val base = remember(url) { runCatching { hubAddress(url) }.getOrNull() }
            val localHttp = base?.isHttps == false
            Text("Conectá tu hub para ver las sesiones de todas sus máquinas.", color = Muted)
            OutlinedTextField(url, { url = it; problem = null }, Modifier.fillMaxWidth(), enabled = !checking,
                label = { Text(stringResource(R.string.hub_address)) },
                placeholder = { Text(stringResource(R.string.hub_example)) },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            if (localHttp) Text(stringResource(R.string.http_warning), color = Orange, fontSize = 14.sp)
            OutlinedTextField(secret, { secret = it }, Modifier.fillMaxWidth(), enabled = !checking,
                label = { Text("Contraseña o client token") }, singleLine = true,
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
                        val configured = HubRoutes(hub)
                        withContext(Dispatchers.IO) { connection.save(configured, replaceHub = true) }
                        routes = configured
                        saved = true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        problem = e.explanation()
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
                    ?.let { if (it.isHttps) it.host else it.toString() } ?: "Hub",
                    Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                TextButton(onClick = {
                    connection.clear()
                    routes = null
                    client = null
                    board = Board()
                    problem = null
                    saved = false
                }, enabled = !checking) { Text("Desconectar", color = Red) }
            }
        }
        if (!saved) problem?.let { Text(it, color = Red) }
        if (saved) {
            Row(Modifier.toggleable(privateMode, role = Role.Switch) { connection.privateMode = it },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.private_mode), fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.private_hint), color = Muted, fontSize = 14.sp)
                }
                Switch(privateMode, onCheckedChange = null)
            }
            val configured = routes
            if (configured != null && !privateMode) {
                OutlinedButton(onClick = { editTailscale = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(if (configured.tailscale == null) R.string.add_tailscale else R.string.edit_tailscale))
                }
                if (editTailscale) TailscaleDialog(configured, client, { editTailscale = false }) {
                    editTailscale = false
                    routes = it
                    client = null
                    revision++
                }
            }
            if (!granted) Text("En Essentials, activá OpenChamber Island en Island → Island apps.", color = Muted)
            OutlinedButton(onClick = {
                val island = Intent(Intent.ACTION_VIEW, Uri.parse("essentials://open/island")).setPackage(IslandSchema.DEFAULT_HOST_PACKAGE)
                val launch = island.takeIf { it.resolveActivity(packageManager) != null }
                    ?: packageManager.getLaunchIntentForPackage(IslandSchema.DEFAULT_HOST_PACKAGE)
                if (launch != null) startActivity(launch) else problem = "Instalá Essentials primero."
            }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Abrir Essentials") }
            Text(when {
                problem != null -> "Estado del hub"
                client == null -> stringResource(R.string.connecting)
                configured?.tailscale != null && !privateMode -> stringResource(
                    if (client?.url == configured.tailscale) R.string.connected_tailscale else R.string.connected_lan)
                else -> stringResource(R.string.connected)
            }, color = Muted, fontSize = 14.sp)
            Surface(shape = RoundedCornerShape(30.dp), color = Color.Black) {
                val visible = if (client != null) board.focused(focus) else Board(problem = problem ?: stringResource(R.string.connecting))
                IslandPanel(visible, onRefresh = { revision++ }, onOpen = { openSession(it) },
                    hub = client, live = false, privateMode = privateMode, focus = focus, onFocus = { connection.focus = it },
                    onStop = { session, start ->
                        try {
                            val current = requireNotNull(client)
                            current.interrupt(session, start) { client === current && !privateMode && hasWindowFocus() }
                        } finally {
                            revision++
                        }
                    }) { session, ask, value ->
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
                                remove -> HubRoutes(routes.primary)
                                url == null -> { error = R.string.invalid_tailscale; return@launch }
                                else -> {
                                    val id = routes.serverId ?: Hub.serverId(routes.primary.url)
                                    if (id == null) { error = R.string.lan_required; return@launch }
                                    if (url != candidate && Hub.serverId(url) != id) {
                                        error = R.string.wrong_hub
                                        return@launch
                                    }
                                    HubRoutes(routes.primary, url, id)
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
}

@Composable
private fun Demo() {
    var index by remember { mutableIntStateOf(0) }
    val mac = Session("demo", "Ajustar la isla compacta", "/openchamber-droplet", "aurora")
    val pc = Session("test", "Validar el login", "/web", "SV5")
    val child = mac.copy(id = "agent", title = stringResource(R.string.demo_agent), parent = mac.id)
    val sessions = listOf(mac, pc)
    val start = remember { System.currentTimeMillis() - 83_000 }
    val demo = when (index) {
        0 -> Board(sessions, listOf(Ask(mac.id, "a", "permission", "swift test",
            listOf(Choice("Rechazar", "reject"), Choice("Permitir una vez", "once")))))
        1, 4 -> {
            val field = Question("env", stringResource(R.string.demo_environment),
                listOf(Choice("Local", "local", stringResource(R.string.demo_local)),
                    Choice("Staging", "staging", stringResource(R.string.demo_staging))), custom = true)
            val fields = if (index == 1) listOf(field) else listOf(
                field.copy(type = "multiselect", required = true),
                Question("runs", stringResource(R.string.demo_runs), type = "integer", custom = true,
                    required = true, minimum = 1.toBigDecimal(), maximum = 5.toBigDecimal()))
            Board(sessions, listOf(Ask(pc.id, "b", "form", field.title, fields = fields)))
        }
        2 -> Board(sessions + child, turns = mapOf(mac.id to Turn(start), child.id to Turn(start + 5_000),
            pc.id to Turn(start - 300_000, retrying = true)),
            warnings = mapOf(pc.id to Warning.QUIET))
        else -> Board(sessions, result = ResultNotice(mac.id, stringResource(R.string.demo_result), false, "result"))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Vista previa · Sin conexión", Modifier.weight(1f), color = Muted, fontSize = 14.sp)
        TextButton(onClick = { index = (index + 1) % 5 }) { Text(stringResource(R.string.next_question)) }
    }
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(32.dp)).background(Color.Black).padding(top = 14.dp)) {
        key(index) {
            var pin by remember { mutableStateOf<Session?>(null) }
            var focus by remember { mutableStateOf<Focus?>(null) }
            var showRecap by remember { mutableStateOf(index == 2) }
            val done = Completion("done", stringResource(R.string.demo_done), "succeeded", start)
            val agent = Completion("checked", stringResource(R.string.demo_agent_done), "succeeded", start + 20_000, mac.directory)
            IslandPanel(demo.copy(pinned = pin, models = mapOf(mac.id to SessionModel("openai", "GPT-6.3", 128_000))).focused(focus),
                demoAgents = listOf(ListedSession(agent.id, agent.title, mac.id, mac.directory, agent)),
                focus = focus, onFocus = { focus = it }, onPrompt = { _, _ -> },
                brief = index == 2, onPin = { pin = it }, onDismissRecap = { showRecap = false },
                recap = if (showRecap) Recap(listOf(done), emptySet()) else null,
                onRefresh = { index = 0 }, onOpen = { index = if (it.lastPathSegment == mac.id) 0 else 1 },
                onStop = { _, _ -> }, demoChanges = listOf(FileChange("IslandPanel.kt", 18, 5))) { _, _, _ -> }
        }
    }
}

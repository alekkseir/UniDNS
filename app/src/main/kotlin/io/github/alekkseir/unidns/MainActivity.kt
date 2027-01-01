package io.github.alekkseir.unidns

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.scale
import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.core.content.edit
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.LocalActivityResultRegistryOwner
import kotlinx.coroutines.launch
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

// Dialog windows can install their own device-locale context. Carry the
// in-app language across those windows independently of LocalContext.
private val LocalStrings = staticCompositionLocalOf<android.content.res.Resources> {
    error("Missing localized resources")
}

@Composable
private fun tr(id: Int, vararg args: Any): String {
    val strings = LocalStrings.current
    return if (args.isEmpty()) strings.getString(id) else strings.getString(id, *args)
}

private val Dark = darkColorScheme(
    primary = Color(0xFF63E7C3), onPrimary = Color(0xFF08111F), secondary = Color(0xFFB9ADFF),
    background = Color(0xFF08111F), surface = Color(0xFF141F31), onSurface = Color.White,
    onSurfaceVariant = Color(0xFFA8B5C9), error = Color(0xFFFFCA70), surfaceContainerHigh = Color(0xFF141F31)
)
private val Light = lightColorScheme(
    primary = Color(0xFF006B59), onPrimary = Color.White, secondary = Color(0xFF5944AE),
    background = Color(0xFFF0F4FA), surface = Color.White, onSurface = Color(0xFF142238),
    onSurfaceVariant = Color(0xFF475972), error = Color(0xFFA33B0C), surfaceContainerHigh = Color.White
)
private val Night @Composable get() = MaterialTheme.colorScheme.background
private val Panel @Composable get() = MaterialTheme.colorScheme.surface
private val Mint @Composable get() = MaterialTheme.colorScheme.primary
private val Muted @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
private val Violet @Composable get() = MaterialTheme.colorScheme.secondary
private val Peach @Composable get() = MaterialTheme.colorScheme.error

fun Phase.title() = when (this) {
    Phase.OFF -> R.string.off
    Phase.WAITING -> R.string.waiting
    Phase.ACTIVE -> R.string.active
    Phase.FALLBACK -> R.string.fallback
    Phase.PRIVATE -> R.string.private_dns
    Phase.CHECKING -> R.string.checking
    Phase.ERROR -> R.string.error
}

class MainActivity : ComponentActivity() {
    private var denied by mutableStateOf(false)
    private val vpn = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == Activity.RESULT_OK) startDns() else {
            Diagnostics.event("VPN consent_denied")
            denied = true
        }
    }
    private val notify = registerForActivityResult(ActivityResultContracts.RequestPermission()) { prepareDns() }
    private fun service(action: String? = null) = Intent(this, DnsService::class.java).setAction(action)
    private fun startDns() { startForegroundService(service()) }
    private fun prepareDns() {
        val intent = VpnService.prepare(this)
        if (intent != null) vpn.launch(intent) else startDns()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            var lang by remember { mutableStateOf(prefs.getString("lang", "en")!!) }
            var light by remember { mutableStateOf(prefs.getBoolean("light", false)) }
            var speed by remember { mutableIntStateOf(prefs.getInt("reviewSpeed", 1)) }
            var automatic by remember { mutableStateOf(prefs.getBoolean("autoQuality", true)) }
            LaunchedEffect(light) {
                androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = light
                    isAppearanceLightNavigationBars = light
                }
            }
            val ctx = remember(lang, LocalConfiguration.current) { localized(lang) }
            val state by DnsService.status.collectAsStateWithLifecycle()
            var consent by rememberSaveable { mutableStateOf(false) }
            var editor by rememberSaveable { mutableStateOf(false) }
            var primary by remember { mutableStateOf(Provider.valueOf(prefs.getString("provider", Provider.CLOUDFLARE.name)!!)) }
            var cellular by remember { mutableStateOf(Provider.valueOf(prefs.getString("cellProvider", primary.name)!!)) }
            var mobile by remember { mutableStateOf(prefs.getBoolean("mobile", false)) }
            var hosts by remember { mutableStateOf(prefs.getString("hosts", "")!!) }
            var gemini by remember { mutableStateOf(geminiPolicy().validated(parseHosts(hosts), mobile)) }
            var all by remember { mutableStateOf(allDomains()) }
            var routing by rememberSaveable { mutableStateOf(false) }
            fun persistPolicy(next: GeminiPolicy) {
                gemini = next
                if (next.extended) {
                    all = false
                    prefs.edit { remove("allHosts") }
                }
                prefs.edit {
                    putString("geminiHost", next.host)
                    putBoolean("geminiExtended", next.extended)
                }
                if (state.running) startService(service(DnsService.RELOAD))
            }
            CompositionLocalProvider(
                LocalActivityResultRegistryOwner provides this@MainActivity,
                LocalStrings provides ctx.resources,
                LocalContext provides ctx,
                LocalConfiguration provides ctx.resources.configuration
            ) {
                MaterialTheme(colorScheme = if (light) Light else Dark) {
                    Surface(Modifier.fillMaxSize(), color = Night) {
                        Dashboard(state, lang, primary, cellular, hosts, mobile, denied, gemini, { routing = true }, change = {
                            lang = it
                            prefs.edit { putString("lang", it) }
                            if (state.running) startService(service(DnsService.LANGUAGE))
                        }, toggle = {
                            denied = false
                            if (state.running) startService(service(DnsService.STOP)) else consent = true
                        }, edit = { editor = true },
                            all = all, setAll = {
                                all = it
                                prefs.edit { putString("allHosts", if (it) hosts else "") }
                            },
                            light = light, theme = {
                                light = !light
                                prefs.edit { putBoolean("light", light) }
                            }, speed = speed, setSpeed = {
                                speed = it
                                prefs.edit { putInt("reviewSpeed", it) }
                            }, automatic = automatic, setAuto = {
                                automatic = it
                                prefs.edit { putBoolean("autoQuality", it) }
                                if (state.running) startService(service(DnsService.AUTO))
                            }, choose = { startService(service(DnsService.CHOOSE).putExtra("server", it)) },
                            preview = {
                                val cm = getSystemService(android.net.ConnectivityManager::class.java)
                                val n = checkNotNull(cm.activeNetwork)
                                val caps = checkNotNull(cm.getNetworkCapabilities(n))
                                check(caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
                                val cell = caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)
                                val u = Upstreams(n, if (cell) cellular else primary, parseHosts(hosts), mobile,
                                    gemini, NetworkProfile(cell))
                                try {
                                    compareSites(u.router.reviewHosts, u.router.policy.host, ReviewState(),
                                        true, android.os.SystemClock.elapsedRealtime(), u::measure)
                                } finally { withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) { u.close() } }
                            },
                            check = { startService(service(DnsService.CHECK)) },
                            test = { startService(service(DnsService.TEST)) })
                    }
                    if (consent) AlertDialog(
                        onDismissRequest = { consent = false },
                        title = { Text(tr(R.string.consent)) },
                        text = {
                            Text((if (all) tr(R.string.all_notice) else if (gemini.extended) tr(R.string.wide_notice, gemini.host) else tr(R.string.notice)) +
                                if (automatic) "\n\n" + tr(R.string.auto_detail, timing(speed).first, timing(speed).second) else "", Modifier.verticalScroll(rememberScrollState()))
                        },
                        dismissButton = { TextButton({ consent = false }) { Text(tr(R.string.cancel)) } },
                        confirmButton = { Button({
                            consent = false
                            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                                != PackageManager.PERMISSION_GRANTED) notify.launch(Manifest.permission.POST_NOTIFICATIONS)
                            else prepareDns()
                        }) { Text(tr(R.string.connect)) } }
                    )
                    if (routing) GeminiEditor(parseHosts(hosts), gemini, { routing = false }) {
                        persistPolicy(it)
                        routing = false
                    }
                    if (editor) Editor(primary, cellular, hosts, mobile, gemini.host, { editor = false }) { p, c, h, m ->
                        cellular = c
                        mobile = m
                        primary = p
                        if (hosts != h) {
                            all = false
                            prefs.edit { remove("allHosts") }
                        }
                        hosts = h
                        prefs.edit {
                            putString("provider", p.name)
                            putString("cellProvider", c.name)
                            putString("hosts", h)
                            putBoolean("mobile", m)
                        }
                        persistPolicy(gemini.validated(parseHosts(h), m))
                        editor = false
                    }
                }
            }
        }
    }
}

@Composable
private fun Dashboard(
    state: Status, lang: String, primary: Provider, cellular: Provider, hosts: String, mobile: Boolean, denied: Boolean,
    gemini: GeminiPolicy, chooseGemini: () -> Unit, light: Boolean, theme: () -> Unit,
    speed: Int, setSpeed: (Int) -> Unit, all: Boolean, setAll: (Boolean) -> Unit, automatic: Boolean, setAuto: (Boolean) -> Unit, choose: (String) -> Unit, preview: suspend () -> ReviewState,
    change: (String) -> Unit, toggle: () -> Unit, edit: () -> Unit, check: () -> Unit, test: () -> Unit
) {
    val live = state.phase == Phase.ACTIVE
    val accent by animateColorAsState(when (state.phase) {
        Phase.ACTIVE -> Mint
        Phase.ERROR, Phase.FALLBACK, Phase.PRIVATE -> Peach
        else -> Violet
    }, label = "connection")
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val titles = listOf(R.string.home_tab, R.string.servers_tab, R.string.logs_tab, R.string.settings_tab)
    val scope = rememberCoroutineScope()
    var sample by remember(state.running, hosts, primary, mobile, gemini) { mutableStateOf(ReviewState()) }
    var previewing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val review = if (state.running) state.review else sample
    val pending = state.checking || previewing
    val ready = !pending && !state.testing && (!state.running || live)
    val canChoose = live && ready
    val inspect: () -> Unit = {
        if (live) check() else if (ready) scope.launch {
            previewing = true
            failed = false
            try { sample = preview() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { failed = true; sample = ReviewState() }
            finally { previewing = false }
        }
    }
    val selected = review.selected.ifEmpty { state.smart.ifEmpty { parseHosts(hosts).firstOrNull() ?: state.dns.ifEmpty { primary.title } } }
    val activeRow = review.rows.find { it.server == selected }
    val pin = gemini.host
    var detail by remember(state.running, hosts, pin) { mutableStateOf<Pair<String,String>?>(null) }
    val history = state.performance.history
    var banner by remember { mutableStateOf<SwitchInfo?>(null) }
    LaunchedEffect(history.firstOrNull()) {
        banner = history.firstOrNull()?.takeIf { System.currentTimeMillis() - it.at in 0..8000L }
        if (banner != null) { kotlinx.coroutines.delay(7500); banner = null }
    }
    BackHandler(enabled = tab != 0 && detail == null) { tab = 0 }
    val scrolls = List(4) { rememberScrollState() }
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.ic_unidns), null, Modifier.size(34.dp))
            Text(if (tab == 0) "UniDNS" else tr(titles[tab]), Modifier.weight(1f).padding(start = 9.dp),
                fontSize = 21.sp, fontWeight = FontWeight.Bold)
            val language = tr(R.string.language)
            val nextLanguage = if (lang == "ru") "en" else "ru"
            TextButton({ change(nextLanguage) }, Modifier.semantics { contentDescription = language }) {
                Text(nextLanguage.uppercase(), fontWeight = FontWeight.Bold)
            }
            val themeName = tr(if (light) R.string.dark_theme else R.string.light_theme)
            IconButton(theme, Modifier.semantics { contentDescription = themeName }) {
                Text(if (light) "☾" else "☀", fontSize = 23.sp, color = Violet)
            }
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scrolls[tab]).padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (tab == 0) {
                val label = tr(if (state.running) R.string.stop else R.string.connect)
                val ink = Night
                Canvas(Modifier.size(118.dp).clip(CircleShape).clickable(role = Role.Button, onClick = toggle)
                    .semantics { contentDescription = label }) {
                    val r = size.width / 2
                    drawCircle(Brush.radialGradient(listOf(accent.copy(.25f), Color.Transparent)))
                    for (n in listOf(.79f, .98f)) drawCircle(accent.copy(.22f), r*n, style = Stroke(1.dp.toPx()))
                    drawCircle(accent, .60f*r)
                    drawArc(ink, -53f, 286f, false, Offset(.73f*r, .73f*r),
                        androidx.compose.ui.geometry.Size(.54f*r, .54f*r), style = Stroke(3.3.dp.toPx(), cap = StrokeCap.Round))
                    drawLine(ink, Offset(r,.66f*r), Offset(r, .98f*r), 3.3.dp.toPx(), StrokeCap.Round)
                }
                Text(tr(state.phase.title()), fontSize = 26.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                if (live) {
                    Text("$selected  ›", Modifier.clickable { tab = 1 }.padding(horizontal = 10.dp, vertical = 4.dp),
                        fontSize = 17.sp, color = Mint, textAlign = TextAlign.Center)
                    Note(tr(if (state.transport == "cellular") R.string.cellular else R.string.wifi) + "  ·  " +
                        tr(when { hosts.isBlank() -> R.string.public_mode; all || gemini.extended -> R.string.all_mode; else -> R.string.ai_mode }))
                } else Note(tr(when {
                    denied -> R.string.denied
                    state.phase == Phase.PRIVATE -> R.string.strict_help
                    state.phase == Phase.ERROR -> R.string.error_help
                    state.phase == Phase.FALLBACK -> R.string.fallback_help
                    else -> R.string.help
                }), true)
                if (state.phase == Phase.FALLBACK) RetryStatus(state.performance)
                Button(toggle, Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = RoundedCornerShape(15.dp),
                    border = if (live) BorderStroke(1.dp, Mint) else null,
                    colors = ButtonDefaults.buttonColors(containerColor = if (live) Mint.copy(.12f) else accent,
                        contentColor = if (live) MaterialTheme.colorScheme.onSurface else Night)) {
                    Text(label, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr(R.string.auto_short), Modifier.weight(1f, fill = false), fontSize = 14.sp)
                    Switch(checked = automatic && !review.manual, onCheckedChange = {
                        if (review.manual && automatic) check() else setAuto(it)
                    }, enabled = ready, modifier = Modifier.padding(start = 8.dp))
                    Spacer(Modifier.width(6.dp))
                    TextButton({ tab = 1 }, Modifier.weight(1.3f)) { Text(tr(R.string.switch_dns) + "  ›") }
                }
            }
            if (tab <= 1) {
                banner?.let { change ->
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Mint.copy(.10f))
                        .clickable { tab = 2 }.padding(12.dp)) {
                        Text(tr(if (change.reason == "manual") R.string.man_changed else R.string.auto_changed), color = Mint)
                        Note(change.from + "  →  " + change.to)
                    }
                }
                Block {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(tr(if (tab == 0) R.string.services else R.string.compare_dns), Modifier.weight(1f),
                            fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        TextButton(inspect, enabled = ready) {
                            Text(tr(if (pending) R.string.scanning else if (tab == 1) R.string.check_all else R.string.check))
                        }
                    }
                    if (tab == 0) {
                        activeRow?.let { row ->
                            Note(tr(R.string.checked_at, stamp(row.updated)) +
                                if (live) "" else "  ·  " + row.server)
                        }
                        if (pin.isNotBlank()) Note(tr(R.string.site_pin, pin))
                        services.keys.forEach { name ->
                            val row = if (name == "Gemini" && pin.isNotEmpty()) review.rows.find { it.server == pin } else activeRow
                            SiteLine(name, row?.replies?.get(name)) { if (row != null) detail = name to row.server }
                        }
                    } else {
                        if (pin.isNotBlank()) Note(tr(R.string.site_pin, pin))
                        val list = parseHosts(hosts).ifEmpty { Provider.entries.map { it.title } }
                        list.forEach { host ->
                            key(host) {
                                val row = review.rows.find { it.server == host }
                                val picked = live && host == selected
                                var expanded by rememberSaveable(picked) { mutableStateOf(picked) }
                                val total = row?.replies?.size ?: 0
                                val good = row?.replies?.values?.count { it.good } ?: 0
                                Column(Modifier.fillMaxWidth().animateContentSize().clip(RoundedCornerShape(14.dp))
                                    .background(if (picked) Mint.copy(.09f) else Night)) {
                                    Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text((if (picked) "● " else "") + host, fontWeight = FontWeight.SemiBold,
                                                color = if (picked) Mint else MaterialTheme.colorScheme.onSurface)
                                            if (row != null) Note(stamp(row.updated))
                                        }
                                        if (total > 0) Text("$good/$total", color = if (total == good) Mint else Peach)
                                        Text(if (expanded) "   −" else "   +", color = Violet)
                                    }
                                    if (expanded) Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                                        if (row == null) Note(tr(R.string.unchecked))
                                        row?.replies?.forEach { (name, site) ->
                                            SiteLine(name, site) { detail = name to host }
                                        }
                                        if (live && !picked && row?.replies?.values?.any { it.code > 0 } == true)
                                            OutlinedButton({ choose(host) }, Modifier.fillMaxWidth(), enabled = canChoose) { Text(tr(R.string.use_server)) }
                                    }
                                }
                            }
                        }
                        if (review.rows.isNotEmpty() && review.rows.none { row -> row.eligible(pin).any { it.good } })
                            Text(tr(R.string.no_pages), color = Peach)
                    }
                    HorizontalDivider(color = Muted.copy(.2f))
                    when {
                        failed && !state.running -> Text(tr(R.string.failed), color = Peach)
                        !state.running && sample.rows.isNotEmpty() -> Note(tr(R.string.preview_sites))
                        live && review.manual -> Note(tr(R.string.manual_sites, review.selected))
                        live && automatic && !pending -> ReviewCountdown(review.clock)
                    }
                    Note(tr(R.string.check_disclaimer))
                }
            }
            if (tab == 1) {
                OutlinedButton(edit, Modifier.fillMaxWidth()) { Text(tr(R.string.settings)) }
                if (hosts.isEmpty()) Note(tr(R.string.setup_hint))
                if (live && hosts.isNotEmpty()) Block {
                    Note(tr(R.string.test_hint))
                    OutlinedButton(test, enabled = ready) { Text(tr(if (state.testing) R.string.checking else R.string.test_resolvers)) }
                    state.tests.forEach { (host, targets) ->
                        Text(host, fontWeight = FontWeight.Medium)
                        val hits = targets.filterValues { it }.keys
                        val misses = targets.keys - hits
                        if (hits.isNotEmpty()) Note(tr(R.string.test_hits, hits.joinToString()))
                        if (misses.isNotEmpty()) Text(tr(R.string.test_misses, misses.joinToString()), color = Peach)
                    }
                }
            }
            if (tab == 2) {
                Block {
                    Text(tr(R.string.stats), fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Note(tr(R.string.queries) + " · " + state.queries + "     " + tr(R.string.switches) + " · " + state.switches)
                    if (live || state.phase == Phase.FALLBACK) PerformancePanel(state)
                    if (live && state.smartFallback) Text(tr(R.string.smart_failed), color = Peach)
                    if (live && mobile && hosts.isNotBlank()) {
                        Note(tr(R.string.target_count, state.mobileQueries))
                        RobinDetails(state.robin)
                        state.lastMobile?.let { Note(tr(R.string.last_dns, route(it.source, it.smart, true))) }
                        if (gemini.extended || all) Note(tr(R.string.wide_count, state.extendedQueries, state.extendedFallbacks))
                    }
                }
                Block {
                    Text(tr(R.string.change_history), fontWeight = FontWeight.Bold)
                    if (history.isEmpty()) Note(tr(R.string.no_changes))
                    history.forEach { change ->
                        Text(change.from + "  →  " + change.to, fontSize = 14.sp)
                        Note(stamp(change.at) + "  ·  " + tr(when (change.reason) {
                            "manual" -> R.string.man_changed
                            "quality" -> R.string.response_reason
                            "priority" -> R.string.priority_restored
                            "rating" -> R.string.better
                            "cooldown" -> R.string.cooling
                            "unusable_answer" -> R.string.missing_address
                            else -> R.string.exchange_failed
                        }))
                    }
                }
                LogPanel(state)
                PreviousExit()
            }
            if (tab == 3) {
                Block {
                    Text(tr(R.string.appearance), fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(tr(R.string.light_theme), Modifier.weight(1f))
                        Switch(light, { theme() })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(tr(R.string.language), Modifier.weight(1f))
                        listOf("en", "ru").forEach { code ->
                            FilterChip(lang == code, { change(code) }, { Text(code.uppercase()) }, Modifier.padding(start = 6.dp))
                        }
                    }
                }
                Block {
                    Text(tr(R.string.settings), fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Note(tr(R.string.wifi) + " · " + primary.title)
                    Note(tr(R.string.cellular) + " · " + cellular.title)
                    OutlinedButton(edit) { Text(tr(R.string.edit)) }
                    if (hosts.isNotEmpty() && !gemini.extended) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(tr(R.string.all_label), Modifier.weight(1f))
                            Switch(all, setAll, enabled = !state.running)
                        }
                        Note(tr(R.string.all_hint))
                    }
                    if (mobile && hosts.isNotEmpty()) {
                        Note(tr(R.string.gemini_pref, pin.ifEmpty { tr(R.string.shared_order) }))
                        if (gemini.extended) Text(tr(R.string.wide_active, pin), color = Peach)
                        OutlinedButton(chooseGemini) { Text(tr(R.string.gemini_choose)) }
                    } else Note(tr(R.string.mobile_off))
                }
                Block {
                    Text(tr(R.string.intervals), fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Note(tr(R.string.frequency))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        intervals.forEachIndexed { index, pair ->
                            FilterChip(speed == index, { setSpeed(index) }, { Text("${pair.first} / ${pair.second}") },
                                enabled = !state.running)
                        }
                    }
                    if (state.running) Note(tr(R.string.disconnect_first))
                    Note(tr(R.string.auto_detail, timing(speed).first, timing(speed).second))
                }
                Note("UniDNS  ·  " + BuildConfig.VERSION_NAME, true)
            }
        }
        NavigationBar(containerColor = Panel, windowInsets = WindowInsets(0,0,0,0)) {
            titles.forEachIndexed { i, title ->
                NavigationBarItem(selected = tab == i, onClick = { tab = i },
                    icon = { Symbol(i, if (tab == i) Mint else Muted) },
                    label = { Text(tr(if (i == 2) R.string.short_log else title), fontSize = 11.sp, maxLines = 1) },
                    colors = NavigationBarItemDefaults.colors(indicatorColor = Mint.copy(.12f), selectedTextColor = Mint,
                        unselectedTextColor = Muted))
            }
        }
    }
    detail?.let { (site, host) ->
        val row = review.rows.find { it.server == host }
        if (row?.replies?.get(site) == null) {
            LaunchedEffect(site, host) { detail = null }
        } else {
            val pinned = pin.isNotEmpty() && site == "Gemini"
            val lifetime = timing(speed).second * 60_000L
            var now by remember(review, site, lifetime) { mutableLongStateOf(System.currentTimeMillis()) }
            val other = review.alternative(site, pin, now, lifetime)
            LaunchedEffect(other, lifetime) {
                if (other != null) {
                    kotlinx.coroutines.delay((other.updated + lifetime + 1 - System.currentTimeMillis()).coerceAtLeast(1))
                    now = System.currentTimeMillis()
                }
            }
            SiteSheet(site, row, other, pinned, hosts.isBlank() || all, ready, live && host == selected,
                inspect, { server ->
                    if (review.alternative(site, pin, System.currentTimeMillis(), lifetime)?.server == server) choose(server)
                }) { detail = null }
        }
    }
}

@Composable
private fun Symbol(index: Int, tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(24.dp)) {
        val unit = size.minDimension / 24f
        scale(unit, unit, Offset.Zero) {
            fun line(x: Float, y: Float, x2: Float, y2: Float, width: Float = 1.8f) =
                drawLine(tint, Offset(x,y), Offset(x2,y2), width, StrokeCap.Round)
            fun outline(vararg points: Int) {
                val path = Path().apply {
                    moveTo(points[0].toFloat(), points[1].toFloat())
                    for (i in 2 until points.size step 2) lineTo(points[i].toFloat(), points[i+1].toFloat())
                }
                drawPath(path, tint, style = Stroke(1.8f, cap = StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
            }
            val pivot = Offset(12f,12f)
            when (index) {
                0 -> outline(3,10,12,3,21,10,21,21,15,21,15,14,9,14,9,21,3,21,3,10)
                1 -> { outline(2,7,12,2,22,7,12,12,2,7); outline(2,12,12,17,22,12); outline(2,17,12,22,22,17) }
                2 -> outline(1,12,6,12,9,4,14,20,17,12,23,12)
                3 -> {
                    drawCircle(tint, 7.5f, pivot, style = Stroke(2f))
                    drawCircle(tint, 3f, pivot, style = Stroke(1.8f))
                    repeat(8) { rotate(45f*it,pivot) { line(12f,2f,12f,4f,3f) } }
                }
                4 -> repeat(6) { rotate(60f*it,pivot) {
                    drawRoundRect(tint, Offset(8f,2f), androidx.compose.ui.geometry.Size(8f,11f),
                        androidx.compose.ui.geometry.CornerRadius(4f), style = Stroke(1.45f))
                } }
                5 -> repeat(12) { rotate(30f*it,pivot) { line(12f,2f,12f,12f,2.1f) } }
                6 -> {
                    val star = Path().apply {
                        moveTo(12f,0f)
                        quadraticTo(13f,11f,24f,12f); quadraticTo(13f,13f,12f,24f)
                        quadraticTo(11f,13f,0f,12f); quadraticTo(11f,11f,12f,0f)
                    }
                    drawPath(star, Brush.linearGradient(listOf(Color(0xFF579DFF),Color(0xFF9C64FD),Color(0xFFFF69A1)),
                        start = Offset(1f,18f), end = Offset(21f,4f)))
                }
                7 -> { drawCircle(tint, 10f, pivot, style = Stroke(1.8f)); outline(7,12,11,16,17,9) }
                8 -> { outline(12,2,23,21,1,21,12,2); line(12f,9f,12f,13f); line(12f,16.5f,12f,17f) }
            }
        }
    }
}

@Composable
private fun ServiceLogo(site: String) {
    when (site) {
        "Claude" -> Symbol(5, Color(0xFFEA783F))
        "Gemini" -> Symbol(6, Violet)
        else -> Symbol(4, MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun Website.title() = when {
    good -> tr(if (total < 2500) R.string.reply_ok else R.string.reply_slow)
    reason == "region" -> tr(R.string.reply_region)
    reason == "redirect" -> tr(R.string.redirect, code)
    reason == "dns" -> tr(R.string.dns_error)
    reason == "https" -> tr(R.string.https_error)
    reason == "timeout" -> tr(R.string.site_timeout)
    reason == "empty" -> tr(R.string.site_empty)
    reason == "blocked" || code == 403 -> tr(R.string.reply_denied)
    reason == "unknown" -> tr(R.string.site_unknown)
    else -> "HTTP $code"
}

private fun Website.explanation() = when {
    good -> if (total < 2500) R.string.diagnostics else R.string.explain_slow
    reason == "region" -> R.string.explain_region
    reason == "blocked" || code == 403 -> R.string.explain_deny
    reason == "redirect" -> R.string.explain_redirect
    reason == "timeout" -> R.string.explain_timeout
    reason == "dns" -> R.string.explain_dns
    reason == "https" -> R.string.explain_https
    else -> R.string.explain_other
}

@Composable
private fun SiteLine(site: String, result: Website?, open: () -> Unit) {
    val ok = result?.good == true && result.total < 2500
    BoxWithConstraints(Modifier.fillMaxWidth().clickable(enabled = result != null, onClick = open)
        .heightIn(min = 50.dp).padding(vertical = 5.dp), contentAlignment = Alignment.CenterStart) {
        val compact = maxWidth < 260.dp || LocalConfiguration.current.fontScale > 1.15f
        val color = if (ok) Mint else Peach
        val title = when {
            result == null -> tr(R.string.unchecked)
            result.good -> tr(R.string.latency_ms, result.total)
            else -> result.title()
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ServiceLogo(site)
            Column(Modifier.weight(1f)) {
                Text(site, fontWeight = FontWeight.Medium)
                if (compact) Text(title, color = if (result == null) Muted else color, fontSize = 13.sp)
            }
            if (result != null) Symbol(if (ok) 7 else 8, color, Modifier.size(18.dp))
            if (!compact) Text(title, color = if (result == null) Muted else color, fontSize = 13.sp,
                textAlign = TextAlign.End, modifier = Modifier.widthIn(max = 112.dp))
            if (result != null) Text("›", fontSize = 21.sp, color = Muted)
        }
    }
}

private fun stamp(ms: Long) = DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(ms))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SiteSheet(site: String, row: ServerRow, other: ServerRow?, pinned: Boolean, all: Boolean,
                      actionEnabled: Boolean, canUse: Boolean, retry: () -> Unit, choose: (String) -> Unit, close: () -> Unit) {
    val result = row.replies[site] ?: return
    val accent = if (result.good && result.total < 2500) Mint else Peach
    var details by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = close, containerColor = Panel,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 22.dp, end = 22.dp, bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ServiceLogo(site)
                Text(site, Modifier.weight(1f).padding(start = 10.dp), fontWeight = FontWeight.Bold, fontSize = 24.sp)
                IconButton(close) { Text("×", fontSize = 28.sp) }
            }
            Text(result.title(), color = accent, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            Text(tr(result.explanation()))
            Note(row.server + "  ·  " + tr(R.string.latency_ms, result.total) + "  ·  " + stamp(row.updated))
            TextButton({ details = !details }) { Text((if (details) "−  " else "+  ") + tr(R.string.technical)) }
            if (details) Note("DNS " + tr(R.string.latency_ms, result.dnsMs) + " · HTTPS " +
                tr(R.string.latency_ms, result.webMs) + if (result.code > 0) " · HTTP ${result.code}" else "")
            if (pinned) Note(tr(R.string.site_pin, row.server))
            else if (canUse && (!result.good || result.total >= 2500)) {
                if (other != null) {
                    Text(tr(R.string.try_another), fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Column(Modifier.fillMaxWidth().border(1.dp, Mint, RoundedCornerShape(14.dp)).padding(14.dp)) {
                        Text(other.server, color = Mint, fontWeight = FontWeight.Bold)
                        val candidate = other.replies.getValue(site)
                        Note(candidate.title() + " · " + tr(R.string.latency_ms, candidate.total) + " · " + stamp(other.updated))
                    }
                    Note(tr(if (all) R.string.affect_all else R.string.affect_ai))
                    Button({ choose(other.server); close() }, Modifier.fillMaxWidth(), enabled = actionEnabled) { Text(tr(R.string.switch_dns)) }
                } else Note(tr(R.string.no_other))
            }
            OutlinedButton({ close(); retry() }, Modifier.fillMaxWidth(), enabled = actionEnabled) { Text(tr(R.string.again)) }
        }
    }
}

@Composable
private fun ReviewCountdown(clock: ReviewClock) {
    var now by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(clock) {
        while (true) {
            now = android.os.SystemClock.elapsedRealtime()
            kotlinx.coroutines.delay(1000)
        }
    }
    fun time(end: Long): String {
        val sec = ((end - now + 999) / 1000).coerceAtLeast(0)
        return "${sec / 60}:" + (sec % 60).toString().padStart(2, '0')
    }
    Note(tr(R.string.review_time, time(clock.next()), time(clock.all)))
}

@Composable
private fun RobinDetails(status: RobinStatus) {
    Column(Modifier.fillMaxWidth().background(Night, RoundedCornerShape(14.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(tr(R.string.robin_count, status.count), color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Medium)
        Note(ROBIN_HOST)
        if (status.count == 0) Note(tr(R.string.robin_wait))
        for ((family, result) in listOf("IPv4" to status.ipv4, "IPv6" to status.ipv6)) {
            if (result == null) continue
            val via = result.route
            val name = if (via.source.isEmpty()) tr(R.string.dns_error)
                else route(via.source, via.smart, true)
            val suffix = if (result.hasAddress || via.source.isEmpty()) "" else tr(R.string.no_address)
            Text("$family · $name$suffix", color = if (via.smart) Violet else Peach, fontSize = 13.sp)
        }
    }
}

@Composable
private fun RetryStatus(data: Performance) {
    var now by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(data.retryAt) {
        do {
            now = android.os.SystemClock.elapsedRealtime()
            kotlinx.coroutines.delay(1000)
        } while (now < data.retryAt)
    }
    val seconds = (data.retryAt - now + 999) / 1000
    Text(when {
        seconds <= 0 -> tr(R.string.checking)
        data.confirming -> tr(R.string.confirming)
        else -> tr(R.string.retry_in, seconds)
    }, color = Peach, fontSize = 14.sp)
}

@Composable
private fun PerformancePanel(state: Status) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val data = state.performance
    val transport = tr(if (state.transport == "cellular") R.string.cellular else R.string.wifi)
    Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(tr(R.string.stats), Modifier.weight(1f), color = Mint, fontWeight = FontWeight.Medium)
        Note(transport)
        Text(if (expanded) "  −" else "  +", color = Mint, fontSize = 20.sp)
    }
    if (!expanded) return
    var now by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(data.since) {
        while (true) {
            now = android.os.SystemClock.elapsedRealtime()
            kotlinx.coroutines.delay(10_000)
        }
    }
    val minutes = (now - data.since).coerceAtLeast(0) / 60_000
    Note(tr(R.string.duration, minutes / 60, minutes % 60))
    val completed = state.queries - data.failures
    if (state.queries > 0) Note(tr(R.string.success_rate, 100f * completed / state.queries, data.failures))
    if (completed > 0) Note(tr(R.string.avg_ms, data.averageMs))
    Note(tr(R.string.cache_hits, data.hits, data.merged))
    if (data.overloaded > 0) Text(tr(R.string.overloaded, data.overloaded), color = Peach, fontSize = 13.sp)
    data.history.firstOrNull()?.let {
        val why = tr(when (it.reason) {
            "manual" -> R.string.use_server
            "quality" -> R.string.auto_sites
            "rating" -> R.string.better
            "priority" -> R.string.priority_restored
            "unusable_answer" -> R.string.missing_address
            "cooldown" -> R.string.cooling
            else -> R.string.exchange_failed
        })
        Note(tr(R.string.last_change, it.from, it.to, why))
    }
    if (data.resolvers.isNotEmpty()) {
        HorizontalDivider(color = Muted.copy(.2f))
        Text(tr(R.string.profile_stats), fontWeight = FontWeight.Medium)
        data.resolvers.forEach { row ->
            val route = tr(when (row.group) {
                "AI" -> R.string.smart
                "GEMINI" -> R.string.gemini_choose
                "OTHER" -> R.string.other_queries
                else -> R.string.public_label
            })
            Text(row.host, fontSize = 14.sp)
            Note(tr(R.string.stats_row, route, row.ok, row.ok + row.failed,
                if (row.ok > 0) tr(R.string.latency_ms, row.latency) else "—"))
        }
    }
}

@Composable
private fun Block(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(22.dp)).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
}

@Composable
private fun Note(text: String, center: Boolean = false) {
    Text(text, color = Muted, fontSize = 13.sp, lineHeight = 19.sp, textAlign = if (center) TextAlign.Center else TextAlign.Start)
}

@Composable
private fun route(source: String, smart: Boolean, configured: Boolean) = tr(when {
    smart -> R.string.route_smart
    configured -> R.string.route_backup
    else -> R.string.route_standard
}, source)

@Composable
private fun AddDnsDialog(saved: List<String>, dismiss: () -> Unit, append: (String) -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var input by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<DnsIssue?>(null) }
    val host = customHostname(input)
    val issue = if (input.isBlank()) null else inputIssue(host, saved) ?: problem
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(tr(R.string.add_custom)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Note(tr(R.string.custom_info))
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it; problem = null },
                    enabled = !busy, singleLine = true,
                    label = { Text(tr(R.string.custom_host)) },
                    placeholder = { Text("dns.example.org") },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Uri,
                        autoCorrectEnabled = false
                    ),
                    isError = issue != null
                )
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (issue != null) Text(tr(when (issue) {
                    DnsIssue.FORMAT -> R.string.bad
                    DnsIssue.DUPLICATE -> R.string.duplicate
                    DnsIssue.FULL -> R.string.queue_full
                    DnsIssue.NETWORK -> R.string.custom_network
                    DnsIssue.TLS -> R.string.custom_tls
                    DnsIssue.TIMEOUT -> R.string.custom_timeout
                    DnsIssue.CONNECTION -> R.string.custom_failed
                    DnsIssue.REPLY -> R.string.custom_reply
                }), color = Peach, fontSize = 14.sp)
            }
        },
        confirmButton = {
            Button(enabled = !busy && inputIssue(host, saved) == null, onClick = {
                val candidate = host ?: return@Button
                busy = true
                problem = null
                scope.launch {
                    val error = withContext(Dispatchers.IO) {
                        runCatching {
                            val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
                            checkCustomDns(cm, DnsService.status.value.underlying, candidate)
                        }.getOrDefault(DnsIssue.CONNECTION)
                    }
                    Diagnostics.event("CUSTOM_DNS result=${error?.name ?: "ok"}")
                    busy = false
                    if (error == null) append(candidate) else problem = error
                }
            }) { Text(tr(if (busy) R.string.checking else R.string.check_add)) }
        },
        dismissButton = { TextButton(dismiss) { Text(tr(R.string.cancel)) } }
    )
}

@Composable
private fun Editor(initial: Provider, initialCell: Provider, initialHosts: String, initialMobile: Boolean, pinned: String,
                   dismiss: () -> Unit, save: (Provider, Provider, String, Boolean) -> Unit) {
    var mobile by rememberSaveable { mutableStateOf(initialMobile) }
    var cell by rememberSaveable { mutableStateOf(initialCell) }
    var preferred by rememberSaveable { mutableStateOf(initial) }
    var hosts by rememberSaveable { mutableStateOf(initialHosts) }
    val parsed = remember(hosts) { parseHosts(hosts) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var added by rememberSaveable { mutableStateOf(false) }
    var removing by rememberSaveable { mutableStateOf<String?>(null) }
    val scroll = rememberScrollState()
    val pending = removing
    if (pending != null) {
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(tr(R.string.remove_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(pending, fontWeight = FontWeight.SemiBold)
                    Note(tr(if (pending in presets) R.string.remove_preset else R.string.remove_custom))
                    if (pending == pinned) Text(tr(R.string.remove_pinned), color = Peach)
                    if (parsed.size == 1) Text(tr(R.string.remove_last), color = Peach)
                }
            },
            confirmButton = { TextButton({
                hosts = (parsed - pending).joinToString(", ")
                removing = null
                added = false
            }) { Text(tr(R.string.remove_confirm), color = Peach) } },
            dismissButton = { TextButton({ removing = null }) { Text(tr(R.string.cancel)) } }
        )
        return
    }
    if (adding) {
        AddDnsDialog(parsed, { adding = false }) { host ->
            if (inputIssue(host, parsed) == null) {
                hosts = (parsed + host).joinToString(", ")
                added = true
            }
            adding = false
        }
        return
    }
    AlertDialog(onDismissRequest = dismiss, title = { Text(tr(R.string.settings)) }, text = {
        Column(Modifier.verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Note(tr(R.string.provider))
            listOf(false, true).forEach { isCell ->
                Text(tr(if (isCell) R.string.cellular else R.string.wifi), fontWeight = FontWeight.Medium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Provider.entries.forEach { item ->
                        FilterChip(selected = (if (isCell) cell else preferred) == item,
                            onClick = { if (isCell) cell = item else preferred = item },
                            label = { Text(item.title) })
                    }
                }
            }
            Text(tr(R.string.smart), fontWeight = FontWeight.Bold)
            Note(tr(R.string.privacy))
            Note(tr(R.string.hosts, parsed.size, MAX_HOSTS))
            if (added) Text(tr(R.string.custom_added), color = Mint, fontSize = 14.sp)
            parsed.forEachIndexed { index, name ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${index + 1}. $name", Modifier.weight(1f), fontSize = 14.sp)
                    val higher = tr(R.string.move_up, name)
                    IconButton(enabled = index > 0, onClick = {
                        hosts = parsed.toMutableList().apply { add(index - 1, removeAt(index)) }.joinToString(", ")
                    }, modifier = Modifier.semantics { contentDescription = higher }) { Text("↑", fontSize = 20.sp) }
                    val remove = tr(R.string.remove_host, name)
                    TextButton({ removing = name }, modifier = Modifier.semantics { contentDescription = remove }) {
                        Text(tr(R.string.remove_confirm), color = Peach, fontSize = 13.sp)
                    }
                }
            }
            OutlinedButton({ adding = true }, enabled = parsed.size < MAX_HOSTS) { Text(tr(R.string.add_custom)) }
            if (parsed.size == MAX_HOSTS) Note(tr(R.string.queue_full))
            Note(tr(R.string.presets))
            presets.filterNot { it in parsed }.forEach { host ->
                FilterChip(selected = false, enabled = parsed.size < MAX_HOSTS,
                    onClick = { hosts = (parsed + host).joinToString(", ") }, label = { Text("+  $host") })
            }
            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr(R.string.mobile), Modifier.weight(1f), fontWeight = FontWeight.Bold)
                Switch(checked = mobile && parsed.isNotEmpty(), enabled = parsed.isNotEmpty(),
                    onCheckedChange = { mobile = it },
                    modifier = Modifier.semantics { contentDescription = "Gemini Android" })
            }
            Note(tr(R.string.mobile_disclosure))
        }
    }, confirmButton = { Button({ save(preferred, cell, parsed.joinToString(", "), mobile && parsed.isNotEmpty()) }) {
        Text(tr(R.string.save))
    } }, dismissButton = { TextButton(dismiss) { Text(tr(R.string.cancel)) } })
}

@Composable
private fun LogPanel(state: Status) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val recording by Diagnostics.recording.collectAsStateWithLifecycle()
    val failed by Diagnostics.failed.collectAsStateWithLifecycle()
    var names by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var available by remember { mutableStateOf(false) }
    var feedback by remember { mutableIntStateOf(0) }
    var deleting by remember { mutableStateOf(false) }
    LaunchedEffect(recording) {
        available = recording || runCatching { Diagnostics.hasLog(context.noBackupFilesDir) }
            .onFailure { feedback = R.string.log_error }.getOrDefault(false)
    }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            feedback = runCatching {
                val text = Diagnostics.snapshot(context.noBackupFilesDir)
                check(text.isNotEmpty())
                withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use {
                        it.write(text)
                    }
                }
                R.string.log_saved
            }.getOrDefault(R.string.log_error)
            busy = false
        }
    }

    Block {
        Text(tr(R.string.log_title), fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
        if (recording) {
            Text(tr(R.string.log_active), color = Mint)
            Note(tr(R.string.log_mark_help))
            OutlinedButton({
                Diagnostics.event("MARK user_reported_failure phase=${state.phase} queries=${state.queries} robin=${state.robin.count}")
                feedback = R.string.log_marked
            }, Modifier.fillMaxWidth()) { Text(tr(R.string.log_mark)) }
            Button({ Diagnostics.stop(); feedback = 0 }, Modifier.fillMaxWidth()) { Text(tr(R.string.log_stop)) }
        } else {
            Note(tr(R.string.log_help))
            Row(verticalAlignment = Alignment.CenterVertically) {
                val label = tr(R.string.log_names)
                Text(label, Modifier.weight(1f), fontSize = 14.sp)
                Switch(names, { names = it }, modifier = Modifier.semantics { contentDescription = label })
            }
            if (names) Text(tr(R.string.log_sensitive), color = Peach, fontSize = 13.sp)
            if (available) Note(tr(R.string.log_replace))
            Button({
                feedback = 0
                val header = "UniDNS=${BuildConfig.VERSION_NAME} sdk=${Build.VERSION.SDK_INT} " +
                    "phase=${state.phase} transport=${state.transport} ${context.logConfig()}"
                Diagnostics.start(context.noBackupFilesDir, names, header)
                names = false
            }, Modifier.fillMaxWidth(), enabled = !busy) { Text(tr(R.string.log_start)) }
            if (available) {
                OutlinedButton({
                    feedback = 0
                    runCatching { save.launch("UniDNS-${System.currentTimeMillis()}.txt") }
                        .onFailure { feedback = R.string.log_error }
                }, Modifier.fillMaxWidth(), enabled = !busy) { Text(tr(R.string.log_save)) }
                TextButton({ deleting = true }, enabled = !busy) { Text(tr(R.string.log_clear), color = Peach) }
            }
        }
        if (failed || feedback == R.string.log_error) Text(tr(R.string.log_error), color = Peach)
        else if (feedback != 0) Note(tr(feedback))
    }
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text(tr(R.string.log_delete_title)) },
        confirmButton = { TextButton({
            deleting = false
            busy = true
            scope.launch {
                runCatching { Diagnostics.clear(context.noBackupFilesDir) }
                    .onSuccess { available = false; feedback = R.string.log_deleted }
                    .onFailure { feedback = R.string.log_error }
                busy = false
            }
        }) { Text(tr(R.string.log_clear)) } },
        dismissButton = { TextButton({ deleting = false }) { Text(tr(R.string.cancel)) } }
    )
}

@Composable
private fun PreviousExit() {
    if (Build.VERSION.SDK_INT < 30) return
    val context = LocalContext.current.applicationContext
    val incident by produceState<Pair<Int, Long>?>(null) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val manager = context.getSystemService(ActivityManager::class.java)
                manager.getHistoricalProcessExitReasons(context.packageName, 0, 10)
                    .firstOrNull {
                        it.timestamp > System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000 &&
                            it.reason in setOf(ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_CRASH,
                                ApplicationExitInfo.REASON_CRASH_NATIVE)
                    }?.let { it.reason to it.timestamp }
            }.getOrNull()
        }
    }
    incident?.let { (reason, timestamp) ->
        val label = when (reason) {
            ApplicationExitInfo.REASON_ANR -> R.string.last_anr
            else -> R.string.last_crash
        }
        Note(tr(label, DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(timestamp))))
    }
}

@Composable
private fun GeminiEditor(
    hosts: List<String>, initial: GeminiPolicy, dismiss: () -> Unit, save: (GeminiPolicy) -> Unit
) {
    var selected by rememberSaveable { mutableStateOf(initial.host) }
    var extended by rememberSaveable { mutableStateOf(initial.extended) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    if (confirm) {
        AlertDialog(onDismissRequest = { confirm = false },
            title = { Text(tr(R.string.wide_title)) },
            text = { Text(tr(R.string.wide_warning, selected), Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { Button({ save(GeminiPolicy(selected, true)) }) { Text(tr(R.string.wide_yes)) } },
            dismissButton = { TextButton({ confirm = false }) { Text(tr(R.string.cancel)) } })
        return
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(tr(R.string.gemini_choose)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Note(tr(R.string.gemini_help))
                (listOf("") + hosts).forEach { host ->
                    val choose = {
                        if (selected != host) extended = false
                        selected = host
                    }
                    Row(Modifier.fillMaxWidth().clickable(onClick = choose),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected == host, onClick = choose)
                        Text(host.ifEmpty { tr(R.string.shared_order) }, fontSize = 15.sp)
                    }
                }
                if (selected.isNotEmpty()) {
                    HorizontalDivider()
                    val label = tr(R.string.wide_title)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(label, Modifier.weight(1f), fontWeight = FontWeight.Bold)
                        Switch(checked = extended, onCheckedChange = { extended = it },
                            modifier = Modifier.semantics { contentDescription = label })
                    }
                    Note(tr(R.string.wide_hint))
                }
            }
        },
        confirmButton = { Button({
            if (extended && (!initial.extended || selected != initial.host)) confirm = true
            else save(GeminiPolicy(selected, extended))
        }) { Text(tr(R.string.save)) } },
        dismissButton = { TextButton(dismiss) { Text(tr(R.string.cancel)) } }
    )
}

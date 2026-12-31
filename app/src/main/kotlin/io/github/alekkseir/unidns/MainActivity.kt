package io.github.alekkseir.unidns

import android.Manifest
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
    primary = Color(0xFF63E7C3), onPrimary = Color(0xFF0C111D), secondary = Color(0xFFB6AEFF),
    background = Color(0xFF0C111D), surface = Color(0xFF171F30), onSurface = Color.White,
    onSurfaceVariant = Color(0xFFA8B5C9), error = Color(0xFFFFB693), surfaceContainerHigh = Color(0xFF171F30)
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
                        Dashboard(state, lang, if (state.transport == "cellular") cellular else primary, hosts, mobile, denied, gemini, { routing = true }, change = {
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
                            }, automatic = automatic, setAuto = {
                                automatic = it
                                prefs.edit { putBoolean("autoQuality", it) }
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
                                if (automatic) "\n\n" + tr(R.string.auto_detail) else "", Modifier.verticalScroll(rememberScrollState()))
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
    state: Status, lang: String, primary: Provider, hosts: String, mobile: Boolean, denied: Boolean,
    gemini: GeminiPolicy, chooseGemini: () -> Unit, light: Boolean, theme: () -> Unit,
    all: Boolean, setAll: (Boolean) -> Unit, automatic: Boolean, setAuto: (Boolean) -> Unit, choose: (String) -> Unit, preview: suspend () -> ReviewState,
    change: (String) -> Unit, toggle: () -> Unit, edit: () -> Unit, check: () -> Unit, test: () -> Unit
) {
    val live = state.phase == Phase.ACTIVE
    val color = when (state.phase) {
        Phase.ACTIVE -> Mint
        Phase.ERROR, Phase.FALLBACK, Phase.PRIVATE -> Peach
        else -> Violet
    }
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.ic_unidns), null, Modifier.size(36.dp))
            Text("UniDNS", Modifier.weight(1f).padding(start = 9.dp), fontSize = 23.sp, fontWeight = FontWeight.Bold)
            val themeName = tr(if (light) R.string.dark_theme else R.string.light_theme)
            IconButton(theme, Modifier.semantics { contentDescription = themeName }) {
                Text(if (light) "☾" else "☀", fontSize = 23.sp, color = Violet)
            }
            val label = tr(R.string.language)
            Row(Modifier.background(Panel, CircleShape).padding(3.dp)) {
                listOf("en", "ru").forEach { code ->
                    val chosen = code == lang
                    Box(Modifier.size(48.dp, 42.dp).clip(CircleShape)
                        .background(if (chosen) Violet else Color.Transparent)
                        .semantics { selected = chosen }.clickable(onClickLabel = label) { change(code) },
                        contentAlignment = Alignment.Center) {
                        Text(code.uppercase(), fontWeight = FontWeight.Bold, color = if (chosen) Night else Muted)
                    }
                }
            }
        }
        Box(Modifier.size(154.dp).background(Brush.radialGradient(listOf(color.copy(.20f), Night)), CircleShape),
            contentAlignment = Alignment.Center) {
            val label = tr(if (state.running) R.string.stop else R.string.connect)
            Canvas(Modifier.size(114.dp).clip(CircleShape).clickable(role = Role.Button, onClick = toggle)
                .semantics { contentDescription = label }) {
                val r = size.width / 2
                drawCircle(color.copy(.10f))
                drawCircle(color, r - 2.dp.toPx(), style = Stroke(1.5.dp.toPx()))
                drawArc(color, -53f, 286f, false, Offset(.59f*r, .61f*r),
                    androidx.compose.ui.geometry.Size(.82f*r, .82f*r), style = Stroke(4.dp.toPx(), cap = StrokeCap.Round))
                drawLine(color, Offset(r,.51f*r), Offset(r, .98f*r), 4.dp.toPx(), StrokeCap.Round)
            }
        }
        Text(tr(state.phase.title()), color = color, fontSize = 23.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Note(tr(when {
            denied -> R.string.denied
            state.phase == Phase.PRIVATE -> R.string.strict_help
            state.phase == Phase.ERROR -> R.string.error_help
            state.phase == Phase.FALLBACK -> R.string.fallback_help
            else -> R.string.help
        }), center = true)
        if (state.phase == Phase.FALLBACK) RetryStatus(state.performance)
        Button(toggle, Modifier.fillMaxWidth().heightIn(min = 50.dp),
            colors = ButtonDefaults.buttonColors(containerColor = if (state.running) Panel else Mint,
                contentColor = if (state.running) MaterialTheme.colorScheme.onSurface else Night)) {
            Text(tr(if (state.running) R.string.stop else R.string.connect), fontSize = 16.sp)
        }
        Block {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Note(tr(if (state.phase == Phase.FALLBACK) R.string.dns else if (gemini.extended) R.string.public_backup else if (live) R.string.dns else R.string.provider))
                    Text(if (state.phase == Phase.FALLBACK) "Android" else state.dns.ifBlank { primary.title }, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                }
                TextButton(edit) { Text(tr(R.string.edit)) }
            }
            HorizontalDivider(color = Muted.copy(.2f))
            Row {
                Column(Modifier.weight(1f)) { Note(tr(R.string.queries)); Text(state.queries.toString(), fontSize = 19.sp) }
                Column(Modifier.weight(1f)) { Note(tr(R.string.switches)); Text(state.switches.toString(), fontSize = 19.sp) }
            }
            if (live || state.phase == Phase.FALLBACK) PerformancePanel(state)
            HorizontalDivider(color = Muted.copy(.2f))
            Text(tr(if (all) R.string.all_title else R.string.smart), fontWeight = FontWeight.SemiBold)
            when {
                hosts.isEmpty() -> {
                    Text(tr(R.string.no_smart), color = Peach)
                    Note(tr(R.string.setup_hint))
                    OutlinedButton(edit) { Text(tr(R.string.add_smart)) }
                }
                else -> {
                    Note(hosts)
                    if (!gemini.extended) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(tr(R.string.all_label), Modifier.weight(1f), fontSize = 14.sp)
                            Switch(checked = all, onCheckedChange = setAll, enabled = !state.running)
                        }
                        Note(tr(R.string.all_hint))
                    }
                    if (live) {
                        Note(tr(R.string.test_hint))
                        OutlinedButton(test, enabled = !state.checking && !state.testing) {
                            Text(tr(if (state.testing) R.string.checking else R.string.test_resolvers))
                        }
                        state.tests.forEach { (host, targets) ->
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(host, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                val hits = targets.filterValues { it }.keys
                                val misses = targets.keys - hits
                                if (hits.isNotEmpty()) Note(tr(R.string.test_hits, hits.joinToString()))
                                if (misses.isNotEmpty()) Text(tr(R.string.test_misses, misses.joinToString()),
                                    fontSize = 13.sp, color = Peach)
                            }
                        }
                    }
                    if (live && state.smartFallback) Text(tr(R.string.smart_failed), color = Peach)
                }
            }
            Text(tr(R.string.mobile), fontWeight = FontWeight.SemiBold)
            if (mobile && hosts.isNotEmpty()) {
                Note(tr(R.string.gemini_pref, gemini.host.ifEmpty { tr(R.string.shared_order) }))
                if (gemini.extended) {
                    Text(tr(R.string.wide_active, gemini.host), color = Peach, fontSize = 14.sp)
                    if (live) Note(tr(R.string.wide_count, state.extendedQueries, state.extendedFallbacks))
                }
                OutlinedButton(chooseGemini) { Text(tr(R.string.gemini_choose)) }
                if (live) {
                    Note(tr(R.string.target_count, state.mobileQueries))
                    RobinDetails(state.robin)
                }
            }
            val last = state.lastMobile
            when {
                !mobile || hosts.isEmpty() -> Note(tr(R.string.mobile_off))
                !live -> Note(tr(R.string.smart_ready))
                last == null -> Note(tr(R.string.mobile_wait))
                last.source.isEmpty() -> Text(tr(R.string.dns_error), color = Peach)
                else -> Text(tr(R.string.last_dns, route(last.source, last.smart, true)),
                    color = if (last.smart) Violet else Peach, fontSize = 14.sp)
            }
        }
        key(hosts, primary, mobile, gemini) {
            WebsitePanel(state, automatic, setAuto, check, choose, gemini.host, preview)
        }
        LogPanel(state)
        PreviousExit()
        Note("UniDNS  ·  " + BuildConfig.VERSION_NAME, true)
    }
}

@Composable
private fun WebsitePanel(state: Status, automatic: Boolean, setAuto: (Boolean) -> Unit, check: () -> Unit,
                         choose: (String) -> Unit, pin: String, preview: suspend () -> ReviewState) {
    val live = state.phase == Phase.ACTIVE
    val scope = rememberCoroutineScope()
    var sample by remember(state.running, pin) { mutableStateOf(ReviewState()) }
    var previewing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val review = if (state.running) state.review else sample
    val pending = state.checking || previewing
    Block {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr(R.string.services), Modifier.weight(1f), fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
            TextButton({
                if (live) check() else scope.launch {
                    previewing = true
                    failed = false
                    try { sample = preview() }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: Exception) { failed = true; sample = ReviewState() }
                    finally { previewing = false }
                }
            }, enabled = (live || !state.running) && !pending && !state.testing) {
                Text(tr(if (pending) R.string.scanning else R.string.check))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr(R.string.auto_sites), Modifier.weight(1f), fontWeight = FontWeight.Medium)
            Switch(checked = automatic, onCheckedChange = setAuto, enabled = !state.running)
        }
        Note(tr(R.string.auto_detail))
        if (pin.isNotBlank()) Note(tr(R.string.site_pin, pin))
        when {
            !state.running && failed -> Text(tr(R.string.failed), color = Peach)
            !state.running && sample.rows.isNotEmpty() -> Note(tr(R.string.preview_sites))
            live && review.manual -> Text(tr(R.string.manual_sites, review.selected), color = Violet)
            live && automatic && !pending -> ReviewCountdown(review.clock)
        }
        if (review.rows.isNotEmpty() && review.rows.none { row -> row.eligible(pin).any { it.good } })
            Text(tr(R.string.no_pages), color = Peach)
        review.rows.forEach { row ->
            HorizontalDivider(color = Muted.copy(.2f))
            val selected = live && row.server == review.selected
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text((if (selected) "● " else "") + row.server, fontWeight = FontWeight.SemiBold,
                        color = if (selected) Mint else MaterialTheme.colorScheme.onSurface)
                    Note(tr(R.string.updated_site, DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(row.updated))))
                }
                if (live && !selected && row.replies.values.any { it.code > 0 }) {
                    TextButton({ choose(row.server) }, enabled = !pending && !state.testing) { Text(tr(R.string.use_server)) }
                }
            }
            row.replies.forEach { (name, site) ->
                var expanded by remember(row.server, name) { mutableStateOf(false) }
                val reason = when (site.reason) {
                    "region" -> tr(R.string.site_region)
                    "blocked" -> tr(R.string.site_block)
                    "redirect" -> tr(R.string.redirect, site.code)
                    "unknown" -> tr(R.string.site_unknown)
                    "empty" -> tr(R.string.site_empty)
                    "timeout" -> tr(R.string.site_timeout)
                    "dns" -> tr(R.string.dns_error)
                    "https" -> tr(R.string.failed)
                    else -> "HTTP ${site.code}"
                }
                Row(Modifier.clickable { expanded = !expanded }, verticalAlignment = Alignment.CenterVertically) {
                    Text(name, Modifier.weight(.37f), fontSize = 14.sp)
                    Text(reason + " · " + tr(R.string.latency_ms, site.total), Modifier.weight(.63f),
                        color = if (site.good && site.total < 2500) Violet else Peach, textAlign = TextAlign.End, fontSize = 14.sp)
                }
                if (expanded) Note("DNS " + tr(R.string.latency_ms, site.dnsMs) + " · HTTPS " +
                    tr(R.string.latency_ms, site.webMs) + if (site.code > 0) " · HTTP ${site.code}" else "")
            }
        }
        Note(tr(R.string.diagnostics))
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
    data.change?.let {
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

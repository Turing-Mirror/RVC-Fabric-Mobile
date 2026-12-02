package com.turingmirror.rvcmobile.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.turingmirror.rvcmobile.R
import com.turingmirror.rvcmobile.net.ConnState
import com.turingmirror.rvcmobile.net.PairingStore
import com.turingmirror.rvcmobile.service.MobileSession
import org.json.JSONArray
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun FabricApp(
    prefs: SharedPreferences, apps: List<TargetApp>, job: ConversionState, busy: Boolean, file: String,
    recording: Boolean, recordStarted: Long, access: AccessCheck, checking: Boolean, actions: MobileActions
) {
    val client = MobileSession.client
    val state by client.state.collectAsState()
    val catalog by client.catalog.collectAsState()
    val status by client.status.collectAsState()
    val error by client.error.collectAsState()
    val pending by client.pending.collectAsState()
    val lan by client.isLan.collectAsState()
    val writable by client.canWrite.collectAsState()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var favorites by remember { mutableStateOf(prefs.getStringSet("favorites", emptySet())!!.toSet()) }
    var recent by remember { mutableStateOf(prefs.getString("recent", "").orEmpty().split(',').filter { it.isNotEmpty() }) }
    var pageSize by remember { mutableIntStateOf(prefs.getInt("page_size", MobileUiConfig.DEFAULT_PAGE_SIZE)) }
    var voicePicker by rememberSaveable { mutableStateOf(false) }
    var comparisonPicker by rememberSaveable { mutableStateOf(false) }
    var comparison by rememberSaveable { mutableStateOf(listOf<String>()) }
    var profilePicker by rememberSaveable { mutableStateOf(false) }
    val connected = state == ConnState.CONNECTED || state == ConnState.RUNNING
    val voices = (catalog.optJSONArray("voices") ?: JSONArray()).objects()
    val voiceId = status.optString("voice")
    val voice = voices.find { it.optString("id") == voiceId }
    val settings = status.optJSONObject("settings") ?: JSONObject()
    val stateLabel = stringResource(when {
        lan && connected && !writable -> R.string.lan_view_only
        pending == "select" || pending == "settings" -> R.string.ui_loading_voice
        pending.isNotEmpty() -> R.string.ui_updating
        job.state in setOf("queued", "running") -> R.string.mobile_job_running
        state == ConnState.IDLE -> R.string.state_idle
        state == ConnState.CONNECTING -> R.string.state_connecting
        state == ConnState.RUNNING -> R.string.state_running
        state == ConnState.CONNECTED && voice == null -> R.string.ui_no_voice
        state == ConnState.CONNECTED -> R.string.state_connected
        else -> R.string.state_error
    })
    LaunchedEffect(voiceId) {
        if (voiceId.isNotEmpty()) {
            recent = (listOf(voiceId) + recent.filter { it != voiceId }).take(MobileUiConfig.RECENT_LIMIT)
            prefs.edit().putString("recent", recent.joinToString(",")).apply()
        }
    }
    val tabs = listOf(R.string.ui_live, R.string.ui_convert, R.string.mobile_clips, R.string.ui_settings)
    val icons = listOf(android.R.drawable.ic_btn_speak_now, android.R.drawable.ic_menu_edit,
        android.R.drawable.ic_media_play, android.R.drawable.ic_menu_preferences)
    val scrolls = List(4) { rememberScrollState() }
    val tabState = rememberSaveableStateHolder()
    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = { TopAppBar(title = {
            Column { Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge)
                Text(stateLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }, actions = {
            if (connected) TextButton({ client.command("refresh") }, enabled = pending.isEmpty()) { Text(stringResource(R.string.mobile_refresh)) }
        }) },
        bottomBar = { NavigationBar {
            tabs.forEachIndexed { index, title ->
                NavigationBarItem(tab == index, { tab = index }, icon = {
                    Icon(painterResource(icons[index]), null, Modifier.size(22.dp))
                }, label = { Text(stringResource(title), maxLines = 1) })
            }
        } }
    ) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets)
            .imePadding().verticalScroll(scrolls[tab]).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (pending.isNotEmpty() || state == ConnState.CONNECTING) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error.isNotEmpty()) ErrorNotice(error, state == ConnState.ERROR,
                onRetry = { actions.connect(prefs.getString("host", "").orEmpty(), prefs.getString("token", "").orEmpty()) },
                onDismiss = { client.error.value = "" })
            tabState.SaveableStateProvider(tab) { when (tab) {
                0 -> {
                    if (lan && connected) LanRouteBar(voice?.optString("name") ?: stringResource(R.string.ui_no_voice), state == ConnState.RUNNING, actions)
                    ConnectionSection(prefs, state, actions)
                    RealtimeScreen(connected, state == ConnState.RUNNING, pending, voice, settings, status, pageSize,
                        conversionBusy = status.optBoolean("converting") || job.state in setOf("queued", "running"),
                        appInput = stringResource(when {
                            prefs.getBoolean("inject", false) -> R.string.mobile_root
                            prefs.getBoolean("shizuku", false) -> R.string.mobile_shizuku
                            else -> R.string.ui_off
                        }),
                        onVoice = { voicePicker = true }, onProfile = { profilePicker = true }, onToggleEngine = actions::toggleEngine)
                }
                1 -> ConversionScreen(connected, voices, comparison, job, busy, file, recording, recordStarted,
                    settings.optInt("pitch"), onChooseVoices = { comparisonPicker = true }, onConnect = { tab = 0 }, actions = actions)
                2 -> ClipsScreen(connected, (catalog.optJSONArray("clips") ?: JSONArray()).objects(),
                    (status.optJSONArray("tracks") ?: JSONArray()).objects(), pageSize, onConnect = { tab = 0 })
                3 -> SettingsScreen(prefs, apps, access, checking, pageSize,
                    onPageSize = { pageSize = it; prefs.edit().putInt("page_size", it).apply() },
                    languageEnabled = !busy && !recording, actions = actions)
            } }
        }
    }
    val favoriteAction: (String) -> Unit = { id ->
        favorites = if (id in favorites) favorites - id else favorites + id
        prefs.edit().putStringSet("favorites", favorites).apply()
    }
    val choices = voices.map { it.optString("id") to it.optString("name") }
    if (voicePicker && connected && writable) PagedPicker(stringResource(R.string.voice_title), choices, setOf(voiceId), pageSize,
        onSelect = { client.command("select", JSONObject().put("voice", it)) },
        onDismiss = { voicePicker = false }, favorites = favorites, recent = recent, onFavorite = favoriteAction)
    if (comparisonPicker && connected) PagedPicker(stringResource(R.string.ui_choose_voices), choices, comparison.toSet(), pageSize,
        onSelect = { id ->
            if (id in comparison) comparison = comparison - id
            else if (comparison.size < MobileUiConfig.MAX_COMPARISON_VOICES) comparison = comparison + id
            else client.error.value = "comparison_limit"
        }, onDismiss = { comparisonPicker = false }, multi = true, favorites = favorites, recent = recent,
        onFavorite = favoriteAction, selectionLimit = MobileUiConfig.MAX_COMPARISON_VOICES)
    if (profilePicker && voice != null && writable) {
        val profiles = (voice.optJSONArray("profiles") ?: JSONArray()).objects()
        PagedPicker(stringResource(R.string.ui_profile), profiles.map {
            it.optString("id") to if (it.optString("id") == "__default__") stringResource(R.string.ui_default) else it.optString("name")
        }, setOf(status.optString("profile").ifEmpty { "__default__" }), pageSize,
            onSelect = { client.command("select", JSONObject().put("voice", voiceId).put("profile", it)) },
            onDismiss = { profilePicker = false })
    }
}

@Composable private fun ErrorNotice(error: String, disconnected: Boolean, onRetry: () -> Unit, onDismiss: () -> Unit) {
    val message = when {
        error == "certificate_invalid" -> R.string.lan_certificate_error
        error in setOf("control_required", "control_lost", "control_busy") -> R.string.lan_control_error
        error == "revision_conflict" -> R.string.lan_revision_error
        error == "engine_in_use" -> R.string.lan_engine_in_use
        error == "input_switching" || error == "operation_pending" -> R.string.lan_operation_pending
        error == "pairing_invalid" -> R.string.pair_invalid
        error == "pairing_expired" -> R.string.pair_expired
        error == "microphone_not_ready" -> R.string.pair_microphone_hint
        error == "desktop_busy" -> R.string.ui_error_bridge_busy
        error == "invalid_address" -> R.string.ui_error_address
        error == "bridge_busy" -> R.string.ui_error_bridge_busy
        error.contains("audio_too_long") -> R.string.ui_error_duration
        error == "microphone_failed" -> R.string.ui_error_microphone
        error == "monitor_headphones_required" -> R.string.mobile_monitor_headphones_required
        error == "select_voice_first" || error.contains("model_load") -> R.string.ui_error_voice
        error == "comparison_limit" -> R.string.ui_error_comparison
        error == "file_too_large" -> R.string.ui_error_file
        error == "select_file_first" -> R.string.ui_no_file
        error == "conversion_busy" -> R.string.ui_error_busy
        error.contains("shizuku", true) || error.contains("audio_policy") || error.contains("android_13") -> R.string.mobile_injection_error
        error.contains("permission") -> R.string.mobile_permission_error
        error.contains("monitor") || error.contains("PortAudio") || error.contains("device") -> R.string.ui_error_output
        error.contains("connection") || error.contains("pairing") || error.contains("network") -> R.string.mobile_connection_error
        else -> R.string.mobile_operation_error
    }
    Section(stringResource(R.string.ui_notice)) {
        Text(stringResource(message))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (disconnected) Button(onRetry) { Text(stringResource(R.string.ui_retry)) }
            TextButton(onDismiss) { Text(stringResource(R.string.ui_dismiss)) }
        }
    }
}

@Composable private fun ConnectionSection(prefs: SharedPreferences, state: ConnState, actions: MobileActions) {
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> revision++ }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val saved = remember(revision) { PairingStore(prefs).computers() }
    var host by rememberSaveable(revision) { mutableStateOf(prefs.getString("host", "").orEmpty()) }
    var token by rememberSaveable(revision) { mutableStateOf(prefs.getString("token", "").orEmpty()) }
    var manual by rememberSaveable { mutableStateOf(false) }
    var invitation by rememberSaveable { mutableStateOf("") }
    var page by rememberSaveable { mutableIntStateOf(0) }
    val microphone by MobileSession.microphone.collectAsState()
    Section(stringResource(R.string.ui_connection)) {
        if (state == ConnState.IDLE || state == ConnState.ERROR || state == ConnState.CONNECTING) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ actions.scanPairing() }, enabled = state != ConnState.CONNECTING) { Text(stringResource(R.string.pair_scan)) }
                OutlinedButton({ actions.importPairing() }, enabled = state != ConnState.CONNECTING) { Text(stringResource(R.string.pair_image)) }
            }
            TextButton({ manual = !manual }) { Text(stringResource(R.string.pair_manual)) }
            if (manual) {
                OutlinedTextField(invitation, { invitation = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.pair_payload)) }, maxLines = 3)
                Button({ actions.pair(invitation) }, enabled = invitation.isNotBlank() && state != ConnState.CONNECTING) { Text(stringResource(R.string.pair_action)) }
            OutlinedTextField(host, { host = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.server_address_label)) }, singleLine = true)
            OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.pairing_code_label)) }, singleLine = true)
            Text(stringResource(R.string.ui_connection_help), style = MaterialTheme.typography.bodySmall)
            Button({ actions.connect(host, token) }, Modifier.fillMaxWidth(),
                enabled = host.isNotBlank() && token.isNotBlank() && state != ConnState.CONNECTING) { Text(stringResource(R.string.action_connect)) }
            }
            val pages = maxOf(1, (saved.size + 4) / 5)
            val current = page.coerceAtMost(pages - 1)
            saved.drop(current * 5).take(5).forEach { computer ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton({ actions.connect(computer.endpoint, computer.token) }, enabled = state != ConnState.CONNECTING) { Text(computer.name) }
                    TextButton({ actions.forgetComputer(computer.id) }) { Text(stringResource(R.string.pair_forget)) }
                }
            }
            if (pages > 1) Row { pageWindow(current, pages).forEach { index ->
                TextButton({ page = index }, enabled = index != current) { Text((index + 1).toString()) }
            } }
        } else {
            Text(host, style = MaterialTheme.typography.bodyMedium)
            if (MobileSession.client.supports("microphone_control")) {
                ToggleRow(stringResource(R.string.pair_microphone), microphone, true,
                    detail = stringResource(R.string.pair_microphone_hint)) { actions.microphone(it) }
            }
            OutlinedButton({ actions.disconnect() }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_disconnect)) }
        }
    }
}

package com.turingmirror.rvcmobile.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.turingmirror.rvcmobile.R
import com.turingmirror.rvcmobile.service.MobileSession
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.log10
import kotlin.math.roundToInt

@Composable fun RealtimeScreen(connected: Boolean, running: Boolean, pending: String, voice: JSONObject?,
    settings: JSONObject, status: JSONObject, pageSize: Int, conversionBusy: Boolean, appInput: String, onVoice: () -> Unit, onProfile: () -> Unit, onToggleEngine: () -> Unit) {
    val client = MobileSession.client
    val input by MobileSession.audio.inputLevel.collectAsState()
    val monitor by MobileSession.audio.monitoring.collectAsState()
    val microphone by MobileSession.microphone.collectAsState()
    val catalog by client.catalog.collectAsState()
    val lan by client.isLan.collectAsState()
    val writable by client.canWrite.collectAsState()
    val preparing by MobileSession.preparing.collectAsState()
    val capabilities = catalog.optJSONArray("capabilities") ?: JSONArray()
    val pcControls = lan || (0 until capabilities.length()).any { capabilities.optString(it) == "pc_monitor" }
    var pitch by remember { mutableFloatStateOf(0f) }
    var gain by remember { mutableFloatStateOf(0f) }
    var devicePicker by rememberSaveable { mutableStateOf(false) }
    var device by rememberSaveable { mutableStateOf("") }
    val pc = status.optJSONObject("pc_monitor") ?: JSONObject()
    val pcEnabled = pc.optBoolean("enabled")
    val available = connected && writable && pending.isEmpty() && !conversionBusy && !preparing
    val loaded = voice != null
    LaunchedEffect(settings.toString()) {
        pitch = settings.optDouble("pitch", 0.0).toFloat()
        gain = settings.optDouble("out_gain_db", 0.0).toFloat()
    }
    LaunchedEffect(pc.optString("device")) { device = pc.optString("device") }
    Section(stringResource(R.string.voice_title)) {
        if (conversionBusy) Text(stringResource(R.string.ui_error_busy), style = MaterialTheme.typography.bodySmall)
        Text(voice?.optString("name") ?: stringResource(R.string.ui_no_voice), style = MaterialTheme.typography.headlineSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onVoice, enabled = available) { Text(stringResource(R.string.ui_choose_voice)) }
            OutlinedButton(onProfile, enabled = available && loaded) { Text(stringResource(R.string.ui_profile)) }
        }
        val profileId = status.optString("profile")
        val profileName = (voice?.optJSONArray("profiles") ?: JSONArray()).objects().find { it.optString("id") == profileId }?.optString("name")
        Text(stringResource(R.string.ui_profile) + ": " + if (profileId.isEmpty() || profileId == "__default__") stringResource(R.string.ui_default) else profileName.orEmpty())
        Text(stringResource(R.string.ui_input_level), style = MaterialTheme.typography.labelLarge)
        val level = if (input > 0f) ((20f * log10(input) + 60f) / 60f).coerceIn(0f, 1f) else 0f
        LinearProgressIndicator(progress = { level }, modifier = Modifier.fillMaxWidth().height(6.dp))
        Button(onToggleEngine, Modifier.fillMaxWidth().heightIn(min = 52.dp),
            enabled = available && (running || loaded) && (lan || running || microphone)) { Text(stringResource(if (running) R.string.action_stop else R.string.action_start)) }
        Text(stringResource(R.string.latency_detail, stringResource(R.string.latency_title),
            if (status.isNull("proc_ms")) "—" else "%.1f".format(status.optDouble("proc_ms")),
            if (status.isNull("buffer_ms")) "—" else "%.1f".format(status.optDouble("buffer_ms"))),
            style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(R.string.ui_latency_help), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Section(stringResource(R.string.ui_audio_controls)) {
        Text(stringResource(R.string.mobile_pitch, pitch.roundToInt()))
        Slider(pitch, { pitch = it }, valueRange = -24f..24f, steps = 47, enabled = available && loaded,
            onValueChangeFinished = { client.command("settings", JSONObject().put("patch", JSONObject().put("pitch", pitch.roundToInt()))) })
        Text(stringResource(R.string.mobile_gain, gain.roundToInt()))
        Slider(gain, { gain = it }, valueRange = -30f..12f, enabled = available && loaded,
            onValueChangeFinished = { client.command("settings", JSONObject().put("patch", JSONObject().put("out_gain_db", gain))) })
        ToggleRow(stringResource(R.string.ui_input_denoise), settings.optBoolean("I_noise_reduce"), available && loaded && pcControls,
            detail = stringResource(R.string.ui_denoise_help)) {
            client.command("settings", JSONObject().put("patch", JSONObject().put("I_noise_reduce", it)))
        }
    }
    if (!lan) Section(stringResource(R.string.ui_audio_route)) {
        Text(stringResource(R.string.ui_route_source), style = MaterialTheme.typography.bodyMedium)
        if (connected && !pcControls) Text(stringResource(R.string.ui_upgrade_bridge), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.ui_app_input) + ": " + appInput, style = MaterialTheme.typography.bodyMedium)
        ToggleRow(stringResource(R.string.ui_pc_monitor), pcEnabled, available && pcControls, device.ifEmpty { stringResource(R.string.ui_default_output) }) {
            client.command("monitor", JSONObject().put("enabled", it).put("device", device))
        }
        OutlinedButton({ devicePicker = true }, enabled = available && pcControls) { Text(stringResource(R.string.ui_output_device)) }
        HorizontalDivider()
        ToggleRow(stringResource(R.string.mobile_monitor), monitor, connected,
            detail = stringResource(R.string.ui_monitor_help)) {
            MobileSession.legacyMonitoring(it)
        }
    }
    if (devicePicker) {
        val devices = (catalog.optJSONArray("output_devices") ?: JSONArray()).objects()
        PagedPicker(stringResource(R.string.ui_output_device), listOf("" to stringResource(R.string.ui_default_output)) +
            devices.map { it.optString("id") to (it.optString("name") + " · " + it.optString("host")) },
            setOf(device), pageSize, onSelect = {
                device = it
                if (pcEnabled) client.command("monitor", JSONObject().put("enabled", true).put("device", device))
            }, onDismiss = { devicePicker = false })
    }
}

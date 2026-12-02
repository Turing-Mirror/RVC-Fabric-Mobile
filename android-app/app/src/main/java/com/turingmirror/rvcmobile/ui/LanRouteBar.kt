package com.turingmirror.rvcmobile.ui

import android.animation.ValueAnimator
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.turingmirror.rvcmobile.R
import com.turingmirror.rvcmobile.net.*
import com.turingmirror.rvcmobile.service.MobileSession
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

@Composable private fun motionEnabled(): Boolean {
    val resolver = LocalContext.current.contentResolver
    var enabled by remember { mutableStateOf(ValueAnimator.areAnimatorsEnabled()) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { enabled = ValueAnimator.areAnimatorsEnabled() }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return enabled
}

@Composable fun LanRouteBar(voiceName: String, running: Boolean, actions: MobileActions) {
    val client = MobileSession.client
    val snapshot by client.sessionSnapshot.collectAsState()
    val catalog by client.catalog.collectAsState()
    val writable by client.canWrite.collectAsState()
    val pending by client.pending.collectAsState()
    val preparing by MobileSession.preparing.collectAsState()
    val control by client.controlState.collectAsState()
    val interrupted by MobileSession.microphoneInterrupted.collectAsState()
    val injectionAllowed by MobileSession.injectionAvailable.collectAsState()
    val route = LanRoute.from(snapshot.optJSONObject("route") ?: JSONObject())
    var draft by remember { mutableStateOf<LanRoute?>(null) }
    var revision by remember { mutableLongStateOf(0) }
    var editingInput by remember { mutableStateOf(false) }
    val inputs = (catalog.optJSONArray("inputs") ?: JSONArray()).objects()
    val outputs = (catalog.optJSONArray("outputs") ?: JSONArray()).objects()
    val motion = motionEnabled()
    val alpha = remember { Animatable(1f) }
    LaunchedEffect(running, motion) {
        alpha.snapTo(1f)
        if (running && motion) while (true) {
            alpha.animateTo(0.65f, tween(250)); alpha.animateTo(1f, tween(250)); delay(1000)
        }
    }
    LaunchedEffect(writable) { if (!writable) draft = null }
    val inputName = if (route.input.kind == "mobile") {
        if (route.input.id == client.deviceId) stringResource(R.string.lan_phone_microphone)
        else (snapshot.optJSONArray("devices") ?: JSONArray()).objects().find { it.optString("id") == route.input.id }
            ?.optString("name") ?: stringResource(R.string.lan_other_phone)
    } else inputs.find { it.optString("id") == route.input.id }?.optString("name") ?: stringResource(R.string.lan_computer_microphone)
    val outputLabels = listOf("monitor" to R.string.ui_pc_monitor, "computer" to R.string.lan_computer_output,
        "mobileMonitor" to R.string.lan_phone_headphones, "mobileInject" to R.string.ui_app_input)
    val enabledOutputs = route.outputs.filter { it.enabled }.mapNotNull { output ->
        outputLabels.find { it.first == output.kind }?.let { stringResource(it.second) }
    }.distinct()
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(if (writable) R.string.lan_controlling else R.string.lan_view_only), style = MaterialTheme.typography.labelLarge)
                if (writable) TextButton({ client.release() }, enabled = pending.isEmpty()) { Text(stringResource(R.string.lan_release)) }
                else TextButton({ client.acquire(!control.isNull("holder")) }, enabled = pending.isEmpty()) {
                    Text(stringResource(if (control.isNull("holder")) R.string.lan_acquire else R.string.lan_takeover))
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton({ draft = route; revision = snapshot.optLong("revision"); editingInput = true },
                    Modifier.weight(1f), enabled = writable && pending.isEmpty() && !preparing) {
                    Column { Text(stringResource(R.string.lan_input), style = MaterialTheme.typography.labelSmall)
                        Text(inputName, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
                Column(Modifier.weight(1f).graphicsLayer { this.alpha = alpha.value }, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(voiceName, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                }
                TextButton({ draft = route; revision = snapshot.optLong("revision"); editingInput = false },
                    Modifier.weight(1f), enabled = writable && pending.isEmpty() && !preparing) {
                    Column { Text(stringResource(R.string.lan_outputs), style = MaterialTheme.typography.labelSmall)
                        Text(if (enabledOutputs.isEmpty()) stringResource(R.string.lan_output_count, 0) else enabledOutputs.joinToString("\n"),
                            maxLines = 3, overflow = TextOverflow.Ellipsis) }
                }
            }
            if (interrupted) Text(stringResource(R.string.lan_microphone_stopped), style = MaterialTheme.typography.bodySmall)
        }
    }
    val editing = draft
    if (editing != null) RouteSheet(stringResource(if (editingInput) R.string.lan_input else R.string.lan_outputs), { draft = null }, motion) {
        if (editingInput) {
            val choices = listOf(RouteInput() to stringResource(R.string.lan_computer_microphone)) +
                inputs.map { RouteInput("computer", it.optString("id")) to it.optString("name") } +
                (RouteInput("mobile", client.deviceId) to stringResource(R.string.lan_phone_microphone))
            choices.forEach { (input, label) ->
                Row(Modifier.fillMaxWidth().clickable { draft = editing.copy(input = input) }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(editing.input == input, { draft = editing.copy(input = input) }); Text(label)
                }
            }
        } else outputLabels.forEach { (kind, label) ->
            val output = editing.output(kind, client.deviceId) ?: RouteOutput(kind, if (kind.startsWith("mobile")) client.deviceId else "", false, 1f)
            val allowed = kind != "mobileInject" || injectionAllowed
            ToggleRow(stringResource(label), output.enabled, allowed,
                if (!allowed) stringResource(R.string.lan_injection_authorize) else if (output.enabled && !output.available) stringResource(R.string.ui_unavailable) else "") {
                draft = editing.withOutput(output.copy(enabled = it))
            }
            if (output.enabled) {
                if (!kind.startsWith("mobile")) {
                    Text(stringResource(R.string.ui_output_device), style = MaterialTheme.typography.labelLarge)
                    outputs.forEach { device ->
                        val id = device.optString("id")
                        val used = editing.outputs.any { it.kind != kind && !it.kind.startsWith("mobile") && it.enabled && it.id == id }
                        Row(Modifier.fillMaxWidth().clickable(enabled = !used) { draft = editing.withOutput(output.copy(id = id)) }, verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(output.id == id, { draft = editing.withOutput(output.copy(id = id)) }, enabled = !used)
                            Text(device.optString("name"), Modifier.weight(1f))
                        }
                    }
                }
                Text(stringResource(R.string.lan_gain, (output.gain * 100).roundToInt()), style = MaterialTheme.typography.labelMedium)
                Slider(output.gain, { draft = editing.withOutput(output.copy(gain = it)) }, valueRange = 0f..2f, enabled = allowed)
            }
            HorizontalDivider()
        }
        val native = editing.outputs.filter { it.enabled && !it.kind.startsWith("mobile") }
        val valid = native.none { it.id.isEmpty() } && native.map { it.id }.distinct().size == native.size
        Button({ actions.setRoute(editing, revision); draft = null }, Modifier.fillMaxWidth(), enabled = writable && pending.isEmpty() && valid) {
            Text(stringResource(R.string.mobile_save))
        }
    }
}

@Composable private fun RouteSheet(title: String, dismiss: () -> Unit, motion: Boolean, content: @Composable ColumnScope.() -> Unit) {
    Dialog(dismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        val view = LocalView.current
        DisposableEffect(view) {
            (view.parent as? DialogWindowProvider)?.window?.apply { setGravity(Gravity.BOTTOM); setWindowAnimations(0) }
            onDispose { }
        }
        val enter = remember { Animatable(if (motion) 0f else 1f) }
        LaunchedEffect(motion) { if (motion) enter.animateTo(1f, tween(180)) else enter.snapTo(1f) }
        Surface(Modifier.fillMaxWidth().heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.85f).dp)
            .graphicsLayer { alpha = enter.value; translationY = (1f - enter.value) * 24.dp.toPx() }, shape = MaterialTheme.shapes.large) {
            Column(Modifier.navigationBarsPadding().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(title, style = MaterialTheme.typography.titleLarge)
                    TextButton(dismiss) { Text(stringResource(R.string.ui_dismiss)) }
                }
                content()
            }
        }
    }
}

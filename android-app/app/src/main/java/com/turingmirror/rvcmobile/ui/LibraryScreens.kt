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
import kotlinx.coroutines.delay
import org.json.JSONObject
import kotlin.math.roundToInt

@Composable fun ConversionScreen(connected: Boolean, voices: List<JSONObject>, selected: List<String>,
    job: ConversionState, busy: Boolean, file: String, recording: Boolean, recordStarted: Long, pitch: Int,
    onChooseVoices: () -> Unit, onConnect: () -> Unit, actions: MobileActions) {
    if (!connected) {
        ConnectRequired(onConnect)
        return
    }
    var elapsed by remember { mutableLongStateOf(0) }
    var conversionPitch by rememberSaveable { mutableFloatStateOf(pitch.toFloat()) }
    LaunchedEffect(recording, recordStarted) {
        while (recording) {
            elapsed = (System.currentTimeMillis() - recordStarted) / 1000
            delay(1000)
        }
    }
    Section(stringResource(R.string.mobile_conversion)) {
        Text(file.ifEmpty { stringResource(R.string.ui_no_file) })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ actions.chooseFile() }, enabled = !busy && !recording) { Text(stringResource(R.string.mobile_choose)) }
            Button({ actions.record() }, enabled = !busy) { Text(stringResource(if (recording) R.string.mobile_record_stop else R.string.mobile_record)) }
        }
        if (recording) Text(stringResource(R.string.ui_record_time, elapsed / 60, elapsed % 60))
        Text(stringResource(R.string.ui_file_help), style = MaterialTheme.typography.bodySmall)
        if (busy && job.state !in setOf("queued", "running")) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    Section(stringResource(R.string.ui_choose_voices)) {
        val names = selected.mapNotNull { id -> voices.find { it.optString("id") == id }?.optString("name") }
        Text(if (names.isEmpty()) stringResource(R.string.ui_no_voice) else names.joinToString(", "))
        Text(stringResource(R.string.ui_selected_count, selected.size, MobileUiConfig.MAX_COMPARISON_VOICES), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onChooseVoices, enabled = !busy && !recording) { Text(stringResource(R.string.ui_choose_voices)) }
        Text(stringResource(R.string.mobile_pitch, conversionPitch.roundToInt()))
        Slider(conversionPitch, { conversionPitch = it }, valueRange = -24f..24f, steps = 47, enabled = !busy && !recording)
        Button({ actions.convert(selected, conversionPitch.roundToInt()) }, Modifier.fillMaxWidth(),
            enabled = !busy && !recording && file.isNotEmpty() && selected.isNotEmpty()) { Text(stringResource(R.string.mobile_convert)) }
    }
    Section(stringResource(R.string.ui_results)) {
        val label = when (job.state) {
            "queued", "running" -> R.string.mobile_job_running
            "done" -> R.string.mobile_job_done
            "cancelled" -> R.string.mobile_job_cancelled
            "error" -> R.string.mobile_operation_error
            else -> R.string.mobile_job_waiting
        }
        Text(stringResource(R.string.mobile_job, stringResource(label), (job.progress * 100).toInt()))
        if (job.state in setOf("queued", "running")) {
            LinearProgressIndicator(progress = { job.progress }, modifier = Modifier.fillMaxWidth())
            TextButton({ actions.cancelConversion() }) { Text(stringResource(R.string.mobile_cancel)) }
        } else if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (job.original.isNotEmpty()) OutlinedButton({ actions.play(job.original) }, enabled = !busy) { Text(stringResource(R.string.mobile_original)) }
        job.results.forEach { result ->
            HorizontalDivider()
            Text(result.name, style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton({ actions.play(result.file) }, enabled = !busy) { Text(stringResource(R.string.mobile_listen)) }
                TextButton({ actions.share(result.file) }, enabled = !busy) { Text(stringResource(R.string.mobile_share)) }
                TextButton({ actions.save(result.file) }, enabled = !busy) { Text(stringResource(R.string.mobile_save)) }
            }
        }
        if (job.original.isNotEmpty() || job.results.isNotEmpty()) TextButton({ actions.stopPlayback() }) { Text(stringResource(R.string.mobile_stop)) }
    }
}

@Composable fun ClipsScreen(connected: Boolean, clips: List<JSONObject>, tracks: List<JSONObject>, pageSize: Int, onConnect: () -> Unit) {
    if (!connected) { ConnectRequired(onConnect); return }
    val client = MobileSession.client
    val writable by client.canWrite.collectAsState()
    val pending by client.pending.collectAsState()
    val enabled = writable && pending.isEmpty()
    var query by rememberSaveable { mutableStateOf("") }
    var page by rememberSaveable { mutableIntStateOf(0) }
    var trackPage by rememberSaveable { mutableIntStateOf(0) }
    val filtered = clips.filter { it.optString("name").contains(query, true) }
    val slice = pageSlice(filtered, page, pageSize)
    val active = pageSlice(tracks, trackPage, pageSize)
    LaunchedEffect(query, pageSize) { page = 0 }
    Section(stringResource(R.string.mobile_clips)) {
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.ui_search)) }, singleLine = true)
        if (slice.total == 0) Text(stringResource(R.string.ui_empty))
        slice.items.forEach { clip ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(clip.optString("name"), Modifier.weight(1f).padding(vertical = 14.dp))
                TextButton({ client.command("play", JSONObject().put("id", clip.optString("id"))) }, enabled = enabled) { Text(stringResource(R.string.ui_play)) }
            }
            HorizontalDivider()
        }
        PageControls(slice.index, slice.pages, slice.total) { page = it }
    }
    Section(stringResource(R.string.ui_playing)) {
        if (tracks.isEmpty()) Text(stringResource(R.string.ui_empty))
        active.items.forEach { track ->
            val id = track.optString("id")
            Text(clips.find { it.optString("id") == id }?.optString("name") ?: stringResource(R.string.mobile_clips), style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton({ client.command("clip", JSONObject().put("id", id).put("action", "pause").put("value", !track.optBoolean("paused"))) }, enabled = enabled) {
                    Text(stringResource(if (track.optBoolean("paused")) R.string.ui_resume else R.string.mobile_pause))
                }
                TextButton({ client.command("clip", JSONObject().put("id", id).put("action", "stop")) }, enabled = enabled) { Text(stringResource(R.string.mobile_stop)) }
            }
            ToggleRow(stringResource(R.string.mobile_loop), track.optBoolean("loop"), enabled) {
                client.command("clip", JSONObject().put("id", id).put("action", "loop").put("value", it))
            }
            var gain by remember(id) { mutableFloatStateOf(track.optDouble("gain", 1.0).toFloat()) }
            LaunchedEffect(track.optDouble("gain")) { gain = track.optDouble("gain", 1.0).toFloat() }
            Slider(gain, { gain = it }, valueRange = 0f..2f, enabled = enabled, onValueChangeFinished = {
                client.command("clip", JSONObject().put("id", id).put("action", "gain").put("value", gain))
            })
            HorizontalDivider()
        }
        if (active.pages > 1) PageControls(active.index, active.pages, active.total) { trackPage = it }
        if (tracks.isNotEmpty()) OutlinedButton({ client.command("clip", JSONObject().put("action", "stop_all")) }, enabled = enabled) { Text(stringResource(R.string.mobile_stop_all)) }
    }
}

@Composable private fun ConnectRequired(onConnect: () -> Unit) {
    Section(stringResource(R.string.ui_connection)) {
        Text(stringResource(R.string.ui_connect_required))
        Button(onConnect) { Text(stringResource(R.string.action_connect)) }
    }
}

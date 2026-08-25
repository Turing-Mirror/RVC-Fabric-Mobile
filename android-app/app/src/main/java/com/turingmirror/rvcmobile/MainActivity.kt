package com.turingmirror.rvcmobile

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.turingmirror.rvcmobile.audio.AudioEngine
import com.turingmirror.rvcmobile.net.BridgeClient
import com.turingmirror.rvcmobile.net.ConnState
import com.turingmirror.rvcmobile.ui.RvcTheme

class MainActivity : ComponentActivity() {

    private lateinit var client: BridgeClient
    private lateinit var audio: AudioEngine

    private val micPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (!granted) client.fail(getString(R.string.error_permission_microphone)) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        audio = AudioEngine()
        client = BridgeClient { pcm -> audio.enqueueForPlayback(pcm) }
        setContent { App() }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun App() {
        val state by client.state.collectAsState()
        val voices by client.voices.collectAsState()
        val status by client.status.collectAsState()
        val errorMsg by client.errorMsg.collectAsState()
        var host by remember { mutableStateOf("") }
        var token by remember { mutableStateOf("") }
        var selectedVoice by remember { mutableStateOf("passthrough") }

        RvcTheme {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
                    StateBanner(state)

                    errorMsg?.let {
                        Card(
                            shape = MaterialTheme.shapes.medium,
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            Text(it, Modifier.padding(14.dp))
                        }
                    }

                    if (state == ConnState.IDLE || state == ConnState.ERROR) {
                        GroupCard {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                OutlinedTextField(
                                    value = host,
                                    onValueChange = { host = it },
                                    label = { Text(stringResource(R.string.server_address_label)) },
                                    placeholder = { Text(stringResource(R.string.server_address_hint)) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedTextField(
                                    value = token,
                                    onValueChange = { token = it.uppercase() },
                                    label = { Text(stringResource(R.string.pairing_code_label)) },
                                    placeholder = { Text(stringResource(R.string.pairing_code_hint)) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                        Button(
                            onClick = {
                                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO)
                                    != PackageManager.PERMISSION_GRANTED
                                ) {
                                    micPermission.launch(Manifest.permission.RECORD_AUDIO)
                                }
                                audio.startPlayback()
                                audio.startCapture { frame -> client.sendMicFrame(frame) }
                                client.connect(host.trim(), token.trim())
                            },
                            enabled = host.isNotBlank() && token.isNotBlank(),
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(stringResource(R.string.action_connect)) }
                    } else {
                        Button(onClick = {
                            client.disconnect()
                            audio.stop()
                        }, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.action_disconnect))
                        }

                        if (voices.isNotEmpty()) {
                            GroupCard {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text(stringResource(R.string.voice_title), style = MaterialTheme.typography.titleMedium)
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.horizontalScroll(rememberScrollState())
                                    ) {
                                        voices.forEach { (id, name) ->
                                            FilterChip(
                                                selected = selectedVoice == id,
                                                onClick = {
                                                    selectedVoice = id
                                                    client.setVoice(id)
                                                },
                                                label = { Text(name) }
                                            )
                                        }
                                    }
                                    Text(
                                        stringResource(R.string.latency_title) + "：" +
                                            "处理 ${"%.1f".format(status.procMs)} ms，缓冲 ${"%.1f".format(status.ringMs)} ms",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        when (state) {
                            ConnState.RUNNING -> Button(
                                onClick = { client.stop() },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(stringResource(R.string.action_stop)) }
                            else -> Button(
                                onClick = { client.start() },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(stringResource(R.string.action_start)) }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun GroupCard(content: @Composable ColumnScope.() -> Unit) {
        Card(
            shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(Modifier.padding(14.dp), content = content)
        }
    }

    @Composable
    private fun StateBanner(state: ConnState) {
        val text = when (state) {
            ConnState.IDLE -> stringResource(R.string.state_idle)
            ConnState.CONNECTING -> stringResource(R.string.state_connecting)
            ConnState.CONNECTED -> stringResource(R.string.state_connected)
            ConnState.RUNNING -> stringResource(R.string.state_running)
            ConnState.ERROR -> stringResource(R.string.error_disconnected)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (state == ConnState.CONNECTING) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
            }
            Text(text, style = MaterialTheme.typography.titleMedium)
        }
    }
}

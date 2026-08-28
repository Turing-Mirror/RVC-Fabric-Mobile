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

    // notifyError，不是 fail —— fail 是 BridgeClient 的私有方法，Kotlin 的
    // private 只在类内可见，从这个文件调它根本编译不过。notifyError 就是为此
    // 留的公开入口，调用点一直写错了名字。
    private val micPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (!granted) client.notifyError(R.string.error_permission_microphone) }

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
                            Text(stringResource(it), Modifier.padding(14.dp))
                        }
                    }

                    if (state == ConnState.IDLE || state == ConnState.ERROR) {
                        GroupCard {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                // 这张卡原来没有标题，而下面「音色」那张有 ——
                                // connection_title 在语言包里躺着没人取。
                                Text(
                                    stringResource(R.string.connection_title),
                                    style = MaterialTheme.typography.titleMedium
                                )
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
                                        // 整句连同标点都进语言包：原来这里是
                                        // 「标题 + 全角冒号 + 写死的中文」，
                                        // 英文法文界面上也带着中文冒号。
                                        stringResource(
                                            R.string.latency_detail,
                                            stringResource(R.string.latency_title),
                                            "%.1f".format(status.procMs),
                                            "%.1f".format(status.ringMs)
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    // 服务端一直在报 underruns，界面上从来不说。
                                    // 声音一顿一顿的时候，用户只能猜是自己网不好
                                    // 还是软件坏了 —— status_underrun 这句话就是
                                    // 为这一刻写的，只是没人取过它。
                                    if (status.underruns > 0) {
                                        Text(
                                            stringResource(R.string.status_underrun),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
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
            // 不能借用「连接已断开」：配对码错、麦克风没授权也会走到 ERROR，
            // 那时候横幅说「已断开」和下面卡片里的真实原因是矛盾的。
            ConnState.ERROR -> stringResource(R.string.state_error)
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

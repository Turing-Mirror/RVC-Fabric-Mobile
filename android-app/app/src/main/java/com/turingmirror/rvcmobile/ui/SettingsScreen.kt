package com.turingmirror.rvcmobile.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.turingmirror.rvcmobile.R
import com.turingmirror.rvcmobile.service.MobileSession
import com.turingmirror.rvcmobile.vm.ModuleProvider

@Composable fun SettingsScreen(prefs: SharedPreferences, apps: List<TargetApp>, access: AccessCheck, checking: Boolean,
    pageSize: Int, onPageSize: (Int) -> Unit, languageEnabled: Boolean, actions: MobileActions) {
    val context = LocalContext.current
    var root by remember { mutableStateOf(prefs.getBoolean("inject", false)) }
    var shizuku by remember { mutableStateOf(prefs.getBoolean("shizuku", false)) }
    var targets by remember { mutableStateOf(prefs.getString("targets", ModuleProvider.DEFAULT_TARGETS).orEmpty().split(',').filter { it.isNotBlank() }.toSet()) }
    var targetPicker by rememberSaveable { mutableStateOf(false) }
    var languagePicker by rememberSaveable { mutableStateOf(false) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var manual by remember { mutableStateOf(targets.joinToString(",")) }
    fun route(newRoot: Boolean, newShizuku: Boolean) {
        root = newRoot; shizuku = newShizuku
        prefs.edit().putBoolean("inject", root).putBoolean("shizuku", shizuku).apply()
        if (MobileSession.active) MobileSession.useShizuku(context.applicationContext, shizuku)
    }
    fun storeTargets(value: Set<String>) {
        targets = value; manual = value.joinToString(",")
        prefs.edit().putString("targets", manual).apply()
    }
    Section(stringResource(R.string.ui_app_input)) {
        SelectRow(stringResource(R.string.ui_off), !root && !shizuku, { route(false, false) })
        SelectRow(stringResource(R.string.mobile_root), root, { route(true, false) })
        SelectRow(stringResource(R.string.mobile_shizuku), shizuku, { route(false, true) })
        if (root) Text(stringResource(R.string.mobile_root_help), style = MaterialTheme.typography.bodySmall)
        if (shizuku) Text(stringResource(R.string.mobile_shizuku_help), style = MaterialTheme.typography.bodySmall)
        if (root) {
            Text(stringResource(R.string.ui_target_count, targets.size))
            OutlinedButton({ targetPicker = true }) { Text(stringResource(R.string.ui_choose_apps)) }
        }
    }
    Section(stringResource(R.string.ui_access_status)) {
        val unknown = stringResource(R.string.ui_not_checked)
        val yes = stringResource(R.string.ui_available)
        val no = stringResource(R.string.ui_unavailable)
        Text("Root: " + if (!access.checked) unknown else if (access.root) yes else no)
        Text("LSPosed: " + if (!access.checked) unknown else if (access.framework) yes else no)
        Text("Shizuku: " + if (!access.checked) unknown else if (access.shizukuGranted) stringResource(R.string.ui_authorized) else if (access.shizuku) yes else no)
        Text(stringResource(R.string.ui_scope_help), style = MaterialTheme.typography.bodySmall)
        Button({ actions.checkAccess() }, enabled = !checking) { Text(stringResource(R.string.ui_check_access)) }
        if (checking) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    Section(stringResource(R.string.ui_preferences)) {
        Text(stringResource(R.string.ui_page_size))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MobileUiConfig.pageSizes.forEach { size -> FilterChip(pageSize == size, { onPageSize(size) }, label = { Text(size.toString()) }) }
        }
        val language = prefs.getString("language", "").orEmpty()
        Text(stringResource(R.string.ui_language) + ": " + (MobileUiConfig.languages.find { it.first == language }?.second?.takeIf { it.isNotEmpty() }
            ?: stringResource(R.string.ui_system_language)))
        OutlinedButton({ languagePicker = true }, enabled = languageEnabled) { Text(stringResource(R.string.ui_language)) }
    }
    Section(stringResource(R.string.ui_advanced)) {
        TextButton({ advanced = !advanced }) { Text(stringResource(if (advanced) R.string.ui_hide_details else R.string.ui_show_details)) }
        if (advanced) {
            OutlinedTextField(manual, { manual = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.mobile_targets)) })
            OutlinedButton({ storeTargets(manual.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()) }) { Text(stringResource(R.string.mobile_save)) }
        }
    }
    if (targetPicker) {
        val choices = (apps + targets.filter { id -> apps.none { it.id == id } }.map { TargetApp(it, it) }).sortedBy { it.name.lowercase() }
        PagedPicker(stringResource(R.string.ui_choose_apps), choices.map { it.id to (it.name + if (it.name != it.id) "\n" + it.id else "") }, targets, pageSize,
            onSelect = { storeTargets(if (it in targets) targets - it else targets + it) }, onDismiss = { targetPicker = false }, multi = true)
    }
    if (languagePicker) PagedPicker(stringResource(R.string.ui_language), MobileUiConfig.languages.map {
        it.first to it.second.ifEmpty { stringResource(R.string.ui_system_language) }
    }, setOf(prefs.getString("language", "").orEmpty()), pageSize,
        onSelect = { actions.setLanguage(it) }, onDismiss = { languagePicker = false })
}

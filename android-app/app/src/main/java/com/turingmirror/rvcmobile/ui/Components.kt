package com.turingmirror.rvcmobile.ui

import android.view.WindowManager
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import com.turingmirror.rvcmobile.R

@Composable fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable fun PageControls(index: Int, pages: Int, total: Int, onPage: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(R.string.ui_page_summary, index + 1, pages, total), style = MaterialTheme.typography.labelMedium)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
        val visiblePages = if (maxWidth < 360.dp) 3 else 5
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            IconButton(onClick = { onPage(index - 1) }, enabled = index > 0) {
                Icon(painterResource(android.R.drawable.ic_media_previous), stringResource(R.string.ui_previous))
            }
            pageWindow(index, pages, visiblePages).forEach { page ->
                TextButton(onClick = { onPage(page) }, modifier = Modifier.size(48.dp),
                    contentPadding = PaddingValues(4.dp),
                    colors = ButtonDefaults.textButtonColors(containerColor = if (page == index)
                        MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)) {
                    Text((page + 1).toString())
                }
            }
            IconButton(onClick = { onPage(index + 1) }, enabled = index < pages - 1) {
                Icon(painterResource(android.R.drawable.ic_media_next), stringResource(R.string.ui_next))
            }
        }
        }
    }
}

@Composable fun ToggleRow(label: String, checked: Boolean, enabled: Boolean = true, detail: String = "", onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onChange, enabled = enabled, modifier = Modifier.semantics { contentDescription = label })
    }
}

@Composable fun SelectRow(label: String, selected: Boolean, onClick: () -> Unit, supporting: String = "", trailing: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = null)
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (supporting.isNotEmpty()) Text(supporting, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        trailing?.invoke()
    }
}

@Composable fun PagedPicker(
    title: String, items: List<Pair<String, String>>, selected: Set<String>, pageSize: Int,
    onSelect: (String) -> Unit, onDismiss: () -> Unit, multi: Boolean = false,
    favorites: Set<String>? = null, recent: List<String> = emptyList(), onFavorite: ((String) -> Unit)? = null,
    selectionLimit: Int? = null
) {
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableIntStateOf(0) }
    var page by rememberSaveable { mutableIntStateOf(0) }
    val filtered = items.filter { (it.second.contains(query, true) || it.first.contains(query, true)) &&
        (filter == 0 || filter == 1 && it.first in favorites.orEmpty() || filter == 2 && it.first in recent) }
        .let { list -> if (filter == 2) list.sortedBy { recent.indexOf(it.first) } else list }
    val slice = pageSlice(filtered, page, pageSize)
    val listScroll = rememberScrollState()
    LaunchedEffect(slice.index, query, filter) { listScroll.scrollTo(0) }
    LaunchedEffect(query, filter, pageSize) { page = 0 }
    val manager = LocalContext.current.getSystemService(WindowManager::class.java)
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val viewportHeight = if (Build.VERSION.SDK_INT >= 30) {
        val metrics = manager.currentWindowMetrics
        val bars = metrics.windowInsets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
        with(density) { (metrics.bounds.height() - bars.top - bars.bottom).toDp() }
    } else configuration.screenHeightDp.dp
    Dialog(onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = true)) {
        Surface(Modifier.fillMaxWidth().height(viewportHeight), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().imePadding().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onDismiss) { Text(stringResource(R.string.ui_done)) }
                }
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.ui_search)) }, singleLine = true)
                if (favorites != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(R.string.ui_all, R.string.ui_favorites, R.string.ui_recent).forEachIndexed { index, label ->
                        FilterChip(filter == index, { filter = index }, label = { Text(stringResource(label)) })
                    }
                }
                if (multi) Text(if (selectionLimit == null) stringResource(R.string.ui_selected_total, selected.size)
                    else stringResource(R.string.ui_selected_count, selected.size, selectionLimit))
                Column(Modifier.weight(1f).verticalScroll(listScroll)) {
                    if (slice.total == 0) Text(stringResource(R.string.ui_empty), Modifier.padding(vertical = 24.dp))
                    slice.items.forEach { (id, name) ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable {
                            onSelect(id); if (!multi) onDismiss()
                        }, verticalAlignment = Alignment.CenterVertically) {
                            if (multi) Checkbox(id in selected, onCheckedChange = null) else RadioButton(id in selected, onClick = null)
                            Text(name, Modifier.weight(1f).padding(horizontal = 10.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (onFavorite != null) IconButton({ onFavorite(id) }) {
                                Icon(painterResource(if (id in favorites.orEmpty()) android.R.drawable.btn_star_big_on else android.R.drawable.btn_star_big_off),
                                    stringResource(if (id in favorites.orEmpty()) R.string.ui_unfavorite else R.string.ui_favorite),
                                    tint = if (id in favorites.orEmpty()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .35f))
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
                PageControls(slice.index, slice.pages, slice.total) { page = it }
            }
        }
    }
}

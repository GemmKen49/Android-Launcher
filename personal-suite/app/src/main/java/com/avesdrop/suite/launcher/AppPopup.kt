package com.avesdrop.suite.launcher

import android.app.usage.StorageStatsManager
import android.content.Context
import android.net.Uri
import android.os.Process
import android.os.storage.StorageManager
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.activity.ComponentActivity
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.LifecycleEventObserver
import com.avesdrop.suite.core.design.findActivity
import com.avesdrop.suite.core.apps.AppIcon
import com.avesdrop.suite.core.apps.AppOverrides
import com.avesdrop.suite.core.apps.LauncherItem
import com.avesdrop.suite.core.apps.openAppInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class AppSizes(val app: Long, val data: Long, val cache: Long)

/** Null when Android won't say (no usage access, or the app has just gone). */
private fun loadSizes(context: Context, packageName: String): AppSizes? = runCatching {
    val stats = context.getSystemService(StorageStatsManager::class.java)
        .queryStatsForPackage(StorageManager.UUID_DEFAULT, packageName, Process.myUserHandle())
    // Android counts the cache as part of the data; show them apart so the three add up.
    AppSizes(stats.appBytes, (stats.dataBytes - stats.cacheBytes).coerceAtLeast(0L), stats.cacheBytes)
}.getOrNull()

/**
 * What holding an app shows: a pop-up over a darkened screen with its sizes and what can be done with it.
 * [onHide] is null where hiding isn't offered. [item] is null while the pop-up is closed; this stays composed so
 * the image picker's answer is received.
 */
@Composable
internal fun AppPopup(item: LauncherItem?, onHide: (() -> Unit)?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pickingFor by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val key = pickingFor
        pickingFor = null
        if (uri != null && key != null) {
            scope.launch {
                val saved = withContext(Dispatchers.IO) { runCatching { AppOverrides.setIcon(context, key, uri) } }
                if (saved.isFailure) Toast.makeText(context, "That image can't be used", Toast.LENGTH_SHORT).show()
            }
        }
    }
    if (item == null) return

    var renaming by remember(item.key) { mutableStateOf(false) }
    // Read the sizes again after coming back from system settings.
    var resumed by remember { mutableIntStateOf(0) }
    val activity = remember(context) { context.findActivity() as? ComponentActivity }
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) resumed++ }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }
    val packageName = (item as? LauncherItem.Installed)?.component?.packageName

    Dialog(onDismissRequest = onDismiss) { // a dialog window darkens what is behind it
        Surface(shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                AppIcon(item, size = 72.dp)
                Spacer(Modifier.height(10.dp))
                Text(item.label, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                if (packageName != null) {
                    SelectionContainer {
                        Text(
                            text = packageName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider()
                    Sizes(packageName, resumed)
                }
                Spacer(Modifier.height(8.dp))
                HorizontalDivider()
                PopupAction("Edit icon") {
                    pickingFor = item.key
                    picker.launch(arrayOf("image/*"))
                }
                if (item.iconStamp != 0L) PopupAction("Reset icon") { AppOverrides.clearIcon(context, item.key) }
                PopupAction("Edit name") { renaming = true }
                if (item is LauncherItem.Installed) {
                    PopupAction("App info") {
                        onDismiss()
                        context.openAppInfo(item)
                    }
                }
                if (onHide != null) {
                    PopupAction("Hide from drawer") {
                        onDismiss()
                        onHide()
                    }
                }
            }
        }
    }

    if (renaming) {
        var name by remember { mutableStateOf(item.label) }
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text("App name") },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    supportingText = { Text("Leave empty to use \"${item.originalLabel}\"") },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    AppOverrides.setName(context, item.key, if (name.trim() == item.originalLabel) "" else name)
                    renaming = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renaming = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Sizes(packageName: String, resumed: Int) {
    val context = LocalContext.current
    val allowed = remember(resumed) { hasUsageAccess(context) }
    if (!allowed) {
        Column(Modifier.padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Storage sizes need Usage access.", style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { context.openUsageAccessSettings() }) { Text("Allow") }
        }
        return
    }
    // Pair: which package was read, and what came back.
    val read by produceState<Pair<String, AppSizes?>?>(null, packageName, resumed) {
        value = packageName to withContext(Dispatchers.IO) { loadSizes(context, packageName) }
    }
    val current = read?.takeIf { it.first == packageName }
    val sizes = current?.second

    fun text(bytes: Long?): String = when {
        current == null -> "…"
        bytes == null -> "Unknown"
        else -> Formatter.formatFileSize(context, bytes)
    }
    Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SizeRow("App", text(sizes?.app))
        SizeRow("App data", text(sizes?.data))
        SizeRow("Cache", text(sizes?.cache))
        SizeRow("Total", text(sizes?.let { it.app + it.data + it.cache }))
    }
}

@Composable
private fun SizeRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun PopupAction(label: String, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) { Text(label) }
}

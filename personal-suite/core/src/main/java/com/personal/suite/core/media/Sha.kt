package com.personal.suite.core.media

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/** SHA-256 of [file] as lowercase hex. Runs on the IO dispatcher and stops promptly when cancelled. */
suspend fun sha256Hex(file: File): String = withContext(Dispatchers.IO) {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(256 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
            ensureActive()
        }
    }
    digest.digest().joinToString("") { "%02x".format(it) }
}

/** A "SHA-256" line for [file]: a Calculate button first (big files take a while), then the selectable hash. */
@Composable
fun ShaRow(file: File, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    var hash by remember(file.path) { mutableStateOf<String?>(null) }
    var running by remember(file.path) { mutableStateOf(false) }
    var failed by remember(file.path) { mutableStateOf(false) }

    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "SHA-256",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(128.dp),
        )
        val value = hash
        when {
            value != null -> SelectionContainer(Modifier.weight(1f)) {
                Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
            }
            running -> Text("Calculating…", Modifier.weight(1f))
            else -> TextButton(
                onClick = {
                    scope.launch {
                        running = true
                        failed = false
                        val result = runCatching { sha256Hex(file) }
                        hash = result.getOrNull()
                        failed = result.isFailure
                        running = false
                    }
                },
            ) { Text(if (failed) "Failed, try again" else "Calculate") }
        }
    }
}

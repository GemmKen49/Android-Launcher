package com.avesdrop.suite.feature.files

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

// Passwords are kept in `remember` only, never in saved instance state, so they are not written to storage.

@Composable
internal fun PasswordField(value: String, label: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        label = { Text(label) },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
    )
}

/** Asks for the password of an archive that is being opened. */
@Composable
internal fun PasswordDialog(wrong: Boolean, onSubmit: (CharArray) -> Unit, onDismiss: () -> Unit) {
    var password by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (wrong) Text("Wrong password", color = MaterialTheme.colorScheme.error)
                PasswordField(password, "Password") { password = it }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSubmit(password.toCharArray()) }, enabled = password.isNotEmpty()) { Text("Unlock") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Packs [sources] into a new archive in [folder]. */
@Composable
internal fun CreateArchiveDialog(sources: List<File>, folder: File, onDone: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var name by remember {
        val single = sources.singleOrNull()
        mutableStateOf(
            when {
                single == null -> folder.name.takeIf { it.isNotEmpty() && it != "0" } ?: "archive"
                single.isDirectory -> single.name
                else -> single.nameWithoutExtension.ifEmpty { "archive" }
            },
        )
    }
    var output by remember { mutableStateOf(ArchiveOutput.Zip) }
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val valid = name.isNotBlank() && '/' !in name && (!output.canEncrypt || password == confirm)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Archive ${sources.size} item(s)") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, label = { Text("Name") })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ArchiveOutput.entries.forEach { option ->
                        FilterChip(selected = output == option, onClick = { output = option }, label = { Text(option.label) })
                    }
                }
                if (output.canEncrypt) {
                    PasswordField(password, "Password (optional)") { password = it }
                    if (password.isNotEmpty()) {
                        PasswordField(confirm, "Repeat password") { confirm = it }
                        Text("File names stay visible without the password.", style = MaterialTheme.typography.bodySmall)
                    }
                } else {
                    Text("${output.label} can't have a password.", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val key = password.takeIf { output.canEncrypt && it.isNotEmpty() }?.toCharArray()
                    ArchiveJobs.create(context, sources, uniqueArchive(folder, name.trim(), output.suffix), output, key)
                    onDone()
                },
                enabled = valid,
            ) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * Adds a password to [file], or removes it from an encrypted one, by writing a new archive beside it.
 * 7z stays 7z; every other kind becomes a ZIP.
 */
@Composable
internal fun EncryptArchiveDialog(file: File, onDone: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val type = ArchiveType.of(file.name)
    // null = still looking.
    val encrypted by produceState<Boolean?>(null, file) {
        value = withContext(Dispatchers.IO) {
            if (type != ArchiveType.Zip && type != ArchiveType.SevenZ && type != ArchiveType.Rar) {
                false
            } else {
                try {
                    ArchiveEngine.list(file).encrypted
                } catch (e: PasswordException) {
                    true
                } catch (e: Exception) {
                    false // a damaged archive fails with a message when the job runs
                }
            }
        }
    }
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val output = if (type == ArchiveType.SevenZ) ArchiveOutput.SevenZ else ArchiveOutput.Zip
    val removing = encrypted == true
    val suffix = if (removing) " (unlocked)" else " (locked)"
    val target = uniqueArchive(file.parentFile ?: file, ArchiveType.baseName(file.name) + suffix, output.suffix)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (removing) "Remove password" else "Add password") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (encrypted == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    PasswordField(password, if (removing) "Current password" else "New password") { password = it }
                    if (!removing) PasswordField(confirm, "Repeat password") { confirm = it }
                    Text("Saves a new file:", style = MaterialTheme.typography.bodySmall)
                    Text(target.name, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        if (removing) "The original is kept."
                        else "The original is kept without a password. File names stay visible.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val key = password.toCharArray()
                    ArchiveJobs.repack(
                        context, file, key.takeIf { removing }, target, output, key.takeIf { !removing },
                    )
                    onDone()
                },
                enabled = encrypted != null && password.isNotEmpty() && (removing || password == confirm),
            ) { Text(if (removing) "Remove" else "Encrypt") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Shown over whichever screen is in front while an archive job runs. */
@Composable
internal fun ArchiveProgressDialog() {
    val progress by ArchiveJobs.progress.collectAsState()
    val current = progress ?: return
    AlertDialog(
        onDismissRequest = {},
        title = { Text(current.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(current.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (current.total > 0) {
                    LinearProgressIndicator(
                        progress = { current.done.toFloat() / current.total },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("${current.done} of ${current.total}", style = MaterialTheme.typography.bodySmall)
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = { TextButton(onClick = { ArchiveJobs.cancel() }) { Text("Cancel") } },
    )
}

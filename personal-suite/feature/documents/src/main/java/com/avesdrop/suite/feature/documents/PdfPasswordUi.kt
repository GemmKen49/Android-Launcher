package com.avesdrop.suite.feature.documents

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
private fun PasswordInput(value: String, label: String, onChange: (String) -> Unit, onDone: () -> Unit = {}) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        label = { Text(label) },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
    )
}

/** Shown in place of a locked document. */
@Composable
internal fun LockedPdf(wrong: Boolean, onSubmit: (String) -> Unit, modifier: Modifier = Modifier) {
    var password by remember { mutableStateOf("") }
    val submit = { if (password.isNotEmpty()) onSubmit(password) }
    Column(
        modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("This PDF is password-protected", style = MaterialTheme.typography.titleMedium)
        if (wrong) Text("Wrong password", color = MaterialTheme.colorScheme.error)
        PasswordInput(password, "Password", { password = it }, submit)
        Button(onClick = submit, enabled = password.isNotEmpty()) { Text("Open") }
    }
}

/** [locked]: offers an unlocked copy; otherwise asks for the new password of a protected copy. */
@Composable
internal fun PdfCopyDialog(locked: Boolean, onSave: (newPassword: String?) -> Unit, onDismiss: () -> Unit) {
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (locked) "Save an unlocked copy" else "Protect with a password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (locked) {
                    Text("The copy opens without a password. The original stays protected.")
                } else {
                    PasswordInput(password, "New password", { password = it })
                    PasswordInput(confirm, "Repeat password", { confirm = it })
                    Text(
                        "Saves a copy with AES-256. The original is kept without a password.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(password.takeUnless { locked }) },
                enabled = locked || password.isNotEmpty() && password == confirm,
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

package com.avesdrop.suite.feature.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** Asks for the file name and format of an export. */
@Composable
internal fun ExportDialog(
    title: String,
    info: String,
    name: String,
    onName: (String) -> Unit,
    formats: List<FormatChoice>,
    selected: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: @Composable () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (info.isNotEmpty()) Text(info, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = name,
                    onValueChange = onName,
                    label = { Text("File name") },
                    placeholder = { Text("Blank for the usual name") },
                    suffix = { Text(".${formats[selected].extension}") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                formats.forEachIndexed { index, format ->
                    Row(
                        Modifier.fillMaxWidth()
                            .selectable(selected = index == selected, role = Role.RadioButton) { onSelect(index) }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(selected = index == selected, onClick = null)
                        Column {
                            Text(format.label)
                            if (format.note.isNotEmpty()) {
                                Text(format.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = confirmButton,
        dismissButton = dismissButton,
    )
}

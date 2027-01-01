package com.avesdrop.suite.feature.documents

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.avesdrop.suite.core.design.IconAction
import com.avesdrop.suite.core.opened.OpenedActivity
import java.io.File
import com.avesdrop.suite.core.R as CoreR

/** PDFs sent from another app: just the reader, in a temporary window. */
class OpenedPdfActivity : OpenedActivity() {

    @Composable
    override fun Content(files: List<File>, temporary: Boolean, close: () -> Unit) {
        var index by remember { mutableIntStateOf(0) }
        val file = files[index]
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconAction(CoreR.drawable.ic_s_close, "Close", onClick = close)
                Text(
                    file.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                )
                if (files.size > 1) {
                    IconAction(CoreR.drawable.ic_s_prev, "Previous document", enabled = index > 0) { index-- }
                    Text("${index + 1}/${files.size}", style = MaterialTheme.typography.labelMedium)
                    IconAction(CoreR.drawable.ic_s_next, "Next document", enabled = index < files.lastIndex) { index++ }
                }
            }
            key(file.path) {
                PdfViewer(file = file, startPage = 0, onPageChanged = {}, modifier = Modifier.weight(1f))
            }
        }
    }
}

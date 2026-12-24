@file:OptIn(ExperimentalMaterial3Api::class)

package com.avesdrop.suite.core.design

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Pull down from the top to run [onReload]. The content needs something scrollable for the pull to register. */
@Composable
fun PullToReload(onReload: suspend () -> Unit, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    PullToRefreshBox(
        isRefreshing = busy,
        onRefresh = {
            if (!busy) {
                busy = true
                scope.launch {
                    try {
                        onReload()
                        delay(400) // long enough to be seen, and for the spinner to settle
                    } finally {
                        busy = false
                    }
                }
            }
        },
        modifier = modifier,
        content = content,
    )
}

/** A centred "nothing here" message that can still be pulled down. */
@Composable
fun EmptyMessage(text: String, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.Center) { Text(text) }
}

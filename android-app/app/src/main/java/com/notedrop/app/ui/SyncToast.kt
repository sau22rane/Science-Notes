package com.notedrop.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.unit.dp
import com.notedrop.app.sync.SyncEvents
import kotlinx.coroutines.delay

/** A small pill at the bottom of the screen for "Saved" messages. */
@Composable
fun SyncToast(modifier: Modifier = Modifier) {
    var msg by remember { mutableStateOf<String?>(null) }
    var shown by remember { mutableStateOf(false) }
    var stamp by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { SyncEvents.messages.collect { msg = it; shown = true; stamp++ } }
    LaunchedEffect(stamp) {
        if (stamp == 0) return@LaunchedEffect
        // Interim "sending…" stays until the result replaces it (or 8 s pass).
        delay(if (msg?.endsWith("…") == true) 8000 else 2600)
        shown = false
    }
    AnimatedVisibility(shown, modifier.navigationBarsPadding().padding(bottom = 20.dp),
        enter = fadeIn() + slideInVertically { it / 2 }, exit = fadeOut() + slideOutVertically { it / 2 }) {
        val m = msg ?: ""
        val icon = when {
            "Saved to vault" in m || "sent to Mac" in m -> Icons.Outlined.CloudDone
            "sending" in m -> Icons.Outlined.CloudUpload
            "not found" in m || "failed" in m || "refused" in m || "Couldn" in m -> Icons.Outlined.CloudOff
            else -> Icons.Outlined.Save
        }
        Row(
            Modifier.shadow(6.dp, RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.inverseSurface, RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.inverseOnSurface)
            Spacer(Modifier.width(8.dp))
            Text(m, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.inverseOnSurface)
        }
    }
}

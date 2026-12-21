package com.kintil555.camtrack.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kintil555.camtrack.track.Project
import com.kintil555.camtrack.track.ExportTarget

/** Export flow for one project: pick the platform first, then share to apps, save to Downloads or (Blender) Wi-Fi. */
@Composable
fun ShareDialog(vm: CamTrackViewModel, p: Project, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val urls by vm.wifi.collectAsStateWithLifecycle()

    // The Wi-Fi server only lives while this dialog is open.
    DisposableEffect(Unit) { onDispose { vm.stopWifi() } }

    var target by remember { mutableStateOf<ExportTarget?>(null) }
    var showHowTo by remember { mutableStateOf(false) }
    val t = target

    if (showHowTo && t != null) HowToUseDialog(t) { showHowTo = false }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (t == null) "Export ${p.name} for…" else "${p.name} → ${t.label}",
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            if (t == null) {
                PlatformList { target = it }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        t.tip,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = { showHowTo = true }) { Text("How to use in ${t.label}") }
                    ShareOption(Icons.Filled.Share, "Share to apps") {
                        vm.exportShare(ctx, t, p.json, p.video, p.name)
                        onDismiss()
                    }
                    ShareOption(DownloadIcon, "Save to Downloads") {
                        vm.exportSave(ctx, t, p)
                        onDismiss()
                    }
                    if (t == ExportTarget.BLENDER) {
                        if (urls == null) {
                            ShareOption(WifiIcon, "Share over Wi-Fi") { vm.startWifi(ctx) }
                        } else {
                            WifiInfo(ctx, urls.orEmpty(), onStop = { vm.stopWifi() })
                        }
                    }
                }
            }
        },
        dismissButton = {
            if (t != null) TextButton(onClick = { vm.stopWifi(); target = null }) { Text("Change platform") }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun ShareOption(icon: ImageVector, label: String, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Text(label)
    }
}

@Composable
private fun WifiInfo(ctx: Context, urls: List<String>, onStop: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Sharing on your network", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            Text(
                "Open this address in a browser on a device on the same Wi-Fi, or paste it into the " +
                    "CamTrack panel in Blender. Keep this window open.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            urls.forEach { u ->
                SelectionContainer { Text(u, style = MaterialTheme.typography.bodyMedium) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                FilledTonalButton(onClick = { copy(ctx, urls.first()) }) { Text("Copy") }
                OutlinedButton(onClick = onStop) { Text("Stop") }
            }
        }
    }
}

private fun copy(ctx: Context, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("CamTrack", text))
}

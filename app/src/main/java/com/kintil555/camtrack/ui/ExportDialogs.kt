package com.kintil555.camtrack.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.kintil555.camtrack.track.ExportTarget

/** One button per platform the recording can be exported for. */
@Composable
fun PlatformList(onPick: (ExportTarget) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ExportTarget.entries.forEach { t ->
            FilledTonalButton(onClick = { onPick(t) }, modifier = Modifier.fillMaxWidth()) {
                Image(
                    painter = painterResource(t.icon),
                    contentDescription = null,
                    modifier = Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)),
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(t.label, style = MaterialTheme.typography.titleSmall)
                    Text(t.subtitle, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/** Asks which app or platform an export is for. */
@Composable
fun ExportPickerDialog(title: String, onPick: (ExportTarget) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = MaterialTheme.typography.titleMedium) },
        text = { PlatformList(onPick) },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

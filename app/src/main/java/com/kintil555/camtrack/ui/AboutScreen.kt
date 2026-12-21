package com.kintil555.camtrack.ui

import android.content.Context
import android.telephony.TelephonyManager
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kintil555.camtrack.BuildConfig
import com.kintil555.camtrack.track.AddonExporter
import java.util.Locale

private class AboutText(
    val name: String, val tagline: String, val vfx: String, val addon: String, val addonHelp: String,
    val download: String, val share: String, val update: String, val region: String, val auto: String,
)

private val TEXTS = mapOf(
    "en" to AboutText("English", "Record video and track the camera in real time.",
        "Blender gets video + camera in sync, ready for VFX.", "Blender add-on",
        "Download, then in Blender: Preferences > Add-ons > Install from Disk.",
        "Download .zip", "Share", "Check for updates", "Detected region", "Auto"),
    "id" to AboutText("Indonesia", "Rekam video dan lacak kamera secara real time.",
        "Blender mendapat video + kamera yang sinkron, siap untuk VFX.", "Add-on Blender",
        "Unduh, lalu di Blender: Preferences > Add-ons > Install from Disk.",
        "Unduh .zip", "Bagikan", "Cek pembaruan", "Wilayah terdeteksi", "Otomatis"),
    "es" to AboutText("Español", "Graba video y rastrea la cámara en tiempo real.",
        "Blender recibe video y cámara sincronizados, listos para VFX.", "Complemento de Blender",
        "Descárgalo y en Blender: Preferences > Add-ons > Install from Disk.",
        "Descargar .zip", "Compartir", "Buscar actualizaciones", "Región detectada", "Automático"),
    "pt" to AboutText("Português", "Grave vídeo e rastreie a câmera em tempo real.",
        "O Blender recebe vídeo e câmera sincronizados, prontos para VFX.", "Add-on do Blender",
        "Baixe e, no Blender: Preferences > Add-ons > Install from Disk.",
        "Baixar .zip", "Compartilhar", "Buscar atualizações", "Região detectada", "Automático"),
    "ja" to AboutText("日本語", "動画を撮影しながらカメラをリアルタイムで追跡します。",
        "Blender には同期した動画とカメラが渡り、VFX に使えます。", "Blender アドオン",
        "ダウンロード後、Blender の Preferences > Add-ons > Install from Disk で追加します。",
        "zip を保存", "共有", "更新を確認", "検出された地域", "自動"),
)

private val SPANISH = setOf("ES", "MX", "AR", "CO", "CL", "PE", "VE", "EC", "GT", "CU", "BO", "DO", "HN", "PY", "SV", "NI", "CR", "PA", "UY")
private val PORTUGUESE = setOf("BR", "PT", "AO", "MZ")

/** Country from the mobile network, then SIM, then system locale. Needs no permission. */
private fun detectRegion(ctx: Context): String {
    val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    return listOf(tm?.networkCountryIso, tm?.simCountryIso, Locale.getDefault().country)
        .firstOrNull { !it.isNullOrBlank() }.orEmpty().uppercase(Locale.ROOT)
}

private fun languageFor(region: String) = when (region) {
    "ID" -> "id"
    "JP" -> "ja"
    in SPANISH -> "es"
    in PORTUGUESE -> "pt"
    else -> "en"
}

@Composable
fun AboutTab(vm: CamTrackViewModel, pad: PaddingValues) {
    val ctx = LocalContext.current
    val uri = LocalUriHandler.current
    val ui by vm.ui.collectAsStateWithLifecycle()
    val prefs = remember { ctx.getSharedPreferences("about", Context.MODE_PRIVATE) }
    var choice by remember { mutableStateOf(prefs.getString("lang", null)) }
    val region = remember { detectRegion(ctx) }
    val t = TEXTS[choice] ?: TEXTS.getValue(languageFor(region))
    val pick = { code: String? ->
        choice = code
        prefs.edit().putString("lang", code).apply()
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(top = pad.calculateTopPadding() + 16.dp, bottom = pad.calculateBottomPadding() + 96.dp)
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AboutCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("CamTrack", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
                Text("v${BuildConfig.VERSION_NAME}", color = MaterialTheme.colorScheme.primary)
            }
            Text(t.tagline)
            Text(t.vfx, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        AboutCard {
            Text(t.addon, style = MaterialTheme.typography.titleMedium)
            Text(t.addonHelp, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { vm.saveAddon(ctx) }) { Text(t.download) }
                OutlinedButton(
                    onClick = { ui.addonUri?.let { AddonExporter.share(ctx, it) } },
                    enabled = ui.addonUri != null,
                ) { Text(t.share) }
            }
        }
        AboutCard {
            Text("${t.region}: ${region.ifEmpty { "?" }}", style = MaterialTheme.typography.titleMedium)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = choice == null, onClick = { pick(null) }, label = { Text(t.auto) })
                TEXTS.forEach { (code, v) ->
                    FilterChip(selected = choice == code, onClick = { pick(code) }, label = { Text(v.name) })
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = { vm.checkUpdate(silent = false) }) { Text(t.update) }
            OutlinedButton(onClick = { uri.openUri("https://github.com/kintil555/CamTrack") }) { Text("GitHub") }
        }
    }
}

@Composable
private fun AboutCard(content: @Composable ColumnScope.() -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

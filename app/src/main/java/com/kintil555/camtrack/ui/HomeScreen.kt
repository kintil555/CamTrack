package com.kintil555.camtrack.ui

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kintil555.camtrack.BuildConfig
import com.kintil555.camtrack.track.AddonExporter
import com.kintil555.camtrack.track.Project
import com.kintil555.camtrack.track.ProjectRepo
import java.text.DateFormat
import java.util.Date

private const val TAB_PROJECTS = 0
private const val TAB_ABOUT = 1

@Composable
fun HomeScreen(vm: CamTrackViewModel, snack: SnackbarHostState, onAdd: () -> Unit, onPreview: (Project) -> Unit, onMocap: () -> Unit) {
    val ctx = LocalContext.current
    val projects by vm.projects.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(TAB_PROJECTS) }

    LaunchedEffect(Unit) { vm.refreshProjects(ctx) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snack) },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onAdd,
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text("Add") },
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == TAB_PROJECTS,
                    onClick = { tab = TAB_PROJECTS },
                    icon = { Icon(FolderIcon, contentDescription = null) },
                    label = { Text("Projects") },
                )
                NavigationBarItem(
                    selected = tab == TAB_ABOUT,
                    onClick = { tab = TAB_ABOUT },
                    icon = { Icon(Icons.Filled.Info, contentDescription = null) },
                    label = { Text("About") },
                )
            }
        },
    ) { pad ->
        when (tab) {
            TAB_PROJECTS -> ProjectsTab(vm, projects, pad, onPreview, onMocap)
            else -> AboutTab(vm, pad)
        }
    }
}

@Composable
private fun ProjectsTab(vm: CamTrackViewModel, projects: List<Project>, pad: PaddingValues, onPreview: (Project) -> Unit, onMocap: () -> Unit) {
    val ctx = LocalContext.current
    var confirmDelete by remember { mutableStateOf<Project?>(null) }
    var shareTarget by remember { mutableStateOf<Project?>(null) }
    var renameTarget by remember { mutableStateOf<Project?>(null) }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = pad.calculateTopPadding() + 16.dp,
            // Room so the Add button never covers the last card.
            bottom = pad.calculateBottomPadding() + 96.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("Projects", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(bottom = 4.dp))
        }
        item {
            Card(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
            ) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Mocap (Beta)", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Record body motion, auto-smooth it and export a universal humanoid BVH.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    FilledTonalButton(onClick = onMocap) { Text("Open") }
                }
            }
        }
        if (projects.isEmpty()) {
            item {
                Text(
                    "No projects yet. Tap Add to record your first track.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 24.dp),
                )
            }
        }
        items(projects, key = { it.json.toString() }) { p ->
            ProjectCard(ctx, p, onPreview = { onPreview(p) }, onShare = { shareTarget = p }, onRename = { renameTarget = p }, onDelete = { confirmDelete = p })
        }
    }

    shareTarget?.let { p -> ShareDialog(vm, p, onDismiss = { shareTarget = null }) }

    renameTarget?.let { p ->
        var text by remember(p.json) { mutableStateOf(ProjectRepo.displayName(p.name)) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Rename project") },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    label = { Text("Name") },
                )
            },
            confirmButton = {
                TextButton(
                    enabled = ProjectRepo.cleanName(text) != null,
                    onClick = {
                        vm.renameProject(ctx, p, text)
                        renameTarget = null
                    },
                ) { Text("Rename") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("Cancel") } },
        )
    }

    confirmDelete?.let { p ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete project?") },
            text = { Text("${p.name} and its video will be removed from this device.") },
            confirmButton = {
                TextButton(onClick = {
                    vm.deleteProject(ctx, p)
                    confirmDelete = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ProjectCard(ctx: Context, p: Project, onPreview: () -> Unit, onShare: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Row(
            Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(p.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(p.dateMs))
                val size = Formatter.formatShortFileSize(ctx, p.size)
                val video = if (p.video != null) "video + tracks" else "tracks only"
                Text(
                    "$date · $size · $video",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onPreview) {
                Icon(CubeIcon, contentDescription = "3D preview")
            }
            IconButton(onClick = onRename) {
                Icon(Icons.Filled.Edit, contentDescription = "Rename")
            }
            IconButton(onClick = onShare) {
                Icon(Icons.Filled.Share, contentDescription = "Share")
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Filled.Delete, contentDescription = "Delete")
            }
        }
    }
}

@Composable
private fun AboutTab(vm: CamTrackViewModel, pad: PaddingValues) {
    val ctx = LocalContext.current
    val uri = LocalUriHandler.current
    val ui by vm.ui.collectAsStateWithLifecycle()
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(top = pad.calculateTopPadding() + 24.dp, bottom = pad.calculateBottomPadding() + 96.dp)
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.size(88.dp),
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "CT",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        Text("CamTrack", style = MaterialTheme.typography.headlineLarge)
        Text(
            "v${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.height(16.dp))
        Text(
            "Record video and track points in real time. Export the tracks as JSON and import " +
                "them into Blender with the add-on below.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))

        Card(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Blender add-on", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Saves ${AddonExporter.ZIP_NAME} to Downloads/CamTrack. Copy it to your PC, then in " +
                        "Blender: Edit > Preferences > Add-ons > Install from Disk, pick the zip, and " +
                        "enable \"CamTrack Import\". Use it in Movie Clip Editor > Sidebar > CamTrack.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { vm.saveAddon(ctx) }) { Text("Download .zip") }
                    OutlinedButton(
                        onClick = { ui.addonUri?.let { AddonExporter.share(ctx, it) } },
                        enabled = ui.addonUri != null,
                    ) { Text("Share") }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        FilledTonalButton(onClick = { vm.checkUpdate(silent = false) }) { Text("Check for updates") }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = { uri.openUri("https://github.com/kintil555/CamTrack") }) { Text("GitHub") }
    }
}

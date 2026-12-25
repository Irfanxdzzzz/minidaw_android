package game.papiano.midieditor

import android.content.pm.ActivityInfo
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import game.papiano.midieditor.editor.EditorScreen
import java.text.DateFormat
import java.util.Date

private val SurfaceBlack = Color(0xFF101010)
private val SurfacePanel = Color(0xFF1A1A1A)
private val SurfaceLine = Color(0xFF303030)
private val Accent = Color(0xFFFFAB40)
private val TextMuted = Color(0xFFB5B5B5)
private val AppColors = darkColorScheme(
    primary = Accent,
    onPrimary = Color(0xFF18110A),
    background = SurfaceBlack,
    onBackground = Color(0xFFF5F5F5),
    surface = SurfacePanel,
    onSurface = Color(0xFFF5F5F5),
    surfaceVariant = Color(0xFF262626),
    onSurfaceVariant = TextMuted,
    outline = Color(0xFF5A5A5A)
)

class MainActivity : ComponentActivity() {
    private val model by viewModels<AppModel>()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = AppColors) {
                MiniDawApp(model) { editor ->
                    val orientation = if (editor) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    if (requestedOrientation != orientation) requestedOrientation = orientation
                }
            }
        }
    }
    override fun onStart() {
        super.onStart()
        model.resumeAudio()
    }
    override fun onStop() {
        model.flush()
        model.suspendAudio()
        super.onStop()
    }
}

@Composable
private fun MiniDawApp(model: AppModel, setEditorOrientation: (Boolean) -> Unit) {
    val current = model.current
    val importMidi = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(model::importMidi)
    }
    val exportMidi = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/midi")) { uri ->
        if (uri == null) model.cancelExport() else model.exportMidi(uri)
    }
    val pickFont = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(model::pickSoundFont)
    }
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(current != null) { setEditorOrientation(current != null) }
    LaunchedEffect(model.message) {
        val message = model.message ?: return@LaunchedEffect
        snack.showSnackbar(message, duration = SnackbarDuration.Short)
        model.clearMessage(message)
    }
    BackHandler(enabled = current != null) { model.home() }

    Box(Modifier.fillMaxSize().background(SurfaceBlack).windowInsetsPadding(WindowInsets.safeDrawing)) {
        if (current == null) {
            ProjectHome(
                projects = model.projects,
                busy = model.busy,
                soundFontStatus = model.soundFontStatus,
                onCreate = model::create,
                onOpen = model::open,
                onRename = model::rename,
                onDelete = model::delete,
                onImport = { importMidi.launch(arrayOf("*/*")) },
                onPickSoundFont = {
                    if (model.soundFontLoading) model.show("SoundFont is loading")
                    else pickFont.launch(arrayOf("*/*"))
                }
            )
        } else {
            key(current.id) {
                EditorScreen(
                    project = current.project,
                    onProjectChange = model::update,
                    onHome = model::home,
                    onExport = {
                        model.prepareExport()?.let(exportMidi::launch)
                    },
                    engine = model.engine,
                    onPickSoundFont = {
                        if (model.soundFontLoading) model.show("SoundFont is loading")
                        else pickFont.launch(arrayOf("*/*"))
                    }
                )
            }
        }
        if (model.busy) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.TopEnd).padding(12.dp).size(24.dp),
                color = Accent,
                strokeWidth = 2.dp
            )
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter))
    }
}

private sealed interface HomeDialog {
    data object New : HomeDialog
    data class Rename(val project: ProjectInfo) : HomeDialog
    data class Delete(val project: ProjectInfo) : HomeDialog
}

@Composable
private fun ProjectHome(
    projects: List<ProjectInfo>,
    busy: Boolean,
    soundFontStatus: String,
    onCreate: (String) -> Unit,
    onImport: () -> Unit,
    onOpen: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onDelete: (String) -> Unit,
    onPickSoundFont: () -> Unit
) {
    var dialog by remember { mutableStateOf<HomeDialog?>(null) }
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp)) {
        Spacer(Modifier.height(22.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            MiniDawMark()
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("MiniDAW", fontSize = 25.sp, fontWeight = FontWeight.Bold)
                Text("MIDI workstation", fontSize = 13.sp, color = TextMuted)
            }
        }
        Spacer(Modifier.height(28.dp))
        Text("Projects", fontSize = 32.sp, fontWeight = FontWeight.SemiBold)
        Text("Create, record or edit MIDI.", color = TextMuted, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(20.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = { dialog = HomeDialog.New }, enabled = !busy,
                modifier = Modifier.weight(1f).heightIn(min = 54.dp),
                shape = RoundedCornerShape(8.dp)
            ) { Text("+ New project", fontWeight = FontWeight.SemiBold) }
            OutlinedButton(
                onClick = onImport, enabled = !busy,
                modifier = Modifier.weight(1f).heightIn(min = 54.dp),
                shape = RoundedCornerShape(8.dp)
            ) { Text("Import MIDI") }
        }
        Spacer(Modifier.height(26.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Recent", fontWeight = FontWeight.Medium, fontSize = 16.sp)
            Spacer(Modifier.weight(1f))
            Text("${projects.size} local", color = TextMuted, fontSize = 12.sp)
        }
        HorizontalDivider(Modifier.padding(top = 12.dp), color = SurfaceLine)
        if (projects.isEmpty()) {
            Column(Modifier.weight(1f).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center) {
                Canvas(Modifier.size(72.dp)) {
                    val line = Color(0xFF666666)
                    drawLine(line, Offset(size.width * .15f, size.height * .22f), Offset(size.width *.85f, size.height *.22f), strokeWidth = 2.dp.toPx())
                    repeat(4) { row ->
                        val y = size.height * (.3f + .12f * row)
                        drawLine(line, Offset(size.width * .15f, y), Offset(size.width*.85f, y), 1.dp.toPx())
                    }
                    drawRect(Accent, Offset(size.width*.25f, size.height*.39f), Size(size.width*.26f, size.height*.10f))
                    drawRect(Accent, Offset(size.width*.52f, size.height*.51f), Size(size.width*.22f, size.height*.10f))
                }
                Text("No projects yet", fontWeight = FontWeight.Medium)
                Text("Start with an empty piano roll or import a MIDI file.", color = TextMuted,
                    style = MaterialTheme.typography.bodySmall)
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(projects, key = { it.id }) { project ->
                    ProjectRow(project, busy, { onOpen(project.id) },
                        { dialog = HomeDialog.Rename(project) }, { dialog = HomeDialog.Delete(project) })
                }
            }
        }
        HorizontalDivider(color = SurfaceLine)
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Playback", fontWeight = FontWeight.Medium, fontSize = 13.sp)
                Text(soundFontStatus, color = TextMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            TextButton(onClick = onPickSoundFont, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("SoundFont")
            }
        }
    }

    when (val modal = dialog) {
        HomeDialog.New -> NameDialog("New project", "Untitled", "Create", onDismiss = { dialog = null }) {
            dialog = null
            onCreate(it)
        }
        is HomeDialog.Rename -> NameDialog("Rename project", modal.project.name, "Save", onDismiss = { dialog = null }) {
            dialog = null
            onRename(modal.project.id, it)
        }
        is HomeDialog.Delete -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Delete project?") },
            text = { Text("${modal.project.name} will be removed from this device. Exported MIDI files will not be affected.") },
            confirmButton = {
                TextButton(onClick = {
                    dialog = null
                    onDelete(modal.project.id)
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } }
        )
        null -> Unit
    }
}

@Composable
private fun MiniDawMark() {
    Canvas(Modifier.size(44.dp).background(Accent, RoundedCornerShape(8.dp))) {
        val w = size.width; val h = size.height
        val offsets = listOf(.26f, .44f, .62f)
        offsets.forEachIndexed { index, x ->
            val height = if (index == 1) .48f else .29f
            drawRect(Color(0xFF101010), Offset(w * x, h * (.75f - height)), Size(w * .12f, h * height))
        }
    }
}

@Composable
private fun ProjectRow(info: ProjectInfo, busy: Boolean, open: () -> Unit, rename: () -> Unit, delete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 76.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).heightIn(min = 76.dp)
                .clickable(enabled = !busy, role = Role.Button, onClick = open),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Canvas(Modifier.size(42.dp).background(SurfacePanel, RoundedCornerShape(6.dp))) {
                repeat(3) { i ->
                    val y = size.height * (.25f + i * .22f)
                    val x = size.width * (.19f + i * .11f)
                    drawRect(Accent, Offset(x, y), Size(size.width * .40f, size.height * .10f))
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(info.name, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(info.modified)),
                    color = TextMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Box {
            TextButton(
                onClick = { menu = true }, enabled = !busy, modifier = Modifier.size(48.dp)
                    .semantics { contentDescription = "Options for ${info.name}" }
            ) { Text("⋮", fontSize = 26.sp, color = TextMuted) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Rename") }, onClick = { menu = false; rename() })
                DropdownMenuItem(text = { Text("Delete") }, onClick = { menu = false; delete() })
            }
        }
    }
    HorizontalDivider(color = SurfaceLine)
}

@Composable
private fun NameDialog(title: String, initial: String, confirm: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by remember(initial) { mutableStateOf(initial) }
    val valid = name.isNotBlank() && name.length <= 80
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name, onValueChange = { if (it.length <= 80) name = it },
                label = { Text("Project name") }, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done)
            )
        },
        confirmButton = { TextButton(enabled = valid, onClick = { onConfirm(name.trim()) }) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

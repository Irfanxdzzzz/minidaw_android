package game.papiano.midieditor

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import android.os.Build
import android.view.WindowManager
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import game.papiano.midieditor.editor.EditorScreen
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

private val SurfaceBlack = Color(0xFF000000)
private val SurfacePanel = Color(0xFF101010)
private val SurfaceLine = Color(0xFF2A2A2A)
private val White = Color(0xFFF5F5F5)
private val TextMuted = Color(0xFFAAAAAA)
private val AppColors = darkColorScheme(
    primary = White,
    onPrimary = SurfaceBlack,
    secondary = Color(0xFFC4C4C4),
    onSecondary = SurfaceBlack,
    background = SurfaceBlack,
    onBackground = White,
    surface = SurfacePanel,
    onSurface = White,
    surfaceVariant = Color(0xFF1B1B1B),
    onSurfaceVariant = TextMuted,
    outline = Color(0xFF484848)
)

class MainActivity : ComponentActivity() {
    private val model by viewModels<AppModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        enableEdgeToEdge()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.isNavigationBarContrastEnforced = false
        applyBars(false)
        setContent {
            MaterialTheme(colorScheme = AppColors) {
                // The fullscreen root paints its own background, so it must also provide the
                // matching foreground for project titles and other unstyled Material text.
                CompositionLocalProvider(LocalContentColor provides AppColors.onBackground) {
                    MiniDawApp(model, ::presentEditor)
                }
            }
        }
    }

    override fun dispatchTouchEvent(event:MotionEvent):Boolean {
        // Narrow emulator/debug diagnostic only; no touch logging in the performance app or on
        // a real user's device. Record dispatcher ownership without capturing any MIDI data.
        val trace=(applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)!=0 &&
            (Build.FINGERPRINT.contains("generic")||Build.FINGERPRINT.contains("emulator")||Build.HARDWARE.contains("ranchu")) &&
            (event.actionMasked==MotionEvent.ACTION_DOWN||event.actionMasked==MotionEvent.ACTION_UP)
        val consumed=super.dispatchTouchEvent(event)
        if(trace)android.util.Log.d("MiniDawGrip","activity action="+event.actionMasked+" x="+event.rawX.toInt()+" y="+event.rawY.toInt()+" consumed="+consumed+" focused="+hasWindowFocus())
        return consumed
    }

    /** Portrait project browser keeps normal Android chrome. The landscape
     * workspace deliberately uses immersive bars, revealable with a system swipe. */
    private fun presentEditor(editor: Boolean) {
        val orientation = if (editor) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        if (requestedOrientation != orientation) requestedOrientation = orientation
        applyBars(editor)
    }

    private fun applyBars(editor: Boolean) {
        // Let the workspace draw underneath rounded corners and the display cutout.
        // Only actual controls (not the whole editor canvas) use safe local insets.
        val cutoutMode = if (editor) {
            if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        } else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
        val attributes = window.attributes
        if (attributes.layoutInDisplayCutoutMode != cutoutMode) {
            attributes.layoutInDisplayCutoutMode = cutoutMode
            window.attributes = attributes
        }
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (editor) controller.hide(WindowInsetsCompat.Type.systemBars())
        else controller.show(WindowInsetsCompat.Type.systemBars())
    }

    override fun onResume() {
        super.onResume()
        applyBars(model.current != null)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyBars(model.current != null)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyBars(model.current != null)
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
private fun MiniDawApp(model: AppModel, presentEditor: (Boolean) -> Unit) {
    val current = model.current
    val inEditor = current != null
    val importMidi = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(model::importMidi)
    }
    // Android's MIME map can prefer .rtx for audio/midi while .mid maps to a different
    // MIME. DocumentsUI then appends .rtx to a requested .mid filename. A binary
    // document with our explicit .mid title preserves the SMF filename on Android.
    val exportMidi = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        model.finishExport(uri)
    }
    // Registered at a stable top-level position even when the restored process starts at Home.
    val readyExport = model.preparedExport
    LaunchedEffect(readyExport) {
        if (readyExport != null && model.markExportLaunched(readyExport)) {
            try { exportMidi.launch(readyExport.fileName) }
            catch (e: Exception) {
                model.finishExport(null)
                model.show("Cannot open the save picker. Your project is safe. Try exporting again.")
            }
        }
    }
    val pickFont = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(model::pickSoundFont)
    }
    val snack = remember { SnackbarHostState() }
    var editorNotice by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(inEditor) { presentEditor(inEditor) }
    LaunchedEffect(inEditor,model.message) {
        val message=model.message
        if(!inEditor)editorNotice=null
        if(message==null){editorNotice=null;return@LaunchedEffect}
        if(inEditor){
            // A Material snackbar Surface can overlap the grip/transport and consume a user's
            // first touch after import. The editor uses a purely visual live-region notice.
            editorNotice=message
            delay(3200L)
            editorNotice=null
        }else snack.showSnackbar(message,duration=SnackbarDuration.Short)
        model.clearMessage(message)
    }
    // The editor's inner back handler gets first refusal (roll → arrangement).
    BackHandler(enabled = inEditor) { model.home() }

    val editorControlInsets = WindowInsets.displayCutout.union(WindowInsets.safeGestures)
    // Portrait library stays safe around visible bars. Landscape canvas is truly
    // edge-to-edge; the transport, keyboard, rail and menus handle their own safe zones.
    val screenModifier = Modifier.fillMaxSize().background(SurfaceBlack).then(
        if (inEditor) Modifier else Modifier.windowInsetsPadding(WindowInsets.safeDrawing)
    )
    Box(screenModifier) {
        if (current == null) {
            ProjectHome(
                projects = model.projects,
                busy = model.busy,
                soundFontStatus = model.soundFontStatus,
                onCreate = model::create,
                onOpen = model::open,
                onRename = model::rename,
                onDelete = model::delete,
                onRestoreSoundFont={if(model.soundFontLoading)model.show("SoundFont is loading")else model.restoreDefaultSoundFont()},
                onImport = { importMidi.launch(arrayOf("audio/midi", "audio/x-midi", "audio/mid", "audio/sp-midi", "application/x-midi", "application/octet-stream")) },
                onPickSoundFont = {
                    if (model.soundFontLoading) model.show("SoundFont is loading")
                    else pickFont.launch(arrayOf("*/*"))
                }
            )
        } else {
            key(current.id) {
                // Activity recreation retrieves the last working snapshot, while
                // ordinary note edits never republish this screen/navigation state.
                val initialProject = checkNotNull(model.editorSnapshot())
                EditorScreen(
                    project = initialProject,
                    onProjectChange = model::update,
                    onTakeCheckpoint=model::checkpointTake,
                    soundFontStatus=model.soundFontStatus,
                    onRestoreSoundFont={if(model.soundFontLoading)model.show("SoundFont is loading")else model.restoreDefaultSoundFont()},
                    recoveredTake=model.recoveredTake(),
                    onHome = model::home,
                    onExport = model::prepareExport,
                    engine = model.engine,
                    onPickSoundFont = {
                        if (model.soundFontLoading) model.show("SoundFont is loading")
                        else pickFont.launch(arrayOf("*/*"))
                    }
                )
            }
        }
        if (model.busy && inEditor) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.TopEnd)
                    .windowInsetsPadding(editorControlInsets.only(WindowInsetsSides.Top + WindowInsetsSides.End))
                    .padding(12.dp).size(22.dp)
                    .semantics { contentDescription = "Saving project" },
                color = White, strokeWidth = 2.dp
            )
        }
        if(!inEditor)SnackbarHost(snack,Modifier.align(Alignment.BottomCenter))
        else editorNotice?.let{notice->
            // No Surface/clickable/pointerInput: the notice never becomes a touch target.
            Text(notice,Modifier.align(Alignment.TopStart)
                .windowInsetsPadding(editorControlInsets.only(WindowInsetsSides.Horizontal+WindowInsetsSides.Top))
                .padding(start=8.dp,top=4.dp).widthIn(max=360.dp)
                .background(SurfacePanel.copy(alpha=.96f),RoundedCornerShape(6.dp))
                .semantics{liveRegion=LiveRegionMode.Polite}.padding(horizontal=10.dp,vertical=7.dp),
                color=White,fontSize=12.sp,maxLines=3,overflow=TextOverflow.Ellipsis)
        }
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
    onPickSoundFont: () -> Unit,
    onRestoreSoundFont: () -> Unit
) {
    var dialog by remember { mutableStateOf<HomeDialog?>(null) }
    var homeMenu by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().background(SurfaceBlack)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 62.dp).padding(start = 18.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Projects", fontSize = 24.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f).semantics { heading() })
            Button(
                onClick = { dialog = HomeDialog.New },
                enabled = !busy,
                modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "New project" },
                shape = RoundedCornerShape(28.dp),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp)
            ) { Text("+ New", fontWeight = FontWeight.SemiBold) }
            Box {
                IconButton(
                    onClick = { homeMenu = true },
                    enabled = !busy,
                    modifier = Modifier.size(48.dp).semantics { contentDescription = "Project actions" }
                ) { MenuDots() }
                DropdownMenu(expanded = homeMenu, onDismissRequest = { homeMenu = false }) {
                    DropdownMenuItem(text = {
                        Column {
                            Text("SoundFont")
                            Text(soundFontStatus, style = MaterialTheme.typography.bodySmall,
                                color = TextMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }, onClick = {
                        homeMenu = false
                        onPickSoundFont()
                    })
                    DropdownMenuItem(text={Text("Use included SoundFont")},onClick={homeMenu=false;onRestoreSoundFont()})
                }
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = White,
            trackColor = SurfaceLine)
        else HorizontalDivider(color = SurfaceLine)

        // One library layout regardless of whether the first project exists. The document
        // picker stays Android-owned; this app's launcher is always the first full-width row.
        LazyColumn(Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(bottom = 20.dp)) {
            item(key = "import") {
                Surface(onClick = onImport, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp),
                    shape = RoundedCornerShape(16.dp), color = SurfacePanel, contentColor = White,
                    border = BorderStroke(1.dp, SurfaceLine)) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 76.dp)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Canvas(Modifier.size(26.dp)) {
                            val w = size.width; val h = size.height; val line = 1.6.dp.toPx()
                            drawLine(White, Offset(w*.5f,h*.06f), Offset(w*.5f,h*.60f), line)
                            drawLine(White, Offset(w*.29f,h*.40f), Offset(w*.5f,h*.61f), line)
                            drawLine(White, Offset(w*.5f,h*.61f), Offset(w*.71f,h*.40f), line)
                            drawLine(White, Offset(w*.1f,h*.59f), Offset(w*.1f,h*.87f), line)
                            drawLine(White, Offset(w*.1f,h*.87f), Offset(w*.9f,h*.87f), line)
                            drawLine(White, Offset(w*.9f,h*.87f), Offset(w*.9f,h*.59f), line)
                        }
                        Spacer(Modifier.width(15.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Import MIDI", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                            Text("Choose a .mid or .midi file from your device", color = TextMuted,
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Spacer(Modifier.width(8.dp))
                        Text("›", modifier = Modifier.clearAndSetSemantics {}, color = White, fontSize = 24.sp)
                    }
                }
            }
            item(key = "recent-heading") {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 26.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("Recent projects", Modifier.weight(1f).semantics { heading() },
                        fontSize = 15.sp, color = White, fontWeight = FontWeight.SemiBold)
                    Text("${projects.size} local", color = TextMuted, fontSize = 12.sp)
                }
            }
            if (projects.isEmpty()) item(key = "empty") {
                Text("No projects yet", Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                    color = TextMuted, style = MaterialTheme.typography.bodyMedium)
            }
            items(projects, key = { it.id }) { project ->
                ProjectRow(project, busy, { onOpen(project.id) },
                    { dialog = HomeDialog.Rename(project) }, { dialog = HomeDialog.Delete(project) })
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
                TextButton(onClick = { dialog = null; onDelete(modal.project.id) }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } }
        )
        null -> Unit
    }
}

/** Quiet vector glyphs; no reference screenshot or image asset is shipped. */
@Composable
private fun ProjectGlyph(modifier: Modifier, tint: Color = White) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val stroke = 1.7.dp.toPx()
        drawRoundRect(tint, Offset(w * .12f, h * .08f), Size(w * .76f, h * .84f),
            CornerRadius(w * .08f, w * .08f), style = Stroke(stroke))
        val left = w * .28f
        val right = w * .72f
        repeat(3) { index ->
            val y = h * (.32f + index * .16f)
            drawLine(tint, Offset(left, y), Offset(right, y), stroke)
        }
    }
}

@Composable
private fun MenuDots() {
    Canvas(Modifier.size(24.dp)) {
        repeat(3) { index ->
            drawCircle(White, radius = 1.7.dp.toPx(),
                center = Offset(size.width * .5f, size.height * (.27f + .23f * index)))
        }
    }
}

@Composable
private fun ProjectRow(info: ProjectInfo, busy: Boolean, open: () -> Unit, rename: () -> Unit, delete: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).heightIn(min = 72.dp)
                .clickable(enabled = !busy, role = Role.Button, onClick = open)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ProjectGlyph(Modifier.size(30.dp), White)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(info.name, fontWeight = FontWeight.Medium, fontSize = 16.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(2.dp))
                Text(remember(info.modified, androidx.compose.ui.platform.LocalConfiguration.current) {
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(info.modified)) },
                    color = TextMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Box {
            IconButton(onClick = { menu = true }, enabled = !busy,
                modifier = Modifier.size(48.dp).semantics { contentDescription = "Options for ${info.name}" }
            ) { MenuDots() }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Rename") }, onClick = { menu = false; rename() })
                DropdownMenuItem(text = { Text("Delete") }, onClick = { menu = false; delete() })
            }
        }
    }
    HorizontalDivider(Modifier.padding(start = 64.dp, end = 20.dp), color = SurfaceLine)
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

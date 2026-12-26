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
import androidx.compose.foundation.border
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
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
import game.papiano.midieditor.editor.DawChrome
import game.papiano.midieditor.editor.DawGlyph
import game.papiano.midieditor.editor.DawIcon
import game.papiano.midieditor.editor.DawModal
import game.papiano.midieditor.editor.DawTextField
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

private val SurfaceBlack = DawChrome.Background
private val SurfacePanel = DawChrome.Panel
private val SurfaceLine = DawChrome.Line
private val White = DawChrome.Ink
private val TextMuted = DawChrome.Muted
private val AppColors = darkColorScheme(
    primary=White,onPrimary=SurfaceBlack,primaryContainer=DawChrome.Selected,onPrimaryContainer=White,
    secondary=TextMuted,onSecondary=SurfaceBlack,secondaryContainer=DawChrome.Selected,onSecondaryContainer=White,
    tertiary=TextMuted,onTertiary=SurfaceBlack,tertiaryContainer=DawChrome.Selected,onTertiaryContainer=White,
    background=SurfaceBlack,onBackground=White,surface=SurfacePanel,onSurface=White,
    surfaceVariant=DawChrome.Field,onSurfaceVariant=TextMuted,surfaceTint=Color.Transparent,
    surfaceContainer=SurfacePanel,surfaceContainerLow=SurfacePanel,surfaceContainerLowest=SurfaceBlack,
    surfaceContainerHigh=DawChrome.Field,surfaceContainerHighest=DawChrome.Selected,
    surfaceBright=DawChrome.Selected,surfaceDim=SurfacePanel,
    inverseSurface=White,inverseOnSurface=SurfaceBlack,inversePrimary=SurfaceBlack,
    outline=DawChrome.Border,outlineVariant=DawChrome.Line,error=DawChrome.Danger,
    onError=SurfaceBlack,errorContainer=DawChrome.DangerPanel,onErrorContainer=DawChrome.Danger
)

class MainActivity : ComponentActivity() {
    private val model by viewModels<AppModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.isNavigationBarContrastEnforced = false
        presentEditor(model.current != null)
        setContent {
            MaterialTheme(colorScheme = AppColors) {
                // The fullscreen root paints its own background, so it must also provide the
                // matching foreground for project titles and other unstyled Material text.
                CompositionLocalProvider(LocalContentColor provides AppColors.onBackground) {
                    MiniDawApp(model, ::presentEditor, { isInMultiWindowMode })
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
private fun MiniDawApp(model: AppModel, presentEditor: (Boolean) -> Unit, inMultiWindow: () -> Boolean) {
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
    DisposableEffect(inEditor) { presentEditor(inEditor); onDispose { } }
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
        key(current?.id){
        ProjectRouteSurface(inEditor,inMultiWindow,model::home){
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
        BoxWithConstraints(Modifier.fillMaxWidth().padding(start=18.dp,end=6.dp)){
            val density=LocalDensity.current
            val measurer=rememberTextMeasurer()
            // Measure rendered text rather than guessing a phone width or font scale.
            // Title and overflow retain room before the optional action label.
            val titleWidth=measurer.measure(AnnotatedString("Projects"),style=TextStyle(fontSize=24.sp,fontWeight=FontWeight.SemiBold),maxLines=1).size.width
            val newWidth=measurer.measure(AnnotatedString("New"),style=TextStyle(fontSize=14.sp,fontWeight=FontWeight.SemiBold),maxLines=1).size.width
            val showNewLabel=with(density){
                maxWidth.toPx() >= titleWidth + 8.dp.toPx() + 48.dp.toPx() +
                    maxOf(48.dp.toPx(),18.dp.toPx()+6.dp.toPx()+20.dp.toPx()+newWidth)
            }
            Row(
                Modifier.fillMaxWidth().heightIn(min = 62.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Projects", fontSize = 24.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).padding(end=8.dp).semantics { heading() },
                    maxLines=1,overflow=TextOverflow.Ellipsis)
                NewProjectAction(showNewLabel,enabled=!busy,onClick={dialog=HomeDialog.New})
                Box {
                    IconButton(
                        onClick = { homeMenu = true },
                        enabled = !busy,
                        modifier = Modifier.size(48.dp).semantics { contentDescription = "Project actions" }
                    ) { MenuDots() }
                    DropdownMenu(expanded=homeMenu,onDismissRequest={homeMenu=false},
                        shape=DawChrome.ActionShape,containerColor=SurfacePanel,
                        tonalElevation=0.dp,border=BorderStroke(1.dp,SurfaceLine)) {
                        DropdownMenuItem(text = {
                            Column {
                                Text("SoundFont")
                                Text(soundFontStatus, style = MaterialTheme.typography.bodySmall,
                                    color = TextMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        },leadingIcon={DawIcon(DawGlyph.PIANO)},onClick={
                            homeMenu=false
                            onPickSoundFont()
                        })
                        DropdownMenuItem(text={Text("Use included SoundFont")},leadingIcon={DawIcon(DawGlyph.DOWNLOAD)},onClick={homeMenu=false;onRestoreSoundFont()})
                    }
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
                        DawIcon(DawGlyph.DOWNLOAD,Modifier.size(26.dp),White)
                        Spacer(Modifier.width(15.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Import MIDI", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                            Text("Choose a .mid or .midi file from your device", color = TextMuted,
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Spacer(Modifier.width(8.dp))
                        DawIcon(DawGlyph.CHEVRON_RIGHT,Modifier.size(24.dp),White)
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
        is HomeDialog.Delete -> DawModal("Delete project?",onDismiss={dialog=null},confirm="Delete",
            onConfirm={dialog=null;onDelete(modal.project.id)},dangerous=true){
            Text("${modal.project.name} will be removed from this device. Exported MIDI files will not be affected.")
        }
        null -> Unit
    }
}

/** Compact Home action, distinct from the bright primary button in confirmation
 * dialogs. The real hit box is at least 48dp even though the surface is smaller. */
@Composable
private fun NewProjectAction(showLabel:Boolean,enabled:Boolean,onClick:()->Unit){
    val ink=if(enabled)White else DawChrome.Disabled
    Box(Modifier.widthIn(min=48.dp).heightIn(min=48.dp)
        .clip(DawChrome.ActionShape)
        .semantics{contentDescription="New project"}
        .clickable(enabled=enabled,role=Role.Button,onClick=onClick)
        .padding(vertical=5.dp),contentAlignment=Alignment.Center){
        Row(Modifier.widthIn(min=36.dp).heightIn(min=36.dp)
            .clip(DawChrome.ActionShape).background(SurfacePanel)
            .border(1.dp,SurfaceLine,DawChrome.ActionShape)
            .padding(horizontal=10.dp,vertical=5.dp),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.Center){
            DawIcon(DawGlyph.PLUS,Modifier.size(18.dp),ink)
            if(showLabel){
                Spacer(Modifier.width(6.dp))
                Text("New",fontSize=14.sp,fontWeight=FontWeight.SemiBold,color=ink,maxLines=1,
                    overflow=TextOverflow.Ellipsis)
            }
        }
    }
}

/** Pinned upstream vectors share the editor's icon family. */
@Composable
private fun ProjectGlyph(modifier:Modifier,tint:Color=White){
    DawIcon(DawGlyph.FILE_MUSIC,modifier,tint)
}

@Composable
private fun MenuDots(){
    DawIcon(DawGlyph.MORE_VERTICAL,Modifier.size(24.dp),White)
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
            DropdownMenu(expanded=menu,onDismissRequest={menu=false},shape=DawChrome.ActionShape,
                containerColor=SurfacePanel,tonalElevation=0.dp,border=BorderStroke(1.dp,SurfaceLine)){
                DropdownMenuItem(text={Text("Rename")},leadingIcon={DawIcon(DawGlyph.PENCIL)},onClick={menu=false;rename()})
                DropdownMenuItem(text={Text("Delete",color=DawChrome.Danger)},leadingIcon={DawIcon(DawGlyph.TRASH,tint=DawChrome.Danger)},onClick={menu=false;delete()})
            }
        }
    }
    HorizontalDivider(Modifier.padding(start = 64.dp, end = 20.dp), color = SurfaceLine)
}

@Composable
private fun NameDialog(title: String, initial: String, confirm: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by remember(initial) { mutableStateOf(initial) }
    val valid = name.isNotBlank() && name.length <= 80
    DawModal(title,onDismiss,confirm,enabled=valid,onConfirm={onConfirm(name.trim())}){
        DawTextField(name,{if(it.length<=80)name=it},"Project name",Modifier.fillMaxWidth(),
            keyboardOptions=KeyboardOptions(imeAction=ImeAction.Done))
    }
}

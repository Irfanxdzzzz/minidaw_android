package game.papiano.midieditor.editor

import android.content.ContentValues
import android.graphics.Bitmap
import android.provider.MediaStore
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.rules.ActivityScenarioRule
import org.junit.rules.TestRule
import kotlinx.coroutines.test.StandardTestDispatcher
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import game.papiano.midieditor.audio.SoundFontEngine
import game.papiano.midieditor.midi.MidiCodec
import game.papiano.midieditor.midi.MidiMessage
import game.papiano.midieditor.midi.MidiEditor
import game.papiano.midieditor.midi.MidiProject
import game.papiano.midieditor.midi.NoteTransform
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Exercise gesture arbitration and *rendered* feedback through the real editor, not a mock.
 * Deterministic short, synthetic one-note fixtures; nothing depends on an installed piano or audio route. */
class EditorProductionInteractionTest {
    private fun pianoRowPoint(tick: Long): Offset {
        val surface = rule.onNodeWithContentDescription("MIDI arrangement.", substring = true).fetchSemanticsNode()
        val track = rule.onNodeWithContentDescription("Track 1: Piano").assertIsDisplayed().fetchSemanticsNode()
        val view = surface.config[EditorViewportKey]
        val y = track.boundsInRoot.center.y - surface.boundsInRoot.top
        val x = ((tick - view.left) / view.span * surface.boundsInRoot.width).toFloat()
        check(x >= 0 && x < surface.boundsInRoot.width && y >= 0 && y < surface.boundsInRoot.height) {
            "First track point at $tick not in viewport: $x, $y / ${surface.boundsInRoot}"
        }
        return Offset(x, y)
    }
    private lateinit var rule:AndroidComposeTestRule<ActivityScenarioRule<EditorTestActivity>,EditorTestActivity>
    // Compose 1.7.5 defaults to UnconfinedTestDispatcher: a worker's snapshot
    // apply can enter the test frame clock during Android layout (#84). Queue
    // this particular test's effects on the supported scheduler; MainTestClock
    // advances it on the real UI thread. All other tests retain their old clock.
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @get:Rule val composeRule=TestRule{base,description->
        rule=if(description.methodName=="arrangementCopyClipImmediatelyStagesOneIndependentDuplicate")
            createAndroidComposeRule<EditorTestActivity>(effectContext=StandardTestDispatcher())
        else createAndroidComposeRule<EditorTestActivity>()
        rule.apply(base,description)
    }
    private val engine by lazy { SoundFontEngine(InstrumentationRegistry.getInstrumentation().targetContext) }
    private val changed = AtomicReference<MidiProject>()
    private var pxPerDp = 1f
    private val roll get() = desc("Piano roll.")
    private fun desc(prefix: String) = rule.onNodeWithContentDescription(prefix, substring = prefix.endsWith("."))
    private fun awaitDesc(label: String, prefix: Boolean = label.endsWith(".")) {
        rule.waitUntil(10_000) { rule.onAllNodesWithContentDescription(label, substring = prefix).fetchSemanticsNodes().isNotEmpty() }
    }


    /** Duplicate physical tracks must never be invented to make a row reachable. */
    private fun railShow(label:String):SemanticsNodeInteraction{
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription(label))
        return desc(label).assertIsDisplayed()
    }
    private fun assertIndependentSharedRow(channel:androidx.compose.ui.geometry.Rect, track:androidx.compose.ui.geometry.Rect) {
        assertTrue("CH and first track must share a row, not stack: $channel vs $track",
            kotlin.math.abs(channel.center.y-track.center.y)<=1.5f)
        assertTrue("Independent nonoverlapping touch targets: $channel vs $track",
            channel.width>=48f*pxPerDp-1f && track.width>=48f*pxPerDp-1f &&
                (channel.right<=track.left+1 || track.right<=channel.left+1))
    }
    private fun openInlineSustain(){
        val row=railShow("Existing Sustain CC64 on channel 1").fetchSemanticsNode().boundsInRoot
        val surface=desc("MIDI arrangement.")
        val y=row.center.y-surface.fetchSemanticsNode().boundsInRoot.top
        surface.performTouchInput{click(Offset(width*.51f,y))}
    }
    private fun openChannel(n:Int)=railShow("Channel $n settings").assertHasClickAction().performClick()
    private fun dialogAction(label:String)=rule.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog()))
    @After fun release() { engine.close() }

    private fun enter(duration: Long = 720L, height: MutableIntState = mutableIntStateOf(320),
                      fontScale: Float = 1f, secondNote: Boolean = false, arrangementFixture: Boolean = false, emptyFixture: Boolean = false, initialFixture: MidiProject? = null) {
        val seed = MidiEditor(MidiProject.blank("Touch regression"))
        if (!arrangementFixture && !emptyFixture) seed.createClip(seed.project.tracks.first().id, 0L, 7680L)
        if (!emptyFixture) seed.insertNote(seed.project.tracks.first().id, 0, 60, 960L, if (arrangementFixture) 2880L else 960L + duration, 100)
        if (secondNote) seed.insertNote(seed.project.tracks.first().id, 0, 69, 2160L, 2400L, 81)
        if (arrangementFixture && !emptyFixture) seed.insertNote(seed.project.tracks.first().id, 0, 69, 3360L, 4800L, 81)
        val initial = initialFixture ?: seed.project
        changed.set(initial)
        rule.setContent {
            // Keep the same dp constraints whether adb gives the test Activity a portrait or landscape display.
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val outer = LocalDensity.current
                val density = with(outer) { minOf(maxWidth.toPx() / 640f, maxHeight.toPx() / 365f) }
                // Activity startup can report zero constraints before the real window
                // attaches. Never create a test-only Density(0) (NaN dp conversions).
                if(density.isFinite() && density>0f){
                    SideEffect { pxPerDp = density }
                    CompositionLocalProvider(LocalDensity provides Density(density, fontScale)) {
                        Box(Modifier.size(640.dp, height.intValue.dp).testTag("evidence-stage")) {
                            MaterialTheme(colorScheme = darkColorScheme(primary = Color.White)) {
                                EditorScreen(initial, changed::set, {}, {}, engine)
                            }
                        }
                    }
                }
            }
        }
        rule.waitUntil(10_000){
            rule.onAllNodesWithContentDescription("Timeline ruler.",substring=true).fetchSemanticsNodes().any {
                it.boundsInRoot.width>8 && it.boundsInRoot.height>8
            }
        }
        if (initialFixture == null && !arrangementFixture && !emptyFixture) {
            // Open this known populated clip through the actual documented double-tap.
            // The separate arrangement split test exercises single-tap context actions.
            pianoRowPoint(1075L).let { at -> desc("MIDI arrangement.").performTouchInput { doubleClick(at) } }
            awaitDesc("Piano roll.")
            roll.assertIsDisplayed()
        }
    }

    // Opt-in on the ephemeral Actions emulator only: do not leave test screenshots on a developer's device.
    private fun visualEvidence(label: String) {
        if (InstrumentationRegistry.getArguments().getString("minidawEvidence") != "true") return
        saveEvidence(label,rule.onNodeWithTag("evidence-stage").captureToImage().asAndroidBitmap())
    }
    private fun dialogEvidence(label:String){
        if (InstrumentationRegistry.getArguments().getString("minidawEvidence") != "true") return
        val image=checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        saveEvidence(label,image)
    }
    // Editor fixtures override LocalDensity in the 640dp stage; an Android Dialog
    // is a separate native window and measures in its actual display density.
    private data class DialogTargetGeometry(val bounds:androidx.compose.ui.geometry.Rect,val shift:Offset,val density:Float){
        val screenPoint get()=bounds.center+shift
    }
    private fun focusedDialogGeometry(label:String):DialogTargetGeometry{
        val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
        var stable:DialogTargetGeometry?=null
        // Compose can expose laid-out dialog semantics before Android finishes
        // transferring native WindowManager focus (#68). Do not measure the
        // outgoing Activity, previous modal or keyboard, or re-tap the action.
        rule.waitUntil(10_000){
            val target=rule.onAllNodes(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog()))
                .fetchSemanticsNodes().singleOrNull()
            val bounds=target?.boundsInWindow
            val measured=if(bounds!=null&&bounds.width>0f&&bounds.height>0f)rule.runOnIdle{
                val decor=rule.activity.window.decorView
                val focused=android.view.inspector.WindowInspector.getGlobalWindowViews().singleOrNull{
                    it.hasWindowFocus()&&it.isAttachedToWindow&&it.isShown
                }
                if(focused==null||focused===decor||decor.hasWindowFocus())null else {
                    val screen=IntArray(2);val window=IntArray(2)
                    focused.getLocationOnScreen(screen);focused.getLocationInWindow(window)
                    val density=focused.resources.displayMetrics.density
                    if(density.isFinite()&&density>0f)
                        DialogTargetGeometry(bounds,Offset((screen[0]-window[0]).toFloat(),(screen[1]-window[1]).toFloat()),density)
                    else null
                }
            }else null
            val native=if(measured!=null)automation.rootInActiveWindow else null
            // Ensure that Android's active accessibility window is this actual
            // modal, not a Compose node still attached to another window. Its
            // visible label must lie in the calculated physical button bounds.
            val verified=measured?.takeIf { geometry ->
                // Compose virtual accessibility providers need not implement
                // findAccessibilityNodeInfosByText. Walk the real native tree
                // as the CI failure diagnostics do, with a bounded budget.
                var budget=256
                fun containsTarget(child:android.view.accessibility.AccessibilityNodeInfo?,depth:Int):Boolean{
                    if(child==null||depth>24||budget--<=0)return false
                    if(child.isEnabled&&child.isVisibleToUser&&(child.text?.toString()==label||child.contentDescription?.toString()==label)){
                        val r=android.graphics.Rect();child.getBoundsInScreen(r)
                        if(!r.isEmpty&&
                            (r.exactCenterX()-geometry.shift.x) in geometry.bounds.left..geometry.bounds.right&&
                            (r.exactCenterY()-geometry.shift.y) in geometry.bounds.top..geometry.bounds.bottom)return true
                    }
                    for(i in 0 until child.childCount){
                        if(budget<=0)break
                        if(containsTarget(child.getChild(i),depth+1))return true
                    }
                    return false
                }
                native!=null&&native.packageName?.toString()==rule.activity.packageName&&containsTarget(native,0)
            }
            val ready=verified!=null&&verified==stable
            stable=verified
            ready
        }
        val geometry=checkNotNull(stable){"No stable focused dialog for $label"}
        dialogAction(label).assertIsDisplayed().assertIsEnabled()
        android.util.Log.i("MiniDawFrame","Focused dialog target $label: native density=${geometry.density}, synthetic stage density=$pxPerDp, physical point=${geometry.screenPoint}")
        return geometry
    }
    private fun saveEvidence(label:String,image:Bitmap) {
        val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$label.png"); put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/minidaw-ui-evidence/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null); throw e
        }
    }

    private data class Ink(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val middle get() = Offset((left + right) / 2f, (top + bottom) / 2f)
    }

    // Find the rendered first track by its pink ink. Gray ruler, white playhead,
    // row labels and keyboard cannot satisfy this test; it does not depend on fixed pitch-row pixels.
    private fun isNote(c: Color) = c.red > .4f && c.red > c.green * 1.35f && c.blue > c.green * 1.13f
    private fun ink(): Ink? {
        val pixels = roll.captureToImage().toPixelMap()
        var l = pixels.width; var t = pixels.height; var r = -1; var b = -1
        for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
            if (isNote(pixels[x, y])) {
                l = minOf(l, x); t = minOf(t, y); r = maxOf(r, x); b = maxOf(b, y)
            }
        }
        return if (r < 0) null else Ink(l, t, r, b)
    }
    private val arrangementRuler get()=rule.onNodeWithContentDescription(
        "Timeline ruler. Tap to seek. Drag the playhead to scrub or drag elsewhere to scroll."
    )

    private fun waitForInk(): Ink {
        var found: Ink? = null
        try {
            rule.waitUntil(10_000) { found = ink(); found != null }
        }catch(e:Throwable){
            runCatching{visualEvidence("missing-note-ink-"+java.lang.System.nanoTime())}
            runCatching{android.util.Log.e("MiniDawFrame","Missing rendered note: viewport=${visible(roll)} bounds=${roll.fetchSemanticsNode().boundsInRoot} notes=${changed.get().notes().take(5)}",e)}
            throw e
        }
        return checkNotNull(found)
    }

    @Test fun importedChannelsKeepRailActionsReachableAndOnlyDeliberateTapsInsertNotes() {
        val source=MidiEditor(MidiProject.blank("Imported channels"))
        val piano=source.project.tracks.first().id
        val later=source.addTrack("Later channel",4)
        source.insertNote(piano,0,60,960L,3840L,100)
        source.insertNote(later,4,72,960L,3840L,100)
        source.setControl(piano,0,1100L,64,100)
        source.setControl(piano,0,3300L,64,0)
        source.moveTrack(later,0)
        val imported=MidiCodec.read(MidiCodec.write(source.project))
        enter(initialFixture=imported)
        val timeline=desc("MIDI arrangement.")
        val row=desc("Track 1: Piano").assertIsDisplayed()
        val pedal=desc("Existing Sustain CC64 on channel 1").assertIsDisplayed()
        assertTrue(row.fetchSemanticsNode().boundsInRoot.bottom<=pedal.fetchSemanticsNode().boundsInRoot.top+1)
        railShow("Channel 5 settings")
        val laterRow=railShow("Track 2: Later channel")
        val laterHeader=desc("Channel 5 settings").fetchSemanticsNode().boundsInRoot
        assertIndependentSharedRow(laterHeader,laterRow.fetchSemanticsNode().boundsInRoot)
        railShow("Track 1: Piano")

        fun openClip(){
            railShow("Track 1: Piano")
            val view=visible(timeline)
            val bounds=timeline.fetchSemanticsNode().boundsInRoot
            val y=row.fetchSemanticsNode().boundsInRoot.center.y-bounds.top
            timeline.performTouchInput{click(Offset(((1920L-view.left)/view.span*width).toFloat(),y))}
            awaitDesc("Edit")
        }

        openClip()
        row.performTouchInput{click(center)}
        rule.onNode(hasText("Delete channel 1") and hasAnyAncestor(isDialog())).assertDoesNotExist()
        dialogAction("Delete track").performScrollTo().assertIsEnabled()
        rule.onNode(hasText("Volume") and hasAnyAncestor(isDialog())).performScrollTo().assertIsEnabled()
        roll.assertDoesNotExist()
        rule.onNodeWithContentDescription("Close menu").performClick()
        railShow("Add channel").assertIsEnabled().performClick()
        rule.onNodeWithText("Create MIDI channel").assertIsDisplayed()
        rule.onNodeWithText("Cancel").performClick()

        openClip()
        desc("Edit").performClick()
        awaitDesc("Piano roll.")
        val before=changed.get().notes().size
        val initialView=visible(roll)
        roll.performTouchInput{
            val x=initialView.gutter+((1920L-initialView.offset-initialView.left)/initialView.span*(width-initialView.gutter)).toFloat()
            down(Offset(x,height*.82f))
            moveBy(Offset(0f,-6f*pxPerDp))
            up()
        }
        rule.runOnIdle{assertEquals(before,changed.get().notes().size)}
        val view=visible(roll)
        roll.performTouchInput{
            val x=view.gutter+((1920L-view.offset-view.left)/view.span*(width-view.gutter)).toFloat()
            click(Offset(x,height*.82f))
        }
        rule.waitUntil(10_000){changed.get().notes().size==before+1}
        desc("Hide transport").assertDoesNotExist()
        desc("Swipe down to close piano roll").assertDoesNotExist()
    }

    @Test fun velocityUsesLargeScreenAreaWithFixedTransportAndLargeText() {
        val height = mutableIntStateOf(350)
        enter(height = height, fontScale = 1.8f)
        desc("Swipe up to show piano keyboard").assertDoesNotExist()
        desc("Live piano keyboard.").assertDoesNotExist()
        val closed=desc("Swipe up to show velocity lane").assertHasClickAction()
        desc("Velocity lane.").assertDoesNotExist()
        val closedRoll=roll.fetchSemanticsNode().boundsInRoot
        val g=closed.fetchSemanticsNode().boundsInRoot
        desc("Swipe down to close piano roll").assertDoesNotExist()
        desc("Hide transport").assertDoesNotExist()
        desc("Back to arrangement").assertDoesNotExist()
        val side=desc("Open settings drawer").fetchSemanticsNode().boundsInRoot
        for ((label,h) in listOf("velocity" to g,"settings" to side)) {
            assertTrue("$label must be a reachable corner target, not a full-width bar: $h",
                h.width in (47f*pxPerDp-1)..(56f*pxPerDp+1) && h.height >= 46f*pxPerDp-1)
        }
        assertTrue("Hidden velocity must not reserve a lane below piano roll: $g / $closedRoll",
            g.bottom <= closedRoll.bottom+2 && g.top < closedRoll.bottom && g.center.x < closedRoll.left+closedRoll.width*.25f)
        assertTrue("A closed drawer must not reserve a strip outside the roll: $side / $closedRoll",
            side.center.x <= closedRoll.right+1 && side.center.x > closedRoll.center.x && side.center.y in closedRoll.top..closedRoll.bottom)
        visualEvidence("default-roll-overlay-grips")
        closed.performTouchInput { down(center);moveBy(Offset(0f,-52f*pxPerDp));up() }
        for (h in listOf(350, 280, 205, 350)) {
            rule.runOnIdle { height.intValue = h }
            val r = roll.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val v = desc("Velocity lane.").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val p = desc("Play project").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("roll collapsed at ${h}dp: $r", r.height >= (if(h<=205)40f else 75f) * pxPerDp)
            assertTrue("velocity collapsed at ${h}dp: $v", v.height >= 24f * pxPerDp)
            assertTrue("stack out of order: $r / $v / $p", r.bottom <= v.top + 1 && v.bottom <= p.top + 1)
        }
        val grip = desc("Velocity options")
        fun resize(label: String) {
            val action = grip.fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == label }
            rule.runOnIdle { assertTrue(action.action()) }
        }
        val oldHeight = desc("Velocity lane.").fetchSemanticsNode().boundsInRoot.height
        resize("Make panel taller")
        val newHeight = desc("Velocity lane.").fetchSemanticsNode().boundsInRoot.height
        assertTrue("resize action must move boundary", newHeight > oldHeight + 1)
        desc("Play project").assertIsDisplayed()
        grip.performClick()
        rule.onNodeWithText("Expand velocity").performScrollTo().performClick()
        val expanded = desc("Velocity lane.").fetchSemanticsNode().boundsInRoot.height
        val measuredStage=rule.onNodeWithTag("evidence-stage").fetchSemanticsNode().boundsInRoot.height
        visualEvidence("velocity-expanded")
        val usable=expanded+roll.fetchSemanticsNode().boundsInRoot.height
        val diagnostic="expanded px=$expanded; measured stage px=$measuredStage; configured 350dp px=${350f*pxPerDp}; roll+velocity px=$usable; usableRatio=${expanded/usable}; density=$pxPerDp"
        android.util.Log.i("MiniDawFrame", "velocity-large-text $diagnostic")
        assertTrue("velocity must expand over most of the editor: $diagnostic", expanded >= 350f * pxPerDp * .65f)
        grip.performClick()
        rule.onNodeWithText("Restore velocity height").performScrollTo().performClick()
        val reduced = desc("Velocity lane.").fetchSemanticsNode().boundsInRoot.height
        assertTrue("expanded panel must restore", reduced < expanded)
        desc("Play project").assertIsDisplayed()
        grip.performClick()
        rule.onNodeWithText("Hide velocity lane").performScrollTo().performClick()
        desc("Velocity lane.").assertDoesNotExist()
        desc("Live piano keyboard.").assertDoesNotExist()
        roll.assertIsDisplayed()
    }

    @Test fun holdAndDragEndOfShortNoteUpdatesOnlyDurationAndSupportsUndoRedo() {
        enter(duration = 48L)
        val original = changed.get().notes().single()
        val body = waitForInk()
        assertTrue("fixture must exercise a note shorter than old 14dp resize cutoff", body.right - body.left < 14f * pxPerDp)
        // Pixel scan gives integer pixel indices, not the geometric end of a
        // ~five-pixel note. The last coloured pixel may sit in the middle (move)
        // zone after responsive rail/inset changes alter fractional alignment.
        // Keep the original raster-edge touch, not a manufactured exterior
        // target. Measure the actual production rect to diagnose and assert
        // classification under the subpixel guard. This is an unselected short note.
        val view=visible(roll)
        val gridWidth=roll.fetchSemanticsNode().boundsInRoot.width-view.gutter
        fun x(tick:Long)=(view.gutter+(tick-view.left)/view.span*gridWidth).toFloat()
        val left=x(original.startTick)
        val end=maxOf(left+1.4f,x(original.endTick))
        assertTrue("Short fixture must remain below the old 14dp cutoff",end-left<14f*pxPerDp)
        assertTrue("Rendered note pixels must match the measured endpoint: ink=$body, rect=$left..${end}",
            body.left>=left-2f&&body.right+1<=end+2f&&body.right+1>left&&kotlin.math.abs((body.right+1)-end)<=2f)
        val edge = Offset(body.right.toFloat(), body.middle.y)
        assertTrue("Physical raster edge must be close to the rendered endpoint",kotlin.math.abs(edge.x-end)<=2f)
        val part=horizontalResizePart(left,end,edge.x,14f*pxPerDp)
        android.util.Log.i("MiniDawShortEdge","density=$pxPerDp, viewport=$view, grid=$gridWidth, rendered=$body, true=$left..$end, target=$edge, classified=$part")
        visualEvidence("short-note-real-endpoint-before-hold")
        assertEquals("Visible right raster pixel must be routed to the right endpoint",game.papiano.midieditor.midi.NoteTransform.RIGHT,part)
        roll.performTouchInput {
            down(edge); advanceEventTime(750); moveBy(Offset(20 * pxPerDp, 0f))
            moveBy(Offset(65 * pxPerDp, 0f)); up()
        }
        rule.waitUntil(10_000) { changed.get().notes().singleOrNull()?.endTick?.let { it > original.endTick } == true }
        val edited = changed.get().notes().single()
        android.util.Log.i("MiniDawShortEdge","actual start/end: ${original.startTick}..${original.endTick} -> ${edited.startTick}..${edited.endTick}")
        visualEvidence("short-note-real-endpoint-after-hold")
        assertEquals(original.startTick, edited.startTick); assertEquals(original.key, edited.key)
        assertEquals(original.channel, edited.channel); assertEquals(original.velocity, edited.velocity)
        assertEquals(original.onEventId, edited.onEventId)
        fun history(action: String) {
            desc(action).assertIsEnabled().performClick()
        }
        history("Undo"); rule.waitUntil(10_000) { changed.get().notes().single()==original }
        history("Redo"); rule.waitUntil(10_000) { changed.get().notes().single()==edited }
    }

    /** Independent SMF scanner: count note-ons/offs even if an unpaired event
     * would have been silently omitted by the editor note projection. */
    private fun rawNoteCounts(bytes: ByteArray): Pair<Int, Int> {
        val buffer = java.nio.ByteBuffer.wrap(bytes)
        assertEquals(0x4D546864, buffer.int)
        val headerLength = buffer.int
        val tracks = buffer.getShort(10).toInt() and 65535
        buffer.position(8 + headerLength)
        var on = 0; var off = 0
        fun u8() = buffer.get().toInt() and 255
        fun vlq(): Int {
            var n = 0
            do { val b = u8(); n = (n shl 7) or (b and 127); if (b < 128) return n } while (true)
        }
        repeat(tracks) {
            assertEquals(0x4D54726B, buffer.int)
            val length = buffer.int
            val end = buffer.position() + length
            var running = -1
            while (buffer.position() < end) {
                vlq()
                val first = u8()
                val status = if (first >= 128) first else { buffer.position(buffer.position() - 1); running }
                when {
                    status == 0xFF -> { u8(); val size = vlq(); buffer.position(buffer.position() + size); running = -1 }
                    status == 0xF0 || status == 0xF7 -> { val size = vlq(); buffer.position(buffer.position() + size); running = -1 }
                    status in 0x80..0xEF -> {
                        running = status
                        u8()
                        val cmd = status and 0xF0
                        if (cmd != 0xC0 && cmd != 0xD0) {
                            val second = u8()
                            if (cmd == 0x90 && second > 0) on++
                            if (cmd == 0x80 || (cmd == 0x90 && second == 0)) off++
                        }
                    }
                    else -> error("Invalid event status $status")
                }
            }
            assertEquals(end, buffer.position())
        }
        return on to off
    }

    @Test fun movingNoteErasesOldInkWhileFingerIsStillDownAndCommitsOnce() {
        enter(duration = 720L)
        val original = changed.get().notes().single()
        val before = waitForInk()
        val distance = maxOf(110f * pxPerDp, (before.right - before.left) * 2f)
        roll.performTouchInput {
            down(before.middle); moveBy(Offset(distance / 2, 0f)); moveBy(Offset(distance / 2, 0f))
        }
        // Pointer remains held across injection blocks. Inspect the actual display before UP;
        // a final model assertion alone misses the double-ink defect.
        try {
            rule.waitUntil(5_000) { ink()?.let { it.left > before.right + 2 } == true }
        } finally { roll.performTouchInput { up() } }
        // First observable draw following release must use either the optimistic
        // destination or the committed one, not an empty or old-source sample.
        val releasedInk=ink()
        assertNotNull("No blank preview in the first observed release frame",releasedInk)
        assertTrue("Old note must not return during revision preparation: $releasedInk",releasedInk!!.left>before.right+2)
        rule.waitUntil(10_000) { changed.get().notes().singleOrNull()?.startTick?.let { it > original.startTick } == true }
        val after = changed.get().notes().single()
        assertEquals(original.onEventId, after.onEventId)
        assertEquals(original.endTick - original.startTick, after.endTick - after.startTick)
        assertEquals(original.key, after.key)
        rule.waitUntil(5_000) { ink()?.let { it.left > before.right + 2 } == true }
        assertEquals("no duplicate attack or release in exported MIDI", 1 to 1, rawNoteCounts(MidiCodec.write(changed.get())))
        // Drag out then back: no effective tick/pitch change and no extra undo entry.
        val newInk = waitForInk()
        roll.performTouchInput {
            down(newInk.middle); moveBy(Offset(35f * pxPerDp, 0f)); moveTo(newInk.middle); up()
        }
        rule.waitForIdle()
        assertEquals(1 to 1, rawNoteCounts(MidiCodec.write(changed.get())))
        desc("Undo").assertIsEnabled().performClick()
        rule.waitUntil(10_000) { changed.get().notes().singleOrNull() == original }
        assertEquals(1 to 1, rawNoteCounts(MidiCodec.write(changed.get())))
    }

    @Test fun movingMarkedAreaMovesItsEmptySpaceAndBothNotesAsOneUndo() {
        enter(duration = 240L, secondNote = true)
        val originalProject=changed.get()
        val original = originalProject.notes().sortedBy { it.startTick }
        val before = waitForInk()
        val pad = 7f * pxPerDp
        val a = Offset(before.left - pad, before.top - pad)
        val b = Offset(before.right + pad, before.bottom + pad)
        val center = before.middle // no note lives between the two pitches
        val delta = b.x - a.x + pad * 4
        // Sample a patch of the actual empty space: preserve the original center pixel
        // (which may sit on an antialiased key/beat line), plus eight nearby points.
        // A moved marquee must disappear at its source AND appear at its destination.
        val probes=listOf(-3f,0f,3f).flatMap{dx->listOf(-3f,0f,3f).map{dy->center+Offset(dx*pxPerDp,dy*pxPerDp)}}
        val destinations=probes.map{it+Offset(delta,0f)}
        fun sample(pixels:androidx.compose.ui.graphics.PixelMap,points:List<Offset>)=points.map{p->pixels[p.x.toInt(),p.y.toInt()].red}
        val baseline=roll.captureToImage().toPixelMap()
        val originalGrid=baseline[center.x.toInt(),center.y.toInt()].red
        val originalSource=sample(baseline,probes)
        val originalDestination=sample(baseline,destinations)
        fun flat(v:Float)=kotlin.math.abs(v-21f/255f)<.001f||kotlin.math.abs(v-9f/255f)<.001f
        assertTrue("fixture must contain actual flat source-grid pixels",originalSource.count(::flat)>=3)
        assertTrue("fixture must contain actual flat destination-grid pixels",originalDestination.count(::flat)>=3)
        fun tolerance(base:Float)=if(flat(base))2f/255f else .018f
        visualEvidence("frame-before")
        roll.performTouchInput {
            down(a); advanceEventTime(750); moveTo(b); up()
        }
        rule.waitUntil(10_000) { rule.onAllNodesWithContentDescription("Copy").fetchSemanticsNodes().isNotEmpty() }
        try{
            rule.waitUntil(5_000) {
                val pixels=roll.captureToImage().toPixelMap()
                sample(pixels,probes).zip(originalSource).all{(selected,base)->selected-base>.05f}
            }
            val selectedPixels=roll.captureToImage().toPixelMap()
            sample(selectedPixels,destinations).zip(originalDestination).forEachIndexed{i,(actual,base)->
                assertEquals("unselected destination sample $i",base,actual,tolerance(base))
            }
            visualEvidence("frame-selected-original")
        }catch(e:Throwable){runCatching{visualEvidence("frame-selection-failure")};throw e}
        val dragStart = Offset(center.x, b.y - 1.5f * pad)
        roll.performTouchInput { down(dragStart); moveBy(Offset(delta * .5f, 0f)); moveBy(Offset(delta * .5f, 0f)) }
        try {
            rule.waitUntil(5_000) { ink()?.let { it.left > before.right } == true }
            val pixels=roll.captureToImage().toPixelMap()
            visualEvidence("frame-during-drag")
            assertSame("Dragging is a preview until the finger is released",originalProject,changed.get())
            assertEquals("old gray selection fill must move too",originalGrid,pixels[center.x.toInt(),center.y.toInt()].red,.018f)
            sample(pixels,probes).zip(originalSource).forEachIndexed{i,(actual,base)->
                assertEquals("old marquee sample $i must return to its original grid value",base,actual,tolerance(base))
            }
            sample(pixels,destinations).zip(originalDestination).forEachIndexed{i,(actual,base)->
                assertTrue("translated empty selection sample $i has no marquee tint: $actual vs $base",actual-base>.05f)
            }
        } catch(e:Throwable){runCatching{visualEvidence("frame-during-drag-failure")};throw e}
        finally { roll.performTouchInput { up() } }
        rule.waitUntil(10_000) { changed.get().notes().all { it.startTick > original.last().startTick } }
        val moved = changed.get().notes().sortedBy { it.startTick }
        assertEquals(2, moved.size)
        val offset = moved.first().startTick - original.first().startTick
        for ((n, m) in original.zip(moved)) {
            assertEquals(n.startTick + offset, m.startTick); assertEquals(n.endTick + offset, m.endTick)
            assertEquals(n.onEventId, m.onEventId);assertEquals(n.offEventId,m.offEventId);assertEquals(n.channel,m.channel)
            assertEquals(n.key, m.key); assertEquals(n.velocity, m.velocity)
        }
        assertEquals("no duplicate MIDI events after moving a marked frame",2 to 2,rawNoteCounts(MidiCodec.write(changed.get())))
        desc("Undo").assertIsEnabled().performClick()
        rule.waitUntil(10_000) { changed.get().notes().sortedBy { it.startTick } == original }
        assertEquals(2 to 2,rawNoteCounts(MidiCodec.write(changed.get())))
    }


    @Test fun noOpVelocityGestureDoesNotPinBarToOldOnsetWhenRollNoteMoves() {
        enter()
        desc("Swipe up to show velocity lane").performClick()
        val lane = desc("Velocity lane.")
        // Opening the clip now deterministically puts the playhead at the old
        // note's onset. A full-height *white cursor* isn't a ghost velocity bar.
        // Move it somewhere else using the same accessible command as the user.
        fun seekDialog() {
            desc("Editing tools").performClick()
            rule.onNodeWithText("View").performScrollTo().performClick()
            rule.onNodeWithText("Seek to tick").performScrollTo().performClick()
        }
        val tick=rule.onNode(hasSetTextAction() and hasText("Tick"))
        seekDialog()
        tick.performTextClearance();tick.performTextInput("480")
        rule.onNodeWithText("Seek").performClick()
        rule.waitUntil(10_000){rule.onAllNodes(hasContentDescription("Editing tools") and isEnabled()).fetchSemanticsNodes().isNotEmpty()}
        seekDialog()
        tick.assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.EditableText,androidx.compose.ui.text.AnnotatedString("480")))
        rule.onNodeWithText("Cancel").performClick()

        val originalProject=changed.get()
        val original=originalProject.notes().single()
        val old = waitForInk()
        val rollNode=roll.fetchSemanticsNode()
        val rollLeft = rollNode.boundsInRoot.left
        val laneNode = lane.fetchSemanticsNode()
        val laneBounds = laneNode.boundsInRoot
        val laneLeft = laneBounds.left
        val view=laneNode.config[EditorViewportKey]
        val gutter=view.gutter
        val gripRight=desc("Velocity options").fetchSemanticsNode().boundsInRoot.right-laneLeft
        assertTrue("Velocity grip must not overlap editable time canvas: grip=$gripRight, gutter=$gutter",
            gripRight<=gutter+1f)
        val rollView=rollNode.config[EditorViewportKey]
        assertEquals("Piano roll and velocity must align their grid origins",
            rollLeft+rollView.gutter,laneLeft+gutter,1f)
        fun laneX(projectTick:Long)=gutter+((projectTick-view.offset-view.left)/view.span*(laneBounds.width-gutter)).toFloat()
        val oldX=laneX(original.startTick+view.offset)
        assertEquals("Rendered note onset must match the velocity lane",oldX,old.left+rollLeft-laneLeft,2f)
        val cursorX=laneX(480)
        data class LaneInk(val above:Int,val below:Int,val fullHeight:Int,val bar:Int)
        fun laneInk(pm:androidx.compose.ui.graphics.PixelMap,x:Float):LaneInk {
            val top=(pm.height*.07f).toInt()
            val bottom=(pm.height*.86f).toInt()
            val mid=x.toInt()
            var above=0;var below=0;var fullHeight=0;var bar=0
            fun white(c:Color)=c.red>.82f&&c.green>.82f&&c.blue>.82f
            // A 1.5px marker may occupy two antialiased pixels, neither fully white.
            fun marker(c:Color)=c.red>.55f&&c.green>.55f&&c.blue>.55f&&
                kotlin.math.abs(c.red-c.green)<.08f&&kotlin.math.abs(c.green-c.blue)<.08f
            for(pos in (mid-3).coerceAtLeast(0)..(mid+3).coerceAtMost(pm.width-1)){
                val high=pm[pos,top];val low=pm[pos,bottom]
                if(marker(high))above++
                if(marker(low))below++
                if(marker(high)&&marker(low))fullHeight++
                if((isNote(low)||white(low))&&!marker(high))bar++
            }
            return LaneInk(above,below,fullHeight,bar)
        }
        var lastDiagnostic=""
        fun barAt(pm:androidx.compose.ui.graphics.PixelMap,x:Float)=laneInk(pm,x).bar>0
        fun checkCursor(pm:androidx.compose.ui.graphics.PixelMap):Boolean{
            val mark=laneInk(pm,cursorX)
            // At least one same-column full-height white pixel must be visible.
            return mark.fullHeight>0&&mark.bar==0
        }
        try {
            rule.waitUntil(5_000) {
                val pm=lane.captureToImage().toPixelMap()
                lastDiagnostic="initial oldX=$oldX ${laneInk(pm,oldX)} cursorX=$cursorX ${laneInk(pm,cursorX)}"
                checkCursor(pm)&&barAt(pm,oldX)
            }
        }catch(e:Throwable){
            android.util.Log.e("MiniDawFrame",lastDiagnostic,e);runCatching{visualEvidence("velocity-noop-before-failure")};throw e
        }
        visualEvidence("velocity-noop-before")
        // 100 is the current velocity. There must be no revision just to clear a preview.
        lane.performTouchInput { click(Offset(oldX, height * (1f - 100f / 127f))) }
        rule.waitUntil(10_000){rule.onAllNodesWithText("Saving…").fetchSemanticsNodes().isEmpty()}
        rule.runOnIdle {
            assertSame("No-op velocity must not publish a new project revision",originalProject,changed.get())
            assertEquals(original,changed.get().notes().single())
        }
        val noOpPixels=lane.captureToImage().toPixelMap()
        assertTrue("The selected no-op bar remains at the original onset: ${laneInk(noOpPixels,oldX)}",barAt(noOpPixels,oldX))
        val delta = 120f * pxPerDp
        roll.performTouchInput { down(old.middle); moveBy(Offset(delta / 2, 0f)); moveBy(Offset(delta / 2, 0f)) }
        try {
            rule.waitUntil(5_000) {
                val moved = ink()
                val pm=lane.captureToImage().toPixelMap()
                val newX=moved?.let{it.left+rollLeft-laneLeft}
                lastDiagnostic="drag old=$old oldX=$oldX ${laneInk(pm,oldX)} moved=$moved newX=$newX newInk=${newX?.let{laneInk(pm,it)}} cursorX=$cursorX ${laneInk(pm,cursorX)}"
                moved != null && moved.left > old.right && !barAt(pm,oldX) && barAt(pm,newX!!) && checkCursor(pm)
            }
            visualEvidence("velocity-noop-during-move")
        } catch(e:Throwable){
            android.util.Log.e("MiniDawFrame",lastDiagnostic,e)
            runCatching{visualEvidence("velocity-noop-drag-failure")}
            throw e
        } finally { roll.performTouchInput { up() } }
        rule.waitUntil(10_000) { changed.get().notes().single().startTick > original.startTick }
        val moved=changed.get().notes().single()
        assertEquals(original.onEventId,moved.onEventId)
        assertEquals(original.offEventId,moved.offEventId)
        assertEquals(original.key,moved.key);assertEquals(original.channel,moved.channel)
        assertEquals(original.velocity,moved.velocity)
        assertEquals(original.endTick-original.startTick,moved.endTick-moved.startTick)
        val rendered=waitForInk()
        assertTrue("Moved note must not leave old visible geometry",rendered.left>old.right)
        val finalX=rendered.left+rollLeft-laneLeft
        try{
            rule.waitUntil(5_000){
                val pm=lane.captureToImage().toPixelMap()
                lastDiagnostic="release oldX=$oldX ${laneInk(pm,oldX)} finalX=$finalX ${laneInk(pm,finalX)} cursorX=$cursorX ${laneInk(pm,cursorX)}"
                !barAt(pm,oldX)&&barAt(pm,finalX)&&checkCursor(pm)
            }
            visualEvidence("velocity-noop-after-move")
        }catch(e:Throwable){
            android.util.Log.e("MiniDawFrame",lastDiagnostic,e);runCatching{visualEvidence("velocity-noop-release-failure")};throw e
        }
        val bytes=MidiCodec.write(changed.get())
        assertEquals(1 to 1,rawNoteCounts(bytes))
        val wire=MidiCodec.read(bytes).notes().single()
        assertEquals(moved.startTick to moved.endTick,wire.startTick to wire.endTick)
        assertEquals(moved.key,wire.key);assertEquals(moved.channel,wire.channel);assertEquals(moved.velocity,wire.velocity)
    }

    @Test fun realAndroidVirtualPortRecordsSourceTimestampsAndProtectsOtherOwners() {
        assertTrue(engine.loadDefaultSoundFont());assertTrue(engine.start())
        val seed=MidiEditor(MidiProject.blank("Timestamp fixture"))
        val track=seed.project.tracks.single().id
        seed.insertNote(track,0,45,0,4800,39) // unrelated synthetic backing note
        enter(initialFixture=seed.project)
        // Device service registration happens asynchronously after test APK installation.
        val manager=checkNotNull(rule.activity.getSystemService(android.media.midi.MidiManager::class.java))
        fun ports():List<String> {
            @Suppress("DEPRECATION")
            return manager.devices.flatMap{d->d.ports.map{it.name.orEmpty()}}
        }
        try{rule.waitUntil(20_000){"Timestamp contract port" in ports()}}
        catch(e:Throwable){throw AssertionError("Virtual port not registered; Android MIDI discovered ${ports()}",e)}
        desc("Open settings drawer").performClick()
        rule.onNodeWithText("MIDI input").performScrollTo().performClick()
        val port=rule.onNodeWithText("Timestamp contract port",substring=true)
        port.performScrollTo().performClick()
        rule.waitUntil(15_000){TimestampTestDevice.output!=null}
        desc("Close settings drawer").performClick()
        desc("Live record MIDI").performClick()
        rule.onNodeWithText("Channel 1 ·",substring=true).performScrollTo().performClick()
        rule.mainClock.autoAdvance=false
        try {
            rule.onNodeWithText("Start recording").performTouchInput{click(center)}
            rule.waitUntil(15_000){
                rule.mainClock.advanceTimeByFrame()
                rule.onAllNodesWithContentDescription("Stop live recording").fetchSemanticsNodes().isNotEmpty()
            }
            val base=System.nanoTime()
            android.os.SystemClock.sleep(760)
            val receiver=checkNotNull(TimestampTestDevice.output)
            fun emit(ms:Long,vararg data:Int){
                val bytes=ByteArray(data.size){data[it].toByte()}
                receiver.send(bytes,0,bytes.size,base+ms*1_000_000L)
            }
            // One delayed burst. A dispatch-time recorder turns long, distinct notes into
            // nearly simultaneous events. All target CH1 although input uses several channels.
            emit(10,0x92,62,37);emit(60,0xb2,64,105)
            emit(110,0x93,62,109);emit(160,0x94,69,75)
            emit(210,0x82,62,0);emit(260,0xb8,123,0) // CH9 must not release CH4/5
            emit(460,0xb2,64,15);emit(610,0x83,62,0);emit(710,0x84,69,0)
            // Wait for the platform's asynchronous virtual port transport before stopping the take.
            // STOP drains any already-admitted messages from the independent UI queue.
            android.os.SystemClock.sleep(200)
            desc("Stop live recording").performTouchInput{click(center)}
            rule.waitUntil(15_000){
                rule.mainClock.advanceTimeByFrame()
                changed.get().tracks.size==2
            }
        }finally{rule.mainClock.autoAdvance=true}
        val recorded=changed.get()
        val take=recorded.tracks.single{recorded.isRecordedTake(it.id)}
        val wire=MidiCodec.read(MidiCodec.write(recorded))
        val notes=wire.notes().filter{it.key==62 || it.key==69}.sortedBy{it.startTick}
        assertEquals(listOf(37,109,75),notes.map{it.velocity})
        assertEquals(listOf(0,0,0),notes.map{it.channel})
        val ppq=wire.ppq.toLong()
        fun expectMs(ms:Long,delta:Long){assertTrue("expected ${ms}ms; got ${delta}ticks @ $ppq",
            kotlin.math.abs(delta-ms*ppq/500.0)<=1.1)}
        expectMs(100,notes[1].startTick-notes[0].startTick)
        expectMs(150,notes[2].startTick-notes[0].startTick)
        expectMs(200,notes[0].endTick-notes[0].startTick)
        expectMs(500,notes[1].endTick-notes[1].startTick)
        expectMs(550,notes[2].endTick-notes[2].startTick)
        val cc=take.events.mapNotNull{e->(e.message as? MidiMessage.Channel)?.takeIf{it.command==0xb0&&it.data1==64}?.let{e.tick to it.data2}}
        assertEquals(listOf(105,15),cc.map{it.second})
        expectMs(50,cc.first().first-notes[0].startTick)
        expectMs(400,cc.last().first-cc.first().first)
        assertEquals(seed.project.tracks.single(),recorded.tracks.first{it.id==track})
    }

    @Test fun playbackCompletionRewindsToZeroAndLiveRecordAloneShowsKeyboard() {
        assertTrue("Load test SoundFont: ${engine.lastError}", engine.loadDefaultSoundFont())
        assertTrue("Start emulator Android audio: ${engine.lastError}", engine.start())
        enter()
        desc("Live piano keyboard.").assertDoesNotExist()
        fun playing() = rule.onAllNodesWithContentDescription("Pause playback").fetchSemanticsNodes().isNotEmpty()
        fun stopped() = rule.onAllNodesWithContentDescription("Play project").fetchSemanticsNodes().isNotEmpty()
        repeat(2) { attempt ->
            val begin=android.os.SystemClock.elapsedRealtime()
            // Native audio/transport use elapsed real time. Advance Compose frames manually
            // only while audio is running, so test idleness cannot skip a short playback.
            rule.mainClock.autoAdvance=false
            try {
                desc("Play project").performTouchInput { click(center) }
                rule.waitUntil(15_000) { rule.mainClock.advanceTimeByFrame(); playing() }
                android.util.Log.i("MiniDawFrame","playback attempt=$attempt started_ms=${android.os.SystemClock.elapsedRealtime()-begin}")
                rule.waitUntil(15_000) { rule.mainClock.advanceTimeByFrame(); stopped() }
            } catch (e: Throwable) {
                android.util.Log.i("MiniDawFrame","playback attempt=$attempt elapsed_ms=${android.os.SystemClock.elapsedRealtime()-begin} audioReady=${engine.isReady} audioError=${engine.lastError}")
                runCatching { android.util.Log.i("MiniDawFrame",rule.onRoot().printToString()) }
                runCatching { visualEvidence("playback-failure-$attempt") }
                throw e
            } finally { rule.mainClock.autoAdvance=true }
            desc("Editing tools").performClick()
            rule.onNodeWithText("View").performScrollTo().performClick()
            rule.onNodeWithText("Seek to tick").performScrollTo().performClick()
            rule.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.EditableText, androidx.compose.ui.text.AnnotatedString("0")))
            rule.onNodeWithText("Cancel").performClick()
        }
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        desc("MIDI arrangement.").assertIsDisplayed()
        val original = changed.get()
        val sourceTrack = original.tracks.single().id
        fun recordDialog() {
            desc("Live record MIDI").performClick()
            rule.onNodeWithText("Record MIDI").assertIsDisplayed()
        }
        recordDialog()
        rule.onNodeWithText("Cancel").performClick()
        desc("MIDI arrangement.").assertIsDisplayed()
        assertEquals(original,changed.get())
        fun start() {
            recordDialog()
            rule.onNodeWithText("Channel 1 ·",substring=true).performScrollTo().performClick()
            // Recording intentionally emits continuous animation frames, just as playback.
            // Do not ask Espresso to find an idle point during an open-ended real take.
            rule.mainClock.autoAdvance=false
            rule.onNodeWithText("Start recording").performTouchInput{click(center)}
            rule.waitUntil(15_000) {
                rule.mainClock.advanceTimeByFrame()
                rule.onAllNodesWithContentDescription("Stop live recording").fetchSemanticsNodes().isNotEmpty()
            }
        }
        fun stopTake(expected:()->Boolean) {
            desc("Stop live recording").performTouchInput{click(center)}
            rule.waitUntil(15_000) {
                rule.mainClock.advanceTimeByFrame()
                expected() && rule.onAllNodesWithContentDescription("Live record MIDI").fetchSemanticsNodes().isNotEmpty()
            }
            rule.mainClock.autoAdvance=true
        }
        try{
            start()
            desc("MIDI arrangement.").assertIsDisplayed()
            roll.assertDoesNotExist()
            desc("Live piano keyboard.").assertIsDisplayed()
            desc("Track 1: Piano").performTouchInput { click(center) }
            rule.mainClock.advanceTimeByFrame()
            desc("Stop live recording").assertIsDisplayed()
            desc("MIDI arrangement.").assertIsDisplayed()
            rule.onNodeWithContentDescription("Edit").assertDoesNotExist()
            stopTake{changed.get()==original}
            assertEquals(original,changed.get())

            start()
            desc("MIDI arrangement.").assertIsDisplayed(); roll.assertDoesNotExist()
            desc("Live piano keyboard.").assertIsDisplayed()
            desc("Live piano keyboard.").performTouchInput { down(Offset(width*.55f,height*.88f)) }
            // A real split down/up gives the native wall-clock recorder actual held time.
            android.os.SystemClock.sleep(180)
            rule.mainClock.advanceTimeByFrame()
            desc("Live piano keyboard.").performTouchInput { up() }
            rule.mainClock.advanceTimeByFrame()
            runCatching{visualEvidence("live-record-arrangement")}
            stopTake{changed.get().notes().size==2&&changed.get().tracks.size==2}
        }catch(e:Throwable){
            android.util.Log.i("MiniDawFrame","recording diagnostics audioReady=${engine.isReady} error=${engine.lastError}")
            runCatching{android.util.Log.i("MiniDawFrame",rule.onRoot().printToString())}
            runCatching{visualEvidence("recording-failure")}
            throw e
        }finally{rule.mainClock.autoAdvance=true}
        desc("Live piano keyboard.").assertDoesNotExist()
        desc("MIDI arrangement.").assertIsDisplayed()
        roll.assertDoesNotExist()
        val recorded=changed.get()
        assertEquals(original.tracks.single(),recorded.tracks.first{it.id==sourceTrack})
        assertEquals(original.clipsForTrack(sourceTrack),recorded.clipsForTrack(sourceTrack))
        val take=recorded.tracks.single{it.id!=sourceTrack}
        assertEquals(listOf(0),take.channelNumbers)
        assertEquals(1,recorded.notes().count{it.trackId==take.id && it.channel==0})
        assertEquals(2 to 2, rawNoteCounts(MidiCodec.write(recorded)))
        // User can manually edit the original clip afterward, not via an auto navigation.
        pianoRowPoint(1075L).let { at -> desc("MIDI arrangement.").performTouchInput { click(at) } }
        awaitDesc("Edit")
        rule.onNodeWithContentDescription("Edit").performClick()
        awaitDesc("Piano roll.")
        roll.assertIsDisplayed()
    }


    @Test fun oneRulerTapPaintsMarkerAndActionsStayClearOfRulerAndSelectedRow() {
        enter(height=mutableIntStateOf(280),fontScale=1.8f,arrangementFixture=true)
        val r=arrangementRuler
        val timeline=desc("MIDI arrangement.")
        val snapshot=changed.get()
        // Screenshot the complete real stage, using its own Compose-root coordinates
        // for the ruler crop. This includes the independent playhead overlay. It avoids
        // both a ruler graphics-layer-only capture and an assumed device-window origin.
        val stage=rule.onNodeWithTag("evidence-stage")
        fun markerState()=r.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription]
        fun rulerImage(label:String?=null): Bitmap? {
            val bounds=r.fetchSemanticsNode().boundsInRoot
            val base=stage.fetchSemanticsNode().boundsInRoot
            val focused=rule.runOnIdle{rule.activity.window.decorView.hasWindowFocus()}
            if(!focused||bounds.width<8||bounds.height<8||base.width<8||base.height<8)return null
            val image=try{stage.captureToImage().asAndroidBitmap()}catch(e:IllegalArgumentException){
                android.util.Log.w("MiniDawFrame","Stage compositor capture not ready: base=$base ruler=$bounds",e)
                return null
            }
            val l=kotlin.math.ceil(bounds.left-base.left).toInt()
            val t=kotlin.math.ceil(bounds.top-base.top).toInt()
            val rr=kotlin.math.floor(bounds.right-base.left).toInt()
            val b=kotlin.math.floor(bounds.bottom-base.top).toInt()
            if(rr-l<8||b-t<8||l<0||t<0||rr>image.width||b>image.height||
                kotlin.math.abs(image.width-base.width)>2f||kotlin.math.abs(image.height-base.height)>2f){
                android.util.Log.w("MiniDawFrame","Ruler crop not fully visible: base=$base ruler=$bounds image=${image.width}x${image.height} crop=$l,$t,$rr,$b")
                return null
            }
            val crop=Bitmap.createBitmap(image,l,t,rr-l,b-t)
            val result=if(crop.config==Bitmap.Config.HARDWARE)crop.copy(Bitmap.Config.ARGB_8888,false)else crop
            if(result!=null && label!=null){
                android.util.Log.i("MiniDawFrame","$label marker=${markerState()} stage=$base ruler=$bounds crop=${result.width}x${result.height}")
                if(InstrumentationRegistry.getArguments().getString("minidawEvidence")=="true"){
                    saveEvidence("$label-stage",image)
                    saveEvidence("$label-crop",result)
                }
            }
            return result
        }
        fun brightPixelsNear(image:Bitmap,target:Int):Int {
            val pad=(7f*pxPerDp).toInt().coerceAtLeast(2)
            var count=0
            for(y in (image.height-pad*2).coerceAtLeast(0) until image.height)
                for(x in (target-pad).coerceAtLeast(0)..(target+pad).coerceAtMost(image.width-1)){
                    val n=image.getPixel(x,y)
                    if(android.graphics.Color.red(n)>204&&android.graphics.Color.green(n)>204&&android.graphics.Color.blue(n)>204)count++
                }
            return count
        }
        var initial:Bitmap?=null
        try {
            rule.waitUntil(10_000){
                val image=rulerImage()?:return@waitUntil false
                // At tick zero the left half-needle must already have rendered.
                // Do not accept a blank/splash/stale baseline as the reference.
                val ready=markerState()=="Grid tick 0"&&brightPixelsNear(image,0)>=2&&brightPixelsNear(image,image.width/2)<2
                if(ready)initial=image else image.recycle()
                ready
            }
        }catch(e:Throwable){
            rulerImage("ruler-baseline-failure")
            throw e
        }
        rulerImage("ruler-before-tap")
        r.assertIsDisplayed()
        val old=checkNotNull(initial)
        assertEquals("Grid tick 0",markerState())
        // The short needle is at the bottom of the ruler. Require the intended
        // committed tick independently before evaluating the actual changed pixels.
        r.performTouchInput { click(Offset(width*.502f,height-2f)) }
        try {
            rule.waitUntil(10_000){markerState()=="Grid tick 7680"}
        }catch(e:Throwable){
            rulerImage("ruler-marker-state-failure")
            android.util.Log.e("MiniDawFrame","Ruler semantic state after tap: ${markerState()}",e)
            throw e
        }
        rulerImage("ruler-after-tap")
        var maxInk=0
        try {
            rule.waitUntil(10_000){
                val next=rulerImage()?:return@waitUntil false
                val target=next.width/2
                val pad=(7f*pxPerDp).toInt().coerceAtLeast(2)
                var newInk=0
                if(old.width==next.width && old.height==next.height) {
                    for(y in (next.height-pad*2).coerceAtLeast(0) until next.height)
                        for(x in (target-pad).coerceAtLeast(0)..(target+pad).coerceAtMost(next.width-1)) {
                            val n=next.getPixel(x,y);val o=old.getPixel(x,y)
                            if(android.graphics.Color.red(n)>204 && android.graphics.Color.green(n)>204 &&
                                android.graphics.Color.blue(n)>204 && android.graphics.Color.red(n)-android.graphics.Color.red(o)>46)newInk++
                        }
                }
                next.recycle()
                maxInk=maxOf(maxInk,newInk)
                newInk>=2
            }
        }catch(e:Throwable){
            rulerImage("ruler-needle-pixel-failure")
            android.util.Log.e("MiniDawFrame","Needle pixels max=$maxInk, semantic marker=${markerState()}",e)
            throw e
        }finally{old.recycle()}
        visualEvidence("ruler-single-tap")
        assertEquals("seeking must not edit the project",snapshot,changed.get())
        pianoRowPoint(3072L).let { at -> timeline.performTouchInput { click(at) } }
        awaitDesc("Edit")
        val action=desc("Edit").fetchSemanticsNode().boundsInRoot
        val ruler=r.fetchSemanticsNode().boundsInRoot
        val row=desc("Track 1: Piano").fetchSemanticsNode().boundsInRoot
        assertTrue("Action labels must not sit over ruler: $action vs $ruler",action.top>=ruler.bottom-1f)
        assertTrue("Action labels must not mask selected clip row: $action vs $row",
            action.top>=row.bottom-1f || action.bottom<=row.top+1f)
        visualEvidence("arrangement-context-large-text")
    }

    @Test fun fractionalVerticalScrollPreservesPinnedRulerAndTapTarget(){
        val e=MidiEditor(MidiProject.blank("Scroll fixed header"))
        for(ch in 0..7){
            val row=if(ch==0)e.project.tracks.first().id else e.addTrack("Channel " +(ch+1),ch)
            e.createClip(row,0,1920);e.insertNote(row,ch,60+ch,480,720,80)
        }
        val original=e.project
        enter(height=mutableIntStateOf(240),fontScale=1.25f,initialFixture=original)
        val timeline=desc("MIDI arrangement.");val ruler=arrangementRuler
        val before=ruler.fetchSemanticsNode().boundsInRoot
        val viewportBefore=visible(timeline)
        val markerBefore=ruler.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription]
        val row=desc("Track 1: Piano")
        val rowBounds=row.fetchSemanticsNode().boundsInRoot
        // Use the complete composed stage: a child-only ruler capture masks overlap.
        val stage=rule.onNodeWithTag("evidence-stage")
        fun rulerPixels():IntArray{
            val r=ruler.fetchSemanticsNode().boundsInRoot
            val b=stage.fetchSemanticsNode().boundsInRoot
            val p=stage.captureToImage().asAndroidBitmap()
            val x=(r.left-b.left).roundToInt().coerceIn(0,p.width-1)
            val y=(r.top-b.top).roundToInt().coerceIn(0,p.height-1)
            val w=r.width.roundToInt().coerceIn(1,p.width-x)
            val h=r.height.roundToInt().coerceIn(1,p.height-y)
            val result=IntArray(w*h);p.getPixels(result,0,w,x,y,w,h);p.recycle()
            return result
        }
        fun ink(a:IntArray)=a.count{android.graphics.Color.red(it)>120&&android.graphics.Color.green(it)>120}
        var baseline=IntArray(0);var previous=IntArray(0)
        rule.waitUntil(10_000){
            val next=rulerPixels()
            val ready=ink(next)>20&&previous.contentEquals(next)
            previous=next;if(ready)baseline=next
            ready
        }
        // Touch the far right empty portion, move only vertically across half a row.
        // Verify actual measured row displacement; a no-op would be false green.
        timeline.performTouchInput{
            val start=Offset(width*.85f,height*.65f)
            down(start);moveBy(Offset(0f,-rowBounds.height*.23f));moveBy(Offset(0f,-rowBounds.height*.27f));advanceEventTime(150);up()
        }
        rule.waitUntil(5_000){row.fetchSemanticsNode().boundsInRoot.bottom<rowBounds.bottom-4f*pxPerDp}
        val afterRow=row.fetchSemanticsNode().boundsInRoot
        assertTrue("Partial row must still be visible",afterRow.height>1&&afterRow.bottom<rowBounds.bottom)
        assertEquals(before,ruler.fetchSemanticsNode().boundsInRoot)
        assertEquals(viewportBefore,visible(timeline))
        assertEquals(markerBefore,ruler.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription])
        val after=rulerPixels()
        if(!baseline.contentEquals(after)){
            // Preserve both full-stage crops at the failing frame, including the seam;
            // do not mask a row, allow a color tolerance, or retry the comparison.
            val w=before.width.roundToInt()
            val h=before.height.roundToInt()
            val first=baseline.indices.firstOrNull{it>=after.size||baseline[it]!=after[it]}
            android.util.Log.e("MiniDawRuler","rulerPx=${w}x${h} firstMismatch=$first " +
                "rowBefore=$rowBounds rowAfter=$afterRow marker=$markerBefore")
            if(InstrumentationRegistry.getArguments().getString("minidawEvidence")=="true" &&
                w>0 && h>0 && baseline.size==w*h && after.size==w*h){
                for((label,pixels) in listOf("before" to baseline,"after" to after)){
                    val bitmap=Bitmap.createBitmap(pixels,w,h,Bitmap.Config.ARGB_8888)
                    try{saveEvidence("ruler-fractional-scroll-$label",bitmap)}finally{bitmap.recycle()}
                }
            }
        }
        assertArrayEquals("No scrolled content can paint into the fixed header",baseline,after)
        ruler.performTouchInput{click(Offset(width*.502f,height-2f))}
        rule.waitUntil(10_000){ruler.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription]=="Grid tick 7680"}
        assertArrayEquals(MidiCodec.write(original),MidiCodec.write(changed.get()))
        visualEvidence("fractional-scroll-fixed-ruler")
    }

    @Test fun trackMuteSettingsStayScopedAndDoNotRewriteMidi(){
        val e=MidiEditor(MidiProject.blank("Track audibility"))
        val piano=e.project.tracks.first().id
        e.createClip(piano,0,1920);e.insertNote(piano,0,60,120,600,80)
        val hand=e.addTrack("Other hand",0)
        e.createClip(hand,0,1920);e.insertNote(hand,0,65,240,720,90)
        e.setControl(piano,0,0,7,73)
        val original=e.project
        enter(initialFixture=original)
        val row=desc("Track 1: Piano")
        val sibling=desc("Track 2: Other hand")
        fun menu(label:String)=rule.onNode(hasText(label) and hasAnyAncestor(isDialog()) and hasClickAction())
        row.performTouchInput{click(center)}
        roll.assertDoesNotExist()
        menu("Volume").assertExists()
        menu("Mute track").performScrollTo().performClick()
        rule.waitUntil(10_000){row.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription].contains("Muted")}
        assertFalse(sibling.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription].contains("Muted"))
        assertArrayEquals(MidiCodec.write(original),MidiCodec.write(changed.get()))
        if(rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty())row.performTouchInput{click(center)}
        menu("Unmute track").performScrollTo().performClick()
        rule.waitUntil(10_000){!row.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription].contains("Muted")}
        assertArrayEquals(MidiCodec.write(original),MidiCodec.write(changed.get()))
    }

    @Test fun actualArrangementClipSplitResizeMoveAndUndo() {
        enter(arrangementFixture = true)
        val arrangement = desc("MIDI arrangement.")
        fun performance() = MidiCodec.read(MidiCodec.write(changed.get())).notes().map {
            listOf(it.startTick, it.endTick, it.key.toLong(), it.velocity.toLong(), it.channel.toLong())
        }
        val original = performance()
        val clipTrack = changed.get().tracks.first().id
        fun clips() = changed.get().clipsForTrack(clipTrack).sortedBy { it.startTick }
        assertEquals(1, clips().size)
        fun selectAt(tick: Long) {
            pianoRowPoint(tick).let { at -> arrangement.performTouchInput { click(at) } }
        }
        fun apply(action: String, values: List<Pair<String,String>>) {
            awaitDesc(action)
            rule.onNodeWithContentDescription(action).assertHasClickAction().performScrollTo().performClick()
            for ((label, v) in values) {
                val field = rule.onNode(hasSetTextAction() and hasText(label))
                field.performScrollTo().performTextClearance()
                field.performTextInput(v.toString())
            }
            val revision = changed.get()
            rule.onNodeWithText("Apply").performClick()
            rule.waitUntil(10_000) { changed.get() !== revision }
        }
        // Two disjoint source notes, one consolidated clip, split between the notes.
        selectAt(3120L)
        apply("Split clip", listOf("Split tick" to "3120"))
        assertEquals("splitting must not alter audible MIDI", original, performance())
        assertEquals(listOf(960L to 3120L, 3120L to 4800L), clips().map { it.startTick to it.endTick })
        selectAt(3970L)
        apply("Resize clip", listOf("Start tick" to "3120", "End tick" to "4080"))
        assertTrue("trim must alter actual exported performance", performance().last()[1] == 4080L)
        assertEquals(4080L, clips().last().endTick)
        assertEquals("source must be non-destructive", 4800L, changed.get().notes().last().endTick)
        selectAt(3750L)
        apply("Resize clip", listOf("Start tick" to "3120", "End tick" to "4800"))
        assertEquals("extending restores previously hidden events", original, performance())
        assertEquals(4800L, clips().last().endTick)

        // Moving a clip's body after selection. Use exact gesture distance: 1 bar.
        selectAt(3950L)
        visualEvidence("arrangement-clips-before-move")
        val from = pianoRowPoint(3950L)
        val to = pianoRowPoint(3950L + 1920L)
        arrangement.performTouchInput { down(from); moveTo(to); up() }
        rule.waitUntil(10_000) { performance().last()[0] > 3360L }
        val moved = performance()
        assertEquals(original.first(), moved.first())
        assertTrue(clips().last().startTick > 3120L)
        assertEquals(1680L, clips().last().endTick - clips().last().startTick)
        assertEquals(1440L, moved.last()[1] - moved.last()[0])
        assertEquals(original.last().drop(2), moved.last().drop(2))
        desc("Undo").assertIsEnabled().performClick()
        rule.waitUntil(10_000) { performance() == original }
    }


    @Test fun sameChannelSiblingAndOneDedicatedSustainRowEditRealCc64() {
        enter(arrangementFixture = true)
        fun tools(label:String)=menuTool(label)
        openChannel(1)
        dialogAction("Add track to channel 1").performScrollTo().performClick()
        rule.onNode(hasSetTextAction()).performTextClearance()
        rule.onNode(hasSetTextAction()).performTextInput("Left Hand")
        rule.onNodeWithText("Create").performClick()
        rule.waitUntil(10_000) { changed.get().tracks.size == 2 }
        assertEquals(2, changed.get().tracks.size)
        assertTrue(changed.get().tracks.all { it.channelNumbers.toList() == listOf(0) })
        // A committed model is not proof that the previous native Dialog/IME
        // has finished returning focus to the arrangement. Verify that handoff,
        // then test ONE genuine Editing tools touch. Never retry the action.
        val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
        val started=android.os.SystemClock.elapsedRealtime()
        var stage="sibling committed"
        fun mark(value:String){
            stage=value
            android.util.Log.i("MiniDawFrame","Shared pedal +${android.os.SystemClock.elapsedRealtime()-started}ms: $stage")
        }
        fun shell(command:String)=android.os.ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand(command)).bufferedReader().use{it.readText()}
        fun imeFlags()=Regex("""\bmInputShown\s*=\s*(true|false)\b""")
            .findAll(shell("dumpsys input_method")).map{it.groupValues[1]}.toSet()
        try{
            mark("wait for selected rendered sibling and previous dialog to close")
            val sibling=desc("Track 2: Left Hand")
            val rowState=androidx.compose.ui.semantics.SemanticsProperties.StateDescription
            rule.waitUntil(10_000){
                rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() &&
                    rule.onAllNodesWithContentDescription("Track 2: Left Hand").fetchSemanticsNodes().singleOrNull()
                        ?.config?.let{it.contains(rowState)&&it[rowState]=="Selected, Channel 1"}==true
            }
            sibling.assertIsDisplayed().assertIsSelected()
            mark("wait for actual activity focus and IME hidden")
            var readySamples=0
            rule.waitUntil(10_000){
                val focusedAndHidden=rule.runOnIdle{
                    val decor=rule.activity.window.decorView
                    decor.hasWindowFocus() &&
                        androidx.core.view.ViewCompat.getRootWindowInsets(decor)
                            ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())==false
                }
                readySamples=if(focusedAndHidden&&imeFlags()==setOf("false"))readySamples+1 else 0
                readySamples>=2
            }
            val button=desc("Editing tools").assertIsDisplayed().assertIsEnabled()
            val bounds=button.fetchSemanticsNode().boundsInWindow
            val shift=rule.runOnIdle{
                val decor=rule.activity.window.decorView
                check(decor.hasWindowFocus()){"Activity lost focus before the tools touch"}
                val screen=IntArray(2);val window=IntArray(2)
                decor.getLocationOnScreen(screen);decor.getLocationInWindow(window)
                Offset((screen[0]-window[0]).toFloat(),(screen[1]-window[1]).toFloat())
            }
            check(bounds.width>0f&&bounds.height>0f){"Editing tools has empty bounds: $bounds"}
            val point=bounds.center+shift
            dialogEvidence("shared-pedal-before-tools-touch")
            mark("single physical Editing tools tap at $point")
            val down=android.os.SystemClock.uptimeMillis()
            fun touch(action:Int,time:Long){
                val event=android.view.MotionEvent.obtain(down,time,action,point.x,point.y,0)
                event.source=android.view.InputDevice.SOURCE_TOUCHSCREEN
                try{assertTrue("Android rejected Editing tools touch action=$action",automation.injectInputEvent(event,true))}
                finally{event.recycle()}
            }
            touch(android.view.MotionEvent.ACTION_DOWN,down)
            android.os.SystemClock.sleep(70)
            touch(android.view.MotionEvent.ACTION_UP,android.os.SystemClock.uptimeMillis())
            mark("wait for Arrangement tools modal")
            val title=hasText("Arrangement tools") and hasAnyAncestor(isDialog())
            rule.waitUntil(10_000){rule.onAllNodes(title).fetchSemanticsNodes().size==1}
            rule.onNode(title).assertIsDisplayed()
            mark("check direct channel actions are not duplicated in Arrangement tools")
            for(label in listOf("Add channel","Add track to channel 1","Sustain Pedal")){
                rule.onNode(hasText(label) and hasAnyAncestor(isDialog())).assertDoesNotExist()
            }
            dialogEvidence("shared-pedal-arrangement-tools")
            desc("Close menu").performClick()
            rule.waitUntil(10_000){rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() &&
                rule.runOnIdle{rule.activity.window.decorView.hasWindowFocus()}}
            mark("activate Add sustain pedal once in its channel menu")
            openChannel(1)
            dialogAction("Add sustain pedal").performScrollTo().assertIsDisplayed().assertIsEnabled()
            dialogEvidence("shared-pedal-before-add-touch")
            val addGeometry=focusedDialogGeometry("Add sustain pedal")
            assertTrue("Pedal menu target must retain a 48dp hit area", addGeometry.bounds.height>=48f*addGeometry.density-1f)
            val addPoint=addGeometry.screenPoint
            mark("physical Add pedal tap at $addPoint")
            val addDown=android.os.SystemClock.uptimeMillis()
            fun addTouch(action:Int,time:Long){
                val event=android.view.MotionEvent.obtain(addDown,time,action,addPoint.x,addPoint.y,0)
                event.source=android.view.InputDevice.SOURCE_TOUCHSCREEN
                try{assertTrue("Android rejected Add pedal touch action=$action",automation.injectInputEvent(event,true))}
                finally{event.recycle()}
            }
            addTouch(android.view.MotionEvent.ACTION_DOWN,addDown)
            android.os.SystemClock.sleep(70)
            addTouch(android.view.MotionEvent.ACTION_UP,android.os.SystemClock.uptimeMillis())
            mark("wait actual dedicated row commit and automatically revealed plus")
            rule.waitUntil(10_000){changed.get().tracks.size==3 && changed.get().sustainTrackForChannel(0)!=null}
            val dedicated=desc("Track 3: Sustain Pedal")
            val addClip=desc("Add clip to Sustain Pedal")
            rule.waitUntil(10_000){runCatching{dedicated.assertIsDisplayed().assertIsSelected();addClip.assertIsDisplayed().assertIsEnabled();true}.getOrDefault(false)}
            dedicated.assertIsSelected().assertIsDisplayed()
            addClip.assertIsDisplayed().assertIsEnabled()
            val rowBounds=dedicated.fetchSemanticsNode().boundsInWindow
            val clipBounds=addClip.fetchSemanticsNode().boundsInWindow
            val body=desc("MIDI arrangement.").fetchSemanticsNode().boundsInWindow
            assertTrue("New sustain row's plus must be physically visible without another manual scroll",
                clipBounds.height>=48f*pxPerDp-1f && clipBounds.top>=body.top-1f && clipBounds.bottom<=body.bottom+1f &&
                    clipBounds.center.y in rowBounds.top..rowBounds.bottom)
            dialogEvidence("shared-pedal-created-visible-plus")
        }catch(e:Throwable){
            android.util.Log.e("MiniDawFrame","Shared pedal failure at $stage (+${android.os.SystemClock.elapsedRealtime()-started}ms)",e)
            runCatching{dialogEvidence("shared-pedal-tools-failure")}
            runCatching{
                val windows=rule.runOnIdle{android.view.inspector.WindowInspector.getGlobalWindowViews().map{
                    "${it.javaClass.simpleName} focused=${it.hasWindowFocus()} shown=${it.isShown} ime="+
                        androidx.core.view.ViewCompat.getRootWindowInsets(it)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())
                }}
                android.util.Log.i("MiniDawFrame","Shared pedal windows=$windows; inputShown=${imeFlags()}")
            }
            runCatching{
                val roots=rule.onAllNodes(isRoot())
                for(i in 0 until roots.fetchSemanticsNodes().size)
                    roots[i].printToString().chunked(2400).forEach{android.util.Log.i("MiniDawFrame","Shared pedal Compose root $i: $it")}
            }
            runCatching{
                fun native(node:android.view.accessibility.AccessibilityNodeInfo?,depth:Int){
                    if(node==null)return
                    val r=android.graphics.Rect();node.getBoundsInScreen(r)
                    android.util.Log.i("MiniDawFrame","Shared pedal native depth=$depth class=${node.className} text=${node.text} desc=${node.contentDescription} bounds=$r")
                    for(i in 0 until node.childCount)native(node.getChild(i),depth+1)
                }
                native(automation.rootInActiveWindow,0)
            }
            throw e
        }
        val graph = desc("Sustain Pedal CC64 automation.")
        val arrangement=desc("MIDI arrangement.")
        val plus="Add clip to Sustain Pedal"
        awaitDesc(plus)
        graph.assertDoesNotExist()
        // This channel now has a dedicated pedal row; a second Add pedal command would be ambiguous.
        openChannel(1)
        dialogAction("Add sustain pedal").assertDoesNotExist()
        desc("Close menu").performClick()
        railShow("Track 3: Sustain Pedal")
        desc(plus).performTouchInput{click(center)}
        val pedalTrack=checkNotNull(changed.get().sustainTrackForChannel(0))
        rule.waitUntil(10_000){changed.get().clipsForTrack(pedalTrack).size==1}
        assertEquals(3, changed.get().tracks.size)
        arrangement.assertIsDisplayed();graph.assertDoesNotExist()
        rule.onAllNodes(isDialog()).assertCountEquals(0)
        fun pedalTap(double:Boolean, fraction:Float=1f/16f) {
            val y=railShow("Track 3: Sustain Pedal").fetchSemanticsNode().boundsInRoot.center.y-
                arrangement.fetchSemanticsNode().boundsInRoot.top
            arrangement.performTouchInput { val at=Offset(width*fraction,y);if(double)doubleClick(at)else click(at) }
        }
        pedalTap(true)
        awaitDesc("Sustain Pedal CC64 automation.")
        assertTrue(graph.fetchSemanticsNode().boundsInRoot.height >= 215f * pxPerDp)
        roll.assertDoesNotExist()
        desc("Velocity lane.").assertDoesNotExist()
        val graphView=visible(graph)
        fun graphAction(tick:Long,vertical:Float){
            graph.performTouchInput { click(Offset(graphView.gutter+((tick-graphView.offset-graphView.left)/graphView.span*(width-graphView.gutter)).toFloat(),height*vertical)) }
        }
        graphAction(480,.20f)
        fun events() = changed.get().timeline().mapNotNull {
            val m = it.event.message as? MidiMessage.Channel
            if (m?.command == 0xb0 && m.channel == 0 && m.data1 == 64) it.event.tick to m.data2 else null
        }
        rule.waitUntil(10_000) { events().size == 1 && events().single().first==480L && events().single().second >= 64 }
        // Do not wait for a fresh rendered sample, or retry the touch: a legitimate
        // next point must survive asynchronously rebuilding the first revision.
        graphAction(1440,.90f)
        try {
            rule.waitUntil(10_000) { events().size == 2 && events().last().first==1440L && events().last().second < 64 }
        } catch(e:Throwable) {
            android.util.Log.e("MiniDawFrame","Second sustain point not committed; actual CC64 events=${events()}",e)
            runCatching { visualEvidence("sustain-second-point-failure") }
            runCatching { android.util.Log.i("MiniDawFrame",rule.onRoot().printToString()) }
            throw e
        }
        val first = events().first()
        tools("Edit CC64 values")
        rule.onNodeWithText("Tick ${first.first} • value ${first.second} • ON").performScrollTo().performClick()
        val value = rule.onNode(hasSetTextAction() and hasText("Value (0–127)"))
        value.performScrollTo().performTextClearance()
        value.performTextInput("100")
        rule.onNodeWithText("Save event").performClick()
        rule.waitUntil(10_000) { events().first().second == 100 }
        visualEvidence("full-height-sustain-pedal")
        desc("Swipe down to close sustain editor").assertDoesNotExist()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        for (label in listOf("Track 1: Piano","Track 2: Left Hand","Track 3: Sustain Pedal")) {
            val node=railShow(label).fetchSemanticsNode()
            assertTrue(node.config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription].contains("Channel 1"))
        }
        visualEvidence("shared-channel-sustain-row")
        // Splitting a pedal region must keep the same two real CC64 events.
        val beforeSplit=events()
        pedalTap(false)
        awaitDesc("Split here")
        desc("Split here").performScrollTo().performClick()
        rule.waitUntil(10_000){changed.get().clipsForTrack(pedalTrack).size==2}
        assertEquals(beforeSplit,events())
        val parts=changed.get().clipsForTrack(pedalTrack).sortedBy{it.startTick}
        assertEquals(0L,parts.first().startTick);assertEquals(parts.first().endTick,parts.last().startTick)
        assertEquals(1920L,parts.last().endTick)
        pedalTap(true,1f/32f)
        awaitDesc("Sustain Pedal CC64 automation.")
        assertEquals(3, changed.get().tracks.size)
        assertEquals(pedalTrack, changed.get().sustainTrackForChannel(0))
        val exported = MidiCodec.read(MidiCodec.write(changed.get()))
        assertEquals(2, exported.notes().size)
        assertEquals(3, exported.tracks.size)
        assertEquals(100, exported.channelStateAt(0, events().first().first).sustain)
        assertTrue(exported.channelStateAt(0, events().last().first).sustain < 64)
        val exportedPedal=exported.timeline().mapNotNull {
            val m=it.event.message as? MidiMessage.Channel
            if(m?.command==0xb0 && m.channel==0 && m.data1==64)it.event.tick to m.data2 else null
        }
        // CC64 values 0–63 already mean pedal released. Preserve that exact
        // raw value, without inserting a redundant synthetic zero. A held pedal
        // at the final boundary would instead need a real terminal release.
        val expectedPedal=if(beforeSplit.last().second<64)beforeSplit else beforeSplit+listOf(1920L to 0)
        assertEquals(expectedPedal,exportedPedal)
    }


    @Test fun addChannelCreatesIndependentInstrumentAndSiblingDoesNotCreateNewChannel() {
        enter(arrangementFixture = true)
        fun channels() = changed.get().tracks.flatMap { it.channelNumbers }.toSet()
        assertEquals(setOf(0), channels())
        // Top-level and within-channel controls are separate, not merely labels in one dialog.
        desc("Add track to channel 1").assertDoesNotExist()
        openChannel(1)
        dialogAction("Add track to channel 1").performScrollTo().performClick()
        rule.onNodeWithText("New track • Channel 1").assertIsDisplayed()
        rule.onNode(hasSetTextAction()).performTextClearance()
        rule.onNode(hasSetTextAction()).performTextInput("Other piano hand")
        rule.onNodeWithText("Create").performClick()
        rule.waitUntil(10_000) { changed.get().tracks.size == 2 }
        assertEquals(setOf(0),channels())
        val beforeNewChannel=changed.get()
        railShow("Add channel").assertHasClickAction().performClick()
        rule.onNode(hasText("Create MIDI channel") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        rule.onNodeWithText("1").assertIsNotEnabled()
        rule.onNodeWithText("2").performScrollTo().performClick()
        val optionalName=rule.onNode(hasSetTextAction() and hasText("Track name (optional)"))
        optionalName.performScrollTo().assertIsDisplayed()
        val channelCreate=rule.onNodeWithText("Create channel").assertIsDisplayed()
        val channelCancel=rule.onNodeWithText("Cancel").assertIsDisplayed()
        val channelMin=48f*focusedDialogGeometry("Create channel").density
        val createBounds=channelCreate.fetchSemanticsNode().boundsInRoot
        val cancelBounds=channelCancel.fetchSemanticsNode().boundsInRoot
        dialogEvidence("channel-chooser-visible-fields-and-footer")
        assertTrue("Channel footer actions must have separate 48dp targets ($channelMin real px): $createBounds / $cancelBounds",
            createBounds.height>=channelMin-1f&&cancelBounds.height>=channelMin-1f&&
            createBounds.width>=channelMin-1f&&cancelBounds.width>=channelMin-1f&&
            (cancelBounds.right<=createBounds.left+1f||createBounds.right<=cancelBounds.left+1f))
        val search=rule.onNode(hasSetTextAction() and hasText("Find instrument"))
        // The landscape chooser now keeps the search box fixed above its own result list.
        search.assertIsDisplayed().performTextInput("Viola")
        // Android's IME may overlay the lower list even when accessibility reports
        // the radio node. Dismiss the keyboard like a real user, then verify the choice.
        // A Compose Dialog owns a separate focused Window. Espresso's default
        // root matcher waited on the unfocused Activity (#9). Hide the real IME
        // using the focused dialog's actual window token, not the base Activity,
        // then require the same dialog to remain open.
        val dialogWindow = rule.runOnIdle {
            val root = android.view.inspector.WindowInspector.getGlobalWindowViews().singleOrNull { it.hasWindowFocus() }
            checkNotNull(root) { "No focused dialog window for instrument search" }
            val manager=root.context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            manager?.hideSoftInputFromWindow(root.windowToken,0)
            root
        }
        rule.waitUntil(10_000) {
            rule.runOnIdle {
                androidx.core.view.ViewCompat.getRootWindowInsets(dialogWindow)
                    ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) != true
            }
        }
        rule.onNode(hasText("Create MIDI channel") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        rule.onNodeWithText("Create channel").assertIsNotEnabled() // search is not a selection
        val viola=rule.onNode(hasText("Viola") and hasAnyAncestor(isDialog()) and
            SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role,androidx.compose.ui.semantics.Role.RadioButton))
        try{
            viola.performScrollTo()
            // Screen-space input is essential for a separate centered Dialog window.
            // Obtain the bounds from Android's *active-window* radio accessibility node,
            // then inject actual touchscreen events at those coordinates. No semantic click.
            val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
            val expectedPackage=rule.activity.packageName
            var radioBounds:android.graphics.Rect?=null
            runCatching{dialogEvidence("instrument-selection-search-result")}
            fun nativeHierarchy(node:android.view.accessibility.AccessibilityNodeInfo?,depth:Int=0){
                if(node==null||depth>16)return
                val bounds=android.graphics.Rect().also{node.getBoundsInScreen(it)}
                android.util.Log.i("MiniDawFrame","Native dialog depth=$depth class=${node.className} text=${node.text} desc=${node.contentDescription} visible=${node.isVisibleToUser} clickable=${node.isClickable} selected=${node.isSelected} bounds=$bounds")
                for(i in 0 until node.childCount)nativeHierarchy(node.getChild(i),depth+1)
            }
            try {
            rule.waitUntil(10_000){
                val root=automation.rootInActiveWindow
                // CI #13 native hierarchy: Compose exposes each selectable row
                // as a clickable View containing a TextView label and a separate
                // RadioButton role node of the same bounds. The search input also
                // contains Viola, so require the actual labeled radio row.
                val candidates=mutableListOf<android.graphics.Rect>()
                fun scan(node:android.view.accessibility.AccessibilityNodeInfo?,depth:Int=0){
                    if(node==null||depth>16||!node.isVisibleToUser)return
                    // Traverse the same Android child hierarchy captured in #13;
                    // virtual-node text search support varies by provider.
                    val children=(0 until node.childCount).mapNotNull{node.getChild(it)}
                    if(node.packageName?.toString()==expectedPackage && node.isClickable){
                        val bounds=android.graphics.Rect().also{node.getBoundsInScreen(it)}
                        // A selectable row with a decorative check may expose the
                        // native RadioButton role on the actual clickable row or its
                        // same-bounds virtual role child. Both require the exact
                        // instrument label and actual native role, not the search field.
                        val hasLabel=node.text?.toString()=="Viola"||children.any{child->
                            child.packageName?.toString()==expectedPackage && child.isVisibleToUser &&
                                child.className?.toString()=="android.widget.TextView" && child.text?.toString()=="Viola"
                        }
                        val hasRadio=node.className?.toString()=="android.widget.RadioButton"||children.any{child->
                            child.packageName?.toString()==expectedPackage && child.isVisibleToUser &&
                                child.className?.toString()=="android.widget.RadioButton" &&
                                android.graphics.Rect().also{child.getBoundsInScreen(it)}==bounds
                        }
                        if(hasLabel && hasRadio && !bounds.isEmpty)candidates.add(bounds)
                    }
                    children.forEach{scan(it,depth+1)}
                }
                scan(root)
                radioBounds=candidates.singleOrNull()
                radioBounds!=null
            }
            }catch(e:Throwable){
                runCatching { nativeHierarchy(automation.rootInActiveWindow) }
                throw e
            }
            val target=checkNotNull(radioBounds)
            viola.assertIsDisplayed().assertHasClickAction()
            assertTrue("Focused instrument dialog lost window focus",rule.runOnIdle{dialogWindow.hasWindowFocus()})
            runCatching{dialogEvidence("instrument-selection-before-tap")}
            android.util.Log.i("MiniDawFrame","Viola physical radio screen bounds=$target")
            val down=android.os.SystemClock.uptimeMillis()
            fun touch(action:Int,time:Long){
                val event=android.view.MotionEvent.obtain(down,time,action,target.exactCenterX(),target.exactCenterY(),0)
                event.source=android.view.InputDevice.SOURCE_TOUCHSCREEN
                try{ assertTrue("Android rejected physical dialog radio touch action=$action",automation.injectInputEvent(event,true)) }
                finally{event.recycle()}
            }
            touch(android.view.MotionEvent.ACTION_DOWN,down)
            android.os.SystemClock.sleep(70)
            touch(android.view.MotionEvent.ACTION_UP,android.os.SystemClock.uptimeMillis())
            rule.waitUntil(10_000) {
                viola.fetchSemanticsNode().config.let{c-> val key=androidx.compose.ui.semantics.SemanticsProperties.Selected; c.contains(key)&&c[key] }
            }
            viola.assertIsSelected()
            rule.onNodeWithText("Selected instrument: Viola").assertExists()
            rule.onNodeWithText("Create channel").assertIsEnabled()
            runCatching{dialogEvidence("instrument-selection-after-tap")}
        }catch(e:Throwable){
            // Preserve the actual assertion/timeout rather than masking it with a
            // diagnostic that assumes a single Compose root under a Dialog.
            android.util.Log.e("MiniDawFrame","Viola selection failure",e)
            runCatching{dialogEvidence("instrument-selection-failure")}
            runCatching{
                val roots=rule.onAllNodes(isRoot())
                val count=roots.fetchSemanticsNodes().size
                for(i in 0 until count)android.util.Log.i("MiniDawFrame","Compose root $i: "+roots[i].printToString())
            }
            throw e
        }
        rule.onNodeWithText("Create channel").performClick()
        rule.waitUntil(10_000) { changed.get().tracks.size == 3 }
        val project=changed.get()
        assertEquals(setOf(0,1),channels())
        for (track in beforeNewChannel.tracks) assertEquals(track,project.tracks.single{it.id==track.id})
        assertEquals(0,project.channelStateAt(0,0L).program)
        assertEquals("Viola selected before create; actual new channel raw events=${project.tracks.last().events}",41,project.channelStateAt(1,0L).program)
        val flat=MidiCodec.read(MidiCodec.write(project))
        assertEquals(0,flat.channelStateAt(0,0L).program)
        assertEquals(41,flat.channelStateAt(1,0L).program)
    }


    @Test fun sideDrawerPullRestoreAndChannelSettingsRetainCurrentClip() {
        val height=mutableIntStateOf(280)
        enter(height=height,fontScale=1.5f)
        val original=changed.get()
        val clip=original.clipsForTrack(original.tracks.first().id).single()
        val originalBounds=roll.fetchSemanticsNode().boundsInRoot
        val open=desc("Open settings drawer")
        open.assertHasClickAction()
        rule.onNodeWithText("SoundFont").assertDoesNotExist()
        open.performTouchInput {
            down(center);moveBy(Offset(-100f*pxPerDp,0f));up()
        }
        awaitDesc("Close settings drawer")
        desc("Close settings drawer").assertIsDisplayed().assertHasClickAction()
        val drawerRoll=roll.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("drawer should not cover/replace the editor",drawerRoll.width < originalBounds.width)
        // The compact panel must leave most of the roll visible even at 1.5x
        // font scale, while retaining full scrollable 48dp interaction targets.
        val panel=desc("Channel settings panel").assertIsDisplayed()
        val inspectorBounds=panel.fetchSemanticsNode().boundsInRoot
        assertTrue("Inspector must not consume excessive workspace: $inspectorBounds / $originalBounds",
            inspectorBounds.width<=originalBounds.width*.40f && drawerRoll.right<=inspectorBounds.left+1)
        val required=listOf("Instrument","Pan","MIDI input")
        fun inspectorRow(label:String)=rule.onNode(hasText(label) and hasClickAction() and
            hasAnyAncestor(hasContentDescription("Channel settings panel")))
        fun value(label:String)=inspectorRow(label).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription]
        assertEquals("Acoustic Grand Piano",value("Instrument"))
        inspectorRow("MIDI channel").assertDoesNotExist()
        inspectorRow("Volume").assertDoesNotExist()
        inspectorRow("Sustain Pedal").assertDoesNotExist()
        desc("Sustain track.").assertDoesNotExist()
        assertEquals("64",value("Pan"))
        rule.onNodeWithText("SoundFont",substring=true).assertDoesNotExist()
        rule.onNodeWithText("Choose SF2",substring=true).assertDoesNotExist()
        rule.onNodeWithText("CC7 ·",substring=true).assertDoesNotExist()
        rule.onNodeWithText("CC10 ·",substring=true).assertDoesNotExist()
        for(label in required){
            val target=inspectorRow(label).performScrollTo().assertIsDisplayed().assertIsEnabled()
            val hit=target.fetchSemanticsNode().boundsInRoot
            assertTrue("Inspector action must retain a 48dp touch target after scrolling: $label $hit",
                hit.height>=48f*pxPerDp-1f && hit.width>=48f*pxPerDp-1f)
            assertTrue("Inspector action must stay in the panel: $label $hit",hit.left>=inspectorBounds.left-1f&&hit.right<=inspectorBounds.right+1f)
        }
        // Existing controls are contextual; opening/closing and scrolling must
        // not mutate notes or instrument. Return to the instrument visually first.
        assertEquals(original,changed.get())
        inspectorRow("Instrument").performScrollTo().assertIsDisplayed()
        visualEvidence("compact-inspector-large-text")
        desc("Close settings drawer").performClick()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        fun openVolume(){
            desc("Track 1: Piano").performTouchInput{click(center)}
            rule.onNode(hasText("Volume") and hasAnyAncestor(isDialog()) and hasClickAction()).performScrollTo().performClick()
        }
        openVolume()
        val volumeField=rule.onNode(hasSetTextAction() and hasText("Value (0–127)"))
        val slider=rule.onNode(SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo) and hasAnyAncestor(isDialog()))
        slider.performScrollTo().assertIsDisplayed()
        val progress=slider.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(0f..127f,progress.range)
        val sliderPixels=slider.captureToImage().toPixelMap()
        var activeInk=0;var inactiveInk=0;var tintedInk=0
        for(y in 0 until sliderPixels.height)for(x in 0 until sliderPixels.width){
            val pixel=sliderPixels[x,y]
            if(pixel.red>.88f&&pixel.green>.88f&&pixel.blue>.88f)activeInk++
            if(kotlin.math.abs(pixel.red-DawChrome.Border.red)<.025f&&kotlin.math.abs(pixel.green-DawChrome.Border.green)<.025f&&kotlin.math.abs(pixel.blue-DawChrome.Border.blue)<.025f)inactiveInk++
            if(kotlin.math.abs(pixel.red-pixel.green)>.06f||kotlin.math.abs(pixel.green-pixel.blue)>.06f)tintedInk++
        }
        assertTrue("Rendered slider must have real neutral active and inactive rails: $activeInk / $inactiveInk",activeInk>4&&inactiveInk>4)
        assertEquals("No purple/default Material track or thumb",0,tintedInk)
        val beforeValue=progress.current
        slider.performTouchInput{click(Offset(width*.43f,center.y))}
        rule.waitUntil(5_000){slider.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo].current!=beforeValue}
        val changedValue=slider.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo].current
        volumeField.assertTextContains(changedValue.roundToInt().toString())
        val applyPreview=rule.onNodeWithText("Apply").assertIsDisplayed()
        val cancelPreview=rule.onNodeWithText("Cancel").assertIsDisplayed()
        val footerMin=48f*focusedDialogGeometry("Apply").density
        val applyBounds=applyPreview.fetchSemanticsNode().boundsInRoot
        val cancelBounds=cancelPreview.fetchSemanticsNode().boundsInRoot
        dialogEvidence("neutral-slider-physical-preview-large-text")
        assertTrue("Large-text short dialog footer must fit separate 48dp controls ($footerMin actual px): $applyBounds / $cancelBounds",
            applyBounds.height>=footerMin-1f&&cancelBounds.height>=footerMin-1f&&
            applyBounds.width>=footerMin-1f&&cancelBounds.width>=footerMin-1f&&
            (cancelBounds.right<=applyBounds.left+1f||applyBounds.right<=cancelBounds.left+1f))
        assertSame(original,changed.get())
        cancelPreview.performTouchInput{click(center)}
        rule.waitUntil(5_000){rule.onAllNodesWithText("Channel 1 volume • CC7").fetchSemanticsNodes().isEmpty()}
        assertEquals(original,changed.get())
        rule.waitUntil(10_000){rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()}
        openVolume()
        val input=rule.onNode(hasSetTextAction() and hasText("Value (0–127)"))
        val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
        val exact73=SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.EditableText,
            androidx.compose.ui.text.AnnotatedString("73"))
        fun shell(cmd:String):String = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand(cmd)).bufferedReader().use{it.readText()}
        fun imeShown():Boolean {
            val flags=Regex("""\bmInputShown\s*=\s*(true|false)\b""").findAll(shell("dumpsys input_method"))
                .map{it.groupValues[1]}.toSet()
            check(flags.size==1){"Cannot resolve current IME visibility: $flags"}
            return flags.single()=="true"
        }
        try{
            input.performScrollTo().performTextReplacement("73")
            input.assert(exact73)
            // During #28 the emulator reported its numeric keyboard shown for the
            // entire timeout. Never infer that a click reached the dialog from a
            // successful test API call. Don't send BACK when there is no IME.
            if(imeShown())shell("input keyevent KEYCODE_BACK")
            var hiddenSamples=0
            rule.waitUntil(6_000){
                hiddenSamples=if(imeShown())0 else hiddenSamples+1
                hiddenSamples>=2
            }
            rule.onNodeWithText("Channel 1 volume • CC7").assertIsDisplayed()
            input.assert(exact73)
            rule.onNodeWithText("At project start").assertIsSelected()
            val apply=rule.onNodeWithText("Apply")
            apply.assertIsEnabled().assertIsDisplayed()
            // A Compose Dialog lives in a different window from the roll.
            // Resolve the actual visible, package-owned Apply label in screen
            // coordinates and tap once. Never retry the tap or inject a save.
            fun matches(node:android.view.accessibility.AccessibilityNodeInfo?,
                        hits:MutableList<android.graphics.Rect>){
                if(node==null || node.packageName?.toString()!=rule.activity.packageName)return
                if(node.text?.toString()=="Apply" && node.isEnabled && node.isVisibleToUser){
                    val rect=android.graphics.Rect().also{node.getBoundsInScreen(it)}
                    if(!rect.isEmpty)hits.add(rect)
                }
                for(i in 0 until node.childCount)matches(node.getChild(i),hits)
            }
            var target:android.graphics.Rect?=null
            rule.waitUntil(5_000){
                val hits=mutableListOf<android.graphics.Rect>()
                matches(automation.rootInActiveWindow,hits);target=hits.distinct().singleOrNull()
                target!=null
            }
            val button=checkNotNull(target)
            check(!imeShown()){"IME returned before physical Apply"}
            runCatching{dialogEvidence("volume-before-physical-apply")}
            shell("input tap ${button.centerX()} ${button.centerY()}")
            rule.waitUntil(10_000){rule.onAllNodesWithText("Channel 1 volume • CC7").fetchSemanticsNodes().isEmpty()}
            rule.waitUntil(10_000){changed.get().channelStateAt(0,0L).volume==73}
            val roundTrip=MidiCodec.read(MidiCodec.write(changed.get()))
            assertTrue("Export must contain an actual tick-zero CC7=73 on channel 1",roundTrip.timeline().any{
                val m=it.event.message as? MidiMessage.Channel
                it.event.tick==0L && m?.status==0xb0 && m.data1==7 && m.data2==73
            })
        }catch(t:Throwable){
            runCatching{dialogEvidence("volume-apply-failure")}
            runCatching{
                val revision=changed.get();val roots=rule.onAllNodes(isRoot())
                android.util.Log.e("MiniDawFrame","Volume failure: revisionChanged=${revision!==original}, "+
                    "CC7=${revision.channelStateAt(0,0L).volume}, ime=${imeShown()}, clips=${revision.clipsForTrack(clip.trackId)}",t)
                for(i in roots.fetchSemanticsNodes().indices)android.util.Log.i("MiniDawFrame","Volume root $i: "+roots[i].printToString())
            }
            throw t
        }
        assertEquals(original.notes(),changed.get().notes())
        assertEquals(clip,changed.get().clipsForTrack(clip.trackId).single())
        openTimelineClip(960)
        if(rule.onAllNodesWithContentDescription("Close settings drawer").fetchSemanticsNodes().isNotEmpty()){
            desc("Close settings drawer").performTouchInput{down(center);moveBy(Offset(18f*pxPerDp,0f));up()}
        }
        awaitDesc("Open settings drawer")
        val restored=roll.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(originalBounds.width,restored.width,1f)
        open.performClick()
        awaitDesc("Close settings drawer")
        desc("Close settings drawer").performClick()
        awaitDesc("Open settings drawer")
        val flat=MidiCodec.read(MidiCodec.write(changed.get()))
        assertEquals(73,flat.channelStateAt(0,0L).volume)
        assertEquals(1 to 1,rawNoteCounts(MidiCodec.write(changed.get())))
    }


    @Test fun importedChannelFocusAndNamedMelodicOrDrumChoiceNeverRerouteNotes(){
        assertTrue(engine.loadDefaultSoundFont());assertTrue(engine.start())
        // A single imported Type 1 MTrk really can contain several channels.
        val e=MidiEditor(MidiProject.blank("Imported channel instruments"))
        val id=e.project.tracks.first().id
        e.setProgram(id,0,0,5);e.setProgram(id,1,0,10,2,5)
        e.setProgram(id,1,960,12,1,2);e.setProgram(id,9,0,0)
        e.insertNote(id,0,60,120,360,80);e.insertNote(id,1,65,240,480,97);e.insertNote(id,9,38,720,780,65)
        val initial=MidiCodec.read(MidiCodec.write(e.project))
        enter(initialFixture=initial)
        val baseline=MidiCodec.write(initial);val melody=initial.notes()
        desc("Open settings drawer").performTouchInput{click(center)}
        awaitDesc("Channel settings panel")
        val inPanel=hasAnyAncestor(hasContentDescription("Channel settings panel"))
        fun focus(label:String)=rule.onNode(hasContentDescription(label) and inPanel and hasClickAction())
        fun edit(){rule.onNode(hasText("Instrument") and inPanel and hasClickAction()).performScrollTo().performClick()
            awaitDesc("Close instrument list")
            for(old in listOf("Program","Bank MSB","Bank LSB","Apply","MIDI channel")){
                rule.onNode(hasText(old) and hasAnyAncestor(isDialog())).assertDoesNotExist()
            }
        }
        fun named(label:String):SemanticsNodeInteraction{
            val selectable=hasText(label) and SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.Selected)
            rule.onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog())).performScrollToNode(selectable)
            return rule.onNode(selectable and hasAnyAncestor(isDialog())).assertIsDisplayed()
        }
        fun awaitDismiss(){rule.waitUntil(10_000){rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()}}
        focus("Channel 2").performClick()
        focus("Channel 2").assertIsSelected()
        assertArrayEquals(baseline,MidiCodec.write(changed.get()))
        edit()
        // Program 10 in imported bank 2:5 is NOT the bank-zero GM preset.
        named("Music Box").assertIsNotSelected()
        dialogEvidence("named-instrument-chooser-import-preserved")
        desc("Close instrument list").performClick();awaitDismiss()
        assertArrayEquals(baseline,MidiCodec.write(changed.get()))
        edit();named("Viola").performTouchInput{click(center)};awaitDismiss()
        rule.waitUntil(10_000){changed.get().channelStateAt(1,0).program==41}
        fun snapshots()=MidiCodec.read(MidiCodec.write(changed.get()))
        var p=snapshots()
        val ch=p.channelStateAt(1,0);assertEquals(41,ch.program)
        // Bank select controls are latched by Program Change. The sounding bank
        // is zero after Viola, even if the old pending bank is restored for a
        // later program event. Verify both instead of dropping those bytes.
        assertEquals(0,p.controlIndex.soundingBankAt(1,0L))
        assertEquals(2,ch.bankMsb);assertEquals(5,ch.bankLsb)
        assertEquals(initial.channelStateAt(1,960),p.channelStateAt(1,960))
        assertEquals(initial.channelStateAt(0,0),p.channelStateAt(0,0))
        assertEquals(initial.channelStateAt(9,0),p.channelStateAt(9,0))
        fun setup(p:MidiProject,c:Int)=p.timeline().mapNotNull{re->
            val m=re.event.message as? MidiMessage.Channel
            if(re.event.tick!=0L || m==null || m.channel!=c || !(m.command==0xc0||m.command==0xb0 && m.data1 in listOf(0,32)))null
            else Triple(m.status,m.data1,m.data2)
        }
        assertEquals(listOf(Triple(0xb1,0,0),Triple(0xb1,32,0),Triple(0xc1,41,0),Triple(0xb1,0,2),Triple(0xb1,32,5)),setup(p,1))
        edit();named("Viola").assertIsSelected();desc("Close instrument list").performClick();awaitDismiss()
        focus("Channel 10").performClick();focus("Channel 10").assertIsSelected()
        edit()
        // These are names from the shipped SF2 bank 128; 128 is not a legal MIDI data byte.
        named("Standard").assertIsSelected();dialogEvidence("named-drum-kit-chooser");named("Brush").performTouchInput{click(center)};awaitDismiss()
        rule.waitUntil(10_000){changed.get().channelStateAt(9,0).program==40}
        p=snapshots()
        assertEquals(listOf(Triple(0xb9,0,0),Triple(0xb9,32,0),Triple(0xc9,40,0)),setup(p,9))
        assertEquals(41,p.channelStateAt(1,0).program)
        assertEquals(initial.channelStateAt(0,0),p.channelStateAt(0,0))
        fun placements(notes:List<game.papiano.midieditor.midi.MidiNote>)=notes.map{listOf(it.channel.toLong(),it.key.toLong(),it.startTick,it.endTick,it.velocity.toLong())}
        assertEquals(placements(melody),placements(p.notes()))
        // Instrument focus is also the recording target default, without changing
        // routing/notes. All earlier live recording tests still verify fresh takes.
        desc("Close settings drawer").performClick()
        val beforeRecord=MidiCodec.write(changed.get())
        desc("Live record MIDI").performClick()
        rule.onNodeWithText("Record MIDI").assertIsDisplayed()
        rule.onNode(hasText("Channel 10 · Brush") and hasAnyAncestor(isDialog())).assertIsSelected()
        rule.onNodeWithText("Cancel").performClick()
        rule.waitUntil(10_000){rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()}
        assertArrayEquals(beforeRecord,MidiCodec.write(changed.get()))
    }

    @Test fun distinctDeleteScopesRequireConfirmationPreserveOtherChannelAndUndoExactlyOnce(){
        val seed=MidiEditor(MidiProject.blank("Two channels, three track owners"))
        val first=seed.project.tracks.first().id
        val sibling=seed.addChannelTrack("Right hand",0);val other=seed.addTrack("Viola",1,41)
        seed.setTempo(first,0L,93.0)
        seed.setProgram(first,0,0L,4,3,1);seed.setChannelControl(first,0,0L,7,87)
        seed.setChannelControl(first,0,120L,64,93);seed.setChannelControl(first,0,480L,64,0)
        seed.insertNote(first,0,53,0L,120L,82);seed.insertNote(sibling,0,65,240L,420L,88)
        seed.insertNote(other,1,71,60L,200L,97)
        val initial=seed.project;enter(initialFixture=initial)
        val chLabel=desc("Channel 1 settings").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val trackLabel=desc("Track 1: Piano").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertIndependentSharedRow(chLabel,trackLabel)
        rule.onNode(hasText("CH 1") and hasAnyAncestor(hasContentDescription("Track 1: Piano")),useUnmergedTree=true).assertDoesNotExist()
        fun serialized()=MidiCodec.read(MidiCodec.write(changed.get()))
        val original=MidiCodec.write(initial);val originalTempo=serialized().tempoEvents().map{it.tick to it.microsecondsPerQuarter}
        val otherState=serialized().channelStateAt(1,500L)
        val initialState=serialized().channelStateAt(0,240L)
        fun more(){
            // Deleting the first row moves the LazyColumn's stable-ID scroll
            // anchor to its survivor; Undo can restore Piano *above* that anchor.
            // Navigate the real rendered list, not just the restored model.
            rule.waitUntil(10_000){
                rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() &&
                    rule.runOnIdle{rule.activity.window.decorView.hasWindowFocus()}
            }
            assertEquals(first,changed.get().tracks.first().id)
            rule.onNode(hasScrollToIndexAction()).assertIsDisplayed().performScrollToIndex(0)
            val restored=hasContentDescription("Track 1: Piano") and isEnabled() and hasClickAction()
            rule.waitUntil(10_000){
                rule.onAllNodes(restored).fetchSemanticsNodes().let{nodes->
                    nodes.size==1&&nodes.single().boundsInRoot.width>1f&&nodes.single().boundsInRoot.height>1f
                }
            }
            val rail=rule.onNode(restored).assertIsDisplayed().assertIsEnabled()
            visualEvidence("restored-piano-rail-before-delete-scope")
            rail.performTouchInput{click(center)}
            rail.assertIsSelected()
            rule.waitUntil(10_000){rule.onAllNodes(hasText("Delete track") and hasAnyAncestor(isDialog())).fetchSemanticsNodes().size==1}
            for(label in listOf("Add track to channel 1","Add sustain pedal","Delete channel 1"))dialogAction(label).assertDoesNotExist()
        }
        fun choose(label:String){
            if(label=="Delete track")more() else openChannel(1)
            rule.onNode(hasText(label) and hasAnyAncestor(isDialog())).performScrollTo().performClick()
            rule.waitUntil(10_000){rule.onAllNodes(hasText("Cancel") and hasAnyAncestor(isDialog())).fetchSemanticsNodes().size==1}
            rule.onNode(hasText("$label?") and hasAnyAncestor(isDialog())).assertIsDisplayed()
            val scope=if(label=="Delete track")"“Piano” · Remove this track’s notes and clips. Other tracks keep their shared instrument and pedal settings." else "Remove channel 1 and its instrument settings. Remove its events from 2 note tracks. Remove its sustain pedal automation. Other channels and their notes stay in the project."
            rule.onNode(hasText(scope,substring=true) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
            dialogEvidence(if(label=="Delete track")"confirm-scoped-delete-track" else "confirm-scoped-delete-channel")
            assertEquals(initial,changed.get())
        }
        fun button(label:String)=rule.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog()))
        fun confirm(label:String){button(label).assertIsDisplayed().assertIsEnabled().performTouchInput{click(center)}}
        fun cancel(){confirm("Cancel");rule.waitUntil(10_000){rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()};assertArrayEquals(original,MidiCodec.write(changed.get()))}
        fun undo(){
            desc("Undo").assertIsEnabled().performClick()
            rule.waitUntil(10_000){changed.get().notes()==initial.notes() && changed.get().tracks.map{it.id}==initial.tracks.map{it.id}}
            assertArrayEquals(original,MidiCodec.write(changed.get()))
        }
        choose("Delete track");cancel()
        choose("Delete track");confirm("Delete track")
        rule.waitUntil(10_000){changed.get().tracks.none{it.id==first}}
        val afterTrack=serialized()
        assertEquals(listOf(sibling,other),changed.get().tracks.map{it.id}.filter{it==sibling||it==other})
        assertEquals(listOf(71,65),afterTrack.notes().sortedBy{it.startTick}.map{it.key})
        assertEquals(initialState,afterTrack.channelStateAt(0,240L))
        assertEquals(0,afterTrack.channelStateAt(0,480L).sustain)
        assertEquals(otherState,afterTrack.channelStateAt(1,500L));assertEquals(originalTempo,afterTrack.tempoEvents().map{it.tick to it.microsecondsPerQuarter})
        undo()
        choose("Delete channel 1");cancel()
        choose("Delete channel 1");confirm("Delete channel")
        rule.waitUntil(10_000){changed.get().notes().size==1}
        val afterChannel=serialized()
        assertTrue(changed.get().tracks.any{it.id==other})
        assertEquals(1,afterChannel.notes().single().channel);assertEquals(71,afterChannel.notes().single().key)
        assertEquals(97,afterChannel.notes().single().velocity);assertEquals(60L,afterChannel.notes().single().startTick);assertEquals(200L,afterChannel.notes().single().endTick)
        assertFalse(afterChannel.timeline().any{(it.event.message as? MidiMessage.Channel)?.channel==0})
        assertEquals(otherState,afterChannel.channelStateAt(1,500L))
        assertEquals(originalTempo,afterChannel.tempoEvents().map{it.tick to it.microsecondsPerQuarter})
        undo()
    }

    @Test fun emptyChannelConfirmationDoesNotExposeInternalTrackCountAndCancelIsSafe(){
        val seed=MidiEditor(MidiProject.blank("Empty channel delete scope"))
        val first=seed.project.tracks.single().id
        seed.setProgram(first,0,0L,41)
        seed.setChannelControl(first,0,0L,7,86)
        seed.deleteTrack(first)
        assertTrue(seed.project.tracks.single().isChannelSetup)
        val original=seed.project
        val exact=MidiCodec.write(original)
        enter(initialFixture=original)
        desc("Track 1: Piano").assertDoesNotExist()
        desc("Track 1: Channel 1").assertDoesNotExist()
        val scope="Remove channel 1 and its instrument settings. Other channels and their notes stay in the project."
        fun chooseDelete(){
            openChannel(1)
            dialogAction("Delete channel 1").performScrollTo().performClick()
            rule.onNodeWithText("Delete channel 1?").assertIsDisplayed()
            rule.onNode(hasText(scope) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
            rule.onNode(hasText("note track",substring=true) and hasAnyAncestor(isDialog())).assertDoesNotExist()
            rule.onNode(hasText("sustain pedal automation",substring=true) and hasAnyAncestor(isDialog())).assertDoesNotExist()
            assertSame(original,changed.get())
        }
        chooseDelete()
        dialogAction("Cancel").performClick()
        rule.waitUntil(10_000){rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() &&
            rule.runOnIdle{rule.activity.window.decorView.hasWindowFocus()}}
        railShow("Channel 1 settings").assertIsEnabled()
        assertArrayEquals(exact,MidiCodec.write(changed.get()))
        chooseDelete()
        dialogAction("Delete channel").performClick()
        rule.waitUntil(10_000){changed.get().tracks.all{it.channelNumbers.isEmpty()}}
        railShow("Add channel").assertIsEnabled()
        desc("Channel 1 settings").assertDoesNotExist()
        desc("Track 1: Conductor").assertDoesNotExist()
        desc("Undo").assertIsEnabled().performClick()
        rule.waitUntil(10_000){changed.get().tracks.singleOrNull()?.isChannelSetup==true}
        railShow("Channel 1 settings").assertIsEnabled()
        assertArrayEquals(exact,MidiCodec.write(changed.get()))
    }

    @Test fun deletingLastMusicalChannelLeavesNeutralProjectNotPhantomChannel(){
        assertTrue(engine.loadDefaultSoundFont());assertTrue(engine.start())
        val e=MidiEditor(MidiProject.blank("Conductor only"))
        val track=e.project.tracks.first().id
        e.setTempo(track,0L,90.0);e.insertNote(track,0,60,120L,240L,86)
        enter(initialFixture=e.project);val before=MidiCodec.write(changed.get())
        openChannel(1)
        dialogAction("Delete channel 1").performScrollTo().performClick()
        rule.onNodeWithText("Delete channel 1?").assertIsDisplayed()
        rule.onNode(hasText("Delete channel") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        rule.waitUntil(10_000){changed.get().tracks.all{it.channelNumbers.isEmpty()} && changed.get().notes().isEmpty()}
        val projected=MidiCodec.read(MidiCodec.write(changed.get()))
        assertTrue(projected.timeline().none{it.event.message is MidiMessage.Channel})
        assertEquals(90.0,projected.bpmAt(0L),.01)
        awaitDesc("Add channel")
        val neutral=MidiCodec.write(changed.get())
        desc("Track 1: Conductor").assertDoesNotExist()
        desc("Track 1: Piano").assertDoesNotExist()
        desc("Channel 1 settings").assertDoesNotExist()
        desc("Add clip to Conductor").assertDoesNotExist()
        desc("Add track to channel 1").assertDoesNotExist()
        desc("Sustain Pedal for channel 1").assertDoesNotExist()
        railShow("Add channel").assertHasClickAction().assertIsEnabled()
        desc("Live record MIDI").assertIsNotEnabled()
        val timeline=desc("MIDI arrangement.")
        timeline.performTouchInput{doubleClick(Offset(width*.16f,height*.4f))}
        rule.waitForIdle()
        roll.assertDoesNotExist()
        desc("+ New clip").assertDoesNotExist()
        assertArrayEquals(neutral,MidiCodec.write(changed.get()))
        desc("Open settings drawer").performClick()
        val inspector=hasAnyAncestor(hasContentDescription("Channel settings panel"))
        for(label in listOf("Instrument","MIDI channel","Volume","Pan","Sustain Pedal")){
            rule.onNode(hasText(label) and inspector).assertDoesNotExist()
        }
        desc("Close settings drawer").performClick()
        railShow("Add channel").performClick()
        rule.onNode(hasText("Create MIDI channel") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        rule.onNodeWithText("Cancel").performClick()
        rule.waitUntil(10_000){rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()}
        assertArrayEquals(neutral,MidiCodec.write(changed.get()))
        desc("Undo").assertIsEnabled().performClick()
        rule.waitUntil(10_000){changed.get().notes().size==1}
        assertArrayEquals(before,MidiCodec.write(changed.get()))
    }

    @Test fun noBareRollFromEmptyTrackAndUndoCreatingActiveClipReturnsToArrangement() {
        enter(emptyFixture=true)
        val original=changed.get()
        val rail=desc("Track 1: Piano")
        rail.performTouchInput{click(center)}
        rule.onNode(hasText("Delete track") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        roll.assertDoesNotExist()
        assertTrue(changed.get().clipsForTrack(original.tracks.first().id).isEmpty())
        desc("Close menu").performClick()
        rule.waitUntil(10_000){rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()}
        val timeline=desc("MIDI arrangement.")
        // Retarget while the previous + action is still visible: a stale action must
        // never create at the old line during the double-tap arbitration interval.
        val ruler=arrangementRuler
        fun mark()=ruler.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription]
        pianoRowPoint(3870L).let { at -> timeline.performTouchInput { click(at) } }
        awaitDesc("+ New clip")
        assertEquals("Grid tick 3840",mark())
        pianoRowPoint(7710L).let { at -> timeline.performTouchInput { click(at) } }
        awaitDesc("+ New clip")
        assertEquals("Grid tick 7680",mark())
        desc("+ New clip").performClick()
        rule.waitUntil(10_000){changed.get().clipsForTrack(original.tracks.first().id).size==1}
        val clip=changed.get().clipsForTrack(original.tracks.first().id).single()
        assertEquals(7680L,clip.startTick);assertEquals(9600L,clip.endTick)
        rule.onAllNodes(isDialog()).assertCountEquals(0)
        timeline.assertIsDisplayed();roll.assertDoesNotExist()
        pianoRowPoint(8640L).let { at -> timeline.performTouchInput { doubleClick(at) } }
        awaitDesc("Piano roll.")
        assertEquals("Project ticks 7680 to 9600, end exclusive",
            roll.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription])
        assertTrue(changed.get().notes().isEmpty())
        desc("Undo").assertIsEnabled().performClick()
        rule.waitUntil(10_000){changed.get().clipsForTrack(original.tracks.first().id).isEmpty()}
        awaitDesc("MIDI arrangement.")
        roll.assertDoesNotExist()
        assertEquals(original,changed.get())
    }


    @Test fun emptyTrackOptionsAndAccessibleClipActionNeverCreateImplicitClip() {
        enter(emptyFixture=true)
        val original=changed.get()
        val timeline=desc("MIDI arrangement.")
        desc("Track 1: Piano").performClick()
        rule.onNode(hasText("Delete track") and hasAnyAncestor(isDialog())).assertExists()
        rule.onNode(hasText("Open") and hasAnyAncestor(isDialog())).assertDoesNotExist()
        desc("Close menu").performClick()
        rule.waitUntil(10_000){rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()}
        val actions=timeline.fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertFalse(actions.any{it.label=="Open selected track"})
        val edit=actions.single{it.label=="Edit clip at playhead"}
        rule.runOnIdle{edit.action()}
        rule.waitForIdle()
        roll.assertDoesNotExist()
        assertEquals(original,changed.get())
    }

    @Test fun nearbyDifferentClipTapsAreNotADoubleTapAndEmptyDoubleTapDoesNotCreate() {
        val seed=MidiEditor(MidiProject.blank("Exact touch ownership"))
        val id=seed.project.tracks.first().id
        seed.createClip(id,0,1920)
        seed.createClip(id,1920,3840)
        val original=seed.project
        enter(initialFixture=original)
        val timeline=desc("MIDI arrangement.")
        val view=visible(timeline)
        val bounds=timeline.fetchSemanticsNode().boundsInRoot
        val rowY=desc("Track 1: Piano").fetchSemanticsNode().boundsInRoot.center.y-bounds.top
        val first=Offset(((1680-view.left)/view.span*bounds.width).toFloat(),rowY)
        val second=Offset(((2160-view.left)/view.span*bounds.width).toFloat(),rowY)
        assertTrue("Rapid adjacent touches must really hit the current canvas: $first / $second / $bounds",first.x>0&&second.x<bounds.width&&rowY in 0f..bounds.height)
        android.util.Log.i("MiniDawClipTarget","Adjacent test exact viewport=$view first=$first second=$second bounds=$bounds")
        visualEvidence("adjacent-clip-before-rapid-taps")
        timeline.performTouchInput{click(first);advanceEventTime(50);click(second)}
        val c=original.clipsForTrack(id).last()
        try{
            rule.waitUntil(10_000){
                rule.onAllNodesWithContentDescription("Edit").fetchSemanticsNodes().isNotEmpty()&&
                    timeline.fetchSemanticsNode().config.let{configuration->
                        val key=androidx.compose.ui.semantics.SemanticsProperties.StateDescription
                        configuration.contains(key)&&configuration[key]=="Selected clip ticks ${c.startTick} to ${c.endTick}, end exclusive"
                    }
            }
            timeline.assertIsDisplayed();roll.assertDoesNotExist()
            assertEquals(original,changed.get())
            val marker=arrangementRuler.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription]
            assertTrue("Context marker must also belong to the second clip: $marker",marker.removePrefix("Grid tick ").toLongOrNull()?.let{it in c.startTick until c.endTick}==true)
            visualEvidence("adjacent-clip-second-context-before-edit")
            desc("Edit").performTouchInput{click(center)}
            awaitDesc("Piano roll.")
            assertEquals("Project ticks ${c.startTick} to ${c.endTick}, end exclusive",
                roll.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription])
            visualEvidence("adjacent-clip-second-editor")
        }catch(e:Throwable){
            runCatching{visualEvidence("adjacent-clip-ownership-failure")}
            runCatching{android.util.Log.e("MiniDawClipTarget",rule.onRoot().printToString(),e)}
            throw e
        }
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        pianoRowPoint(7987L).let { at -> timeline.performTouchInput { doubleClick(at) } }
        rule.waitForIdle()
        timeline.assertIsDisplayed();roll.assertDoesNotExist()
        assertEquals("An empty double tap may select a grid line, never create a clip",original,changed.get())
    }

    @Test fun rulerSubSlopJitterKeepsDownLineAndWorkspaceStaysPut() {
        enter(emptyFixture=true)
        val timeline=desc("MIDI arrangement.")
        val ruler=arrangementRuler
        val original=changed.get()
        val beforeSeek=timeline.fetchSemanticsNode().boundsInRoot
        ruler.performTouchInput {
            val target=width*.25f
            down(Offset(target+1.5f*pxPerDp,height-2f))
            moveBy(Offset(-3f*pxPerDp,0f));up()
        }
        rule.waitUntil(10_000){
            ruler.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription]=="Grid tick 3840"
        }
        assertEquals("A stopped seek must preserve the layout of the arrangement",beforeSeek,timeline.fetchSemanticsNode().boundsInRoot)
        desc("Play project").assertIsDisplayed()
        assertEquals(original,changed.get())
        // Gesture slop does not disable actual scrubbing: the intentional drag must seek.
        ruler.performTouchInput{
            down(Offset(width*.25f+1.5f*pxPerDp,height-2f))
            moveTo(Offset(width*.5f+1.5f*pxPerDp,height-2f));up()
        }
        rule.waitUntil(10_000){
            ruler.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription]=="Grid tick 7680"
        }
        assertEquals(beforeSeek,timeline.fetchSemanticsNode().boundsInRoot)
        visualEvidence("fixed-transport-ruler-seek")
    }

    private fun visible(node:SemanticsNodeInteraction)=node.fetchSemanticsNode().config[EditorViewportKey]
    private fun white(c:Color)=c.red>.83f&&c.green>.83f&&c.blue>.83f
    private fun hasWhiteGrip(node:SemanticsNodeInteraction,x:Float,y:Float):Boolean{
        val p=node.captureToImage().toPixelMap()
        var n=0
        val radius=(3f*pxPerDp).toInt().coerceAtLeast(2)
        for(yy in (y.toInt()-radius).coerceAtLeast(0)..(y.toInt()+radius).coerceAtMost(p.height-1))
            for(xx in (x.toInt()-radius).coerceAtLeast(0)..(x.toInt()+radius).coerceAtMost(p.width-1))
                if(white(p[xx,yy]))n++
        return n>=radius
    }
    // Start with no selected note: the old "held -> resize RIGHT" branch was not
    // exercised by quick drags or by the tests for already-selected exterior grips.
    private fun checkHeldNoteZone(zone:Int) {
        enter(duration=1920L)
        val original=changed.get().notes().single()
        val body=waitForInk()
        val v=visible(roll)
        val pxPerTick=(roll.fetchSemanticsNode().boundsInRoot.width-v.gutter)/v.span
        val origin=Offset(when(zone){-1->body.left+1f;1->body.right-1f;else->body.middle.x},body.middle.y)
        val delta=if(zone<0)-480L else 960L
        roll.performTouchInput {
            down(origin); advanceEventTime(750)
            moveBy(Offset((pxPerTick*delta/2).toFloat(),0f))
            moveBy(Offset((pxPerTick*delta/2).toFloat(),0f)); up()
        }
        rule.waitUntil(10_000){changed.get().notes().singleOrNull()?.let{it!=original}==true}
        val edited=changed.get().notes().single()
        assertEquals("initial contact zone=$zone, start",original.startTick+if(zone<=0)delta else 0L,edited.startTick)
        assertEquals("initial contact zone=$zone, end",original.endTick+if(zone>=0)delta else 0L,edited.endTick)
        assertEquals(original.onEventId,edited.onEventId);assertEquals(original.offEventId,edited.offEventId)
        assertEquals(original.key,edited.key);assertEquals(original.velocity,edited.velocity);assertEquals(original.channel,edited.channel)
        val bytes=MidiCodec.write(changed.get())
        assertEquals(1 to 1,rawNoteCounts(bytes))
        val actual=MidiCodec.read(bytes).notes().single()
        assertEquals(edited.startTick,actual.startTick);assertEquals(edited.endTick,actual.endTick)
        desc("Undo").assertIsEnabled().performClick()
        rule.waitUntil(10_000){changed.get().notes().singleOrNull()==original}
    }
    @Test fun heldNoteCenterMovesBothEndpointsWithoutMakingAnotherNote()=checkHeldNoteZone(0)
    @Test fun heldUnselectedNoteLeftEndChangesOnlyAttack()=checkHeldNoteZone(-1)
    @Test fun heldUnselectedNoteRightEndChangesOnlyRelease()=checkHeldNoteZone(1)

    @Test fun allTimeRulersPanBothWaysWithoutSeekingOrWritingMidi(){
        val seed=MidiEditor(MidiProject.blank("Ruler directions"))
        val track=seed.project.tracks.first().id
        val cid=seed.createClip(track,0,7680)
        seed.insertNote(track,0,60,960,1920,90);seed.moveClip(track,cid,3840)
        val pedal=seed.ensureSustainTrack(0)
        val pid=seed.createClip(pedal,0,7680);seed.moveClip(pedal,pid,3840)
        val original=seed.project;val bytes=MidiCodec.write(original)
        enter(initialFixture=original)
        val timeline=desc("MIDI arrangement.")
        fun marker()=arrangementRuler.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription]
        fun pan(surface:SemanticsNodeInteraction, geometry:SemanticsNodeInteraction, start:Float,end:Float,full:Boolean){
            val v=visible(geometry)
            surface.performTouchInput{
                val g=if(full)v.gutter else 0f
                val y=if(full)v.ruler-2f else height-2f
                val a=Offset(g+(width-g)*start,y);val b=Offset(g+(width-g)*end,y)
                down(a);moveTo((a+b)/2f);moveTo(b);up()
            }
        }
        fun exercise(surface:SemanticsNodeInteraction, geometry:SemanticsNodeInteraction,full:Boolean){
            val before=visible(geometry)
            // For a moved clip, begin *inside* its editable range and off its
            // playhead: the old editor already allowed panning from dim margins.
            val grab=if(full)((9600.0-before.offset-before.left)/before.span).toFloat() else .79f
            assertTrue("Fixture must start on the visible ruler: $before, grab=$grab",grab in .30f.. .95f)
            pan(surface,geometry,grab,grab-.24f,full)
            rule.waitUntil(5_000){visible(geometry).left>before.left+before.span*.10}
            val later=visible(geometry)
            assertEquals(before.span,later.span,.01)
            // Larger movement the other way must reveal earlier bars and stop at project zero.
            // Even where the shifted clip's hidden source begins at zero, display can pan
            // to a negative source coordinate; project time is source + offset.
            pan(surface,geometry,.42f,.95f,full)
            rule.waitUntil(5_000){visible(geometry).left<later.left-later.span*.08}
            val earlier=visible(geometry)
            assertTrue("No negative project time: $earlier",earlier.left+earlier.offset>=-.01)
            assertEquals(before.span,earlier.span,.01)
        }
        val initialMarker=marker()
        exercise(arrangementRuler,timeline,false)
        assertEquals(initialMarker,marker())
        fun openRowAndCheck(row:Int,name:String,panel:SemanticsNodeInteraction){
            val v=visible(timeline);val b=timeline.fetchSemanticsNode().boundsInRoot
            val y=desc("Track $row: $name").fetchSemanticsNode().boundsInRoot.center.y-b.top
            timeline.performTouchInput{click(Offset(((4800-v.left)/v.span*width).toFloat(),y))}
            awaitDesc("Edit")
            val beforeMarker=marker()
            desc("Edit").performTouchInput{click(center)}
            rule.waitUntil(10_000){runCatching{visible(panel).ruler>0f}.getOrDefault(false)}
            val originalRange=panel.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription]
            assertEquals("Project ticks 3840 to 11520, end exclusive",originalRange)
            exercise(panel,panel,true)
            assertEquals(originalRange,panel.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription])
            desc("Back to arrangement").assertDoesNotExist()
            rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
            awaitDesc("MIDI arrangement.")
            assertEquals(v,visible(timeline))
            assertEquals("Ruler pan moved the playhead on $name",beforeMarker,marker())
        }
        openRowAndCheck(1,"Piano",roll)
        openRowAndCheck(2,"Sustain Pedal",desc("Sustain Pedal CC64 automation."))
        assertArrayEquals(bytes,MidiCodec.write(changed.get()));assertSame(original,changed.get())
    }

    @Test fun autoVelocityMenuEditsOnlyCurrentClipAndOneUndoRestoresMidi(){
        val seed=MidiEditor(MidiProject.blank("Auto velocity")).apply{
            createClip(0L,0,7680)
            repeat(5){i->val at=960L+i*480;insertNote(0L,0,53,at,at+400,86)}
            val other=addChannelTrack("Second",1)
            insertNote(other,1,61,960,1920,65)
        }
        val before=seed.project
        enter(initialFixture=before)
        pianoRowPoint(1075L).let{at->desc("MIDI arrangement.").performTouchInput{doubleClick(at)}}
        awaitDesc("Piano roll.")
        desc("Swipe up to show velocity lane").performClick()
        desc("Velocity options").performClick()
        rule.onNodeWithText("Auto Velocity").performScrollTo().performClick()
        rule.waitUntil(10_000){changed.get().notes()!=before.notes()}
        val now=changed.get().notes()
        assertEquals(before.notes().filter{it.channel==1},now.filter{it.channel==1})
        assertTrue(now.filter{it.channel==0}.map{it.velocity}.distinct().size>1)
        desc("Undo").assertIsEnabled().performClick()
        rule.waitUntil(10_000){changed.get().notes()==before.notes()}
        assertArrayEquals(MidiCodec.write(before),MidiCodec.write(changed.get()))
    }

    @Test fun velocityFreehandEditsCrossedOnsetsOnReleaseAndUndoIsAtomic(){
        val seed=MidiEditor(MidiProject.blank("Velocity stroke"))
        val track=seed.project.tracks.first().id
        seed.createClip(track,0L,7680L)
        val fixture=listOf(960L to 60,1440L to 62,1440L to 65,1920L to 67,2400L to 69,3000L to 70)
        fixture.forEach{(t,k)->seed.insertNote(track,0,k,t,t+120L,88)}
        val unrelated=seed.addChannelTrack("Other channel",1)
        seed.insertNote(unrelated,1,62,1440L,1560L,75)
        val before=seed.project.notes()
        enter(initialFixture=seed.project)
        pianoRowPoint(1075L).let{at->desc("MIDI arrangement.").performTouchInput{doubleClick(at)}}
        awaitDesc("Piano roll.")
        desc("Swipe up to show velocity lane").performClick()
        val lane=desc("Velocity lane.").assertIsDisplayed()
        val view=visible(roll)
        val bounds=lane.fetchSemanticsNode().boundsInRoot
        fun point(tick:Long,y:Float)=Offset(view.gutter+((tick-view.left)/view.span*(bounds.width-view.gutter)).toFloat(),bounds.height*y)
        // Few input samples on purpose: the curve crosses an intermediate chord.
        val a=point(950L,.8f);val b=point(1920L,.2f);val c=point(2410L,.7f)
        assertTrue("Stroke fits the real canvas",a.x>=view.gutter && c.x<bounds.width)
        lane.performTouchInput{down(a);advanceEventTime(600);moveTo(b);moveTo(c)}
        try{assertEquals("Preview is non-destructive",before,changed.get().notes())}
        finally{lane.performTouchInput{up()}}
        rule.waitUntil(10_000){changed.get().notes()!=before}
        val after=changed.get().notes().associateBy{it.onEventId}
        val expected=mapOf(960L to 25,1440L to 64,1920L to 102,2400L to 39,3000L to 88)
        assertEquals(before.size,after.size)
        before.forEach{n->
            val edited=after.getValue(n.onEventId)
            if(n.trackId!=track){assertEquals("A matching onset in another channel/track must not be painted",n,edited);return@forEach}
            assertEquals("Only the velocity may change",n,edited.copy(velocity=n.velocity))
            assertEquals("Stroke interpolation at ${n.startTick}",expected.getValue(n.startTick).toDouble(),edited.velocity.toDouble(),3.0)
        }
        desc("Undo").assertIsEnabled().performClick()
        rule.waitUntil(10_000){changed.get().notes()==before}
        assertArrayEquals("One undo restores the complete original MIDI",MidiCodec.write(seed.project),MidiCodec.write(changed.get()))
        // A second finger takes over the gesture: discard all intermediate values.
        val saved=changed.get()
        lane.performTouchInput{down(a);moveTo(b);down(1,c);moveTo(1,c+Offset(0f,-2f));up(1);up(0)}
        rule.waitForIdle()
        assertSame("Cancelled stroke must not publish a MIDI revision",saved,changed.get())
    }

    @Test fun pianoRailHasShortBlackKeysWithoutBoxedOctaveBadgesAndTransportUsesSystemBack(){
        enter(fontScale=1.5f)
        val pane=roll.fetchSemanticsNode().boundsInRoot
        val v=visible(roll)
        val pm=roll.captureToImage().toPixelMap()
        // Look at both ends of the usable rail, away from the first/last overlay
        // and the middle of octave labels. A structural black key must end on
        // white *within* the rail; drawing full-width stripes fails this test.
        val xa=(v.gutter-RollKeyWidth*pxPerDp+4f*pxPerDp).roundToInt().coerceIn(0,pm.width-1)
        val xb=(v.gutter-4f*pxPerDp).roundToInt().coerceIn(0,pm.width-1)
        val different=(maxOf(v.ruler+1,pane.height*.18f).roundToInt() until (pane.height*.77f).roundToInt()).count{y->
            val a=pm[xa,y];val b=pm[xb,y]
            a.red<.40f&&b.red>.65f
        }
        assertTrue("Expected black keys on the left, ending before the white key faces beside grid: $different scan lines",different>=6)
        // The protected side inset is not part of the piano: it must not
        // visually double the key length on a full-screen landscape handset.
        val keyLeft=v.gutter-RollKeyWidth*pxPerDp
        if(keyLeft>=4f*pxPerDp){
            val insetX=(keyLeft*.5f).roundToInt()
            val faceX=(v.gutter-2f*pxPerDp).roundToInt()
            val ys=(v.ruler+4f*pxPerDp).roundToInt() until (pane.height*.70f).roundToInt()
            val visible=ys.filter{y->pm[faceX,y].red>.8f}
            assertTrue("Expected white face next to the grid",visible.size>=6)
            assertTrue("White keys invade the protected inset",visible.count{y->pm[insetX,y].red>.68f}<=visible.size/20)
        }
        // Read the rendered octave ink in the white tip column, beyond every black key.
        // The underlying separator is light gray, so it cannot pass as text.
        val labelStart=(keyLeft+RollKeyWidth*pxPerDp*.63f).roundToInt().coerceIn(0,pm.width-1)
        val labelEnd=(v.gutter-1f*pxPerDp).roundToInt().coerceIn(labelStart,pm.width-1)
        val labelY=(v.ruler+1f*pxPerDp).roundToInt() until (pane.height-24f*pxPerDp).roundToInt()
        val labelInk=labelY.sumOf{y->(labelStart..labelEnd).count{x->pm[x,y].red<.28f}}
        assertTrue("Missing C octave labels on rendered rail: $labelInk pixels",labelInk>=8)
        // The reference defect is a second shade under C2, not a too-short black key.
        // Sample real rendered scanlines. Ignore labels, dividers and strokes rather
        // than hardcoding the current octave or assuming an mdpi physical device.
        val endFace=(v.gutter-1.5f*pxPerDp).roundToInt().coerceIn(0,pm.width-1)
        val insideBlack=(keyLeft+RollKeyWidth*pxPerDp*.51f).roundToInt().coerceIn(0,pm.width-1)
        val beyondBlack=(keyLeft+RollKeyWidth*pxPerDp*.75f).roundToInt().coerceIn(0,pm.width-1)
        val scan=(maxOf(v.ruler+2f,pane.height*.18f).roundToInt() until (pane.height*.70f).roundToInt())
        val white=scan.filter{y-> val a=pm[xa,y]; a.red>.88f && a.red<.93f && a.blue>.89f }
        val flat=white.count{y->val a=pm[xa,y];val b=pm[endFace,y]
            kotlin.math.abs(a.red-b.red)<.02f && kotlin.math.abs(a.blue-b.blue)<.02f}
        assertTrue("White face ends in a different-colored strip: $flat of ${white.size}",white.size>=6 && flat>=white.size*.85)
        val black=scan.filter{y->pm[xa,y].red<.30f}
        val short=black.count{y-> pm[insideBlack,y].red<.40f && pm[beyondBlack,y].red>.65f }
        assertTrue("Do not lengthen black keys to hide a white-key drawing defect",black.size>=6 && short>=black.size*.85)
        rule.onNodeWithText("Piano ·",substring=true,useUnmergedTree=true).assertDoesNotExist()
        rule.onNodeWithText("Back",useUnmergedTree=true).assertDoesNotExist()
        desc("Back to arrangement").assertDoesNotExist()
        rule.onNodeWithText(changed.get().name, useUnmergedTree=true).assertIsDisplayed()
        desc("Open settings drawer").assertHasClickAction()
        visualEvidence("piano-rail-quiet-transport")
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        awaitDesc("MIDI arrangement.")
        desc("Back to projects").assertDoesNotExist()
    }

    @Test fun physicalBilateralEdgeGripsAndLastCommittedLength(){
        enter(duration=960L)
        val original=changed.get().notes().single()
        val ink=waitForInk()
        roll.performTouchInput{click(ink.middle)}
        awaitDesc("Copy")
        val leftGrip=ink.left-2f*pxPerDp
        val rightGrip=ink.right+2f*pxPerDp
        rule.waitUntil(5_000){hasWhiteGrip(roll,leftGrip,ink.middle.y)&&hasWhiteGrip(roll,rightGrip,ink.middle.y)}
        visualEvidence("selected-note-bilateral-grips")
        val view=visible(roll)
        val width=roll.fetchSemanticsNode().boundsInRoot.width-view.gutter
        val unit=(480/view.span*width).toFloat()
        roll.performTouchInput{down(Offset(leftGrip,ink.middle.y));moveBy(Offset(unit,0f));up()}
        rule.waitUntil(10_000){changed.get().notes().single().startTick>original.startTick}
        val resized=changed.get().notes().single()
        assertEquals(original.endTick,resized.endTick)
        assertEquals(original.onEventId,resized.onEventId);assertEquals(original.velocity,resized.velocity);assertEquals(original.channel,resized.channel)
        val grip=waitForInk()
        roll.performTouchInput{down(Offset(grip.right+2f*pxPerDp,grip.middle.y));moveBy(Offset(unit,0f));up()}
        rule.waitUntil(10_000){changed.get().notes().single().endTick>resized.endTick}
        val final=changed.get().notes().single()
        assertEquals(resized.startTick,final.startTick)
        assertEquals(1 to 1,rawNoteCounts(MidiCodec.write(changed.get())))
        val v=visible(roll)
        val empty=Offset(v.gutter+((3840-v.left)/v.span*(roll.fetchSemanticsNode().boundsInRoot.width-v.gutter)).toFloat(),grip.middle.y)
        // The resized note is still selected. The first outside tap cancels that
        // selection only; a separate tap in the same place creates the new note.
        rule.waitForIdle()
        val resizedProject=changed.get()
        val resizedBytes=MidiCodec.write(resizedProject)
        roll.performTouchInput{click(empty)}
        rule.waitForIdle()
        assertSame("Cancelling the selection must not publish a MIDI revision",resizedProject,changed.get())
        assertArrayEquals(resizedBytes,MidiCodec.write(changed.get()))
        desc("Copy").assertDoesNotExist()
        roll.performTouchInput{click(empty)}
        rule.waitUntil(10_000){changed.get().notes().size==2}
        val added=changed.get().notes().maxBy{it.startTick}
        assertEquals(final.endTick-final.startTick,added.endTick-added.startTick)
        assertEquals(2 to 2,rawNoteCounts(MidiCodec.write(changed.get())))
        visualEvidence("remembered-note-length")
    }
    @Test fun emptyClipSelectionHandlesAndInheritedTimelineScale(){
        val seed=MidiEditor(MidiProject.blank("Short shifted clip"))
        val id=seed.project.tracks.first().id
        val clip=seed.createClip(id,0,1920)
        seed.moveClip(id,clip,3840)
        enter(initialFixture=seed.project)
        val timeline=desc("MIDI arrangement.")
        val v=visible(timeline);val r=timeline.fetchSemanticsNode().boundsInRoot
        val y=desc("Track 1: Piano").fetchSemanticsNode().boundsInRoot.center.y-r.top
        fun x(tick:Long)=((tick-v.left)/v.span*r.width).toFloat()
        timeline.performTouchInput{click(Offset(x(4500L),y))}
        awaitDesc("Edit")
        rule.waitUntil(5_000){hasWhiteGrip(timeline,x(3840)-2f*pxPerDp,y)&&hasWhiteGrip(timeline,x(5760)+2f*pxPerDp,y)}
        visualEvidence("empty-clip-selected-grips")
        val before=changed.get()
        timeline.performTouchInput{down(Offset(x(5760)+2f*pxPerDp,y));moveBy(Offset(x(0)-x(480),0f));up()}
        rule.waitUntil(10_000){changed.get().clipsForTrack(id).single().endTick<5760}
        assertEquals(3840L,changed.get().clipsForTrack(id).single().startTick)
        assertTrue(changed.get().notes().isEmpty())
        timeline.performTouchInput{down(Offset(x(3840)-2f*pxPerDp,y));moveBy(Offset(x(480)-x(0),0f));up()}
        rule.waitUntil(10_000){changed.get().clipsForTrack(id).single().startTick>3840}
        assertTrue(changed.get().clipsForTrack(id).single().endTick<5760)
        val staged=changed.get()
        timeline.performTouchInput{doubleClick(Offset(x(staged.clipsForTrack(id).single().startTick+120),y))}
        awaitDesc("Piano roll.")
        val rollV=visible(roll);val rollBounds=roll.fetchSemanticsNode().boundsInRoot
        val ratio=v.span/r.width
        assertEquals(ratio,rollV.span/(rollBounds.width-rollV.gutter),ratio*.025)
        assertEquals("Visible clip is not forced to fit the full roll",true,rollV.span>staged.clipsForTrack(id).single().endTick-3840)
        val outsideTick=1000L
        roll.performTouchInput{click(Offset(rollV.gutter+((outsideTick-rollV.offset-rollV.left)/rollV.span*(width-rollV.gutter)).toFloat(),height*.55f))}
        rule.waitForIdle()
        assertEquals(staged,changed.get())
        visualEvidence("inherited-roll-dim-noneditable-margin")
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(v,visible(timeline))
        assertNotEquals(before,changed.get())
    }

    @Test fun outsideTapCancelsOnly_originalAndConfirmedCopyReturnToNormalInk(){
        enter(duration=480)
        val original=changed.get()
        val body=waitForInk()
        val v=visible(roll);val b=roll.fetchSemanticsNode().boundsInRoot
        fun at(tick:Long)=Offset((v.gutter+(tick-v.left)/v.span*(b.width-v.gutter)).toFloat(),body.middle.y)
        val outside=at(4320)
        fun assertNormal(tick:Long){
            val pix=roll.captureToImage().toPixelMap()
            val cx=at(tick+240).x.toInt()
            // Use the middle of the note (exclude ruler playhead and unrelated vertical grid boundaries).
            val start=at(tick+170).x.toInt();val end=at(tick+310).x.toInt()
            assertTrue("Source or result disappeared at $tick",isNote(pix[cx,body.middle.y.toInt()]))
            for(x in start..end)for(y in (body.top-2)..(body.bottom+2)){
                val c=pix[x,y]
                assertFalse("Selection ink remained at $x,$y on $tick",c.red>.88f && c.green>.88f && c.blue>.88f)
            }
        }
        roll.performTouchInput{click(body.middle)}
        awaitDesc("Copy");roll.performTouchInput{click(outside)}
        desc("Copy").assertDoesNotExist()
        assertSame(original,changed.get())
        roll.performTouchInput{click(body.middle)}
        awaitDesc("Copy");desc("Copy").performClick();awaitDesc("Cancel paste")
        roll.performTouchInput{click(outside)}
        desc("Confirm paste").assertDoesNotExist()
        assertSame(original,changed.get())
        roll.performTouchInput{click(body.middle)}
        awaitDesc("Copy");desc("Copy").performClick();awaitDesc("Cancel paste")
        roll.performTouchInput{down(outside-Offset(0f,28f*pxPerDp));advanceEventTime(750);moveTo(outside);up()}
        rule.waitUntil(10_000){rule.onAllNodes(hasContentDescription("Confirm paste") and isEnabled()).fetchSemanticsNodes().size==1}
        assertNormal(960);desc("Confirm paste").performClick()
        rule.waitUntil(10_000){changed.get().notes().size==2 && rule.onAllNodesWithContentDescription("Confirm paste").fetchSemanticsNodes().isEmpty()}
        rule.waitUntil(10_000){isNote(roll.captureToImage().toPixelMap()[at(4560).x.toInt(),body.middle.y.toInt()])}
        assertNormal(960);assertNormal(4320)
        roll.performTouchInput{click(at(5760))}
        rule.waitUntil(10_000){changed.get().notes().size==3}
    }

    @Test fun realGhostCanMoveCancelAndCommitWithoutPrematureMidiWrites(){
        enter(duration=240L)
        val original=changed.get()
        val body=waitForInk()
        val v=visible(roll);val w=roll.fetchSemanticsNode().boundsInRoot.width-v.gutter
        val x=(v.gutter+(3600-v.left)/v.span*w).toFloat()
        fun stage(){
            if(rule.onAllNodesWithContentDescription("Copy").fetchSemanticsNodes().isEmpty()){
                roll.performTouchInput{click(body.middle)}
            }
            awaitDesc("Copy")
            desc("Copy").performScrollTo().assertIsDisplayed().assertIsEnabled().performTouchInput{click(center)}
            // Copy alone must stage the actual preview, not a transient clipboard toast,
            // and retain the two original MIDI events until explicit Place.
            awaitDesc("Cancel paste")
            desc("Cancel paste").assertIsDisplayed()
            desc("Set paste position").assertIsDisplayed()
            desc("Confirm paste").assertIsDisplayed()
            val proposed=roll.fetchSemanticsNode().config[CopyTargetKey]
            val source=original.notes().single()
            assertTrue("Initial duplicate preview must propose a different location",
                proposed.tick!=source.startTick||proposed.key!=source.key)
            assertEquals(original,changed.get())
            assertEquals(1 to 1,rawNoteCounts(MidiCodec.write(changed.get())))
            roll.performTouchInput{down(Offset(x,body.middle.y-30f*pxPerDp));advanceEventTime(750);moveTo(Offset(x,body.middle.y));up()}
            rule.waitUntil(10_000){rule.onAllNodes(hasContentDescription("Confirm paste") and isEnabled()).fetchSemanticsNodes().isNotEmpty()}
            rule.onNodeWithText("notes copied",substring=true).assertDoesNotExist()
        }
        stage()
        val distance=(960/v.span*w).toFloat()
        val ghostMiddle=x+(120/v.span*w).toFloat()
        roll.performTouchInput{down(Offset(ghostMiddle,body.middle.y));moveBy(Offset(distance,0f));up()}
        rule.waitUntil(10_000){rule.onAllNodes(hasContentDescription("Confirm paste") and isEnabled()).fetchSemanticsNodes().isNotEmpty()}
        assertEquals(original,changed.get())
        visualEvidence("movable-ghost-before-confirm")
        desc("Cancel paste").performTouchInput{click(center)}
        desc("Confirm paste").assertDoesNotExist()
        assertEquals(original,changed.get())
        stage()
        roll.performTouchInput{down(Offset(ghostMiddle,body.middle.y));moveBy(Offset(distance,0f));up()}
        rule.waitUntil(10_000){rule.onAllNodes(hasContentDescription("Confirm paste") and isEnabled()).fetchSemanticsNodes().isNotEmpty()}
        visualEvidence("movable-ghost-visible-confirm-controls")
        desc("Confirm paste").performTouchInput{click(center)}
        rule.waitUntil(10_000){changed.get().notes().size==2}
        val copied=changed.get().notes().maxBy{it.startTick}
        val source=original.notes().single()
        assertEquals(4560L,copied.startTick)
        assertEquals(source.channel,copied.channel);assertEquals(source.velocity,copied.velocity)
        assertEquals(240L,copied.endTick-copied.startTick)
        assertEquals(2 to 2,rawNoteCounts(MidiCodec.write(changed.get())))
        desc("Undo").assertIsEnabled().performClick()
        rule.waitUntil(10_000){changed.get().notes()==original.notes()}
        assertEquals(1 to 1,rawNoteCounts(MidiCodec.write(changed.get())))
    }

    @Test fun singleNoteDragAuditionsOnlyActualPitchChangesAndReleases(){
        val seed=MidiEditor(MidiProject.blank("Move monitor"))
        val id=seed.addTrack("Strings",4,40)
        seed.insertNote(id,4,60,960L,1920L,83)
        val project=seed.project
        val camera=androidx.compose.runtime.mutableStateOf(RollViewport(0.0,3840.0,72.0,24.0))
        val events=mutableListOf<String>()
        var transforms=0
        rule.setContent {
            MaterialTheme(colorScheme=darkColorScheme()){
                Box(Modifier.fillMaxSize().testTag("evidence-stage")){
                    val interaction=androidx.compose.runtime.remember{RollInteraction()}
                    PianoRollCanvas(Modifier.fillMaxSize(),project.noteIndex,id,false,emptySet(),trackColor(0),
                        camera,480,3840,120,0L..3840L,{0L},false,true,interaction,
                        onSeek={},onAdd={_,_->error("Drag inserted a note")},onSelect={},
                        onTransform={_,_,dk,part,done->assertEquals(NoteTransform.MOVE,part);assertEquals(2,dk);transforms++;done(false)},
                        onManipulate={},onHold={_,_,_,_->},onKeyDown={},onKeyUp={},onPlayNote={},playbackNotes=null,
                        onMoveAudition={note,pitch->events+="on "+note.channel+" "+pitch+" "+note.velocity},
                        onStopMoveAudition={events+="off"},onViewportChanged={},meters=emptyList(),recordedPreview={emptyList()})
                }
            }
        }
        val body=waitForInk()
        val geometry=visible(roll)
        val height=roll.fetchSemanticsNode().boundsInRoot.height
        val row=(height-geometry.ruler)/24f
        roll.performTouchInput{down(body.middle);advanceEventTime(750);moveBy(Offset(width*.09f,0f))}
        rule.runOnIdle{assertEquals(listOf("on 4 60 83"),events)}
        roll.performTouchInput{moveBy(Offset(3f,0f));moveBy(Offset(0f,-2*row));moveBy(Offset(3f,0f))}
        rule.runOnIdle{assertEquals(listOf("on 4 60 83","off","on 4 62 83"),events)}
        roll.performTouchInput{up()}
        rule.runOnIdle{
            assertEquals(listOf("on 4 60 83","off","on 4 62 83","off"),events)
            assertEquals(1,transforms)
        }
        assertEquals(60,project.notes().single().key)
    }

    @Test fun copyPreviewPanKeepsExactOffsetTargetAndOneUndo(){
        enter(duration=240L)
        val original=changed.get()
        val body=waitForInk()
        roll.performTouchInput{click(body.middle)}
        awaitDesc("Copy");desc("Copy").performTouchInput{click(center)}
        awaitDesc("Cancel paste")
        val proposed=roll.fetchSemanticsNode().config[CopyTargetKey]
        val source=original.notes().single()
        assertTrue(proposed.tick>=source.endTick || proposed.key!=source.key)
        assertSame(original,changed.get())
        val before=visible(roll)
        val beforePitch=roll.fetchSemanticsNode().config[CopyPitchViewportKey]
        // Empty upper-right region deliberately away from the source and offset ghost.
        roll.performTouchInput{
            down(Offset(width*.85f,height*.25f))
            moveBy(Offset(-width*.20f,height*.13f))
            up()
        }
        val after=visible(roll)
        assertEquals(before.span,after.span,0.01)
        assertTrue("Empty drag should pan time while copy remains staged",after.left>before.left)
        val afterPitch=roll.fetchSemanticsNode().config[CopyPitchViewportKey]
        assertEquals(beforePitch.second,afterPitch.second,0.01)
        assertTrue("Empty diagonal drag must pan pitch too",afterPitch.first>beforePitch.first)
        assertEquals(proposed,roll.fetchSemanticsNode().config[CopyTargetKey])
        assertSame(original,changed.get())
        awaitDesc("Cancel paste")
        // Exact proposal stays valid even if it is outside the newly panned viewport.
        rule.waitUntil(10_000){rule.onAllNodes(hasContentDescription("Confirm paste") and isEnabled()).fetchSemanticsNodes().size==1}
        desc("Confirm paste").performTouchInput{click(center)}
        rule.waitUntil(10_000){changed.get().notes().size==2}
        val duplicate=changed.get().notes().single{it.onEventId!=source.onEventId}
        assertEquals(proposed.tick,duplicate.startTick)
        assertEquals(proposed.key,duplicate.key)
        assertEquals(source.velocity,duplicate.velocity);assertEquals(source.channel,duplicate.channel)
        assertEquals(source.endTick-source.startTick,duplicate.endTick-duplicate.startTick)
        desc("Undo").assertIsEnabled().performClick()
        rule.waitUntil(10_000){changed.get().notes()==original.notes()}
        assertArrayEquals(MidiCodec.write(original),MidiCodec.write(changed.get()))
    }

    @Test fun parkedCopyAtPhysicalOutsideTapDoesNotPlayUntilManualRightExtension(){
        val seed=MidiEditor(MidiProject.blank("Private clip source"))
        val id=seed.project.tracks.first().id
        seed.createClip(id,0L,1920L)
        seed.insertNote(id,0,60,960L,1200L,88)
        enter(initialFixture=seed.project)
        fun starts(p:MidiProject)=p.notes().map{it.startTick}.sorted()
        fun audible()=starts(changed.get().playbackView())
        fun exported()=starts(MidiCodec.read(MidiCodec.write(changed.get())))
        val original=changed.get()
        val gates=original.clipsForTrack(id).map{it.startTick to it.endTick}
        openTimelineClip(960L)
        val body=waitForInk()
        roll.performTouchInput{click(body.middle)}
        awaitDesc("Copy")
        desc("Copy").performScrollTo().performTouchInput{click(center)}
        awaitDesc("Cancel paste")
        val v=visible(roll)
        val w=roll.fetchSemanticsNode().boundsInRoot.width-v.gutter
        fun x(t:Long)=(v.gutter+((t-v.offset-v.left)/v.span*w)).toFloat()
        // A short clip in a *wider* inherited viewport; tap the dim roll, not the
        // toolbar, an exact-position shortcut or the first/last valid line.
        val dest=2880L
        assertTrue(x(dest)>x(1920)&&x(dest)<w+v.gutter)
        roll.performTouchInput{down(Offset(x(dest),body.middle.y-30f*pxPerDp));advanceEventTime(750);moveTo(Offset(x(dest),body.middle.y));up()}
        rule.waitUntil(10_000){rule.onAllNodes(hasContentDescription("Confirm paste") and isEnabled()).fetchSemanticsNodes().size==1}
        assertEquals(original,changed.get())
        desc("Confirm paste").performTouchInput{click(center)}
        rule.waitUntil(10_000){changed.get()!==original && changed.get().notes().size==2}
        val parked=changed.get()
        val source=parked.notes().single{it.startTick==dest}
        assertEquals(60,source.key);assertEquals(88,source.velocity);assertEquals(0,source.channel)
        assertEquals(3120L,source.endTick)
        assertEquals(gates,parked.clipsForTrack(id).map{it.startTick to it.endTick})
        assertEquals(listOf(960L),audible());assertEquals(listOf(960L),exported())
        assertEquals(1 to 1,rawNoteCounts(MidiCodec.write(parked)))
        rule.waitUntil(10_000){
            val pix=roll.captureToImage().toPixelMap()
            val yy=body.middle.y.toInt().coerceIn(0,pix.height-1)
            val left=x(dest+45).toInt().coerceIn(0,pix.width-1)
            val right=x(dest+195).toInt().coerceIn(left,pix.width-1)
            (left..right).any{xx->val c=pix[xx,yy];c.red>.075f && c.red>c.green*1.25f && c.blue>c.green*1.06f}
        }
        visualEvidence("parked-copy-outside-clip-playback-gate")
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() };awaitDesc("MIDI arrangement.")
        val timeline=desc("MIDI arrangement.")
        val r=timeline.fetchSemanticsNode().boundsInRoot; val t=visible(timeline)
        val y=desc("Track 1: Piano").fetchSemanticsNode().boundsInRoot.center.y-r.top
        timeline.performTouchInput{click(Offset(((960L-t.left)/t.span*r.width).toFloat(),y))}
        awaitDesc("Resize clip")
        desc("Resize clip").performScrollTo().performClick()
        exactField("End tick").performScrollTo().performTextClearance()
        exactField("End tick").performTextInput("3360")
        try {
            val endField=exactField("End tick")
            val exact3360=SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.EditableText,
                androidx.compose.ui.text.AnnotatedString("3360"))
            endField.assert(exact3360)
            val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
            fun shell(cmd:String):String=android.os.ParcelFileDescriptor.AutoCloseInputStream(
                automation.executeShellCommand(cmd)).bufferedReader().use{it.readText()}
            fun imeShown():Boolean? {
                val flags=Regex("""\bmInputShown\s*=\s*(true|false)\b""").findAll(shell("dumpsys input_method"))
                    .map{it.groupValues[1]}.toSet()
                return flags.singleOrNull()?.let{it=="true"}
            }
            // On #82 Gboard was actually shown and the short native window
            // entered the modal's deliberate whole-scroll layout. Text entry
            // is not a guarantee that the confirmation footer is in view.
            // Send Back only while the real keyboard is showing in this focused
            // dialog, and never send it twice (the next Back exits the modal).
            var requestedHide=false
            var hiddenSamples=0
            rule.waitUntil(10_000) {
                val systemIme=imeShown()
                val dialogIme=rule.runOnIdle {
                    val decor=rule.activity.window.decorView
                    val focused=android.view.inspector.WindowInspector.getGlobalWindowViews().singleOrNull{
                        it!==decor&&it.isAttachedToWindow&&it.hasWindowFocus()&&it.isShown
                    }
                    focused?.let{androidx.core.view.ViewCompat.getRootWindowInsets(it)
                        ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())}
                }
                if(!requestedHide&&systemIme==true&&dialogIme==true){
                    shell("input keyevent KEYCODE_BACK")
                    requestedHide=true
                }
                hiddenSamples=if(systemIme==false&&dialogIme==false)hiddenSamples+1 else 0
                hiddenSamples>=2
            }
            rule.onNodeWithText("Resize clip").assertIsDisplayed()
            endField.assert(exact3360)
            val apply=dialogAction("Apply")
            if(!apply.isDisplayed())apply.performScrollTo()
            apply.assertIsDisplayed().assertIsEnabled()
            dialogEvidence("parked-resize-before-physical-apply")
            assertSame(parked,changed.get())
            val target=focusedDialogGeometry("Apply")
            check(imeShown()==false){"IME returned before physical clip resize Apply"}
            shell("input tap "+target.screenPoint.x.roundToInt()+" "+target.screenPoint.y.roundToInt())
            rule.waitUntil(10_000){changed.get().clipsForTrack(id).single().endTick==3360L}
        } catch(t:Throwable) {
            runCatching{dialogEvidence("parked-resize-apply-failure")}
            runCatching{rule.onRoot().printToLog("MiniDawParkedResize")}
            throw t
        }
        assertEquals(listOf(960L,2880L),audible());assertEquals(audible(),exported())
        assertEquals(2 to 2,rawNoteCounts(MidiCodec.write(changed.get())))
        // Undo only the extension first: the parked note is still present, never
        // audible. Undo Place separately: original raw project is restored.
        desc("Undo").assertIsEnabled().performClick()
        rule.waitUntil(10_000){starts(changed.get())==listOf(960L,2880L) && audible()==listOf(960L)}
        assertEquals(listOf(960L),exported())
        desc("Undo").assertIsEnabled().performClick()
        rule.waitUntil(10_000){changed.get().notes()==original.notes()}
        assertEquals(gates,changed.get().clipsForTrack(id).map{it.startTick to it.endTick})
        assertArrayEquals(MidiCodec.write(original),MidiCodec.write(changed.get()))
    }

    @Test fun parkedNoteCannotLeakIntoSplitSiblingWithSameSourceTime(){
        val e=MidiEditor(MidiProject.blank("Sibling isolation"))
        val row=e.project.tracks.first().id
        val left=e.createClip(row,0,2880)
        e.insertNote(row,0,60,480,600,95);e.insertNote(row,0,60,1800,1920,87)
        e.splitClip(row,left,960)
        e.moveClip(row,e.project.clipsForTrack(row).maxBy{it.startTick}.id,3840)
        val baseline=MidiCodec.write(e.project)
        enter(initialFixture=e.project);openTimelineClip(480L)
        val body=waitForInk()
        roll.performTouchInput{click(body.middle)}
        awaitDesc("Copy");desc("Copy").performScrollTo().performTouchInput{click(center)}
        awaitDesc("Cancel paste")
        fun sourceX(t:Long):Float{
            val v=visible(roll);val w=roll.fetchSemanticsNode().boundsInRoot.width-v.gutter
            return (v.gutter+(t-v.left)/v.span*w).toFloat()
        }
        val destX=sourceX(1200L)
        roll.performTouchInput{down(Offset(destX,body.middle.y-30f*pxPerDp));advanceEventTime(750);moveTo(Offset(destX,body.middle.y));up()}
        rule.waitUntil(10_000){rule.onAllNodes(hasContentDescription("Confirm paste") and isEnabled()).fetchSemanticsNodes().size==1}
        desc("Confirm paste").performTouchInput{click(center)}
        rule.waitUntil(10_000){changed.get().notes().size==3}
        val parked=changed.get()
        // Baseline and parked file have identical audible notes, program and automation.
        assertArrayEquals(baseline,MidiCodec.write(parked))
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() };awaitDesc("MIDI arrangement.")
        openTimelineClip(4680L)
        val sibling=waitForInk()
        val otherX=sourceX(1260L);val validX=sourceX(1860L)
        val y=sibling.middle.y.toInt()
        val pix=roll.captureToImage().toPixelMap()
        assertTrue("Both source positions must be on the visible piano roll",otherX>visible(roll).gutter && validX<pix.width)
        assertTrue("Actual sibling note expected here",isNote(pix[validX.toInt(),y]))
        assertFalse("Other clip's private copy leaked into sibling grid",isNote(pix[otherX.toInt(),y]))
        roll.performTouchInput{longClick(Offset(otherX,sibling.middle.y))}
        awaitDesc("Paste")
        desc("Copy").assertDoesNotExist()
        assertEquals(parked,changed.get())
        visualEvidence("sibling-notes-private-from-adjacent-clip")
    }

    // A newly-laid-out Compose ruler can be visible before Android delivers
    // the final immersive landscape insets. The real pointer handler cancels
    // when its measured geometry changes: never inject a stale-coordinate tap.
    private data class CopyArrangementGeometry(
        val bounds:androidx.compose.ui.geometry.Rect,
        val row:androidx.compose.ui.geometry.Rect,
        val viewport:EditorViewportEvidence,
        val density:Float,
        val leadingInset:Int,
        val trailingInset:Int
    )
    private fun awaitCopyArrangementGeometry():CopyArrangementGeometry {
        val args=InstrumentationRegistry.getArguments()
        val ciProfile=args.getString("minidawEvidence")=="true" &&
            android.os.Build.VERSION.SDK_INT==35 && android.os.Build.HARDWARE.contains("ranchu")
        val type=androidx.core.view.WindowInsetsCompat.Type.displayCutout() or
            androidx.core.view.WindowInsetsCompat.Type.systemGestures() or
            androidx.core.view.WindowInsetsCompat.Type.mandatorySystemGestures() or
            androidx.core.view.WindowInsetsCompat.Type.tappableElement()
        var candidate:CopyArrangementGeometry?=null
        var stableSamples=0
        var lastObservation=""
        try {
            rule.waitUntil(10_000) {
                val timeline=rule.onAllNodesWithContentDescription("MIDI arrangement.",substring=true)
                    .fetchSemanticsNodes().singleOrNull()
                val row=rule.onAllNodesWithContentDescription("Track 1: Piano").fetchSemanticsNodes().singleOrNull()
                val stage=rule.onAllNodesWithTag("evidence-stage").fetchSemanticsNodes().singleOrNull()
                val measured=if(timeline==null||row==null||stage==null)null else rule.runOnIdle {
                    val activity=rule.activity
                    val decor=activity.window.decorView
                    val wi=androidx.core.view.ViewCompat.getRootWindowInsets(decor)
                    val safe=wi?.getInsets(type)
                    val bounds=timeline.boundsInWindow
                    val trackBounds=row.boundsInWindow
                    val base=stage.boundsInWindow
                    val actualRail=bounds.left-base.left
                    val density=pxPerDp
                    val expectedRail=if(safe!=null && density>0f)
                        arrangementRailDp(usableWorkspaceDp(base.width/density,safe.left/density,safe.right/density),1f)*density+safe.left else Float.NaN
                    val landscape=activity.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE &&
                        decor.width>decor.height
                    // The initial run and both failed main attempts used the same
                    // CI Pixel gesture-navigation fixture. Its real left system
                    // gesture inset is nonzero once the native window is ready.
                    // Do not impose that condition on a valid zero-inset device.
                    val expectedInsets=if(android.os.Build.VERSION.SDK_INT>=30)
                        activity.windowManager.currentWindowMetrics.windowInsets.getInsets(type) else null
                    val insetsAgree=safe!=null && (expectedInsets==null ||
                        (safe.left==expectedInsets.left&&safe.right==expectedInsets.right))
                    val ready=decor.isAttachedToWindow&&decor.hasWindowFocus()&&landscape&&
                        wi?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())==false&&
                        insetsAgree&&safe!=null&&(!ciProfile||safe.left>0)&&
                        bounds.width>8&&bounds.height>8&&trackBounds.width>8&&trackBounds.height>8&&
                        trackBounds.center.y in bounds.top..bounds.bottom&&
                        kotlin.math.abs(actualRail-expectedRail)<=2f
                    lastObservation="focus=${decor.hasWindowFocus()} landscape=$landscape rootInsets=$safe metricsInsets=$expectedInsets rail=$actualRail expected=$expectedRail bounds=$bounds row=$trackBounds ci=$ciProfile"
                    if(ready&&safe!=null)CopyArrangementGeometry(bounds,trackBounds,timeline.config[EditorViewportKey],
                        density,safe.left,safe.right)else null
                }
                stableSamples=if(measured!=null && measured==candidate)stableSamples+1 else if(measured!=null)1 else 0
                candidate=measured
                stableSamples>=2
            }
            android.util.Log.i("MiniDawClipTarget","Copy arrangement ready: $lastObservation")
            return checkNotNull(candidate)
        }catch(t:Throwable){
            android.util.Log.e("MiniDawClipTarget","Copy arrangement not ready: $lastObservation",t)
            throw t
        }
    }

    @Test fun arrangementCopyClipImmediatelyStagesOneIndependentDuplicate(){
        val seed=MidiEditor(MidiProject.blank("Arrangement direct copy"))
        val id=seed.project.tracks.first().id
        seed.createClip(id,0L,1920L);seed.insertNote(id,0,60,480,720,91)
        enter(initialFixture=seed.project)
        val original=changed.get();val timeline=desc("MIDI arrangement.")
        try {
            val initial=awaitCopyArrangementGeometry()
            timeline.performTouchInput{click(Offset(((960L-initial.viewport.left)/initial.viewport.span*width).toFloat(),
                initial.row.center.y-initial.bounds.top))}
            awaitDesc("Copy clip")
            desc("Copy clip").performScrollTo().performTouchInput{click(center)}
            awaitDesc("Cancel paste")
            assertEquals(original,changed.get())
            val placement=awaitCopyArrangementGeometry()
            timeline.performTouchInput{val x=((3840-placement.viewport.left)/placement.viewport.span*width).toFloat()
                val y=placement.row.center.y-placement.bounds.top
                down(Offset(x+28*placement.density,y));advanceEventTime(750);moveTo(Offset(x,y));up()}
            rule.waitUntil(10_000){rule.onAllNodes(hasContentDescription("Confirm paste") and isEnabled()).fetchSemanticsNodes().size==1}
            assertEquals(original,changed.get());desc("Confirm paste").performTouchInput{click(center)}
            rule.waitUntil(10_000){changed.get().clipsForTrack(id).size==2}
            assertEquals(listOf(0L to 1920L,3840L to 5760L),changed.get().clipsForTrack(id).sortedBy{it.startTick}.map{it.startTick to it.endTick})
            val notes=MidiCodec.read(MidiCodec.write(changed.get())).notes().sortedBy{it.startTick}
            assertEquals(listOf(480L,4320L),notes.map{it.startTick});assertTrue(notes.all{it.endTick-it.startTick==240L&&it.key==60&&it.velocity==91&&it.channel==0})
            desc("Undo").assertIsEnabled().performClick()
            rule.waitUntil(10_000){changed.get().clipsForTrack(id).size==1}
            assertArrayEquals(MidiCodec.write(original),MidiCodec.write(changed.get()))
        }catch(t:Throwable){
            runCatching{dialogEvidence("arrangement-copy-failure")}
            runCatching{rule.onRoot().printToLog("MiniDawClipTarget")}
            runCatching{
                val windows=rule.runOnIdle{android.view.inspector.WindowInspector.getGlobalWindowViews().map{
                    "${it.javaClass.simpleName} focus=${it.hasWindowFocus()} attached=${it.isAttachedToWindow} shown=${it.isShown} size=${it.width}x${it.height}"
                }}
                android.util.Log.e("MiniDawClipTarget","Copy failure windows=$windows",t)
            }
            throw t
        }
    }

    @Test fun recordedNotesOnlyTakeLeavesImportedBackingPedalEditableAndOwnedByBacking(){
        // Read actual Type-1 bytes first, not a fabricated CC lane. The imported
        // track contains both notes and raw half-pedal/release messages.
        val seed=MidiEditor(MidiProject.blank("Imported backing pedal"))
        val seedId=seed.project.tracks.first().id
        seed.createClip(seedId,0,7680);seed.insertNote(seedId,0,60,960,1200,77)
        seed.setControl(seedId,0,480,64,51);seed.setControl(seedId,0,720,64,0)
        val initial=MidiCodec.read(MidiCodec.write(seed.project))
        val backing=initial.tracks.single().id
        assertNull(initial.sustainTrackForChannel(0))
        assertTrue(initial.controlIndex.hasController(0,64))
        assertTrue("Load test SoundFont: ${engine.lastError}",engine.loadDefaultSoundFont())
        assertTrue("Start emulator audio: ${engine.lastError}",engine.start())
        enter(initialFixture=initial)
        val ruler=arrangementRuler
        ruler.performTouchInput{click(Offset(width*1920f/15360f+1f,height-2f))}
        rule.waitUntil(10_000){ruler.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription]=="Grid tick 1920"}
        desc("Live record MIDI").performClick()
        rule.onNodeWithText("Channel 1 ·",substring=true).performScrollTo().performClick()
        rule.mainClock.autoAdvance=false
        try{
            rule.onNodeWithText("Start recording").performTouchInput{click(center)}
            rule.waitUntil(15_000){rule.mainClock.advanceTimeByFrame();rule.onAllNodesWithContentDescription("Stop live recording").fetchSemanticsNodes().isNotEmpty()}
            desc("Live piano keyboard.").performTouchInput{down(Offset(width*.55f,height*.88f))}
            android.os.SystemClock.sleep(220)
            rule.mainClock.advanceTimeByFrame()
            desc("Live piano keyboard.").performTouchInput{up()}
            // Leave room for a subsequent ordinary backing hold inside this take's view.
            android.os.SystemClock.sleep(1300)
            rule.mainClock.advanceTimeByFrame()
            desc("Stop live recording").performTouchInput{click(center)}
            rule.waitUntil(15_000){rule.mainClock.advanceTimeByFrame();changed.get().tracks.size==2&&changed.get().notes().size==2&&rule.onAllNodesWithContentDescription("Live record MIDI").fetchSemanticsNodes().isNotEmpty()}
        }finally{rule.mainClock.autoAdvance=true}
        val recorded=changed.get()
        val take=recorded.tracks.single{recorded.isRecordedTake(it.id)}
        val note=recorded.notes().single{it.trackId==take.id}
        val clip=recorded.clipsForTrack(take.id).single()
        assertFalse("Actual note-only recording must not own CC64",recorded.hasRecordedPedal(0))
        assertEquals(initial.tracks.single(),recorded.tracks.single{it.id==backing})
        // Put the real take before its backing track. The old shared-channel
        // writer selected the earlier take if its note was at the requested tick.
        val takeLabel="Track 2: ${take.name}"
        val enabledRail=hasContentDescription(takeLabel) and isEnabled() and hasClickAction()
        var stage="wait recording commit and real rail unlock"
        try{
            // Publication can arrive before the recording transaction clears its
            // command lock. The Live record MIDI description alone is insufficient;
            // a disabled rail must not be invoked by the test.
            rule.waitUntil(10_000){
                rule.onAllNodes(enabledRail).fetchSemanticsNodes().any{
                    it.config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription].startsWith("Selected") &&
                        it.boundsInRoot.width>8f && it.boundsInRoot.height>8f
                } &&
                    rule.onAllNodes(hasContentDescription("Live record MIDI") and isEnabled()).fetchSemanticsNodes().size==1 &&
                    rule.onAllNodesWithContentDescription("Live piano keyboard.",substring=true).fetchSemanticsNodes().isEmpty() &&
                    rule.onAllNodesWithText("Saving…").fetchSemanticsNodes().isEmpty() &&
                    rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() &&
                    rule.runOnIdle{
                        val decor=rule.activity.window.decorView
                        decor.hasWindowFocus() &&
                            androidx.core.view.ViewCompat.getRootWindowInsets(decor)
                                ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())==false
                    }
            }
            assertEquals(recorded,changed.get())
            val row=rule.onNode(enabledRail).assertIsDisplayed().assertIsEnabled()
            val rowBounds=row.fetchSemanticsNode().boundsInRoot
            val arrangementBounds=desc("MIDI arrangement.").fetchSemanticsNode().boundsInRoot
            assertTrue("Take rail is outside the playable timeline: $rowBounds / $arrangementBounds",
                rowBounds.right<=arrangementBounds.left+1 || rowBounds.left>=arrangementBounds.right-1)
            stage="single physical take rail tap: $rowBounds"
            android.util.Log.i("MiniDawTakeRail",stage)
            visualEvidence("recorded-take-rail-ready")
            row.performTouchInput{click(center)}
            stage="await direct track settings on the selected take"
            rule.waitUntil(10_000){rule.onAllNodes(hasText("Track properties") and hasAnyAncestor(isDialog())).fetchSemanticsNodes().size==1}
            assertEquals(recorded,changed.get())
            dialogEvidence("recorded-take-rail-context")
        }catch(e:Throwable){
            android.util.Log.e("MiniDawTakeRail","Failure at $stage",e)
            runCatching{dialogEvidence("recorded-take-rail-failure")}
            runCatching{
                val windows=rule.runOnIdle{android.view.inspector.WindowInspector.getGlobalWindowViews().map{
                    "${it.javaClass.simpleName} focused=${it.hasWindowFocus()} shown=${it.isShown} ime="+
                        androidx.core.view.ViewCompat.getRootWindowInsets(it)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())
                }}
                android.util.Log.e("MiniDawTakeRail","Native windows: $windows")
                val roots=rule.onAllNodes(isRoot(),useUnmergedTree=true)
                for(i in 0 until roots.fetchSemanticsNodes().size)
                    roots[i].printToString().chunked(2400).forEach{android.util.Log.i("MiniDawTakeRail","Compose root $i: $it")}
            }
            throw e
        }
        rule.onNodeWithText("Track properties").performScrollTo().performClick()
        desc("Move track earlier").performClick()
        rule.waitUntil(10_000){changed.get().tracks.first().id==take.id}
        rule.onNodeWithText("Cancel").performClick()
        awaitDesc("Existing Sustain CC64 on channel 1")
        openInlineSustain()
        awaitDesc("Sustain Pedal CC64 automation.")
        val graph=desc("Sustain Pedal CC64 automation.")
        assertTrue(graph.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].any{it.contains("Tap to add or select a point")})
        visualEvidence("note-only-take-editable-backing-cc64")
        fun points()=changed.get().controlIndex.query(0,64,0,Long.MAX_VALUE)
        fun values()=points().map{it.event.tick to (it.event.message as MidiMessage.Channel).data2}
        fun preservedTake(){assertEquals(take,changed.get().tracks.single{it.id==take.id});assertTrue(points().all{it.trackId==backing});assertFalse(changed.get().hasRecordedPedal(0))}
        val originalPoint=points().first().event.id
        menuTool("Edit CC64 values")
        awaitFirstRow("Tick 480 • value 51 • OFF")
        rule.onNodeWithText("Tick 480 • value 51 • OFF").performScrollTo().performClick()
        exactField("Value (0–127)").performScrollTo().performTextClearance()
        exactField("Value (0–127)").performTextInput("80")
        rule.onNodeWithText("Save event").performClick()
        rule.waitUntil(10_000){values()==listOf(480L to 80,720L to 0)}
        assertEquals(originalPoint,points().first().event.id)
        preservedTake()
        menuTool("Add pedal point")
        rule.waitUntil(10_000){rule.onAllNodes(hasSetTextAction() and hasText("Tick")).fetchSemanticsNodes().isNotEmpty()}
        exactField("Tick").performScrollTo().performTextClearance();exactField("Tick").performTextInput(note.startTick.toString())
        exactField("Value (0–127)").performScrollTo().performTextClearance();exactField("Value (0–127)").performTextInput("63")
        rule.onNodeWithText("Insert").performClick()
        rule.waitUntil(10_000){values()==listOf(480L to 80,720L to 0,note.startTick to 63)}
        preservedTake()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        val arrangement=desc("MIDI arrangement.")
        val av=visible(arrangement);val ab=arrangement.fetchSemanticsNode().boundsInRoot
        val rowY=desc("Track 1: ${take.name}").fetchSemanticsNode().boundsInRoot.center.y-ab.top
        arrangement.performTouchInput{doubleClick(Offset(((note.startTick-av.left)/av.span*width).toFloat(),rowY))}
        awaitDesc("Piano roll.")
        desc("Sustain track.").assertDoesNotExist()
        desc("Sustain options").assertDoesNotExist()
        val holdStart=((note.endTick+239)/120)*120
        val holdEnd=holdStart+480L
        assertTrue("Recording fixture needs positive room for a complete CC64 hold: $clip / $note",holdEnd<=clip.endTick)
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        openInlineSustain()
        awaitDesc("Sustain Pedal CC64 automation.")
        fun addPoint(t:Long,v:Int){
            menuTool("Add pedal point")
            rule.waitUntil(10_000){rule.onAllNodes(hasSetTextAction() and hasText("Tick")).fetchSemanticsNodes().isNotEmpty()}
            exactField("Tick").performScrollTo().performTextReplacement(t.toString())
            exactField("Value (0–127)").performScrollTo().performTextReplacement(v.toString())
            rule.onNodeWithText("Insert").performClick()
            rule.waitUntil(10_000){values().contains(t to v)&&rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()}
        }
        addPoint(holdStart,127);addPoint(holdEnd,0)
        val expected=listOf(480L to 80,720L to 0,note.startTick to 63,holdStart to 127,holdEnd to 0)
        rule.waitUntil(10_000){values()==expected}
        preservedTake()
        val result=changed.get()
        assertEquals(2,result.tracks.size)
        assertEquals(2 to 2,rawNoteCounts(MidiCodec.write(result)))
        val wire=MidiCodec.read(MidiCodec.write(result))
        assertEquals(expected,wire.controlIndex.query(0,64,0,Long.MAX_VALUE).map{it.event.tick to (it.event.message as MidiMessage.Channel).data2})
        visualEvidence("note-only-take-dedicated-backing-hold")
        // Moving this take must not drag the channel's newly authored backing pedal.
        val moved=MidiEditor(result)
        moved.moveClip(take.id,clip.id,clip.startTick+3840)
        val afterMove=MidiCodec.read(MidiCodec.write(moved.project))
        assertEquals(expected,afterMove.controlIndex.query(0,64,0,Long.MAX_VALUE).map{it.event.tick to (it.event.message as MidiMessage.Channel).data2})
        moved.deleteTrack(take.id)
        val afterDelete=MidiCodec.read(MidiCodec.write(moved.project))
        assertEquals(expected,afterDelete.controlIndex.query(0,64,0,Long.MAX_VALUE).map{it.event.tick to (it.event.message as MidiMessage.Channel).data2})
        assertEquals(1 to 1,rawNoteCounts(MidiCodec.write(moved.project)))
    }

    @Test fun importedMixedCc64OpensActualPedalWithoutCreatingTrack(){
        val seed=MidiEditor(MidiProject.blank("Existing pedal"))
        val id=seed.project.tracks.first().id
        seed.createClip(id,0,7680);seed.insertNote(id,0,60,960,1200,77)
        seed.setControl(id,0,960,64,51);seed.setControl(id,0,1440,64,0)
        val initial=MidiCodec.read(MidiCodec.write(seed.project))
        assertTrue(initial.controlIndex.hasController(0,64))
        assertNull(initial.sustainTrackForChannel(0))
        enter(initialFixture=initial)
        awaitDesc("Existing Sustain CC64 on channel 1")
        openInlineSustain()
        awaitDesc("Sustain Pedal CC64 automation.")
        assertEquals(initial,changed.get())
        visualEvidence("detected-imported-channel-pedal")
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        openTimelineClip(960)
        desc("Sustain track.").assertDoesNotExist()
        desc("Sustain options").assertDoesNotExist()
        assertEquals(initial,changed.get())
        assertArrayEquals(MidiCodec.write(initial),MidiCodec.write(changed.get()))
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        openTimelineClip(960)
        desc("Sustain track.").assertDoesNotExist()
        assertEquals(initial.tracks.size,changed.get().tracks.size)
    }

    @Test fun noteClipboardNeverEntersArrangementAndWholeClipsDuplicateAcrossChannels() {
        val seed=MidiEditor(MidiProject.blank("Scoped clipboard"))
        val id=seed.project.tracks.first().id
        val cid=seed.createClip(id,0,3840)
        seed.insertNote(id,0,60,960,1200,100)
        seed.moveClip(id,cid,3840)
        val other=seed.addTrack("Second channel",1)
        seed.createClip(other,0,1920)
        seed.insertNote(other,1,65,240,480,77)
        val original=seed.project
        enter(initialFixture=original)
        openTimelineClip(4800)
        val note=waitForInk()
        roll.performTouchInput{click(note.middle)}
        awaitDesc("Copy")
        desc("Copy").performClick()
        awaitDesc("Cancel paste");desc("Cancel paste").performClick()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        val timeline=desc("MIDI arrangement.")
        fun tap(row:String,tick:Long){
            val v=visible(timeline);val b=timeline.fetchSemanticsNode().boundsInRoot
            val y=desc(row).fetchSemanticsNode().boundsInRoot.center.y-b.top
            timeline.performTouchInput{click(Offset(((tick-v.left)/v.span*width).toFloat(),y))}
        }
        tap("Track 1: Piano",5760)
        awaitDesc("Copy clip")
        desc("Paste").assertDoesNotExist()
        desc("Editing tools").performClick()
        rule.onNode(hasText("Paste at cursor") and hasAnyAncestor(isDialog())).assertDoesNotExist()
        desc("Close menu").performClick()
        rule.waitUntil(10_000){rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() &&
            rule.runOnIdle{rule.activity.window.decorView.hasWindowFocus()}}
        assertArrayEquals(MidiCodec.write(original),MidiCodec.write(changed.get()))
        // The previous tap selected this same clip nearby. An intervening modal must
        // invalidate that tap; do not add a timeout-sized delay or retry this tap.
        tap("Track 1: Piano",4800)
        roll.assertDoesNotExist()
        awaitDesc("Copy clip");desc("Copy clip").performTouchInput{click(center)}
        awaitDesc("Cancel paste")
        val dst=railShow("Track 2: Second channel").fetchSemanticsNode().boundsInRoot
        val surface=timeline.fetchSemanticsNode().boundsInRoot
        val window=visible(timeline)
        timeline.performTouchInput{val x=((9600-window.left)/window.span*width).toFloat();val y=dst.center.y-surface.top
            down(Offset(x+30f*pxPerDp,y));advanceEventTime(750);moveTo(Offset(x,y));up()}
        rule.waitUntil(10_000){rule.onAllNodes(hasContentDescription("Confirm paste") and isEnabled()).fetchSemanticsNodes().size==1}
        assertSame(original,changed.get())
        desc("Confirm paste").performTouchInput{click(center)}
        rule.waitUntil(10_000){changed.get().clipsForTrack(other).size==2}
        val out=MidiCodec.read(MidiCodec.write(changed.get())).notes().sortedBy{it.startTick}
        assertEquals(listOf(240L,4800L,10560L),out.map{it.startTick})
        assertEquals(listOf(1,0,1),out.map{it.channel})
        assertEquals(listOf(65,60,60),out.map{it.key})
        assertEquals(listOf(77,100,100),out.map{it.velocity})
        assertEquals(listOf(0L to 1920L,9600L to 13440L),changed.get().clipsForTrack(other).sortedBy{it.startTick}.map{it.startTick to it.endTick})
        assertTrue(out.all{it.endTick-it.startTick==240L})
        desc("Undo").assertIsEnabled().performClick()
        rule.waitUntil(10_000){changed.get().clipsForTrack(other).size==1}
        assertArrayEquals(MidiCodec.write(original),MidiCodec.write(changed.get()))
        assertEquals(original.clipsForTrack(id),changed.get().clipsForTrack(id))
    }

    @Test fun unrelatedClipInkRemainsPresentWhileArrangementMovesAndCommits() {
        val seed=MidiEditor(MidiProject.blank("Retain neighbouring clip"))
        val id=seed.project.tracks.first().id
        seed.createClip(id,0,1920);seed.insertNote(id,0,60,240,1440,90)
        seed.createClip(id,3840,5760);seed.insertNote(id,0,61,4000,4400,81)
        enter(height=mutableIntStateOf(360),initialFixture=seed.project)
        val t=desc("MIDI arrangement.")
        val v=visible(t);val b=t.fetchSemanticsNode().boundsInRoot
        val r=desc("Track 1: Piano").fetchSemanticsNode().boundsInRoot
        fun x(tick:Long)=((tick-v.left)/v.span*b.width).toFloat()
        fun visibleLandmark():Boolean {
            val pixels=t.captureToImage().toPixelMap()
            // An untouched note away from the moved clip/grip, ruler and playhead.
            for(y in (r.top-b.top).toInt().coerceAtLeast(0) until (r.bottom-b.top).toInt().coerceAtMost(pixels.height)){
                for(xx in x(480).toInt().coerceAtLeast(0)..x(1200).toInt().coerceAtMost(pixels.width-1))
                    if(isNote(pixels[xx,y]))return true
            }
            return false
        }
        rule.waitUntil(10_000){visibleLandmark()}
        val body=Offset(x(4800),r.center.y-b.top)
        t.performTouchInput {down(body);moveBy(Offset(x(960)-x(0),0f));moveBy(Offset(x(960)-x(0),0f))}
        try {assertTrue("Neighbouring clip disappeared during drag",visibleLandmark())}
        finally { t.performTouchInput{up()} }
        assertTrue("Neighbouring clip disappeared in first sampled release frame",visibleLandmark())
        rule.waitUntil(10_000){changed.get().clipsForTrack(id).any{it.startTick>=5700}}
        assertTrue(visibleLandmark())
    }

    @Test fun copiedClipTracksFingerOnReceivingRowWithoutOriginOffset() {
        val seed=MidiEditor(MidiProject.blank("Copy under finger"))
        val source=seed.project.tracks.first().id
        seed.createClip(source,0,1920);seed.insertNote(source,0,67,480,960,80)
        val receiver=seed.addTrack("Receiver",2,41)
        seed.ensureSustainTrack(2)
        val initial=seed.project
        enter(height=mutableIntStateOf(360),initialFixture=initial)
        val timeline=desc("MIDI arrangement.")
        pianoRowPoint(960L).let{point->timeline.performTouchInput{click(point)}}
        awaitDesc("Copy clip");desc("Copy clip").performTouchInput{click(center)}
        awaitDesc("Cancel paste")
        val row=railShow("Track 2: Receiver").fetchSemanticsNode().boundsInRoot
        val box=timeline.fetchSemanticsNode().boundsInRoot;val v=visible(timeline)
        fun at(tick:Long)=Offset(((tick-v.left)/v.span*box.width).toFloat(),row.center.y-box.top)
        // Stay to the right of the floating bottom-center placement controls.
        val from=at(10560);val to=at(12480)
        require(from.x in 0f..box.width && to.x in 0f..box.width && to.y in 0f..box.height)
        timeline.performTouchInput{down(from);advanceEventTime(750);moveTo(to);up()}
        rule.waitUntil(10_000){rule.onAllNodes(hasContentDescription("Confirm paste") and isEnabled()).fetchSemanticsNodes().size==1}
        // The shared CH/first track row IS a valid target. A dedicated pedal row must
        // still invalidate a previous note destination without changing the MIDI.
        val shared=desc("Channel 3 settings").fetchSemanticsNode().boundsInRoot
        assertIndependentSharedRow(shared,row)
        val pedal=railShow("Track 3: Sustain Pedal").fetchSemanticsNode().boundsInRoot
        timeline.performTouchInput{val end=Offset(to.x,pedal.center.y-box.top);down(end+Offset(28f*pxPerDp,0f));advanceEventTime(750);moveTo(end);up()}
        rule.waitUntil(10_000){rule.onAllNodes(hasContentDescription("Confirm paste") and isNotEnabled()).fetchSemanticsNodes().size==1}
        assertSame(initial,changed.get())
        val restored=railShow("Track 2: Receiver").fetchSemanticsNode().boundsInRoot
        timeline.performTouchInput{val end=Offset(to.x,restored.center.y-box.top);down(end+Offset(28f*pxPerDp,0f));advanceEventTime(750);moveTo(end);up()}
        rule.waitUntil(10_000){rule.onAllNodes(hasContentDescription("Confirm paste") and isEnabled()).fetchSemanticsNodes().size==1}
        desc("Confirm paste").performTouchInput{click(center)}
        rule.waitUntil(10000){changed.get().clipsForTrack(receiver).size==1}
        val after=changed.get()
        assertEquals(12480L,after.clipsForTrack(receiver).single().startTick)
        assertEquals(initial.clipsForTrack(source),after.clipsForTrack(source))
        val notes=MidiCodec.read(MidiCodec.write(after)).notes().sortedBy{it.startTick}
        assertEquals(listOf(480L,12960L),notes.map{it.startTick})
        assertEquals(listOf(0,2),notes.map{it.channel})
    }

    @Test fun heldClipBodyMovesVerticallyToAnotherTrackWithoutCopying() {
        val seed=MidiEditor(MidiProject.blank("Vertical transfer"))
        val source=seed.project.tracks.first().id
        seed.createClip(source,0,3840);seed.insertNote(source,0,60,240,720,89)
        val receiver=seed.addTrack("Receiver",2,41)
        val original=seed.project
        enter(height=mutableIntStateOf(360),initialFixture=original)
        val t=desc("MIDI arrangement.")
        // If the physical phone only shows three complete rows, expose the
        // lower track. The source and receiving rows must both stay visible.
        railShow("Track 2: Receiver")
        val b=t.fetchSemanticsNode().boundsInRoot
        val v=visible(t)
        val x=((1920-v.left)/v.span*b.width).toFloat()
        fun row(tag:String):Offset {
            val y=desc(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center.y-b.top
            require(x in 0f..b.width && y in 0f..b.height)
            return Offset(x,y)
        }
        val from=row("Track 1: Piano");val dest=row("Track 2: Receiver")
        val holdMillis=android.view.ViewConfiguration.getLongPressTimeout().toLong()+250L
        val holdStart=android.os.SystemClock.uptimeMillis()
        t.performTouchInput {down(from);advanceEventTime(holdMillis)}
        try {
            // No movement until the platform recognises the actual held contact. Merely
            // advancing the synthetic event timestamp with no event to dispatch does
            // not let awaitPointerEventScope's timeout elapse on a real Android runner.
            android.os.SystemClock.sleep(holdMillis)
            rule.waitUntil(10_000){
                val selection=runCatching{t.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription]}.getOrNull()
                selection=="Selected clip ticks 0 to 3840, end exclusive"
            }
            assertTrue("Long press must have actually elapsed before moving",
                android.os.SystemClock.uptimeMillis()-holdStart>=holdMillis)
            android.util.Log.i("MiniDawFrame","Held arrangement source confirmed after ${android.os.SystemClock.uptimeMillis()-holdStart}ms, from=$from dest=$dest")
            assertSame("Holding must not mutate MIDI",original,changed.get())
            // Sample the actual outlined ghost WHILE the finger is down and between
            // rows. A ghost snapping between row centres must not pass.
            for(frac in listOf(.30f,.48f,.70f)) {
                val finger=Offset(from.x,from.y+(dest.y-from.y)*frac)
                t.performTouchInput{moveTo(finger)}
                rule.waitForIdle()
                val screen=t.captureToImage().toPixelMap()
                val outline=(0 until screen.height).filter{yy->
                    // A section of horizontal outer border; a one-pixel playhead or
                    // the "+" of an empty row cannot supply eight adjacent whites.
                    val xx=(x+4*pxPerDp).toInt()
                    (xx until minOf(xx+8,screen.width)).count{col->white(screen[col,yy])}>=8
                }
                android.util.Log.i("MiniDawFrame","Held arrangement sample $frac finger=$finger border=$outline density=$pxPerDp")
                visualEvidence("held-arrangement-ghost-${(frac*100).toInt()}")
                assertTrue("No two sides of moving real clip: $outline at $finger",outline.size>=2)
                val centre=(outline.first()+outline.last())*.5f
                assertEquals("Ghost followed vertical pointer at $frac (not row centre)",finger.y,centre,3f*pxPerDp)
                assertSame("Preview must not mutate MIDI",original,changed.get())
            }
            t.performTouchInput{moveTo(dest)}
        } finally {t.performTouchInput{up()}}
        rule.waitUntil(10000){changed.get().clipsForTrack(source).isEmpty()&&changed.get().clipsForTrack(receiver).size==1}
        val moved=changed.get()
        assertEquals(0L,moved.clipsForTrack(receiver).single().startTick)
        val note=MidiCodec.read(MidiCodec.write(moved)).notes().single()
        assertEquals(2,note.channel);assertEquals(240L,note.startTick);assertEquals(720L,note.endTick)
        assertEquals(89,note.velocity)
        desc("Confirm paste").assertDoesNotExist()
        desc("Undo").assertIsEnabled().performTouchInput{click(center)}
        rule.waitUntil(10000){changed.get().clipsForTrack(source).size==1&&changed.get().clipsForTrack(receiver).isEmpty()}
        assertArrayEquals(MidiCodec.write(original),MidiCodec.write(changed.get()))
    }

    @Test fun stationaryLongPressAtEdgeScrollsAndDropsOnActualOffscreenOwner() {
        val seed=MidiEditor(MidiProject.blank("Stationary drag edge"))
        val source=seed.project.tracks.first().id
        seed.createClip(source,0,3840);seed.insertNote(source,0,60,240,720,89)
        for(ch in 1..15)seed.addTrack("Receiver $ch",ch,41)
        val original=seed.project
        enter(height=mutableIntStateOf(320),initialFixture=original)
        val timeline=desc("MIDI arrangement.")
        val rect=timeline.fetchSemanticsNode().boundsInRoot
        val start=pianoRowPoint(1920)
        val edge=Offset(start.x,rect.height-4f*pxPerDp)
        fun edgeOwner():Int?=(1..15).firstOrNull{ch->
            rule.onAllNodesWithContentDescription("Track ${ch+1}: Receiver $ch").fetchSemanticsNodes()
                .any{val r=it.boundsInRoot; r.height>0 && edge.y+rect.top>=r.top && edge.y+rect.top<r.bottom}
        }
        val before=edgeOwner()?:0
        rule.mainClock.autoAdvance=false
        try{
            timeline.performTouchInput{down(start);advanceEventTime(750);moveTo(edge)}
            // No new pointer MOVE in this loop. Advance one render frame at a time.
            var expected:Int?=null
            for(i in 0 until 180){
                rule.mainClock.advanceTimeByFrame()
                val at=edgeOwner()
                if(at!=null&&at>before+1){expected=at;break}
            }
            val dest=requireNotNull(expected){"Holding stationary did not reveal a different track; initial $before"}
            assertSame(original,changed.get())
            timeline.performTouchInput{up()}
            rule.mainClock.autoAdvance=true
            rule.waitUntil(10000){changed.get().clipsForTrack(source).isEmpty()}
            val event=MidiCodec.read(MidiCodec.write(changed.get())).notes().single()
            assertEquals("Commit to the row physically underneath released finger",dest,event.channel)
            assertEquals(240L,event.startTick);assertEquals(720L,event.endTick);assertEquals(89,event.velocity)
        } finally {rule.mainClock.autoAdvance=true}
    }

    /** Capture the pane while TWO pointers remain down, rather than only the final
     * post-release repaint. Track color, the true MIDI region and the observed zoom
     * must all survive each sweep. A fixed screen-space screenshot is not an oracle. */
    private fun livePinch(node:SemanticsNodeInteraction, inspect:(Int)->Unit) {
        val size=node.fetchSemanticsNode().boundsInRoot
        val v=visible(node);val grid=(size.width-v.gutter).coerceAtLeast(1f)
        val centre=Offset(v.gutter+grid*.42f,v.ruler+(size.height-v.ruler)*.48f)
        val original=changed.get()
        fun pos(radius:Float,side:Int)=centre+Offset(side*radius*grid,0f)
        val samples=mutableListOf<Double>()
        // Wait only for initial asynchronous project loading. Every frame of the
        // actual held gesture is checked immediately, without retrying a failed frame.
        rule.waitUntil(10_000){try{inspect(-1);true}catch(_:AssertionError){false}}
        node.performTouchInput{down(0,pos(.095f,-1));down(1,pos(.095f,1))}
        try{
            for((i,radius) in listOf(.115f,.14f,.175f,.15f,.12f,.10f).withIndex()){
                node.performTouchInput{
                    updatePointerTo(0,pos(radius,-1));updatePointerTo(1,pos(radius,1));move()
                }
                samples+=visible(node).span
                inspect(i)
                assertSame("Pinch must not change notes, clips or CC64",original,changed.get())
            }
        } finally {node.performTouchInput{up(1);up(0)}}
        assertTrue("The camera must have zoomed in AND out before release: $samples",
            samples[2]<samples.first()*.93 && samples.last()>samples[2]*1.08)
    }

    @Test fun heldVelocityPinchAndRollPinchShareEveryFrameWithoutEditing(){
        enter(secondNote=true)
        desc("Swipe up to show velocity lane").performClick()
        val lane=desc("Velocity lane.");awaitDesc("Velocity lane.")
        val before=changed.get();val bytes=MidiCodec.write(before)
        fun aligned(){
            val a=visible(roll);val b=visible(lane)
            assertEquals(a.left,b.left,1e-6);assertEquals(a.span,b.span,1e-6)
            assertEquals(a.gutter,b.gutter,1f)
            assertSame(before,changed.get())
        }
        livePinch(lane){aligned()}
        livePinch(roll){aligned()}
        assertArrayEquals(bytes,MidiCodec.write(changed.get()))
        desc("Undo").assertIsNotEnabled()
    }

    @Test fun velocityStrokeThenSecondContactAcrossPanesCancelsUntilAllFingersUp(){
        enter();desc("Swipe up to show velocity lane").performClick()
        val lane=desc("Velocity lane.");awaitDesc("Velocity lane.")
        val stage=rule.onNodeWithTag("evidence-stage")
        val sb=stage.fetchSemanticsNode().boundsInRoot
        val lb=lane.fetchSemanticsNode().boundsInRoot
        val rb=roll.fetchSemanticsNode().boundsInRoot
        val before=changed.get();val view=visible(lane)
        val bar=lb.left-sb.left+view.gutter+((before.notes().single().startTick-view.left)/view.span*(lb.width-view.gutter)).toFloat()
        val first=Offset(bar,lb.top-sb.top+lb.height*.6f)
        val second=Offset(rb.left-sb.left+rb.width*.80f,rb.top-sb.top+rb.height*.55f)
        stage.performTouchInput{
            down(0,first);advanceEventTime(170)
            moveTo(0,first+Offset(0f,lb.height*.19f));advanceEventTime(50)
            down(1,second);moveTo(1,second-Offset(rb.width*.16f,0f))
        }
        val zoomed=visible(lane)
        assertTrue("Pinch must move the shared camera before release",zoomed.span>view.span*1.03)
        assertEquals(visible(roll).span,zoomed.span,0.0)
        assertSame(before,changed.get())
        stage.performTouchInput{up(1);moveTo(0,first+Offset(30f,-6f));up(0)}
        rule.waitForIdle()
        assertSame("No note or velocity committed on final UP",before,changed.get())
        desc("Undo").assertIsNotEnabled()
        val after=visible(lane)
        val noteX=after.gutter+((before.notes().single().startTick-after.left)/after.span*(lb.width-after.gutter)).toFloat()
        lane.performTouchInput{click(Offset(noteX,height*.83f))}
        rule.waitUntil(5000){changed.get()!==before}
        assertTrue(changed.get().notes().single().velocity in 1..35)
        desc("Undo").performClick()
        rule.waitUntil(5000){changed.get().notes().single().velocity==before.notes().single().velocity}
    }

    @Test fun explicitFitClipShowsWholeLongClipWithoutChangingSong(){
        val seed=MidiEditor(MidiProject.blank("Long clip beyond playback"))
        val id=seed.project.tracks.first().id
        seed.createClip(id,0L,480L*8192)
        seed.insertNote(id,0,60,960,1200,99)
        enter(initialFixture=seed.project)
        val p=pianoRowPoint(1000);desc("MIDI arrangement.").performTouchInput{doubleClick(p)}
        awaitDesc("Piano roll.")
        assertTrue("Opening does not impose full overview",visible(roll).span<480L*8192)
        desc("Editing tools").performClick()
        rule.onNodeWithText("View").performScrollTo().performClick()
        rule.onNodeWithText("Fit clip").performScrollTo().performClick()
        val fitted=visible(roll)
        assertEquals(0.0,fitted.left,0.0);assertEquals((480L*8192).toDouble(),fitted.span,0.0)
        assertSame(seed.project,changed.get())
    }

    private fun dominantInk(node:SemanticsNodeInteraction, first:Long, last:Long, top:Float, bottom:Float,
                            strong:Boolean, label:String):Int {
        val frame=node.captureToImage().asAndroidBitmap()
        val view=visible(node)
        val w=frame.width
        fun at(t:Long)=(view.gutter+(t-view.left)/view.span*(w-view.gutter)).roundToInt()
        val left=maxOf(at(first),(view.gutter+2).toInt(),1)
        val right=minOf(at(last),w-2)
        require(right-left>=4){"Invisible fixture landmark $label at camera $view: $left..$right"}
        val t=maxOf(top.toInt(),0);val b=minOf(bottom.toInt(),frame.height-1)
        val histogram=HashMap<Int,Int>()
        for(y in t..b)for(x in left..right step 2){
            val rgb=frame.getPixel(x,y)
            val r=android.graphics.Color.red(rgb);val g=android.graphics.Color.green(rgb);val blue=android.graphics.Color.blue(rgb)
            if(r-g>=(if(strong)31 else 9) && blue>g+3 && r>(if(strong)104 else 30))histogram[rgb]=(histogram[rgb]?:0)+1
        }
        val mode=histogram.maxByOrNull{it.value}
        assertTrue("No $label ink in MIDI landmark [$left,$right] [$t,$b] camera=$view",mode!=null && mode.value>=4)
        return checkNotNull(mode).key
    }

    private fun sameFlatTint(label:String,base:Int,seen:Int){
        for(shift in listOf(0,8,16))assertTrue("$label changed colour ${base.toUInt().toString(16)} -> ${seen.toUInt().toString(16)}",
            kotlin.math.abs(((base ushr shift) and 255)-((seen ushr shift) and 255))<=1)
    }

    private fun pinchSeed():MidiEditor {
        val seed=MidiEditor(MidiProject.blank("Live pinch evidence"))
        val id=seed.project.tracks.first().id
        seed.createClip(id,0,15360)
        seed.insertNote(id,0,60,800,13500,91)
        seed.setBackingPedalPoint(id,0,900,96);seed.setBackingPedalPoint(id,0,13800,0)
        return seed
    }

    @Test fun arrangementKeepsClipAndPedalColoredThroughSixLivePinchFrames() {
        enter(initialFixture=pinchSeed().project)
        val t=desc("MIDI arrangement.")
        val b=t.fetchSemanticsNode().boundsInRoot
        val r=desc("Track 1: Piano").fetchSemanticsNode().boundsInRoot
        val pedal=desc("Existing Sustain CC64 on channel 1").fetchSemanticsNode().boundsInRoot
        var base=0
        livePinch(t){i->
            val c=dominantInk(t,3200,8700,r.center.y-b.top-3*pxPerDp,r.center.y-b.top+3*pxPerDp,false,"clip fill $i")
            if(i<0)base=c else sameFlatTint("Arrangement clip $i",base,c)
            // Exclude lower half: a flat, missing-pedal baseline must not pass.
            dominantInk(t,3200,8700,pedal.top-b.top+5*pxPerDp,pedal.center.y-b.top,true,"active CC64 $i")
        }
    }

    @Test fun rollKeepsOrdinaryNoteTintAcrossSixLivePinchFrames() {
        enter(initialFixture=pinchSeed().project)
        val t=desc("MIDI arrangement.")
        val point=pianoRowPoint(3300);t.performTouchInput{doubleClick(point)}
        awaitDesc("Piano roll.")
        waitForInk()
        var base=0
        livePinch(roll){i->
            val v=visible(roll)
            val c=dominantInk(roll,3600,8900,v.ruler+1,roll.fetchSemanticsNode().boundsInRoot.height-20*pxPerDp,true,"roll note $i")
            if(i<0)base=c else sameFlatTint("Piano roll note $i",base,c)
        }
    }

    @Test fun cc64GraphKeepsActualOnPlateauThroughoutSixLivePinchFrames() {
        enter(initialFixture=pinchSeed().project)
        openInlineSustain()
        val graph=desc("Sustain Pedal CC64 automation.")
        awaitDesc("Sustain Pedal CC64 automation.")
        livePinch(graph){i->
            val v=visible(graph); val h=graph.fetchSemanticsNode().boundsInRoot.height
            dominantInk(graph,3200,8700,v.ruler+.08f*(h-v.ruler), v.ruler+.52f*(h-v.ruler),true,"CC64 ON sustain $i")
        }
    }

    @Test fun newClipActionOpensOnRightOfTappedCellAndDoesNotReflowTimeline() {
        val seed=MidiEditor(MidiProject.blank("Popup location"));enter(initialFixture=seed.project)
        val track=desc("Track 1: Piano");val timeline=desc("MIDI arrangement.")
        val before=timeline.fetchSemanticsNode().boundsInRoot
        val row=track.fetchSemanticsNode().boundsInRoot
        val tap=Offset(before.width*.30f,row.center.y-before.top)
        timeline.performTouchInput{click(tap)}
        val action=desc("+ New clip");awaitDesc("+ New clip")
        val box=action.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("New clip must open on the right of the pointer",box.left>=before.left+tap.x-1f)
        assertTrue("New clip must occupy the touched row, not the ruler",box.center.y in row.top..row.bottom)
        assertEquals(before,timeline.fetchSemanticsNode().boundsInRoot)
        assertTrue(changed.get().clipsForTrack(seed.project.tracks.first().id).isEmpty())
        action.performTouchInput{click(center)}
        rule.waitUntil(10000){changed.get().clipsForTrack(seed.project.tracks.first().id).size==1}
    }

    @Test fun copiedArrangementClipNeverOffersNotePasteInFreshRoll(){
        val e=MidiEditor(MidiProject.blank("Clip clipboard in roll"))
        val id=e.project.tracks.first().id
        e.createClip(id,0,3840);e.insertNote(id,0,60,960,1200,100)
        val original=e.project
        enter(initialFixture=original)
        val t=desc("MIDI arrangement.")
        pianoRowPoint(960L).let { at -> t.performTouchInput { click(at) } }
        awaitDesc("Copy clip");desc("Copy clip").performClick()
        awaitDesc("Cancel paste");desc("Cancel paste").performClick()
        // Copy/Cancel separated the taps on the same clip. This first tap must
        // still select, never open the roll using the historical DOWN as tap one.
        pianoRowPoint(960L).let { at -> t.performTouchInput { click(at) } }
        roll.assertDoesNotExist()
        awaitDesc("Edit");desc("Edit").performTouchInput{click(center)}
        awaitDesc("Piano roll.")
        val ink=waitForInk()
        roll.performTouchInput{click(ink.middle)}
        awaitDesc("Copy")
        desc("Paste").assertDoesNotExist()
        desc("Editing tools").performClick()
        rule.onNode(hasText("Paste at cursor") and hasAnyAncestor(isDialog())).assertDoesNotExist()
        desc("Close menu").performClick()
        assertArrayEquals(MidiCodec.write(original),MidiCodec.write(changed.get()))
    }

    @Test fun invalidPedalTickRemainsInDialogAndDoesNotEditProject() {
        val seed=MidiEditor(MidiProject.blank("Pedal bounds"))
        val pedal=seed.ensureSustainTrack(0)
        val cid=seed.createClip(pedal,0,1920)
        seed.moveClip(pedal,cid,1920)
        val original=seed.project
        enter(initialFixture=original)
        val timeline=desc("MIDI arrangement.")
        val row=desc("Track 2: Sustain Pedal")
        val y=row.fetchSemanticsNode().boundsInRoot.center.y-timeline.fetchSemanticsNode().boundsInRoot.top
        timeline.performTouchInput { doubleClick(Offset(width*2400f/15360f,y)) }
        awaitDesc("Sustain Pedal CC64 automation.")
        desc("Editing tools").performClick()
        rule.onNode(hasText("Edit CC64 values") and hasAnyAncestor(isDialog())).performScrollTo().performClick()
        rule.waitUntil(10_000){rule.onAllNodes(hasSetTextAction() and hasText("Tick")).fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithText("Clip ticks 1920–3839").assertIsDisplayed()
        val tick=rule.onNode(hasSetTextAction() and hasText("Tick"))
        tick.performTextClearance();tick.performTextInput("3840")
        rule.onNodeWithText("Insert").assertIsNotEnabled()
        tick.assertTextContains("3840")
        assertEquals(original,changed.get())
        tick.performTextClearance();tick.performTextInput("2400")
        rule.onNodeWithText("Insert").assertIsEnabled().performClick()
        rule.waitUntil(10_000){changed.get()!==original}
        val values=MidiCodec.read(MidiCodec.write(changed.get())).timeline().mapNotNull{
            val m=it.event.message as? MidiMessage.Channel
            if(m?.command==0xb0 && m.channel==0 && m.data1==64)it.event.tick to m.data2 else null
        }
        assertTrue("Valid global tick must translate to pedal source only once: $values",2400L to 127 in values)
    }

    private fun menuTool(label:String){
        desc("Editing tools").performClick()
        rule.onNode(hasText(label) and hasAnyAncestor(isDialog())).performScrollTo().performClick()
    }
    private fun awaitFirstRow(label:String){
        rule.waitUntil(10_000){rule.onAllNodesWithText(label,substring=true).fetchSemanticsNodes().isNotEmpty()}
    }
    private fun exactField(label:String)=rule.onNode(hasSetTextAction() and hasText(label))
    private fun openTimelineClip(tick:Long,row:Int=1,title:String="Piano"){
        val timeline=desc("MIDI arrangement.")
        val y=desc("Track $row: $title").fetchSemanticsNode().boundsInRoot.center.y-timeline.fetchSemanticsNode().boundsInRoot.top
        timeline.performTouchInput{doubleClick(Offset(width*tick/15360f,y))}
        try{awaitDesc("Piano roll.")}catch(t:Throwable){
            runCatching { visualEvidence("open-timeline-clip-failure") }
            runCatching { rule.onRoot().printToLog("MiniDawClipTarget") }
            throw t
        }
    }
    @Test fun newProjectSecondClipLeftGripPadsFreeTimeWithoutMovingItsRightEdge() {
        val seed=MidiEditor(MidiProject.blank("Untitled"))
        val track=seed.project.tracks.first().id
        seed.createDefaultClip(track,0)
        val second=seed.createDefaultClip(track,3840)
        val original=seed.project
        enter(initialFixture=original)
        val arrangement=desc("MIDI arrangement.")
        val before=original.clipsForTrack(track).single{it.id==second}
        val v=visible(arrangement)
        val box=arrangement.fetchSemanticsNode().boundsInRoot
        val y=desc("Track 1: Piano").fetchSemanticsNode().boundsInRoot.center.y-box.top
        fun x(t:Long)=((t-v.left)/v.span*box.width).toFloat()
        arrangement.performTouchInput{click(Offset(x(4500),y))}
        awaitDesc("Edit")
        // Start just outside the painted left edge, on its handle, as on a handset.
        // The old source-range guard rejected every left extension of this empty clip.
        arrangement.performTouchInput{
            down(Offset(x(before.startTick)-2f*pxPerDp,y))
            moveBy(Offset(x(2880)-x(3840),0f));up()
        }
        rule.waitUntil(10_000){changed.get().clipsForTrack(track).single{it.id==second}.startTick<before.startTick}
        val after=changed.get().clipsForTrack(track).single{it.id==second}
        assertTrue(after.startTick in 1920L until before.startTick)
        assertEquals(before.copy(startTick=after.startTick),after)
        assertEquals(original.tracks,changed.get().tracks)
        assertArrayEquals(MidiCodec.write(original),MidiCodec.write(changed.get()))
        desc("Undo").assertIsEnabled().performClick()
        rule.waitUntil(10_000){changed.get().clipLayout==original.clipLayout}
    }

    @Test fun shortLandscapeLargeTextMenusReachLastRowAndDismissWithoutEditing() {
        enter(duration=480L,height=mutableIntStateOf(220),fontScale=1.45f)
        val original=changed.get()
        val note=waitForInk().middle
        roll.performTouchInput{click(note)}
        awaitDesc("Copy")
        fun openTools(){
            desc("Editing tools").assertHasClickAction().performClick()
            rule.onNodeWithText("Piano roll tools").assertIsDisplayed()
        }
        fun closed(){
            rule.waitUntil(10_000){rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()}
            roll.assertIsDisplayed()
            assertSame(original,changed.get())
        }
        openTools()
        val last=dialogAction("View").performScrollTo().assertIsDisplayed().assertIsEnabled()
        dialogEvidence("short-large-font-scroll-to-view")
        last.performTouchInput{click(center)}
        dialogAction("Seek to tick").performScrollTo().assertIsDisplayed()
        desc("Close menu").assertIsDisplayed().performTouchInput{click(center)}
        closed()
        openTools()
        // Platform Back must close the active Dialog, not close the underlying piano roll.
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        closed()
    }

    @Test fun emptyCellMenuAtFarRightKeepsActionInsideWorkspaceAndCreatesOnlyOnTap() {
        val seed=MidiProject.blank("Right edge")
        enter(initialFixture=seed,height=mutableIntStateOf(220),fontScale=1.45f)
        val timeline=desc("MIDI arrangement.")
        val rect=timeline.fetchSemanticsNode().boundsInRoot
        val row=desc("Track 1: Piano").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        timeline.performTouchInput{click(Offset(width*.965f,row.center.y-rect.top))}
        awaitDesc("+ New clip")
        val action=desc("+ New clip").assertHasClickAction().assertIsDisplayed()
        val a=action.fetchSemanticsNode().boundsInRoot
        val stage=rule.onNodeWithTag("evidence-stage").fetchSemanticsNode().boundsInRoot
        assertTrue("action outside safe workspace: $a / $stage",a.left>=stage.left&&a.right<=stage.right+1f&&a.top>=stage.top&&a.bottom<=stage.bottom+1f)
        assertSame(seed,changed.get())
        visualEvidence("short-large-font-context-right-edge")
        action.performTouchInput{click(center)}
        rule.waitUntil(10_000){changed.get().clipsForTrack(seed.tracks.first().id).size==1}
        roll.assertDoesNotExist()
        assertTrue(changed.get().notes().isEmpty())
    }

    @Test fun openingAClipShowsOtherTracksAtTheirProjectBeatsWithoutEditingThem() {
        val e=MidiEditor(MidiProject.blank("References"))
        val piano=e.project.tracks.first().id
        e.createClip(piano,0,7680)
        e.insertNote(piano,0,60,960,1440,90)
        val sibling=e.addTrack("Same channel",0)
        e.insertNote(sibling,0,58,1440,2160,95)
        val other=e.addTrack("Different channel",1)
        e.insertNote(other,1,56,2880,3600,95)
        val original=e.project
        val height=mutableIntStateOf(320)
        enter(initialFixture=original,height=height)
        openTimelineClip(1000)
        fun viewAction(label:String){menuTool("View");dialogAction(label).performScrollTo().performClick()}
        viewAction("Fit clip")
        fun hasStripes():Pair<Boolean,Boolean>{
            val view=roll.fetchSemanticsNode().config[EditorViewportKey]
            val bmp=roll.captureToImage().toPixelMap()
            fun at(tick:Long):Boolean{
                val x=(view.gutter+(tick-view.offset-view.left)/view.span*(bmp.width-view.gutter)).toInt()
                check(x in 0 until bmp.width)
                return (view.ruler.toInt()+1 until bmp.height).any{y->bmp[x,y].toArgb()==0xff69747b.toInt()}
            }
            return at(1800) to at(3240)
        }
        rule.waitUntil(10_000){hasStripes()==(true to true)}
        viewAction("Hide other tracks")
        rule.waitUntil(10_000){hasStripes()==(false to false)}
        viewAction("Show other tracks")
        rule.waitUntil(10_000){hasStripes()==(true to true)}
        // A viewport move and layout-height change must not change project beat alignment.
        viewAction("Move timeline right")
        viewAction("Move timeline left")
        rule.runOnIdle{height.intValue=265}
        rule.waitUntil(10_000){hasStripes()==(true to true)}
        assertSame(original,changed.get())
    }

    @Test fun arrangementAccessibleSelectionAndRollInspectorUseAudibleProjectTime(){
        val seed=MidiEditor(MidiProject.blank("Projected editing"))
        val id=seed.project.tracks.first().id;val clip=seed.createClip(id,0,1920)
        seed.insertNote(id,0,60,91,128,90);seed.insertNote(id,0,65,1200,1290,80)
        seed.splitClip(id,clip,960)
        seed.deleteClip(id,seed.project.clipsForTrack(id).last().id)
        seed.moveClip(id,clip,37)
        enter(initialFixture=seed.project)
        desc("Editing tools").performClick()
        rule.onNode(hasText("Select notes") and hasAnyAncestor(isDialog())).assertDoesNotExist()
        desc("Close menu").performClick()
        openTimelineClip(480)
        menuTool("Select notes")
        awaitFirstRow("C4 • tick 128")
        rule.onNodeWithText("C4 • tick 128",substring=true).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("F4 •",substring=true).assertDoesNotExist()
        desc("Select all").performClick()
        rule.onNodeWithText("Select 1").performClick()
        menuTool("Snap selection")
        rule.waitUntil(10_000){changed.get().notes().first().startTick==83L}
        val out=MidiCodec.read(MidiCodec.write(changed.get())).notes().single()
        assertEquals(120L,out.startTick);assertEquals(157L,out.endTick)
        assertEquals("Hidden sources must survive projected selection",1200L,changed.get().notes().last().startTick)
        menuTool("Copy 1 notes")
        awaitDesc("Cancel paste");desc("Cancel paste").performClick()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        val a=desc("Track 1: Piano").fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertFalse(a.any{it.label=="Select all track notes"})
        desc("Editing tools").performClick()
        rule.onNode(hasText("Paste at cursor") and hasAnyAncestor(isDialog())).assertDoesNotExist()
        desc("Close menu").performClick()
        openTimelineClip(480)
        menuTool("Edit notes")
        awaitFirstRow("C4 • tick 120")
        rule.onNodeWithText("C4 • tick 120",substring=true).performScrollTo().performClick()
        exactField("Start tick").assertTextContains("120")
        exactField("End tick").assertTextContains("157")
        exactField("End tick").performScrollTo().performTextClearance();exactField("End tick").performTextInput("180")
        rule.onNodeWithText("Save note").performClick()
        rule.waitUntil(10_000){changed.get().notes().first().endTick==143L}
        assertEquals(180L,MidiCodec.read(MidiCodec.write(changed.get())).notes().single().endTick)
        val rollNode=roll.fetchSemanticsNode()
        val visible=rollNode.config[EditorViewportKey]
        val gutter=visible.gutter
        // The gesture target must use the actual drawing/hit-test rail, not a nearby button
        // whose width may change. The collapsed grip itself cannot overhang the note grid.
        assertTrue("Collapsed velocity grip overlaps note grid",
            desc("Swipe up to show velocity lane").fetchSemanticsNode().boundsInRoot.right
                <= rollNode.boundsInRoot.left+gutter+1f)
        // Visible clip is project 37..997. Touch on project tick 311 must snap to
        // 360, not the nearest source grid (277). The old test never exercised a real tap.
        val empty=Offset(gutter+((311-visible.offset-visible.left)/visible.span*(rollNode.boundsInRoot.width-gutter)).toFloat(),rollNode.boundsInRoot.height*.36f)
        // The inspector selected the edited note. An outside tap must clear
        // that selection without changing either visible or hidden MIDI.
        rule.waitForIdle()
        val inspectedProject=changed.get()
        val inspectedBytes=MidiCodec.write(inspectedProject)
        roll.performTouchInput{click(empty)}
        rule.waitForIdle()
        assertSame("Cancelling the inspector selection must not publish a MIDI revision",inspectedProject,changed.get())
        assertArrayEquals(inspectedBytes,MidiCodec.write(changed.get()))
        desc("Copy").assertDoesNotExist()
        roll.performTouchInput{click(empty)}
        rule.waitUntil(10_000){changed.get().notes().size==3}
        val starts=MidiCodec.read(MidiCodec.write(changed.get())).notes().map{it.startTick}
        assertEquals(listOf(120L,360L),starts)
    }

    @Test fun explicitWholeNoteEditChangesPitchAcrossSplitWithoutAlteringHiddenTiming(){
        val seed=MidiEditor(MidiProject.blank("Shared note"))
        val id=seed.project.tracks.first().id;val clip=seed.createClip(id,0,1920)
        seed.insertNote(id,0,60,240,1200,84)
        seed.splitClip(id,clip,960);val rhs=seed.project.clipsForTrack(id).last()
        seed.moveClip(id,rhs.id,1920)
        enter(initialFixture=seed.project)
        openTimelineClip(2100)
        menuTool("Edit notes")
        awaitFirstRow("C4 • tick 1920")
        rule.onNodeWithText("C4 • tick 1920",substring=true).performScrollTo().performClick()
        rule.onNodeWithText("Save note").assertIsNotEnabled()
        desc("Delete note").assertDoesNotExist()
        desc("Edit whole note").performScrollTo().performClick()
        exactField("Start tick").assertDoesNotExist()
        exactField("MIDI key").performScrollTo().performTextClearance();exactField("MIDI key").performTextInput("62")
        rule.onNodeWithText("Save whole note").performClick()
        rule.waitUntil(10_000){changed.get().notes().single().key==62}
        val raw=changed.get().notes().single()
        assertEquals(240L to 1200L,raw.startTick to raw.endTick)
        val parts=MidiCodec.read(MidiCodec.write(changed.get())).notes()
        assertEquals(listOf(240L to 960L,1920L to 2160L),parts.map{it.startTick to it.endTick})
        assertTrue(parts.all{it.key==62&&it.velocity==84})
    }

    @Test fun dedicatedSustainPointMovesExistingHoldWithoutCreatingAnother(){
        val seed=MidiEditor(MidiProject.blank("Sustain points"));val id=seed.project.tracks.first().id
        seed.createClip(id,0,7680);seed.insertNote(id,0,60,960,1200,77)
        seed.setControl(id,0,960,64,110);seed.setControl(id,0,2880,64,0)
        enter(initialFixture=seed.project);openTimelineClip(960)
        desc("Sustain track.").assertDoesNotExist()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        openInlineSustain()
        awaitDesc("Sustain Pedal CC64 automation.")
        fun points()=changed.get().controlIndex.query(0,64,0,Long.MAX_VALUE).map{it.event.tick to (it.event.message as MidiMessage.Channel).data2}
        fun move(old:Long,value:Int,to:Long){
            menuTool("Edit CC64 values")
            val label="Tick $old • value $value • "+if(value>=64)"ON" else "OFF"
            rule.onNodeWithText(label).performScrollTo().performClick()
            exactField("Tick").performScrollTo().performTextReplacement(to.toString())
            rule.onNodeWithText("Save event").performClick()
            rule.waitUntil(10_000){points().contains(to to value)&&rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()}
        }
        move(960,110,1440);move(2880,0,2400)
        val exported=MidiCodec.read(MidiCodec.write(changed.get()))
        assertEquals(110,exported.controlIndex.valueAt(0,64,1440))
        assertEquals(0,exported.controlIndex.valueAt(0,64,2400))
        assertEquals(listOf(1440L to 110,2400L to 0),points())
        assertEquals(2,exported.controlIndex.query(0,64,0,Long.MAX_VALUE).size)
        assertEquals(1,changed.get().tracks.size)
    }

    @Test fun inlinePedalShowsMovedTakeAndNeverEditsItsSyntheticPlaybackEvents(){
        val seed=MidiEditor(MidiProject.blank("Pedal playback preview"));val id=seed.project.tracks.first().id
        seed.createClip(id,0,3840);seed.insertNote(id,0,60,600,840,77)
        val take=checkNotNull(seed.commitChannelTake(0,0,960,
            listOf(game.papiano.midieditor.midi.NewMidiNote(id,0,62,400,620,80)),
            listOf(game.papiano.midieditor.midi.RecordedControl(id,0,240,64,110),game.papiano.midieditor.midi.RecordedControl(id,0,720,64,0))))
        seed.moveClip(take,seed.project.clipsForTrack(take).single().id,1920)
        val initial=seed.project;enter(initialFixture=initial)
        openTimelineClip(1000)
        desc("Sustain track.").assertDoesNotExist()
        desc("Sustain options").assertDoesNotExist()
        assertSame(initial,changed.get())
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        openInlineSustain()
        awaitDesc("Sustain Pedal CC64 automation.")
        val graph=desc("Sustain Pedal CC64 automation.")
        assertTrue(graph.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].any{it.contains("Playback view of channel pedal")})
        val graphView=visible(graph)
        graph.performTouchInput{click(Offset(graphView.gutter+((1200-graphView.offset-graphView.left)/graphView.span*(width-graphView.gutter)).toFloat(),height*.5f))}
        rule.waitForIdle()
        assertSame(initial,changed.get())
        assertEquals(initial.tracks.size,changed.get().tracks.size)
        assertArrayEquals(MidiCodec.write(initial),MidiCodec.write(changed.get()))
        val wire=MidiCodec.read(MidiCodec.write(changed.get()))
        assertEquals(0,wire.controlIndex.valueAt(0,64,480))
        assertEquals(110,wire.controlIndex.valueAt(0,64,2400))
    }

}

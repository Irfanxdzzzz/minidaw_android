package game.papiano.midieditor

import android.content.pm.ActivityInfo
import android.os.Build
import android.view.WindowManager
import game.papiano.midieditor.editor.EditorViewportKey
import game.papiano.midieditor.midi.MidiCodec
import org.junit.Assert.assertArrayEquals
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.ViewCompat
import androidx.lifecycle.ViewModelProvider
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Run on an Android 10+ phone in normal window mode; exercises real launcher
 * navigation, actual immersive system bars, and local project lifecycle. */
@RunWith(AndroidJUnit4::class)
class ProjectFlowTest {
    private fun pianoRowPoint(tick: Long): Offset {
        val surface = compose.onNodeWithContentDescription("MIDI arrangement.", substring = true).fetchSemanticsNode()
        val track = compose.onNodeWithContentDescription("Track 1: Piano").assertIsDisplayed().fetchSemanticsNode()
        val view = surface.config[EditorViewportKey]
        val y = track.boundsInRoot.center.y - surface.boundsInRoot.top
        val x = ((tick - view.left) / view.span * surface.boundsInRoot.width).toFloat()
        check(x >= 0 && x < surface.boundsInRoot.width && y >= 0 && y < surface.boundsInRoot.height) {
            "First track point at $tick not in viewport: $x, $y / ${surface.boundsInRoot}"
        }
        return Offset(x, y)
    }
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun awaitWorkspace() {
        compose.waitUntil(15_000) {
            compose.onAllNodesWithContentDescription("MIDI arrangement.", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                val activity = compose.activity
                val decor=activity.window.decorView
                val bars = ViewCompat.getRootWindowInsets(decor)
                activity.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE &&
                    decor.hasWindowFocus() && decor.width>decor.height && decor.height>0 &&
                    bars != null &&
                    !bars.isVisible(WindowInsetsCompat.Type.ime()) &&
                    !bars.isVisible(WindowInsetsCompat.Type.statusBars()) &&
                    !bars.isVisible(WindowInsetsCompat.Type.navigationBars())
            }
        }
        compose.runOnIdle {
            val expectedCutoutMode = if (Build.VERSION.SDK_INT >= 30)
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            assertEquals(expectedCutoutMode, compose.activity.window.attributes.layoutInDisplayCutoutMode)
        }
        compose.onNodeWithContentDescription("MIDI arrangement.", substring = true).assertExists()
        assertFirstFrame(true)
        compose.onNodeWithContentDescription("Project menu").assertExists()
        // Secondary actions are not permanent toolbar buttons.
        compose.onNodeWithText("Export MIDI").assertDoesNotExist()
    }

    private fun assertFirstFrame(editor:Boolean){
        val frame=compose.onNode(SemanticsMatcher.keyIsDefined(RouteFirstFrameKey),useUnmergedTree=true)
            .fetchSemanticsNode().config[RouteFirstFrameKey]
        android.util.Log.i("MiniDawFrame","First placed project route: editor="+frame.editor+" size="+frame.size+" configuration="+frame.orientation)
        assertEquals(editor,frame.editor)
        val expected=if(editor)android.content.res.Configuration.ORIENTATION_LANDSCAPE else android.content.res.Configuration.ORIENTATION_PORTRAIT
        assertEquals("Unexpected configuration on first placed route frame: $frame",expected,frame.orientation)
        assertTrue("First real route size was wrong: $frame",if(editor)frame.size.width>frame.size.height else frame.size.height>frame.size.width)
    }

    private fun awaitHome() {
        compose.waitUntil(15_000) {
            compose.onAllNodesWithContentDescription("New project").fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                val activity = compose.activity
                val bars = ViewCompat.getRootWindowInsets(activity.window.decorView)
                activity.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT &&
                    activity.window.decorView.height>activity.window.decorView.width && bars != null &&
                    bars.isVisible(WindowInsetsCompat.Type.statusBars()) &&
                    bars.isVisible(WindowInsetsCompat.Type.navigationBars())
            }
        }
        assertFirstFrame(false)
    }

    /** Semantics still existed when the foreground was black on black. Sample only
     * the actual Text node, not its clickable parent with a bright icon/date. */
    private fun assertReadableTitle(text:String){
        val pixels=compose.onNodeWithText(text,useUnmergedTree=true).assertIsDisplayed().captureToImage().toPixelMap()
        var bright=0
        for(y in 0 until pixels.height)for(x in 0 until pixels.width){
            val c=pixels[x,y]
            if(c.red>.68f&&c.green>.68f&&c.blue>.68f)bright++
        }
        assertTrue("No visible ink for '$text' ($bright pixels)",bright>=8)
    }

    @Test fun homeNewIsACompactDarkControlAndCancelDoesNotCreateProject() {
        awaitHome()
        val model=compose.runOnIdle{ViewModelProvider(compose.activity)[AppModel::class.java]}
        // Initialization loads the project list asynchronously independently of busy.
        // Wait for the disk inventory to be represented, rather than assuming empty.
        val directory=compose.runOnIdle{java.io.File(compose.activity.filesDir,"projects")}
        fun inventory()=if(directory.isDirectory)ProjectStore(directory).list().associateBy{it.id} else emptyMap()
        val diskBefore=inventory()
        compose.waitUntil(10_000){compose.runOnIdle{
            !model.busy && model.current==null && model.projects.associateBy{it.id}==diskBefore
        }}
        val original=compose.runOnIdle{model.projects.associateBy{it.id}}
        val new=compose.onNodeWithContentDescription("New project")
        val title=compose.onNodeWithText("Projects",useUnmergedTree=true)
        val importAction=compose.onNodeWithText("Import MIDI")
        compose.onAllNodesWithContentDescription("New project").assertCountEquals(1)
        new.assertIsDisplayed().assertHasClickAction().assertIsEnabled()
        title.assertIsDisplayed()
        compose.onNodeWithContentDescription("Project actions").assertDoesNotExist()
        compose.onNodeWithText("SoundFont",substring=true).assertDoesNotExist()
        importAction.assertIsDisplayed().assertHasClickAction()
        val hit=new.fetchSemanticsNode().boundsInRoot
        val px48=with(compose.density){48.dp.toPx()}
        assertTrue("New target must be at least 48dp: $hit",hit.width>=px48-1 && hit.height>=px48-1)
        assertTrue("New collides with title: $hit",
            title.fetchSemanticsNode().boundsInRoot.right<=hit.left+1)
        assertTrue("New must not obstruct the Import action",
            hit.bottom<=importAction.fetchSemanticsNode().boundsInRoot.top)
        val pm=new.captureToImage().toPixelMap()
        var dark=0;var bright=0
        for(y in 0 until pm.height)for(x in 0 until pm.width){
            val c=pm[x,y]
            if(c.red<.30f&&c.green<.30f&&c.blue<.30f) dark++
            if(c.red>.75f&&c.green>.75f&&c.blue>.75f) bright++
        }
        val area=pm.width*pm.height
        assertTrue("New must have dark chrome rather than a white pill: dark=$dark bright=$bright area=$area",
            dark>area*.55 && bright<area*.28)
        assertTrue("New must retain visible action ink",bright>=10)
        new.performTouchInput{click(center)}
        val dialogTitle=compose.onNodeWithText("New project")
        dialogTitle.assertIsDisplayed()
        val field=compose.onNode(hasSetTextAction())
        field.assertIsDisplayed()
        compose.onNodeWithText("Cancel").performTouchInput{click(center)}
        awaitHome()
        compose.onAllNodes(isDialog()).assertCountEquals(0)
        compose.runOnIdle{
            assertEquals(original,model.projects.associateBy{it.id})
            assertEquals(null,model.current)
        }
        assertEquals("Cancel must not write a project file",diskBefore,inventory())
        // No empty header overflow or unsupported custom bank action survives.
        compose.onNodeWithContentDescription("Project actions").assertDoesNotExist()
        compose.onNodeWithText("Use included SoundFont").assertDoesNotExist()
        importAction.assertIsDisplayed().assertHasClickAction()
        new.assertIsEnabled()
    }

    @Test fun createReopenRenameDeleteFromHome() {
        assertReadableTitle("Projects")
        val first = "Smoke ${System.currentTimeMillis()}"
        val renamed = "$first renamed"
        compose.onNodeWithContentDescription("New project").performClick()
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.onNode(hasSetTextAction()).performTextInput(first)
        compose.onNodeWithText("Create").performClick()
        awaitWorkspace()
        // Use the actual app theme and transport (not a mocked indication). A
        // held Stop must not paint the surrounding 48dp square, and cancelling
        // that pointer must restore the exact idle appearance without dispatching.
        val stop = compose.onNodeWithContentDescription("Stop and rewind")
        val before = stop.assertIsDisplayed().captureToImage().toPixelMap()
        stop.performTouchInput { down(center) }
        try {
            compose.mainClock.advanceTimeBy(300)
            val during = stop.captureToImage().toPixelMap()
            // The glyph is at most 20dp; probe well outside it but inside the touch target.
            for (fy in listOf(.25f, .5f, .75f)) for (fx in listOf(.12f, .88f)) {
                val x=(before.width*fx).toInt(); val y=(before.height*fy).toInt()
                assertEquals("Stop press painted outside its glyph: ($x,$y)",before[x,y],during[x,y])
            }
        } finally { stop.performTouchInput { cancel() } }
        compose.mainClock.advanceTimeBy(300)
        val after=stop.captureToImage().toPixelMap()
        for(y in 0 until before.height step 2) for(x in 0 until before.width step 2){
            assertEquals("Stuck press after CANCEL ($x,$y)",before[x,y],after[x,y])
        }
        val controls=listOf("Undo","Redo","Play project").map { label ->
            compose.onAllNodesWithContentDescription(label).assertCountEquals(1)
            compose.onNodeWithContentDescription(label).assertHasClickAction().assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        }
        assertTrue("Expected adjacent Undo, Redo, Play controls from left to right: $controls",
            controls.zipWithNext().all{(a,b)->kotlin.math.abs(a.right-b.left)<=2f && kotlin.math.abs(a.center.y-b.center.y)<=2f})
        compose.onNodeWithContentDescription("Back to projects").assertDoesNotExist()
        assertReadableTitle(first)
        compose.onNodeWithContentDescription("Project menu").performClick()
        for(label in listOf("Undo","Redo"))
            compose.onNode(hasText(label) and hasAnyAncestor(isDialog())).assertDoesNotExist()
        compose.onNodeWithText("SoundFont",substring=true).assertDoesNotExist()
        compose.onNodeWithText("Export MIDI").performScrollTo().assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithText("Export MP3").performScrollTo().assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithText("Export WAV").performScrollTo().assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithContentDescription("Close menu").performClick()
        awaitWorkspace()
        // The first project screen is arrangement, not the note editor.
        fun timeline() = compose.onNodeWithContentDescription("MIDI arrangement.", substring = true)
        pianoRowPoint(7710L).let { at -> timeline().performTouchInput { click(at) } }
        compose.waitUntil(10_000){compose.onAllNodesWithContentDescription("+ New clip").fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithContentDescription("+ New clip").performClick()
        val model=compose.runOnIdle { ViewModelProvider(compose.activity)[AppModel::class.java] }
        compose.waitUntil(10_000){compose.runOnIdle{model.editorSnapshot()?.let { it.clipsForTrack(it.tracks.first().id).size==1 }==true}}
        compose.onAllNodes(isDialog()).assertCountEquals(0)
        compose.onNodeWithContentDescription("Back to arrangement").assertDoesNotExist()
        timeline().assertIsDisplayed()
        compose.runOnIdle {
            val snapshot=checkNotNull(model.editorSnapshot())
            val clip=snapshot.clipsForTrack(snapshot.tracks.first().id).single()
            assertEquals(7680L,clip.startTick);assertEquals(9600L,clip.endTick)
            assertTrue("empty clip creation must not create a note",snapshot.notes().isEmpty())
        }
        awaitWorkspace()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        awaitHome()
        assertReadableTitle(first)
        compose.onNodeWithText(first).performClick()
        awaitWorkspace()
        // A genuinely empty clip must still exist after close/reopen. Select its body,
        // then inspect its actual range rather than trusting the visual placeholder.
        pianoRowPoint(8640L).let { at -> timeline().performTouchInput { click(at) } }
        compose.waitUntil(10_000){compose.onAllNodesWithContentDescription("Resize clip").fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithContentDescription("Resize clip").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("Start tick")).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText,AnnotatedString("7680")))
        compose.onNode(hasSetTextAction() and hasText("End tick")).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText,AnnotatedString("9600")))
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnIdle {
            val snapshot=checkNotNull(ViewModelProvider(compose.activity)[AppModel::class.java].editorSnapshot())
            assertTrue(snapshot.notes().isEmpty())
            assertEquals(7680L,snapshot.clipsForTrack(snapshot.tracks.first().id).single().startTick)
            assertEquals(9600L,snapshot.clipsForTrack(snapshot.tracks.first().id).single().endTick)
        }
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        awaitHome()

        // The library keeps project operations behind a per-row overflow menu.
        compose.onNodeWithText("Rename").assertDoesNotExist()
        compose.onNodeWithText("Delete").assertDoesNotExist()
        compose.onNodeWithContentDescription("Options for $first").performClick()
        compose.onNodeWithText("Rename").performClick()
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.onNode(hasSetTextAction()).performTextInput(renamed)
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText(renamed).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Options for $renamed").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete project?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText(renamed).assertExists()
        compose.onNodeWithContentDescription("Options for $renamed").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete project?").assertExists()
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText(renamed).fetchSemanticsNodes().isEmpty()
        }
        compose.runOnIdle {
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, compose.activity.requestedOrientation)
        }
    }

    @Test fun activityRecreationRetainsCommittedClipAndNote() {
        val name="Recreate-${System.nanoTime()}"
        compose.onNodeWithContentDescription("New project").performClick()
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.onNode(hasSetTextAction()).performTextInput(name)
        compose.onNodeWithText("Create").performClick()
        awaitWorkspace()
        compose.waitUntil(10_000){compose.onAllNodesWithContentDescription("Add clip to Piano").fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithContentDescription("Add clip to Piano").performClick()
        val modelBeforeClip=compose.runOnIdle{ViewModelProvider(compose.activity)[AppModel::class.java]}
        // The plus disappears when editing locks the screen, even before the
        // clip transaction commits. Wait for the real committed clip and
        // unlocked workspace, then use the same physical double tap.
        compose.waitUntil(10_000){
            val committed=compose.runOnIdle {
                modelBeforeClip.editorSnapshot()?.clipLayout?.any{!it.deleted}==true
            }
            committed && compose.onAllNodesWithContentDescription("Add clip to Piano").fetchSemanticsNodes().isEmpty() &&
                compose.onAllNodesWithText("Saving…").fetchSemanticsNodes().isEmpty()
        }
        compose.onAllNodes(isDialog()).assertCountEquals(0)
        compose.onNodeWithContentDescription("Piano roll.",substring=true).assertDoesNotExist()
        awaitWorkspace()
        pianoRowPoint(960L).let { at -> compose.onNodeWithContentDescription("MIDI arrangement.",substring=true).performTouchInput { doubleClick(at) } }
        try {
            compose.waitUntil(10_000){compose.onAllNodesWithContentDescription("Piano roll.",substring=true).fetchSemanticsNodes().isNotEmpty()}
        }catch(e:AssertionError){
            compose.onRoot().printToLog("MiniDawOpenFailure")
            throw e
        }
        val roll=compose.onNodeWithContentDescription("Piano roll.",substring=true)
        val before=compose.runOnIdle{ViewModelProvider(compose.activity)[AppModel::class.java]}
        val initial=compose.runOnIdle{checkNotNull(before.editorSnapshot())}
        val clip=initial.clipsForTrack(initial.tracks.first().id).single()
        assertTrue(initial.notes().isEmpty())
        val geometry=roll.fetchSemanticsNode().config[EditorViewportKey]
        val bounds=roll.fetchSemanticsNode().boundsInRoot
        fun xForProjectTick(tick:Long)=(geometry.gutter+
            ((tick-geometry.offset-geometry.left)/geometry.span)*(bounds.width-geometry.gutter)).toFloat()
        val y=geometry.ruler+(bounds.height-geometry.ruler)*.55f
        val visibleEnd=geometry.left+geometry.span+geometry.offset
        assertTrue("Expected an inherited viewport wider than the empty clip",visibleEnd>clip.endTick+initial.ppq)
        val outside=((clip.endTick+visibleEnd)/2).toLong()
        val middle=clip.startTick+(clip.endTick-clip.startTick)/2
        for(t in listOf(outside,middle))assertTrue("tick $t is not visible in $geometry",xForProjectTick(t)>geometry.gutter && xForProjectTick(t)<bounds.width)
        roll.performTouchInput{click(Offset(xForProjectTick(outside),y))}
        compose.waitForIdle()
        assertEquals(initial,compose.runOnIdle{before.editorSnapshot()})
        roll.performTouchInput{click(Offset(xForProjectTick(middle),y))}
        try{
            compose.waitUntil(10_000){compose.runOnIdle{before.editorSnapshot()?.notes()?.size==1}}
        }catch(t:Throwable){
            compose.onRoot().printToLog("MiniDawRecreateInsert")
            throw AssertionError("Expected one physical note at project tick $middle, viewport=$geometry, clip=$clip",t)
        }
        val expected=compose.runOnIdle{checkNotNull(before.editorSnapshot())}
        val newNote=expected.notes().single()
        assertEquals(clip.sourceAt(middle),newNote.startTick)
        assertEquals(initial.ppq/2L,newNote.endTick-newNote.startTick)
        assertEquals(clip.trackId,newNote.trackId)
        val expectedMidi=MidiCodec.write(expected)
        // Exercise flush/ON_STOP, Activity teardown and new Compose host. No claim
        // of crash-kill durability for an edit still queued in the old composition.
        compose.activityRule.scenario.recreate()
        awaitWorkspace()
        compose.runOnIdle{
            val actual=checkNotNull(ViewModelProvider(compose.activity)[AppModel::class.java].editorSnapshot())
            assertEquals(expected.notes(),actual.notes())
            assertEquals(expected.clipLayout,actual.clipLayout)
            assertArrayEquals(expectedMidi,MidiCodec.write(actual))
        }
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        awaitHome()
        compose.onNodeWithContentDescription("Options for $name").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil(10_000){compose.onAllNodesWithText(name).fetchSemanticsNodes().isEmpty()}
    }

}

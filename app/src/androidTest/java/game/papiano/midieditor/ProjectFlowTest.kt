package game.papiano.midieditor

import android.content.pm.ActivityInfo
import android.os.Build
import android.view.WindowManager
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
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun awaitWorkspace() {
        compose.waitUntil(15_000) {
            compose.onAllNodesWithContentDescription("Back to projects").fetchSemanticsNodes().isNotEmpty()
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
        compose.onNodeWithContentDescription("Project menu").assertExists()
        // Secondary actions are not permanent toolbar buttons.
        compose.onNodeWithText("Export MIDI").assertDoesNotExist()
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
                    bars != null &&
                    bars.isVisible(WindowInsetsCompat.Type.statusBars()) &&
                    bars.isVisible(WindowInsetsCompat.Type.navigationBars())
            }
        }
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

    @Test fun createReopenRenameDeleteFromHome() {
        assertReadableTitle("Projects")
        val first = "Smoke ${System.currentTimeMillis()}"
        val renamed = "$first renamed"
        compose.onNodeWithContentDescription("New project").performClick()
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.onNode(hasSetTextAction()).performTextInput(first)
        compose.onNodeWithText("Create").performClick()
        awaitWorkspace()
        // The first project screen is arrangement, not the note editor.
        fun timeline() = compose.onNodeWithContentDescription("MIDI arrangement.", substring = true)
        timeline().performTouchInput { click(Offset(width*.502f, with(compose.density){35.dp.toPx()})) }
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
        compose.onNodeWithContentDescription("Back to projects").performClick()
        awaitHome()
        assertReadableTitle(first)
        compose.onNodeWithText(first).performClick()
        awaitWorkspace()
        // A genuinely empty clip must still exist after close/reopen. Select its body,
        // then inspect its actual range rather than trusting the visual placeholder.
        timeline().performTouchInput { click(Offset(width*.5625f,with(compose.density){35.dp.toPx()})) }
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
        compose.onNodeWithContentDescription("Back to projects").performClick()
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
        compose.onNodeWithContentDescription("MIDI arrangement.",substring=true).performTouchInput{
            doubleClick(Offset(width/16f,with(compose.density){35.dp.toPx()}))
        }
        try {
            compose.waitUntil(10_000){compose.onAllNodesWithContentDescription("Piano roll.",substring=true).fetchSemanticsNodes().isNotEmpty()}
        }catch(e:AssertionError){
            compose.onRoot().printToLog("MiniDawOpenFailure")
            throw e
        }
        compose.onNodeWithContentDescription("Piano roll.",substring=true)
            .performTouchInput { click(Offset(width*.5f,height*.5f)) }
        val before=compose.runOnIdle{ViewModelProvider(compose.activity)[AppModel::class.java]}
        compose.waitUntil(10_000){compose.runOnIdle{before.editorSnapshot()?.notes()?.size==1}}
        val expected=compose.runOnIdle{checkNotNull(before.editorSnapshot())}
        // Exercise flush/ON_STOP, Activity teardown and new Compose host. No claim
        // of crash-kill durability for an edit still queued in the old composition.
        compose.activityRule.scenario.recreate()
        awaitWorkspace()
        compose.runOnIdle{
            val actual=checkNotNull(ViewModelProvider(compose.activity)[AppModel::class.java].editorSnapshot())
            assertEquals(expected.notes(),actual.notes())
            assertEquals(expected.clipLayout,actual.clipLayout)
        }
        compose.onNodeWithContentDescription("Back to projects").performClick()
        awaitHome()
        compose.onNodeWithContentDescription("Options for $name").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil(10_000){compose.onAllNodesWithText(name).fetchSemanticsNodes().isEmpty()}
    }

}

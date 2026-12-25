package game.papiano.midieditor

import android.content.pm.ActivityInfo
import android.os.Build
import android.view.WindowManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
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
                val bars = ViewCompat.getRootWindowInsets(activity.window.decorView)
                activity.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE &&
                    bars != null &&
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

    @Test fun createReopenRenameDeleteFromHome() {
        val first = "Smoke ${System.currentTimeMillis()}"
        val renamed = "$first renamed"
        compose.onNodeWithContentDescription("New project").performClick()
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.onNode(hasSetTextAction()).performTextInput(first)
        compose.onNodeWithText("Create").performClick()
        awaitWorkspace()
        // The first project screen is arrangement, not the note editor.
        compose.onNodeWithContentDescription("Track 1: Piano").performTouchInput { doubleClick() }
        compose.waitUntil(15_000) {
            compose.onAllNodesWithContentDescription("Back to arrangement").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Back to arrangement").performClick()
        awaitWorkspace()
        compose.onNodeWithContentDescription("Back to projects").performClick()
        awaitHome()
        compose.onNodeWithText(first).performClick()
        awaitWorkspace()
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
}

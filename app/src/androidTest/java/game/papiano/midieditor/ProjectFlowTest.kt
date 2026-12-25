package game.papiano.midieditor

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Run on an Android 10+ test device. The app's actual launcher activity is exercised. */
@RunWith(AndroidJUnit4::class)
class ProjectFlowTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun createReopenRenameDeleteFromHome() {
        val first = "Smoke ${System.currentTimeMillis()}"
        val renamed = "$first renamed"
        compose.onNodeWithText("+ New project").performClick()
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.onNode(hasSetTextAction()).performTextInput(first)
        compose.onNodeWithText("Create").performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText("MIDI  /  TYPE 1").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Export MIDI file").assertExists()
        compose.onNodeWithContentDescription("Back to projects").performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText("+ New project").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(first).performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText("MIDI  /  TYPE 1").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Back to projects").performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText("+ New project").fetchSemanticsNodes().isNotEmpty()
        }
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
    }
}

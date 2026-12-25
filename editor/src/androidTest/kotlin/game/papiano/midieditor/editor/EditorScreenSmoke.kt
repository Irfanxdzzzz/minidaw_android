package game.papiano.midieditor.editor

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import game.papiano.midieditor.audio.SoundFontEngine
import game.papiano.midieditor.midi.MidiProject
import game.papiano.midieditor.midi.MidiEditor
import game.papiano.midieditor.midi.MidiMessage
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.*

/** Real composable entry point; run on a phone/tablet/emulator in landscape. */
class EditorScreenSmoke {
    @get:Rule val rule=createComposeRule()

    @Test fun accessibleNoteInsertAndExport() {
        val engine=SoundFontEngine(InstrumentationRegistry.getInstrumentation().targetContext)
        var state=MidiProject.blank("UI smoke")
        var exported=false
        try {
            rule.setContent{
                MaterialTheme(colorScheme=darkColorScheme()){
                    EditorScreen(state,{state=it},{},{exported=true},engine,{})
                }
            }
            rule.onNodeWithContentDescription("Edit notes with exact values").performScrollTo().performClick()
            rule.onNodeWithText("Notes • exact values").assertExists()
            rule.onNodeWithText("Add note").performClick()
            rule.runOnIdle{
                val note=state.notes().single()
                assertEquals(60,note.key)
                assertEquals(100,note.velocity)
                assertEquals(0,note.channel)
            }
            rule.onNodeWithContentDescription("Export MIDI file").performClick()
            rule.runOnIdle{assertTrue(exported)}
        } finally { engine.close() }
    }

    @Test fun clipboardSurvivesDeleteAndLongHoldPaste() {
        val engine=SoundFontEngine(InstrumentationRegistry.getInstrumentation().targetContext)
        val seed=MidiEditor(MidiProject.blank("Clipboard"))
        seed.insertNote(seed.project.tracks.first().id,0,60,120,360,87)
        var state=seed.project
        try {
            rule.setContent {
                MaterialTheme(colorScheme=darkColorScheme()) {
                    EditorScreen(state,{state=it},{},{},engine,{})
                }
            }
            rule.onNodeWithContentDescription("Select multiple notes without gestures").performScrollTo().performClick()
            rule.onNodeWithContentDescription("Select all").performClick()
            rule.onNodeWithText("Select 1").performClick()
            rule.onNodeWithContentDescription("Copy").performScrollTo().performClick()
            rule.onNodeWithContentDescription("Delete selected notes").performScrollTo().performClick()
            rule.runOnIdle { assertTrue(state.notes().isEmpty()) }
            rule.onNodeWithContentDescription("Piano roll. Use Edit notes for non-gesture controls.")
                .performTouchInput { longClick(center) }
            rule.onNodeWithText("Paste at",substring=true).performClick()
            rule.runOnIdle {
                val note=state.notes().single()
                assertEquals(87,note.velocity)
                assertEquals(0,note.channel)
                assertEquals(240L,note.endTick-note.startTick)
            }
            rule.onNodeWithContentDescription("Undo").performScrollTo().performClick()
            rule.runOnIdle { assertTrue(state.notes().isEmpty()) }
            rule.onNodeWithContentDescription("Redo").performScrollTo().performClick()
            rule.runOnIdle { assertEquals(1,state.notes().size) }
        } finally {engine.close()}
    }

    @Test fun sharedChannelSustainActionsWriteRealCc64() {
        val engine=SoundFontEngine(InstrumentationRegistry.getInstrumentation().targetContext)
        val seed=MidiEditor(MidiProject.blank("CC64"))
        seed.addTrack("Left hand",0)
        var state=seed.project
        try {
            rule.setContent {
                MaterialTheme(colorScheme=darkColorScheme()) {
                    EditorScreen(state,{state=it},{},{},engine,{})
                }
            }
            rule.onNodeWithContentDescription("Sustain channel lane").performScrollTo().performClick()
            rule.onNodeWithContentDescription("Insert sustain on at playhead").performScrollTo().performClick()
            rule.runOnIdle {
                assertEquals(127,state.channelStateAt(0)[0].sustain)
                assertTrue(state.timeline().any {
                    val m=it.event.message as? MidiMessage.Channel
                    m?.channel==0 && m.command==0xb0 && m.data1==64 && m.data2==127
                })
            }
            rule.onNodeWithContentDescription("Insert sustain off at playhead").performScrollTo().performClick()
            rule.runOnIdle { assertEquals(0,state.channelStateAt(0)[0].sustain) }
        } finally {engine.close()}
    }
}

package game.papiano.midieditor.editor

import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.safeGestures
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import game.papiano.midieditor.audio.SoundFontEngine
import game.papiano.midieditor.midi.MidiProject
import game.papiano.midieditor.midi.MidiEditor
import game.papiano.midieditor.midi.MidiMessage
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.*

/** Real full-screen workspace entry. Run on a phone/tablet/emulator in landscape. */
class EditorScreenSmoke {
    @get:Rule val rule=createComposeRule()
    private val palette=darkColorScheme(primary=Color.White,background=Color.Black,surface=Color(0xFF101010))
    private val rollDescription="Piano roll. Hold and drag to select an area; Editing tools has accessible controls."
    private fun openRollFromContext(){
        rule.onNodeWithContentDescription("Track 1: Piano").performClick()
        rule.onNodeWithContentDescription("Edit").performClick()
        rule.onNodeWithContentDescription(rollDescription).assertExists()
        rule.onNodeWithContentDescription("Back to arrangement").assertExists()
    }
    private fun tools(item:String){
        rule.onNodeWithContentDescription("Editing tools").performClick()
        rule.onNodeWithText(item).performScrollTo().performClick()
    }
    private fun project(item:String){
        rule.onNodeWithContentDescription("Project menu").performClick()
        rule.onNodeWithText(item).performScrollTo().performClick()
    }

    @Test fun arrangementContextToDedicatedRollAndAccessibleNoteInsertExport() {
        val engine=SoundFontEngine(InstrumentationRegistry.getInstrumentation().targetContext)
        var state=MidiProject.blank("UI smoke")
        var exported=false
        try {
            rule.setContent{
                MaterialTheme(colorScheme=palette){
                    EditorScreen(state,{state=it},{},{exported=true},engine,{})
                }
            }
            rule.onNodeWithContentDescription("MIDI arrangement.",substring=true).assertExists()
            rule.onNodeWithContentDescription(rollDescription).assertDoesNotExist()
            rule.onNodeWithContentDescription("Back to projects").assertExists()
            openRollFromContext()
            // Channel configuration is not a persistent piano-roll panel.
            rule.onNodeWithText("MIDI channel").assertDoesNotExist()
            tools("Edit notes")
            rule.onNodeWithText("Notes • exact values").assertExists()
            rule.onNodeWithText("Add note").performClick()
            rule.waitUntil(10_000){state.notes().size==1}
            rule.runOnIdle{
                val note=state.notes().single()
                assertEquals(60,note.key)
                assertEquals(100,note.velocity)
                assertEquals(0,note.channel)
            }
            rule.onNodeWithContentDescription("Back to arrangement").performClick()
            rule.onNodeWithContentDescription("MIDI arrangement.",substring=true).assertExists()
            project("Export MIDI")
            rule.waitUntil(10_000){exported}
            rule.runOnIdle{assertTrue(exported)}
        } finally { engine.close() }
    }

    @Test fun markedFrameCopyDeleteLongHoldPasteUndoRedo() {
        val engine=SoundFontEngine(InstrumentationRegistry.getInstrumentation().targetContext)
        val seed=MidiEditor(MidiProject.blank("Clipboard"))
        seed.insertNote(seed.project.tracks.first().id,0,60,120,360,87)
        var state=seed.project
        var safeLeft=0f;var safeTop=0f
        try {
            rule.setContent {
                val den=LocalDensity.current
                val dir=LocalLayoutDirection.current
                val safe=WindowInsets.displayCutout.union(WindowInsets.safeGestures)
                SideEffect {safeLeft=safe.getLeft(den,dir).toFloat();safeTop=safe.getTop(den).toFloat()}
                MaterialTheme(colorScheme=palette) {
                    EditorScreen(state,{state=it},{},{},engine,{})
                }
            }
            // Double tap opens the dedicated editor without exposing track settings.
            rule.onNodeWithContentDescription("Track 1: Piano").performTouchInput{doubleClick(center)}
            val roll=rule.onNodeWithContentDescription(rollDescription)
            roll.assertExists()
            val x=with(rule.density){49.dp.toPx()}+safeLeft
            val y=with(rule.density){26.dp.toPx()}
            roll.performTouchInput {
                down(Offset(x,y))
                advanceEventTime(650)
                moveTo(Offset(width*.7f,height*.85f))
                up()
            }
            rule.onNodeWithContentDescription("Copy").performClick()
            rule.waitUntil(10_000){rule.onAllNodesWithText("notes copied",substring=true).fetchSemanticsNodes().isNotEmpty()}
            tools("Delete selection")
            rule.waitUntil(10_000){state.notes().isEmpty()}
            rule.runOnIdle { assertTrue(state.notes().isEmpty()) }
            roll.performTouchInput { longClick(center) }
            rule.onNodeWithContentDescription("Paste").performClick()
            rule.waitUntil(10_000){state.notes().size==1}
            rule.runOnIdle {
                val note=state.notes().single()
                assertEquals(87,note.velocity)
                assertEquals(0,note.channel)
                assertEquals(240L,note.endTick-note.startTick)
            }
            project("Undo")
            rule.waitUntil(10_000){state.notes().isEmpty()}
            project("Redo")
            rule.waitUntil(10_000){state.notes().size==1}
        } finally {engine.close()}
    }

    @Test fun trackSettingsContextAndSharedChannelSustainWritesRealCc64() {
        val engine=SoundFontEngine(InstrumentationRegistry.getInstrumentation().targetContext)
        val seed=MidiEditor(MidiProject.blank("CC64"))
        seed.addTrack("Left hand",0)
        var state=seed.project
        try {
            rule.setContent {
                MaterialTheme(colorScheme=palette) {
                    EditorScreen(state,{state=it},{},{},engine,{})
                }
            }
            rule.onNodeWithContentDescription("Track 1: Piano").performClick()
            rule.onNodeWithContentDescription("More").performClick()
            rule.onNodeWithText("MIDI channel").assertExists()
            rule.onNodeWithText("Instrument").assertExists()
            rule.onNodeWithContentDescription("Close menu").performClick()
            openRollFromContext()
            tools("Sustain")
            rule.onNodeWithContentDescription("Sustain options").performClick()
            rule.onNodeWithText("Pedal on at cursor").performClick()
            rule.waitUntil(10_000){state.channelStateAt(0)[0].sustain==127}
            rule.runOnIdle {
                assertEquals(127,state.channelStateAt(0)[0].sustain)
                assertTrue(state.timeline().any {
                    val m=it.event.message as? MidiMessage.Channel
                    m?.channel==0 && m.command==0xb0 && m.data1==64 && m.data2==127
                })
            }
            rule.onNodeWithContentDescription("Sustain options").performClick()
            rule.onNodeWithText("Pedal off at cursor").performClick()
            rule.waitUntil(10_000){state.channelStateAt(0)[0].sustain==0}
            rule.runOnIdle { assertEquals(0,state.channelStateAt(0)[0].sustain) }
        } finally {engine.close()}
    }

    @Test fun independentDrawerSwipesAndTopClose(){
        val engine=SoundFontEngine(InstrumentationRegistry.getInstrumentation().targetContext)
        try{
            rule.setContent{MaterialTheme(colorScheme=palette){EditorScreen(MidiProject.blank("Gestures"),{},{},{},engine,{})}}
            openRollFromContext()
            rule.onNodeWithContentDescription("Swipe up to show velocity lane").performTouchInput{
                down(center);moveTo(center+Offset(0f,-80f));up()
            }
            rule.onNodeWithContentDescription("Velocity lane.",substring=true).assertExists()
            rule.onNodeWithContentDescription("Swipe up to show piano keyboard").performTouchInput{
                down(center);moveTo(center+Offset(0f,-95f));up()
            }
            rule.onNodeWithContentDescription("Live piano keyboard.",substring=true).assertExists()
            rule.onNodeWithContentDescription("Velocity lane.",substring=true).assertExists()
            rule.onNodeWithContentDescription("Swipe down to close piano roll").performTouchInput{
                down(center);moveTo(center+Offset(0f,95f));up()
            }
            rule.onNodeWithContentDescription("MIDI arrangement.",substring=true).assertExists()
        }finally{engine.close()}
    }
}

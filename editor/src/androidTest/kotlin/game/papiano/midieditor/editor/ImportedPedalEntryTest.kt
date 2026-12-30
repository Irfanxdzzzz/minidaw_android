package game.papiano.midieditor.editor

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import game.papiano.midieditor.audio.SoundFontEngine
import game.papiano.midieditor.midi.*
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ImportedPedalEntryTest {
    @get:Rule val rule=createAndroidComposeRule<EditorTestActivity>()

    @Test fun dedicatedHeaderOwnsOptionsAndTimelineOpensCanonicalCc64WithoutCreatingAnything(){
        val editor=MidiEditor(MidiProject.blank("Pedal entry"))
        editor.insertNote(editor.project.tracks.first().id,0,64,960,1200,90)
        val on=MidiTrack(90,"Pedal source",listOf(MidiEvent(1440,900,MidiMessage.Channel(0xb0,64,104))))
        val off=MidiTrack(91,"Pedal alias",listOf(MidiEvent(1670,901,MidiMessage.Channel(0xb0,64,19))))
        val initial=editor.project.copy(tracks=editor.project.tracks+listOf(on,off))
        val original=MidiCodec.write(initial)
        val changed=AtomicReference(initial)
        val engine=SoundFontEngine(InstrumentationRegistry.getInstrumentation().targetContext)
        try{
            rule.setContent{EditorScreen(initial,changed::set,{},{},engine)}
            fun graph(){
                rule.waitUntil(10_000){rule.onAllNodesWithContentDescription("Sustain Pedal CC64 automation.",substring=true).fetchSemanticsNodes().isNotEmpty()}
                val node=rule.onNodeWithContentDescription("Sustain Pedal CC64 automation.",substring=true)
                node.assertIsDisplayed()
                node.assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription,
                    "Project ticks 1440 to 1671, end exclusive"))
            }
            val row=rule.onNodeWithContentDescription("Track 2: Pedal source")
            val surface=rule.onNodeWithContentDescription("MIDI arrangement.",substring=true)
            row.performClick()
            rule.onNode(hasText("Auto Sustain") and hasAnyAncestor(isDialog())).assertExists()
            rule.onNode(hasText("Delete") and hasAnyAncestor(isDialog())).assertExists()
            rule.onNodeWithContentDescription("Sustain Pedal CC64 automation.",substring=true).assertDoesNotExist()
            rule.onNodeWithContentDescription("Close menu").performClick()
            fun openClip(){
                val vis=surface.fetchSemanticsNode().config[EditorViewportKey]
                val y=row.fetchSemanticsNode().boundsInRoot.center.y-surface.fetchSemanticsNode().boundsInRoot.top
                surface.performTouchInput{doubleClick(androidx.compose.ui.geometry.Offset(((1550-vis.left)/vis.span*width).toFloat(),y))}
                graph()
            }
            openClip()
            rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
            rule.onNodeWithContentDescription("Editing tools").performClick()
            rule.onNode(hasText("Tracks") and hasAnyAncestor(isDialog())).assertDoesNotExist()
            rule.onNodeWithContentDescription("Close menu").performClick()
            rule.onNodeWithContentDescription("Track 3: Pedal alias").assertDoesNotExist()
            openClip()
            assertSame(initial,changed.get())
            assertArrayEquals(original,MidiCodec.write(changed.get()))
        }finally{engine.close()}
    }
}

package game.papiano.midieditor.editor

import game.papiano.midieditor.midi.MidiEditor
import game.papiano.midieditor.midi.MidiProject
import org.junit.Assert.*
import org.junit.Test

/** Regression for the half-open UI/MIDI contract at a shared clip boundary. */
class ArrangementHitOwnershipTest {
    @Test fun exactStartTargetsRightClipRatherThanPreviousExclusiveEnd() {
        val e=MidiEditor(MidiProject.blank("No notes needed"))
        val track=e.project.tracks.single().id
        val left=e.createClip(track,120,480)
        val right=e.createClip(track,480,920)
        val displayed=TrackProjection(e.project,track)
        assertEquals(left,displayed.blockAt(479)?.clip?.id)
        assertEquals(right,displayed.blockAt(480)?.clip?.id)
        assertEquals(right,displayed.blockAt(481)?.clip?.id)
        // Generous touch tolerance must not steal a hit that belongs to a real clip.
        assertEquals(right,displayed.blockAt(480,40)?.clip?.id)
    }
}

package game.papiano.midieditor.editor

import game.papiano.midieditor.midi.MidiClip
import org.junit.Assert.*
import org.junit.Test

class InheritedViewportTest {
    @Test fun movedShortClipPreservesScaleAndProjectAnchor(){
        val clip=MidiClip(1L,1L,0L,1920L,3840L,5760L,3840L)
        val v=inheritClipViewport(clip,0,15360,510f,592f,4500,RollViewport(0.0,1.0,74.0,24.0),480,7680)
        assertEquals(15360.0/510.0,v.span/592.0,0.0001)
        assertTrue(v.left<0.0)
        // The wider roll would require a negative project start to keep the exact
        // focus fraction at song start. Clamp only to project tick zero.
        assertEquals(-3840.0,v.left,0.0)
        assertEquals(4500.0/v.span,(clip.sourceAt(4500)-v.left)/v.span,0.0)
        val panned=inheritClipViewport(clip,3000,7680,510f,592f,4500,RollViewport(0.0,1.0,74.0,24.0),480,7680)
        assertEquals(1500.0/7680.0,(clip.sourceAt(4500)-panned.left)/panned.span,0.000001)
        assertTrue(v.span>clip.endTick-clip.startTick)
        assertEquals(v,boundClipViewport(v,0L..1920L,3840L,480,7680L))
    }
    @Test fun clipMovedEarlierMapsSourceAndRemainsEditable(){
        val clip=MidiClip(1L,1L,5760L,7680L,960L,2880L,-4800L)
        val v=inheritClipViewport(clip,0,3840,500f,500f,1920,RollViewport(0.0,1.0,74.0,24.0),480,7680)
        assertEquals(3840.0,v.span,0.0)
        assertEquals(4800.0,v.left,0.0)
        assertEquals(0L,v.projectStart(clip.offset))
        assertEquals(3840L,v.projectEnd(clip.offset))
        assertEquals(.5,(clip.sourceAt(1920)-v.left)/v.span,0.0)
    }
}

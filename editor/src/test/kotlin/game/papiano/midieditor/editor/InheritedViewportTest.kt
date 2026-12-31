package game.papiano.midieditor.editor

import game.papiano.midieditor.midi.MidiClip
import game.papiano.midieditor.midi.MidiEditor
import game.papiano.midieditor.midi.MidiProject
import org.junit.Assert.*
import org.junit.Test

class InheritedViewportTest {
    @Test fun referenceFramesCannotLeakAcrossEditsTrackSwitchOrChangedClip(){
        val e=MidiEditor(MidiProject.blank("Guide gate"))
        val a=e.project.tracks.first().id
        val clipA=e.createClip(a,0,1920)
        e.insertNote(a,0,60,100,200,90)
        val b=e.addTrack("Sibling",0)
        val clipB=e.createClip(b,0,1920)
        e.insertNote(b,0,63,240,480,70)
        val first=e.project
        val v=RollViewport(0.0,1920.0,72.0,24.0)
        val request=ReferenceRequest(a,clipA,v,32)
        val old=checkNotNull(request.prepare(first))
        val peer=checkNotNull(ReferenceRequest(b,clipB,v,32).prepare(first))
        assertEquals(listOf(63),old.notes.map{it.key});assertEquals(listOf(60),peer.notes.map{it.key})
        assertTrue(old.matches(first,a,clipA))
        assertFalse(old.matches(first,b,clipB));assertFalse(peer.matches(first,a,clipA))
        assertFalse(old.matches(first,a,null))
        e.moveClip(b,clipB,600)
        val changed=e.project
        assertFalse(old.matches(changed,a,clipA))
        val next=checkNotNull(request.prepare(changed))
        assertEquals(840L,next.notes.single().startTick);assertEquals(240L,old.notes.single().startTick)
        e.undo()
        val restored=checkNotNull(request.prepare(e.project))
        assertFalse(next.matches(e.project,a,clipA))
        assertEquals(240L,restored.notes.single().startTick)
    }
    @Test fun referenceWindowUsesVisibleProjectBeatsAfterPanZoomAndLayoutChanges(){
        val clip=MidiClip(1,1,0,1920,3840,5760,3840)
        for((w,h) in listOf(360f to 640f,816f to 304f)){
            val initial=RollViewport(-3600.25,2000.0,68.0,16.0).withWindow(ZoomWindow(w,h))
            for(v in listOf(initial,initial.copy(left=-3000.25,span=800.5,top=63.5))){
                val r=referenceWindow(v,clip.offset)
                assertEquals(kotlin.math.floor(v.left+3840.0).toLong(),r.ticks.first)
                assertEquals(kotlin.math.ceil(v.left+v.span+3840.0).toLong(),r.ticks.last)
                assertEquals(v.lowKey,r.lowKey);assertEquals(v.highKey,r.highKey)
                val projectBeat=1250L
                val ghostX=(projectBeat-clip.offset-v.left)*w/v.span
                val arrangeX=(projectBeat-(v.left+clip.offset))*w/v.span
                assertEquals(arrangeX,ghostX,1e-9)
            }
        }
    }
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

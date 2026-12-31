package game.papiano.midieditor.editor

import game.papiano.midieditor.midi.MidiClip
import org.junit.Assert.*
import org.junit.Test

class AdaptiveZoomWindowTest {
    @Test fun minimumCellSizeAndMaximumMagnificationAcrossPhoneTabletTV(){
        val ppq=480
        for(width in listOf(200f,360f,640f,1024f,1920f,3840f))for(height in listOf(15f,44f,130f,360f,720f,1080f)){
            val region=ZoomWindow(width,height)
            val base=RollViewport(60000.0,7680.0,75.0,20.0,region)
            val out=base.copy(span=1e9,pitches=500.0).clamped(ppq,4000000)
            assertTrue("beat too narrow: ${width*ppq/out.span}",width*ppq/out.span>=11.999)
            assertEquals("Full keyboard overview must be reachable even on a phone",64.0,out.pitches,0.0)
            assertEquals("No cropped 65th key",64,out.highKey-out.lowKey+1)
            assertTrue("long MIDI remains reachable",out.copy(left=1200000.0).clamped(ppq,4000000).left==1200000.0)
            val close=base.copy(span=.001,pitches=.1).clamped(ppq,4000000)
            assertTrue(close.span>=ppq*.5 && close.pitches>=1.0)
            assertTrue(close.span<=out.span && close.pitches<=out.pitches)
        }
    }

    @Test fun repeatedPinchAtEitherLimitNeverMovesAnchor(){
        val window=ZoomWindow(600f,264f)
        for(factor in listOf(.25,4.0)){
            var v=RollViewport(100000.0,9600.0,80.0,20.0,window)
            val tick=v.left+.30*v.span;val pitch=v.top-.60*v.pitches
            repeat(16){
                v=v.transform(.30,.60,.30,.60,factor,factor,480,2000000)
                assertEquals(tick,v.left+.30*v.span,1e-8)
                assertEquals(pitch,v.top-.60*v.pitches,1e-8)
            }
        }
    }
    @Test fun openingAndClosingVelocityPreservesCenterPitchAndRowScale(){
        val before=RollViewport(5000.0,4000.0,76.0,24.0,ZoomWindow(700f,288f))
        val reduced=before.withWindow(ZoomWindow(700f,36f)).clamped(480,100000)
        assertEquals(3.0,reduced.pitches,1e-9)
        assertEquals(before.top-before.pitches/2,reduced.top-reduced.pitches/2,1e-9)
        assertEquals(before,reduced.withWindow(before.window!!).clamped(480,100000))
    }

    @Test fun clipOverviewUsesPlacedLengthEvenWhenPlaybackAndSourceAreShort(){
        val v=RollViewport(17.0,8000.0,83.25,20.0,ZoomWindow(280f,160f))
        val clip=MidiClip(7L,1L,0L,960L,6_000_000L,12_000_000L,5_999_760L)
        val fit=v.fitSourceClip(clip,480)
        assertEquals(6_000_000.0,fit.span,0.0)
        assertEquals(clip.startTick,fit.projectStart(clip.offset))
        assertEquals(clip.endTick,fit.projectEnd(clip.offset))
        assertEquals(v.top,fit.top,0.0);assertEquals(v.pitches,fit.pitches,0.0)
        assertEquals(64.0,fit.copy(pitches=1000.0).clamped(480,0).pitches,0.0)
    }
    @Test fun movedClipCameraNeverJumpsBackToLastMidiEvent(){
        val v=RollViewport(9_700_000.0,9600.0,80.0,20.0,ZoomWindow(640f,240f,clipLength=1_000_000))
        val next=v.sourceTransform(.60,.25,.43,.50,1.3,1.1,480,1_000_000)
        assertEquals(v.left+.60*v.span,next.left+.43*next.span,1e-8)
        assertEquals(v.top-.25*v.pitches,next.top-.50*next.pitches,1e-8)
    }
    @Test fun fitNegativeSourceMarginAndTinyClipKeepTheDataAndPitchRange(){
        val v=RollViewport(1.0,1234.0,77.0,26.0,ZoomWindow(640f,220f))
        val clip=MidiClip(8,1,0,300,480,960,720)
        val tiny=v.fitSourceClip(clip,480)
        assertEquals(-240.0,tiny.left,0.0)
        assertTrue(tiny.span>=480);assertEquals(clip.startTick,tiny.projectStart(clip.offset))
        assertTrue(tiny.projectEnd(clip.offset)>=clip.endTick)
        assertEquals(v.top,tiny.top,0.0)
    }
    @Test fun gridPaintVisitsOnlyVisibleTicksEvenAtNegativeSourceTime(){
        for(offset in listOf(0L,6_000_000L,250_000_000L)){
            val camera=RollViewport(17.0-offset,480.0,80.0,32.0)
            val actual=camera.sourceGridLines(offset,120)
            assertEquals(listOf(0L,120L,240L,360L,480L),actual.map{it+offset})
        }
    }
}

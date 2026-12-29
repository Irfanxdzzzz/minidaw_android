package game.papiano.midieditor.editor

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
}

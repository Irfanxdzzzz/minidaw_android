package game.papiano.midieditor.editor

import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

/** Uses production viewport math directly. No emulator performance or touch timing claim. */
class IndependentReadableZoomTest {
    @Test fun zoomLimitsAndAnchorStayStableAcrossMeasuredPanels() {
        for(width in listOf(126f,260f,472f,600f,1024f,1920f))
        for(height in listOf(18f,42f,120f,255f,512f,1000f))
        for(ppq in listOf(96,480,960)) {
            val window=ZoomWindow(width,height)
            val span=(window.maxSpan(ppq)+window.minSpan(ppq))*.5
            val pitches=(window.maxPitches+window.minPitches)*.5
            val start=RollViewport(800000.0,span,80.0,pitches,window)
            // Keep both foci well inside the MIDI range while reaching either zoom stop.
            for(factor in listOf(.25, .6, 1.0, 1.5, 4.0)) {
                var v=start
                repeat(12) {
                    val target=v.transform(.33,.42,.33,.42,factor,factor,ppq,9000000)
                    assertEquals(v.left+v.span*.33,target.left+target.span*.33,.0000001)
                    assertEquals(v.top-v.pitches*.42,target.top-target.pitches*.42,.0000001)
                    assertTrue("Zoom beyond the overview",target.pitches in window.minPitches..64.0)
                    assertTrue("Sub-beat unreadable at ${width}dp: ${target.span}",width/(target.span/ppq)>=12.0-.00001)
                    assertTrue("More than 64 active keys",target.highKey-target.lowKey+1<=64)
                    v=target
                }
                if(factor<1.0) {
                    assertEquals("64 pitches must fit any panel height",64.0,v.pitches,0.0)
                    assertEquals(64,v.highKey-v.lowKey+1)
                    assertEquals("Pan to lowest MIDI key",0,v.copy(top=-300.0).clamped(ppq,9000000).lowKey)
                    assertEquals("Pan to highest MIDI key",127,v.copy(top=300.0).clamped(ppq,9000000).highKey)
                }
            }
            val onlyTime=start.transform(.5,.5,.5,.5,1.7,1.0,ppq,9000000)
            val onlyPitch=start.transform(.5,.5,.5,.5,1.0,1.7,ppq,9000000)
            assertEquals(start.pitches,onlyTime.pitches,0.0)
            assertEquals(start.span,onlyPitch.span,0.0)
            val moved=desktopRollViewport(start,DesktopMotion(timePan=.0015),.5,.5,ppq,9000000,0.0)
            assertTrue("Small wheel movements should not snap to the next whole beat",abs(moved.left-start.left)<ppq)
        }
    }

    @Test fun panelResizePreservesMusicalFocusAndPixelsPerRowWherePossible() {
        val wide=ZoomWindow(510f,300f)
        val original=RollViewport(2500.0,9600.0,71.0,16.0,wide)
        for(h in listOf(26f,45f,115f,240f,300f)) {
            val next=original.withWindow(ZoomWindow(510f,h)).clamped(480,70000)
            assertEquals("Opening Velocity moved to another octave",original.top-original.pitches*.5,next.top-next.pitches*.5,.00001)
            assertEquals("Panel resize must not change time scale",original.span,next.span,.0001)
            assertEquals("Panel resize squashed keyboard",wide.heightDp/original.pitches,h/next.pitches,.0001)
            val back=next.withWindow(wide).clamped(480,70000)
            assertEquals(original.top,back.top,.0001)
            assertEquals(original.pitches,back.pitches,.0001)
        }
    }
}

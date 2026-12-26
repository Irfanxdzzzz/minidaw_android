package game.papiano.midieditor.editor

import org.junit.Assert.*
import org.junit.Test

class DesktopNavigationTest {
    @Test fun wheelModesRemainDistinctAndRejectNonfiniteDeltas(){
        assertEquals(DesktopMotion(timePan=.15,rowPan=.24),desktopWheel(1.0,2.0,false,false,true))
        assertEquals(DesktopMotion(timePan=.30),desktopWheel(1.0,2.0,false,true,true))
        assertTrue(desktopWheel(0.0,-1.0,true,false,true).timeZoom>1.0)
        assertEquals(1.0,desktopWheel(0.0,-1.0,true,false,true).rowZoom,0.0)
        assertTrue(desktopWheel(0.0,-1.0,true,true,true).rowZoom>1.0)
        assertEquals(1.0,desktopWheel(0.0,-1.0,true,true,false).rowZoom,0.0)
        assertTrue(desktopWheel(Double.NaN,1.0,false,false,true).isEmpty)
        assertEquals(desktopWheel(0.0,4.0,false,false,true),desktopWheel(0.0,1000.0,false,false,true))
    }
    @Test fun pointerAnchoredWheelZoomPreservesTimePitchIncludingSignedSource(){
        val v=RollViewport(-120.0,960.0,72.0,32.0)
        val a=.25;val b=.7;val t=v.left+v.span*a;val p=v.top-v.pitches*b
        val out=desktopRollViewport(v,DesktopMotion(timeZoom=1.2,rowZoom=1.2),a,b,480,1200,-480.0)
        assertEquals(t,out.left+out.span*a,1e-9);assertEquals(p,out.top-out.pitches*b,1e-9)
        val left=desktopRollViewport(v,DesktopMotion(timePan=-10.0),a,b,480,1200,-480.0)
        assertEquals(-480.0,left.left,0.0)
    }
    @Test fun farParkedSourceAndFractionalTrackpadPanDoNotJumpBackToAudibleClip(){
        val v=RollViewport(15_000_000.0,960.0,72.0,32.0)
        val first=desktopRollViewport(v,desktopWheel(.08,.04,false,false,true),.5,.5,480,1920,0.0)
        assertEquals(15_000_011.52,first.left,1e-7)
        assertEquals(71.8464,first.top,1e-7)
        val second=desktopRollViewport(first,desktopWheel(.08,.04,false,false,true),.5,.5,480,1920,0.0)
        assertEquals(15_000_023.04,second.left,1e-7)
    }
}

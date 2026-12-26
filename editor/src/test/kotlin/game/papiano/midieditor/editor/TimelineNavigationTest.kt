package game.papiano.midieditor.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineNavigationTest {
    @Test fun windowTapDistanceIsIndependentOfMovingCanvasInsets(){
        // Actual #42 local positions differed when the canvas shifted +78,+63;
        // window position is unchanged. Local-only distance exceeds the 36dp radius.
        val x1=111.23047f;val y1=91.875f
        val x2=33.23047f;val y2=28.875f
        val radius=94.5f
        assertFalse(isWindowDoubleTap(x1,y1,x2,y2,139L,300L,radius))
        assertTrue(isWindowDoubleTap(x1,y1,x2+78f,y2+63f,139L,300L,radius))
        assertFalse(isWindowDoubleTap(x1,y1,x1,y1,301L,300L,radius))
        assertFalse(isWindowDoubleTap(x1,y1,x1,y1,-1L,300L,radius))
        assertFalse(isWindowDoubleTap(x1,y1,x1+100f,y1,139L,300L,radius))
        assertFalse(isWindowDoubleTap(Float.NaN,y1,x1,y1,139L,300L,radius))
    }

    @Test fun panRetainsGrabOnReversalAcrossSourceAndProjectTime() {
        val width = 600f
        val ticks = 3840.0
        val origin = 350f
        // Shifted clips can have negative visible SOURCE ticks while project time is positive.
        for (left in listOf(-960.0, 2310.0)) {
            assertEquals(left - 960, rulerPanLeft(left, ticks, width, origin, 500f), .000001)
            assertEquals(left + 960, rulerPanLeft(left, ticks, width, origin, 200f), .000001)
            assertEquals(left, rulerPanLeft(left, ticks, width, origin, origin), .000001)
        }
    }

    @Test fun onlyVisibleHandleOwnsScrubIncludingAtBothViewportEdges() {
        val left = 100f
        val right = 980f
        assertTrue(touchesRulerPlayhead(110f, left, left, right, 18f))
        assertTrue(touchesRulerPlayhead(966f, right, left, right, 18f))
        assertFalse(touchesRulerPlayhead(300f, 350f, left, right, 18f))
        assertFalse(touchesRulerPlayhead(101f, 99f, left, right, 18f))
        assertFalse(touchesRulerPlayhead(979f, 981f, left, right, 18f))
    }
}

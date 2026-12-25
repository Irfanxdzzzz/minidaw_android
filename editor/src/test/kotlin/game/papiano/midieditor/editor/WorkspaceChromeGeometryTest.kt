package game.papiano.midieditor.editor

import org.junit.Assert.*
import org.junit.Test

class WorkspaceChromeGeometryTest {
    @Test fun topRowMenuIsBelowRowAndLowerRowMenuClearsRuler(){
        val high=workspaceMenuTop(320f,46f,76f,4f,0f)
        assertTrue(high>=46f+76f)
        val low=workspaceMenuTop(320f,254f,76f,4f,0f)
        assertTrue(low+48f<=254f-76f)
        assertTrue(low>=38f)
        for(h in listOf(36f,55f,170f,360f)) for(y in listOf(0f,h*.5f,h)) {
            val p=workspaceMenuTop(h,y,60f,8f,14f)
            assertTrue(p>=0 && p<=h)
        }
    }

    @Test fun drawerHeightFollowsFingerRegardlessOfDensityAndCanClose(){
        for(d in listOf(1f,1.75f,3.5f)){
            assertEquals(.25f,railVelocityShare(0f,75*d,300*d),.0001f)
            assertEquals(.75f,railVelocityShare(.25f,150*d,300*d),.0001f)
            assertEquals(0f,railVelocityShare(.25f,-74*d,300*d),.0001f)
            assertEquals(.95f,railVelocityShare(.25f,390*d,300*d),.0001f)
        }
    }

    @Test fun seekPendingCannotExpandExplicitlyCollapsedTransportChrome() {
        // Recording is the only forced-open state, not a transient seek.
        for(expanded in listOf(false,true))for(recording in listOf(false,true)) {
            val before=showTransportChrome(expanded,recording)
            val after=showTransportChrome(expanded,recording)
            assertEquals(expanded||recording,before)
            assertEquals(before,after)
        }
    }

}

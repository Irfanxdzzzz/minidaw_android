package game.papiano.midieditor.editor

import org.junit.Assert.*
import org.junit.Test

class ViewportResizeIntentTest {
    private val baseWindow=ZoomWindow(590f,246f)
    private val base=RollViewport(2180.75,10954.838709677419,76.5,20.0,baseWindow)
    private val narrow=ZoomWindow(109.588886261f,14f)
    private val restoredDrawer=ZoomWindow(388f,170f)

    private fun ViewportResizeIntent.fit(v:RollViewport,w:ZoomWindow):RollViewport =
        fit(v,w){sourceWorkspaceViewport(it,0L,480,800000)}

    @Test fun ciWindowMatrixReturnsExplicitZoomAndLocation(){
        val keep=ViewportResizeIntent()
        var v=base
        for(w in listOf(restoredDrawer,narrow,ZoomWindow(750f,560f),ZoomWindow(1150f,715f),ZoomWindow(1700f,970f),restoredDrawer)){
            v=keep.fit(v,w)
            assertTrue(v.span<=w.maxSpan(480))
            assertTrue(v.pitches<=w.maxPitches)
        }
        assertEquals(base.span,v.span,1e-8)
        assertEquals(base.left,v.left,1e-8)
        assertEquals(base.top-base.pitches*.5,v.top-v.pitches*.5,1e-8)
        v=keep.fit(v,baseWindow)
        assertEquals(base,v)
    }

    @Test fun panInNarrowPaneDoesNotDiscardPreferredZoom(){
        val keep=ViewportResizeIntent()
        val reduced=keep.fit(base,narrow)
        val moved=reduced.copy(left=reduced.left+600.0)
        val restored=keep.fit(moved,baseWindow)
        assertEquals(base.span,restored.span,1e-8)
        assertEquals(base.left+600.0,restored.left,1e-8)
    }

    @Test fun actualZoomInNarrowPaneReplacesTimeIntentWithoutChangingPitch(){
        val keep=ViewportResizeIntent()
        val reduced=keep.fit(base,narrow)
        val chosen=reduced.transform(.3,.5,.3,.5,2.0,1.0,480,800000)
        val restored=keep.fit(chosen,baseWindow)
        assertEquals(chosen.span,restored.span,1e-8)
        assertEquals(chosen.left,restored.left,1e-8)
        assertEquals(base.pitches,restored.pitches,1e-8)
        assertEquals(base.top,restored.top,1e-8)
    }

    @Test fun velocityAtExtremeHeightDoesNotPermanentlyInflatePitch(){
        val keep=ViewportResizeIntent()
        val small=keep.fit(base,ZoomWindow(baseWindow.widthDp,5f))
        assertEquals(1.0,small.pitches,0.0)
        val restored=keep.fit(small,baseWindow)
        assertEquals(base,restored)
    }

    @Test fun sourceSwitchDiscardsOldPreferredViewport(){
        val keep=ViewportResizeIntent()
        keep.fit(base,narrow)
        keep.reset()
        val other=RollViewport(22000.0,2000.0,65.0,10.0,baseWindow)
        assertEquals(other,keep.fit(other,baseWindow))
    }
}

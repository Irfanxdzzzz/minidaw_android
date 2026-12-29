package game.papiano.midieditor.editor
import org.junit.Assert.*
import org.junit.Test

class MiniDawResizeAdversarialTest {
    private val desktop=ZoomWindow(800f,360f)
    private val velocity=ZoomWindow(260f,15f)
    private val tablet=ZoomWindow(1200f,650f)
    private val duration=9_000_000L
    private fun ViewportResizeIntent.fitSource(v:RollViewport,w:ZoomWindow,off:Long)=fit(v,w){sourceWorkspaceViewport(it,off,480,duration)}
    @Test fun clippedDomainRestoresOriginalUserTimeAndPitch() {
        // Source time can be negative because the owner clip was moved later.
        val shifted=1920L
        val original=RollViewport(-1600.0,16000.0,71.25,30.5,desktop)
        val memory=ViewportResizeIntent()
        var visible=original
        repeat(10) {
            for(w in listOf(velocity,tablet,desktop)) {
                visible=memory.fitSource(visible,w,shifted)
                assertTrue(visible.left>=-shifted)
                assertTrue(visible.span<=w.maxSpan(480))
                assertTrue(visible.pitches<=w.maxPitches)
            }
            assertEquals(original.left,visible.left,1e-7)
            assertEquals(original.span,visible.span,1e-7)
            assertEquals(original.top,visible.top,1e-7)
            assertEquals(original.pitches,visible.pitches,1e-7)
        }
    }
    @Test fun scopeMemoryAndResetDoNotStealAnotherClipIntent() {
        val arrangement=ViewportResizeIntent()
        val note=ViewportResizeIntent()
        val automation=ViewportResizeIntent()
        val originalA=RollViewport(0.0,18000.0,74.0,24.0,desktop)
        val originalN=RollViewport(1100.0,13500.0,55.0,22.0,desktop)
        val originalP=RollViewport(-1920.0,10000.0,74.0,24.0,desktop)
        val na=arrangement.fitSource(originalA,velocity,0)
        val nn=note.fitSource(originalN,velocity,0)
        val np=automation.fitSource(originalP,velocity,1920)
        val newNote=nn.transform(.25,.5,.25,.5,2.0,1.0,480,duration)
        val restoredNote=note.fitSource(newNote,desktop,0)
        assertEquals(newNote.span,restoredNote.span,1e-8)
        assertEquals(originalN.pitches,restoredNote.pitches,1e-8)
        assertEquals(originalA,arrangement.fitSource(na,desktop,0))
        assertEquals(originalP,automation.fitSource(np,desktop,1920))
        note.reset()
        val newerClip=RollViewport(960.0,1800.0,87.0,12.0,desktop)
        assertEquals(newerClip,note.fitSource(newerClip,desktop,0))
    }
    @Test fun zoomAndPanInNarrowWindowMatchCurrentUserCommands() {
        val memory=ViewportResizeIntent()
        val base=RollViewport(40000.0,15000.0,84.5,28.0,desktop)
        val reduced=memory.fitSource(base,velocity,0)
        // At the vertical minimum there is no effective zoom; horizontal zoom
        // may still change timing. Only preserve axes that were not modified.
        val zoomed=reduced.transform(.5,.5,.5,.5,2.0,1.0,480,duration)
        val panned=zoomed.copy(left=zoomed.left+320.0,top=zoomed.top-7.0)
        val restored=memory.fitSource(panned,desktop,0)
        assertEquals(zoomed.span,restored.span,1e-7)
        assertEquals(panned.left,restored.left,1e-7)
        assertEquals(base.pitches,restored.pitches,1e-7)
        assertEquals(base.top-7.0,restored.top,1e-7)
    }
}

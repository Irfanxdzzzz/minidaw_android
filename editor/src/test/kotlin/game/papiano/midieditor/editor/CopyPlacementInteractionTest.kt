package game.papiano.midieditor.editor
import org.junit.Assert.*
import org.junit.Test
class CopyPlacementInteractionTest {
    @Test fun proposalUsesActualSnappedTargetAndAvoidsTheOriginal(){
        assertEquals(CopyTarget(1320,60),offsetCopyTarget(1000,60,240,0,120,0,0.0,3000.0,48,72,true))
        assertEquals(CopyTarget(1000,65),offsetCopyTarget(1000,60,240,4,120,0,0.0,1250.0,48,72,true))
        assertEquals(CopyTarget(-120,60),offsetCopyTarget(-480,60,240,0,120,480,-480.0,3000.0,48,72,true))
    }
    @Test fun revealOnlyWhenTheProposedCopyIsOffscreen(){
        assertEquals(0.0,copyPreviewLeft(120,0.0,480.0),0.0)
        assertEquals(904.0,copyPreviewLeft(1000,0.0,480.0),0.0)
    }
    @Test fun emptyDragPansUntilDeliberateHoldAndGhostAlwaysMoves(){
        assertEquals(CopyDragMode.PAN,resolveCopyDrag(false,100,500))
        assertEquals(CopyDragMode.MOVE,resolveCopyDrag(false,500,500))
        assertEquals(CopyDragMode.MOVE,resolveCopyDrag(true,0,500))
    }
    @Test fun auditionRoutesOnlyChangesAndAlwaysReleases(){
        val events=mutableListOf<String>()
        val a=MoveAudition({events+="on $it"},{events+="off"})
        repeat(60){a.update(64)}
        a.update(65);a.update(65);a.update(64);a.clear();a.clear()
        assertEquals(listOf("on 64","off","on 65","off","on 64","off"),events)
    }
    @Test fun stoppedAuditionReleasesUnderAuthoredPedalAndNeverStealsLiveKey(){
        val events=mutableListOf<String>()
        val preview=StoppedMovePreview()
        val prepare:(Int)->Int={ch->events+="pedal $ch 0";101}
        val on:(Int,Int,Int)->Boolean={ch,k,v->events+="on $ch $k $v";true}
        val off:(Int,Int)->Unit={ch,k->events+="off $ch $k"}
        val pedal:(Int,Int)->Unit={ch,v->events+="pedal $ch $v"}
        preview.start(4,61,83,true,prepare,on,off,pedal)
        preview.start(4,62,83,false,prepare,on,off,pedal) // occupied by real/live owner
        preview.stop(off,pedal)
        assertEquals(listOf("pedal 4 0","on 4 61 83","off 4 61","pedal 4 101"),events)
        preview.start(4,63,83,true,prepare,{_,_,_->false},off,pedal)
        assertEquals(listOf("pedal 4 0","pedal 4 101"),events.takeLast(2))
    }
}

package game.papiano.midieditor.editor

import org.junit.Assert.*
import org.junit.Test

class PaneLayoutTest{
    @Test fun allVisibilityCombinationsPreserveRollAndRespectHeight(){
        for(h in listOf(0f,96f,158f,210f,280f,360f,600f,820f))for(mask in 0..7)
            for(share in listOf(.10f,.27f,.62f)){
                val a=allocatePanes(h,if((mask and 1)!=0)share else 0f,
                    if((mask and 2)!=0)share else 0f,if((mask and 4)!=0)share else 0f)
                val hs=listOf(a.piano,a.velocity,a.sustain)
                hs.forEachIndexed{i,v->
                    assertTrue(v>=0f)
                    if((mask and (1 shl i))==0)assertEquals(0f,v,.001f)
                    else if(h>0f)assertTrue(v>0f)
                }
                assertTrue(h-hs.sum()+.001f>=minOf(h*.52f,maxOf(74f,h*.33f)))
            }
    }
    @Test fun velocityResizesWithoutHidingOrConsumingKeyboard(){
        val small=allocatePanes(275f,.22f,.15f,0f)
        val bigger=allocatePanes(275f,.22f,.40f,0f)
        assertTrue(bigger.velocity>small.velocity)
        assertTrue(bigger.piano>=42f)
        assertEquals(0f,bigger.sustain,.001f)
    }
}

package game.papiano.midieditor.editor

import game.papiano.midieditor.midi.NoteTransform
import kotlin.math.abs
import kotlin.math.min
import org.junit.Assert.*
import org.junit.Test

class NoteEdgeGeometryTest {
    @Test fun shortNoteOwnsLastRasterPixelAndMirroredAttackWithoutLosingCenter(){
        // CI47 measured scale 1514 px / 15360 ticks; 48 ticks = 4.73px.
        // The right edge lies at about 319.38px, but the last raster index is 318.
        val left=314.65f;val right=319.38f
        val lastInk=318f;val mirrored=left+right-lastInk
        val radius=14f*2.9589f
        assertEquals(NoteTransform.RIGHT,horizontalResizePart(left,right,lastInk,radius))
        assertEquals(NoteTransform.LEFT,horizontalResizePart(left,right,mirrored,radius))
        assertNull(horizontalResizePart(left,right,(left+right)*.5f,radius))
        assertEquals(NoteTransform.RIGHT,horizontalResizePart(left,right,right+1f,radius))
        assertEquals(NoteTransform.LEFT,horizontalResizePart(left,right,left-1f,radius))
    }

    @Test fun narrowNotesKeepATrueCentralBandAndRespectTheOuterRadius(){
        for(width in listOf(.01f,1.4f,2f,3f,4.73f,5.99f,6f)){
            for(radius in listOf(.05f,1f,14f,60f)){
                assertEquals(NoteTransform.LEFT,horizontalResizePart(0f,width,0f,radius))
                assertEquals(NoteTransform.RIGHT,horizontalResizePart(0f,width,width,radius))
                for(i in 401..599)assertNull("width=$width radius=$radius i=$i",
                    horizontalResizePart(0f,width,width*i/1000f,radius))
                assertNull(horizontalResizePart(0f,width,-radius-.1f,radius))
                assertNull(horizontalResizePart(0f,width,width+radius+.1f,radius))
            }
        }
    }

    @Test fun fractionalRasterPhasesKeepBothPhysicalEndsReachableAtWidthsAtLeastThreePointSevenFive(){
        // A raster pixel index can be almost 1.5px inside the exact edge. Sweep
        // fractional origins/densities and both directions. Ultra-tiny widths must
        // retain their real center instead of promising an impossible 1.5px target.
        for(width in listOf(3.75f,4f,4.73f,5f,5.99f,6f)){
            for(phase in 0..99){
                val left=100f+phase*.01f;val right=left+width
                for(i in 0..149){
                    val depth=i*.01f
                    assertEquals(NoteTransform.LEFT,horizontalResizePart(left,right,left+depth,14f))
                    assertEquals(NoteTransform.RIGHT,horizontalResizePart(left,right,right-depth,14f))
                }
                assertNull(horizontalResizePart(left,right,(left+right)*.5f,14f))
            }
        }
        assertEquals(NoteTransform.LEFT,horizontalResizePart(0f,3.75f,1.5f,14f))
        assertEquals(NoteTransform.RIGHT,horizontalResizePart(0f,3.75f,2.25f,14f))
    }

    @Test fun mediumAndWideNotesKeepExactlyThePriorQuarterAndRadiusDecisions(){
        fun legacy(left:Float,right:Float,x:Float,radius:Float):NoteTransform? {
            val l=abs(x-left);val r=abs(x-right)
            val nearLeft=l<=radius&&x<=left+min(radius,(right-left)*.25f)
            val nearRight=r<=radius&&x>=right-min(radius,(right-left)*.25f)
            return when{
                nearLeft&&nearRight->if(l<=r)NoteTransform.LEFT else NoteTransform.RIGHT
                nearLeft->NoteTransform.LEFT
                nearRight->NoteTransform.RIGHT
                else->null
            }
        }
        for(width in listOf(6f,8f,14f,45f,128f,1000f)){
            for(radius in listOf(.1f,1.5f,14f,42f,300f)){
                val left=37.23f;val right=left+width
                val points=(0..1100).map{left-radius+(right-left+radius*2)*it/1100f}+
                    listOf(left+width*.25f,right-width*.25f,left-radius,right+radius)
                for(x in points)assertEquals("width=$width radius=$radius x=$x",legacy(left,right,x,radius),
                    horizontalResizePart(left,right,x,radius))
            }
        }
    }
}

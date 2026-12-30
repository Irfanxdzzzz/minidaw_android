package game.papiano.midieditor.editor

import org.junit.Assert.*
import org.junit.Test

/** Corresponds to phone cutout (~80px) and the actual 64-pitch/15.5px-high rows.
 * Every painted face ends at the same boundary used for hit testing. */
class PhoneRailGeometryTest {
    @Test fun phoneOverviewCutoutFacesAndOctaveInk() {
        for(dp in listOf(1f,2.36f,3f)) for(insetDp in listOf(0f,34f))
        for(count in listOf(24,48,64)) for(fontScale in listOf(1f,1.5f)) {
            val railEnd=(insetDp+RollGutterWidth)*dp
            val white=RollKeyWidth*dp
            val left=railEnd-white
            assertEquals(48f*dp,railEnd-insetDp*dp,.001f)
            assertEquals(4f*dp,left-insetDp*dp,.001f)
            val edge=left+white*RailBlackEnd
            assertEquals(44*dp,white,.001f)
            assertEquals(26.4f*dp,edge-left,.001f)
            val row=416f*dp/count
            val ascent=-8.8f*dp*fontScale
            val descent=2.4f*dp*fontScale
            val mark=requireNotNull(octaveMark(row*20,row,12f*dp*fontScale,
                ascent,descent,white*(1f-RailBlackEnd),dp,0f,416f*dp))
            assertTrue(mark.scale in .5f..1f)
            assertEquals(row*20,mark.baseline+(ascent+descent)*mark.scale*.5f,.001f)
            assertTrue((descent-ascent)*mark.scale<12*row)
            assertEquals(61,railPitch(61,.25f,((edge-.1f)-left)/white))
            assertEquals(62,railPitch(61,.25f,((edge+.1f)-left)/white))
            assertEquals(60,railPitch(61,.75f,((edge+.1f)-left)/white))
        }
    }
    @Test fun viewportClipsPartialLabelsRatherThanShiftingThemOntoAnotherKey() {
        assertNull(octaveMark(2f,7f,13f,-10f,2f,17f,1f,0f,100f))
        assertNull(octaveMark(99f,7f,13f,-10f,2f,17f,1f,0f,100f))
        assertNotNull(octaveMark(45f,7f,13f,-10f,2f,17f,1f,0f,100f))
    }
}

package game.papiano.midieditor.editor

import org.junit.Assert.*
import org.junit.Test

class ResponsiveGeometryPolicyTest {
    @Test fun newClipMenuStaysOnItsRowAndInsideUsableScreen(){
        assertEquals(248f to 116f,besideCellMenu(240f,140f,90f,600f,320f,26f,12f))
        assertEquals(600f to 260f,besideCellMenu(700f,310f,90f,600f,320f,26f,12f))
    }
    @Test fun dashboardCanFrameLongSongsButPianoRollDoesNotInheritSongWideCap(){
        val ppq=480
        val end=ppq*4L*250L
        val roll=ZoomWindow(480f,220f)
        val song=ZoomWindow(480f,220f,end)
        assertTrue(song.horizontalSpan(Double.MAX_VALUE,ppq)>=end)
        assertTrue(roll.horizontalSpan(Double.MAX_VALUE,ppq)<end)
        assertTrue(ZoomWindow(480f,220f,0L).maxSpan(ppq)>roll.maxSpan(ppq))
    }
    @Test fun sameLogicalWorkspaceFromDifferentDisplayDensitiesGivesSamePolicy(){
        // Physical resolution alone does not imply a bigger UI. These three
        // physical size/density combinations produce identical DP geometry.
        for((pxW,pxH,dpi) in listOf(Triple(1920,1080,240),Triple(2560,1440,320),Triple(3840,2160,480))){
            val width=pxW*160f/dpi;val height=pxH*160f/dpi
            assertEquals(1280f,width,.001f);assertEquals(720f,height,.001f)
            assertEquals(176f,arrangementRailDp(width,1f),.001f)
            assertEquals(76f,arrangementRowDp(height,1f),.001f)
            assertEquals(192f,inspectorContentDp(width,1f),.001f)
            assertFalse(transportNeedsScroll(width,48f))
        }
    }

    @Test fun compactInsetsLargeFontsAndWideDesktopRetainSpaceAndReachableControls(){
        for(width in listOf(280f,360f,412f,480f,640f,768f,1024f,1280f,1920f)){
            for(font in listOf(1f,1.3f,1.8f,2f)){
                for((left,right) in listOf(0f to 0f,20f to 20f,48f to 24f)){
                    val usable=usableWorkspaceDp(width,left,right)
                    val rail=arrangementRailDp(usable,font)
                    val inspector=inspectorContentDp(usable,font)
                    assertTrue("Invalid rail $width $usable $rail",rail in 48f..usable)
                    assertTrue("Invalid inspector $width $usable $inspector",inspector in 48f..usable)
                    if(usable>=360f)assertTrue("Inspector swallowed editing workspace $width $usable",usable-inspector>=192f)
                    if(usable<374f)assertTrue("Compact transport cannot squeeze/drop 48dp buttons",transportNeedsScroll(usable,62f))
                    if(usable>=650f)assertFalse("Full width should fit transport",transportNeedsScroll(usable,80f))
                    for(height in listOf(180f,240f,480f,1080f))assertTrue(arrangementRowDp(height,font)>=48f)
                }
            }
        }
    }
}

package game.papiano.midieditor.editor

import org.junit.Assert.*
import org.junit.Test

class ArrangementSongOverviewTest {
    @Test fun longestProjectFitsInOneViewAndGridStaysReadable() {
        for (ppq in listOf(96,480,960)) for(w in listOf(120f,320f,640f,960f,1920f)) {
            val duration=ppq*4L*768
            val song=ZoomWindow(w,200f,duration)
            val ruler=song.horizontalSpan(Double.MAX_VALUE,ppq)
            assertTrue("Far zoom should reach the project end",ruler>=duration)
            assertTrue("Zoom out must stop instead of packing an unlimited empty timeline",ruler<=duration+ppq*16)
            val step=adaptiveGridStep(ppq,ppq/4L,ruler,w,36f)
            assertTrue("Overview grid should coarsen instead of flooding the pointer region",w*step/ruler>=35.9)
            assertTrue("Detailed edit zoom still exists",song.horizontalSpan(0.0,ppq)<ruler/128)
        }
    }
}

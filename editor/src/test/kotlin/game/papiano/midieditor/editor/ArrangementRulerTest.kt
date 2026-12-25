package game.papiano.midieditor.editor

import game.papiano.midieditor.midi.MidiEvent
import game.papiano.midieditor.midi.MidiMessage
import game.papiano.midieditor.midi.MidiProject
import game.papiano.midieditor.midi.MidiTrack
import org.junit.Test

class ArrangementRulerTest {
    @Test fun labelsNeverOverlapAcrossDenseZoomAndMeterChanges() {
        val events=(0 until 100).map{i->
            MidiEvent(i.toLong()*9600,i.toLong(),MidiMessage.Meta(0x58,
                when(i%3){
                    0->listOf(4,2,24,8)
                    1->listOf(7,3,24,8)
                    else->listOf(3,2,24,8)
                }))
        }
        val model=MidiProject("Ruler contract",480,listOf(MidiTrack(0,"Fixture",events)))
        val meters=buildMeters(model)
        val widthOf:(Long)->Float={it.toString().length*9.5f+3f}
        for(width in listOf(280f,320f,480f,720f,920f,1920f))
            for(span in listOf(240L,3840L,65_536L,1_000_000L,60_000_000L))
                for(left in listOf(123L,900_000L,1_000_000_000_000L)){
            val right=left+span
            val labelStart=13f;val labelEnd=width-24f
            val inset=4f;val gap=12f
            val marks=arrangementGrid(meters,left,right,width,44f,widthOf,inset,gap,labelStart,labelEnd)
            check(marks.size<=700 && marks.zipWithNext().all{(a,b)->a.tick<b.tick})
            var previousRight=Float.NEGATIVE_INFINITY
            for(mark in marks){
                val bar=mark.bar?:continue
                val start=((mark.tick-left).toDouble()*width/span).toFloat()+inset
                val end=start+widthOf(bar)
                check(start>=labelStart-.001f && end<=labelEnd+.001f)
                check(start>=previousRight+gap-.001f){"Overlapping bars at width=$width span=$span"}
                check(mark.strong)
                previousRight=end
            }
        }
    }

    @Test fun downAnchorSurvivesSubSlopCrossingAndIntentionalDragSnaps() {
        // A 4px tremor across a beat boundary is still a tap.
        check(rulerScrubTick(480,0,-4f,8f,false)==480L)
        check(rulerScrubTick(480,0,-12f,8f,false)==0L)
        // Once slop was crossed, returning close to the origin remains a drag.
        check(rulerScrubTick(480,0,-4f,8f,true)==0L)
    }

}

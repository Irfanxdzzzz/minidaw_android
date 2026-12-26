package game.papiano.midieditor.editor

import game.papiano.midieditor.midi.MidiClip
import game.papiano.midieditor.midi.MidiEvent
import game.papiano.midieditor.midi.MidiMessage
import game.papiano.midieditor.midi.MidiProject
import game.papiano.midieditor.midi.MidiTrack
import org.junit.Test

class ArrangementRulerTest {
    @Test fun explicitRailContextResolvesTakeBeforeColdProjectionAndDistinguishesGaps(){
        val first=MidiClip(1,7,0,960,480,1440)
        val second=MidiClip(2,7,960,1920,1440,2400)
        val deleted=MidiClip(3,8,0,0,0,960,deleted=true)
        val clips=listOf(first,second,deleted)
        check(explicitRailClip(clips,7,480)?.clip==first)
        check(explicitRailClip(clips,7,1439)?.clip==first)
        check(explicitRailClip(clips,7,1440)?.clip==second)
        check(explicitRailClip(clips,7,2400)==ExplicitRailClip(null))
        check(explicitRailClip(clips,8,480)==ExplicitRailClip(null))
        check(explicitRailClip(clips,9,480)==null)
        // Do not spend a dense-project scan on the UI thread.
        check(explicitRailClip(List(257){first},7,480)==null)
    }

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


    @Test fun normalGridAlreadyHasCenterBeatOnFirstInput() {
        val project=MidiProject.blank("Cold default ruler")
        val projection=ArrangementProjection(project)
        val meters=projection.initialMeters()
        check(meters.isNotEmpty()){"A blank/default project must have its meter before tap input"}
        check(meters===projection.cachedMeters)
        val marks=arrangementGrid(meters,0,15360,640f,44f)
        check(marks.any{it.tick==7680L})
        check(coldRulerTick(project,7711,0,15360)==7680L)
    }

    @Test fun metadataHeavyColdRulerUsesLocalIrregularMeterAndVisibleLimits() {
        // More than the foreground meter limit. Use an odd PPQ with 7/8 and
        // deliberately non-bar-aligned meter-change origins to expose any
        // accidental fallback to global quarter ticks or floating drift.
        val events=(0 until 100).map{i->
            MidiEvent(i*1009L,i.toLong(),MidiMessage.Meta(0x58,listOf(7,3,24,8)))
        }
        val project=MidiProject("Cold dense ruler",481,listOf(MidiTrack(0,"Fixture",events)))
        val projection=ArrangementProjection(project)
        check(projection.initialMeters().isEmpty())
        check(projection.cachedMeters==null)
        val origin=70*1009L
        val tick=origin+500L
        // 481 PPQ * 4 / 8 = 240.5 ticks per beat. The second beat
        // boundary is exactly origin+481, not the global 4/4 floor.
        check(coldRulerTick(project,tick,origin,origin+800)==origin+481)
        check(coldRulerTick(project,tick,origin+490,origin+800)==origin+490)
        check(coldRulerTick(project,origin+900,origin,origin+500)==origin+500)
        val warmed=projection.prepareMeters()
        val meter=warmed.last{it.start<=tick}
        check(meter.tickAtBeat(meter.beatAtTick(tick))==origin+481)
        check(projection.initialMeters()===warmed)
    }

    @Test fun clipCaptionAndGestureSnapShareTheProjectTimeline() {
        val common=buildMeters(MidiProject.blank("One clip"))
        check(clipMusicalRange(common,0,7680)=="Bars 1:1–4:4")
        check(clipMusicalRange(common,480,600)=="Bar 1 · Beat 2")
        val odd=buildMeters(MidiProject("Odd",481,listOf(MidiTrack(0,"",
            listOf(MidiEvent(0,0,MidiMessage.Meta(0x58,listOf(7,3,24,8))))))))
        check(clipMusicalRange(odd,1683,3367)=="Bars 2:1–2:7")
        check(clipMusicalRange(emptyList(),0,7680)=="0–7680 ticks")
        check(projectGridSource(91,120,37)==83L) // heard 128 -> project 120
        check(projectGridSource(191,120,-37)==157L) // heard 154 -> project 120
        check(projectGridSource(91,0,37)==91L)
    }

}

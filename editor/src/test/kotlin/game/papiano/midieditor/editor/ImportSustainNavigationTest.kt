package game.papiano.midieditor.editor

import game.papiano.midieditor.midi.*
import org.junit.Assert.*
import org.junit.Test

class ImportSustainNavigationTest {
    @Test fun setupControllersAndPedalAliasesDoNotBecomeEditableNoteTracks() {
        val seed=MidiEditor(MidiProject.blank("Structure"))
        val piano=seed.project.tracks.first().id
        seed.insertNote(piano,0,60,960,1200,83)
        val empty=seed.addChannelTrack("Left hand",0)
        val project=seed.project
        val setup=MidiTrack(100,"Setup",(0..15).map{ch->
            MidiEvent(0,1000L+ch,MidiMessage.Channel(0xb0+ch,7,100))
        })
        fun pedal(id:Long,name:String,tick:Long,value:Int)=MidiTrack(id,name,listOf(
            MidiEvent(tick,id+2000,MidiMessage.Channel(0xb0,64,value))))
        val a=pedal(101,"Pedal on",960,117)
        val b=pedal(102,"Pedal off",1800,13)
        val model=project.copy(tracks=listOf(setup)+project.tracks+listOf(a,b))
        val raw=MidiCodec.write(model)
        val lanes=arrangementLanes(model)
        assertEquals(listOf(piano,empty,a.id),lanes.map{it.id})
        assertTrue(lanes.all{it.channelNumbers==listOf(0)})
        val lane=lanes.single{it.pedalChannel!=null}
        assertEquals(0,lane.pedalChannel);assertNull(lane.inlinePedal)
        assertEquals(a.id,model.pedalLaneForTrack(b.id))
        val c=navigationClip(model.clipsForTrack(lane.id),0)!!
        assertEquals(960L,c.startTick);assertTrue(c.endTick>1800)
        assertEquals(listOf(a.id,b.id),model.controlIndex.query(0,64,0,1900).map{it.trackId})
        assertArrayEquals(raw,MidiCodec.write(model))
    }

    @Test fun noteAndPedalOpenPreferContainingOrNearestVisibleRegionButDoNotCreate(){
        fun clip(id:Long,a:Long,b:Long,deleted:Boolean=false)=MidiClip(id,1,a,b,a,b,deleted=deleted)
        val early=clip(4,100,200);val late=clip(5,300,400)
        val rows=listOf(late,clip(9,20,60,true),early)
        for(t in listOf(0L,100L,199L,200L,249L))assertSame(early,navigationClip(rows,t))
        for(t in listOf(250L,300L,399L,400L,420L))assertSame(late,navigationClip(rows,t))
        assertNull(navigationClip(emptyList(),0))
    }

    @Test fun embeddedPedalOutsideNoteChannelsStillHasOneRealChannelView(){
        val p=MidiEditor(MidiProject.blank("Controllers"))
        p.insertNote(p.project.tracks.first().id,0,60,0,480,70)
        val controller=MidiTrack(89,"Automation",listOf(
            MidiEvent(0,900,MidiMessage.Channel(0xb7,7,101)),
            MidiEvent(17,901,MidiMessage.Channel(0xb7,64,96))))
        val model=p.project.copy(tracks=p.project.tracks+controller)
        val lanes=arrangementLanes(model)
        assertEquals(2,lanes.size);assertEquals(listOf(0),lanes.first().channelNumbers)
        assertEquals(7,lanes.last().inlinePedal);assertNull(model.sustainTrackForChannel(7))
        assertEquals(controller.id,model.backingPedalTrackId(model.tracks.first().id,7))
    }

    @Test fun pasteKeepsHiddenCrossTrackReleaseButRejectsSetupAndWrongChannelReleases(){
        fun row(id:Long,message:MidiMessage.Channel,tick:Long=0)=MidiTrack(id,"Row $id",
            listOf(MidiEvent(tick,id+2000,message)))
        fun blank(id:Long,ch:Int)=MidiTrack(id,"Row $id",
            listOf(MidiEvent(0,id+2000,MidiMessage.Meta(0x20,listOf(ch)))))
        val note=row(100,MidiMessage.Channel(0x90,60,81))
        val release=row(101,MidiMessage.Channel(0x90,60,0),480) // NoteOn with zero velocity is a release.
        val setup=row(103,MidiMessage.Channel(0xb0,7,100))
        val wrong=row(105,MidiMessage.Channel(0x81,60,37),480)
        val project=MidiProject("Remote release",480,listOf(note,release,blank(102,0),setup,blank(104,0),wrong))
        val lanes=arrangementLanes(project)
        assertEquals(listOf(100L,102L,104L),lanes.map{it.id})
        val editor=MidiEditor(project)
        val clipboard=MidiClipboard.capture(project,setOf(project.notes().single().onEventId))
        val good=project.planPaste(clipboard,note.id,0,targetKey=61,timeline=true)
        assertTrue(acceptsPasteEndpoints(project,good,lanes))
        assertEquals(listOf(MidiPasteEndpoint(100,101,0)),good.endpoints)
        for(target in listOf(102L,104L,101L,103L)) {
            val plan=project.planPaste(clipboard,target,960,timeline=true)
            assertFalse("Invalid hidden note/release destination $target",acceptsPasteEndpoints(project,plan,lanes))
        }
        val copy=editor.pasteFrame(good).single()
        assertEquals(101L,copy.offTrackId)
        assertEquals(MidiMessage.Channel(0x90,61,0),editor.project.timeline().single{it.event.id==copy.offEventId}.event.message)
    }
}

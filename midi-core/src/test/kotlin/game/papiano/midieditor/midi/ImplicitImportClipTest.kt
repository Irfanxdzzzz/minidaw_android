package game.papiano.midieditor.midi

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.sound.midi.MetaMessage
import javax.sound.midi.MidiEvent as JEvent
import javax.sound.midi.MidiSystem
import javax.sound.midi.Sequence
import javax.sound.midi.ShortMessage
import javax.sound.midi.Track
import org.junit.Assert.*
import org.junit.Test

class ImplicitImportClipTest {
    private fun Track.meta(tick:Long, type:Int, vararg bytes:Int) {
        add(JEvent(MetaMessage(type,ByteArray(bytes.size){bytes[it].toByte()},bytes.size),tick))
    }
    private fun Track.channel(tick:Long, status:Int, data1:Int, data2:Int) {
        add(JEvent(ShortMessage(status,data1,data2),tick))
    }
    private fun smf(seq:Sequence,type:Int=1):ByteArray = ByteArrayOutputStream().use {
        assertTrue(MidiSystem.write(seq,type,it)>0)
        it.toByteArray()
    }
    // Independent decoder: ordered ticks, complete event bytes and MTrk placement, including EOT.
    private fun raw(bytes:ByteArray)=MidiSystem.getSequence(ByteArrayInputStream(bytes)).tracks.map { t->
        (0 until t.size()).map{i->val e=t[i]; e.tick to e.message.message.toList()}
    }
    private fun source():ByteArray {
        val seq=Sequence(Sequence.PPQ,480)
        seq.createTrack().apply {
            meta(0,0x51,7,161,32)
            meta(2000,0x58,3,2,24,8)
            meta(2500,0x06,77) // cue metadata is not an arrangement cut
        }
        seq.createTrack().apply {
            channel(640,0x90,60,95);channel(700,0x80,60,21)
            channel(2620,0x90,60,40);channel(2680,0x80,60,7) // 4 PPQ of silence
            channel(6500,0xb0,64,112);channel(7650,0xb0,64,8)
            channel(8350,0x90,60,84);channel(8350,0x80,60,13)
            meta(9600,0x2f) // deliberate trailing silence
        }
        return smf(seq)
    }
    @Test fun importedRestsDoNotInventCutsOrMoveAnythingOnExport() {
        val bytes=source();val p=MidiCodec.read(bytes)
        assertTrue(p.clipsForTrack(p.tracks[0].id).isEmpty())
        val owner=p.tracks[1].id
        val clip=p.clipsForTrack(owner).single()
        assertEquals(640L,clip.startTick);assertEquals(9600L,clip.endTick)
        assertEquals(0L,clip.sourceStart);assertEquals(Long.MAX_VALUE,clip.sourceEnd)
        assertTrue(p.clipLayout.isEmpty());assertSame(p,p.playbackView())
        assertTrue(p.noteIndex.query(owner,701,2600).isEmpty()) // rest stays silent
        assertEquals(raw(bytes),raw(MidiCodec.write(p)))
    }
    @Test fun anExplicitCutInTheRestIsNeverHealed() {
        val bytes=source();val p=MidiCodec.read(bytes);val owner=p.tracks[1].id
        val e=MidiEditor(p)
        e.splitClip(owner,p.clipsForTrack(owner).single().id,2400L)
        val authored=e.project.clipsForTrack(owner)
        assertEquals(listOf(640L to 2400L,2400L to 9600L),authored.map{it.startTick to it.endTick})
        assertEquals(raw(bytes),raw(MidiCodec.write(e.project)))
        e.deleteClip(owner,authored.first().id)
        assertEquals(listOf(authored.last().id),e.project.clipsForTrack(owner).map{it.id})
        assertTrue(e.undo());assertEquals(authored,e.project.clipsForTrack(owner))
        assertTrue(e.undo());assertTrue(e.project.clipLayout.isEmpty());assertEquals(1,e.project.clipsForTrack(owner).size)
    }
    @Test fun crossTrackReleasesExtendOnlyTheOwningSourceAndDoNotMakeFalseRows() {
        val seq=Sequence(Sequence.PPQ,480)
        seq.createTrack().apply {
            channel(120,0x92,64,95);meta(180,0x2f)
        }
        seq.createTrack().apply { channel(5400,0x82,64,34) }
        seq.createTrack().apply {
            channel(10,0xb2,64,111);channel(8180,0xb2,64,0)
        }
        seq.createTrack().apply {meta(0,0x20,3);meta(10000,0x2f)}
        val bytes=smf(seq);val p=MidiCodec.read(bytes)
        assertEquals(120L to 5400L,p.clipsForTrack(0).single().let{it.startTick to it.endTick})
        assertTrue(p.clipsForTrack(1).isEmpty())
        assertEquals(10L to 8181L,p.clipsForTrack(2).single().let{it.startTick to it.endTick})
        assertTrue(p.clipsForTrack(3).isEmpty())
        assertEquals(raw(bytes),raw(MidiCodec.write(p)))
    }
    @Test fun typeZeroWithOnlyAnInstantaneousNoteGetsAPositiveEditingWindow() {
        val seq=Sequence(Sequence.PPQ,96)
        seq.createTrack().apply{
            channel(18000,0x96,74,42);channel(18000,0x96,74,0)
        }
        val bytes=smf(seq,0);val p=MidiCodec.read(bytes)
        assertEquals(18000L to 18001L,p.clipsForTrack(0).single().let{it.startTick to it.endTick})
        assertEquals(raw(bytes),raw(MidiCodec.write(p)))
    }
    @Test fun instantaneousFinalAttackStaysEditableAfterSplit() {
        val seq=Sequence(Sequence.PPQ,480)
        seq.createTrack().apply {
            channel(100,0x90,55,66);channel(200,0x80,55,30)
            channel(8010,0x90,55,93);channel(8010,0x80,55,16)
        }
        val bytes=smf(seq);val e=MidiEditor(MidiCodec.read(bytes))
        val whole=e.project.clipsForTrack(0).single()
        assertEquals(8011L,whole.endTick)
        e.splitClip(0,whole.id,2500)
        assertEquals(raw(bytes),raw(MidiCodec.write(e.project)))
    }

    @Test fun conductorVolumeIsNotSixteenPlayableInstrumentReservations() {
        val seq=Sequence(Sequence.PPQ,480)
        seq.createTrack().apply {for(ch in 0..15)channel(0,0xb0 or ch,7,78)}
        seq.createTrack().apply {channel(0,0x90,60,81);channel(240,0x80,60,0)}
        seq.createTrack().apply {channel(20,0xb0,64,127);channel(300,0xb0,64,0)}
        val p=MidiCodec.read(smf(seq)); val e=MidiEditor(p)
        assertEquals((0..15).toList(),p.tracks[0].channelNumbers)
        assertTrue(p.tracks[0].arrangementChannels.isEmpty())
        assertEquals(listOf(0),p.tracks[1].arrangementChannels)
        assertEquals(2L,p.sustainTrackForChannel(0))
        assertTrue(MidiProject.blank("Blank").tracks.any{it.arrangementChannels==listOf(0)})
        val id=e.addTrack("New sound",1,45)
        assertEquals(listOf(1),e.project.tracks.first{it.id==id}.arrangementChannels)
        assertEquals(45,e.project.channelStateAt(0)[1].program)
        assertEquals(p.tracks.take(3),e.project.tracks.take(3))
        assertThrows(IllegalArgumentException::class.java){e.addTrack("Conflicting",1,9)}
        val sibling=e.addChannelTrack("Sibling",1)
        assertEquals(listOf(1),e.project.tracks.first{it.id==sibling}.arrangementChannels)
    }

    @Test fun importedInstrumentOnlySetupStillProtectsItsBankAndProgram() {
        val seq=Sequence(Sequence.PPQ,480)
        seq.createTrack().apply {
            channel(0,0xb5,0,1);channel(0,0xc5,41,0)
            channel(10,0xb5,7,101)
            channel(1200,0xc5,31,0)
            channel(1500,0xb5,32,2)
        }
        val p=MidiCodec.read(smf(seq));val e=MidiEditor(p)
        assertTrue(p.tracks[0].arrangementChannels.isEmpty())
        e.addTrack("Use existing patch",5,41)
        assertEquals(p.tracks[0],e.project.tracks[0])
        assertEquals(41,e.project.channelStateAt(0)[5].program)
        assertThrows(IllegalArgumentException::class.java){e.addTrack("Conflicting sibling",5,9)}
        assertTrue(e.undo());assertSame(p,e.project)
        val id=e.addTrack("New chosen voice",5,9)
        assertEquals(listOf(5),e.project.tracks.first{it.id==id}.arrangementChannels)
        assertEquals(9,e.project.channelStateAt(0)[5].program)
        // The chosen GM preset explicitly writes bank LSB=0, already the imported default.
        // Future sounding bank/program and all other controllers remain identical.
        val future=p.channelStateAt(5,1200)
        assertEquals(future.copy(controls=future.controls+(32 to 0)),e.project.channelStateAt(5,1200))
        assertEquals(p.channelStateAt(5,1500),e.project.channelStateAt(5,1500))
        assertEquals(p.tracks[0].events.filter{it.tick>=10},e.project.tracks[0].events.filter{it.tick>=10})
        assertTrue(e.project.tracks[0].events.any { it.tick==10L && it.message==MidiMessage.Channel(0xb5,7,101) })
        assertTrue(e.undo());assertSame(p,e.project)
        assertTrue(e.redo());assertEquals(9,e.project.channelStateAt(0)[5].program)
    }
}

package game.papiano.midieditor.midi

import org.junit.Assert.assertEquals
import org.junit.Test

/** Enter through the same seek-state reconstruction that Play and timeline seeking use. */
class DensePedalSeekTest {
    private val events = ArrayList<MidiEvent>()
    private var tick = 1L
    private fun message(status: Int, a: Int, b: Int = 0) {
        events += MidiEvent(tick++, events.size.toLong(), MidiMessage.Channel(status, a, b))
    }
    private fun on(key:Int,velocity:Int) = message(0x90,key,velocity)
    private fun off(key:Int) = message(0x80,key,0)
    private fun cc(control:Int,value:Int) = message(0xb0,control,value)
    private fun restore() = MidiProject("Seek controls",480,listOf(MidiTrack(1,"",events.toList()))).seekMessages(tick)
    private fun notes() = restore().filter { it.isNoteOn || it.isNoteOff }
    private fun warmHeldPrefix() {
        cc(64,96)
        repeat(620) { on(36,20); off(36) } // build a long pedal-held history
    }
    @Test fun oldestAttackIsReleasedFirstAcrossRepeatedKeysAndUnmatchedOffs() {
        warmHeldPrefix()
        off(65) // cursor for a key with no attack yet must still accept a later attack
        on(65,17); on(65,99); on(64,19); off(65)
        val result = notes()
        assertEquals(1244,result.size)
        assertEquals(listOf(
            MidiMessage.Channel(0x90,65,17),MidiMessage.Channel(0x80,65,0),
            MidiMessage.Channel(0x90,65,99),MidiMessage.Channel(0x90,64,19)
        ),result.takeLast(4))
    }
    @Test fun pedalUpAndResetRebaseIndicesButRetainHeldKeys() {
        for (control in listOf(64,121)) {
            events.clear();tick=1
            warmHeldPrefix()
            on(63,54)
            cc(control,0)
            assertEquals(listOf(MidiMessage.Channel(0x90,63,54)),notes())
            warmHeldPrefix();off(63);cc(64,0)
            assertEquals(emptyList<MidiMessage.Channel>(), notes())
        }
    }
    @Test fun discardedVoiceSlotsCannotSkipLaterNotesAfterTheListShrinks() {
        for (reset in listOf(120,121,64)) {
            events.clear(); tick=1
            warmHeldPrefix()
            cc(reset,0); cc(64,106)
            repeat(545) { on(37,30); off(37) }
            on(36,81); off(36); cc(64,0)
            assertEquals(emptyList<MidiMessage.Channel>(),notes())
        }
    }
    @Test fun allSoundOffAndModeMessagesDoNotPoisonNextAttacks() {
        for (control in listOf(120,123,124,125,126,127)) {
            events.clear();tick=1
            warmHeldPrefix();on(36,51);cc(control,0)
            on(36,26);off(36);on(36,83);cc(64,0)
            assertEquals(listOf(MidiMessage.Channel(0x90,36,83)),notes())
        }
    }
}

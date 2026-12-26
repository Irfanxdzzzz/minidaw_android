package game.papiano.midieditor.editor

import org.junit.Assert.*
import org.junit.Test

class MidiIngressContractTest {
    private class Fixture(cap:Int=1024){
        var ns=2_000_000_000L
        var scheduled:Runnable?=null
        var delay=-1L
        val events=mutableListOf<CapturedMidi>()
        val input=MidiIngress(post={d,r->check(scheduled==null);scheduled=r;delay=d},
            remove={if(scheduled===it)scheduled=null},deliver={events+=it},now={ns},capacity=cap)
        fun emit(t:Long,vararg bytes:Int){
            val data=ByteArray(bytes.size){bytes[it].toByte()}
            input.receive(data,0,data.size,t)
        }
        fun pump(){val r=checkNotNull(scheduled);scheduled=null;r.run()}
    }
    @Test fun fragmentsRunningStatusAndZeroUseSourceIngressNotDrainClock(){
        val f=Fixture()
        f.emit(100,0x91,62);f.emit(130,0xf8,78,64);f.emit(160,46)
        f.emit(0,0x81,62,0)
        f.ns+=1_000_000_000L;f.pump()
        assertEquals(listOf(100L,130L,2_000_000_000L),f.events.map{it.nanos})
        assertEquals(listOf(62,64,62),f.events.map{it.d1})
        assertEquals(listOf(78,46,0),f.events.map{it.d2})
    }
    @Test fun futureIsNotFlattenedAndEarlierDeadlinePreemptsOldWake(){
        val f=Fixture();val base=f.ns
        f.emit(base+2_000_000_000L,0x90,72,100);assertEquals(2000L,f.delay)
        f.emit(base+300_000_000L,0x90,66,80);assertEquals(300L,f.delay)
        f.pump();assertTrue(f.events.isEmpty()) // spuriously early wake must not play
        f.ns+=300_000_000L;f.pump();assertEquals(listOf(66),f.events.map{it.d1})
        // Arrival wasn't delayed by the remaining future event; same-time wire order preserved.
        f.emit(f.ns,0xb0,64,101,64,51);f.pump()
        assertEquals(listOf(80,101,51),f.events.map{it.d2})
        f.input.flush();f.pump()
        assertTrue(f.events.last().isFlush);assertNull(f.scheduled)
    }
    @Test fun stopDrainAdmitsDueOnlyAndDiscardsCrossTakeFutureAndFragments(){
        val f=Fixture()
        f.emit(f.ns,0x90,60,91,64) // partial running-status note 64
        f.emit(f.ns+80_000_000L,0x80,60,0)
        f.input.boundary()
        assertEquals(listOf(60),f.events.map{it.d1});assertNull(f.scheduled)
        f.emit(f.ns,90) // previous take's partial packet must not finish in this one
        f.emit(0,0x92,74,55);f.pump()
        assertEquals(listOf(60,74),f.events.map{it.d1})
        f.emit(f.ns,0x82,74,0);f.input.close();assertNull(f.scheduled)
        f.input.boundary();assertEquals(2,f.events.size)
    }
    @Test fun overflowKeepsAdmittedPrefixAndExplicitlySignalsLoss(){
        val f=Fixture(2)
        f.emit(f.ns,0x90,60,60,61,61,62,62,63,63)
        f.input.boundary()
        assertEquals(listOf(60,61,0),f.events.map{it.d1});assertTrue(f.events.last().overflow)
        f.emit(f.ns,0x90,70,90);f.pump();assertEquals(70,f.events.last().d1)
    }
}

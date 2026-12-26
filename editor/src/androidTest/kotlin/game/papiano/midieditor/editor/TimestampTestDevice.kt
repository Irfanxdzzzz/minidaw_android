package game.papiano.midieditor.editor

import android.media.midi.MidiDeviceService
import android.media.midi.MidiDeviceStatus
import android.media.midi.MidiReceiver

/** Instrumentation-only public framework service. Input travels through Android MidiManager,
 * a virtual port and the ordinary device chooser; it is not directly injected into Editor. */
class TimestampTestDevice:MidiDeviceService() {
    companion object { @Volatile var output:MidiReceiver?=null; private set }
    override fun onGetInputPortReceivers():Array<MidiReceiver> = emptyArray()
    override fun onDeviceStatusChanged(status:MidiDeviceStatus) {
        output=if(status.getOutputPortOpenCount(0)>0)outputPortReceivers.single()else null
    }
    override fun onDestroy(){output=null;super.onDestroy()}
}

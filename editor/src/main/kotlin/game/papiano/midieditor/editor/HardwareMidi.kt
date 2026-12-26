package game.papiano.midieditor.editor

import android.content.Context
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.Handler
import android.os.Looper
import java.io.Closeable

internal data class MidiInputChoice(val device:MidiDeviceInfo,val port:Int,val name:String)

/** Android's MIDI device service exposes already-connected USB/virtual/BLE MIDI ports.
 * The editor explicitly routes input to its selected channel; incoming velocity and CC64
 * value are retained. Packet boundaries and running status are handled by the decoder.
 */
internal class HardwareMidi(context:Context):Closeable {
    private val manager=context.getSystemService(MidiManager::class.java)
    private val handler=Handler(Looper.getMainLooper())
    private var device:MidiDevice?=null
    private var port:MidiOutputPort?=null
    private var generation=0
    private var ingress:MidiIngress?=null
    fun inputBoundary():Long=ingress?.boundary()?:System.nanoTime()
    private var callback:MidiManager.DeviceCallback?=null
    @Suppress("DEPRECATION")
    fun choices():List<MidiInputChoice> = try {
        manager?.devices.orEmpty().flatMap{d->
            val name=d.properties.getString(MidiDeviceInfo.PROPERTY_NAME)?:"MIDI device"
            d.ports.filter{it.type==MidiDeviceInfo.PortInfo.TYPE_OUTPUT}.map{p->
                MidiInputChoice(d,p.portNumber,"$name / ${p.name?.takeIf{it.isNotBlank()}?:"Output ${p.portNumber+1}"}")
            }
        }
    }catch(_:Exception){emptyList()}
    fun connect(choice:MidiInputChoice,onStatus:(String)->Unit,onMessage:(CapturedMidi)->Unit){
        close()
        val token=++generation
        val m=manager?:run{onStatus("Android MIDI unavailable.");return}
        try {
            m.openDevice(choice.device,{opened->
                if(token!=generation){opened?.close();return@openDevice}
                if(opened==null){onStatus("Could not open MIDI device.");return@openDevice}
                val openedPort=try{opened.openOutputPort(choice.port)}catch(_:Exception){null}
                if(openedPort==null){opened.close();onStatus("Could not open MIDI port.");return@openDevice}
                device=opened;port=openedPort
                val input=MidiIngress(post={delay,run->handler.postDelayed(run,delay)},remove=handler::removeCallbacks,deliver={event->
                    if(token==generation){
                        onMessage(event)
                        if(event.overflow)onStatus("MIDI input overloaded: some events were lost.")
                    }
                })
                ingress=input
                try {
                    openedPort.connect(object:MidiReceiver(){
                        override fun onSend(msg:ByteArray,offset:Int,count:Int,timestamp:Long)=input.receive(msg,offset,count,timestamp)
                        override fun onFlush()=input.flush()
                    })
                val watcher=object:MidiManager.DeviceCallback(){
                    override fun onDeviceRemoved(info:MidiDeviceInfo){
                        if(token==generation && info.id==choice.device.id){
                            inputBoundary()
                            onMessage(CapturedMidi(0,0,0,System.nanoTime()))
                            close()
                            onStatus("MIDI device disconnected.")
                        }
                    }
                }
                callback=watcher
                @Suppress("DEPRECATION")
                m.registerDeviceCallback(watcher,handler)
                    onStatus("Connected: ${choice.name}")
                }catch(_:Exception){
                    close()
                    onStatus("Could not connect this MIDI port.")
                }
            },handler)
        }catch(_:Exception){onStatus("Unable to access this MIDI device.")}
    }
    override fun close(){
        generation++
        ingress?.close();ingress=null
        callback?.let{try{manager?.unregisterDeviceCallback(it)}catch(_:Exception){}}
        callback=null
        try{port?.close()}catch(_:Exception){}
        try{device?.close()}catch(_:Exception){}
        port=null;device=null
    }
}

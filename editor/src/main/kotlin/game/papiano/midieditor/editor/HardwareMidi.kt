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
    fun connect(choice:MidiInputChoice,onStatus:(String)->Unit,onMessage:(Int,Int,Int)->Unit){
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
                val decoder=MidiInputDecoder { status,d1,d2->
                    handler.post{if(token==generation)onMessage(status,d1,d2)}
                }
                try {
                    openedPort.connect(object:MidiReceiver(){
                    override fun onSend(msg:ByteArray,offset:Int,count:Int,timestamp:Long){
                        synchronized(decoder){decoder.feed(msg,offset,count)}
                    }
                    override fun onFlush(){
                        synchronized(decoder){decoder.reset()}
                        handler.post{if(token==generation)onMessage(0xb0,123,0)}
                    }
                    })
                val watcher=object:MidiManager.DeviceCallback(){
                    override fun onDeviceRemoved(info:MidiDeviceInfo){
                        if(token==generation && info.id==choice.device.id){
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
        callback?.let{try{manager?.unregisterDeviceCallback(it)}catch(_:Exception){}}
        callback=null
        try{port?.close()}catch(_:Exception){}
        try{device?.close()}catch(_:Exception){}
        port=null;device=null
    }
}

internal class MidiInputDecoder(private val onMessage:(Int,Int,Int)->Unit) {
    private var status=0
    private var first=-1
    private var systemExclusive=false
    fun reset(){status=0;first=-1;systemExclusive=false}
    fun feed(bytes:ByteArray,offset:Int,count:Int){
        for(i in offset until offset+count){
            val b=bytes[i].toInt() and 255
            if(b>=0xf8)continue // MIDI realtime messages do not cancel running status.
            if(b==0xf0){reset();systemExclusive=true;continue}
            if(b==0xf7){reset();continue}
            if(systemExclusive)continue
            if(b>=0x80){
                status=if(b<=0xef)b else 0
                first=-1
                continue
            }
            if(status==0)continue
            if((status and 0xf0) in listOf(0xc0,0xd0)){onMessage(status,b,0);continue}
            if(first<0)first=b else {onMessage(status,first,b);first=-1}
        }
    }
}

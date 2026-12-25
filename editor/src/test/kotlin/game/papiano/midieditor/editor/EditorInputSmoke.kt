package game.papiano.midieditor.editor

/** Runs without a device. UI gesture dispatch and real hardware need instrumented testing. */
object EditorInputSmoke {
    @JvmStatic fun main(args:Array<String>) {
        val g=RollGeometry(1038f,505f,960,1920,84,24,38f,25f,120)
        check(g.x(960)==38f)
        check(g.tickAt(g.x(1440))==1440L)
        check(g.keyAt(g.y(72)+g.rowHeight/2)==72)
        check(g.snapTick(1260)==1320L)
        check(g.snapTick(1258)==1200L)
        check(g.copy(grid=0).snapTick(1261)==1261L)
        check(g.visibleKey(84) && g.visibleKey(61) && !g.visibleKey(60))
        check(gmInstruments.size==128 && gmInstruments[41]=="Viola")
        val messages=mutableListOf<Triple<Int,Int,Int>>()
        val decoder=MidiInputDecoder { s,d1,d2->messages+=Triple(s,d1,d2) }
        fun feed(vararg values:Int) {
            val bytes=values.map{it.toByte()}.toByteArray()
            decoder.feed(bytes,0,bytes.size)
        }
        feed(0x91,60) // split packet
        feed(97,0xf8,64,35,60,0) // running status, realtime, note-on zero
        feed(0xb1,64,37,64,127) // exact CC64 partial values preserved
        feed(0xf0,1,2,0xf8,3,0xf7,61,55) // SysEx and following stray bytes
        feed(0x81,64,0)
        check(messages==listOf(Triple(0x91,60,97),Triple(0x91,64,35),Triple(0x91,60,0),
            Triple(0xb1,64,37),Triple(0xb1,64,127),Triple(0x81,64,0))) {messages}
        println("PASS: editor tick/pitch/snap coordinates, all 128 GM names, fragmented/running-status MIDI input and exact CC64 values")
    }
}

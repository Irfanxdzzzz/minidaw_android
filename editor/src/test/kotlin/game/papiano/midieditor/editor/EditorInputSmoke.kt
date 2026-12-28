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
        // Unequal x/y pinch and centroid translation retain the exact tick and pitch focus.
        val view=RollViewport(10000.5,8200.0,85.4,32.0)
        val zoom=view.transform(.27,.38,.43,.24,1.57,1.22,480,500_000)
        check(kotlin.math.abs((view.left+.27*view.span)-(zoom.left+.43*zoom.span))<1e-6)
        check(kotlin.math.abs((view.top-.38*view.pitches)-(zoom.top-.24*zoom.pitches))<1e-6)
        val pan=zoom.transform(.4,.4,.6,.6,1.0,1.0,480,500_000)
        check(kotlin.math.abs(pan.left-(zoom.left-.2*zoom.span))<1e-6)
        check(RollViewport(-100.0,.001,200.0,3.0).clamped(480,0)==RollViewport(0.0,240.0,127.0,8.0))
        val full=RollViewport(9e9,9e9,-100.0,500.0).clamped(480,2_000_000)
        check(full.left==0.0 && full.span>=2_000_000 && full.pitches==64.0 && full.top==63.0)
        // The 64-key cap is visual only. Both pitch extremes remain reachable,
        // even after many tiny pan updates at extreme zoom.
        val wide=RollViewport(0.0,1920.0,100.25,24.0)
            .transform(.5,.5,.5,.5,1.0,.25,480,480)
        check(wide.pitches==64.0)
        var top=full.copy(top=127.0)
        check(top.highKey==127&&top.lowKey==64)
        repeat(300){top=top.transform(.5,.5,.5,.495,1.0,1.0,480,480)}
        check(top.lowKey==0&&top.highKey==63)
        for(span in listOf(63.0,63.4,63.99,64.0))for(i in 0..100){
            val v=full.copy(top=105.0+i/100.0,pitches=span)
            check(v.highKey-v.lowKey+1<=64){"Extra pitch at ${v.top}/$span"}
        }
        for(k in 0..127){
            // Black keys are on the physical left (including just inside their tip).
            // At that same row the white face continues to the note grid on the right.
            check(railPitch(k,.25f,.1f)==k && railPitch(k,.75f,RailBlackEnd-.001f)==k)
            if(isBlack(k)){
                for(face in listOf(RailBlackEnd+.001f,.9f)){
                    check(railPitch(k,.25f,face)==k+1&&railPitch(k,.75f,face)==k-1)
                    check(!isBlack(railPitch(k,.25f,face))&&!isBlack(railPitch(k,.75f,face)))
                }
            }else check(railPitch(k,.5f,.9f)==k)
        }
        // Bounded grid line density at narrow/large screens and extreme overview zoom.
        for(width in listOf(320f,480f,920f))for(span in listOf(240.0,7680.0,100_000.0,20_000_000.0)){
            val step=adaptiveGridStep(480,120,span,width,11f)
            check(span/step<=width/11f+1){ "Too many grid lines at $width/$span" }
        }
        val messages=mutableListOf<Triple<Int,Int,Int>>()
        val decoder=MidiInputDecoder { m->messages+=Triple(m.status,m.d1,m.d2) }
        fun feed(vararg values:Int) {
            val bytes=values.map{it.toByte()}.toByteArray()
            decoder.feed(bytes,0,bytes.size,0L)
        }
        feed(0x91,60) // split packet
        feed(97,0xf8,64,35,60,0) // running status, realtime, note-on zero
        feed(0xb1,64,37,64,127) // exact CC64 partial values preserved
        feed(0xf0,1,2,0xf8,3,0xf7,61,55) // SysEx and following stray bytes
        feed(0x81,64,0)
        check(messages==listOf(Triple(0x91,60,97),Triple(0x91,64,35),Triple(0x91,60,0),
            Triple(0xb1,64,37),Triple(0xb1,64,127),Triple(0x81,64,0))) {messages}
        println("PASS: 64 visible rail keys through fractional pans, all 128 MIDI pitch/white-tail hit routes, editor focal zoom/pan anchors and limits, adaptive grid density (320/480/920px), tick/pitch/snap coordinates, all 128 GM names, fragmented MIDI input and exact CC64 values")
    }
}

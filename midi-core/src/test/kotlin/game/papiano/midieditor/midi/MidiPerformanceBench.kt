package game.papiano.midieditor.midi

import java.io.ByteArrayInputStream
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import kotlin.math.roundToInt
import kotlin.system.measureNanoTime

/** Synthetic editor workload; not a score or reconstruction of any existing music. */
object MidiPerformanceBench {
    @Volatile private var sink = 0L
    @JvmStatic fun main(args: Array<String>) {
        for (n in if(args.isEmpty()) listOf(10_000,50_000,100_000) else args.map { it.toInt() }) runSize(n)
    }
    fun fixture(n: Int): MidiProject {
        var id = 0L
        val tracks = (0 until 4).map { row ->
            val events = ArrayList<MidiEvent>()
            fun e(tick:Long,message:MidiMessage) { events.add(MidiEvent(tick,id++,message)) }
            val ch = if(row <= 1) 0 else row
            e(0,MidiMessage.Meta(0x03,listOf(65+row)))
            if(row==0) {
                e(0,MidiMessage.Meta(0x51,listOf(7,161,32)))
                e(0,MidiMessage.Meta(0x58,listOf(4,2,24,8)))
            }
            e(0,MidiMessage.Channel(0xc0 or ch, if(ch==0)0 else 41))
            repeat(n/4+if(row<n%4)1 else 0) { i ->
                val tick=i.toLong()*48 + row*3L
                val long=i%997==0
                val key=if(long)111 else 24+(i*17%80)
                val length=if(long)12_000L else 18L+(i%76)
                if(i%20==0) {
                    e(tick,MidiMessage.Channel(0xb0 or ch,64,(i/20*29)%128))
                    e(tick,MidiMessage.Channel(0xb0 or ch,7,(i/20*13)%128))
                }
                if(i%1000==0)e(tick,MidiMessage.Channel(0xe0 or ch,0,64+(i/1000)%32))
                e(tick,MidiMessage.Channel(0x90 or ch,key,1+i%127))
                e(tick+length,MidiMessage.Channel(0x80 or ch,key,i%128))
            }
            e(events.maxOf { it.tick },MidiMessage.Meta(0x2f,emptyList()))
            MidiTrack(row.toLong(),"Exercise ${row+1}",events.sortedBy{it.tick})
        }
        return MidiProject("Synthetic $n",480,tracks)
    }
    private fun scan(notes:List<MidiNote>,start:Long,end:Long,low:Int,high:Int):List<MidiNote> =
        notes.filter{it.key in low..high && it.startTick<end && it.endTick>start}
    private fun timings(label:String,iterations:Int,operation:(Int)->Unit) {
        repeat(12){operation(it)}
        val samples=LongArray(iterations){i->measureNanoTime{operation(i)}}.sorted()
        fun ms(v:Long)=String.format(java.util.Locale.ROOT,"%.3f",v/1e6)
        println("$label p50_ms=${ms(samples[iterations/2])} p95_ms=${ms(samples[((iterations-1)*.95).roundToInt()])}")
    }
    private fun runSize(n:Int) {
        val source=fixture(n)
        lateinit var bytes:ByteArray
        println("=== notes=$n events=${source.tracks.sumOf{it.events.size}} ===")
        println("initial_export_ms="+measureNanoTime{bytes=MidiCodec.write(source)}/1e6)
        lateinit var project:MidiProject
        println("import_ms="+measureNanoTime{project=MidiCodec.read(bytes)}/1e6)
        println("notes_warm_ms="+measureNanoTime{check(project.notes().size==n)}/1e6)
        val groups=project.notes().groupBy{it.trackId}
        val all=project.notes()
        println("index_warm_ms="+measureNanoTime{project.noteIndex;project.controlIndex;project.timeSignatureEvents();project.bpmAt(0)}/1e6)
        val end=project.durationTicks
        fun tick(i:Int)=((end*3/4+i*7919L) % maxOf(1,end-4800)).coerceAtLeast(0)
        val queries=120
        timings("roll_exact",queries){i->
            val a=tick(i)
            val matches=project.noteIndex.query(2L,a,a+4800,48,66)
            sink+=matches.size
        }
        timings("all_track_exact",queries){i->
            val a=tick(i)
            val matches=project.noteIndex.query(null,a,a+4800)
            sink+=matches.size
        }
        timings("full_dense_preview",48){_->
            sink+=project.noteIndex.preview(null,0,end+1,maxItems=1024).size
        }
        timings("channel_state_all",queries){i->sink+=project.channelStateAt(tick(i))[2].volume}
        timings("channel_state_single",queries){i->sink+=project.channelStateAt(2,tick(i)).volume}
        timings("tempo_conversion",queries){i->sink+=project.tickAtMicros(project.microsAtTick(tick(i)))}
        for(i in 0 until 20) {
            val a=tick(i)
            check(project.noteIndex.query(2L,a,a+4800,48,66)==scan(groups.getValue(2L),a,a+4800,48,66))
            check(project.noteIndex.query(null,a,a+4800)==scan(all,a,a+4800,0,127))
        }
        val editor=MidiEditor(project)
        val changed=groups.getValue(2L).last()
        println("single_edit_ms="+measureNanoTime{editor.updateNote(changed,velocity=if(changed.velocity==127)126 else changed.velocity+1)}/1e6)
        println("edited_revision_warm_ms="+measureNanoTime{editor.project.notes();editor.project.noteIndex;editor.project.controlIndex;editor.project.timeSignatureEvents()}/1e6)
        val edited=editor.project
        println("undo_redo_ms="+measureNanoTime{check(editor.undo());check(editor.project==project);check(editor.redo());check(editor.project==edited)}/1e6)
        lateinit var output:ByteArray
        println("edited_export_ms="+measureNanoTime{output=MidiCodec.write(edited)}/1e6)
        val parsed=MidiCodec.read(output)
        check(parsed.notes().size==n)
        fun signature(p:MidiProject)=p.tracks.map{t->t.events.sortedBy{it.tick}.map{it.tick to it.message}}
        check(signature(parsed)==signature(edited))
        val independent=MidiSystem.getSequence(ByteArrayInputStream(output))
        val expectedChannels=edited.timeline().count{it.event.message is MidiMessage.Channel}
        val independentChannels=independent.tracks.sumOf{t->(0 until t.size()).count{t.get(it).message is ShortMessage}}
        check(independentChannels==expectedChannels && independent.tracks.size==4)
        println("roundtrip=PASS exact_events=${edited.tracks.sumOf{it.events.size}} independent_channel_events=$independentChannels bytes=${output.size}")
    }
}

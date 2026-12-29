package game.papiano.midieditor.editor

import game.papiano.midieditor.midi.MidiNote
import kotlin.math.roundToInt

/** Walk only actual note starts crossed by this segment (including chords); never
 * edit the render sampler or synthesize events in a gap. Later passes win. */
internal class VelocityStroke(
    private val notes:List<MidiNote>,
    private val eligible:(MidiNote)->Boolean
){
    val values=linkedMapOf<Long,Int>()
    fun segment(a:Double,av:Int,b:Double,bv:Int){
        val left=minOf(a,b);val right=maxOf(a,b)
        var lo=0;var hi=notes.size
        while(lo<hi){val m=(lo+hi) ushr 1
            if(notes[m].startTick.toDouble()<left)lo=m+1 else hi=m
        }
        while(lo<notes.size){
            val n=notes[lo++];val tick=n.startTick.toDouble()
            if(tick>right)break
            if(eligible(n))values[n.onEventId]=if(a==b)bv.coerceIn(1,127) else
                (av+(bv-av)*((tick-a)/(b-a))).roundToInt().coerceIn(1,127)
        }
    }
}

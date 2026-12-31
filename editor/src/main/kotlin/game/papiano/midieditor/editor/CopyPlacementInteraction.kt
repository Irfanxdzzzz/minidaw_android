package game.papiano.midieditor.editor

import kotlin.math.ceil
import kotlin.math.floor

internal data class CopyTarget(val tick:Long,val key:Int)

/** Propose a real, grid-aligned destination, not a screen-only drawing offset. */
internal fun offsetCopyTarget(tick:Long,key:Int,duration:Long,pitchSpan:Int,grid:Long,offset:Long,
    visibleStart:Double,visibleEnd:Double,lowKey:Int,highKey:Int,allowPitch:Boolean):CopyTarget {
    val step=grid.coerceAtLeast(1L)
    val minTick=-offset
    val maxTick=(0x0fffffffL-offset-duration.coerceAtLeast(1L)).coerceAtLeast(minTick)
    val after=tick+duration.coerceAtLeast(step)
    val right=(ceil((after+offset).toDouble()/step).toLong()*step-offset).coerceAtLeast(minTick)
    val left=(floor((tick-duration.coerceAtLeast(step)+offset).toDouble()/step).toLong()*step-offset).coerceAtMost(maxTick)
    val up=key+pitchSpan+1
    val down=key-pitchSpan-1
    val spacedRight=if(right==after&&right+step<=maxTick&&right+step+duration<=visibleEnd)right+step else right
    if(spacedRight<=maxTick&&spacedRight>=visibleStart&&spacedRight+duration<=visibleEnd)return CopyTarget(spacedRight,key)
    if(allowPitch&&up+pitchSpan<=highKey&&up+pitchSpan<=127)return CopyTarget(tick,up)
    if(left>=minTick&&left>=visibleStart&&left+duration<=visibleEnd)return CopyTarget(left,key)
    if(allowPitch&&down>=lowKey&&down>=0)return CopyTarget(tick,down)
    if(right<=maxTick)return CopyTarget(right,key)
    if(left>=minTick)return CopyTarget(left,key)
    // At the extreme MIDI boundary, preserve a legal target and let validation
    // decide whether the requested duplication is possible.
    return CopyTarget(tick,key)
}

/** A large duplicate may start entirely outside the current viewport. Reveal its real
 * start without changing zoom; ordinary in-view copies leave the camera untouched. */
internal fun copyPreviewLeft(target:Long,left:Double,span:Double):Double =
    if(target>=left&&target<left+span)left else target-span*.20

internal enum class CopyDragMode { UNDECIDED, MOVE, PAN }
internal fun resolveCopyDrag(onGhost:Boolean,heldMillis:Long,longPressMillis:Long):CopyDragMode =
    if(onGhost||heldMillis>=longPressMillis)CopyDragMode.MOVE else CopyDragMode.PAN

/** Track pitch transitions only; horizontal movement and frame cadence do not retrigger. */
internal class MoveAudition(private val play:(Int)->Unit,private val stop:()->Unit) {
    private var pitch:Int?=null
    fun update(next:Int){if(pitch==next)return;if(pitch!=null)stop();pitch=next;play(next)}
    fun clear(){if(pitch!=null){pitch=null;stop()}}
}

/** A stopped editor's isolated move monitor. It never holds a live-input owner,
 * never exports MIDI, and does not leave an audition hanging under authored CC64. */
internal class StoppedMovePreview {
    private data class Voice(val channel:Int,val key:Int,val restorePedal:Int)
    private var voice:Voice?=null
    fun start(channel:Int,key:Int,velocity:Int,available:Boolean,
        prepare:(Int)->Int,noteOn:(Int,Int,Int)->Boolean,noteOff:(Int,Int)->Unit,pedal:(Int,Int)->Unit){
        stop(noteOff,pedal)
        if(!available)return
        val restore=prepare(channel) // configure the actual instrument with preview pedal off
        if(noteOn(channel,key,velocity))voice=Voice(channel,key,restore)
        else pedal(channel,restore)
    }
    fun stop(noteOff:(Int,Int)->Unit,pedal:(Int,Int)->Unit){
        val previous=voice?:return
        voice=null
        // Release before restoring authored pedal; never release another input's pitch.
        try{noteOff(previous.channel,previous.key)}finally{pedal(previous.channel,previous.restorePedal)}
    }
}

package game.papiano.midieditor.editor

import androidx.compose.ui.graphics.Color
import kotlin.math.ceil
import kotlin.math.floor

/** The viewport is for gestures/drawing; only background queries use this wider tick window.
 * Negative source ticks belong to moved clips and must not be truncated at the visible origin. */
internal fun previewTickRange(left:Long,end:Long,minTick:Long):LongRange {
    val tile=java.lang.Long.highestOneBit(((end-left)/8L).coerceAtLeast(1L))
    val first=Math.floorDiv(left,tile)*tile-tile
    val last=Math.floorDiv(end,tile)*tile+2*tile
    return first.coerceAtLeast(minTick)..last.coerceAtLeast(minTick)
}
internal data class PreviewWindow(val ticks:LongRange,val lowKey:Int,val highKey:Int)
internal fun previewWindow(v:RollViewport,pitches:Boolean)=PreviewWindow(
    previewTickRange(floor(v.left).toLong(),ceil(v.left+v.span).toLong(),-0x0fffffffL),
    if(pitches)(v.lowKey-2).coerceAtLeast(0) else 0,if(pitches)(v.highKey+2).coerceAtMost(127) else 127
)
internal fun solidTimelineInk(tint:Color,strength:Float)=Color(
    red=tint.red*strength,green=tint.green*strength,blue=tint.blue*strength,alpha=1f,colorSpace=tint.colorSpace)

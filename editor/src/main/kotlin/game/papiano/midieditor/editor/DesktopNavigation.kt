package game.papiano.midieditor.editor

import kotlin.math.abs
import kotlin.math.exp

/** Device-independent viewport commands. Deltas are expressed as viewport fractions,
 * not pixels, and do not touch the project, note selection, playhead, or MIDI input. */
internal data class DesktopMotion(
    val timePan:Double=0.0,val rowPan:Double=0.0,
    val timeZoom:Double=1.0,val rowZoom:Double=1.0
){
    val isEmpty get()=timePan==0.0&&rowPan==0.0&&timeZoom==1.0&&rowZoom==1.0
}

/** Shift swaps vertical wheel to time; Ctrl zooms around the actual wheel position.
 * On piano roll only, Ctrl+Shift zooms the pitch axis. Ordinary two-axis trackpad
 * scrolling pans both axes. Bound noisy or very large native wheel increments. */
internal fun desktopWheel(dx:Double,dy:Double,ctrl:Boolean,shift:Boolean,pitches:Boolean):DesktopMotion {
    if(!dx.isFinite()||!dy.isFinite())return DesktopMotion()
    val x=dx.coerceIn(-4.0,4.0)
    val y=dy.coerceIn(-4.0,4.0)
    val primary=if(abs(y)>=abs(x))y else x
    if(ctrl){
        val factor=exp(-primary*.18)
        return if(shift&&pitches)DesktopMotion(rowZoom=factor) else DesktopMotion(timeZoom=factor)
    }
    return if(shift)DesktopMotion(timePan=primary*.15)
        else DesktopMotion(timePan=x*.15,rowPan=y*.12)
}

/** Preserve project-time/pitch position under the pointer for a wheel zoom.
 * Pan by fractional amounts after zoom so tiny trackpad steps continue accumulating. */
internal fun desktopRollViewport(view:RollViewport,motion:DesktopMotion,x:Double,y:Double,
    ppq:Int,duration:Long,minimumLeft:Double):RollViewport {
    val ax=x.coerceIn(0.0,1.0);val ay=y.coerceIn(0.0,1.0)
    // Source workspaces may be positioned far beyond the audible clip. Match the
    // existing pinch's progressive navigation extent instead of jumping to its end.
    val reach=maxOf(duration,(view.left+view.span*3).toLong())
    val zoomed=view.transform(ax,ay,ax,ay,motion.timeZoom,motion.rowZoom,ppq,reach,minimumLeft)
    return zoomed.copy(left=zoomed.left+zoomed.span*motion.timePan,
        top=zoomed.top-zoomed.pitches*motion.rowPan).clamped(ppq,reach,minimumLeft)
}

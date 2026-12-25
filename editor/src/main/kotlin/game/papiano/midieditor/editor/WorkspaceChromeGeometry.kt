package game.papiano.midieditor.editor

/** Coordinates in dp; controls remain outside both the selected row and the ruler
 * whenever the measured workspace can accommodate them. */
internal fun workspaceMenuTop(height:Float,anchor:Float,clearance:Float,safeTop:Float,safeBottom:Float):Float {
    val top=(safeTop+34f).coerceAtMost((height-50f).coerceAtLeast(0f))
    val bottom=(height-safeBottom-50f).coerceAtLeast(top)
    val above=anchor-clearance-48f
    return (if(above>=top)above else anchor+clearance).coerceIn(top,bottom)
}

/** Use the initial measured lane share (not its preferred height) and the accumulated
 * physical pointer displacement. Passing near the bottom edge dismisses the lane. */
internal fun railVelocityShare(start:Float,upPixels:Float,stagePixels:Float):Float {
    val next=(start+upPixels/stagePixels.coerceAtLeast(1f)).coerceIn(0f,.95f)
    return if(next<.045f)0f else next
}

/** A seek must not resize the viewport; only explicit expansion and recording own transport height. */
internal fun showTransportChrome(expanded:Boolean,recording:Boolean):Boolean=expanded||recording

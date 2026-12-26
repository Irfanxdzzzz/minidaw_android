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


/** Density-independent workspace dimensions. Resolution by itself does not enlarge
 * controls; a wider measured window gives the track labels and inspector more room. */
internal fun usableWorkspaceDp(width:Float,leading:Float,trailing:Float):Float =
    (width-leading.coerceAtLeast(0f)-trailing.coerceAtLeast(0f)).coerceAtLeast(1f)

/** The base rail excludes the safe leading inset. Use the same function in
 * arrangement drawing/hit testing and the roll's viewport inheritance. */
internal fun arrangementRailDp(usable:Float,fontScale:Float):Float {
    val available=usable.coerceAtLeast(1f)
    val base=when{
        available>=1200f->176f
        available>=900f->148f
        available>=620f->126f
        else->102f
    }
    val scaled=base+if(available>=720f)((fontScale-1f)*24f).coerceIn(0f,24f)else 0f
    return minOf(scaled,(available*.42f).coerceAtLeast(48f),available)
}

internal fun arrangementRowDp(height:Float,fontScale:Float):Float {
    val baseline=when{height<140f->52f;height<250f->60f;else->76f}
    return maxOf(baseline,22f*fontScale.coerceIn(1f,2f)+16f)
}

/** Actual minimum width includes the rendered Back word, status handle, playback
 * buttons, tempo and optional roll minimize, with all 48dp controls preserved. */
internal fun transportNeedsScroll(usable:Float,backWidth:Float,songView:Boolean):Boolean =
    usable < maxOf(48f,backWidth)+48f+5f*48f+60f+(if(songView)0f else 48f)+12f

/** Inspector content fits the available window, preserving room for the actual
 * roll/grid. Insets are accounted for separately by the caller. */
internal fun inspectorContentDp(usable:Float,fontScale:Float):Float {
    val available=usable.coerceAtLeast(1f)
    val expanded=available>=840f
    val preferred=if(fontScale>1.3f)(available*.34f).coerceIn(168f,if(expanded)284f else 224f)
        else (available*.30f).coerceIn(152f,if(expanded)252f else 208f)
    val spaceForGrid=if(available>=360f)192f else 132f
    return minOf(preferred,(available-spaceForGrid).coerceAtLeast(48f),available)
}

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

/** Leave every transport action at least 48 dp wide. */
internal fun transportNeedsScroll(usable:Float,titleWidth:Float=84f):Boolean =
    usable < 7f*48f+60f+titleWidth

/** Inspector content fits the available window, preserving room for the actual
 * roll/grid. Insets are accounted for separately by the caller. */
internal fun inspectorContentDp(usable:Float,fontScale:Float):Float {
    val available=usable.coerceAtLeast(1f)
    val expanded=available>=840f
    val preferred=if(fontScale>1.3f)(available*.24f).coerceIn(160f,if(expanded)220f else 184f)
        else (available*.20f).coerceIn(144f,if(expanded)192f else 160f)
    val spaceForGrid=if(available>=360f)192f else 132f
    return minOf(preferred,(available-spaceForGrid).coerceAtLeast(48f),available)
}

/** The new clip action belongs beside the tapped cell, never on top of the ruler.
 * Clamp each axis independently to remain reachable by touch in small/RTL windows. */
internal fun besideCellMenu(x:Float,y:Float,minX:Float,maxX:Float,height:Float,safeTop:Float,safeBottom:Float):Pair<Float,Float> =
    (x+8f).coerceIn(minX,maxX.coerceAtLeast(minX)) to
        (y-24f).coerceIn(safeTop,(height-safeBottom-48f).coerceAtLeast(safeTop))

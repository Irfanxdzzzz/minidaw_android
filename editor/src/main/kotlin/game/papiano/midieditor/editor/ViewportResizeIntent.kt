package game.papiano.midieditor.editor

/**
 * A layout constraint is not a navigation command. Preserve the chosen time
 * interval and pitch scale while presenting a bounded projection of them to
 * the canvas. Restore the intent when space returns. If the user edits one
 * axis in the smaller viewport, record that axis only; a pan must not silently
 * replace a zoom, and a time gesture must not reset pitch scale.
 *
 * All access is on the workspace UI thread. The caller provides the same
 * domain/clip bounds used by its input handlers.
 */
internal class ViewportResizeIntent {
    private var projected:RollViewport?=null
    private var left=0.0
    private var span=1.0
    private var centerPitch=60.0
    private var rowsPerDp=1.0

    fun reset(){projected=null}

    fun fit(current:RollViewport,next:ZoomWindow,clamp:(RollViewport)->RollViewport):RollViewport {
        val previous=projected
        val center=current.top-current.pitches*.5
        if(previous==null || current.left!=previous.left)left=current.left
        if(previous==null || current.span!=previous.span)span=current.span
        if(previous==null || current.pitches!=previous.pitches){
            rowsPerDp=current.pitches/(current.window?.heightDp?:next.heightDp).coerceAtLeast(1f)
            centerPitch=center
        }else if(current.top!=previous.top){
            centerPitch=center
        }
        val rows=(rowsPerDp*next.heightDp).coerceIn(next.minPitches,next.maxPitches)
        val result=clamp(current.copy(left=left,span=span,top=centerPitch+rows*.5,pitches=rows,window=next))
        projected=result
        return result
    }
}

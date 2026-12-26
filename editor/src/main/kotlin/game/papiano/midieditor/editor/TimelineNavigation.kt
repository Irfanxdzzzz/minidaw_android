package game.papiano.midieditor.editor

import kotlin.math.abs

/** Latch the ruler's owner at DOWN. An offscreen playhead cannot capture a pan. */
internal fun touchesRulerPlayhead(downX: Float, headX: Float, gridLeft: Float, gridRight: Float, radius: Float): Boolean =
    headX in gridLeft..gridRight && abs(downX - headX) <= radius

/** Keep the initial grab in time through reversals; never move notes or the transport. */
internal fun rulerPanLeft(startLeft: Double, span: Double, gridWidth: Float, downX: Float, currentX: Float): Double =
    startLeft - (currentX - downX).toDouble() * span / gridWidth.coerceAtLeast(1f)

/** Compare physical window positions, not the moving canvas' local pixels.
 * Exact clip/track/revision and generation ownership are checked by the caller. */
internal fun isWindowDoubleTap(firstX:Float,firstY:Float,nextX:Float,nextY:Float,
    elapsed:Long,timeout:Long,radius:Float):Boolean {
    val dx=nextX-firstX;val dy=nextY-firstY
    return elapsed in 0L..timeout && radius>=0f && dx.isFinite()&&dy.isFinite()&&
        dx*dx+dy*dy<=radius*radius
}

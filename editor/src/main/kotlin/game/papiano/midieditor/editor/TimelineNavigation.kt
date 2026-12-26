package game.papiano.midieditor.editor

import kotlin.math.abs

/** Latch the ruler's owner at DOWN. An offscreen playhead cannot capture a pan. */
internal fun touchesRulerPlayhead(downX: Float, headX: Float, gridLeft: Float, gridRight: Float, radius: Float): Boolean =
    headX in gridLeft..gridRight && abs(downX - headX) <= radius

/** Keep the initial grab in time through reversals; never move notes or the transport. */
internal fun rulerPanLeft(startLeft: Double, span: Double, gridWidth: Float, downX: Float, currentX: Float): Double =
    startLeft - (currentX - downX).toDouble() * span / gridWidth.coerceAtLeast(1f)

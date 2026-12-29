package game.papiano.midieditor.editor

import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.unit.dp
import androidx.compose.ui.node.invalidateDraw
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Feedback follows the actual press lifecycle. No platform ripple, elevation or
 * colored rectangle survives release/cancel, and focus is a separate semantic state. */
object DawPress : IndicationNodeFactory {
    override fun equals(other: Any?) = other === this
    override fun hashCode() = 0xDA70
    override fun create(interactionSource: InteractionSource): DelegatableNode = PressNode(interactionSource)
}

private class PressNode(private val source:InteractionSource) : Modifier.Node(), DrawModifierNode {
    private val presses=mutableSetOf<PressInteraction.Press>()
    override fun onAttach(){
        coroutineScope.launch {
            source.interactions.collect { event ->
                val changed=when(event){
                    is PressInteraction.Press -> presses.add(event)
                    is PressInteraction.Release -> presses.remove(event.press)
                    is PressInteraction.Cancel -> presses.remove(event.press)
                    else -> false
                }
                if(changed)invalidateDraw()
            }
        }
    }
    override fun onDetach(){presses.clear()}
    override fun ContentDrawScope.draw(){
        // Scale foreground only, not the target, hit-test bounds or surrounding layout.
        if(presses.isEmpty())drawContent() else scale(1f-minOf(.04f,2.dp.toPx()/size.maxDimension.coerceAtLeast(1f))){this@draw.drawContent()}
    }
}

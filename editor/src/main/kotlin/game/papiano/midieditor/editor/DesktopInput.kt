package game.papiano.midieditor.editor

import androidx.compose.foundation.focusable
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

/** Non-layout-changing focus indication for keyboard, remote, and switch access.
 * Place before the existing clickable/focusable modifier; touch remains unchanged. */
@Composable fun Modifier.dawFocusOutline():Modifier {
    val mode=androidx.compose.ui.platform.LocalInputModeManager.current
    var focused by remember{mutableStateOf(false)}
    return onFocusChanged{focused=it.isFocused}.drawWithContent{
        drawContent()
        if(focused && mode.inputMode==androidx.compose.ui.input.InputMode.Keyboard){
            val stroke=2.dp.toPx()
            if(size.width>stroke&&size.height>stroke)drawRoundRect(
                color=Color.White,topLeft=Offset(stroke*.5f,stroke*.5f),
                size=Size(size.width-stroke,size.height-stroke),cornerRadius=CornerRadius(4.dp.toPx()),
                style=Stroke(stroke))
        }
    }
}

internal data class WheelAnchor(val point:Offset,val size:IntSize)

/** Scoped physical pointer navigation only. Never synthesize a tap/seek and do
 * not consume during a pressed note/pedal drag. Keep touch gesture recognizers intact. */
@Composable internal fun Modifier.dawWheel(pitches:Boolean,onMotion:(DesktopMotion,WheelAnchor)->Boolean):Modifier {
    val motion by rememberUpdatedState(onMotion)
    return pointerInput(pitches){
        awaitPointerEventScope {
            while(true){
                val event=awaitPointerEvent()
                if(event.type==PointerEventType.Scroll&&event.changes.none{it.pressed}){
                    val c=event.changes.firstOrNull{!it.isConsumed}?:continue
                    val m=desktopWheel(c.scrollDelta.x.toDouble(),c.scrollDelta.y.toDouble(),
                        event.keyboardModifiers.isCtrlPressed,event.keyboardModifiers.isShiftPressed,pitches)
                    if(!m.isEmpty&&motion(m,WheelAnchor(c.position,size)))c.consume()
                }
            }
        }
    }
}

/** Focused canvas commands only. Bare arrows/Tab remain normal focus traversal;
 * Ctrl+arrows pan/zoom time and Shift+up/down pan vertically. Ctrl+Shift+up/down
 * zoom pitch. Enter/remote Select runs the existing accessible canvas action.
 * Text fields and dialog windows never share this focus node. */
@Composable internal fun Modifier.dawCanvasKeys(pitches:Boolean,enabled:Boolean,onMotion:(DesktopMotion)->Unit,
                                                onActivate:()->Unit):Modifier {
    val motion by rememberUpdatedState(onMotion);val activate by rememberUpdatedState(onActivate)
    val available by rememberUpdatedState(enabled)
    val focus=remember{FocusRequester()}
    return dawFocusOutline().focusRequester(focus).onKeyEvent{event->
        if(!available)return@onKeyEvent false
        if(event.key==Key.Enter||event.key==Key.DirectionCenter){
            if(event.type==KeyEventType.KeyUp)activate()
            true
        }else{
            val m=when{
                event.isCtrlPressed&&event.key==Key.DirectionLeft->DesktopMotion(timePan=-.15)
                event.isCtrlPressed&&event.key==Key.DirectionRight->DesktopMotion(timePan=.15)
                event.isCtrlPressed&&event.key==Key.DirectionUp->if(event.isShiftPressed&&pitches)DesktopMotion(rowZoom=1.2)else DesktopMotion(timeZoom=1.2)
                event.isCtrlPressed&&event.key==Key.DirectionDown->if(event.isShiftPressed&&pitches)DesktopMotion(rowZoom=1/1.2)else DesktopMotion(timeZoom=1/1.2)
                event.isShiftPressed&&event.key==Key.DirectionUp->DesktopMotion(rowPan=-.12)
                event.isShiftPressed&&event.key==Key.DirectionDown->DesktopMotion(rowPan=.12)
                else->null
            }
            if(m!=null&&event.type==KeyEventType.KeyDown)motion(m)
            m!=null
        }
    }.focusable(enabled).pointerInput(Unit){
        awaitPointerEventScope{
            while(true){
                val event=awaitPointerEvent()
                if(available&&event.type==PointerEventType.Press&&event.changes.any{it.type==PointerType.Mouse})focus.requestFocus()
            }
        }
    }
}

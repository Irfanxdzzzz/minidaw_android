package game.papiano.midieditor.editor

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.sp
import kotlin.math.floor

@Composable
internal fun KeyboardPad(
    modifier: Modifier,
    baseKey:Int,
    fixedVelocity:Int?,
    onDown:(Int,Int)->Unit,
    onUp:(Int)->Unit,
    activeColor:Color=trackColor(0)
) {
    val down by rememberUpdatedState(onDown)
    val up by rememberUpdatedState(onUp)
    val velocity by rememberUpdatedState(fixedVelocity)
    val white = remember(baseKey){ (baseKey..(baseKey+23).coerceAtMost(127)).filterNot(::isBlack) }
    val black = remember(white){white.dropLast(1).mapIndexedNotNull { index,key -> if(isBlack(key+1)) index to key+1 else null }}
    val pressed=remember{mutableStateMapOf<PointerId,Int>()}
    val den=LocalDensity.current
    val paint=remember(den){Paint(Paint.ANTI_ALIAS_FLAG).apply{textSize=with(den){10.sp.toPx()}}}
    Canvas(modifier.background(SurfaceDark).semantics{contentDescription="Live piano keyboard. Use Play note for accessible input."}
        .pointerInput(baseKey) {
            fun keyAt(p:Offset):Int? {
                if(p.x<0 || p.x>=size.width || p.y<0 || p.y>=size.height)return null
                val w=size.width.toFloat()/white.size
                if(p.y<size.height*.6f) {
                    val match=black.firstOrNull{(i,_) -> p.x>=(i+1)*w-w*.28f && p.x<=(i+1)*w+w*.28f}
                    if(match!=null)return match.second
                }
                return white[floor(p.x/w).toInt().coerceIn(white.indices)]
            }
            fun vel(p:Offset,key:Int):Int = velocity ?: (32 + (p.y/(if(isBlack(key))size.height*.6f else size.height.toFloat())).coerceIn(0f,1f)*95).toInt()
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed=false)
                try {
                    // Include first-down position from the pass already received.
                    var event=currentEvent
                    do {
                        event.changes.forEach { change ->
                            val next=if(change.pressed)keyAt(change.position) else null
                            val old=pressed[change.id]
                            if(old!=next) {
                                if(old!=null) {
                                    pressed.remove(change.id)
                                    if(old !in pressed.values) up(old)
                                }
                                if(next!=null) {
                                    if(next !in pressed.values) down(next,vel(change.position,next))
                                    pressed[change.id]=next
                                }
                            }
                            change.consume()
                        }
                        if(event.changes.none{it.pressed})break
                        event=awaitPointerEvent()
                    } while(true)
                } finally {
                    pressed.values.toSet().forEach{up(it)}
                    pressed.clear()
                }
            }
        }
    ){
        val w=size.width/white.size
        white.forEachIndexed{i,key->
            val col=if(key in pressed.values)activeColor else Color(0xFFE4E6E8)
            drawRect(col,Offset(i*w,0f),Size(w-1,size.height))
            drawRect(Color(0xFF1F2021),Offset(i*w,0f),Size(w,size.height),style=Stroke(1f))
            if(key.mod(12)==0) {
                paint.color=android.graphics.Color.DKGRAY
                drawContext.canvas.nativeCanvas.drawText(midiKeyName(key),i*w+3,size.height-6,paint)
            }
        }
        black.forEach{(i,key)->
            val x=(i+1)*w-w*.28f
            drawRect(if(key in pressed.values)activeColor else Color(0xFF17191C),Offset(x,0f),Size(w*.56f,size.height*.6f))
            drawRect(Color(0xFF0A0B0C),Offset(x,0f),Size(w*.56f,size.height*.6f),style=Stroke(2f))
        }
    }
}

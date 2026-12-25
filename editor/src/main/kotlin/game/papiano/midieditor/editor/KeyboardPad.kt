package game.papiano.midieditor.editor

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.floor

/** Lightweight editor keyboard. Papiano's verified KeyboardPainter separates body and active
 * passes, caches placement, and renders held keys in the note's own color. This original 2D
 * implementation applies the same rendering/interaction principles without its GLES/3D mesh. */
@Composable
internal fun KeyboardPad(
    modifier:Modifier,baseKey:Int,fixedVelocity:Int?,
    onDown:(Int,Int)->Unit,onUp:(Int)->Unit,activeColor:Color=trackColor(0)
){
    val down by rememberUpdatedState(onDown);val up by rememberUpdatedState(onUp)
    val velocity by rememberUpdatedState(fixedVelocity)
    val white=remember(baseKey){(baseKey..(baseKey+23).coerceAtMost(127)).filterNot(::isBlack)}
    val black=remember(white){white.dropLast(1).mapIndexedNotNull{i,key->if(isBlack(key+1))i to key+1 else null}}
    val counts=remember{IntArray(128)}
    val revision=remember{mutableIntStateOf(0)}
    val den=LocalDensity.current
    val label=remember(den){Paint(Paint.ANTI_ALIAS_FLAG).apply{textSize=with(den){10.sp.toPx()};color=0xFF414141.toInt()}}
    val ivory=Color(0xFFE6E5E2);val front=Color(0xFFB9B8B5);val darkFace=Color(0xFF141414)
    val seam=with(den){.8.dp.toPx()}
    Box(modifier.background(SurfaceDark).semantics{contentDescription="Live piano keyboard. Use Play note for accessible input."}
        .pointerInput(baseKey){
            val pointers=mutableMapOf<PointerId,Int>()
            fun keyAt(p:Offset):Int?{
                if(p.x<0||p.x>=size.width||p.y<0||p.y>=size.height||white.isEmpty())return null
                val w=size.width.toFloat()/white.size
                if(p.y<size.height*.62f){
                    val match=black.firstOrNull{(i,_)->p.x>=(i+1)*w-w*.28f&&p.x<=(i+1)*w+w*.28f}
                    if(match!=null)return match.second
                }
                return white[floor(p.x/w).toInt().coerceIn(white.indices)]
            }
            fun vel(p:Offset,key:Int):Int=velocity?:(32+(p.y/(if(isBlack(key))size.height*.62f else size.height.toFloat())).coerceIn(0f,1f)*95).toInt()
            fun release(key:Int){
                if(counts[key]>0){counts[key]--;if(counts[key]==0)up(key);revision.intValue++}
            }
            fun press(key:Int,p:Offset){
                if(counts[key]==0)down(key,vel(p,key));counts[key]++;revision.intValue++
            }
            awaitEachGesture{
                awaitFirstDown(requireUnconsumed=false)
                try{
                    var event=currentEvent
                    do{
                        event.changes.forEach{change->
                            val next=if(change.pressed)keyAt(change.position)else null
                            val old=pointers[change.id]
                            if(old!=next){
                                if(old!=null){pointers.remove(change.id);release(old)}
                                if(next!=null){pointers[change.id]=next;press(next,change.position)}
                            }
                            change.consume()
                        }
                        if(event.changes.none{it.pressed})break
                        event=awaitPointerEvent()
                    }while(true)
                }finally{
                    pointers.values.forEach(::release);pointers.clear()
                }
            }
        }
    ){
        // Body is completely independent from press state: no full keyboard redraw on glissando.
        Canvas(Modifier.matchParentSize().graphicsLayer()){
            val w=size.width/white.size.coerceAtLeast(1)
            val lip=(size.height*.055f).coerceAtLeast(1f)
            white.forEachIndexed{i,key->
                val x=i*w
                drawRect(ivory,Offset(x,0f),Size((w-seam).coerceAtLeast(0f),size.height-lip))
                drawRect(front,Offset(x,size.height-lip),Size((w-seam).coerceAtLeast(0f),lip))
                if(key%12==0&&w>label.textSize*2)
                    drawContext.canvas.nativeCanvas.drawText(midiKeyName(key),x+3,size.height-lip-4,label)
            }
        }
        Canvas(Modifier.matchParentSize().graphicsLayer()){
            revision.intValue
            val w=size.width/white.size.coerceAtLeast(1)
            val lip=size.height*.035f
            white.forEachIndexed{i,key->
                if(counts[key]>0){
                    val x=i*w
                    drawRect(activeColor,Offset(x,0f),Size((w-seam).coerceAtLeast(0f),size.height-lip))
                    drawRect(activeColor.copy(alpha=.70f),Offset(x,size.height-lip),Size((w-seam).coerceAtLeast(0f),lip))
                }
            }
        }
        // Black keys and their subtle geometric shadows remain above active white keys.
        Canvas(Modifier.matchParentSize().graphicsLayer()){
            val w=size.width/white.size.coerceAtLeast(1)
            val h=size.height*.62f
            val shadow=with(den){1.6.dp.toPx()}
            black.forEach{(i,_)->
                val x=(i+1)*w-w*.28f;val bw=w*.56f
                drawRect(Color.Black.copy(alpha=.22f),Offset(x-shadow*.35f,shadow),Size(bw+shadow,h))
                drawRect(Color(0xFF080808),Offset(x,0f),Size(bw,h))
                drawRect(darkFace,Offset(x+seam,0f),Size((bw-seam*2).coerceAtLeast(0f),h*.88f))
                drawRect(Color(0xFF333333),Offset(x,h*.88f),Size(bw,h*.12f))
            }
        }
        Canvas(Modifier.matchParentSize().graphicsLayer()){
            revision.intValue
            val w=size.width/white.size.coerceAtLeast(1);val h=size.height*.62f
            black.forEach{(i,key)->if(counts[key]>0){
                val x=(i+1)*w-w*.28f;val bw=w*.56f
                drawRect(activeColor,Offset(x,0f),Size(bw,h*.93f))
                drawRect(activeColor.copy(alpha=.65f),Offset(x,h*.93f),Size(bw,h*.07f))
            }}
        }
    }
}

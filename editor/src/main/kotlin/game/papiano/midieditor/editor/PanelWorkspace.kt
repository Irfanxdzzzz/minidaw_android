package game.papiano.midieditor.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.min

/** Allocate all visible panes in one pass. One pane cannot consume space reserved for another or for editing. */
internal data class PaneHeights(val piano:Float,val velocity:Float,val sustain:Float)
internal fun allocatePanes(available:Float, piano:Float, velocity:Float, sustain:Float):PaneHeights {
    val h=available.coerceAtLeast(0f)
    val shares=listOf(piano,velocity,sustain)
    val count=shares.count{it>0}
    if(count==0 || h==0f)return PaneHeights(0f,0f,0f)
    val cap=(h-min(h*.52f,maxOf(74f,h*.33f))).coerceAtLeast(0f)
    val floor=min(42f,cap/count)
    val preferred=shares.map{if(it<=0f)0f else (h*it).coerceIn(floor,maxOf(floor,240f))}
    val excess=(preferred.sum()-floor*count).coerceAtLeast(0f)
    val scale=if(excess<=0f)1f else ((cap-floor*count)/excess).coerceIn(0f,1f)
    fun height(i:Int)=if(shares[i]<=0f)0f else floor+(preferred[i]-floor)*scale
    return PaneHeights(height(0),height(1),height(2))
}

/** The gutter belongs to the lane, not the chart. Tap for commands, drag up/down to resize. */
@Composable internal fun PaneGrip(label:String,description:String,modifier:Modifier,rangeDp:Float,
                                  onResize:(Float)->Unit,onOpen:()->Unit) {
    val density=LocalDensity.current
    val adjust by rememberUpdatedState(onResize);val activate by rememberUpdatedState(onOpen)
    val range by rememberUpdatedState(rangeDp.coerceAtLeast(1f))
    Box(modifier.background(Panel).semantics {
        role=Role.Button;contentDescription=description
        onClick(label="Open options"){activate();true}
        customActions=listOf(CustomAccessibilityAction("Make panel taller"){adjust(.08f);true},
            CustomAccessibilityAction("Make panel shorter"){adjust(-.08f);true})
    }.pointerInput(description,density) {
        awaitEachGesture {
            var pointer=awaitFirstDown();val id=pointer.id;val start=pointer.position
            var dragging=false
            do {
                val ev=awaitPointerEvent()
                if(ev.changes.any{it.id!=id && it.pressed})break
                pointer=ev.changes.firstOrNull{it.id==id}?:break
                if(!dragging && abs(pointer.position.y-start.y)>viewConfiguration.touchSlop)dragging=true
                if(dragging){
                    val delta=pointer.previousPosition.y-pointer.position.y
                    if(delta!=0f)adjust(delta/(range*density.density))
                    pointer.consume()
                }
                // Moving the control during resize changes local coordinates. Use Android's
                // historical pointer delta rather than accumulating local position drift.
                if(!pointer.pressed && !dragging && (pointer.position-start).getDistance()<=viewConfiguration.touchSlop)activate()
            }while(pointer.pressed)
        }
    },contentAlignment=Alignment.Center){
        Column(horizontalAlignment=Alignment.CenterHorizontally){
            Box(Modifier.width(15.dp).height(2.dp).background(TextMuted,RoundedCornerShape(1.dp)))
            BasicText(label,Modifier.padding(top=2.dp),style=TextStyle(color=Color.White,fontSize=10.sp),maxLines=1,overflow=TextOverflow.Ellipsis)
        }
    }
}

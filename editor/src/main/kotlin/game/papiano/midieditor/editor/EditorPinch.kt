package game.papiano.midieditor.editor

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp

/** One camera for the two painted surfaces. Observe at their common ancestor before
 * either single-finger editor acts; a second contact cancels the draft, and the
 * remaining finger cannot paint/add a note when its partner lifts. The rail remains
 * available for playable multitouch keys and the independent resize handle. */
@Composable
internal fun editorPinch(camera:MutableState<RollViewport>,track:Long,clip:Long?,ppq:Int,offset:Long,
    gutter:Float,ruler:Float,velocityHeight:Float,onBegin:()->Unit,onEnd:()->Unit):Modifier {
    val begin by rememberUpdatedState(onBegin)
    val end by rememberUpdatedState(onEnd)
    return Modifier.pointerInput(camera,track,clip,ppq,offset,gutter,ruler,velocityHeight){
        val minGap=6.dp.toPx()
        awaitEachGesture {
            var owned=false
            var blocked=false
            var firstId:PointerId?=null
            var secondId:PointerId?=null
            var axis=RollPinchAxis.BOTH
            var timeOnly=false
            var oldA=Offset.Zero
            var oldB=Offset.Zero
            try{
                do {
                    val event=awaitPointerEvent(PointerEventPass.Initial)
                    val pressed=event.changes.filter{it.pressed}
                    if(!owned&&!blocked){
                        if(pressed.any{it.position.x<gutter})blocked=true
                        if(!blocked&&pressed.size==2){
                            owned=true
                            val a=pressed[0];val b=pressed[1]
                            firstId=a.id;secondId=b.id;oldA=a.position;oldB=b.position
                            val rollBottom=size.height-velocityHeight
                            timeOnly=velocityHeight>0f&&(oldA.y>=rollBottom||oldB.y>=rollBottom)
                            val vector=oldB-oldA
                            axis=rollPinchAxis(vector.x,vector.y)
                            begin()
                        }
                    }
                    if(owned){
                        val a=pressed.firstOrNull{it.id==firstId}?.position
                        val b=pressed.firstOrNull{it.id==secondId}?.position
                        // Do not silently switch to a different pair if a finger is replaced.
                        if(a!=null&&b!=null){
                            if(a!=oldA||b!=oldB){
                                val previous=(oldA+oldB)*.5f;val current=(a+b)*.5f
                                val before=oldB-oldA;val after=b-a
                                val width=(size.width-gutter).coerceAtLeast(1f)
                                val height=(size.height-velocityHeight-ruler).coerceAtLeast(1f)
                                fun x(px:Float)=((px-gutter)/width).toDouble().coerceIn(0.0,1.0)
                                fun y(px:Float)=if(timeOnly).5 else ((px-ruler)/height).toDouble().coerceIn(0.0,1.0)
                                val zx=when{timeOnly->pinchAxisRatio(before.getDistance(),after.getDistance(),minGap)
                                    axis==RollPinchAxis.PITCH->1.0;else->pinchAxisRatio(before.x,after.x,minGap)}
                                val zy=if(timeOnly||axis==RollPinchAxis.TIME)1.0 else pinchAxisRatio(before.y,after.y,minGap)
                                camera.value=camera.value.sourceTransform(x(previous.x),y(previous.y),x(current.x),y(current.y),zx,zy,ppq,offset)
                            }
                            oldA=a;oldB=b
                        }
                        event.changes.forEach{it.consume()}
                    }
                }while(pressed.isNotEmpty())
            }finally{if(owned)end()}
        }
    }
}

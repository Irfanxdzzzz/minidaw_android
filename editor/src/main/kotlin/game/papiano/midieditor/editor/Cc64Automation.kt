package game.papiano.midieditor.editor

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.safeGestures
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import game.papiano.midieditor.midi.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.max
import kotlin.math.ceil

private data class AutomationPoint(val tick:Long,val value:Int,val real:CcPoint?)
private data class AutomationSample(val revision:MidiControlIndex,val publication:Long,val viewport:RollViewport,val points:List<AutomationPoint>,val startValue:Int)
private data class AutomationDrag(val original:CcPoint?,val tick:Long,val value:Int)
private data class PendingAutomationEdit(val drag:AutomationDrag,val committedPublication:Long?=null)

/** True channel-wide CC64 editor. Handles represent raw MIDI points; CC121 resets are
 * displayed as a step but are not fake/editable CC64 events. */
@Composable internal fun Cc64Automation(
    modifier:Modifier,index:MidiControlIndex,publication:Long,channel:Int,viewport:MutableState<RollViewport>,
    ppq:Int,duration:Long,grid:Long,meters:List<Meter>,color:Color,selected:CcPoint?,
    editable:Boolean,cursor:()->Long,onSeek:(Long)->Unit,onSelect:(CcPoint?)->Unit,
    onEdit:(CcPoint?,Long,Int,(Boolean,Long)->Unit)->Unit,onViewportChanged:()->Unit,
    timeBounds:LongRange?=null,isPointEditable:(Long)->Boolean={true},
    timelineOffset:Long=0L,initialValue:((Long)->Int)?=null,displayOnly:Boolean=false
){
    val den=LocalDensity.current;val direction=LocalLayoutDirection.current
    val safe=WindowInsets.displayCutout.union(WindowInsets.safeGestures)
    val safeLeft=safe.getLeft(den,direction).toFloat()
    val gutter=with(den){48.dp.toPx()}+safeLeft
    val ruler=WindowInsets.displayCutout.getTop(den)+with(den){maxOf(28.dp.toPx(),10.sp.toPx()*1.45f+6.dp.toPx())};val inset=with(den){8.dp.toPx()}
    val label=remember(den){Paint(Paint.ANTI_ALIAS_FLAG).apply{textSize=with(den){10.sp.toPx()}}}
    val sample=remember(channel){mutableStateOf<AutomationSample?>(null)}
    val draft=remember(channel){mutableStateOf<AutomationDrag?>(null)}
    val pending=remember(channel){mutableStateOf<PendingAutomationEdit?>(null)}
    val onChoose by rememberUpdatedState(onSelect);val commit by rememberUpdatedState(onEdit)
    val seek by rememberUpdatedState(onSeek);val navigate by rememberUpdatedState(onViewportChanged)
    val canEdit by rememberUpdatedState(editable);val tickProvider by rememberUpdatedState(cursor)
    val currentIndex by rememberUpdatedState(index)
    val currentPublication by rememberUpdatedState(publication)
    val currentDuration by rememberUpdatedState(duration)
    val allowPoint by rememberUpdatedState(isPointEditable)
    val startValueAt by rememberUpdatedState(initialValue)
    val minimumLeft=if(timeBounds!=null)-timelineOffset.toDouble() else 0.0
    fun bounded(v:RollViewport)=boundClipViewport(v,timeBounds,timelineOffset,ppq,duration)
    LaunchedEffect(index,publication,channel,timeBounds,displayOnly){

        snapshotFlow{viewport.value}.conflate().collectLatest{v->
            val next=withContext(Dispatchers.Default){
                val points=index.query(channel,64,v.startTick,v.endTick).filter{(displayOnly||allowPoint(it.trackId)) && (timeBounds==null || it.event.tick in timeBounds.first until timeBounds.last)}.map{e->
                    val m=e.event.message as MidiMessage.Channel
                    AutomationPoint(e.event.tick,m.data2,if(displayOnly)null else CcPoint(e.trackId,e.event.id,e.event.tick,m.data2))
                }
                val resets=index.query(channel,121,v.startTick,v.endTick).map{AutomationPoint(it.event.tick,index.valueAt(channel,64,it.event.tick),null)}
                val merged=(points+resets).sortedBy{it.tick}
                val step=((merged.size+1499)/1500).coerceAtLeast(1)
                val bounded=if(step==1)merged else merged.filterIndexed{i,_->i%step==0||i==merged.lastIndex}
                AutomationSample(index,publication,v,bounded,startValueAt?.invoke(v.startTick)?:index.valueAt(channel,64,v.startTick))
            }
            if(currentIndex===index&&currentPublication==publication&&v==viewport.value){
                sample.value=next
                // A sample for the preceding edit must not clear a newer optimistic point.
                if(pending.value?.committedPublication?.let{it<=publication}==true)pending.value=null
            }
        }
    }
    fun snap(t:Long)=projectGridSource(t,grid,timelineOffset).let{v->timeBounds?.let{v.coerceIn(it.first,it.last-1)}?:v}
    Box(modifier.background(SurfaceDark).semantics{
        contentDescription=if(displayOnly)"Sustain Pedal CC64 automation. Playback view of channel pedal." else "Sustain Pedal CC64 automation. Tap to add or select a point. Drag a point in time and value. Two fingers zoom; use Editing tools for exact values."
        editorViewport=EditorViewportEvidence(viewport.value.left,viewport.value.span,gutter,ruler,timelineOffset)
        if(timeBounds!=null)stateDescription="Project ticks ${timeBounds.first+timelineOffset} to ${timeBounds.last+timelineOffset}, end exclusive"
    }.dawWheel(pitches=false){motion,anchor->
        if(draft.value!=null||pending.value!=null)false else{
            val time=motion.copy(timePan=motion.timePan+motion.rowPan,rowPan=0.0)
            val x=((anchor.point.x-gutter)/(anchor.size.width-gutter).coerceAtLeast(1f)).toDouble()
            viewport.value=bounded(desktopRollViewport(viewport.value,time,x,.5,ppq,duration,minimumLeft));navigate();true
        }
    }.pointerInput(channel,ppq,grid,gutter,ruler,inset,timeBounds,timelineOffset){
        awaitEachGesture{
            val down=awaitFirstDown();val origin=down.position
            val initial=viewport.value
            val authoritative=currentIndex
            val gestureDuration=currentDuration
            val width=(size.width-gutter).coerceAtLeast(1f)
            val h=(size.height-ruler-2*inset).coerceAtLeast(1f)
            fun rawTick(x:Float)=initial.left+(x-gutter)/width*initial.span
            fun tick(x:Float)=rawTick(x).roundToLong().coerceAtLeast(0L)
            fun inside(x:Float)=timeBounds?.let{rawTick(x)>=it.first&&rawTick(x)<it.last}?:true
            fun y(v:Int)=ruler+inset+h*(1f-v/127f)
            fun x(t:Long)=gutter+((t-initial.left)/initial.span*width).toFloat()
            fun value(y:Float)=((1f-(y-ruler-inset)/h)*127f).roundToInt().coerceIn(0,127)
            val radius=with(den){22.dp.toPx()}
            val targetTick=tick(origin.x)
            val tolerance=max(targetTick-tick(origin.x-radius),tick(origin.x+radius)-targetTick)
            val hit=if(origin.y>=ruler && origin.x>=gutter && canEdit&&inside(origin.x)){
                val drawn=sample.value?.takeIf{it.revision===authoritative&&it.viewport==initial}?.points
                    ?.asSequence()?.filter{it.real!=null}
                    ?.map{it.real!! to (Offset(x(it.tick),y(it.value))-origin).getDistance()}
                    ?.filter{it.second<=radius}?.minByOrNull{it.second}
                val exact=authoritative.nearestController(channel,64,targetTick,tolerance)?.takeIf{allowPoint(it.trackId) && (timeBounds==null || it.event.tick in timeBounds.first until timeBounds.last)}?.let{e->
                    val m=e.event.message as MidiMessage.Channel
                    CcPoint(e.trackId,e.event.id,e.event.tick,m.data2)
                }?.let{p->p to (Offset(x(p.tick),y(p.value))-origin).getDistance()}?.takeIf{it.second<=radius}
                listOfNotNull(drawn,exact).minByOrNull{it.second}?.first
            }else null
            var last=down;var moved=false;var transformed=false;var pair:List<Offset>?=null
            var cancelled=false;var navigationStarted=false
            val rulerTap=origin.x>=gutter&&origin.y<ruler&&inside(origin.x)
            val gestureSeek=rulerTap&&touchesRulerPlayhead(origin.x,x(tickProvider()),gutter,size.width.toFloat(),18.dp.toPx())
            try {
                while(last.pressed||pair!=null){
                    val event=awaitPointerEvent();val fingers=event.changes.filter{it.pressed}
                    if(fingers.size>=2){
                        val now=fingers.take(2).map{it.position};val before=pair;pair=now;transformed=true;draft.value=null
                        if(before!=null){
                            val v=viewport.value
                            val p=(before[0].x+before[1].x)/2;val c=(now[0].x+now[1].x)/2
                            val oldDist=abs(before[1].x-before[0].x)
                            val factor=if(oldDist>=24f)(abs(now[1].x-now[0].x)/oldDist).toDouble().coerceIn(.7,1.45)else 1.0
                            fun fx(px:Float)=((px-gutter)/width).toDouble().coerceIn(0.0,1.0)
                            viewport.value=bounded(v.transform(fx(p),.5,fx(c),.5,factor,1.0,ppq,gestureDuration,minimumLeft))
                        }
                        event.changes.forEach{it.consume()};continue
                    }
                    if(transformed){pair=null;if(fingers.isEmpty())break;last=fingers.first();last.consume();continue}
                    val change=event.changes.firstOrNull{it.id==down.id}
                    if(change==null||change.isConsumed){cancelled=true;break}
                    last=change
                    if((change.position-origin).getDistance()>viewConfiguration.touchSlop)moved=true
                    if(moved&&hit!=null&&canEdit){
                        val raw=(hit.tick+(rawTick(change.position.x)-rawTick(origin.x)).roundToLong()).coerceAtLeast(0)
                        val boundedTick=timeBounds?.let{raw.coerceIn(it.first,it.last-1)}?:raw
                        draft.value=AutomationDrag(hit,boundedTick,value(change.position.y))
                    }else if(moved&&!gestureSeek&&origin.x>=gutter){
                        if(!navigationStarted){navigate();navigationStarted=true}
                        val nextLeft=rulerPanLeft(initial.left,initial.span,width,origin.x,change.position.x)
                        viewport.value=bounded(initial.copy(left=nextLeft))
                    }
                    change.consume()
                }
                if(!cancelled&&!transformed){
                    val d=draft.value
                    fun submit(next:AutomationDrag){
                        val optimistic=PendingAutomationEdit(next)
                        pending.value=optimistic;onChoose(null)
                        commit(next.original,next.tick,next.value){ok,committedPublication->
                            if(pending.value===optimistic){
                                pending.value=if(!ok || sample.value?.publication?.let{it>=committedPublication}==true)null
                                else optimistic.copy(committedPublication=committedPublication)
                            }
                        }
                    }
                    when{
                        gestureSeek||rulerTap&&!moved->{
                            val next=snap(tick(if(moved)last.position.x else origin.x))
                            seek(timeBounds?.let{next.coerceIn(it.first,it.last-1)}?:next)
                        }
                        d!=null&&canEdit->{
                            val originPoint=d.original
                            val snappedTick=if(originPoint!=null)(originPoint.tick+MidiFrame.snapDelta(d.tick-originPoint.tick,grid)).coerceAtLeast(0)else d.tick
                            val target=timeBounds?.let{snappedTick.coerceIn(it.first,it.last-1)}?:snappedTick
                            submit(d.copy(tick=target))
                        }
                        hit!=null&&!moved->onChoose(hit)
                        // The render sample deliberately trails edits. Hit-testing above used
                        // the authoritative controller index; a valid blank tap must never
                        // disappear just because the asynchronous preview is catching up.
                        !moved&&canEdit&&origin.x>=gutter&&origin.y>=ruler&&inside(origin.x)->{
                            submit(AutomationDrag(null,snap(tick(origin.x)),value(origin.y)))
                        }
                    }
                }
                if(transformed&&!navigationStarted)navigate()
            }finally{
                if(cancelled&&navigationStarted&&!transformed)viewport.value=initial
                draft.value=null
            }
        }
    }){
        Canvas(Modifier.matchParentSize().graphicsLayer()){
            val v=viewport.value;val w=(size.width-gutter).coerceAtLeast(1f)
            val h=(size.height-ruler-2*inset).coerceAtLeast(1f)
            fun x(t:Long)=gutter+((t-v.left)/v.span*w).toFloat()
            fun y(value:Int)=ruler+inset+h*(1f-value/127f)
            drawRect(Panel,Offset.Zero,Size(gutter,size.height));drawRect(Panel,Offset.Zero,Size(size.width,ruler))
            label.color=android.graphics.Color.LTGRAY
            var previousLabel=Float.NEGATIVE_INFINITY
            for(level in listOf(127,96,64,32,0)){
                val yy=y(level)
                if(yy<=size.height)drawLine(Line,Offset(gutter,yy),Offset(size.width,yy),1f)
                val lower=ruler+label.textSize;val upper=size.height-1
                if(lower<=upper){
                    val baseline=(yy+label.textSize*.4f).coerceIn(lower,upper)
                    if(baseline>=previousLabel+label.textSize){drawContext.canvas.nativeCanvas.drawText(level.toString(),safeLeft+4f,baseline,label);previousLabel=baseline}
                }
            }
            val marks=arrangementGrid(meters,v.projectStart(timelineOffset),v.projectEnd(timelineOffset),w,with(den){48.dp.toPx()},
                labelWidth={label.measureText(it.toString())},labelInset=4f,labelGap=8f,labelStart=0f,labelEnd=w)
            for(mark in marks){
                val px=x(mark.tick-timelineOffset)
                if(px>=gutter&&px<=size.width){
                    drawLine(if(mark.strong)TextMuted else Line,Offset(px,ruler),Offset(px,size.height),1f)
                    mark.bar?.let{drawContext.canvas.nativeCanvas.drawText(it.toString(),px+4f,ruler-7.dp.toPx()-label.descent(),label)}
                }
            }
            val data=sample.value
            clipRect(gutter,ruler,size.width,size.height){
                val transient=draft.value?:pending.value?.drag
                val hidden=transient?.original?.id
                var lastX=gutter
                // Preserve the previous coherent trace until the new sample is ready.
                var prior=data?.startValue?:0
                val strength=with(den){1.6.dp.toPx()}
                fun render(tick:Long,value:Int,real:CcPoint?,preview:Boolean){
                    val xx=x(tick)
                    if(xx<gutter){prior=value;return}
                    if(xx>size.width)return
                    drawLine(color,Offset(lastX,y(prior)),Offset(xx,y(prior)),strength)
                    drawLine(color,Offset(xx,y(prior)),Offset(xx,y(value)),strength)
                    if(real!=null||preview)drawCircle(if(preview||real?.id==selected?.id&&selected!=null)Color.White else color,
                        with(den){4.dp.toPx()},Offset(xx,y(value)))
                    lastX=xx;prior=value
                }
                var inserted=transient==null
                for(point in data?.points.orEmpty()){
                    if(!inserted&&transient!=null&&transient.tick<=point.tick){
                        render(transient.tick,transient.value,null,true);inserted=true
                    }
                    if(hidden==null||point.real?.id!=hidden)render(point.tick,point.value,point.real,false)
                }
                if(!inserted&&transient!=null)render(transient.tick,transient.value,null,true)
                drawLine(color,Offset(lastX,y(prior)),Offset(size.width,y(prior)),strength)
                if(timeBounds!=null){
                    val l=x(timeBounds.first).coerceIn(gutter,size.width);val r=x(timeBounds.last).coerceIn(gutter,size.width)
                    if(l>gutter)drawRect(Color.Black.copy(alpha=.68f),Offset(gutter,ruler),Size(l-gutter,size.height-ruler))
                    if(r<size.width)drawRect(Color.Black.copy(alpha=.68f),Offset(r,ruler),Size(size.width-r,size.height-ruler))
                }
            }
        }
        Canvas(Modifier.matchParentSize().graphicsLayer()){
            val v=viewport.value;val px=gutter+((tickProvider()-v.left)/v.span*(size.width-gutter)).toFloat()
            if(px in gutter..size.width)timelineCursor(px,ruler)
        }
    }
}

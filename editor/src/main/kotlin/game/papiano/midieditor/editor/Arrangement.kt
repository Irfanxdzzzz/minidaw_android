package game.papiano.midieditor.editor

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import game.papiano.midieditor.midi.MidiFrame
import game.papiano.midieditor.midi.MidiNote
import game.papiano.midieditor.midi.MidiProject
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/** Context is a real MIDI target (not a fabricated clip or audio waveform). */
internal data class ArrangementContext(
    val trackId: Long,
    val tick: Long,
    val selection: Set<Long>,
    val targetX: Float,
    val targetY: Float
)

/** Display-only blocks group nearby events. The project keeps its original tracks/channels. */
private data class MidiPreviewBlock(
    val start: Long, val end: Long, val notes: List<MidiNote>
) {
    val noteIds: Set<Long> by lazy { notes.mapTo(linkedSetOf()) { it.onEventId } }
}

private fun previewBlocks(notes: List<MidiNote>, ppq: Int): List<MidiPreviewBlock> {
    if (notes.isEmpty()) return emptyList()
    val result = mutableListOf<MidiPreviewBlock>()
    var block = mutableListOf<MidiNote>()
    var start = 0L
    var end = 0L
    val gap = ppq.toLong() * 4
    for (note in notes.sortedBy { it.startTick }) {
        // Break a visual block only after four quarter notes of silence; this does not edit MIDI data.
        if (block.isNotEmpty() && note.startTick >= end && note.startTick-end >= gap) {
            result.add(MidiPreviewBlock(start, end, block))
            block = mutableListOf()
        }
        if (block.isEmpty()) { start=note.startTick; end=start }
        block.add(note)
        end=max(end,note.endTick)
    }
    if (block.isNotEmpty()) result.add(MidiPreviewBlock(start,end,block))
    return result
}

private data class ArrangementGeometry(
    val width: Float, val height: Float, val left: Long, val ticks: Long,
    val row: Float, val scroll: Float, val trackCount: Int
) {
    val scale = width.coerceAtLeast(1f).toDouble()/ticks.coerceAtLeast(1L).toDouble()
    val right: Long get() = safeAdd(left,ticks)
    fun x(tick:Long):Float = ((tick.toDouble()-left.toDouble())*scale).toFloat()
    fun tickAt(x:Float):Long = safeAdd(left,(x.coerceIn(0f,width)/scale).roundToLong()).coerceAtLeast(0)
    fun rowAt(y:Float):Int? = floor((y+scroll)/row.coerceAtLeast(1f)).toInt().takeIf { it in 0 until trackCount }
    fun clampedRow(y:Float):Int = floor((y.coerceIn(0f,height)+scroll)/row.coerceAtLeast(1f)).toInt().coerceIn(0,(trackCount-1).coerceAtLeast(0))
    fun y(index:Int):Float = index*row-scroll
}

private fun safeAdd(a:Long,b:Long):Long = if(b>0 && a>Long.MAX_VALUE-b) Long.MAX_VALUE else a+b

private data class VisiblePreview(val block:MidiPreviewBlock,val notes:List<MidiNote>)
private data class GridMark(val tick:Long,val bar:Long?,val strong:Boolean)
private data class Meter(val start:Long,val beat:Long,val bar:Long,val firstBar:Long)

/** Real time signature changes affect the ruler; very dense minor ticks are omitted visually. */
private fun arrangementGrid(model:MidiProject,left:Long,right:Long,width:Float,labelSpacing:Float):List<GridMark> {
    if (right<=left || width<=0) return emptyList()
    val meters=mutableListOf(Meter(0L,model.ppq.toLong(),model.ppq.toLong()*4,1))
    for (event in model.timeSignatureEvents()) {
        val denominator=event.denominator ?: continue
        if (denominator<=0 || event.numerator<=0) continue
        val beat=(model.ppq.toLong()*4/denominator).coerceAtLeast(1L)
        val bar=beat*event.numerator
        if (event.tick==meters.last().start) {
            val previous=meters.removeAt(meters.lastIndex)
            meters.add(Meter(event.tick,beat,bar,previous.firstBar))
        } else {
            val previous=meters.last()
            val span=event.tick-previous.start
            val bars=span/previous.bar+(if(span%previous.bar==0L) 0 else 1)
            meters.add(Meter(event.tick,beat,bar,safeAdd(previous.firstBar,bars)))
        }
    }
    val pxPerTick=width.toDouble()/(right-left).toDouble()
    val marks=mutableListOf<GridMark>()
    for ((index,meter) in meters.withIndex()) {
        val segmentEnd=meters.getOrNull(index+1)?.start ?: Long.MAX_VALUE
        if (segmentEnd<=left || meter.start>right) continue
        val first=max(left,meter.start)
        val last=min(right,if (segmentEnd==Long.MAX_VALUE) segmentEnd else segmentEnd-1)
        val barSpacing=meter.bar*pxPerTick
        val labelEvery=ceil(labelSpacing/barSpacing.coerceAtLeast(.001)).toLong().coerceAtLeast(1L)
        val showBeats=meter.beat*pxPerTick>=7f
        val step=if(showBeats) meter.beat else (meter.bar*ceil(11.0/barSpacing.coerceAtLeast(.001)).toLong().coerceAtLeast(1L)).coerceAtLeast(meter.bar)
        val offset=first-meter.start
        var tick=safeAdd(meter.start,(offset/step)*step)
        if (tick<first) tick=safeAdd(tick,step)
        while (tick<=last && marks.size<700) {
            val relative=tick-meter.start
            val isBar=relative%meter.bar==0L
            val ordinal=relative/meter.bar
            marks.add(GridMark(tick,if(isBar && ordinal%labelEvery==0L) safeAdd(meter.firstBar,ordinal) else null,isBar))
            if (tick>Long.MAX_VALUE-step) break
            tick+=step
        }
    }
    return marks
}

/** A frame lives in MIDI coordinates, so panning/zooming cannot silently move the selection. */
private data class TrackFrame(
    val startTick: Long, val endTick: Long,
    val firstTrack:Long, val lastTrack:Long,
    val ids:Set<Long>
)
private data class GestureFrame(val from:Offset,val to:Offset) {
    val rect get()=Rect(min(from.x,to.x),min(from.y,to.y),max(from.x,to.x),max(from.y,to.y))
}
private data class TapRecord(val position:Offset,val row:Int,val tick:Long,val upTime:Long)
private data class ArrangementInput(
    val model:MidiProject,val selected:Set<Long>,val trackId:Long,
    val leftTick:Long,val visibleTicks:Long,val selectionMode:Boolean,val canPaste:Boolean,
    val blocks:Map<Long,List<MidiPreviewBlock>>,val notes:List<MidiNote>
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ArrangementScreen(
    model:MidiProject,
    trackId:Long,
    selected:Set<Long>,
    leftTick:Long,
    visibleTicks:Long,
    playhead:Long,
    selectionMode:Boolean,
    onSelectTrack:(Long)->Unit,
    onOpenTrack:(Long)->Unit,
    onSelectNotes:(Set<Long>)->Unit,
    onContext:(ArrangementContext)->Unit,
    onSeek:(Long)->Unit,
    onPan:(Long)->Unit,
    onZoom:(Int)->Unit,
    onAddTrack:()->Unit,
    canPaste:Boolean,
    modifier:Modifier=Modifier,
    onOpenTrackAt:(Long,Long)->Unit={id,_->onOpenTrack(id)}
) {
    val notes=remember(model){model.notes()}
    val byTrack=remember(notes){notes.groupBy{it.trackId}}
    val blocks=remember(byTrack,model.ppq){byTrack.mapValues{previewBlocks(it.value,model.ppq)}}
    val visibleBlocks=remember(blocks,leftTick,visibleTicks) {
        val right=safeAdd(leftTick.coerceAtLeast(0),visibleTicks.coerceAtLeast(1))
        blocks.mapValues{(_,list)->list.filter{it.end>=leftTick && it.start<=right}.map{block->
            VisiblePreview(block,block.notes.filter{it.endTick>=leftTick && it.startTick<=right})
        }}
    }
    val keyRanges=remember(byTrack) {
        byTrack.mapValues{(_,list)->
            val low=list.minOfOrNull{it.key}?:48
            val high=list.maxOfOrNull{it.key}?:72
            val band=(high-low+1).coerceAtLeast(12)
            (low-(band-(high-low+1))/2) to band
        }
    }
    val input by rememberUpdatedState(ArrangementInput(model,selected,trackId,leftTick.coerceAtLeast(0),visibleTicks.coerceAtLeast(1),selectionMode,canPaste,blocks,notes))
    val choose by rememberUpdatedState(onSelectTrack)
    val open by rememberUpdatedState(onOpenTrack)
    val openAt by rememberUpdatedState(onOpenTrackAt)
    val select by rememberUpdatedState(onSelectNotes)
    val context by rememberUpdatedState(onContext)
    val seek by rememberUpdatedState(onSeek)
    val pan by rememberUpdatedState(onPan)
    val zoom by rememberUpdatedState(onZoom)
    val addTrack by rememberUpdatedState(onAddTrack)

    val density=LocalDensity.current
    val direction=LocalLayoutDirection.current
    val cutout=WindowInsets.displayCutout
    val gestures=WindowInsets.safeGestures
    val leadingInsetPx=if(direction==LayoutDirection.Ltr) {
        max(cutout.getLeft(density,direction),gestures.getLeft(density,direction))
    } else {
        max(cutout.getRight(density,direction),gestures.getRight(density,direction))
    }
    val leadingInset=with(density){leadingInsetPx.toDp()}
    val topInsetPx=max(cutout.getTop(density),gestures.getTop(density))
    val topInset=with(density){topInsetPx.toDp()}
    val scroll=rememberScrollState()
    var liveFrame by remember{mutableStateOf<GestureFrame?>(null)}
    var fixedFrame by remember{mutableStateOf<TrackFrame?>(null)}
    // Edits (including snap) invalidate the frame; selection-only updates keep the frame in place.
    LaunchedEffect(model) { fixedFrame=null }
    LaunchedEffect(selected) {
        if(fixedFrame?.ids!=selected) fixedFrame=null
    }

    BoxWithConstraints(modifier.fillMaxSize().background(SurfaceDark)) {
        val railWidth=(if(maxWidth<620.dp) 102.dp else 126.dp)+leadingInset
        val rowHeight=if(maxHeight<250.dp) 60.dp else 76.dp
        val rulerHeight=30.dp+topInset
        val railPx=with(density){railWidth.toPx()}
        val rowPx=with(density){rowHeight.toPx()}
        val rulerPx=with(density){rulerHeight.toPx()}
        val fullWidth=with(density){maxWidth.toPx()}.coerceAtLeast(1f)
        val fullHeight=with(density){maxHeight.toPx()}.coerceAtLeast(1f)
        val labelSpacingPx=with(density){38.dp.toPx()}
        val marks=remember(model,leftTick,visibleTicks,fullWidth,railPx,labelSpacingPx) {
            arrangementGrid(model,leftTick.coerceAtLeast(0),safeAdd(leftTick.coerceAtLeast(0),visibleTicks.coerceAtLeast(1)),(fullWidth-railPx).coerceAtLeast(1f),labelSpacingPx)
        }
        val paint=remember(density){Paint(Paint.ANTI_ALIAS_FLAG).apply{textSize=with(density){10.sp.toPx()};color=android.graphics.Color.LTGRAY}}
        val anchor = { id:Long,tick:Long,set:Set<Long>,p:Offset ->
            ArrangementContext(id,tick,set,((p.x+if(direction==LayoutDirection.Ltr)railPx else 0f)/fullWidth).coerceIn(0f,1f),((p.y+rulerPx)/fullHeight).coerceIn(0f,1f))
        }
        val tapDistance=with(density){36.dp.toPx()}
        val railAnchor=if(direction==LayoutDirection.Ltr)railPx/fullWidth else (fullWidth-railPx)/fullWidth

        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().height(rulerHeight).background(Panel), verticalAlignment=Alignment.CenterVertically) {
                Box(Modifier.width(railWidth).fillMaxHeight().padding(start=leadingInset+12.dp,end=12.dp,top=topInset), contentAlignment=Alignment.CenterStart) {
                    Text("TRACKS", fontSize=10.sp, fontWeight=FontWeight.Medium,color=TextMuted)
                }
                // Ruler seeks directly, independently of track editing.
                Canvas(
                    Modifier.weight(1f).fillMaxHeight()
                        .semantics { contentDescription="Timeline ruler. Tap to seek." }
                        .pointerInput(topInsetPx) {
                            detectTapGestures { p ->
                                if(p.y>=topInsetPx){
                                    val now=input
                                    val g=ArrangementGeometry(size.width.toFloat(),size.height.toFloat(),now.leftTick,now.visibleTicks,1f,0f,0)
                                    seek(g.tickAt(p.x))
                                }
                            }
                        }.pointerInput(topInsetPx) {
                            detectDragGestures { change,_ ->
                                if(change.position.y>=topInsetPx){
                                    change.consume()
                                    val now=input
                                    val g=ArrangementGeometry(size.width.toFloat(),size.height.toFloat(),now.leftTick,now.visibleTicks,1f,0f,0)
                                    seek(g.tickAt(change.position.x))
                                }
                            }
                        }
                ) {
                    val g=ArrangementGeometry(size.width,size.height,leftTick,visibleTicks,1f,0f,model.tracks.size)
                    drawLine(Line,Offset.Zero,Offset(0f,size.height),1.dp.toPx())
                    drawLine(Line,Offset(0f,size.height-1f),Offset(size.width,size.height-1f),1f)
                    for(mark in marks) {
                        val x=g.x(mark.tick).coerceIn(0f,size.width)
                        val markHeight=if(mark.strong)7.dp.toPx() else 4.dp.toPx()
                        drawLine(if(mark.strong)TextMuted else Line,Offset(x,size.height-markHeight),Offset(x,size.height),1f)
                        if(mark.bar!=null) drawContext.canvas.nativeCanvas.drawText(mark.bar.toString(),x+4.dp.toPx(),topInsetPx+13.dp.toPx(),paint)
                    }
                    if(playhead in g.left..g.right) {
                        val x=g.x(playhead)
                        drawRect(Color.White,Offset((x-2.dp.toPx()).coerceAtLeast(0f),0f),Size(4.dp.toPx(),size.height))
                    }
                }
            }

            Row(Modifier.weight(1f).fillMaxWidth()) {
                // Separate track gutter: identity and context only, no exposed mixer or channel controls.
                Column(
                    Modifier.width(railWidth).fillMaxHeight().background(Panel).verticalScroll(scroll)
                ) {
                    model.tracks.forEachIndexed { index, track ->
                        val isChosen=track.id==trackId
                        val trackTitle=track.name.ifBlank{"Track ${index+1}"}
                        val rowColor=trackColor(index)
                        val showTrackContext={
                            fixedFrame=null
                            choose(track.id)
                            select(emptySet())
                            val y=(rulerPx+index*rowPx-scroll.value+rowPx*.5f)/fullHeight
                            context(ArrangementContext(track.id,leftTick,emptySet(),railAnchor.coerceIn(0f,1f),y.coerceIn(0f,1f)))
                        }
                        Box(
                            Modifier.fillMaxWidth().height(rowHeight)
                                .background(if(isChosen)Color(0xFF1B1B1D) else Panel)
                                .combinedClickable(
                                    role=Role.Button,
                                    onClickLabel="Track options",
                                    onLongClickLabel="Track options",
                                    onClick=showTrackContext,
                                    onLongClick=showTrackContext,
                                    onDoubleClick={fixedFrame=null;choose(track.id);open(track.id)}
                                ).semantics {
                                    contentDescription="Track ${index+1}: $trackTitle"
                                    this.selected=isChosen
                                    stateDescription=if(isChosen)"Selected" else "Not selected"
                                    customActions=listOf(
                                        CustomAccessibilityAction("Open piano roll") {
                                            fixedFrame=null;choose(track.id);open(track.id);true
                                        },
                                        CustomAccessibilityAction("Select all track notes") {
                                            val ids=byTrack[track.id].orEmpty().mapTo(linkedSetOf()){it.onEventId}
                                            fixedFrame=null;choose(track.id);select(ids)
                                            val y=(rulerPx+index*rowPx-scroll.value+rowPx*.5f)/fullHeight
                                            context(ArrangementContext(track.id,leftTick,ids,railAnchor.coerceIn(0f,1f),y.coerceIn(0f,1f)));true
                                        }
                                    )
                                }
                        ) {
                            Canvas(Modifier.matchParentSize()) {
                                if(isChosen) {
                                    val x=if(direction==LayoutDirection.Ltr)leadingInsetPx.toFloat() else size.width-leadingInsetPx-3.dp.toPx()
                                    drawRect(rowColor,Offset(x,0f),Size(3.dp.toPx(),size.height))
                                }
                                drawLine(Line,Offset(0f,size.height-1f),Offset(size.width,size.height-1f),1f)
                            }
                            Row(Modifier.fillMaxSize().padding(start=leadingInset+11.dp,end=8.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                ArrangementInstrumentIcon(rowColor,Modifier.size(20.dp))
                                Text(trackTitle, color=if(isChosen)Color.White else Color(0xFFD3D3D5),fontSize=12.sp, fontWeight=if(isChosen)FontWeight.SemiBold else FontWeight.Normal,maxLines=2,overflow=TextOverflow.Ellipsis)
                            }
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth().height(52.dp).clickable(role=Role.Button,onClickLabel="Add track",onClick={addTrack()}).padding(start=leadingInset+12.dp,end=12.dp),
                        verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(8.dp)
                    ) {
                        Canvas(Modifier.size(20.dp)) {
                            val c=size.width/2f
                            drawLine(Color.White,Offset(c,3.dp.toPx()),Offset(c,size.height-3.dp.toPx()),1.8.dp.toPx())
                            drawLine(Color.White,Offset(3.dp.toPx(),c),Offset(size.width-3.dp.toPx(),c),1.8.dp.toPx())
                        }
                        Text("Add track",fontSize=12.sp,color=Color.White,maxLines=1)
                    }
                }

                Box(Modifier.weight(1f).fillMaxHeight().background(SurfaceDark)) {
                    // Main track surface: one viewport with virtualized rows and actual note projections.
                    Canvas(
                        Modifier.fillMaxSize()
                            .semantics {
                                contentDescription="MIDI arrangement. Double tap a track to edit. Hold and drag a selection frame."
                                customActions=listOf(
                                    CustomAccessibilityAction("Zoom timeline in"){zoom(-1);true},
                                    CustomAccessibilityAction("Zoom timeline out"){zoom(1);true},
                                    CustomAccessibilityAction("Open selected track"){open(trackId);true},
                                    CustomAccessibilityAction("Selected track options"){
                                        val ids=selected
                                        context(ArrangementContext(trackId,leftTick,ids,.5f,.5f));true
                                    }
                                )
                            }
                            .pointerInput(rowPx,railPx,fullWidth,fullHeight) {
                                coroutineScope {
                                    var pending:Job?=null
                                    var previousTap:TapRecord?=null

                                    awaitEachGesture {
                                        val down=awaitFirstDown(requireUnconsumed=false)
                                        val now=input
                                        val g=ArrangementGeometry(size.width.toFloat(),size.height.toFloat(),now.leftTick,now.visibleTicks,rowPx,scroll.value.toFloat(),now.model.tracks.size)
                                        val from=down.position
                                        val rowIndex=g.rowAt(from.y)
                                        val lastTap=previousTap
                                        val doubleCandidate=lastTap!=null && rowIndex!=null && lastTap.row==rowIndex &&
                                            down.uptimeMillis-lastTap.upTime<=viewConfiguration.doubleTapTimeoutMillis &&
                                            (lastTap.position-from).getDistance()<=tapDistance
                                        pending?.cancel();pending=null;previousTap=null
                                        var last=down
                                        var moved=false
                                        var released=false
                                        var pinching=false
                                        var zoomAccum=1f

                                        fun showContextAt(p:Offset) {
                                            if(input.model!==now.model)return
                                            val i=g.rowAt(p.y) ?: return
                                            val id=now.model.tracks[i].id
                                            val tick=g.tickAt(p.x)
                                            val block=now.blocks[id].orEmpty().firstOrNull {
                                                tick in it.start..it.end || abs(g.x(it.start)-p.x)<=3.dp.toPx()
                                            }
                                            val ids=block?.noteIds ?: emptySet()
                                            fixedFrame=null
                                            choose(id)
                                            select(ids)
                                            context(anchor(id,tick,ids,p))
                                        }

                                        val quick=withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                            while(!released && !moved && !pinching) {
                                                val event=awaitPointerEvent()
                                                if(event.changes.count{it.pressed}>1) {pinching=true;break}
                                                val c=event.changes.firstOrNull{it.id==down.id}?:break
                                                last=c
                                                if(!c.pressed)released=true
                                                if((c.position-from).getDistance()>viewConfiguration.touchSlop)moved=true
                                            }
                                            true
                                        }
                                        if(released && !moved) {
                                            if(rowIndex!=null) {
                                                if(doubleCandidate) {
                                                    val id=now.model.tracks[rowIndex].id
                                                    fixedFrame=null
                                                    choose(id)
                                                    openAt(id,g.tickAt(from.x))
                                                } else {
                                                    val record=TapRecord(from,rowIndex,g.tickAt(from.x),last.uptimeMillis)
                                                    previousTap=record
                                                    pending=launch {
                                                        delay(viewConfiguration.doubleTapTimeoutMillis)
                                                        if(previousTap==record) {
                                                            previousTap=null
                                                            showContextAt(record.position)
                                                        }
                                                    }
                                                }
                                            }
                                            return@awaitEachGesture
                                        }
                                        val held=quick==null
                                        val selecting=!pinching && rowIndex!=null && (held || now.selectionMode)
                                        var end=last.position
                                        var previous=from
                                        var panRemainder=0.0
                                        val horizontal=abs(end.x-from.x)>=abs(end.y-from.y)
                                        if(selecting) {
                                            fixedFrame=null
                                            liveFrame=GestureFrame(from,end)
                                        }
                                        try {
                                            while(last.pressed || pinching) {
                                                val event=awaitPointerEvent()
                                                val pressed=event.changes.count{it.pressed}
                                                if(pressed>1) {
                                                    pinching=true
                                                    liveFrame=null
                                                    zoomAccum*=event.calculateZoom()
                                                    if(zoomAccum>1.20f){zoom(-1);zoomAccum=1f}
                                                    else if(zoomAccum<.83f){zoom(1);zoomAccum=1f}
                                                    event.changes.forEach{it.consume()}
                                                    continue
                                                }
                                                if(pinching) {
                                                    if(pressed==0)break
                                                    event.changes.forEach{it.consume()}
                                                    continue
                                                }
                                                val c=event.changes.firstOrNull{it.id==down.id}?:break
                                                last=c
                                                end=c.position
                                                if((end-from).getDistance()>viewConfiguration.touchSlop)moved=true
                                                if(selecting) liveFrame=GestureFrame(from,end)
                                                else if(moved) {
                                                    val delta=end-previous
                                                    if(horizontal) {
                                                        panRemainder-=delta.x/g.scale
                                                        val whole=panRemainder.roundToLong()
                                                        if(whole!=0L){pan(whole);panRemainder-=whole}
                                                    } else scroll.dispatchRawDelta(-delta.y)
                                                }
                                                previous=end
                                                c.consume()
                                            }
                                            if(!pinching && selecting && rowIndex!=null) {
                                                if(moved) {
                                                    val rowA=min(rowIndex,g.clampedRow(end.y))
                                                    val rowB=max(rowIndex,g.clampedRow(end.y))
                                                    val tracks=now.model.tracks.subList(rowA,rowB+1)
                                                    val start=min(g.tickAt(from.x),g.tickAt(end.x))
                                                    val finish=max(g.tickAt(from.x),g.tickAt(end.x))
                                                    // Give a vertical-only drag a one-tick time width.
                                                    val rightTick=if(finish==start)safeAdd(finish,1) else finish
                                                    val ids=MidiFrame.select(now.notes,start,rightTick,trackIds=tracks.mapTo(linkedSetOf()){it.id})
                                                    val firstId=tracks.first().id
                                                    choose(firstId)
                                                    select(ids)
                                                    fixedFrame=if(ids.isNotEmpty())TrackFrame(start,rightTick,firstId,tracks.last().id,ids)else null
                                                    context(anchor(firstId,start,ids,end))
                                                } else if(held) showContextAt(from)
                                            }
                                        } finally {liveFrame=null}
                                    }
                                }
                            }
                    ) {
                        val g=ArrangementGeometry(size.width,size.height,leftTick,visibleTicks,rowPx,scroll.value.toFloat(),model.tracks.size)
                        if(g.width<=0 || g.height<=0)return@Canvas
                        val first=floor(g.scroll/g.row).toInt().coerceIn(0,model.tracks.lastIndex)
                        val last=min(model.tracks.lastIndex,ceil((g.scroll+g.height)/g.row).toInt())
                        for(i in first..last) {
                            val y=g.y(i)
                            val track=model.tracks[i]
                            drawRect(if(track.id==trackId)Color(0xFF101012)else Color(0xFF09090A),Offset(0f,y),Size(g.width,g.row))
                        }
                        // A quiet grid extends beneath tracks; no decorative cards or generated assets.
                        for(mark in marks) {
                            val x=g.x(mark.tick)
                            drawLine(if(mark.strong)Color(0xFF29292C)else Color(0xFF171719),Offset(x,0f),Offset(x,g.height),if(mark.strong)1.dp.toPx()else 1f)
                        }
                        for(i in first..last) {
                            val y=g.y(i)
                            drawLine(Line,Offset(0f,y+g.row-1f),Offset(g.width,y+g.row-1f),1f)
                            val t=model.tracks[i]
                            val tint=trackColor(i)
                            val (minKey,band)=keyRanges[t.id]?: (48 to 25)
                            val top=y+8.dp.toPx()
                            val bottom=y+g.row-8.dp.toPx()
                            val pitchHeight=((bottom-top-5.dp.toPx())/band).coerceAtLeast(.75f)
                            for(preview in visibleBlocks[t.id].orEmpty()) {
                                val block=preview.block
                                val rawX=g.x(block.start)
                                val rawRight=max(rawX+3.dp.toPx(),g.x(block.end))
                                val left=rawX.coerceAtLeast(0f)
                                val right=rawRight.coerceAtMost(g.width)
                                if(right<=left)continue
                                val allSelected=selected.size>=block.notes.size && selected.containsAll(block.noteIds)
                                val rectSize=Size(right-left,(bottom-top).coerceAtLeast(1f))
                                drawRoundRect(tint.copy(alpha=if(allSelected).35f else .22f),Offset(left,top),rectSize,CornerRadius(3.dp.toPx()))
                                clipRect(left,top,right,bottom) {
                                    // Preserve actual note timing/pitch; no fake waveform on empty tracks.
                                    for(n in preview.notes) {
                                        val nx=g.x(n.startTick).coerceAtLeast(left)
                                        val ne=max(g.x(n.endTick),g.x(n.startTick)+1.1.dp.toPx()).coerceAtMost(right)
                                        if(ne<=nx)continue
                                        val ny=(bottom-3.dp.toPx()-(n.key-minKey+1)*pitchHeight).coerceIn(top+2.dp.toPx(),bottom-2.dp.toPx())
                                        drawRect(if(n.onEventId in selected)Color.White else tint.copy(alpha=.90f),Offset(nx,ny),Size(ne-nx,pitchHeight.coerceIn(1f,3.2.dp.toPx())))
                                    }
                                }
                                drawRoundRect(if(allSelected)Color.White else tint.copy(alpha=.55f),Offset(left,top),rectSize,CornerRadius(3.dp.toPx()),style=Stroke(if(allSelected)1.4.dp.toPx()else 1f))
                            }
                        }
                    }

                    // Lightweight playhead and selection overlays are distinct from MIDI notes.
                    Canvas(Modifier.matchParentSize()) {
                        val g=ArrangementGeometry(size.width,size.height,leftTick,visibleTicks,rowPx,scroll.value.toFloat(),model.tracks.size)
                        if(playhead in g.left..g.right) {
                            val x=g.x(playhead)
                            drawLine(Color.White.copy(alpha=.91f),Offset(x,0f),Offset(x,size.height),1.3.dp.toPx())
                        }
                        val stored=fixedFrame
                        val display=if(liveFrame!=null)liveFrame?.rect else stored?.let{
                            val a=model.tracks.indexOfFirst{t->t.id==it.firstTrack}
                            val b=model.tracks.indexOfFirst{t->t.id==it.lastTrack}
                            if(a<0||b<0)null else Rect(g.x(it.startTick),g.y(min(a,b)),g.x(it.endTick),g.y(max(a,b)+1))
                        }
                        display?.let { rect ->
                            val l=rect.left.coerceIn(0f,size.width)
                            val r=rect.right.coerceIn(0f,size.width)
                            val t=rect.top.coerceIn(0f,size.height)
                            val b=rect.bottom.coerceIn(0f,size.height)
                            if(r>l && b>t) {
                                drawRect(Color.White.copy(alpha=.085f),Offset(l,t),Size(r-l,b-t))
                                drawRect(Color.White.copy(alpha=.92f),Offset(l+.5f,t+.5f),Size((r-l-1).coerceAtLeast(0f),(b-t-1).coerceAtLeast(0f)),style=Stroke(1.2.dp.toPx()))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ArrangementInstrumentIcon(color:Color,modifier:Modifier=Modifier) {
    Canvas(modifier) {
        val w=size.width
        val h=size.height
        val top=h*.15f
        val bottom=h*.85f
        val edge=1.1.dp.toPx()
        // Neutral keyboard glyph identifies a MIDI instrument, not an inferred GM preset.
        drawRoundRect(color,Offset(edge,top),Size(w-edge*2,bottom-top),CornerRadius(1.dp.toPx()),style=Stroke(edge))
        for(i in 1..3)drawLine(color,Offset(w*i/4f,top),Offset(w*i/4f,bottom),edge)
        for(i in listOf(1,3))drawRect(color,Offset(w*i/4f-w*.065f,top),Size(w*.13f,(bottom-top)*.58f))
    }
}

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
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Path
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
import game.papiano.midieditor.midi.MidiNote
import game.papiano.midieditor.midi.MidiProject
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.collectLatest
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

/** Display-only blocks group actual events. Each block is disjoint in time. */
internal data class MidiPreviewBlock(val start: Long,val end: Long,val notes:List<MidiNote>) {
    val noteIds:Set<Long> by lazy(LazyThreadSafetyMode.PUBLICATION){notes.mapTo(linkedSetOf()){it.onEventId}}
}
internal data class ClipSpan(val start:Long,val end:Long,val block:MidiPreviewBlock?)
internal class TrackProjection(private val notes:List<MidiNote>,ppq:Int) {
    val blocks:List<MidiPreviewBlock> = buildList {
        var group=mutableListOf<MidiNote>()
        var start=0L;var end=0L
        val gap=ppq.toLong()*4
        // MidiProject.notes() is already onset-sorted; no second per-track sort.
        for(n in notes) {
            if(group.isNotEmpty() && n.startTick>=end && n.startTick-end>=gap) {
                add(MidiPreviewBlock(start,end,group));group=mutableListOf()
            }
            if(group.isEmpty()){start=n.startTick;end=start}
            group.add(n);end=max(end,n.endTick)
        }
        if(group.isNotEmpty())add(MidiPreviewBlock(start,end,group))
    }
    val keyRange:Pair<Int,Int> = run {
        val low=notes.minOfOrNull{it.key}?:48
        val high=notes.maxOfOrNull{it.key}?:72
        val band=(high-low+1).coerceAtLeast(12)
        (low-(band-(high-low+1))/2) to band
    }
    fun allIds():Set<Long> = notes.mapTo(linkedSetOf()){it.onEventId}
    private fun firstAtOrAfter(tick:Long):Int {
        var low=0;var high=blocks.size
        while(low<high){val mid=(low+high) ushr 1;if(blocks[mid].end<tick)low=mid+1 else high=mid}
        return low
    }
    private fun upperStart(tick:Long):Int {
        var low=0;var high=blocks.size
        while(low<high){val mid=(low+high) ushr 1;if(blocks[mid].start<=tick)low=mid+1 else high=mid}
        return low
    }
    fun blockAt(tick:Long,tolerance:Long=0L):MidiPreviewBlock? {
        val i=firstAtOrAfter(tick)
        val next=blocks.getOrNull(i)
        if(next!=null && next.start<=tick)return next
        val previous=blocks.getOrNull(i-1)
        val previousDistance=if(previous!=null)tick-previous.end else Long.MAX_VALUE
        val nextDistance=if(next!=null)next.start-tick else Long.MAX_VALUE
        return if(previousDistance<=nextDistance && previousDistance<=tolerance)previous
            else next?.takeIf{nextDistance<=tolerance}
    }
    /** Dense overview is bounded by pixels, but every displayed bucket intersects actual blocks. */
    fun spans(left:Long,right:Long,maxSpans:Int):List<ClipSpan> {
        val first=firstAtOrAfter(left);val end=upperStart(right)
        if(first>=end)return emptyList()
        if(end-first<=maxSpans)return (first until end).map{i->
            val b=blocks[i];ClipSpan(b.start,b.end,b)
        }
        val result=ArrayList<ClipSpan>(maxSpans)
        val visible=(right-left).coerceAtLeast(1L)
        for(i in 0 until maxSpans) {
            val a=safeAdd(left,(visible.toDouble()*i/maxSpans).toLong())
            val b=if(i==maxSpans-1)right else safeAdd(left,(visible.toDouble()*(i+1)/maxSpans).toLong())
            val hit=firstAtOrAfter(a)
            if(hit>=end || blocks[hit].start>b)continue
            val tail=upperStart(b)-1
            val span=ClipSpan(max(a,blocks[hit].start),min(b,blocks[tail].end),null)
            // Merge only adjacent occupied buckets; gaps larger than screen resolution remain empty.
            val prev=result.lastOrNull()
            if(prev!=null && span.start<=prev.end)result[result.lastIndex]=ClipSpan(prev.start,max(prev.end,span.end),null)
            else result.add(span)
        }
        return result
    }
}
/** Session-local, one revision. No hash/equality of a project's entire event tree. */
internal class ArrangementCache {
    private var last: ArrangementProjection? = null
    internal fun read(model: MidiProject): ArrangementProjection {
        return last?.takeIf { it.model === model } ?: ArrangementProjection(model).also { last = it }
    }
}

internal class ArrangementProjection(val model: MidiProject) {
    // Individual rows are constructed on workers, and only when visible or explicitly selected.
    private val rows = java.util.concurrent.ConcurrentHashMap<Long, TrackProjection>()
    @Volatile internal var cachedMeters: List<Meter>? = null
        private set
    internal fun prepareMeters(): List<Meter> = cachedMeters ?: buildMeters(model).also { cachedMeters = it }
    internal fun row(id: Long): TrackProjection = rows.computeIfAbsent(id) {
        TrackProjection(model.noteIndex.notesForTrack(id), model.ppq)
    }
}
private class IdentityKey(private val ref: Any) {
    override fun equals(other: Any?) = other is IdentityKey && other.ref === ref
    override fun hashCode() = System.identityHashCode(ref)
}
private data class PreviewRequest(val left:Long,val right:Long,val firstRow:Int,val lastRow:Int,val budget:Int)
private data class DisplayClip(val start:Long,val end:Long,val selected:Boolean)
private class PreparedRow(val keyRange: Pair<Int,Int>, val spans: List<DisplayClip>, val notes:List<MidiNote>)
private class PreparedArrangement(val request:PreviewRequest,val rows:Map<Long,PreparedRow>)
private data class ArrangementViewport(val left:Long,val visible:Long)
private class ViewportGesture { var active=false }
private fun limitViewport(project:MidiProject,left:Double,visible:Double):ArrangementViewport {
    val extent=max(safeAdd(project.durationTicks,project.ppq.toLong()*16),project.ppq.toLong()*4096)
    val span=visible.roundToLong().coerceIn((project.ppq/2L).coerceAtLeast(1L),extent)
    return ArrangementViewport(left.roundToLong().coerceIn(0L,extent-span),span)
}
private fun focalViewport(project:MidiProject,old:ArrangementViewport,previousX:Float,currentX:Float,width:Float,zoom:Float):ArrangementViewport {
    if(width<=0f || !zoom.isFinite() || zoom<=0f)return old
    val anchor=old.left.toDouble()+old.visible*(previousX/width).coerceIn(0f,1f).toDouble()
    val bounded=limitViewport(project,0.0,old.visible.toDouble()/zoom)
    val left=anchor-bounded.visible*(currentX/width).coerceIn(0f,1f).toDouble()
    return limitViewport(project,left,bounded.visible.toDouble())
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

internal data class GridMark(val tick:Long,val bar:Long?,val strong:Boolean)
internal data class Meter(val start:Long,val beat:Long,val bar:Long,val firstBar:Long)

internal fun buildMeters(model:MidiProject):List<Meter> {
    val meters=mutableListOf(Meter(0L,model.ppq.toLong(),model.ppq.toLong()*4,1))
    for(event in model.timeSignatureEvents()) {
        val denominator=event.denominator ?: continue
        if(denominator<=0 || event.numerator<=0)continue
        val beat=(model.ppq.toLong()*4/denominator).coerceAtLeast(1L)
        val bar=beat*event.numerator
        if(event.tick==meters.last().start) {
            val previous=meters.removeAt(meters.lastIndex)
            meters.add(Meter(event.tick,beat,bar,previous.firstBar))
        } else {
            val previous=meters.last()
            val span=event.tick-previous.start
            val bars=span/previous.bar+(if(span%previous.bar==0L)0 else 1)
            meters.add(Meter(event.tick,beat,bar,safeAdd(previous.firstBar,bars)))
        }
    }
    return meters
}
/** Adaptive power-of-two cadence, stable across neighboring zoom levels. */
private fun rulerStride(required:Double):Long {
    var stride=1L
    while(stride.toDouble()<required && stride<=Long.MAX_VALUE/2)stride*=2
    return stride
}

/** Meter-aware major labels with actual text collision checks across all meter segments. */
internal fun arrangementGrid(
    meters:List<Meter>,left:Long,right:Long,width:Float,labelSpacing:Float,
    labelWidth:(Long)->Float={it.toString().length*9f},
    labelInset:Float=4f,labelGap:Float=8f,labelStart:Float=0f,labelEnd:Float=width
):List<GridMark>{
    if(right<=left || width<=0f || meters.isEmpty())return emptyList()
    val pxPerTick=width.toDouble()/(right-left).toDouble()
    val marks=mutableListOf<GridMark>()
    var lastLabelRight=Float.NEGATIVE_INFINITY
    var lastLine=Float.NEGATIVE_INFINITY
    var low=0;var high=meters.lastIndex
    while(low<high){val mid=(low+high+1) ushr 1;if(meters[mid].start<=left)low=mid else high=mid-1}
    for(index in low until meters.size){
        val meter=meters[index]
        if(meter.start>right || marks.size>=700)break
        val segmentEnd=meters.getOrNull(index+1)?.start?:Long.MAX_VALUE
        if(segmentEnd<=left)continue
        val first=max(left,meter.start)
        val last=min(right,if(segmentEnd==Long.MAX_VALUE)segmentEnd else segmentEnd-1)
        val barSpacing=(meter.bar*pxPerTick).coerceAtLeast(.00001)
        val lastBar=safeAdd(meter.firstBar,(last-meter.start)/meter.bar)
        val needed=max(labelSpacing,labelWidth(lastBar)+labelGap).toDouble()
        val labelStride=rulerStride(needed/barSpacing)
        val showBeats=meter.beat*pxPerTick>=8.0
        val barStride=min(labelStride,rulerStride(11.0/barSpacing))
        val step=if(showBeats)meter.beat else if(barStride>Long.MAX_VALUE/meter.bar)Long.MAX_VALUE else meter.bar*barStride
        val offset=first-meter.start
        var tick=safeAdd(meter.start,(offset/step)*step)
        if(tick<first)tick=safeAdd(tick,step)
        while(tick<=last && marks.size<700){
            val relative=tick-meter.start
            val strong=relative%meter.bar==0L
            val ordinal=relative/meter.bar
            val x=((tick-left).toDouble()*pxPerTick).toFloat()
            var label:Long?=null
            if(strong && ordinal%labelStride==0L){
                val number=safeAdd(meter.firstBar,ordinal)
                val textLeft=x+labelInset
                val textRight=textLeft+labelWidth(number)
                // Real measured width, inset-safe edges, and global overlap filtering even when
                // adjacent time signatures reset the local bar cadence.
                if(textLeft>=labelStart && textRight<=labelEnd && textLeft>=lastLabelRight+labelGap){
                    label=number;lastLabelRight=textRight
                }
            }
            if(x-lastLine>=5f || label!=null){marks.add(GridMark(tick,label,strong));lastLine=x}
            if(tick>Long.MAX_VALUE-step)break
            tick+=step
        }
    }
    return marks
}

/** A frame lives in MIDI coordinates, so panning/zooming cannot silently move the selection. */
private data class TrackFrame(
    val startTick: Long, val endTick: Long,
    val firstRow:Int, val lastRow:Int,
    val ids:Set<Long>
)
private data class GestureFrame(val from:Offset,val to:Offset) {
    val rect get()=Rect(min(from.x,to.x),min(from.y,to.y),max(from.x,to.x),max(from.y,to.y))
}
private data class TapRecord(val position:Offset,val row:Int,val tick:Long,val upTime:Long)
private class ArrangementInput(
    val model:MidiProject,val selected:Set<Long>,val trackId:Long,
    val leftTick:Long,val visibleTicks:Long,val selectionMode:Boolean,val canPaste:Boolean,
    val projection:ArrangementProjection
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
    onOpenTrackAt:(Long,Long)->Unit={id,_->onOpenTrack(id)},
    onViewportChange:((Long,Long)->Unit)?=null,
    playheadProvider:()->Long={playhead},
    cache:ArrangementCache=remember { ArrangementCache() }
) {
    // Expensive content projection and exact note index are tied to project revision, not playhead.
    val projection=remember(model.noteIndex,cache){cache.read(model)}
    val meterData=remember(projection){mutableStateOf(projection.cachedMeters.orEmpty(),referentialEqualityPolicy())}
    LaunchedEffect(projection){
        meterData.value=projection.cachedMeters ?: withContext(Dispatchers.Default){projection.prepareMeters()}
    }
    val selectScope=rememberCoroutineScope()
    val ticket=remember{longArrayOf(0L)}
    val input by rememberUpdatedState(ArrangementInput(model,selected,trackId,leftTick.coerceAtLeast(0),visibleTicks.coerceAtLeast(1),selectionMode,canPaste,projection))
    val viewportChange by rememberUpdatedState(onViewportChange)
    val currentPlayhead by rememberUpdatedState(playheadProvider)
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
    val trailingInsetPx=if(direction==LayoutDirection.Ltr)max(cutout.getRight(density,direction),gestures.getRight(density,direction))
        else max(cutout.getLeft(density,direction),gestures.getLeft(density,direction))
    val topInsetPx=max(cutout.getTop(density),gestures.getTop(density))
    val topInset=with(density){topInsetPx.toDp()}
    val railScroll=rememberLazyListState()
    val viewport=remember{mutableStateOf(limitViewport(model,leftTick.toDouble(),visibleTicks.toDouble()))}
    val viewportGesture=remember{ViewportGesture()}
    // Commit only when a local drag/pinch ends; parent navigation/playback follow still syncs here.
    LaunchedEffect(projection,leftTick,visibleTicks){
        if(!viewportGesture.active)viewport.value=limitViewport(model,leftTick.toDouble(),visibleTicks.toDouble())
    }
    val scrubTick=remember{mutableStateOf<Long?>(null)}
    var liveFrame by remember{mutableStateOf<GestureFrame?>(null)}
    var fixedFrame by remember(projection){mutableStateOf<TrackFrame?>(null,referentialEqualityPolicy())}
    // Edits (including snap) invalidate the frame; selection-only updates keep the frame in place.
    LaunchedEffect(projection) { ticket[0]++;fixedFrame=null }
    LaunchedEffect(IdentityKey(selected)) {
        if(fixedFrame?.ids!==selected) fixedFrame=null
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
        val labelSpacingPx=with(density){44.dp.toPx()}
        val labelInsetPx=with(density){4.dp.toPx()}
        val labelGapPx=with(density){12.dp.toPx()}
        val paint=remember(density){Paint(Paint.ANTI_ALIAS_FLAG).apply{textSize=with(density){11.sp.toPx()};color=android.graphics.Color.LTGRAY}}
        val marks=remember(projection,fullWidth,railPx,labelSpacingPx,labelInsetPx,labelGapPx,trailingInsetPx,direction,paint) {
            derivedStateOf {
                val v=viewport.value
                val w=(fullWidth-railPx).coerceAtLeast(1f)
                arrangementGrid(meterData.value,v.left,safeAdd(v.left,v.visible),w,labelSpacingPx,
                    labelWidth={paint.measureText(it.toString())},labelInset=labelInsetPx,labelGap=labelGapPx,
                    labelStart=if(direction==LayoutDirection.Rtl)trailingInsetPx.toFloat()else 0f,
                    labelEnd=if(direction==LayoutDirection.Ltr)(w-trailingInsetPx).coerceAtLeast(0f)else w)
            }
        }
        fun scrollPx()=railScroll.firstVisibleItemIndex*rowPx+railScroll.firstVisibleItemScrollOffset
        fun currentGeometry(width:Float,height:Float):ArrangementGeometry {
            val v=viewport.value
            return ArrangementGeometry(width,height,v.left,v.visible,rowPx,scrollPx(),model.tracks.size)
        }
        // The drawing thread only transforms a bounded, already prepared list of actual notes.
        // A conflated background collector has at most one active query and one latest request:
        // continuous pinch does not queue obsolete work or scan the project on the UI thread.
        val prepared=remember(projection){mutableStateOf<PreparedArrangement?>(null,referentialEqualityPolicy())}
        fun previewRequest():PreviewRequest {
            val v=viewport.value
            val offset=scrollPx()
            val first=floor(offset/rowPx).toInt().coerceIn(0,model.tracks.lastIndex)
            val last=ceil((offset+(fullHeight-rulerPx).coerceAtLeast(0f))/rowPx).toInt().coerceIn(first,model.tracks.lastIndex)
            val overscan=(v.visible/6).coerceAtLeast(1L)
            val budget=((fullWidth-railPx)/2f).toInt().coerceIn(160,850)
            return PreviewRequest((v.left-overscan).coerceAtLeast(0L),safeAdd(safeAdd(v.left,v.visible),overscan),first,last,budget)
        }
        LaunchedEffect(projection,IdentityKey(selected),fullWidth,fullHeight,railPx,rowPx,rulerPx) {
            snapshotFlow { previewRequest() }.conflate().collectLatest { request ->
                val next=withContext(Dispatchers.Default) {
                    val rows=buildMap {
                        for(i in request.firstRow..request.lastRow) {
                            val id=projection.model.tracks[i].id
                            val row=projection.row(id)
                            val spans=row.spans(request.left,request.right,(request.budget/2).coerceIn(24,300)).map {
                                val block=it.block
                                DisplayClip(it.start,it.end,block!=null && selected.size>=block.notes.size && selected.containsAll(block.noteIds))
                            }
                            val sample=projection.model.noteIndex.preview(id,request.left,request.right,maxItems=request.budget)
                            put(id,PreparedRow(row.keyRange,spans,sample))
                        }
                    }
                    PreparedArrangement(request,rows)
                }
                prepared.value=next
            }
        }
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
                // Scrub is a lightweight overlay; seek/restore is committed exactly once on release.
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    Canvas(Modifier.fillMaxSize().graphicsLayer()
                        .semantics{contentDescription="Timeline ruler. Tap or drag to seek."}
                        .pointerInput(topInsetPx) {
                            // Tap and drag share one owner. Both needle layers read the same value
                            // from first down; no competing detector can leave the prior marker.
                            awaitEachGesture {
                                val down=awaitFirstDown(requireUnconsumed=false)
                                if(down.position.y<topInsetPx)return@awaitEachGesture
                                fun at(p:Offset)=currentGeometry(size.width.toFloat(),size.height.toFloat()).tickAt(p.x)
                                scrubTick.value=at(down.position)
                                down.consume()
                                try {
                                    while(true) {
                                        val event=awaitPointerEvent()
                                        if(event.changes.size!=1)break
                                        val c=event.changes.first()
                                        if(c.id!=down.id || c.isConsumed)break
                                        val v=at(c.position);scrubTick.value=v;c.consume()
                                        if(!c.pressed){seek(v);break}
                                    }
                                } finally { scrubTick.value=null }
                            }
                        }
                    ){
                        val g=currentGeometry(size.width,size.height)
                        drawLine(Line,Offset.Zero,Offset(0f,size.height),1.dp.toPx())
                        drawLine(Line,Offset(0f,size.height-1f),Offset(size.width,size.height-1f),1f)
                        for(mark in marks.value){
                            val x=g.x(mark.tick).coerceIn(0f,size.width)
                            val markHeight=if(mark.strong)7.dp.toPx()else 4.dp.toPx()
                            drawLine(if(mark.strong)TextMuted else Line,Offset(x,size.height-markHeight),Offset(x,size.height),1f)
                            if(mark.bar!=null)drawContext.canvas.nativeCanvas.drawText(mark.bar.toString(),x+labelInsetPx,topInsetPx+15.dp.toPx(),paint)
                        }
                    }
                    // Playhead-only invalidation: no ruler/grid rebuilding while playing.
                    Canvas(Modifier.matchParentSize().graphicsLayer()){
                        val g=currentGeometry(size.width,size.height)
                        val head=scrubTick.value?:currentPlayhead()
                        if(head in g.left..g.right){
                            val x=g.x(head)
                            drawRect(Color.White,Offset((x-2.dp.toPx()).coerceAtLeast(0f),topInsetPx.toFloat()),Size(4.dp.toPx(),(size.height-topInsetPx).coerceAtLeast(0f)))
                        }
                    }
                }
            }

            Row(Modifier.weight(1f).fillMaxWidth()) {
                // Separate track gutter: identity and context only, no exposed mixer or channel controls.
                LazyColumn(
                    modifier=Modifier.width(railWidth).fillMaxHeight().background(Panel),
                    state=railScroll
                ) {
                    itemsIndexed(model.tracks,key={_,track->track.id}){index,track->
                        val isChosen=track.id==trackId
                        val trackTitle=track.name.ifBlank{"Track ${index+1}"}
                        val rowColor=trackColor(index)
                        val showTrackContext={
                            ticket[0]++
                            fixedFrame=null
                            choose(track.id)
                            select(emptySet())
                            val y=(rulerPx+index*rowPx-scrollPx()+rowPx*.5f)/fullHeight
                            context(ArrangementContext(track.id,viewport.value.left,emptySet(),railAnchor.coerceIn(0f,1f),y.coerceIn(0f,1f)))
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
                                            val generation=++ticket[0]
                                            selectScope.launch {
                                                val ids=withContext(Dispatchers.Default){projection.row(track.id).allIds()}
                                                if(input.projection===projection && ticket[0]==generation) {
                                                    fixedFrame=null;choose(track.id);select(ids)
                                                    val y=(rulerPx+index*rowPx-scrollPx()+rowPx*.5f)/fullHeight
                                                    context(ArrangementContext(track.id,viewport.value.left,ids,railAnchor.coerceIn(0f,1f),y.coerceIn(0f,1f)))
                                                }
                                            };true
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
                    item(key="add-track"){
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
                }

                Box(Modifier.weight(1f).fillMaxHeight().background(SurfaceDark)) {
                    // Main track surface: one viewport with virtualized rows and actual note projections.
                    Canvas(
                        Modifier.fillMaxSize().graphicsLayer()
                            .semantics {
                                contentDescription="MIDI arrangement. Double tap a track to edit. Hold and drag a selection frame."
                                customActions=listOf(
                                    CustomAccessibilityAction("Zoom timeline in"){zoom(-1);true},
                                    CustomAccessibilityAction("Zoom timeline out"){zoom(1);true},
                                    CustomAccessibilityAction("Open selected track"){open(trackId);true},
                                    CustomAccessibilityAction("Selected track options"){
                                        val ids=selected
                                        context(ArrangementContext(trackId,viewport.value.left,ids,.5f,.5f));true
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
                                        val generation=++ticket[0]
                                        val initialViewport=viewport.value
                                        val g=ArrangementGeometry(size.width.toFloat(),size.height.toFloat(),initialViewport.left,initialViewport.visible,rowPx,scrollPx(),now.model.tracks.size)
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
                                            val tolerance=(3.dp.toPx()/g.scale).roundToLong().coerceAtLeast(1L)
                                            selectScope.launch {
                                                val ids=withContext(Dispatchers.Default){now.projection.row(id).blockAt(tick,tolerance)?.noteIds ?: emptySet()}
                                                if(input.projection===now.projection && ticket[0]==generation) {
                                                    fixedFrame=null;choose(id);select(ids);context(anchor(id,tick,ids,p))
                                                }
                                            }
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
                                        viewportGesture.active=true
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
                                                    val factor=event.calculateZoom()
                                                    val previousCentroid=event.calculateCentroid(useCurrent=false)
                                                    val centroid=event.calculateCentroid(useCurrent=true)
                                                    if(viewportChange!=null && previousCentroid.x.isFinite() && centroid.x.isFinite()) {
                                                        viewport.value=focalViewport(now.model,viewport.value,previousCentroid.x,centroid.x,g.width,factor)
                                                    } else {
                                                        zoomAccum*=factor
                                                        if(zoomAccum>1.20f){zoom(-1);zoomAccum=1f}
                                                        else if(zoomAccum<.83f){zoom(1);zoomAccum=1f}
                                                    }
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
                                                        if(viewportChange!=null){
                                                            val left=initialViewport.left.toDouble()-(end.x-from.x)/g.scale
                                                            viewport.value=limitViewport(now.model,left,initialViewport.visible.toDouble())
                                                        }else{
                                                            panRemainder-=delta.x/g.scale
                                                            val whole=panRemainder.roundToLong()
                                                            if(whole!=0L){pan(whole);panRemainder-=whole}
                                                        }
                                                    } else railScroll.dispatchRawDelta(-delta.y)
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
                                                    val endPoint=end
                                                    selectScope.launch {
                                                        val ids=withContext(Dispatchers.Default){
                                                            buildSet<Long>{
                                                                for(t in tracks)now.model.noteIndex.query(t.id,start,rightTick).forEach{add(it.onEventId)}
                                                            }
                                                        }
                                                        if(input.projection===now.projection && ticket[0]==generation) {
                                                            val firstId=tracks.first().id
                                                            choose(firstId);select(ids)
                                                            fixedFrame=if(ids.isNotEmpty())TrackFrame(start,rightTick,rowA,rowB,ids)else null
                                                            context(anchor(firstId,start,ids,endPoint))
                                                        }
                                                    }
                                                } else if(held) showContextAt(from)
                                            }
                                        } finally {
                                            liveFrame=null
                                            viewportGesture.active=false
                                            val finalViewport=viewport.value
                                            if(input.model===now.model && finalViewport!=initialViewport)viewportChange?.invoke(finalViewport.left,finalViewport.visible)
                                        }
                                    }
                                }
                            }
                    ) {
                        val g=currentGeometry(size.width,size.height)
                        if(g.width<=0 || g.height<=0)return@Canvas
                        val first=floor(g.scroll/g.row).toInt().coerceIn(0,model.tracks.lastIndex)
                        val last=min(model.tracks.lastIndex,ceil((g.scroll+g.height)/g.row).toInt())
                        for(i in first..last){
                            val y=g.y(i)
                            drawRect(if(model.tracks[i].id==trackId)Color(0xFF101012)else Color(0xFF09090A),Offset(0f,y),Size(g.width,g.row))
                        }
                        for(mark in marks.value){
                            val x=g.x(mark.tick)
                            drawLine(if(mark.strong)Color(0xFF29292C)else Color(0xFF171719),Offset(x,0f),Offset(x,g.height),if(mark.strong)1.dp.toPx()else 1f)
                        }
                        // Cap overview detail by actual screen pixels, not total file size.
                        // At close zoom the indexed query returns every visible note; at extreme zoom
                        // a representative subset is drawn, while all editing uses exact event IDs.
                        val preparedRows=prepared.value?.rows.orEmpty()
                        for(i in first..last){
                            val y=g.y(i)
                            drawLine(Line,Offset(0f,y+g.row-1f),Offset(g.width,y+g.row-1f),1f)
                            val t=model.tracks[i]
                            val track=preparedRows[t.id]?:continue
                            val tint=trackColor(i)
                            val (minKey,band)=track.keyRange
                            val top=y+8.dp.toPx();val bottom=y+g.row-8.dp.toPx()
                            if(bottom<=0f || top>=g.height || bottom<=top)continue
                            val pitchHeight=((bottom-top-5.dp.toPx())/band).coerceAtLeast(.75f)
                            clipRect(0f,max(0f,top),g.width,min(g.height,bottom)){
                                for(span in track.spans){
                                    val rawX=g.x(span.start)
                                    val left=rawX.coerceAtLeast(0f)
                                    val right=max(rawX+2.dp.toPx(),g.x(span.end)).coerceAtMost(g.width)
                                    if(right<=left)continue
                                    val allSelected=span.selected
                                    val rectSize=Size(right-left,(bottom-top).coerceAtLeast(1f))
                                    drawRoundRect(tint.copy(alpha=if(allSelected).35f else .22f),Offset(left,top),rectSize,CornerRadius(3.dp.toPx()))
                                    drawRoundRect(if(allSelected)Color.White else tint.copy(alpha=.55f),Offset(left,top),rectSize,CornerRadius(3.dp.toPx()),style=Stroke(if(allSelected)1.4.dp.toPx()else 1f))
                                }
                                val ordinary=Path();val highlighted=Path()
                                for(n in track.notes){
                                    val nx=g.x(n.startTick).coerceAtLeast(0f)
                                    val ne=max(g.x(n.endTick),g.x(n.startTick)+1.1.dp.toPx()).coerceAtMost(g.width)
                                    if(ne<=nx)continue
                                    val ny=(bottom-3.dp.toPx()-(n.key-minKey+1)*pitchHeight).coerceIn(top+2.dp.toPx(),bottom-2.dp.toPx())
                                    val rect=Rect(nx,ny,ne,ny+pitchHeight.coerceIn(1f,3.2.dp.toPx()))
                                    (if(n.onEventId in selected)highlighted else ordinary).addRect(rect)
                                }
                                drawPath(ordinary,tint.copy(alpha=.90f))
                                drawPath(highlighted,Color.White)
                            }
                        }
                    }

                    // Lightweight playhead and selection overlays are distinct from MIDI notes.
                    Canvas(Modifier.matchParentSize().graphicsLayer()) {
                        val g=currentGeometry(size.width,size.height)
                        val head=scrubTick.value?:currentPlayhead()
                        if(head in g.left..g.right) {
                            val x=g.x(head)
                            drawLine(Color.White.copy(alpha=.91f),Offset(x,0f),Offset(x,size.height),1.3.dp.toPx())
                        }
                        val stored=fixedFrame
                        val display=if(liveFrame!=null)liveFrame?.rect else stored?.let{
                            Rect(g.x(it.startTick),g.y(it.firstRow),g.x(it.endTick),g.y(it.lastRow+1))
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

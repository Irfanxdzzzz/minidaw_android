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
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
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
import game.papiano.midieditor.midi.MidiClip
import game.papiano.midieditor.midi.NewMidiNote
import game.papiano.midieditor.midi.MidiNote
import game.papiano.midieditor.midi.MidiProject
import game.papiano.midieditor.midi.MidiSelectionBounds
import game.papiano.midieditor.midi.MidiFrame
import game.papiano.midieditor.midi.NoteTransform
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
    val targetY: Float,
    val clip: MidiClip? = null,
    val pasteTick:Long?=null
)

internal sealed interface ClipEdit {
    val trackId:Long
    val clipId:Long
    data class Split(override val trackId:Long,override val clipId:Long,val tick:Long):ClipEdit
    data class Resize(override val trackId:Long,override val clipId:Long,val start:Long,val end:Long):ClipEdit
    data class Move(override val trackId:Long,override val clipId:Long,val start:Long):ClipEdit
}
private enum class DragPart { MOVE,LEFT,RIGHT }
private data class ClipGesture(val clip:MidiClip,val part:DragPart,val start:Long,val end:Long)
/** Display-only blocks group actual events. Each block is disjoint in time. */
internal data class MidiPreviewBlock(val start: Long,val end: Long,val notes:List<MidiNote>,val clip:MidiClip) {
    val noteIds:Set<Long> by lazy(LazyThreadSafetyMode.PUBLICATION){notes.mapTo(linkedSetOf()){it.onEventId}}
}
internal data class ClipSpan(val start:Long,val end:Long,val block:MidiPreviewBlock?)
/** Non-null resolution distinguishes a known explicit gap from a cold implicit row.
 * Bound the metadata work: dense/cold arrangements keep using worker projection. */
internal data class ExplicitRailClip(val clip:MidiClip?)
internal fun explicitRailClip(layout:List<MidiClip>,trackId:Long,tick:Long):ExplicitRailClip?{
    if(layout.size>256)return null
    var authored=false
    for(clip in layout){
        if(clip.trackId!=trackId)continue
        authored=true
        if(!clip.deleted&&tick in clip.startTick until clip.endTick)return ExplicitRailClip(clip)
    }
    return if(authored)ExplicitRailClip(null)else null
}

internal class TrackProjection(model:MidiProject,trackId:Long) {
    private val notes=model.noteIndex.notesForTrack(trackId)
    val blocks:List<MidiPreviewBlock> = model.clipsForTrack(trackId).sortedBy{it.startTick}.map{c->
        MidiPreviewBlock(c.startTick,c.endTick,model.visibleClipNotes(trackId,c.id),c)
    }
    val keyRange:Pair<Int,Int> = run {
        val low=notes.minOfOrNull{it.key}?:48
        val high=notes.maxOfOrNull{it.key}?:72
        val band=(high-low+1).coerceAtLeast(12)
        (low-(band-(high-low+1))/2) to band
    }
    fun allIds():Set<Long> = blocks.flatMapTo(linkedSetOf()){it.noteIds}
    private fun firstAtOrAfter(tick:Long):Int {
        var low=0;var high=blocks.size
        while(low<high){val mid=(low+high) ushr 1;if(blocks[mid].end<=tick)low=mid+1 else high=mid}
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
        if(tolerance<=0L)return null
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
    // AppModel/edit publication warm the immutable signature list off main. A normal MIDI
    // has few changes; initialize those markers before the first physical input is accepted.
    // Large metadata-heavy files still prepare the complete projection on the worker.
    internal fun initialMeters():List<Meter> = cachedMeters
        ?: if(model.timeSignatureEvents().size<=64)prepareMeters() else emptyList()
    internal fun readyRow(id:Long)=rows[id]
    internal fun row(id: Long): TrackProjection = rows.computeIfAbsent(id) {
        TrackProjection(model,id)
    }
}
private class IdentityKey(private val ref: Any) {
    override fun equals(other: Any?) = other is IdentityKey && other.ref === ref
    override fun hashCode() = System.identityHashCode(ref)
}
private data class PreviewRequest(val left:Long,val right:Long,val firstRow:Int,val lastRow:Int,val budget:Int)
private data class DisplayClip(val start:Long,val end:Long,val selected:Boolean,val id:Long?)
private class PreparedRow(val keyRange: Pair<Int,Int>, val spans: List<DisplayClip>, val notes:List<MidiNote>,val pedal:List<Pair<Long,Int>>,val empty:Boolean)
private class PreparedArrangement(val projection:ArrangementProjection,val request:PreviewRequest,val rows:Map<Long,PreparedRow>)
private data class ArrangementViewport(val left:Long,val visible:Long)
private class ViewportGesture { var active=false }
internal fun arrangementExtent(project:MidiProject):Long {
    val geometricEnd=project.geometryEndTicks
    return max(safeAdd(geometricEnd,project.ppq.toLong()*16),project.ppq.toLong()*4096)
}
private fun limitViewport(project:MidiProject,left:Double,visible:Double):ArrangementViewport {
    val extent=arrangementExtent(project)
    val span=visible.roundToLong().coerceIn((project.ppq/2L).coerceAtLeast(1L),extent)
    return ArrangementViewport(left.roundToLong().coerceIn(0L,extent - span),span)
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
internal data class Meter(val start:Long,val beat:Long,val bar:Long,val firstBar:Long,
    val beatNumerator:Long=beat,val beatDenominator:Long=1,val beatsPerBar:Long=(bar/beat).coerceAtLeast(1)){
    val beatLength get()=beatNumerator.toDouble()/beatDenominator
    fun tickAtBeat(index:Long):Long=safeAdd(start,(index.toDouble()*beatNumerator/beatDenominator).toLong())
    fun beatAtTick(tick:Long):Long {
        val elapsed=(tick-start).coerceAtLeast(0)
        return (ceil((elapsed.toDouble()+1)*beatDenominator/beatNumerator).toLong()-1L).coerceAtLeast(0L)
    }
}

internal fun buildMeters(model:MidiProject):List<Meter> {
    val meters=mutableListOf(Meter(0L,model.ppq.toLong(),model.ppq.toLong()*4,1))
    for(event in model.timeSignatureEvents()) {
        val denominator=event.denominator ?: continue
        if(denominator<=0 || event.numerator<=0)continue
        val numerator=model.ppq*4L
        val divisor=denominator.coerceAtMost(numerator)
        val beat=numerator/divisor
        val bar=numerator*event.numerator/divisor
        if(event.tick==meters.last().start) {
            val previous=meters.removeAt(meters.lastIndex)
            meters.add(Meter(event.tick,beat,bar,previous.firstBar,numerator,divisor,event.numerator.toLong()))
        } else {
            val previous=meters.last()
            val bars=(previous.beatAtTick(event.tick-1)/previous.beatsPerBar)+1
            meters.add(Meter(event.tick,beat,bar,safeAdd(previous.firstBar,bars),numerator,divisor,event.numerator.toLong()))
        }
    }
    return meters
}
/** Inclusive display of occupied bars and beats; clip end itself is exclusive. */
internal fun clipMusicalRange(meters:List<Meter>,start:Long,end:Long):String {
    if(meters.isEmpty())return "$start–$end ticks"
    fun position(tick:Long):Pair<Long,Long>{
        val i=meters.binarySearchBy(tick){it.start}
        val m=meters[if(i>=0)i else (-i-2).coerceAtLeast(0)]
        val beat=m.beatAtTick(tick)
        return m.firstBar+beat/m.beatsPerBar to beat%m.beatsPerBar+1
    }
    val (a,b)=position(start);val (c,d)=position(maxOf(start,end-1L))
    return if(a==c&&b==d)"Bar $a · Beat $b" else "Bars $a:$b–$c:$d"
}

/** A bounded fallback for a first gesture when a large meter projection is not ready.
 * The raw signature list is sorted and warmed by the host; inspect the last valid signature
 * at the current tick without rebuilding the meter/bar-label map on the UI thread. */
internal fun coldRulerTick(model:MidiProject,tick:Long,left:Long,right:Long):Long {
    val signatures=model.timeSignatureEvents()
    var low=0;var high=signatures.size
    while(low<high){
        val mid=(low+high) ushr 1
        if(signatures[mid].tick<=tick)low=mid+1 else high=mid
    }
    var i=low-1
    val limit=(i-63).coerceAtLeast(0)
    while(i>=limit&&i>=0){
        val event=signatures[i--]
        val divisor=event.denominator?.takeIf{it>0}?.coerceAtMost(model.ppq*4L)?:continue
        if(event.numerator<=0)continue
        val numerator=model.ppq*4L
        val beat=numerator/divisor
        val local=Meter(event.tick,beat,numerator*event.numerator/divisor,1L,numerator,divisor,event.numerator.toLong())
        return local.tickAtBeat(local.beatAtTick(tick)).coerceIn(left,right)
    }
    // A run of malformed signatures beyond the scan budget must not invent a meter.
    if(i>=0)return tick.coerceIn(left,right)
    return ((tick/model.ppq)*model.ppq).coerceIn(left,right)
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
        val barSpacing=(meter.beatLength*meter.beatsPerBar*pxPerTick).coerceAtLeast(.00001)
        val lastBar=safeAdd(meter.firstBar,meter.beatAtTick(last)/meter.beatsPerBar)
        val needed=max(labelSpacing,labelWidth(lastBar)+labelGap).toDouble()
        val labelStride=rulerStride(needed/barSpacing)
        val showBeats=meter.beatLength*pxPerTick>=8.0
        val barStride=min(labelStride,rulerStride(11.0/barSpacing))
        val stride=if(showBeats)1L else (barStride*meter.beatsPerBar).coerceAtLeast(1)
        var indexBeat=meter.beatAtTick(first)/stride*stride
        var tick=meter.tickAtBeat(indexBeat)
        if(tick<first){indexBeat=safeAdd(indexBeat,stride);tick=meter.tickAtBeat(indexBeat)}
        while(tick<=last && marks.size<700){
            val strong=indexBeat%meter.beatsPerBar==0L
            val ordinal=indexBeat/meter.beatsPerBar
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
            if(indexBeat>Long.MAX_VALUE-stride)break
            indexBeat+=stride
            val next=meter.tickAtBeat(indexBeat);if(next<=tick)break;tick=next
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
private data class TapRecord(val windowPosition:Offset?,val trackId:Long,val projection:ArrangementProjection,
    val tick:Long,val clipId:Long?,val upTime:Long,val generation:Long)
private class ArrangementTapHistory{
    var previous:TapRecord?=null
    var coordinates:LayoutCoordinates?=null
}
internal fun rulerScrubTick(anchor:Long,candidate:Long,deltaX:Float,slop:Float,dragging:Boolean):Long = if(dragging||kotlin.math.abs(deltaX)>slop)candidate else anchor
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
    cache:ArrangementCache=remember { ArrangementCache() },
    onClipChange:(ClipEdit,(Boolean)->Unit)->Unit={_,done->done(false)},
    onCreateClip:(Long,Long)->Unit={_,_->},
    onOpenClip:((MidiClip,Long?)->Unit)?=null,
    onAddChannelTrack:(Int)->Unit={},
    onOpenSustain:(Int)->Unit={},
    recordingPreview:()->List<NewMidiNote> = {emptyList()},
    recordingTrack:Long?=null,
    recordingChannel:Int?=null,
    recordingStartTick:Long=0L,
    interactionLocked:Boolean=false,
    selectedChannel:Int?=null,
    onDismissContext:()->Unit={},
    accessibleMarker:()->Long={playhead},
    selectedClip:MidiClip?=null,onChooseClip:(MidiClip?)->Unit={},
    pasteVisual:PasteVisual?=null,onPlacePaste:(Long,Long)->Unit={_,_->},
    onResizeExact:()->Unit={},onSelectionFrame:(MidiSelectionBounds?)->Unit={},editGrid:Long=0L,
    onHydrateClipSelection:(MidiClip,Set<Long>)->Unit={_,_->},
    onBeginRulerPan:()->Unit={}
) {
    // Expensive content projection and exact note index are tied to project revision, not playhead.
    val projection=remember(model.noteIndex,cache){cache.read(model)}
    val meterData=remember(projection){mutableStateOf(projection.initialMeters(),referentialEqualityPolicy())}
    LaunchedEffect(projection){
        meterData.value=projection.cachedMeters ?: withContext(Dispatchers.Default){projection.prepareMeters()}
    }
    val selectScope=rememberCoroutineScope()
    val ticket=remember{longArrayOf(0L)}
    val input by rememberUpdatedState(ArrangementInput(model,selected,trackId,leftTick.coerceAtLeast(0),visibleTicks.coerceAtLeast(1),selectionMode,canPaste,projection))
    val viewportChange by rememberUpdatedState(onViewportChange)
    val createClip by rememberUpdatedState(onCreateClip)
    val openClip by rememberUpdatedState(onOpenClip)
    val clipChange by rememberUpdatedState(onClipChange)
    val chosenClip by rememberUpdatedState(selectedClip)
    val chooseClip by rememberUpdatedState(onChooseClip)
    val placement by rememberUpdatedState(pasteVisual)
    val place by rememberUpdatedState(onPlacePaste)
    val frameChosen by rememberUpdatedState(onSelectionFrame)
    val hydrateClip by rememberUpdatedState(onHydrateClipSelection)
    var ghostDrag by remember{mutableStateOf<PasteVisual?>(null)}
    var dragClip by remember{mutableStateOf<ClipGesture?>(null)}
    val currentPlayhead by rememberUpdatedState(playheadProvider)
    val choose by rememberUpdatedState(onSelectTrack)
    val openTrackAction by rememberUpdatedState(onOpenTrack)
    val openAt by rememberUpdatedState(onOpenTrackAt)
    val select by rememberUpdatedState(onSelectNotes)
    val context by rememberUpdatedState(onContext)
    val markerDescription by rememberUpdatedState(accessibleMarker)
    val dismissContext by rememberUpdatedState(onDismissContext)
    val seek by rememberUpdatedState(onSeek)
    val pan by rememberUpdatedState(onPan)
    val beginRulerPan by rememberUpdatedState(onBeginRulerPan)
    val zoom by rememberUpdatedState(onZoom)
    val addTrack by rememberUpdatedState(onAddTrack)
    val addSibling by rememberUpdatedState(onAddChannelTrack)
    val openPedal by rememberUpdatedState(onOpenSustain)
    val isLocked by rememberUpdatedState(interactionLocked||recordingChannel!=null)
    val currentRecording by rememberUpdatedState(recordingPreview)

    val density=LocalDensity.current
    val contextForDiagnostics=LocalContext.current
    val traceTaps=remember(contextForDiagnostics){
        (contextForDiagnostics.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)!=0&&
            (android.os.Build.FINGERPRINT.contains("generic")||android.os.Build.FINGERPRINT.contains("emulator")||android.os.Build.HARDWARE.contains("ranchu"))
    }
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
    // Layout changes can replace the pointer-input coroutine between two taps.
    // Retain only the last completed tap in a stable window coordinate space.
    val tapHistory=remember{ArrangementTapHistory()}
    var liveFrame by remember{mutableStateOf<GestureFrame?>(null)}
    var fixedFrame by remember(projection){mutableStateOf<TrackFrame?>(null,referentialEqualityPolicy())}
    // Edits (including snap) invalidate the frame; selection-only updates keep the frame in place.
    LaunchedEffect(projection) { ticket[0]++;fixedFrame=null }
    LaunchedEffect(IdentityKey(selected)) {
        if(fixedFrame?.ids!==selected) fixedFrame=null
    }

    BoxWithConstraints(modifier.fillMaxSize().background(SurfaceDark)) {
        val usable=usableWorkspaceDp(maxWidth.value,leadingInset.value,with(density){trailingInsetPx.toDp().value})
        val railWidth=arrangementRailDp(usable,density.fontScale).dp+leadingInset
        val rowHeight=arrangementRowDp((maxHeight-topInset).value,density.fontScale).dp
        val paint=remember(density){Paint(Paint.ANTI_ALIAS_FLAG).apply{textSize=with(density){11.sp.toPx()};color=android.graphics.Color.LTGRAY}}
        val metric=paint.fontMetrics
        val rulerHeight=maxOf(30.dp,with(density){(metric.descent-metric.ascent).toDp()}+14.dp)+topInset
        val labelBaseline=topInsetPx+with(density){3.dp.toPx()}-metric.ascent
        val railPx=with(density){railWidth.toPx()}
        val rowPx=with(density){rowHeight.toPx()}
        val rulerPx=with(density){rulerHeight.toPx()}
        val fullWidth=with(density){maxWidth.toPx()}.coerceAtLeast(1f)
        val fullHeight=with(density){maxHeight.toPx()}.coerceAtLeast(1f)
        val labelSpacingPx=with(density){44.dp.toPx()}
        val labelInsetPx=with(density){4.dp.toPx()}
        val labelGapPx=with(density){12.dp.toPx()}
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
        fun desktopArrange(motion:DesktopMotion,fraction:Float){
            if(isLocked || dragClip!=null || ghostDrag!=null)return
            // A wheel/remote navigation cancels obsolete context lookup and tap pairing.
            ++ticket[0];tapHistory.previous=null;dismissContext()
            val old=viewport.value
            val x=fraction.coerceIn(0f,1f)
            val zoomed=focalViewport(input.model,old,x,x,1f,motion.timeZoom.toFloat())
            val next=limitViewport(input.model,zoomed.left+zoomed.visible*motion.timePan,zoomed.visible.toDouble())
            if(motion.rowPan!=0.0)railScroll.dispatchRawDelta((motion.rowPan*(fullHeight-rulerPx).coerceAtLeast(rowPx)).toFloat())
            if(next!=old){
                viewport.value=next;dismissContext();beginRulerPan()
                viewportChange?.invoke(next.left,next.visible)?:pan(next.left-old.left)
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
        val prepared=remember{mutableStateOf<PreparedArrangement?>(null,referentialEqualityPolicy())}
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
                                DisplayClip(it.start,it.end,block!=null && block.notes.isNotEmpty() && selected.size>=block.notes.size && selected.containsAll(block.noteIds),block?.clip?.id)
                            }
                            val sample=projection.model.playbackView().noteIndex.preview(id,request.left,request.right,maxItems=request.budget)
                            val ch=projection.model.sustainChannelForTrack(id)
                            val pedal=if(ch==null || spans.isEmpty())emptyList()else {
                                val cols=request.budget.coerceIn(16,512)
                                buildList{
                                    var lastValue=-1
                                    for(column in 0..cols){
                                        val tick=request.left+((request.right-request.left).toDouble()*column/cols).toLong()
                                        val value=projection.model.playbackView().controlIndex.valueAt(ch,64,tick)
                                        if(value!=lastValue||column==cols){add(tick to value);lastValue=value}
                                    }
                                }
                            }
                            put(id,PreparedRow(row.keyRange,spans,sample,pedal,row.blocks.isEmpty()))
                        }
                    }
                    PreparedArrangement(projection,request,rows)
                }
                prepared.value=next
                if(dragClip!=null&&next.projection===projection){
                    val d=dragClip!!
                    if(projection.model.clipsForTrack(d.clip.trackId).any{it.id==d.clip.id&&it.startTick==d.start&&it.endTick==d.end})dragClip=null
                }
            }
        }
        // The tap resolves to the line at or immediately before it. Insertion/seek share
        // the same target, including a tiny pixel tolerance for landing on a line itself.
        fun lineAt(tick:Long):Long{
            val v=viewport.value
            val tolerance=(v.visible.toDouble()/(fullWidth-railPx).coerceAtLeast(1f)*.5).roundToLong()
            val m=marks.value.lastOrNull{it.tick<=safeAdd(tick,tolerance)}
            // A metadata-heavy song can still be loading grid labels. Do not send a
            // center tap to zero while that worker is running: use the local meter at
            // the touched position. The full displayed cadence takes over when ready.
            return m?.tick?.coerceAtLeast(v.left)
                ?: marks.value.firstOrNull()?.tick?.coerceAtMost(safeAdd(v.left,v.visible))
                ?: coldRulerTick(model,tick,v.left,safeAdd(v.left,v.visible))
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
                        .semantics{contentDescription="Timeline ruler. Tap to seek. Drag the playhead to scrub or drag elsewhere to scroll.";stateDescription="Grid tick "+markerDescription()}
                        .dawWheel(pitches=false){motion,anchor->
                            if(isLocked) false else {
                                // A time ruler has no vertical value axis: a plain wheel
                                // scrolls time there, while the body scrolls track rows.
                                val time=motion.copy(timePan=motion.timePan+motion.rowPan,rowPan=0.0)
                                desktopArrange(time,anchor.point.x/anchor.size.width.coerceAtLeast(1));true
                            }
                        }
                        .pointerInput(topInsetPx,marks,fullWidth,railPx) {
                            // Tap and drag share one owner. Both needle layers read the same value
                            // from first down; no competing detector can leave the prior marker.
                            awaitEachGesture {
                                val down=awaitFirstDown(requireUnconsumed=false)
                                if(down.position.y<topInsetPx||isLocked)return@awaitEachGesture
                                ++ticket[0];tapHistory.previous=null
                                dismissContext()
                                val initial=viewport.value
                                val g=currentGeometry(size.width.toFloat(),size.height.toFloat())
                                fun at(p:Offset)=lineAt(g.tickAt(p.x))
                                val anchorTick=at(down.position)
                                val scrub=touchesRulerPlayhead(down.position.x,g.x(currentPlayhead()),0f,g.width,18.dp.toPx())
                                var dragging=false
                                var accepted=false
                                if(scrub)scrubTick.value=anchorTick
                                down.consume()
                                try {
                                    while(true) {
                                        val event=awaitPointerEvent()
                                        if(event.changes.size!=1)break
                                        val c=event.changes.first()
                                        if(c.id!=down.id || c.isConsumed)break
                                        val dx=c.position.x-down.position.x
                                        if(!dragging&&abs(dx)>viewConfiguration.touchSlop){
                                            dragging=true
                                            if(!scrub)beginRulerPan()
                                        }
                                        if(dragging&&!scrub){
                                            viewportGesture.active=true
                                            val left=rulerPanLeft(initial.left.toDouble(),initial.visible.toDouble(),g.width,down.position.x,c.position.x)
                                            viewport.value=limitViewport(input.model,left,initial.visible.toDouble())
                                        }else if(scrub){
                                            scrubTick.value=rulerScrubTick(anchorTick,at(c.position),dx,viewConfiguration.touchSlop,dragging)
                                        }
                                        c.consume()
                                        if(!c.pressed){
                                            accepted=true
                                            if(!dragging||scrub)seek(if(dragging)at(c.position)else anchorTick)
                                            break
                                        }
                                    }
                                }finally {
                                    scrubTick.value=null
                                    if(dragging&&!scrub){
                                        viewportGesture.active=false
                                        if(!accepted)viewport.value=initial
                                        else if(viewport.value!=initial){
                                            val v=viewport.value
                                            viewportChange?.invoke(v.left,v.visible)?:pan(v.left-initial.left)
                                        }
                                    }
                                }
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
                            if(mark.bar!=null)drawContext.canvas.nativeCanvas.drawText(mark.bar.toString(),x+labelInsetPx,labelBaseline,paint)
                        }
                    }
                    // Playhead-only invalidation: no ruler/grid rebuilding while playing.
                    Canvas(Modifier.matchParentSize().graphicsLayer()){
                        val g=currentGeometry(size.width,size.height)
                        val head=scrubTick.value?:currentPlayhead()
                        if(head in g.left..g.right){
                            val x=g.x(head)
                            val r=4.dp.toPx();val tip=size.height
                            drawPath(Path().apply{moveTo(x-r,tip-r*1.4f);lineTo(x+r,tip-r*1.4f);lineTo(x,tip);close()},Color.White)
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
                        val alias=model.pedalLaneForTrack(track.id)?.takeIf{it!=track.id}
                        val trackTitle=if(alias!=null)"Shared pedal source" else track.name.ifBlank{"Track ${index+1}"}
                        val ch=track.channelNumbers.singleOrNull()
                        val rowColor=trackColor(ch?:index)
                        val showTrackContext={
                            if(traceTaps)android.util.Log.d("MiniDawClipTarget","rail track=${track.id} locked=$isLocked current=${input.projection===projection}")
                            if(!isLocked&&input.projection===projection){
                                val gen=++ticket[0]
                                fixedFrame=null;chooseClip(null);choose(track.id);select(emptySet())
                                if(alias!=null){model.sustainChannelForTrack(alias)?.let(openPedal)}else{
                                    val t=lineAt(currentPlayhead())
                                    val y=(rulerPx+index*rowPx-scrollPx()+rowPx*.5f)/fullHeight
                                    fun publishRail(c:MidiClip?,mode:String){
                                        if(input.projection===projection&&ticket[0]==gen&&!isLocked){
                                            context(ArrangementContext(track.id,t,emptySet(),railAnchor.coerceIn(0f,1f),y.coerceIn(0f,1f),c))
                                            if(traceTaps)android.util.Log.d("MiniDawClipTarget","rail context g=$gen track=${track.id} marker=$t clip=${c?.id} mode=$mode")
                                        }
                                    }
                                    // More/track options do not need a note projection. A ready
                                    // row or small explicit layout resolves exact ownership now,
                                    // including the freshly committed recording take and gaps.
                                    val ready=projection.readyRow(track.id)
                                    val explicit=if(ready==null)explicitRailClip(model.clipLayout,track.id,t)else null
                                    when{
                                        ready!=null->publishRail(ready.blockAt(t)?.clip,"warm")
                                        explicit!=null->publishRail(explicit.clip,"explicit")
                                        else->selectScope.launch {
                                            val c=withContext(Dispatchers.Default){projection.row(track.id).blockAt(t)?.clip}
                                            publishRail(c,"worker")
                                        }
                                    }
                                }
                            }
                        }
                        Box(
                            Modifier.fillMaxWidth().height(rowHeight)
                                .background(if(isChosen)Color(0xFF1B1B1D) else Panel)
                                .dawFocusOutline()
                                .combinedClickable(
                                    role=Role.Button,
                                    enabled=!interactionLocked && recordingChannel==null,
                                    onClickLabel="Track options",
                                    onLongClickLabel="Track options",
                                    onClick=showTrackContext,
                                    onLongClick=showTrackContext,
                                    onDoubleClick={if(!isLocked){
                                        fixedFrame=null;dismissContext();choose(track.id)
                                        if(alias!=null){model.sustainChannelForTrack(alias)?.let(openPedal)}else{
                                        val gen=++ticket[0];val at=currentPlayhead()
                                        selectScope.launch {
                                            val block=withContext(Dispatchers.Default){projection.row(track.id).blockAt(at)}
                                            if(input.projection===projection&&ticket[0]==gen&&!isLocked){
                                                if(block!=null){if(openClip!=null)openClip?.invoke(block.clip,null)else openAt(track.id,at)}
                                            }
                                        }
                                        }
                                    }}
                                ).semantics {
                                    contentDescription="Track ${index+1}: $trackTitle"
                                    this.selected=isChosen
                                    stateDescription=listOfNotNull(if(isChosen)"Selected" else "Not selected",ch?.let{"Channel ${it+1}"}).joinToString(", ")
                                    customActions=listOfNotNull(
                                        if(track.channelNumbers.isNotEmpty())CustomAccessibilityAction("Add clip at playhead") {
                                            if(!isLocked){fixedFrame=null;choose(track.id);if(alias==null)createClip(track.id,lineAt(currentPlayhead()))else model.sustainChannelForTrack(alias)?.let(openPedal)};true
                                        }else null,
                                        CustomAccessibilityAction("Select all track notes") {
                                            val generation=++ticket[0]
                                            selectScope.launch {
                                                val ids=withContext(Dispatchers.Default){projection.row(track.id).allIds()}
                                                if(!isLocked&&input.projection===projection && ticket[0]==generation) {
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
                                DawIcon(if(model.sustainChannelForTrack(track.id)!=null)DawGlyph.AUDIO_LINES else DawGlyph.PIANO,Modifier.size(18.dp),rowColor)
                                Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(1.dp)){
                                    // Channel is the instrument/routing parent; the authored track
                                    // name remains beneath it and SMF row order never changes.
                                    if(ch!=null)Text("CH ${ch+1}",fontSize=10.sp,lineHeight=12.sp,color=TextMuted,
                                        maxLines=1,overflow=TextOverflow.Ellipsis)
                                    Text(trackTitle,color=if(isChosen)Color.White else Color(0xFFD3D3D5),
                                        fontSize=12.sp,lineHeight=14.sp,fontWeight=if(isChosen)FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines=if(ch!=null)1 else 2,overflow=TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    val candidates=model.tracks.firstOrNull{it.id==trackId}?.channelNumbers.orEmpty()
                    val chosenChannel=selectedChannel?.takeIf{it in candidates}?:candidates.singleOrNull()
                    if(chosenChannel!=null)item(key="channel-actions"){
                        Column(Modifier.fillMaxWidth().padding(start=leadingInset+8.dp,end=4.dp)){
                            Text("CH "+(chosenChannel+1),color=TextMuted,fontSize=10.sp)
                            Box(Modifier.fillMaxWidth().heightIn(min=48.dp).dawFocusOutline().clickable(enabled=!interactionLocked && recordingChannel==null,role=Role.Button){addSibling(chosenChannel)}
                                .semantics{contentDescription="Add track to channel "+(chosenChannel+1)},contentAlignment=Alignment.CenterStart){Text("+ Track",color=Color.White,fontSize=12.sp)}
                            // A dedicated row or the visible imported-CC64 strip already opens the pedal.
                            if(model.sustainTrackForChannel(chosenChannel)==null&&!model.controlIndex.hasController(chosenChannel,64)){
                                Box(Modifier.fillMaxWidth().heightIn(min=48.dp).dawFocusOutline().clickable(enabled=!interactionLocked&&recordingChannel==null,role=Role.Button){openPedal(chosenChannel)}
                                    .semantics{contentDescription="Sustain Pedal for channel "+(chosenChannel+1)},contentAlignment=Alignment.CenterStart){Text("+ Pedal",color=Color.White,fontSize=12.sp)}
                            }
                        }
                    }
                    item(key="add-track"){
                    Row(
                        Modifier.fillMaxWidth().height(52.dp).semantics{contentDescription="Add channel"}.dawFocusOutline().clickable(enabled=!interactionLocked && recordingChannel==null,role=Role.Button,onClickLabel="Add channel",onClick={addTrack()}).padding(start=leadingInset+12.dp,end=12.dp),
                        verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(8.dp)
                    ) {
                        DawIcon(DawGlyph.PLUS,Modifier.size(20.dp),DawChrome.Ink)
                        Text("Add channel",fontSize=12.sp,color=Color.White,maxLines=1)
                    }
                    }
                }

                Box(Modifier.weight(1f).fillMaxHeight().background(SurfaceDark)) {
                    // Main track surface: one viewport with virtualized rows and actual note projections.
                    Canvas(
                        Modifier.fillMaxSize().graphicsLayer()
                            .onGloballyPositioned{tapHistory.coordinates=it}
                            .semantics {
                                contentDescription="MIDI arrangement. Double tap a track to edit. Hold and drag a selection frame."
                                editorViewport=EditorViewportEvidence(viewport.value.left.toDouble(),viewport.value.visible.toDouble())
                                selectedClip?.let{stateDescription="Selected clip ticks ${it.startTick} to ${it.endTick}, end exclusive"}
                                customActions=listOf(
                                    CustomAccessibilityAction("Zoom timeline in"){zoom(-1);true},
                                    CustomAccessibilityAction("Zoom timeline out"){zoom(1);true},
                                    CustomAccessibilityAction("Open selected track"){openTrackAction(trackId);true},
                                    CustomAccessibilityAction("Selected track options"){
                                        val ids=selected
                                        context(ArrangementContext(trackId,viewport.value.left,ids,.5f,.5f));true
                                    }
                                )+if(selectedClip!=null)listOf(CustomAccessibilityAction("Resize selected clip (exact values)"){onResizeExact();true})else emptyList()
                            }
                            .dawWheel(pitches=false){motion,anchor->
                                if(isLocked)false else{desktopArrange(motion,anchor.point.x/anchor.size.width.coerceAtLeast(1));true}
                            }
                            .dawCanvasKeys(pitches=false,enabled=!interactionLocked&&recordingChannel==null,
                                onMotion={desktopArrange(it,.5f)},onActivate={if(!isLocked&&placement==null&&dragClip==null&&ghostDrag==null)openTrackAction(input.trackId)})
                            .pointerInput(rowPx,railPx,fullWidth,fullHeight) {
                                coroutineScope {
                                    awaitEachGesture {
                                        val down=awaitFirstDown(requireUnconsumed=false)
                                        val now=input
                                        val generation=++ticket[0]
                                        val lastTap=tapHistory.previous
                                        tapHistory.previous=null
                                        if(down.isConsumed)return@awaitEachGesture
                                        val downWindow=tapHistory.coordinates?.takeIf{it.isAttached}
                                            ?.localToWindow(down.position)?.takeIf{it.x.isFinite()&&it.y.isFinite()}
                                        val initialViewport=viewport.value
                                        val g=ArrangementGeometry(size.width.toFloat(),size.height.toFloat(),initialViewport.left,initialViewport.visible,rowPx,scrollPx(),now.model.tracks.size)
                                        val from=down.position
                                        val rowIndex=g.rowAt(from.y)
                                        val rawTick=g.tickAt(from.x)
                                        val rowId=rowIndex?.let{now.model.tracks[it].id}
                                        val p=placement
                                        if(p!=null&&!isLocked&&rowIndex!=null){
                                            val originRow=now.model.tracks.indexOfFirst{it.id==p.trackId}
                                            var last=down;var moved=false;var cancelled=false;var dt=0L;var target=p.trackId;var pinched=false
                                            try{
                                                while(last.pressed||pinched){
                                                    val event=awaitPointerEvent()
                                                    val pressed=event.changes.count{it.pressed}
                                                    if(pressed>=2){
                                                        pinched=true;ghostDrag=null;viewportGesture.active=true
                                                        val pc=event.calculateCentroid(useCurrent=false);val nc=event.calculateCentroid(useCurrent=true)
                                                        if(pc.x.isFinite()&&nc.x.isFinite())viewport.value=focalViewport(now.model,viewport.value,pc.x,nc.x,g.width,event.calculateZoom())
                                                        event.changes.forEach{it.consume()};continue
                                                    }
                                                    if(pinched){
                                                        event.changes.forEach{it.consume()}
                                                        if(pressed==0)break else continue
                                                    }
                                                    val next=event.changes.firstOrNull{it.id==down.id}
                                                    if(next==null||next.isConsumed){cancelled=true;break}
                                                    last=next
                                                    if((next.position-from).getDistance()>viewConfiguration.touchSlop)moved=true
                                                    if(moved){
                                                        dt=((next.position.x-from.x)/g.scale).roundToLong()
                                                        val r=(originRow+g.clampedRow(next.position.y)-rowIndex).coerceIn(0,now.model.tracks.lastIndex)
                                                        target=now.model.tracks[r].id
                                                        ghostDrag=p.copy(trackId=target,tick=safeAdd(p.tick,maxOf(0L,dt)).let{if(dt<0)(p.tick+dt).coerceAtLeast(0L)else it},valid=null)
                                                    }
                                                    next.consume()
                                                }
                                                if(pinched){
                                                    val v=viewport.value;if(v!=initialViewport)viewportChange?.invoke(v.left,v.visible)
                                                }else if(!cancelled){
                                                    if(moved)place(target,(p.tick+MidiFrame.snapDelta(dt,editGrid)).coerceAtLeast(0L))
                                                    else place(checkNotNull(rowId),if(editGrid>0)MidiFrame.snapTick(rawTick,editGrid)else rawTick)
                                                }
                                            }finally{ghostDrag=null;viewportGesture.active=false}
                                            return@awaitEachGesture
                                        }
                                        val directClip=rowId?.let{id->now.projection.readyRow(id)?.blockAt(rawTick)?.clip
                                            ?:now.model.clipsForTrack(id).firstOrNull{rawTick in it.startTick until it.endTick}}
                                        val selectedOnRow=chosenClip?.takeIf{it.trackId==rowId&&(directClip==null||directClip.id==it.id)}
                                        val selectedPart=selectedOnRow?.let{c->
                                            val y=g.y(checkNotNull(rowIndex))
                                            hitResizeBracket(Rect(g.x(c.startTick),y+8.dp.toPx(),g.x(c.endTick),y+g.row-8.dp.toPx()),from,14.dp.toPx())
                                        }
                                        val exactClip=if(selectedPart!=null)selectedOnRow else directClip
                                        val sameTarget=lastTap!=null&&generation==lastTap.generation+1&&rowId==lastTap.trackId&&
                                            now.projection===lastTap.projection&&lastTap.clipId==exactClip?.id &&
                                            (exactClip!=null||lastTap.tick==lineAt(rawTick))
                                        val previousWindow=lastTap?.windowPosition
                                        val doubleCandidate=sameTarget && exactClip!=null && lastTap!=null &&
                                            downWindow!=null&&previousWindow!=null&&
                                            isWindowDoubleTap(previousWindow.x,previousWindow.y,downWindow.x,downWindow.y,
                                                down.uptimeMillis-lastTap.upTime,viewConfiguration.doubleTapTimeoutMillis,tapDistance)
                                        if(traceTaps)android.util.Log.d("MiniDawClipTarget","down g=$generation x=${from.x} y=${from.y} window=$downWindow previousWindow=$previousWindow tick=$rawTick row=$rowIndex clip=${directClip?.id} range=${directClip?.startTick}..${directClip?.endTick} grip=$selectedPart double=$doubleCandidate")
                                        if(!sameTarget)dismissContext()
                                        var last=down
                                        var moved=false
                                        var released=false
                                        var pinching=false
                                        var zoomAccum=1f

                                        fun showContextAt(p:Offset,directHint:MidiClip?=null) {
                                            if(input.model!==now.model||isLocked)return
                                            val i=g.rowAt(p.y) ?: return
                                            val id=now.model.tracks[i].id
                                            val alias=now.model.pedalLaneForTrack(id)?.takeIf{it!=id}
                                            if(alias!=null){dismissContext();now.model.sustainChannelForTrack(alias)?.let(openPedal);return}
                                            val tick=g.tickAt(p.x)
                                            fixedFrame?.takeIf{tick in it.startTick..it.endTick&&i in it.firstRow..it.lastRow}?.let{frame->
                                                val firstId=now.model.tracks[frame.firstRow].id
                                                if(now.trackId!=firstId)choose(firstId);chooseClip(null);select(frame.ids)
                                                frameChosen(MidiSelectionBounds(frame.startTick,frame.endTick,null,null,firstId,now.model.tracks[frame.lastRow].id))
                                                context(anchor(firstId,frame.startTick,frame.ids,p).copy(pasteTick=tick))
                                                return
                                            }
                                            val marker=lineAt(tick)
                                            val direct=directHint?.takeIf{it.trackId==id&&tick in it.startTick until it.endTick}
                                                ?:now.model.clipsForTrack(id).firstOrNull{tick in it.startTick until it.endTick}
                                            // Exact clip bodies have immutable ownership at UP. Publish the
                                            // real target synchronously before worker note hydration; otherwise a
                                            // rapid adjacent tap may leave the previous clip's Edit/Delete visible.
                                            if(direct!=null){
                                                fixedFrame=null;if(now.trackId!=id)choose(id);select(emptySet());chooseClip(direct)
                                                context(anchor(id,marker,emptySet(),p).copy(clip=direct,pasteTick=tick))
                                                if(traceTaps)android.util.Log.d("MiniDawClipTarget","context g=$generation tick=$tick marker=$marker clip=${direct.id} range=${direct.startTick}..${direct.endTick}")
                                            }
                                            val tolerance=(3.dp.toPx()/g.scale).roundToLong().coerceAtLeast(1L)
                                            selectScope.launch {
                                                val (block,ids)=withContext(Dispatchers.Default){
                                                    val b=now.projection.row(id).blockAt(tick,if(direct==null)tolerance else 0L)
                                                    b to (b?.noteIds?:emptySet())
                                                }
                                                if(input.projection===now.projection && ticket[0]==generation) {
                                                    if(direct!=null){
                                                        if(block?.clip==direct&&ids.isNotEmpty())hydrateClip(direct,ids)
                                                    }else{
                                                        fixedFrame=null;if(now.trackId!=id)choose(id);select(ids);chooseClip(block?.clip)
                                                        context(anchor(id,marker,ids,p).copy(clip=block?.clip,pasteTick=tick))
                                                    }
                                                }
                                            }
                                        }

                                        var cancelled=false
                                        val quick=withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                            while(!released && !moved && !pinching) {
                                                val event=awaitPointerEvent()
                                                if(event.changes.count{it.pressed}>1) {pinching=true;break}
                                                val c=event.changes.firstOrNull{it.id==down.id}
                                                if(c==null||c.isConsumed){cancelled=true;break}
                                                last=c
                                                if(!c.pressed)released=true
                                                if((c.position-from).getDistance()>viewConfiguration.touchSlop)moved=true
                                            }
                                            true
                                        }
                                        if(cancelled)return@awaitEachGesture
                                        if(released && !moved) {
                                            if(rowIndex!=null && !isLocked && input.projection===now.projection && ticket[0]==generation) {
                                                if(doubleCandidate) {
                                                    // The exact target was resolved before the gesture began, using
                                                    // the immutable model even if its display projection is still loading.
                                                    // Do not introduce a second asynchronous lookup after a valid double tap.
                                                    val id=now.model.tracks[rowIndex].id
                                                    val c=exactClip
                                                    if(c!=null && input.projection===now.projection && ticket[0]==generation && !isLocked){
                                                        fixedFrame=null;dismissContext();choose(id);chooseClip(c)
                                                        // Commit the same marker chosen by the first tap, whether
                                                        // its asynchronous context lookup completed or was superseded.
                                                        val marker=checkNotNull(lastTap).tick.coerceIn(c.startTick,c.endTick-1)
                                                        if(openClip!=null)openClip?.invoke(c,marker)else openAt(id,marker)
                                                    }
                                                } else {
                                                    val record=TapRecord(downWindow,now.model.tracks[rowIndex].id,now.projection,lineAt(rawTick),exactClip?.id,last.uptimeMillis,generation)
                                                    tapHistory.previous=record
                                                    chooseClip(exactClip)
                                                    if(selectedPart==null)showContextAt(from,directClip)
                                                }
                                            }
                                            return@awaitEachGesture
                                        }
                                        val held=quick==null
                                        if(moved||held||pinching)dismissContext()
                                        val selecting=!isLocked && !pinching && rowIndex!=null && selectedPart==null && (held || now.selectionMode)
                                        val candidate=if(!isLocked&&!selecting&&!pinching&&moved && abs(last.position.x-from.x)>=abs(last.position.y-from.y))exactClip else null
                                        val dragPart=candidate?.let{c->
                                            val w=(g.x(c.endTick)-g.x(c.startTick)).coerceAtLeast(1f)
                                            val edge=min(14.dp.toPx(),w*.24f)
                                            when{selectedPart==NoteTransform.LEFT->DragPart.LEFT;selectedPart==NoteTransform.RIGHT->DragPart.RIGHT;from.x-g.x(c.startTick)<=edge->DragPart.LEFT;g.x(c.endTick)-from.x<=edge->DragPart.RIGHT;else->DragPart.MOVE}
                                        }
                                        val neighbors=candidate?.let{c->
                                            // Exact clip neighbours are needed once per gesture; never rely
                                            // on a decimated/warmed drawing sample for interaction.
                                            val row=now.model.clipsForTrack(c.trackId)
                                            (row.filter{it.id!=c.id&&it.endTick<=c.startTick}.maxOfOrNull{it.endTick}?:0L) to
                                                (row.filter{it.id!=c.id&&it.startTick>=c.endTick}.minOfOrNull{it.startTick}?:0x0fffffffL)
                                        }
                                        fun previewClip(x:Float,snapDrop:Boolean=false){
                                            val c=candidate?:return
                                            val (minStart,maxEnd)=neighbors?:return
                                            val raw=((x-from.x)/g.scale).roundToLong()
                                            val d=if(snapDrop)MidiFrame.snapDelta(raw,editGrid)else raw
                                            val shifted=c.startTick.toDouble()+d
                                            val length=c.endTick-c.startTick
                                            val pedal=now.model.sustainChannelForTrack(c.trackId)!=null
                                            val leftLimit=if(pedal)maxOf(minStart,c.offset,c.timelineAt(c.sourceStart))else minStart
                                            val rightLimit=if(pedal)minOf(maxEnd,c.timelineAt(c.sourceEnd),c.timelineAt(0x0fffffffL))else maxEnd
                                            val pair=when(dragPart){
                                                DragPart.MOVE->{val a=shifted.roundToLong().coerceIn(minStart,maxEnd-length);a to a+length}
                                                DragPart.LEFT->shifted.roundToLong().coerceIn(leftLimit,c.endTick-1) to c.endTick
                                                DragPart.RIGHT->c.startTick to (c.endTick.toDouble()+d).roundToLong().coerceIn(c.startTick+1,rightLimit)
                                                null->return
                                            }
                                            dragClip=ClipGesture(c,dragPart,pair.first,pair.second)
                                        }
                                        if(candidate!=null){chooseClip(candidate);previewClip(last.position.x)}
                                        var committed=false
                                        var end=last.position
                                        var previous=from
                                        var panRemainder=0.0
                                        viewportGesture.active=true
                                        val horizontal=abs(end.x-from.x)>=abs(end.y-from.y)
                                        if(selecting) {
                                            fixedFrame=null;chooseClip(null)
                                            liveFrame=GestureFrame(from,end)
                                        }
                                        try {
                                            while(last.pressed || pinching) {
                                                val event=awaitPointerEvent()
                                                val pressed=event.changes.count{it.pressed}
                                                if(pressed>1) {
                                                    pinching=true
                                                    liveFrame=null;dragClip=null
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
                                                val c=event.changes.firstOrNull{it.id==down.id}
                                                if(c==null||c.isConsumed){cancelled=true;break}
                                                last=c
                                                end=c.position
                                                if((end-from).getDistance()>viewConfiguration.touchSlop)moved=true
                                                if(selecting) liveFrame=GestureFrame(from,end)
                                                else if(candidate!=null)previewClip(end.x)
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
                                            if(!cancelled && !pinching && candidate!=null && dragClip!=null && input.projection===now.projection){
                                                previewClip(end.x,snapDrop=true)
                                                val d=checkNotNull(dragClip)
                                                if(d.start!=candidate.startTick || d.end!=candidate.endTick){
                                                    val edit=if(d.part==DragPart.MOVE)ClipEdit.Move(candidate.trackId,candidate.id,d.start)else ClipEdit.Resize(candidate.trackId,candidate.id,d.start,d.end)
                                                    committed=true
                                                    clipChange(edit){ok->if(!ok)dragClip=null}
                                                }
                                            }
                                            if(!cancelled && !isLocked && !pinching && selecting && rowIndex!=null) {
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
                                                                for(t in tracks){
                                                                    if(now.model.clipLayout.none{it.trackId==t.id})now.model.noteIndex.query(t.id,start,rightTick).forEach{add(it.onEventId)}
                                                                    else for(c in now.model.clipsForTrack(t.id)){
                                                                        val a=maxOf(start,c.startTick);val b=minOf(rightTick,c.endTick)
                                                                        if(b>a){
                                                                            now.model.visibleClipNotes(t.id,c.id,a,b).forEach{add(it.onEventId)}
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                        }
                                                        if(input.projection===now.projection && ticket[0]==generation) {
                                                            val firstId=tracks.first().id
                                                            choose(firstId);select(ids)
                                                            fixedFrame=if(ids.isNotEmpty())TrackFrame(start,rightTick,rowA,rowB,ids)else null
                                                            frameChosen(if(ids.isNotEmpty())MidiSelectionBounds(start,rightTick,null,null,tracks.first().id,tracks.last().id)else null)
                                                            context(anchor(firstId,start,ids,endPoint))
                                                        }
                                                    }
                                                } else if(held) showContextAt(from,directClip)
                                            }
                                        } finally {
                                            liveFrame=null
                                            if(!committed)dragClip=null
                                            viewportGesture.active=false
                                            val finalViewport=viewport.value
                                            if(cancelled&&!pinching)viewport.value=initialViewport
                                            else if(input.model===now.model && finalViewport!=initialViewport)viewportChange?.invoke(finalViewport.left,finalViewport.visible)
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
                            val tint=trackColor(t.channelNumbers.singleOrNull()?:i)
                            val moving=dragClip?.takeIf{it.clip.trackId==t.id}
                            val (minKey,band)=track.keyRange
                            val top=y+8.dp.toPx();val bottom=y+g.row-8.dp.toPx()
                            if(bottom<=0f || top>=g.height || bottom<=top)continue
                            val pitchHeight=((bottom-top-5.dp.toPx())/band).coerceAtLeast(.75f)
                            clipRect(0f,max(0f,top),g.width,min(g.height,bottom)){
                                for(span in track.spans){
                                    val active=moving?.takeIf{it.clip.id==span.id}
                                    val rawX=g.x(active?.start?:span.start)
                                    val left=rawX.coerceAtLeast(0f)
                                    val right=max(rawX+2.dp.toPx(),g.x(active?.end?:span.end)).coerceAtMost(g.width)
                                    if(right<=left)continue
                                    val allSelected=span.selected
                                    val rectSize=Size(right-left,(bottom-top).coerceAtLeast(1f))
                                    drawRoundRect(tint.copy(alpha=if(allSelected).35f else .22f),Offset(left,top),rectSize,CornerRadius(3.dp.toPx()))
                                    drawRoundRect(if(allSelected)Color.White else tint.copy(alpha=.55f),Offset(left,top),rectSize,CornerRadius(3.dp.toPx()),style=Stroke(if(allSelected)1.4.dp.toPx()else 1f))
                                }
                                if(track.pedal.isNotEmpty()){
                                    val trace=Path()
                                    val points=track.pedal
                                    fun valueY(v:Int)=bottom-2.dp.toPx()-(bottom-top-4.dp.toPx())*v/127f
                                    // One bounded path for visible automation only. Translate its
                                    // source trace along with a dragged clip; no old trace in gaps.
                                    for(span in track.spans){
                                        val active=moving?.takeIf{it.clip.id==span.id}
                                        val start=maxOf(active?.start?:span.start,g.left)
                                        val end=minOf(active?.end?:span.end,g.right)
                                        if(end<=start)continue
                                        val delta=if(active?.part==DragPart.MOVE)active.start-span.start else 0L
                                        val sa=start-delta;val sb=end-delta
                                        var l=0;var r=points.size
                                        while(l<r){val mid=(l+r) ushr 1;if(points[mid].first<=sa)l=mid+1 else r=mid}
                                        var prior=valueY(points.getOrNull(l-1)?.second?:0)
                                        trace.moveTo(g.x(start),prior)
                                        while(l<points.size && points[l].first<sb){
                                            val(t,v)=points[l++];val xx=g.x(t+delta)
                                            trace.lineTo(xx,prior);prior=valueY(v);trace.lineTo(xx,prior)
                                        }
                                        trace.lineTo(g.x(end),prior)
                                    }
                                    drawPath(trace,tint,style=Stroke(1.5.dp.toPx()))
                                }
                                val ordinary=Path();val highlighted=Path()
                                for(n in track.notes){
                                    fun segment(a:Long,b:Long) {
                                    val nx=g.x(a).coerceAtLeast(0f)
                                    val ne=max(g.x(b),g.x(a)+1.1.dp.toPx()).coerceAtMost(g.width)
                                    if(ne<=nx)return
                                    val ny=(bottom-3.dp.toPx()-(n.key-minKey+1)*pitchHeight).coerceIn(top+2.dp.toPx(),bottom-2.dp.toPx())
                                    val rect=Rect(nx,ny,ne,ny+pitchHeight.coerceIn(1f,3.2.dp.toPx()))
                                    (if(n.onEventId in selected)highlighted else ordinary).addRect(rect)
                                    }
                                    val d=moving
                                    if(d==null || n.endTick<=d.clip.startTick||n.startTick>=d.clip.endTick)segment(n.startTick,n.endTick)
                                    else {
                                        if(n.startTick<d.clip.startTick)segment(n.startTick,d.clip.startTick)
                                        if(n.endTick>d.clip.endTick)segment(d.clip.endTick,n.endTick)
                                        val delta=if(d.part==DragPart.MOVE)d.start-d.clip.startTick else 0L
                                        val a=maxOf(d.start,maxOf(n.startTick,d.clip.startTick)+delta)
                                        val b=minOf(d.end,minOf(n.endTick,d.clip.endTick)+delta)
                                        if(b>a)segment(a,b)
                                    }
                                }
                                drawPath(ordinary,tint.copy(alpha=.90f))
                                drawPath(highlighted,Color.White)
                            }
                        }
                    }

                    // Real accessible control, not a canvas-only glyph or a hidden double tap.
                    // One grid-aligned bar. Remain here so either edge can be adjusted immediately.
                    val firstVisible=railScroll.firstVisibleItemIndex.coerceIn(0,model.tracks.lastIndex)
                    val lastVisible=(firstVisible+ceil((fullHeight-rulerPx)/rowPx).toInt()+1).coerceAtMost(model.tracks.lastIndex)
                    for(i in firstVisible..lastVisible){
                        val t=model.tracks[i]
                        val row=prepared.value?.rows?.get(t.id) ?: continue
                        val addClipLabel="Add clip to "+t.name.ifBlank{"Track "+(i+1)}
                        if(t.channelNumbers.isNotEmpty() && row.empty && model.clipsForTrack(t.id).isEmpty() && (model.pedalLaneForTrack(t.id)?.let{it==t.id}!=false) && recordingChannel==null){
                            val y=with(density){(i*rowPx-scrollPx()).toDp()}
                            Box(Modifier.offset(x=6.dp,y=y).height(rowHeight).width(48.dp),contentAlignment=Alignment.Center){
                                // The plus stays visible, but becomes disabled while an edit commits.
                                // Its disappearance is proof that the clip exists, not that work started.
                                Box(Modifier.size(48.dp).dawFocusOutline().clickable(enabled=!interactionLocked,role=Role.Button,onClickLabel="Add clip at playhead"){
                                    val tick=currentPlayhead()
                                    choose(t.id);createClip(t.id,if(tick in viewport.value.left..safeAdd(viewport.value.left,viewport.value.visible))lineAt(tick) else lineAt(viewport.value.left))
                                }.semantics{contentDescription=addClipLabel},contentAlignment=Alignment.Center){
                                    Text("+",color=if(interactionLocked)TextMuted else Color.White,fontSize=24.sp)
                                }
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
                        val exact=chosenClip
                        if(exact!=null&&pasteVisual==null){
                            val row=model.tracks.indexOfFirst{it.id==exact.trackId}
                            if(row>=0){
                                val live=dragClip?.takeIf{it.clip.id==exact.id&&it.clip.trackId==exact.trackId}
                                val y=g.y(row);val r=Rect(g.x(live?.start?:exact.startTick),y+8.dp.toPx(),g.x(live?.end?:exact.endTick),y+g.row-8.dp.toPx())
                                if(r.right>=0&&r.left<=size.width&&r.bottom>=0&&r.top<=size.height){
                                    drawRect(Color.White,r.topLeft,r.size,style=Stroke(1.4.dp.toPx()));resizeGrips(r)
                                }
                            }
                        }
                        val copied=ghostDrag?:pasteVisual
                        if(copied!=null){
                            val row=model.tracks.indexOfFirst{it.id==copied.trackId}
                            val ink=if(copied.valid==false)Color(0xFFD58D83)else Color.White
                            val outline=Stroke(1.5.dp.toPx(),pathEffect=PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(),3.dp.toPx())))
                            if(row>=0){
                                if(copied.clip||copied.frame){
                                    val y=g.y(row);val rect=Rect(g.x(copied.tick),y+8.dp.toPx(),g.x(safeAdd(copied.tick,copied.duration)),g.y((row+copied.rowSpan+1).coerceAtMost(model.tracks.size))-8.dp.toPx())
                                    drawRect(ink.copy(alpha=.12f),rect.topLeft,rect.size)
                                    drawRect(ink,rect.topLeft,rect.size,style=outline)
                                }
                                copied.notes.forEach{n->
                                    val r=row+n.row
                                    if(r in model.tracks.indices){
                                        val y=g.y(r);val pitch=(copied.key+n.pitch).coerceIn(0,127)
                                        val ny=y+8.dp.toPx()+(127-pitch)/127f*(g.row-18.dp.toPx())
                                        val a=g.x(safeAdd(copied.tick,n.start));val b=max(a+1f,g.x(safeAdd(copied.tick,n.end)))
                                        val rect=Rect(a,ny,b,ny+3.dp.toPx())
                                        drawRect(ink.copy(alpha=.55f),rect.topLeft,rect.size)
                                    }
                                }
                            }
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
            val mixedChannel=selectedChannel?.takeIf{model.controlIndex.hasController(it,64)&&model.sustainTrackForChannel(it)==null}
            if(mixedChannel!=null&&recordingChannel==null){
                val tint=trackColor(mixedChannel)
                val trace=remember(model,mixedChannel){mutableStateOf<List<Pair<Long,Int>>>(emptyList(),referentialEqualityPolicy())}
                LaunchedEffect(model,mixedChannel){
                    snapshotFlow{viewport.value}.conflate().collectLatest{v->
                        val prepared=withContext(Dispatchers.Default){
                            val cc=model.playbackView().controlIndex
                            val cols=((fullWidth-railPx)/4f).toInt().coerceIn(32,480)
                            buildList{
                                var last=-1
                                for(i in 0..cols){
                                    val tick=safeAdd(v.left,(v.visible.toDouble()*i/cols).roundToLong())
                                    val value=cc.valueAt(mixedChannel,64,tick)
                                    if(value!=last||i==cols){add(tick to value);last=value}
                                }
                            }
                        }
                        if(viewport.value==v)trace.value=prepared
                    }
                }
                Row(Modifier.fillMaxWidth().height(46.dp).background(Panel)
                    .clickable(enabled=!interactionLocked,role=Role.Button){openPedal(mixedChannel)}
                    .semantics{contentDescription="Existing Sustain CC64 on channel ${mixedChannel+1}"},
                    verticalAlignment=Alignment.CenterVertically){
                    Column(Modifier.width(railWidth).padding(start=leadingInset+10.dp)){
                        Text("Sustain CC64",color=tint,fontSize=12.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
                        Text("CH ${mixedChannel+1}",color=TextMuted,fontSize=10.sp)
                    }
                    Canvas(Modifier.weight(1f).fillMaxHeight()){
                        val v=viewport.value
                        fun x(t:Long)=((t-v.left).toDouble()*size.width/v.visible).toFloat()
                        val top=5.dp.toPx();val bottom=(size.height-top).coerceAtLeast(top)
                        fun y(value:Int)=bottom-(bottom-top)*value/127f
                        drawLine(Line,Offset(0f,top),Offset(size.width,top),1f)
                        drawLine(Line,Offset(0f,bottom),Offset(size.width,bottom),1f)
                        clipRect(0f,0f,size.width,size.height){
                            val data=trace.value
                            for(i in 1 until data.size){
                                val a=data[i-1];val b=data[i];val x1=x(a.first);val x2=x(b.first)
                                if(x2>x1){
                                    if(a.second>=64)drawRect(tint.copy(alpha=.22f),Offset(x1,y(a.second)),Size(x2-x1,bottom-y(a.second)))
                                    drawLine(tint,Offset(x1,y(a.second)),Offset(x2,y(a.second)),1.3.dp.toPx())
                                    drawLine(tint,Offset(x2,y(a.second)),Offset(x2,y(b.second)),1.3.dp.toPx())
                                }
                            }
                        }
                        val head=x(currentPlayhead())
                        if(head in 0f..size.width)drawLine(Color.White,Offset(head,0f),Offset(head,size.height),1.dp.toPx())
                    }
                }
            }
            if(recordingChannel!=null){
                Row(Modifier.fillMaxWidth().height(46.dp).background(Panel),verticalAlignment=Alignment.CenterVertically){
                    val tint=trackColor(recordingChannel)
                    Column(Modifier.width(railWidth).padding(start=leadingInset+10.dp)){
                        Text("Recording",color=tint,fontSize=12.sp)
                        Text("CH "+(recordingChannel+1),color=TextMuted,fontSize=10.sp)
                    }
                    Canvas(Modifier.weight(1f).fillMaxHeight().semantics{contentDescription="Live take on channel "+(recordingChannel+1)}){
                        val v=viewport.value
                        fun x(t:Long)=((t-v.left).toDouble()*size.width/v.visible).toFloat().coerceIn(0f,size.width)
                        val l=x(recordingStartTick);val r=x(currentPlayhead())
                        if(r>l){drawRect(tint.copy(alpha=.24f),Offset(l,1f),Size(r-l,size.height-2f))
                            val ns=currentRecording()
                            for(i in maxOf(0,ns.size-2048) until ns.size){
                                val n=ns[i];val a=x(n.startTick);val b=x(n.endTick)
                                if(b>a){val y=size.height*(1f-n.key/127f);drawRect(tint,Offset(a,y.coerceAtMost(size.height-2f)),Size(b-a,2f))}
                            }
                        }
                    }
                }
            }
        }
    }
}

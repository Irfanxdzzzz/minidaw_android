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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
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
import game.papiano.midieditor.midi.stablePreviewOrdinals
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
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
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
    val pasteTick:Long?=null,
    val fromRail:Boolean=false
)

internal sealed interface ClipEdit {
    val trackId:Long
    val clipId:Long
    data class Split(override val trackId:Long,override val clipId:Long,val tick:Long):ClipEdit
    data class Resize(override val trackId:Long,override val clipId:Long,val start:Long,val end:Long):ClipEdit
    data class Move(override val trackId:Long,override val clipId:Long,val start:Long,val targetTrackId:Long=trackId):ClipEdit
}
// Never a real nonnegative track, channel header or inline pedal lane.
private const val NO_DROP_ROW=-64L
private enum class DragPart { MOVE,LEFT,RIGHT }
private class DragInk(val notes:List<MidiNote>,val keyRange:Pair<Int,Int>,val tint:Color)
private data class ClipGesture(val clip:MidiClip,val part:DragPart,val start:Long,val end:Long,val target:Long?,
    val floatingTop:Float?=null,val ink:DragInk?=null,val committedFrom:ArrangementProjection?=null)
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
        return stablePreviewOrdinals(first,end,maxSpans).map { i ->
            val b=blocks[i];ClipSpan(b.start,b.end,b)
        }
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
private fun focalViewport(project:MidiProject,old:ArrangementViewport,previousX:Float,currentX:Float,width:Float,zoom:Float,window:ZoomWindow):ArrangementViewport {
    if(width<=0f || !zoom.isFinite() || zoom<=0f)return old
    val anchor=old.left.toDouble()+old.visible*(previousX/width).coerceIn(0f,1f).toDouble()
    val bounded=limitViewport(project,0.0,window.horizontalSpan(old.visible.toDouble()/zoom,project.ppq))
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

/** Input ownership token on the main thread, shared with controls outside the canvas.
 * Advancing it breaks an unfinished tap pair without discarding row selection or geometry. */
internal class ArrangementGestureSequence {
    var current=0L
        private set
    fun advance():Long=++current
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
    val projection:ArrangementProjection,val lanes:List<ArrangementLane>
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
    gestureSequence:ArrangementGestureSequence,
    modifier:Modifier=Modifier,
    onOpenTrackAt:(Long,Long)->Unit={id,_->onOpenTrack(id)},
    onViewportChange:((Long,Long)->Unit)?=null,
    playheadProvider:()->Long={playhead},
    cache:ArrangementCache=remember { ArrangementCache() },
    onClipChange:(ClipEdit,(Boolean)->Unit)->Unit={_,done->done(false)},
    onCreateClip:(Long,Long)->Unit={_,_->},
    onOpenClip:((MidiClip,Long?)->Unit)?=null,
    onChannelOptions:(Int)->Unit={},
    onTrackOptions:(Long)->Unit={},
    onOpenSustain:(Int)->Unit={}, onSustainOptions:(Int)->Unit={}, onCancelPlacement:()->Unit={},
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
    onBeginRulerPan:()->Unit={},
    projectedLanes:List<ArrangementLane>?=null,
    revealTrackId:Long?=null,onRevealTrackDone:(Long)->Unit={},
    mutedTrackIds:Set<Long> = emptySet(),onCopyClip:(MidiClip)->Unit={}
) {
    // Expensive content projection and exact note index are tied to project revision, not playhead.
    val projection=remember(model.noteIndex,cache){cache.read(model)}
    val meterData=remember(projection){mutableStateOf(projection.initialMeters(),referentialEqualityPolicy())}
    LaunchedEffect(projection){
        meterData.value=projection.cachedMeters ?: withContext(Dispatchers.Default){projection.prepareMeters()}
    }
    val contentLanes=projectedLanes?:remember(projection){arrangementLanes(model)}
    val lanes=remember(model,contentLanes){arrangementDisplayRows(model,contentLanes)}
    val overlayRows=remember(IdentityKey(lanes),IdentityKey(model.tracks)){
        lazy(LazyThreadSafetyMode.NONE){ ArrangementRowPositions(model.tracks,lanes) }
    }
    val trackNumbers=remember(contentLanes){contentLanes.filter{it.inlinePedal==null}.mapIndexed{i,track->track.id to i+1}.toMap()}
    val input by rememberUpdatedState(ArrangementInput(model,selected,trackId,leftTick.coerceAtLeast(0),visibleTicks.coerceAtLeast(1),selectionMode,canPaste,projection,lanes))
    val viewportChange by rememberUpdatedState(onViewportChange)
    val createClip by rememberUpdatedState(onCreateClip)
    val openClip by rememberUpdatedState(onOpenClip)
    val copyClip by rememberUpdatedState(onCopyClip)
    val clipChange by rememberUpdatedState(onClipChange)
    val chosenClip by rememberUpdatedState(selectedClip)
    val chooseClip by rememberUpdatedState(onChooseClip)
    val placement by rememberUpdatedState(pasteVisual)
    val place by rememberUpdatedState(onPlacePaste)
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
    val channelOptions by rememberUpdatedState(onChannelOptions)
    val openPedal by rememberUpdatedState(onOpenSustain)
    val pedalOptions by rememberUpdatedState(onSustainOptions)
    val cancelPlacement by rememberUpdatedState(onCancelPlacement)
    val trackOptions by rememberUpdatedState(onTrackOptions)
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
    val topInsetPx=cutout.getTop(density)
    val topInset=with(density){topInsetPx.toDp()}
    val railScroll=rememberLazyListState()
    val revealDone by rememberUpdatedState(onRevealTrackDone)
    LaunchedEffect(revealTrackId,lanes){
        val id=revealTrackId?:return@LaunchedEffect
        val index=lanes.indexOfFirst{it.id==id&&it.inlinePedal==null}
        if(index<0)return@LaunchedEffect
        // Only explicit row creation requests a reveal. Compose's keyed list can keep
        // the old channel-actions footer anchored after inserting a new row above it.
        // Wait for the updated list layout before checking the exact physical row.
        withFrameNanos{}
        val info=railScroll.layoutInfo
        val visible=info.visibleItemsInfo.firstOrNull{it.key==id}
        if(visible==null||visible.offset<info.viewportStartOffset||
            visible.offset+visible.size>info.viewportEndOffset)railScroll.scrollToItem(index)
        revealDone(id)
    }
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
    DisposableEffect(projection) { gestureSequence.advance();onDispose{} }

    BoxWithConstraints(modifier.fillMaxSize().background(SurfaceDark)) {
        val usable=usableWorkspaceDp(maxWidth.value,leadingInset.value,with(density){trailingInsetPx.toDp().value})
        val railWidth=arrangementRailDp(usable,density.fontScale).dp+leadingInset
        val rowHeight=arrangementRowDp((maxHeight-topInset).value,density.fontScale).dp
        val paint=remember(density){Paint(Paint.ANTI_ALIAS_FLAG).apply{textSize=with(density){11.sp.toPx()};color=android.graphics.Color.LTGRAY}}
        val metric=paint.fontMetrics
        val rulerHeight=maxOf(26.dp,with(density){(metric.descent-metric.ascent).toDp()}+8.dp)+topInset
        val labelBaseline=topInsetPx+with(density){3.dp.toPx()}-metric.ascent
        val railPx=with(density){railWidth.toPx()}
        val rowPx=with(density){rowHeight.toPx()}
        val rulerPx=with(density){rulerHeight.toPx()}
        val fullWidth=with(density){maxWidth.toPx()}.coerceAtLeast(1f)
        val zoomWindow by rememberUpdatedState(ZoomWindow(with(density){(fullWidth-railPx).toDp().value},maxHeight.value,model.geometryEndTicks))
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
            gestureSequence.advance();tapHistory.previous=null;dismissContext()
            val old=viewport.value
            val x=fraction.coerceIn(0f,1f)
            val zoomed=focalViewport(input.model,old,x,x,1f,motion.timeZoom.toFloat(),zoomWindow)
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
            return ArrangementGeometry(width,height,v.left,v.visible,rowPx,scrollPx(),lanes.size)
        }
        // The drawing thread only transforms a bounded, already prepared list of actual notes.
        // A conflated background collector has at most one active query and one latest request:
        // continuous pinch does not queue obsolete work or scan the project on the UI thread.
        val prepared=remember{mutableStateOf<PreparedArrangement?>(null,referentialEqualityPolicy())}
        fun previewRequest():PreviewRequest {
            val v=viewport.value
            val offset=scrollPx()
            val first=floor(offset/rowPx).toInt().coerceIn(0,lanes.lastIndex.coerceAtLeast(0))
            val last=ceil((offset+(fullHeight-rulerPx).coerceAtLeast(0f))/rowPx).toInt().coerceAtLeast(first).coerceAtMost(lanes.lastIndex)
            val range=previewTickRange(v.left,safeAdd(v.left,v.visible),0L)
            val budget=((fullWidth-railPx)/2f).toInt().coerceIn(160,850)
            return PreviewRequest(range.first,range.last,first,last,budget)
        }
        LaunchedEffect(projection,IdentityKey(selected),fullWidth,fullHeight,railPx,rowPx,rulerPx) {
            snapshotFlow { previewRequest() }.conflate().collect { request ->
                val next=withContext(Dispatchers.Default) {
                    val rows=buildMap {
                        for(i in request.firstRow..request.lastRow) {
                            if(lanes[i].channelOnly)continue
                            val id=lanes[i].id
                            val inline=lanes[i].inlinePedal
                            if(inline!=null){
                                val cc=projection.model.playbackView().controlIndex
                                val points=cc.pedalPreviewTrace(inline,request.left,request.right,request.budget)
                                put(id,PreparedRow(0 to 1,emptyList(),emptyList(),points,false))
                                continue
                            }
                            val row=projection.row(id)
                            val spans=row.spans(request.left,request.right,(request.budget/2).coerceIn(24,300)).map {
                                val block=it.block
                                DisplayClip(it.start,it.end,block!=null && block.notes.isNotEmpty() && selected.size>=block.notes.size && selected.containsAll(block.noteIds),block?.clip?.id)
                            }
                            val sample=projection.model.playbackView().noteIndex.preview(id,request.left,request.right,maxItems=request.budget)
                            val ch=projection.model.sustainChannelForTrack(id)
                            val pedal=if(ch==null || spans.isEmpty())emptyList()else {
                                projection.model.playbackView().controlIndex.pedalPreviewTrace(ch,request.left,request.right,request.budget)
                            }
                            put(id,PreparedRow(row.keyRange,spans,sample,pedal,row.blocks.isEmpty()))
                        }
                    }
                    PreparedArrangement(projection,request,rows)
                }
                prepared.value=next
                // A pre-scroll projection may finish after UP. Only a newer immutable
                // edit publication may replace the confirmed move's visual bridge.
                dragClip?.committedFrom?.let{old->if(next.projection!==old)dragClip=null}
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

        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().height(rulerHeight).clipToBounds().background(Panel).drawWithContent {
                drawContent()
                if (size.height >= 1f) drawRect(Line, Offset(0f, size.height - 1f), Size(size.width, 1f))
            }, verticalAlignment=Alignment.CenterVertically) {
                Spacer(Modifier.width(railWidth).fillMaxHeight())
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
                                gestureSequence.advance();tapHistory.previous=null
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

            // Keep the rail and the scrolling canvas below one opaque, stationary seam.
            // The first physical body pixel touches the ruler's antialiased tick ends;
            // leaving a moving clip behind that edge can tint it during vertical pans.
            Row(Modifier.weight(1f).fillMaxWidth().clipToBounds().drawWithContent {
                drawContent()
                if (size.height >= 1f) drawRect(Line, size = Size(size.width, 1f))
            }) {
                // Separate track gutter: identity and context only, no exposed mixer or channel controls.
                LazyColumn(
                    modifier=Modifier.width(railWidth).fillMaxHeight().background(Panel),
                    state=railScroll
                ) {
                    itemsIndexed(lanes,key={_,track->track.id}){index,track->
                        val parent=track.headerChannel
                        Row(Modifier.fillMaxWidth().height(rowHeight).background(Panel).padding(start=leadingInset)){
                            if(parent!=null){
                                Box(Modifier.weight(1f).fillMaxHeight()
                                    .dawFocusOutline().clickable(enabled=!interactionLocked&&recordingChannel==null&&pasteVisual==null,
                                        role=Role.Button,onClickLabel="Channel settings"){
                                        gestureSequence.advance();tapHistory.previous=null;chooseClip(null);select(emptySet())
                                        dismissContext();channelOptions(parent)
                                    }.semantics{
                                        contentDescription="Channel ${parent+1} settings"
                                        this.selected=parent==selectedChannel
                                    }.padding(start=4.dp),contentAlignment=Alignment.CenterStart){
                                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(3.dp)){
                                        Box(Modifier.size(width=3.dp,height=14.dp).background(trackColor(parent)))
                                        Text("CH ${parent+1}",color=DawChrome.Ink,fontWeight=FontWeight.SemiBold,fontSize=12.sp,maxLines=1,
                                            overflow=TextOverflow.Ellipsis)
                                    }
                                }
                            }
                            if(!track.channelOnly){
                                val isChosen=track.id==trackId
                                val trackTitle=track.name.ifBlank{"Track ${trackNumbers[track.id]}"}
                                val ch=track.inlinePedal?:track.channelNumbers.minOrNull()
                                val rowColor=trackColor(ch?:index).let{if(track.id in mutedTrackIds)TextMuted else it}
                                val showTrackContext={
                                    if(!isLocked&&input.projection===projection&&placement==null){
                                        gestureSequence.advance();tapHistory.previous=null;chooseClip(null);select(emptySet());dismissContext()
                                        val pedal=track.pedalChannel
                                        if(pedal!=null)pedalOptions(pedal)else trackOptions(track.id)
                                    }
                                }
                                Box(
                                    (if(parent!=null) Modifier.width(48.dp) else Modifier.fillMaxWidth()).fillMaxHeight()
                                        .background(if(isChosen)Color(0xFF1B1B1D) else Panel)
                                        .dawFocusOutline()
                                        .clickable(
                                            role=Role.Button,
                                            enabled=!interactionLocked && recordingChannel==null&&pasteVisual==null,
                                            onClickLabel=if(track.pedalChannel!=null)"Sustain options" else "Track settings",
                                            onClick=showTrackContext
                                        ).semantics {
                                            contentDescription=track.inlinePedal?.let{"Existing Sustain CC64 on channel ${it+1}"}
                                                ?:"Track ${trackNumbers[track.id]}: $trackTitle"
                                            this.selected=isChosen
                                            stateDescription=listOf(if(isChosen)"Selected" else "Not selected")
                                                .plus(track.channelNumbers.map{"Channel ${it+1}"}).plus(if(track.pedalChannel!=null)listOf("Shared sustain pedal, CC64")else if(track.id in mutedTrackIds)listOf("Muted")else emptyList()).joinToString(", ")
                                            customActions=listOfNotNull(
                                                if(track.pedalChannel!=null)CustomAccessibilityAction("Edit sustain on timeline"){
                                                    if(!isLocked&&placement==null){openPedal(track.pedalChannel);true}else false
                                                }else null,
                                                if(track.clipRow)CustomAccessibilityAction("Add clip at playhead") {
                                                    if(!isLocked&&placement==null){choose(track.id);createClip(track.id,lineAt(currentPlayhead()));true}else false
                                                }else null
                                            )
                                        }
                                ) {
                                    Canvas(Modifier.matchParentSize()) {
                                        if(isChosen) {
                                            val x=if(direction==LayoutDirection.Ltr)0f else size.width-3.dp.toPx()
                                            drawRect(rowColor,Offset(x,0f),Size(3.dp.toPx(),size.height))
                                        }
                                        drawLine(Line,Offset(0f,size.height-1f),Offset(size.width,size.height-1f),1f)
                                    }
                                    // Note rows use the timeline, not a duplicate channel label.
                                    // Keep the entire blank gutter accessible as the track settings target.
                                    if(parent!=null)DawIcon(DawGlyph.SLIDERS,Modifier.align(Alignment.Center).size(15.dp),TextMuted)
                                    if(track.pedalChannel!=null)Text("Sustain",Modifier.align(Alignment.CenterStart)
                                        .padding(start=8.dp,end=4.dp),color=TextMuted,fontSize=11.sp,maxLines=1,
                                        overflow=TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    item(key="add-channel"){
                        Box(Modifier.fillMaxWidth().heightIn(min=48.dp).dawFocusOutline()
                            .clickable(enabled=!interactionLocked&&recordingChannel==null&&lanes.count{it.headerChannel!=null}<16,
                                role=Role.Button,onClickLabel="Add channel"){
                                gestureSequence.advance();tapHistory.previous=null;dismissContext();addTrack()
                            }.semantics{contentDescription="Add channel"}.padding(start=leadingInset+8.dp,end=4.dp),
                            contentAlignment=Alignment.CenterStart){
                            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)){
                                DawIcon(DawGlyph.PLUS,Modifier.size(16.dp),DawChrome.Ink)
                                Text("Channel",color=DawChrome.Ink,fontSize=12.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
                            }
                        }
                    }
                }

                Box(Modifier.weight(1f).fillMaxHeight().clipToBounds().background(SurfaceDark)) {
                    // Main track surface: one viewport with virtualized rows and actual note projections.
                    Canvas(
                        Modifier.fillMaxSize().graphicsLayer()
                            .onGloballyPositioned{tapHistory.coordinates=it}
                            .semantics {
                                contentDescription="MIDI arrangement. Double tap a clip to edit. Tap or hold a clip for actions."
                                editorViewport=EditorViewportEvidence(viewport.value.left.toDouble(),viewport.value.visible.toDouble())
                                pasteVisual?.let{copyTarget=it.evidence()}
                                selectedClip?.let{stateDescription="Selected clip ticks ${it.startTick} to ${it.endTick}, end exclusive"}
                                customActions=listOfNotNull(
                                    CustomAccessibilityAction("Zoom timeline in"){zoom(-1);true},
                                    CustomAccessibilityAction("Zoom timeline out"){zoom(1);true},
                                    if(contentLanes.any{it.id==trackId && it.inlinePedal==null})CustomAccessibilityAction("Edit clip at playhead"){
                                        if(isLocked||placement!=null)false else{
                                            val c=chosenClip
                                            if(c!=null&&openClip!=null)openClip?.invoke(c,currentPlayhead().coerceIn(c.startTick,c.endTick-1))else openTrackAction(trackId)
                                            true
                                        }
                                    }else null
                                )+listOfNotNull(
                                    if(model.pedalLaneForTrack(trackId)==null && lanes.any{it.id==trackId&&it.pedalChannel==null&&it.channelNumbers.isNotEmpty()})CustomAccessibilityAction("Copy clip at playhead"){
                                        if(isLocked||placement!=null)false else {
                                            val c=chosenClip?.takeIf{it.trackId==trackId}
                                                ?:input.model.clipsForTrack(trackId).firstOrNull{currentPlayhead() in it.startTick until it.endTick}
                                            if(c==null)false else{copyClip(c);true}
                                        }
                                    }else null,
                                    if(selectedClip!=null)CustomAccessibilityAction("Resize selected clip (exact values)"){onResizeExact();true}else null
                                )
                            }
                            .dawWheel(pitches=false){motion,anchor->
                                if(isLocked)false else{desktopArrange(motion,anchor.point.x/anchor.size.width.coerceAtLeast(1));true}
                            }
                            .dawCanvasKeys(pitches=false,enabled=!interactionLocked&&recordingChannel==null,
                                onMotion={desktopArrange(it,.5f)},onActivate={if(!isLocked&&placement==null&&dragClip==null&&ghostDrag==null){
                                    val c=chosenClip
                                    if(c!=null&&openClip!=null)openClip?.invoke(c,currentPlayhead().coerceIn(c.startTick,c.endTick-1))else openTrackAction(input.trackId)
                                }})
                            .pointerInput(rowPx,railPx,fullWidth,fullHeight) {
                                coroutineScope {
                                    awaitEachGesture {
                                        val down=awaitFirstDown(requireUnconsumed=false)
                                        val now=input
                                        val generation=gestureSequence.advance()
                                        val lastTap=tapHistory.previous
                                        tapHistory.previous=null
                                        if(down.isConsumed)return@awaitEachGesture
                                        val downWindow=tapHistory.coordinates?.takeIf{it.isAttached}
                                            ?.localToWindow(down.position)?.takeIf{it.x.isFinite()&&it.y.isFinite()}
                                        val initialViewport=viewport.value
                                        val g=ArrangementGeometry(size.width.toFloat(),size.height.toFloat(),initialViewport.left,initialViewport.visible,rowPx,scrollPx(),now.lanes.size)
                                        val from=down.position
                                        val rowIndex=g.rowAt(from.y)?.takeIf{!now.lanes[it].channelOnly}
                                        val rawTick=g.tickAt(from.x)
                                        val lane=rowIndex?.let(now.lanes::get)
                                        val rowId=lane?.takeIf{it.inlinePedal==null}?.id
                                        val p=placement
                                        // Target the row under the actual finger, never the row of the old ghost.
                                        fun noteTarget(pos:Offset):Long? {
                                            if(pos.x<0f||pos.x>=g.width||pos.y<0f||pos.y>=g.height)return null
                                            return g.copy(scroll=scrollPx()).rowAt(pos.y)?.let(now.lanes::get)?.takeIf{
                                                it.noteRow
                                            }?.id
                                        }
                                        if(p!=null&&!isLocked){
                                            val onGhost=rowId==p.trackId && rawTick in p.tick until safeAdd(p.tick,p.duration)
                                            val grab=if(onGhost)rawTick-p.tick else 0L
                                            var mode=CopyDragMode.UNDECIDED
                                            fun placeAt(pos:Offset):Pair<Long?,Long>{
                                                val t=(g.tickAt(pos.x)-(if(mode==CopyDragMode.MOVE)grab else 0L)).coerceAtLeast(0L)
                                                return noteTarget(pos) to (if(editGrid>0)MidiFrame.snapTick(t,editGrid)else t)
                                            }
                                            var last=down;var cancelled=false;var pinched=false
                                            var previous=from
                                            try{
                                                while(last.pressed||pinched){
                                                    val event=awaitPointerEvent()
                                                    val pressed=event.changes.count{it.pressed}
                                                    if(pressed>=2){
                                                        pinched=true;ghostDrag=null;viewportGesture.active=true
                                                        val pc=event.calculateCentroid(useCurrent=false);val nc=event.calculateCentroid(useCurrent=true)
                                                        if(pc.x.isFinite()&&nc.x.isFinite())viewport.value=focalViewport(now.model,viewport.value,pc.x,nc.x,g.width,event.calculateZoom(),zoomWindow)
                                                        event.changes.forEach{it.consume()};continue
                                                    }
                                                    if(pinched){
                                                        event.changes.forEach{it.consume()}
                                                        if(pressed==0)break else continue
                                                    }
                                                    val next=event.changes.firstOrNull{it.id==down.id}
                                                    if(next==null||next.isConsumed){cancelled=true;break}
                                                    last=next
                                                    if(mode==CopyDragMode.UNDECIDED&&(next.position-from).getDistance()>viewConfiguration.touchSlop)
                                                        mode=resolveCopyDrag(onGhost,next.uptimeMillis-down.uptimeMillis,viewConfiguration.longPressTimeoutMillis)
                                                    if(mode==CopyDragMode.PAN){
                                                        viewportGesture.active=true
                                                        viewport.value=limitViewport(now.model,initialViewport.left-(next.position.x-from.x)/g.scale,initialViewport.visible.toDouble())
                                                        railScroll.dispatchRawDelta(previous.y-next.position.y)
                                                        previous=next.position
                                                    }else if(mode==CopyDragMode.MOVE){
                                                        val (target,tick)=placeAt(next.position)
                                                        ghostDrag=p.copy(trackId=target?:NO_DROP_ROW,tick=tick,valid=if(target==null)false else null)
                                                    }
                                                    next.consume()
                                                }
                                                if(pinched||mode==CopyDragMode.PAN){
                                                    val v=viewport.value;if(v!=initialViewport)viewportChange?.invoke(v.left,v.visible)
                                                }else if(!cancelled){
                                                    val (target,tick)=placeAt(last.position)
                                                    if(input.model===now.model){
                                                        if(mode==CopyDragMode.MOVE)place(target?:NO_DROP_ROW,tick)
                                                        else if(!onGhost)cancelPlacement()
                                                    }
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
                                            val tapped=now.lanes[i]
                                            tapped.inlinePedal?.let{dismissContext();openPedal(it);return}
                                            if(tapped.channelOnly)return
                                            val id=tapped.id
                                            val alias=now.model.pedalLaneForTrack(id)?.takeIf{it!=id}
                                            if(alias!=null){dismissContext();now.model.sustainChannelForTrack(alias)?.let(openPedal);return}
                                            val tick=g.tickAt(p.x)
                                            val marker=lineAt(tick)
                                            val tolerance=(3.dp.toPx()/g.scale).roundToLong().coerceAtLeast(1L)
                                            val clip=directHint?.takeIf{it.trackId==id&&tick in it.startTick until it.endTick}
                                                ?:now.projection.readyRow(id)?.blockAt(tick,tolerance)?.clip
                                                ?:now.model.clipsForTrack(id).firstOrNull{tick in it.startTick until it.endTick}
                                            // Empty cells and clips both get their action target immediately.
                                            // The worker only fills in the notes for an already selected clip.
                                            if(now.trackId!=id)choose(id)
                                            select(emptySet())
                                            chooseClip(clip)
                                            context(anchor(id,marker,emptySet(),p).copy(clip=clip,pasteTick=tick))
                                            if(traceTaps)android.util.Log.d("MiniDawClipTarget","context g=$generation track=$id tick=$tick clip=${clip?.id}")
                                        }

                                        var cancelled=false
                                        val quick=try{withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                            while(!released && !moved && !pinching) {
                                                val event=awaitPointerEvent()
                                                if(event.changes.count{it.pressed}>1) {pinching=true;break}
                                                val c=event.changes.firstOrNull{it.id==down.id}
                                                if(c==null||c.isConsumed){
                                                    if(traceTaps)android.util.Log.d("MiniDawClipTarget","quick cancel g=$generation missing=${c==null} consumed=${c?.isConsumed} pressed=${c?.pressed} event=${event.type}")
                                                    cancelled=true;break
                                                }
                                                last=c
                                                if(!c.pressed)released=true
                                                if((c.position-from).getDistance()>viewConfiguration.touchSlop)moved=true
                                            }
                                            true
                                        }}catch(e:kotlinx.coroutines.CancellationException){
                                            if(traceTaps)android.util.Log.d("MiniDawClipTarget","quick coroutine cancelled g=$generation released=$released moved=$moved pinching=$pinching",e)
                                            throw e
                                        }
                                        if(traceTaps)android.util.Log.d("MiniDawClipTarget","quick complete g=$generation ticket=${gestureSequence.current} cancelled=$cancelled released=$released moved=$moved pinching=$pinching timedOut=${quick==null} locked=$isLocked sameProjection=${input.projection===now.projection}")
                                        if(cancelled)return@awaitEachGesture
                                        if(released && !moved) {
                                            if(chosenClip!=null && exactClip==null && lane?.inlinePedal==null){
                                                chooseClip(null);select(emptySet());dismissContext();last.consume();return@awaitEachGesture
                                            }
                                            if(rowIndex!=null && !isLocked && input.projection===now.projection && gestureSequence.current==generation) {
                                                if(doubleCandidate) {
                                                    // The exact target was resolved before the gesture began, using
                                                    // the immutable model even if its display projection is still loading.
                                                    // Do not introduce a second asynchronous lookup after a valid double tap.
                                                    val id=now.lanes[rowIndex].id
                                                    val c=exactClip
                                                    if(c!=null && input.projection===now.projection && gestureSequence.current==generation && !isLocked){
                                                        dismissContext();choose(id);chooseClip(c)
                                                        // Commit the same marker chosen by the first tap, whether
                                                        // its asynchronous context lookup completed or was superseded.
                                                        val marker=checkNotNull(lastTap).tick.coerceIn(c.startTick,c.endTick-1)
                                                        if(traceTaps)android.util.Log.d("MiniDawClipTarget","commit double g=$generation clip=${c.id} track=$id marker=$marker onOpenClip=${openClip!=null}")
                                                        if(openClip!=null)openClip?.invoke(c,marker)else openAt(id,marker)
                                                    }
                                                } else {
                                                    val record=TapRecord(downWindow,now.lanes[rowIndex].id,now.projection,lineAt(rawTick),exactClip?.id,last.uptimeMillis,generation)
                                                    tapHistory.previous=record
                                                    chooseClip(exactClip)
                                                    if(selectedPart==null)showContextAt(from,directClip)
                                                }
                                            }
                                            return@awaitEachGesture
                                        }
                                        val held=quick==null
                                        if(moved||held||pinching)dismissContext()
                                        val candidate=if(!isLocked&&!pinching&&(held || moved && abs(last.position.x-from.x)>=abs(last.position.y-from.y)))exactClip else null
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
                                        // Keep the source mini-notes alive even when its lazy row scrolls offscreen.
                                        val movingInk=if(held && dragPart==DragPart.MOVE && candidate!=null && lane?.noteRow==true){
                                            val row=prepared.value?.takeIf{it.projection===now.projection}?.rows?.get(candidate.trackId)
                                            val sample=now.model.playbackView().noteIndex.preview(candidate.trackId,candidate.startTick,candidate.endTick,maxItems=512)
                                            DragInk(sample,row?.keyRange?:now.projection.readyRow(candidate.trackId)?.keyRange
                                                ?:(sample.minOfOrNull{it.key}?:48).let{lo->lo to ((sample.maxOfOrNull{it.key}?:72)-lo+1).coerceAtLeast(12)},
                                                if(candidate.trackId in mutedTrackIds)TextMuted else trackColor(lane.channelNumbers.first()))
                                        }else null
                                        fun previewClip(point:Offset,snapDrop:Boolean=false){
                                            val x=point.x
                                            val c=candidate?:return
                                            val (minStart,maxEnd)=neighbors?:return
                                            val raw=((x-from.x)/g.scale).roundToLong()
                                            val d=if(snapDrop)MidiFrame.snapDelta(raw,editGrid)else raw
                                            val shifted=c.startTick.toDouble()+d
                                            val length=c.endTick-c.startTick
                                            val pedal=now.model.sustainChannelForTrack(c.trackId)!=null
                                            val leftLimit=if(pedal)maxOf(minStart,c.offset,c.timelineAt(c.sourceStart))else minStart
                                            val rightLimit=if(pedal)minOf(maxEnd,c.timelineAt(c.sourceEnd),c.timelineAt(0x0fffffffL))else maxEnd
                                            val target=if(held && dragPart==DragPart.MOVE && !pedal)noteTarget(point) else c.trackId
                                            val cross=target!=c.trackId
                                            val pair=when(dragPart){
                                                DragPart.MOVE->{val a=if(cross)shifted.roundToLong().coerceIn(0L,0x0fffffffL-length) else shifted.roundToLong().coerceIn(minStart,maxEnd-length);a to a+length}
                                                DragPart.LEFT->shifted.roundToLong().coerceIn(leftLimit,c.endTick-1) to c.endTick
                                                DragPart.RIGHT->c.startTick to (c.endTick.toDouble()+d).roundToLong().coerceIn(c.startTick+1,rightLimit)
                                                null->return
                                            }
                                            // Y remains in viewport pixels, at the original grab offset. The
                                            // target row changes independently and is authoritative only on UP.
                                            val floating=if(movingInk!=null && moved && !snapDrop && rowIndex!=null)
                                                g.y(rowIndex)+point.y-from.y else null
                                            dragClip=ClipGesture(c,dragPart,pair.first,pair.second,target,floating,movingInk)
                                        }
                                        if(candidate!=null){chooseClip(candidate);previewClip(last.position)}
                                        var committed=false
                                        var end=last.position
                                        var previous=from
                                        var panRemainder=0.0
                                        viewportGesture.active=true
                                        val horizontal=abs(end.x-from.x)>=abs(end.y-from.y)
                                        val edgeBand=minOf(28.dp.toPx(),g.height/5f)
                                        var edgeJob:Job?=null
                                        fun edgeVelocity(point:Offset):Float {
                                            if(point.x !in 0f..g.width || point.y !in 0f..g.height || edgeBand<=0f)return 0f
                                            return when{
                                                point.y<edgeBand->(point.y-edgeBand)/edgeBand
                                                point.y>g.height-edgeBand->(point.y-g.height+edgeBand)/edgeBand
                                                else->0f
                                            }*(rowPx*6f)
                                        }
                                        fun updateEdgeScroll(){
                                            if(movingInk==null || !moved || pinching || edgeVelocity(end)==0f){
                                                edgeJob?.cancel();edgeJob=null;return
                                            }
                                            if(edgeJob?.isActive==true)return
                                            edgeJob=launch{
                                                var prior=withFrameNanos{it}
                                                while(true){
                                                    val nowNs=withFrameNanos{it}
                                                    val seconds=((nowNs-prior)/1e9f).coerceIn(0f,.05f);prior=nowNs
                                                    val speed=edgeVelocity(end)
                                                    if(speed==0f || pinching)break
                                                    if(railScroll.dispatchRawDelta(seconds*speed)==0f)break
                                                    previewClip(end)
                                                }
                                            }
                                        }
                                        try {
                                            updateEdgeScroll()
                                            while(last.pressed || pinching) {
                                                val event=awaitPointerEvent()
                                                val pressed=event.changes.count{it.pressed}
                                                if(pressed>1) {
                                                    pinching=true
                                                    edgeJob?.cancel();edgeJob=null
                                                    dragClip=null
                                                    val factor=event.calculateZoom()
                                                    val previousCentroid=event.calculateCentroid(useCurrent=false)
                                                    val centroid=event.calculateCentroid(useCurrent=true)
                                                    if(viewportChange!=null && previousCentroid.x.isFinite() && centroid.x.isFinite()) {
                                                        viewport.value=focalViewport(now.model,viewport.value,previousCentroid.x,centroid.x,g.width,factor,zoomWindow)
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
                                                if(c.pressed)updateEdgeScroll()else{edgeJob?.cancel();edgeJob=null}
                                                if(candidate!=null)previewClip(end)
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
                                                previewClip(end,snapDrop=true)
                                                val d=checkNotNull(dragClip)
                                                if(d.target!=null && (d.start!=candidate.startTick || d.end!=candidate.endTick || d.target!=candidate.trackId)){
                                                    val edit=if(d.part==DragPart.MOVE)ClipEdit.Move(candidate.trackId,candidate.id,d.start,d.target)else ClipEdit.Resize(candidate.trackId,candidate.id,d.start,d.end)
                                                    committed=true
                                                    val targetRow=if(d.ink!=null)now.lanes.indexOfFirst{it.id==d.target}else -1
                                                    dragClip=d.copy(committedFrom=now.projection,
                                                        floatingTop=if(targetRow>=0)g.copy(scroll=scrollPx()).y(targetRow)else null)
                                                    clipChange(edit){ok->if(!ok)dragClip=null}
                                                }
                                            }
                                            if(!cancelled&&!isLocked&&!pinching&&held&&!moved)showContextAt(from,directClip)
                                        } finally {
                                            edgeJob?.cancel()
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
                        val first=floor(g.scroll/g.row).toInt().coerceIn(0,lanes.lastIndex.coerceAtLeast(0))
                        val last=min(lanes.lastIndex,ceil((g.scroll+g.height)/g.row).toInt())
                        for(i in first..last){
                            val y=g.y(i)
                            drawRect(if(lanes[i].channelOnly)Panel else if(lanes[i].id==trackId)Color(0xFF101012)else Color(0xFF09090A),Offset(0f,y),Size(g.width,g.row))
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
                            val t=lanes[i]
                            val track=preparedRows[t.id]?:continue
                            val tint=trackColor(t.inlinePedal?:t.channelNumbers.minOrNull()?:i).let{if(t.id in mutedTrackIds)TextMuted else it}
                            val moving=dragClip?.takeIf{it.clip.trackId==t.id}
                            val (minKey,band)=track.keyRange
                            val top=y+8.dp.toPx();val bottom=y+g.row-8.dp.toPx()
                            if(bottom<=0f || top>=g.height || bottom<=top)continue
                            val pitchHeight=((bottom-top-5.dp.toPx())/band).coerceAtLeast(.75f)
                            clipRect(0f,max(0f,top),g.width,min(g.height,bottom)){
                                for(span in track.spans){
                                    val active=moving?.takeIf{it.clip.id==span.id}
                                    if(active!=null && (active.floatingTop!=null || active.target!=t.id))continue
                                    val rawX=g.x(active?.start?:span.start)
                                    val left=rawX.coerceAtLeast(0f)
                                    val right=max(rawX+2.dp.toPx(),g.x(active?.end?:span.end)).coerceAtMost(g.width)
                                    if(right<=left)continue
                                    val allSelected=span.selected
                                    val rectSize=Size(right-left,(bottom-top).coerceAtLeast(1f))
                                    drawRoundRect(solidTimelineInk(tint,if(allSelected).35f else .22f),Offset(left,top),rectSize,CornerRadius(3.dp.toPx()))
                                    drawRoundRect(if(allSelected)Color.White else solidTimelineInk(tint,.55f),Offset(left,top),rectSize,CornerRadius(3.dp.toPx()),style=Stroke(if(allSelected)1.4.dp.toPx()else 1f))
                                }
                                if(track.pedal.isNotEmpty()){
                                    val trace=Path()
                                    val points=track.pedal
                                    fun valueY(v:Int)=bottom-2.dp.toPx()-(bottom-top-4.dp.toPx())*v/127f
                                    // One bounded path for visible automation only. Translate its
                                    // source trace along with a dragged clip; no old trace in gaps.
                                    if(t.inlinePedal!=null){
                                        trace.moveTo(g.x(points.first().first),valueY(points.first().second))
                                        for(j in 1 until points.size){
                                            val (tick,value)=points[j]
                                            trace.lineTo(g.x(tick),valueY(points[j-1].second))
                                            trace.lineTo(g.x(tick),valueY(value))
                                        }
                                    }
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
                                        if(d.floatingTop==null && d.target==t.id && b>a)segment(a,b)
                                    }
                                }
                                drawPath(ordinary,solidTimelineInk(tint,.90f))
                                drawPath(highlighted,Color.White)
                            }
                        }
                    }

                    // Real accessible control, not a canvas-only glyph or a hidden double tap.
                    // One grid-aligned bar. Remain here so either edge can be adjusted immediately.
                    val firstVisible=railScroll.firstVisibleItemIndex.coerceIn(0,lanes.lastIndex.coerceAtLeast(0))
                    val lastVisible=(firstVisible+ceil((fullHeight-rulerPx)/rowPx).toInt()+1).coerceAtMost(lanes.lastIndex)
                    for(i in firstVisible..lastVisible){
                        val t=lanes[i]
                        val addClipLabel="Add clip to "+t.name.ifBlank{"Track "+(i+1)}
                        // The immutable clip list owns add/no-add. A cold visual
                        // projection must not temporarily remove the empty-row action.
                        if(t.clipRow &&
                            model.clipsForTrack(t.id).isEmpty() && (model.pedalLaneForTrack(t.id)?.let{it==t.id}!=false) && recordingChannel==null){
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
                        val floating=dragClip?.takeIf{it.floatingTop!=null&&it.ink!=null}
                        if(floating!=null){
                            val ink=checkNotNull(floating.ink)
                            val top=checkNotNull(floating.floatingTop)+8.dp.toPx()
                            val rect=Rect(g.x(floating.start),top,g.x(floating.end),top+g.row-16.dp.toPx())
                            if(rect.overlaps(Rect(Offset.Zero,size)) && rect.width>0 && rect.height>0){
                                val outline=if(floating.target==null)Color(0xFFD58D83)else Color.White
                                drawRoundRect(ink.tint.copy(alpha=.25f),rect.topLeft,rect.size,CornerRadius(3.dp.toPx()))
                                drawRoundRect(outline,rect.topLeft,rect.size,CornerRadius(3.dp.toPx()),style=Stroke(1.5.dp.toPx()))
                                val(lo,band)=ink.keyRange
                                val pitchHeight=((rect.height-5.dp.toPx())/band).coerceAtLeast(.75f)
                                val shift=floating.start-floating.clip.startTick
                                clipRect(rect.left,rect.top,rect.right,rect.bottom){
                                    for(note in ink.notes){
                                        if(note.startTick>=floating.clip.endTick || note.endTick<floating.clip.startTick ||
                                            (note.endTick==floating.clip.startTick && note.startTick<note.endTick))continue
                                        val a=g.x(maxOf(note.startTick,floating.clip.startTick)+shift)
                                        val b=g.x(minOf(note.endTick,floating.clip.endTick)+shift)
                                        val y=(rect.bottom-3.dp.toPx()-(note.key-lo+1)*pitchHeight).coerceIn(rect.top+2.dp.toPx(),rect.bottom-2.dp.toPx())
                                        drawRect(ink.tint,Offset(a,y),Size(maxOf(1.1.dp.toPx(),b-a),pitchHeight.coerceIn(1f,3.2.dp.toPx())))
                                    }
                                }
                            }
                        }
                        val exact=chosenClip
                        if(exact!=null&&pasteVisual==null&&floating==null){
                            val live=dragClip?.takeIf{it.clip.id==exact.id&&it.clip.trackId==exact.trackId}
                            val row=overlayRows.value.displayRow(if(live!=null)live.target else exact.trackId)
                            if(row>=0){
                                val y=g.y(row);val r=Rect(g.x(live?.start?:exact.startTick),y+8.dp.toPx(),g.x(live?.end?:exact.endTick),y+g.row-8.dp.toPx())
                                if(r.right>=0&&r.left<=size.width&&r.bottom>=0&&r.top<=size.height){
                                    if(live!=null && live.target!=exact.trackId)drawRect(Color.White.copy(alpha=.18f),r.topLeft,r.size)
                                    drawRect(Color.White,r.topLeft,r.size,style=Stroke(1.4.dp.toPx()));resizeGrips(r)
                                }
                            }
                        }
                        val copied=ghostDrag?:pasteVisual
                        if(copied!=null){
                            val rows=overlayRows.value
                            val row=rows.displayRow(copied.trackId)
                            val ink=if(copied.valid==false)Color(0xFFD58D83)else Color.White
                            val outline=Stroke(1.5.dp.toPx(),pathEffect=PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(),3.dp.toPx())))
                            if(row>=0){
                                val sourceRow=rows.sourceRow(copied.trackId)
                                fun displayRow(offset:Int)=rows.relativeRow(sourceRow,offset)
                                if(copied.clip||copied.frame){
                                    for(offset in 0..copied.rowSpan){
                                        val r=displayRow(offset)
                                        if(r<0)continue
                                        val rect=Rect(g.x(copied.tick),g.y(r)+8.dp.toPx(),g.x(safeAdd(copied.tick,copied.duration)),g.y(r+1)-8.dp.toPx())
                                        drawRect(ink.copy(alpha=.12f),rect.topLeft,rect.size)
                                        drawRect(ink,rect.topLeft,rect.size,style=outline)
                                    }
                                }
                                copied.notes.forEach{n->
                                    val r=displayRow(n.row)
                                    if(r>=0){
                                        val y=g.y(r);val pitch=(copied.key+n.pitch).coerceIn(0,127)
                                        val ny=y+8.dp.toPx()+(127-pitch)/127f*(g.row-18.dp.toPx())
                                        val a=g.x(safeAdd(copied.tick,n.start));val b=max(a+1f,g.x(safeAdd(copied.tick,n.end)))
                                        val rect=Rect(a,ny,b,ny+3.dp.toPx())
                                        drawRect(ink.copy(alpha=.55f),rect.topLeft,rect.size)
                                    }
                                }
                            }
                        }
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

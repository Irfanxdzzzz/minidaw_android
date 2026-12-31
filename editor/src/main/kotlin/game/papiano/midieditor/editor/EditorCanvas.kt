package game.papiano.midieditor.editor

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.Role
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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import game.papiano.midieditor.midi.*
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first

internal val Panel = Color(0xFF101010)
internal val SurfaceDark = Color(0xFF000000)
internal val Line = Color(0xFF272727)
internal val Accent = Color(0xFFF3F3F3)
internal val TextMuted = Color(0xFFA7A7A7)
internal val Selection = Color.White
internal val TrackColors = listOf(Color(0xFFD17DA7),Color(0xFF78B4CE),Color(0xFF8DB57C),Color(0xFFD2AD73),Color(0xFFAE9BD1),Color(0xFF6EB8A8))
internal fun trackColor(index:Int)=TrackColors[index.mod(TrackColors.size)]
internal data class CcPoint(val trackId:Long,val id:Long,val tick:Long,val value:Int)
internal class DomainFrame(val a:Long,val b:Long,val high:Int,val low:Int,val ids:Set<Long>,
                          val minStart:Long,val maxEnd:Long,val minPitch:Int,val maxPitch:Int,
                          val minDuration:Long=1L){
    fun contains(t:Long,k:Int)=t in a..b&&k in low..high
    fun moved(dt:Long,dk:Int,part:NoteTransform)=when(part){
        NoteTransform.LEFT->DomainFrame((a+dt).coerceAtMost(b),b,high,low,ids,minStart+dt,maxEnd,minPitch,maxPitch,(minDuration-dt).coerceAtLeast(1))
        NoteTransform.RIGHT->DomainFrame(a,(b+dt).coerceAtLeast(a),high,low,ids,minStart,(maxEnd+dt).coerceAtLeast(minStart+1),minPitch,maxPitch,(minDuration+dt).coerceAtLeast(1))
        NoteTransform.MOVE->DomainFrame(a+dt,b+dt,(high+dk).coerceIn(0,127),
            (low+dk).coerceIn(0,127),ids,minStart+dt,maxEnd+dt,minPitch+dk,maxPitch+dk,minDuration)
    }
}
/** One group snapshot per gesture, never a copy of the selected ID set per pointer event. */
internal class DragGroup(val ids:Set<Long>,val preview:List<MidiNote>,val frame:DomainFrame?,
    val minTick:Long,val maxTick:Long,val minPitch:Int,val maxPitch:Int,val minDuration:Long,val part:NoteTransform)
internal data class DragDraft(val group:DragGroup,val dt:Long,val dk:Int){
    fun start(n:MidiNote)=if(group.part==NoteTransform.RIGHT)n.startTick else n.startTick+dt
    fun end(n:MidiNote)=if(group.part==NoteTransform.LEFT)n.endTick else n.endTick+dt
}
/** UI-only placement data: no real MIDI event IDs are allocated until confirmation. */
internal data class GhostNote(val start:Long,val end:Long,val pitch:Int,val row:Int)
internal data class PasteVisual(val trackId:Long,val tick:Long,val key:Int,val notes:List<GhostNote>,
                                val duration:Long,val clip:Boolean,val valid:Boolean?,val frame:Boolean=false,val pitchSpan:Int=0,val rowSpan:Int=0)
/** Read-only geometry reported by the actual rendered pane. Module hosts can use this
 * semantics value to aim physical interactions without assuming a zoom level or inset. */
data class EditorViewportEvidence(val left:Double,val span:Double,val gutter:Float=0f,val ruler:Float=0f,val offset:Long=0L)
val EditorViewportKey=SemanticsPropertyKey<EditorViewportEvidence>("Timeline viewport")
internal var SemanticsPropertyReceiver.editorViewport by EditorViewportKey
internal data class CopyTargetEvidence(val trackId:Long,val tick:Long,val key:Int,val duration:Long)
internal val CopyTargetKey=SemanticsPropertyKey<CopyTargetEvidence>("Copy preview target")
internal var SemanticsPropertyReceiver.copyTarget by CopyTargetKey
internal val CopyPitchViewportKey=SemanticsPropertyKey<Pair<Double,Double>>("Copy pitch viewport")
internal var SemanticsPropertyReceiver.copyPitchViewport by CopyPitchViewportKey
internal fun PasteVisual.evidence()=CopyTargetEvidence(trackId,tick,key,duration)
/** Selection affordance only: a compact edge notch, without changing the hit target. */
internal fun DrawScope.resizeGrips(rect:Rect,ink:Color=Color.White){
    if(rect.width<=0f||rect.height<=0f)return
    val cy=rect.center.y
    val half=(rect.height*.28f).coerceIn(.8.dp.toPx(),5.dp.toPx())
    val weight=min(2.dp.toPx(),max(.8.dp.toPx(),rect.width*.32f))
    for(x in floatArrayOf(rect.left,rect.right)){
        val a=Offset(x,cy-half);val b=Offset(x,cy+half)
        drawLine(Color(0xDD202326),a,b,weight+1.4.dp.toPx(),cap=androidx.compose.ui.graphics.StrokeCap.Round)
        drawLine(ink,a,b,weight,cap=androidx.compose.ui.graphics.StrokeCap.Round)
    }
}
internal fun hitResizeBracket(rect:Rect,p:Offset,radius:Float):NoteTransform?{
    val center=rect.center.y
    if(abs(p.y-center)>max(rect.height/2,radius*.42f))return null
    return horizontalResizePart(rect.left,rect.right,p.x,radius)
}
private class VelocityDraft(val stroke:VelocityStroke){var revision by mutableIntStateOf(0)}
/** Roll + automation lanes observe the same playhead and note manipulation until commit. */
internal class OptimisticInsert(val note:NewMidiNote){
    var committed by mutableStateOf<MidiNoteIndex?>(null,referentialEqualityPolicy())
}
internal class RollInteraction{
    val insertions=mutableStateListOf<OptimisticInsert>()
    val velocityRevision=mutableStateOf<MidiNoteIndex?>(null,referentialEqualityPolicy())
    // Three bounded entries (active roll, ghost, velocity). Reopening a panel can immediately
    // reuse its last exact preview at this revision and viewport rather than rebuilding it.
    internal class Sample(val index:MidiNoteIndex,val trackId:Long?,val view:PreviewWindow,val budget:Int,val list:List<MidiNote>)
    val samples=arrayOfNulls<Sample>(3)
    val moving=mutableStateOf<DragDraft?>(null)
    val submitted=mutableStateOf<DragDraft?>(null)
    val scrub=mutableStateOf<Long?>(null)
}
private data class SustainDrag(val hold:SustainHold?,val start:Long,val end:Long)

/** Keep the label band unobstructed. Even at a grid boundary the small chevron
 * differentiates the selected play position from an ordinary bar line. */
internal fun DrawScope.timelineCursor(x:Float,rulerBottom:Float){
    val shoulder=4.dp.toPx()
    val apex=Offset(x,rulerBottom+1.dp.toPx())
    val ink=Color.White
    drawLine(ink,Offset(x-shoulder,rulerBottom-shoulder),apex,2.dp.toPx())
    drawLine(ink,Offset(x+shoulder,rulerBottom-shoulder),apex,2.dp.toPx())
    drawLine(ink,apex,Offset(x,size.height),1.dp.toPx())
}

private class Metrics(val view:RollViewport,val width:Float,val height:Float,val gutter:Float,val ruler:Float){
    val gridWidth=(width-gutter).coerceAtLeast(1f)
    val gridHeight=(height-ruler).coerceAtLeast(1f)
    val row=gridHeight/view.pitches
    fun x(tick:Long)=gutter+((tick-view.left)/view.span*gridWidth).toFloat()
    fun y(key:Int)=ruler+((view.displayTop-key)*row).toFloat()
    fun rawTickAt(x:Float)=view.left+(x-gutter)/gridWidth*view.span
    fun tickAt(x:Float)=rawTickAt(x).roundToLong().coerceAtLeast(0)
    fun sourceTickAt(x:Float,offset:Long)=rawTickAt(x).roundToLong().coerceAtLeast(-offset)
    fun keyAt(y:Float)=ceil(view.displayTop-(y-ruler)/row).toInt().coerceIn(0,127)
    fun railKeyAt(x:Float,yp:Float,left:Float):Int{
        val pitch=keyAt(yp)
        return railPitch(pitch,((yp-y(pitch))/row).toFloat(),(x-left)/(gutter-left).coerceAtLeast(1f))
    }
    fun fx(x:Float)=((x-gutter)/gridWidth).toDouble().coerceIn(0.0,1.0)
    fun fy(y:Float)=((y-ruler)/gridHeight).toDouble().coerceIn(0.0,1.0)
    fun rect(n:MidiNote):Rect=rect(n.startTick,n.endTick,n.key)
    fun rect(start:Long,end:Long,key:Int):Rect{
        val x=x(start);val right=max(x+1.4f,x(end));val y=y(key)
        return Rect(x,y+0.6f,right,y+row.toFloat().coerceAtLeast(1.4f)-.6f)
    }
}
private fun tickGridStart(tick:Long,step:Long):Long=tick/step*step
private fun snapped(tick:Long,grid:Long)=snapTo(tick,grid)
private fun limitPreview(width:Float,height:Float):Int =
    ((width*height/2800f).toInt()/80*80).coerceIn(240,1600)

/**
 * Latest-wins render preparation. A pinch immediately transforms the last domain-coordinate
 * sample while the newest bounded viewport is prepared on a worker. No interval query, sort,
 * cold global-index build or dense selection runs in the draw callback.
 */
@Composable
private fun rememberNotePreview(index:MidiNoteIndex,trackId:Long?,viewport:State<RollViewport>,
                                budget:IntState,pitches:Boolean,store:RollInteraction,slot:Int,enabled:Boolean=true,otherTrackOffset:Long?=null):State<RollInteraction.Sample?>{
    val sample=remember(trackId,pitches,store,slot){mutableStateOf(
        store.samples[slot]?.takeIf{it.trackId==trackId},
        referentialEqualityPolicy())}
    val currentIndex by rememberUpdatedState(index)
    LaunchedEffect(index,trackId,viewport,pitches,store,slot,enabled,otherTrackOffset){
        if(!enabled){sample.value=null;return@LaunchedEffect}
        fun request()=(otherTrackOffset?.let{referenceWindow(viewport.value,it)}
            ?:previewWindow(viewport.value,pitches)) to budget.intValue
        snapshotFlow{request()}.conflate().collectLatest{
            val ready=prepareLatestPreview(
                request={request()},
                isCurrentRevision={currentIndex===index}
            ){(v,maxItems)->
                val cached=store.samples[slot]
                if(cached!=null&&cached.index===index&&cached.trackId==trackId&&cached.view==v&&cached.budget==maxItems)cached
                else{
                    val prepared=withContext(Dispatchers.Default){
                        // A moved clip can own a note before the raw source origin.
                        val cap=maxItems.coerceAtLeast(1)
                        if(otherTrackOffset!=null) index.previewOtherTracks(requireNotNull(trackId),v.ticks.first,v.ticks.last,v.lowKey,v.highKey,cap)
                        else index.preview(trackId,v.ticks.first,v.ticks.last,v.lowKey,v.highKey,cap)
                    }
                    RollInteraction.Sample(index,trackId,v,maxItems,prepared)
                }
            }?.second
            if(ready!=null){
                // Publish only the settled request on the UI dispatcher. Unlike returning
                // on a mismatch, the retry loop cannot strand an initially blank preview.
                store.samples[slot]=ready;sample.value=ready
                if(slot==2)store.velocityRevision.value=index
            }
        }
    }
    return sample
}
private data class HoldVisual(val start:Long,val end:Long,val id:Long?)
@Composable
private fun rememberSustainPreview(index:MidiControlIndex,channel:Int,viewport:State<RollViewport>,
                                   ppq:Int,budget:IntState):State<List<HoldVisual>?>{
    val sample=remember(index,channel){mutableStateOf<List<HoldVisual>?>(null,referentialEqualityPolicy())}
    val currentIndex by rememberUpdatedState(index)
    LaunchedEffect(index,channel,viewport,ppq){
        snapshotFlow{previewWindow(viewport.value,false) to budget.intValue}.conflate().collectLatest{(v,widthBudget)->
            val prepared=withContext(Dispatchers.Default){
                val range=v.ticks
                index.sustainHolds(channel,range.first.coerceAtLeast(0L),range.last.coerceAtLeast(0L),
                    limit=maxOf(1000,widthBudget*2),stablePreview=true).map{HoldVisual(it.startTick,it.endTick,it.startEvent.event.id)}
            }
            if(currentIndex===index&&previewWindow(viewport.value,false)==v&&budget.intValue==widthBudget)sample.value=prepared
        }
    }
    return sample
}
// Opaque velocity shading on the black editor surface: moving grid lines must not
// modulate a stationary note's interior in successive zoom frames.
private fun Paint.setTimelineInk(rgb:Int,strength:Int){
    color=android.graphics.Color.rgb(((rgb ushr 16) and 255)*strength/255,
        ((rgb ushr 8) and 255)*strength/255,(rgb and 255)*strength/255)
}

internal fun rollRulerPx(density:androidx.compose.ui.unit.Density,cutoutTop:Float):Float=with(density){
    cutoutTop+max(25.dp.toPx(),10.sp.toPx()*1.45f+6.dp.toPx())
}

/** Static roll body and a separate gesture/playhead overlay. The transport never invalidates notes. */
@Composable
internal fun PianoRollCanvas(
    modifier:Modifier,index:MidiNoteIndex,trackId:Long,ghost:Boolean,selected:Set<Long>,color:Color,
    viewport:MutableState<RollViewport>,ppq:Int,duration:Long,grid:Long,timeBounds:LongRange?,playheadProvider:()->Long,
    selectTool:Boolean,editable:Boolean,interaction:RollInteraction,
    onSeek:(Long)->Unit,onAdd:(Int,Long)->Unit,onSelect:(Set<Long>)->Unit,
    onTransform:(Set<Long>,Long,Int,NoteTransform,(Boolean)->Unit)->Unit,onManipulate:()->Unit,onHold:(Long,Int,Float,Float)->Unit,
    onKeyDown:(Int)->Unit,onKeyUp:(Int)->Unit,onPlayNote:()->Unit,playbackNotes:MidiNoteIndex?,
    onMoveAudition:(MidiNote,Int)->Unit={_,_->},onStopMoveAudition:()->Unit={},
    onViewportChanged:()->Unit,meters:List<Meter>,recordedPreview:()->List<NewMidiNote>,timelineOffset:Long=0L,velocityVisible:Boolean=false,
    pasteVisual:PasteVisual?=null,onPlacePaste:(Long,Int)->Unit={_,_->},onCancelPlacement:()->Unit={},contextShowing:Boolean=false,
    onResizeExact:()->Unit={},onSelectionFrame:(MidiSelectionBounds?)->Unit={},sourceOwner:LongRange?=null,isOwnedCopy:(MidiNote)->Boolean={false},referenceFrame:ReferenceFrame?=null
){
    val den=LocalDensity.current
    val insets=WindowInsets.displayCutout.union(WindowInsets.safeGestures)
    val safeLeft=insets.getLeft(den,LocalLayoutDirection.current).toFloat()
    val safeTop=WindowInsets.displayCutout.getTop(den).toFloat()
    val gutter=with(den){RollGutterWidth.dp.toPx()}+safeLeft
    val keyLeft=gutter-with(den){RollKeyWidth.dp.toPx()} // painted/played face excludes cutout and neutral margin
    val labelSize=with(den){10.sp.toPx()}
    val ruler=rollRulerPx(den,safeTop)
    val labelPaint=remember(den){Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply{textSize=labelSize}}
    val bodyPaint=remember{Paint()}
    // The reusable grid/body paint must retain Android's hairline stroke. Mutating
    // its width for note selection changes every subsequent pitch and beat line.
    val selectedOutlinePaint=remember{Paint().apply{this.color=android.graphics.Color.WHITE;this.style=Paint.Style.STROKE;this.strokeWidth=1.5f}}
    val budget=remember{mutableIntStateOf(480)}
    val ghostBudget=remember{derivedStateOf{(budget.intValue/3).coerceAtLeast(80)}}
    val ghostBudgetState=remember{mutableIntStateOf(160)}
    LaunchedEffect(budget){snapshotFlow{ghostBudget.value}.collectLatest{ghostBudgetState.intValue=it}}
    val noteSample=rememberNotePreview(index,trackId,viewport,budget,true,interaction,0)
    // Ghosts from other rows are sounded in project time, not this clip's private source domain.
    // Always read the projected playback index so another clip's parked material cannot leak.
    val ghostSample=rememberNotePreview(referenceFrame?.index?:index,trackId,viewport,ghostBudgetState,true,interaction,1,enabled=ghost&&referenceFrame!=null,otherTrackOffset=timelineOffset)
    val frameScope=rememberCoroutineScope()
    val frameGeneration=remember{longArrayOf(0)}
    val currentIndex by rememberUpdatedState(index)
    val currentTrack by rememberUpdatedState(trackId)
    val ownerPredicate by rememberUpdatedState(isOwnedCopy)
    val currentSelection by rememberUpdatedState(selected)
    val placement by rememberUpdatedState(pasteVisual)
    val cancelPlacement by rememberUpdatedState(onCancelPlacement)
    val activeContext by rememberUpdatedState(contextShowing)
    val place by rememberUpdatedState(onPlacePaste)
    val frameChosen by rememberUpdatedState(onSelectionFrame)
    val ghostDrag=remember(trackId){mutableStateOf<PasteVisual?>(null)}
    val selectMode by rememberUpdatedState(selectTool)
    val writable by rememberUpdatedState(editable)
    val add by rememberUpdatedState(onAdd);val seek by rememberUpdatedState(onSeek)
    val select by rememberUpdatedState(onSelect);val edit by rememberUpdatedState(onTransform);val beginManipulation by rememberUpdatedState(onManipulate);val hold by rememberUpdatedState(onHold)
    val keyDown by rememberUpdatedState(onKeyDown)
    val keyUp by rememberUpdatedState(onKeyUp)
    val playMoved by rememberUpdatedState(onMoveAudition);val stopMoved by rememberUpdatedState(onStopMoveAudition)
    val rollKeys=remember(trackId){mutableStateOf(emptySet<Int>())}
    val viewportChanged by rememberUpdatedState(onViewportChanged)
    val cursor by rememberUpdatedState(playheadProvider)
    val take by rememberUpdatedState(recordedPreview)
    val liveFrame=remember{mutableStateOf<Rect?>(null)}
    val marked=remember(trackId){mutableStateOf<DomainFrame?>(null)}
    val moveNote=interaction.moving
    val pending=interaction.submitted
    val currentVelocityVisible by rememberUpdatedState(velocityVisible)
    val maskedIds=remember(trackId,interaction){derivedStateOf(referentialEqualityPolicy()){(moveNote.value?:pending.value)?.group?.ids}}
    // An edit's next index replaces the last preview; do not show its source positions for a frame.
    var previousIndex by remember(trackId){mutableStateOf(index,referentialEqualityPolicy())}
    LaunchedEffect(index,trackId){
        if(previousIndex!==index){
            val submitted=pending.value
            if(submitted!=null){
                snapshotFlow{noteSample.value?.index===index&&(!currentVelocityVisible||interaction.velocityRevision.value===index)}.first{it}
                if(pending.value===submitted)pending.value=null
            }else marked.value=null
            previousIndex=index
        }
    }
    LaunchedEffect(index,trackId){
        snapshotFlow{noteSample.value?.index===index&&(!currentVelocityVisible||interaction.velocityRevision.value===index)}.first{it}
        interaction.insertions.removeAll{it.committed!=null}
    }
    val draftSeek=interaction.scrub
    LaunchedEffect(selected){if(marked.value?.ids!=selected)marked.value=null}
    Box(modifier.background(SurfaceDark).onSizeChanged{budget.intValue=limitPreview((it.width-gutter).coerceAtLeast(1f),(it.height-ruler).coerceAtLeast(1f))}.semantics{
        contentDescription="Piano roll. Hold and drag to select an area; Editing tools has accessible controls."
        editorViewport=EditorViewportEvidence(viewport.value.left,viewport.value.span,gutter,ruler,timelineOffset)
        pasteVisual?.let{copyTarget=it.evidence();copyPitchViewport=viewport.value.top to viewport.value.pitches}
        if(timeBounds!=null)stateDescription="Project ticks ${timeBounds.first+timelineOffset} to ${timeBounds.last+timelineOffset}, end exclusive"
        customActions=buildList {
            add(CustomAccessibilityAction("Play a piano key"){onPlayNote();true})
            if(selected.size==1&&editable&&pasteVisual==null)
                add(CustomAccessibilityAction("Resize selected note (exact values)"){onResizeExact();true})
        }
    }.dawWheel(pitches=true){motion,anchor->
        if(!writable||moveNote.value!=null||pending.value!=null)false else{
            frameGeneration[0]++
            val g=Metrics(viewport.value,anchor.size.width.toFloat(),anchor.size.height.toFloat(),gutter,ruler)
            val next=desktopRollViewport(g.view,motion,g.fx(anchor.point.x),g.fy(anchor.point.y),ppq,duration,-timelineOffset.toDouble())
            viewport.value=sourceWorkspaceViewport(next,timelineOffset,ppq,duration)
            viewportChanged();true
        }
    }.dawCanvasKeys(pitches=true,enabled=editable,onMotion={motion->
        if(moveNote.value==null&&pending.value==null){
            frameGeneration[0]++
            val next=desktopRollViewport(viewport.value,motion,.5,.5,ppq,duration,-timelineOffset.toDouble())
            viewport.value=sourceWorkspaceViewport(next,timelineOffset,ppq,duration);viewportChanged()
        }
    },onActivate={
        // Exact-value note editing is the keyboard/remote alternative to drag handles.
        if(placement==null&&moveNote.value==null&&pending.value==null){
            if(currentSelection.isEmpty())onPlayNote()else onResizeExact()
        }
    }).pointerInput(index,trackId,grid,gutter,ruler,ppq,duration,timeBounds,timelineOffset){
        fun onGrid(t:Long,step:Long):Long=snapTo((t+timelineOffset).coerceAtLeast(0),step)-timelineOffset
        fun onClipGrid(t:Long):Long=onGrid(t,grid).let{n->timeBounds?.let{n.coerceIn(it.first,it.last-1)}?:n}
        val minimumLeft=if(timeBounds!=null)-timelineOffset.toDouble() else 0.0
        fun bounded(v:RollViewport)=sourceWorkspaceViewport(v,timelineOffset,ppq,duration)
        fun inside(g:Metrics,x:Float)=timeBounds?.let{g.rawTickAt(x)>=it.first&&g.rawTickAt(x)<it.last}?:true
        fun metrics()=Metrics(viewport.value,size.width.toFloat(),size.height.toFloat(),gutter,ruler)
        fun hit(g:Metrics,p:Offset):MidiNote?{
            if(p.x<gutter||p.y<ruler||!writable)return null
            val key=g.keyAt(p.y)
            val tolerance=with(den){4.dp.toPx()}
            val a=g.sourceTickAt(p.x-tolerance,timelineOffset);val b=g.sourceTickAt(p.x+tolerance,timelineOffset).coerceAtLeast(a+1)
            // A nearby, later note must not steal a direct hit on this note's body.
            // Only expand to the touch tolerance when there was no real body hit.
            val t=g.sourceTickAt(p.x,timelineOffset)
            return (index.hitNote(trackId,t,t+1,key)?:index.hitNote(trackId,a,b,key))?.takeIf{inside(g,p.x)||ownerPredicate(it)}?.takeIf{val r=g.rect(it);p.x>=r.left-tolerance&&p.x<=r.right+tolerance&&p.y>=r.top-1&&p.y<=r.bottom+1}
        }
        fun showContext(g:Metrics,tick:Long,key:Int,p:Offset){
            hold(tick,key,(p.x/g.width.coerceAtLeast(1f)).coerceIn(0f,1f),(p.y/g.height.coerceAtLeast(1f)).coerceIn(0f,1f))
        }
        fun pinch(old:List<Offset>,now:List<Offset>,axis:RollPinchAxis){
            val g=metrics()
            val pc=(old[0]+old[1])/2f
            val nc=(now[0]+now[1])/2f
            val before=old[1]-old[0]
            val after=now[1]-now[0]
            val minSeparation=with(den){6.dp.toPx()}
            val zx=if(axis==RollPinchAxis.PITCH)1.0 else pinchAxisRatio(before.x,after.x,minSeparation)
            val zy=if(axis==RollPinchAxis.TIME)1.0 else pinchAxisRatio(before.y,after.y,minSeparation)
            viewport.value=bounded(g.view.transform(g.fx(pc.x),g.fy(pc.y),g.fx(nc.x),g.fy(nc.y),zx,zy,ppq,duration,minimumLeft))
        }
        awaitEachGesture {
            val first=awaitFirstDown(requireUnconsumed=true)
            frameGeneration[0]++
            val origin=first.position
            val base=metrics()
            if(origin.x in keyLeft..<gutter&&origin.y in ruler..<base.height){
                first.consume()
                try{
                    fun updateKeys(positions:List<Offset>){
                        val next=positions.filter{it.x in keyLeft..<gutter&&it.y in ruler..<base.height}
                            .mapTo(mutableSetOf()){base.railKeyAt(it.x,it.y,keyLeft)}
                        val previous=rollKeys.value
                        if(previous==next)return
                        (previous-next).forEach(keyUp)
                        (next-previous).forEach(keyDown)
                        rollKeys.value=next
                    }
                    updateKeys(listOf(origin))
                    do{
                        val event=awaitPointerEvent()
                        if(event.changes.any{it.isConsumed})break
                        updateKeys(event.changes.filter{it.pressed}.map{it.position})
                        event.changes.forEach{it.consume()}
                    }while(event.changes.any{it.pressed})
                }finally{
                    rollKeys.value.forEach(keyUp);rollKeys.value=emptySet()
                }
                return@awaitEachGesture
            }
            // Capture the moving cursor at DOWN, before waiting for slop/long press.
            val onRulerAtDown=origin.y<ruler&&origin.x>=gutter
            val ownsScrub=onRulerAtDown&&inside(base,origin.x)&&touchesRulerPlayhead(origin.x,base.x(cursor()),gutter,base.width,18.dp.toPx())
            val inGrid=origin.x>=gutter&&origin.y>=ruler
            val paste=placement
            if(paste!=null&&inGrid&&writable){
                var last=first;var moved=false;var cancelled=false;var pinched=false
                var pair:List<Offset>?=null
                var pinchAxis:RollPinchAxis?=null
                val anchorTick=base.rawTickAt(origin.x)
                val anchorKey=base.keyAt(origin.y)
                val onGhost=if(paste.frame)anchorTick>=paste.tick && anchorTick<=paste.tick+paste.duration && anchorKey in paste.key..paste.key+paste.pitchSpan
                    else paste.notes.any{n->n.row==0 && anchorKey==paste.key+n.pitch && anchorTick>=paste.tick+n.start && anchorTick<=paste.tick+n.end}
                val minTick=-timelineOffset
                val maxTick=0x0fffffffL-timelineOffset
                var targetTick=paste.tick;var targetKey=paste.key
                var mode=CopyDragMode.UNDECIDED
                try{
                    while(last.pressed||pinched){
                        val event=awaitPointerEvent()
                        if(event.changes.any{it.isConsumed}){cancelled=true;break}
                        val fingers=event.changes.filter{it.pressed}
                        if(fingers.size>=2){
                            pinched=true;ghostDrag.value=null
                            val now=fingers.take(2).map{it.position}
                            val delta=now[1]-now[0]
                            if(pinchAxis==null)pinchAxis=rollPinchAxis(delta.x,delta.y)
                            pair?.let{pinch(it,now,checkNotNull(pinchAxis))}
                            pair=now;event.changes.forEach{it.consume()};continue
                        }
                        if(pinched){
                            pair=null;event.changes.forEach{it.consume()}
                            if(fingers.isEmpty())break else continue
                        }
                        val p=event.changes.firstOrNull{it.id==first.id}
                        if(p==null||p.isConsumed){cancelled=true;break}
                        last=p
                        if((p.position-origin).getDistance()>viewConfiguration.touchSlop&&!moved){
                            moved=true
                            mode=resolveCopyDrag(onGhost,p.uptimeMillis-first.uptimeMillis,viewConfiguration.longPressTimeoutMillis)
                        }
                        if(mode==CopyDragMode.PAN){
                            viewport.value=base.view.sourceTransform(base.fx(origin.x),base.fy(origin.y),
                                base.fx(p.position.x),base.fy(p.position.y),1.0,1.0,ppq,timelineOffset)
                        }else if(mode==CopyDragMode.MOVE){
                            targetTick=(if(onGhost)paste.tick+(base.rawTickAt(p.position.x)-anchorTick).roundToLong()
                                else base.rawTickAt(p.position.x).roundToLong()).coerceIn(minTick,maxTick)
                            targetKey=(if(onGhost)paste.key+base.keyAt(p.position.y)-anchorKey else base.keyAt(p.position.y)).coerceIn(0,127)
                            ghostDrag.value=paste.copy(tick=targetTick,key=targetKey,valid=null)
                        }
                        p.consume()
                    }
                    if(pinched||mode==CopyDragMode.PAN)viewportChanged()
                    else if(!cancelled){
                        if(mode==CopyDragMode.MOVE){
                            val at=if(onGhost)paste.tick+MidiFrame.snapDelta(targetTick-paste.tick,grid)
                                else snapTo((targetTick+timelineOffset).coerceAtLeast(0L),grid)-timelineOffset
                            place(at.coerceIn(minTick,maxTick),targetKey)
                        }else if(!onGhost)cancelPlacement()
                    }
                }finally{ghostDrag.value=null}
                return@awaitEachGesture
            }
            val single=currentSelection.singleOrNull()?.let(index::byId)?.takeIf{it.trackId==trackId}
            val directHit=hit(base,origin)
            val handlePart=single?.takeIf{writable&&inGrid&&(directHit==null||directHit.onEventId==it.onEventId)}?.let{hitResizeBracket(base.rect(it),origin,with(den){14.dp.toPx()})}
            val initialNote=if(handlePart!=null)single else directHit
            val priorFrame=marked.value?.takeIf{it.ids.isNotEmpty()&&writable&&inGrid}
            val priorFramePart=priorFrame?.let{f->hitResizeBracket(Rect(base.x(f.a),base.y(f.high),base.x(f.b),base.y(f.low)+base.row.toFloat()),origin,with(den){14.dp.toPx()})}
            val existing=priorFrame?.takeIf{priorFramePart!=null||it.contains(base.sourceTickAt(origin.x,timelineOffset),base.keyAt(origin.y))}
            val editableGrid=inGrid&&inside(base,origin.x)
            // Empty cells only insert on a deliberate, stationary tap. Existing note
            // bodies and brackets keep Android's usual drag threshold.
            val gestureSlop=if(editableGrid&&initialNote==null&&existing==null)
                minOf(viewConfiguration.touchSlop,with(den){4.dp.toPx()})else viewConfiguration.touchSlop
            var last=first;var moved=false;var released=false;var initialCancelled=false
            var pair:List<Offset>?=null
            val quick=withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis){
                while(!released&&!moved&&pair==null){
                    val e=awaitPointerEvent()
                    if(e.changes.any{it.isConsumed}){initialCancelled=true;break}
                    val fingers=e.changes.filter{it.pressed}
                    if(fingers.size>=2){pair=fingers.take(2).map{it.position};e.changes.forEach{it.consume()};break}
                    val c=e.changes.firstOrNull{it.id==first.id}
                    if(c==null||c.isConsumed){initialCancelled=true;break}
                    last=c; released=!c.pressed
                    moved=(c.position-origin).getDistance()>gestureSlop
                }
                true
            }
            if(initialCancelled)return@awaitEachGesture
            val held=quick==null
            if(released&&!moved){
                // A submitted optimistic transform may hide the source note while the old index
                // is still installed. Don't allow stale hit positions to create new notes.
                // Navigation (ruler seek and keyboard audition) is still available.
                if(inGrid&&!writable)return@awaitEachGesture
                if(existing==null)marked.value=null
                when{
                    origin.x>=gutter && origin.y<ruler&&inside(base,origin.x)->seek(onClipGrid(base.sourceTickAt(origin.x,timelineOffset)))
                    inGrid && existing==null && currentSelection.isNotEmpty() && (initialNote==null || initialNote.onEventId !in currentSelection)->{last.consume();select(emptySet());frameChosen(null)}
                    existing!=null->{select(existing.ids);frameChosen(MidiSelectionBounds(existing.a,existing.b,existing.low,existing.high,trackId,trackId));showContext(base,onClipGrid(base.sourceTickAt(origin.x,timelineOffset)),base.keyAt(origin.y),origin)}
                    initialNote!=null->{select(setOf(initialNote.onEventId));showContext(base,onClipGrid(base.sourceTickAt(origin.x,timelineOffset)),initialNote.key,origin)}
                    inGrid&&(currentSelection.isNotEmpty()||activeContext)->{last.consume();select(emptySet());frameChosen(null)}
                    editableGrid&&!selectMode&&writable->add(base.keyAt(origin.y),onClipGrid(base.sourceTickAt(origin.x,timelineOffset)))
                    else->select(emptySet())
                }
                return@awaitEachGesture
            }
            val explicitlySelecting=selectMode
            val existingFrame=existing
            // DOWN geometry, not the amount of time held, owns this edit. The same
            // two ends are available before selection, with the middle reserved for move.
            val directPart=directHit?.let{hitResizeBracket(base.rect(it),origin,with(den){14.dp.toPx()})}
            val canEdit=writable&&inGrid&&pair==null&&(existingFrame!=null||!explicitlySelecting&&initialNote!=null)
            val framePart=priorFramePart
            val part=when{
                framePart!=null->framePart
                handlePart!=null->handlePart
                existingFrame!=null->NoteTransform.MOVE
                directPart!=null->directPart
                else->NoteTransform.MOVE
            }
            val rectangle=writable&&editableGrid&&pair==null&&(!canEdit)&&(held||explicitlySelecting)
            val group=if(canEdit) {
                val ids=existingFrame?.ids?:setOf(initialNote!!.onEventId)
                val subset=if(existingFrame!=null){
                    val visible=noteSample.value?.list.orEmpty().filter{it.onEventId in ids}
                    if(visible.isEmpty())ids.asSequence().take(1).mapNotNull(index::byId).toList()else visible
                }else listOf(initialNote!!)
                DragGroup(ids,subset,existingFrame,existingFrame?.minStart?:initialNote!!.startTick,
                    existingFrame?.maxEnd?:initialNote!!.endTick,existingFrame?.minPitch?:initialNote!!.key,existingFrame?.maxPitch?:initialNote!!.key,
                    existingFrame?.minDuration?:requireNotNull(initialNote).let{(it.endTick-it.startTick).coerceAtLeast(0L)},part)
            }else null
            val allOwned=group!=null&&(group.ids.size==1&&group.preview.singleOrNull()?.let(ownerPredicate)==true||
                    group.ids.size>1&&group.ids.all{id->index.byId(id)?.let(ownerPredicate)==true})
            val gestureBounds=if(allOwned)(-timelineOffset)..(0x0fffffffL-timelineOffset) else timeBounds
            val auditionNote=group?.takeIf{it.part==NoteTransform.MOVE&&it.ids.size==1&&it.frame==null}?.preview?.singleOrNull()
            val audition=MoveAudition({pitch->auditionNote?.let{playMoved(it,pitch)}},{stopMoved()})
            fun moveTo(p:Offset,snapDrop:Boolean=false){
                val groupNow=group?:return
                // Keep the initial grab offset and follow the finger continuously. Snap a
                // signed delta only at drop; imported off-grid notes never jump backwards.
                val raw=(base.rawTickAt(p.x)-base.rawTickAt(origin.x)).roundToLong()
                val delta=if(snapDrop)MidiFrame.snapDelta(raw,grid) else raw
                val pitch=if(groupNow.part!=NoteTransform.MOVE)0 else (-((p.y-origin.y)/base.row).roundToInt()).coerceIn(-groupNow.minPitch,127-groupNow.maxPitch)
                val bounds=gestureBounds
                if(bounds!=null&&(groupNow.minTick<bounds.first||groupNow.maxTick>bounds.last))return
                val minDelta=if(groupNow.part==NoteTransform.RIGHT)-maxOf(0L,groupNow.minDuration-1L) else (bounds?.first?:0L)-groupNow.minTick
                val maxDelta=if(groupNow.part==NoteTransform.LEFT)maxOf(0L,groupNow.minDuration-1L) else (bounds?.last?:Long.MAX_VALUE)-groupNow.maxTick
                moveNote.value=DragDraft(groupNow,delta.coerceIn(minDelta,maxDelta),pitch)
                if(!snapDrop&&auditionNote!=null)audition.update(auditionNote.key+pitch)
            }
            val onRuler=onRulerAtDown&&pair==null
            val seeking=ownsScrub&&pair==null
            fun rulerPan(x:Float){
                viewport.value=bounded(base.view.copy(left=rulerPanLeft(base.view.left,base.view.span,base.gridWidth,origin.x,x)))
            }
            var end=last.position;var previous=origin
            var transformed=pair!=null
            var pinchAxis=pair?.let{val delta=it[1]-it[0];rollPinchAxis(delta.x,delta.y)}
            var panned=false
            var cancelled=false
            if(rectangle){marked.value=null;liveFrame.value=Rect(origin.x,origin.y,origin.x,origin.y)}
            var manipulationStarted=false
            fun begin(){if(!manipulationStarted){beginManipulation();manipulationStarted=true}}
            try{
                // A first motion beyond touch slop must be reflected immediately, not only at UP.
                if(moved&&pair==null&&group!=null){begin();moveTo(end)}
                if(moved&&seeking){begin();draftSeek.value=onClipGrid(base.sourceTickAt(end.x,timelineOffset))}
                if(moved&&pair==null&&!rectangle&&group==null&&!seeking){
                    begin()
                    if(onRuler)rulerPan(end.x)
                    else {
                        val g=metrics()
                        viewport.value=bounded(g.view.transform(g.fx(origin.x),g.fy(origin.y),g.fx(end.x),g.fy(end.y),1.0,1.0,ppq,maxOf(duration,(g.view.left+g.view.span*2).toLong()),minimumLeft))
                    }
                    previous=end;panned=true
                }
                while(last.pressed||pair!=null){
                    val e=awaitPointerEvent()
                    if(e.changes.any{it.isConsumed}){cancelled=true;break}
                    val fingers=e.changes.filter{it.pressed}
                    if(fingers.size>=2){
                        val now=fingers.take(2).map{it.position}
                        val old=pair
                        transformed=true;liveFrame.value=null;moveNote.value=null;draftSeek.value=null;audition.clear()
                        val delta=now[1]-now[0]
                        if(pinchAxis==null)pinchAxis=rollPinchAxis(delta.x,delta.y)
                        if(old!=null)pinch(old,now,checkNotNull(pinchAxis))
                        pair=now;fingers.forEach{it.consume()};continue
                    }
                    if(transformed){
                        pair=null
                        // Avoid a one-finger edit immediately after a pinch.
                        e.changes.forEach{it.consume()}
                        if(fingers.isEmpty())break
                        last=fingers.first();continue
                    }
                    val c=e.changes.firstOrNull{it.id==first.id}
                    if(c==null||c.isConsumed){cancelled=true;break}
                    last=c;end=c.position
                    if((end-origin).getDistance()>gestureSlop)moved=true
                    when{
                        rectangle->liveFrame.value=Rect(min(origin.x,end.x),min(origin.y,end.y),max(origin.x,end.x),max(origin.y,end.y))
                        group!=null&&moved->{begin();moveTo(end)}
                        seeking&&moved->{begin();draftSeek.value=onClipGrid(base.sourceTickAt(end.x,timelineOffset))}
                        moved->{
                            begin()
                            if(onRuler)rulerPan(end.x)
                            else {
                                val g=metrics()
                                viewport.value=bounded(g.view.transform(g.fx(previous.x),g.fy(previous.y),g.fx(end.x),g.fy(end.y),1.0,1.0,ppq,maxOf(duration,(g.view.left+g.view.span*2).toLong()),minimumLeft))
                            }
                            previous=end;panned=true
                        }
                    }
                    c.consume()
                }
                if(!cancelled){
                    when{
                        transformed||panned->viewportChanged()
                        rectangle&&moved->{
                            val r=liveFrame.value?:Rect(min(origin.x,end.x),min(origin.y,end.y),max(origin.x,end.x),max(origin.y,end.y))
                            val a=base.sourceTickAt(r.left,timelineOffset);val b=base.sourceTickAt(r.right,timelineOffset)
                            val k1=base.keyAt(r.top);val k2=base.keyAt(r.bottom)
                            val request=++frameGeneration[0]
                            frameScope.launch{
                                val picked=withContext(Dispatchers.Default){
                                    val exact=index.query(trackId,min(a,b),max(a,b),min(k1,k2),max(k1,k2))
                                    val ids=MidiFrame.select(exact,a,b,k1,k2)
                                    val members=exact.filter{it.onEventId in ids}
                                    DomainFrame(min(a,b),max(a,b),max(k1,k2),min(k1,k2),ids,
                                        members.minOfOrNull{it.startTick}?:min(a,b),members.maxOfOrNull{it.endTick}?:max(a,b),members.minOfOrNull{it.key}?:0,members.maxOfOrNull{it.key}?:127,
                                        members.minOfOrNull{(it.endTick-it.startTick).coerceAtLeast(0L)}?:1L)
                                }
                                if(request==frameGeneration[0]&&currentIndex===index&&currentTrack==trackId){
                                    marked.value=picked.takeIf{it.ids.isNotEmpty()};select(picked.ids)
                                    frameChosen(picked.takeIf{it.ids.isNotEmpty()}?.let{MidiSelectionBounds(it.a,it.b,it.low,it.high,trackId,trackId)})
                                    showContext(base,onClipGrid(min(a,b)),max(k1,k2),r.topLeft)
                                }
                            }
                        }
                        held&&editableGrid&&!moved&&writable->{
                            if(existingFrame==null)marked.value=null
                            select(existingFrame?.ids?:if(initialNote!=null)setOf(initialNote.onEventId)else emptySet())
                            if(existingFrame!=null)frameChosen(MidiSelectionBounds(existingFrame.a,existingFrame.b,existingFrame.low,existingFrame.high,trackId,trackId))
                            showContext(base,onClipGrid(base.sourceTickAt(origin.x,timelineOffset)),base.keyAt(origin.y),origin)
                        }
                        group!=null&&moved->{
                            moveTo(end,snapDrop=true)
                            moveNote.value?.let{d->
                            if(d.dt!=0L||d.dk!=0){
                                val previousFrame=group.frame
                                pending.value=d
                                marked.value=previousFrame?.moved(d.dt,d.dk,group.part)
                                select(group.ids)
                                edit(group.ids,d.dt,d.dk,group.part){ok->
                                    if(pending.value===d&&!ok){
                                        pending.value=null
                                        marked.value=previousFrame
                                    }else if(ok)frameChosen(marked.value?.let{MidiSelectionBounds(it.a,it.b,it.low,it.high,trackId,trackId)})
                                }
                            }
                            }
                        }
                        seeking||onRuler&&!moved&&inside(base,origin.x)->seek(draftSeek.value?:onClipGrid(base.sourceTickAt(origin.x,timelineOffset)))
                    }
                }
            } finally{
                if(cancelled&&onRuler&&panned&&!transformed)viewport.value=base.view
                audition.clear();liveFrame.value=null;moveNote.value=null;draftSeek.value=null
            }
        }
    }){
        Canvas(Modifier.matchParentSize().graphicsLayer()){
            if(size.width<=gutter||size.height<=ruler)return@Canvas
            val v=viewport.value
            val g=Metrics(v,size.width,size.height,gutter,ruler)
            val row=g.row.toFloat()
            val blackEnd=keyLeft+(gutter-keyLeft)*RailBlackEnd
            val rule=min(1.dp.toPx(),row*.12f)
            val held=rollKeys.value
            val tick=if(playbackNotes!=null)(cursor()+timelineOffset).coerceAtLeast(0L)else 0L
            fun down(key:Int)=key in held || playbackNotes?.hitNote(trackId,tick,tick,key)
                ?.let{tick in it.startTick until it.endTick}==true
            val native=drawContext.canvas.nativeCanvas
            val limitY=size.height-if(!currentVelocityVisible)23.dp.toPx()else 0f
            clipRect(keyLeft,ruler,gutter,size.height){
                drawRect(Color(0xFFCED1D5),Offset(keyLeft,ruler),Size(gutter-keyLeft,size.height-ruler))
                for(key in (v.highKey+1).coerceAtMost(127) downTo (v.lowKey-1).coerceAtLeast(0)){
                    if(isBlack(key))continue
                    val y=g.y(key)
                    val top=y-if(key<127&&isBlack(key+1))row*.5f else 0f
                    val bottom=y+row+if(key>0&&isBlack(key-1))row*.5f else 0f
                    val active=down(key)
                    drawRect(if(active)color else Color(0xFFE7E9EC),Offset(keyLeft,top+rule),
                        Size(gutter-keyLeft,(bottom-top-rule).coerceAtLeast(0f)))

                }
                for(key in v.highKey downTo v.lowKey){
                    if(!isBlack(key))continue
                    val y=g.y(key)
                    val active=down(key)
                    drawRect(if(active)color else Color(0xFF242629),Offset(keyLeft,y),
                        Size(blackEnd-keyLeft,row))
                    drawRect(if(active)color.copy(alpha=.70f)else Color(0xFF3D4148),Offset(blackEnd-2*rule,y),
                        Size(2*rule,row))
                }
                // Labels live in their own octave-spaced column. Drawing last
                // keeps them readable when a tall glyph spans an adjacent row.
                val pad=1.dp.toPx()
                labelPaint.color=0xFF202226.toInt()
                for(key in v.highKey downTo v.lowKey){
                    if(key%12!=0)continue
                    val label=midiKeyName(key)
                    val mark=octaveMark(g.y(key)+row*.5f,row,labelPaint.measureText(label),
                        labelPaint.ascent(),labelPaint.descent(),gutter-blackEnd,pad,ruler,limitY)?:continue
                    // Scale the canvas, not the paint shared with the beat ruler.
                    val save=native.save()
                    native.translate(gutter-pad,mark.baseline)
                    native.scale(mark.scale,mark.scale)
                    native.drawText(label,-labelPaint.measureText(label),0f,labelPaint)
                    native.restoreToCount(save)
                }
            }
        }
        Canvas(Modifier.matchParentSize().graphicsLayer()){
            val v=viewport.value;val g=Metrics(v,size.width,size.height,gutter,ruler)
            if(size.width<=gutter||size.height<=ruler)return@Canvas
            val native=drawContext.canvas.nativeCanvas
            val first=v.highKey;val last=v.lowKey
            val row=g.row.toFloat()
            for(key in first downTo last){
                val y=g.y(key);val bottom=y+row
                bodyPaint.color=if(isBlack(key))0xFF090909.toInt()else 0xFF151515.toInt()
                native.drawRect(gutter,max(y,ruler),size.width,min(bottom,size.height),bodyPaint)
                if(y>=ruler){bodyPaint.color=0xFF262626.toInt();native.drawLine(gutter,y,size.width,y,bodyPaint)}
            }
            bodyPaint.color=0xFF101010.toInt();native.drawRect(0f,0f,size.width,ruler,bodyPaint)
            val step=adaptiveGridStep(ppq,grid,v.span,g.gridWidth,with(den){11.dp.toPx()})
            for(tick in v.sourceGridLines(timelineOffset,step)){
                val x=g.x(tick)
                if(x>=gutter&&x<=size.width){
                    bodyPaint.color=0xFF222222.toInt()
                    native.drawLine(x,ruler,x,size.height,bodyPaint)
                }
            }
            // Shared meter-aware bar marks; no beat/subdivision text. Measure actual label
            // widths against available viewport and clip, so dense zoom can never pile text up.
            val gap=with(den){8.dp.toPx()};val inset=with(den){4.dp.toPx()}
            val marks=arrangementGrid(meters,v.projectStart(timelineOffset),v.projectEnd(timelineOffset),g.gridWidth,
                with(den){48.dp.toPx()},labelWidth={labelPaint.measureText(it.toString())},
                labelInset=inset,labelGap=gap,labelStart=0f,labelEnd=g.gridWidth)
            labelPaint.color=0xFFB3B3B3.toInt()
            var rightEdge=Float.NEGATIVE_INFINITY
            marks.forEach{mark->
                val x=g.x(mark.tick-timelineOffset)
                if(x>=gutter&&x<=size.width){
                    bodyPaint.color=if(mark.strong)0xFF414141.toInt()else 0xFF282828.toInt()
                    native.drawLine(x,if(mark.strong)ruler-with(den){4.dp.toPx()} else ruler,x,size.height,bodyPaint)
                    mark.bar?.let{bar->
                        val text=bar.toString();val left=x+inset;val right=left+labelPaint.measureText(text)
                        if(left>=rightEdge+gap&&right<=size.width-inset){
                            native.drawText(text,left,ruler-with(den){7.dp.toPx()}-labelPaint.descent(),labelPaint);rightEdge=right
                        }
                    }
                }
            }
            val notes=noteSample.value?.list.orEmpty()
            val masked=maskedIds.value
            val rgb=color.toArgb()
            clipRect(gutter,ruler,size.width,size.height){
                fun render(n:MidiNote,other:Boolean){
                    // Draw only this clip's source slice outside its audible window.
                    // The dim overlay below identifies saved material awaiting manual trim.
                    val range=when{
                        other->null // Its own clip trims were already applied in project time.
                        ownerPredicate(n)->null
                        timeBounds!=null&&sourceOwner!=null->max(timeBounds.first,sourceOwner.first)..min(timeBounds.last,sourceOwner.last)
                        else->timeBounds
                    }
                    val start=if(other)n.startTick-timelineOffset else n.startTick;val end=if(other)n.endTick-timelineOffset else n.endTick
                    if(range!=null && (range.last<=range.first||start>=range.last||end<range.first))return
                    val r=g.rect(if(range!=null)max(start,range.first)else start,if(range!=null)min(end,range.last)else end,n.key);if(r.right<gutter||r.left>size.width||r.bottom<ruler||r.top>size.height)return
                    if(other){
                        // A narrow neutral stripe remains distinct from editable, full-height notes.
                        val inset=(r.height*.25f).coerceAtMost(((r.height-1f)/2).coerceAtLeast(0f))
                        bodyPaint.setTimelineInk(0xFF69747B.toInt(),255)
                        native.drawRect(r.left,r.top+inset,r.right,r.bottom-inset,bodyPaint)
                        return
                    }
                    val chosen=n.onEventId in selected
                    bodyPaint.setTimelineInk(rgb,if(chosen)255 else 145+n.velocity*110/127)
                    native.drawRect(r.left,r.top,r.right,r.bottom,bodyPaint)
                    if(chosen)native.drawRect(r.left,r.top,r.right,r.bottom,selectedOutlinePaint)
                }
                if(ghost&&referenceFrame!=null){
                    val current=ghostSample.value
                    // Frozen notes are in project time. A different viewport can transform
                    // them immediately, but never reuse an older model or a different row.
                    val visible=if(current!=null && current.index===referenceFrame.index && current.trackId==trackId)
                        current.list else referenceFrame.notes
                    visible.forEach{render(it,true)}
                }
                notes.forEach{if(masked?.contains(it.onEventId)!=true)render(it,false)}
                if(timeBounds!=null){
                    val l=g.x(timeBounds.first).coerceIn(gutter,size.width);val r=g.x(timeBounds.last).coerceIn(gutter,size.width)
                    if(l>gutter)drawRect(Color.Black.copy(alpha=.68f),Offset(gutter,ruler),Size(l-gutter,size.height-ruler))
                    if(r<size.width)drawRect(Color.Black.copy(alpha=.68f),Offset(r,ruler),Size(size.width-r,size.height-ruler))
                }
            }
        }
        // Only this small layer reads per-frame cursor and transient gesture state.
        Canvas(Modifier.matchParentSize().graphicsLayer()){
            val v=viewport.value;val g=Metrics(v,size.width,size.height,gutter,ruler)
            val seekTick=draftSeek.value?:cursor()
            val x=g.x(seekTick)
            if(x in gutter..size.width)timelineCursor(x,ruler)
            clipRect(gutter,ruler,size.width,size.height){
                val takeNotes=take()
                // Completed notes in the current take remain visible without rebuilding the
                // immutable project/index per note-off. Only the recent bounded live overlay.
                for(i in (takeNotes.size-512).coerceAtLeast(0) until takeNotes.size){
                    val n=takeNotes[i]
                    if(n.trackId==trackId&&n.endTick>=v.startTick&&n.startTick<=v.endTick&&n.key in v.lowKey..v.highKey){
                        val r=g.rect(n.startTick,n.endTick,n.key);drawRect(color,r.topLeft,r.size)
                    }
                }
                for(insert in interaction.insertions){
                    if(insert.committed!=null && noteSample.value?.index===index)continue
                    val n=insert.note
                    if(n.trackId==trackId && n.endTick>=v.startTick && n.startTick<=v.endTick){
                        val r=g.rect(n.startTick,n.endTick,n.key);drawRect(color,r.topLeft,r.size)
                    }
                }
                val d=moveNote.value?:pending.value
                d?.group?.preview?.forEach{n->
                    val r=g.rect(d.start(n),d.end(n),n.key+d.dk)
                    drawRect(color,r.topLeft,r.size);drawRect(Color.White,r.topLeft,r.size,style=Stroke(1.5f))
                    if(d.group.ids.size==1)resizeGrips(r)
                }
                // Exact selected note remains visible even if overview sampling omitted it.
                if(d==null&&pasteVisual==null){
                    selected.singleOrNull()?.let(index::byId)?.takeIf{n->n.trackId==trackId&&(timeBounds==null||ownerPredicate(n)||n.startTick>=timeBounds.first&&n.endTick<=timeBounds.last)}?.let{n->
                        val r=g.rect(n);if(r.right>=gutter&&r.left<=size.width){
                            drawRect(color,r.topLeft,r.size);drawRect(Color.White,r.topLeft,r.size,style=Stroke(1.5f));resizeGrips(r)
                        }
                    }
                }
                val copied=ghostDrag.value?:pasteVisual
                if(copied!=null){
                    val ink=if(copied.valid==false)Color(0xFFD58D83)else Color.White
                    val outline=Stroke(1.5.dp.toPx(),pathEffect=PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(),3.dp.toPx())))
                    if(copied.frame){
                        val r=Rect(g.x(copied.tick),g.y(copied.key+copied.pitchSpan),g.x(copied.tick+copied.duration),g.y(copied.key)+g.row.toFloat())
                        drawRect(ink.copy(alpha=.08f),r.topLeft,r.size);drawRect(ink,r.topLeft,r.size,style=outline)
                    }
                    copied.notes.forEach{n->if(n.row==0&&copied.key+n.pitch in 0..127){
                        val r=g.rect(copied.tick+n.start,copied.tick+n.end,copied.key+n.pitch)
                        drawRect(ink.copy(alpha=.18f),r.topLeft,r.size)
                        drawRect(ink,r.topLeft,r.size,style=outline)
                    }}
                }
                val frame=moveNote.value?.let{it.group.frame?.moved(it.dt,it.dk,it.group.part)}?:marked.value
                val r=if(copied!=null)null else liveFrame.value?:frame?.let{Rect(g.x(min(it.a,it.b)),g.y(it.high),g.x(max(it.a,it.b)),g.y(it.low)+g.row.toFloat())}
                if(r!=null){
                    val l=max(gutter,r.left);val t=max(ruler,r.top);val right=min(size.width,r.right);val bottom=min(size.height,r.bottom)
                    if(right>l&&bottom>t){
                        drawRect(Color.White.copy(alpha=.09f),Offset(l,t),Size(right-l,bottom-t))
                        drawRect(Color.White.copy(alpha=.9f),Offset(l,t),Size(right-l,bottom-t),style=Stroke(with(den){1.dp.toPx()}))
                        if(liveFrame.value==null&&r.left>=gutter&&r.right<=size.width)resizeGrips(Rect(l,t,right,bottom))
                    }
                }
            }
        }
    }
}

@Composable
internal fun VelocityCanvas(
    modifier:Modifier,index:MidiNoteIndex,trackId:Long,selected:Set<Long>,color:Color,
    viewport:State<RollViewport>,ppq:Int,playheadProvider:()->Long,interaction:RollInteraction,editable:Boolean,onEdit:(Map<Long,Int>,(Boolean)->Unit)->Unit,onSelect:(Set<Long>)->Unit,timelineOffset:Long=0L,timeBounds:LongRange?=null,isOwnedCopy:(MidiNote)->Boolean={false}
){
    val den=LocalDensity.current
    val safeLeft=WindowInsets.displayCutout.union(WindowInsets.safeGestures).getLeft(den,LocalLayoutDirection.current).toFloat()
    val gutter=with(den){RollGutterWidth.dp.toPx()}+safeLeft
    val budget=remember{mutableIntStateOf(600)}
    val noteSample=rememberNotePreview(index,trackId,viewport,budget,false,interaction,2)
    val laneLabel=remember(den){Paint(Paint.ANTI_ALIAS_FLAG).apply{textSize=with(den){9.sp.toPx()};this.color=0xFFB0B0B0.toInt()}}
    val selection by rememberUpdatedState(selected)
    val ownerPredicate by rememberUpdatedState(isOwnedCopy)
    val edit by rememberUpdatedState(onEdit);val select by rememberUpdatedState(onSelect);val cursor by rememberUpdatedState(playheadProvider)
    val writable by rememberUpdatedState(editable)
    val draft=remember(trackId,interaction){mutableStateOf<VelocityDraft?>(null)}
    val pending=remember(trackId,interaction){mutableStateOf<VelocityDraft?>(null)}
    val hidden=remember(trackId,interaction){derivedStateOf(referentialEqualityPolicy()){
        (interaction.moving.value?:interaction.submitted.value)?.group?.ids
    }}
    var prev by remember(trackId,interaction){mutableStateOf(index,referentialEqualityPolicy())}
    LaunchedEffect(index,trackId,interaction){
        if(prev!==index){val old=pending.value;snapshotFlow{noteSample.value?.index===index}.first{it}
            if(old===pending.value)pending.value=null;prev=index}
    }
    Box(modifier.background(SurfaceDark).onSizeChanged{budget.intValue=(it.width/2).coerceIn(160,1000)}.semantics{
        contentDescription="Velocity lane. Drag a bar or draw across bars. Pinch with two fingers to zoom time. Exact values in Edit notes."
        editorViewport=EditorViewportEvidence(viewport.value.left,viewport.value.span,gutter,offset=timelineOffset)
    }
        .pointerInput(index,trackId,interaction,gutter,timeBounds){
            awaitEachGesture {
                val down=awaitFirstDown(requireUnconsumed=true)
                if(!writable||down.position.x<gutter)return@awaitEachGesture
                val g=Metrics(viewport.value,size.width.toFloat(),size.height.toFloat(),gutter,0f)
                val radius=with(den){14.dp.toPx()}
                val a=g.sourceTickAt(down.position.x-radius,timelineOffset);val b=g.sourceTickAt(down.position.x+radius,timelineOffset).coerceAtLeast(a+1)
                val tick=g.sourceTickAt(down.position.x,timelineOffset)
                val selectedOne=if(selection.size==1)selection.firstOrNull()?.let(index::byId)else null
                fun editableNote(n:MidiNote)=n.trackId==trackId &&
                    (timeBounds==null||ownerPredicate(n)||(n.startTick>=timeBounds.first&&n.endTick<=timeBounds.last))
                val hit=(selectedOne?.takeIf{editableNote(it)&&abs(g.x(it.startTick)-down.position.x)<=radius}
                    ?:index.nearestOnset(trackId,tick,max(tick-a,b-tick))?.takeIf(::editableNote))
                val selectedScope=selection.takeIf{hit!=null&&hit.onEventId in it}
                val ids=selectedScope?.filterTo(linkedSetOf()){id->index.byId(id)?.let(::editableNote)==true}
                    ?:hit?.let{setOf(it.onEventId)}?:emptySet()
                fun value(y:Float)=((1f-y/size.height.coerceAtLeast(1))*127).roundToInt().coerceIn(1,127)
                fun time(x:Float)=g.rawTickAt(x.coerceIn(gutter,size.width.toFloat().coerceAtLeast(gutter)))
                val stroke=VelocityStroke(index.notesForTrack(trackId)){n->
                    editableNote(n)&&(selectedScope==null||selectedScope.size==1||n.onEventId in selectedScope)
                }
                val live=VelocityDraft(stroke)
                val initialV=value(down.position.y)
                var lastX=time(down.position.x);var lastV=initialV;var painting=false
                var cancelled=false
                if(hit!=null){ids.forEach{stroke.values[it]=initialV};draft.value=live}
                down.consume()
                try{
                    while(true){
                        val e=awaitPointerEvent()
                        if(e.changes.any{it.isConsumed||it.id!=down.id&&it.pressed}){cancelled=true;break}
                        val next=e.changes.firstOrNull{it.id==down.id}
                        if(next==null||next.isConsumed){cancelled=true;break}
                        val x=time(next.position.x);val v=value(next.position.y)
                        if(!painting&&abs(next.position.x-down.position.x)>viewConfiguration.touchSlop){
                            painting=true
                            stroke.values.clear()
                            lastX=if(hit==null)time(down.position.x) else hit.startTick.toDouble()
                            lastV=initialV
                        }
                        if(painting){
                            stroke.segment(lastX,lastV,x,v)
                            lastX=x;lastV=v
                        }else if(v!=lastV){ids.forEach{stroke.values[it]=v};lastV=v}
                        live.revision++;draft.value=live
                        next.consume()
                        if(!next.pressed)break
                    }
                    if(!cancelled&&stroke.values.isNotEmpty()){
                        val edits=stroke.values.filter{(id,v)->index.byId(id)?.velocity!=v}
                        if(!painting&&ids.isNotEmpty())select(ids)
                        if(edits.isNotEmpty()){
                            pending.value=live
                            edit(edits){ok->if(!ok&&pending.value===live)pending.value=null}
                        }
                    }
                }finally{draft.value=null}
            }
        }
    ){
        Canvas(Modifier.matchParentSize().graphicsLayer()){
            val v=viewport.value;val g=Metrics(v,size.width,size.height,gutter,0f)
            drawRect(Panel,Offset.Zero,Size(gutter,size.height))
            drawLine(Line,Offset(gutter,size.height*.5f),Offset(size.width,size.height*.5f))
            val step=adaptiveGridStep(ppq,ppq.toLong(),v.span,g.gridWidth,with(den){15.dp.toPx()})
            for(tick in v.sourceGridLines(timelineOffset,step)){val x=g.x(tick);if(x>=gutter&&x<=size.width)drawLine(Line,Offset(x,0f),Offset(x,size.height))}
            // The resize thumb occupies the middle of the gutter; do not overlap it when
            // the lane is shallow or text is enlarged. Edit notes always has exact values.
            if(size.height>=(laneLabel.fontSpacing+4.dp.toPx())*2+18.dp.toPx()){
                drawContext.canvas.nativeCanvas.drawText("127",safeLeft+4,laneLabel.textSize+2,laneLabel)
                drawContext.canvas.nativeCanvas.drawText("1",safeLeft+4,size.height-3,laneLabel)
            }
            clipRect(gutter,0f,size.width,size.height){
                val hiddenIds=hidden.value
                val activeStroke=draft.value?:pending.value
                activeStroke?.revision // Invalidate draw only, once per pointer sample.
                noteSample.value?.list.orEmpty().forEach{n->
                    if(hiddenIds?.contains(n.onEventId)==true||timeBounds!=null&&!ownerPredicate(n)&&(n.startTick<timeBounds.first||n.startTick>=timeBounds.last))return@forEach
                    val x=g.x(n.startTick);if(x<gutter||x>size.width)return@forEach
                    val painted=activeStroke?.stroke?.values?.get(n.onEventId)
                    val y=size.height*(1f-(painted?:n.velocity)/127f)
                    drawLine(if(painted!=null||n.onEventId in selected)Color.White else color,Offset(x,y),Offset(x,size.height),with(den){1.6.dp.toPx()})
                }
                if(timeBounds!=null){
                    val l=g.x(timeBounds.first).coerceIn(gutter,size.width);val r=g.x(timeBounds.last).coerceIn(gutter,size.width)
                    if(l>gutter)drawRect(Color.Black.copy(alpha=.68f),Offset(gutter,0f),Size(l-gutter,size.height))
                    if(r<size.width)drawRect(Color.Black.copy(alpha=.68f),Offset(r,0f),Size(size.width-r,size.height))
                }
            }
        }
        Canvas(Modifier.matchParentSize().graphicsLayer()){
            val g=Metrics(viewport.value,size.width,size.height,gutter,0f)
            val x=g.x(cursor());if(x in gutter..size.width)drawLine(Color.White,Offset(x,0f),Offset(x,size.height),1.5f)
            for(insert in interaction.insertions){
                if(insert.committed!=null&&noteSample.value?.index===index)continue
                val n=insert.note
                if(n.trackId==trackId){
                    val x=g.x(n.startTick);if(x in gutter..size.width)drawLine(color,Offset(x,size.height*(1f-n.velocity/127f)),Offset(x,size.height),1.6.dp.toPx())
                }
            }
            (interaction.moving.value?:interaction.submitted.value)?.let{d->
                d.group.preview.forEach{n->val nx=g.x(d.start(n))
                    if(nx in gutter..size.width){val y=size.height*(1f-n.velocity/127f);drawLine(Color.White,Offset(nx,y),Offset(nx,size.height),3f)}}
            }
        }
    }
}

/** Dedicated sustain track: bars are actual held CC64 intervals, not a noisy velocity graph. */
@Composable
internal fun SustainCanvas(
    modifier:Modifier,index:MidiControlIndex,channel:Int,color:Color,viewport:State<RollViewport>,
    ppq:Int,grid:Long,playheadProvider:()->Long,selected:SustainHold?,editable:Boolean,
    onAdd:(Long,Long,(Boolean)->Unit)->Unit,onSelect:(SustainHold?)->Unit,onEdit:(SustainHold,Long,Long,(Boolean)->Unit)->Unit,
    projectedReadOnly:Boolean=false,onInspect:()->Unit={},timeBounds:LongRange?=null
){
    val den=LocalDensity.current
    val safeLeft=WindowInsets.displayCutout.union(WindowInsets.safeGestures).getLeft(den,LocalLayoutDirection.current).toFloat()
    val gutter=with(den){RollGutterWidth.dp.toPx()}+safeLeft
    val cursor by rememberUpdatedState(playheadProvider)
    val add by rememberUpdatedState(onAdd);val choose by rememberUpdatedState(onSelect);val edit by rememberUpdatedState(onEdit)
    val draft=remember(channel){mutableStateOf<SustainDrag?>(null)}
    val pending=remember(channel){mutableStateOf<SustainDrag?>(null)}
    val hidden=remember(channel){derivedStateOf(referentialEqualityPolicy()){(draft.value?:pending.value)?.hold}}
    val writable by rememberUpdatedState(editable)
    val selectedId=selected?.startEvent?.event?.id
    val chosenHold by rememberUpdatedState(selected)
    val budget=remember{mutableIntStateOf(300)}
    val heldSample=rememberSustainPreview(index,channel,viewport,ppq,budget)
    val valueTrace=remember(index,channel){mutableStateOf<List<Pair<Long,Int>>>(emptyList())}
    LaunchedEffect(index,channel,viewport){
        snapshotFlow{previewWindow(viewport.value,false) to budget.intValue}.conflate().collectLatest{(v,b)->
            val trace=withContext(Dispatchers.Default){
                index.pedalPreviewTrace(channel,v.ticks.first.coerceAtLeast(0L),v.ticks.last.coerceAtLeast(0L),b.coerceIn(32,600))
            }
            if(previewWindow(viewport.value,false)==v)valueTrace.value=trace
        }
    }
    var prev by remember(channel){mutableStateOf(index,referentialEqualityPolicy())}
    LaunchedEffect(index,channel){if(prev!==index){val old=pending.value;snapshotFlow{heldSample.value!=null}.first{it}
        if(old===pending.value)pending.value=null;prev=index}}
    val laneLabel=remember(den){Paint(Paint.ANTI_ALIAS_FLAG).apply{textSize=with(den){9.sp.toPx()};this.color=0xFFB0B0B0.toInt()}}
    Box(modifier.background(SurfaceDark).onSizeChanged{budget.intValue=(it.width/4).coerceIn(32,600)}
        .then(if(projectedReadOnly)Modifier.clickable(role=Role.Button,onClickLabel="Sustain options",onClick=onInspect)else Modifier).semantics{
            contentDescription=if(projectedReadOnly)"Sustain track. Playback view. Open Sustain options to edit the channel pedal." else "Sustain track. Tap a gap to add a pedal hold. Drag a hold or its ends to move or resize."
            editorViewport=EditorViewportEvidence(viewport.value.left,viewport.value.span,gutter)
        }
        .pointerInput(index,channel,grid,gutter,ppq,timeBounds){
            awaitEachGesture{
                val down=awaitFirstDown(requireUnconsumed=false)
                if(!writable||down.position.x<gutter)return@awaitEachGesture
                val g=Metrics(viewport.value,size.width.toFloat(),size.height.toFloat(),gutter,0f)
                val inside=timeBounds==null||g.rawTickAt(down.position.x)>=timeBounds.first&&g.rawTickAt(down.position.x)<timeBounds.last
                val raw=g.tickAt(down.position.x);val start=snapped(raw,grid).let{t->timeBounds?.let{t.coerceIn(it.first,it.last-1)}?:t}
                val body=if(inside)index.sustainHolds(channel,raw,(raw+1).coerceAtLeast(raw)).firstOrNull()else null
                val handle=with(den){13.dp.toPx()}
                val candidate=chosenHold?.takeIf{h->
                    val end=h.actualEndTick
                    end!=null&&(timeBounds==null||h.actualStartTick>=timeBounds.first&&end<=timeBounds.last)&&
                        (body==null||body.startEvent.event.id==h.startEvent.event.id)
                }
                val bracket=candidate?.let{h->hitResizeBracket(Rect(g.x(h.actualStartTick),size.height*.19f,g.x(requireNotNull(h.actualEndTick)),size.height*.82f),down.position,handle)}
                if(!inside&&bracket==null)return@awaitEachGesture
                val held=if(bracket!=null)candidate else body
                val actualStart=held?.actualStartTick?:start
                val actualEnd=held?.actualEndTick?:max(raw+ppq.toLong(),actualStart+ppq.toLong())
                if(timeBounds!=null&&held!=null&&(actualStart<timeBounds.first||held.actualEndTick==null||actualEnd>timeBounds.last))return@awaitEachGesture
                val edge=min(handle,(g.x(actualEnd)-g.x(actualStart)).coerceAtLeast(1f)*.25f)
                val leftHandle=bracket==NoteTransform.LEFT||bracket==null&&held!=null&&abs(g.x(actualStart)-down.position.x)<=edge
                val rightHandle=bracket==NoteTransform.RIGHT||bracket==null&&held!=null&&!leftHandle&&abs(g.x(actualEnd)-down.position.x)<=edge
                var last=down;var moved=false;var nextStart=actualStart;var nextEnd=actualEnd;var cancelled=false
                try{
                    while(last.pressed){
                        val ev=awaitPointerEvent()
                        val next=ev.changes.firstOrNull{it.id==down.id}
                        if(next==null||ev.changes.any{it.id!=down.id&&it.pressed}){cancelled=true;break}
                        last=next
                        if((last.position-down.position).getDistance()>viewConfiguration.touchSlop)moved=true
                        if(moved){
                            val delta=(g.rawTickAt(last.position.x)-g.rawTickAt(down.position.x)).roundToLong()
                            val endPoint=(start+delta).coerceAtLeast(0L)
                            when{
                                held==null->{nextStart=min(start,endPoint);nextEnd=max(start,endPoint).coerceAtLeast(nextStart+1)}
                                leftHandle->{nextStart=(actualStart+delta).coerceIn(0,(actualEnd-1).coerceAtLeast(0));nextEnd=actualEnd}
                                rightHandle->{nextStart=actualStart;nextEnd=(actualEnd+delta).coerceAtLeast(actualStart+1)}
                                else->{nextStart=(actualStart+delta).coerceAtLeast(0);nextEnd=nextStart+(actualEnd-actualStart).coerceAtLeast(1)}
                            }
                            if(timeBounds!=null){
                                if(held!=null&&!leftHandle&&!rightHandle){
                                    val len=actualEnd-actualStart
                                    nextStart=nextStart.coerceIn(timeBounds.first,timeBounds.last-len);nextEnd=nextStart+len
                                }else{
                                    nextStart=nextStart.coerceIn(timeBounds.first,timeBounds.last-1)
                                    nextEnd=nextEnd.coerceIn(nextStart+1,timeBounds.last)
                                }
                            }
                            draft.value=SustainDrag(held,nextStart,nextEnd)
                        }
                        last.consume()
                    }
                    if(!cancelled){
                        if(moved&&held!=null){
                            if(leftHandle)nextStart=(actualStart+MidiFrame.snapDelta(nextStart-actualStart,grid)).coerceIn(timeBounds?.first?:0L,actualEnd-1)
                            else if(rightHandle)nextEnd=(actualEnd+MidiFrame.snapDelta(nextEnd-actualEnd,grid)).coerceIn(actualStart+1,timeBounds?.last?:Long.MAX_VALUE)
                            else{val len=actualEnd-actualStart;nextStart=(actualStart+MidiFrame.snapDelta(nextStart-actualStart,grid)).coerceIn(timeBounds?.first?:0L,(timeBounds?.last?:Long.MAX_VALUE)-len);nextEnd=nextStart+len}
                        }
                        if(held==null){
                            choose(null)
                            if(!moved){
                                val limit=start+ppq.toLong().coerceAtLeast(1)
                                val next=index.query(channel,64,start,limit).firstOrNull{it.event.tick>start}?.event?.tick
                                nextStart=start;nextEnd=if(next!=null)(next-1).coerceAtLeast(start+1)else limit
                            }
                            if(timeBounds!=null){nextStart=nextStart.coerceIn(timeBounds.first,timeBounds.last-1);nextEnd=nextEnd.coerceIn(nextStart+1,timeBounds.last)}
                            val sent=SustainDrag(null,nextStart,nextEnd);pending.value=sent
                            add(nextStart,nextEnd){ok->if(!ok&&pending.value===sent)pending.value=null}
                        }else if(moved && (actualStart!=nextStart||actualEnd!=nextEnd)){
                            val sent=SustainDrag(held,nextStart,nextEnd);pending.value=sent
                            edit(held,nextStart,nextEnd){ok->if(!ok&&pending.value===sent)pending.value=null};choose(null)
                        }else choose(held)
                    }
                }finally{draft.value=null}
            }
        }
    ){
        Canvas(Modifier.matchParentSize().graphicsLayer()){
            val v=viewport.value;val g=Metrics(v,size.width,size.height,gutter,0f)
            drawRect(Panel,Offset.Zero,Size(gutter,size.height))
            drawContext.canvas.nativeCanvas.drawText("CC64",safeLeft+4,size.height*.58f,laneLabel)
            val step=adaptiveGridStep(ppq,ppq.toLong(),v.span,g.gridWidth,with(den){15.dp.toPx()})
            var tick=tickGridStart(v.startTick,step)
            while(tick<=v.endTick){val x=g.x(tick);if(x>=gutter)drawLine(Line,Offset(x,0f),Offset(x,size.height));if(tick>Long.MAX_VALUE-step)break;tick+=step}
            val h=size.height;val top=h*.19f;val bottom=h*.82f
            drawLine(Line,Offset(gutter,bottom),Offset(size.width,bottom),1f)
            clipRect(gutter,0f,size.width,size.height){
                val hiddenHold=hidden.value
                val points=valueTrace.value
                fun y(v:Int)=bottom-(bottom-top)*v/127f
                for(i in 1 until points.size){
                    val a=points[i-1];val b=points[i];val x1=g.x(a.first);val x2=g.x(b.first)
                    if(x2>=gutter&&x1<=size.width){
                        drawLine(solidTimelineInk(color,.8f),Offset(x1,y(a.second)),Offset(x2,y(a.second)),1.dp.toPx())
                        drawLine(solidTimelineInk(color,.8f),Offset(x2,y(a.second)),Offset(x2,y(b.second)),1.dp.toPx())
                    }
                }
                heldSample.value.orEmpty().forEach{hold->
                    if(hiddenHold!=null&&(hold.id==hiddenHold.startEvent.event.id ||
                        hold.id==null&&hold.end>hiddenHold.actualStartTick&&hold.start<(hiddenHold.actualEndTick?:Long.MAX_VALUE)))return@forEach
                    val a=max(gutter,g.x(hold.start));val b=min(size.width,g.x(hold.end))
                    if(b>a){
                        val chosen=hold.id!=null&&hold.id==selectedId
                        drawRect(solidTimelineInk(color,if(chosen).95f else .70f),Offset(a,top),Size(b-a,bottom-top))
                        if(chosen){drawRect(Color.White,Offset(a,top),Size(b-a,bottom-top),style=Stroke(1.4f));if(g.x(hold.start)>=gutter&&g.x(hold.end)<=size.width)resizeGrips(Rect(g.x(hold.start),top,g.x(hold.end),bottom))}
                    }
                }
                if(timeBounds!=null){
                    val l=g.x(timeBounds.first).coerceIn(gutter,size.width);val r=g.x(timeBounds.last).coerceIn(gutter,size.width)
                    if(l>gutter)drawRect(Color.Black.copy(alpha=.68f),Offset(gutter,0f),Size(l-gutter,size.height))
                    if(r<size.width)drawRect(Color.Black.copy(alpha=.68f),Offset(r,0f),Size(size.width-r,size.height))
                }
            }
        }
        Canvas(Modifier.matchParentSize().graphicsLayer()){
            val g=Metrics(viewport.value,size.width,size.height,gutter,0f)
            val x=g.x(cursor());if(x in gutter..size.width)drawLine(Color.White,Offset(x,0f),Offset(x,size.height),1.5f)
            (draft.value?:pending.value)?.let{d->
                val a=max(gutter,g.x(d.start));val b=min(size.width,g.x(d.end));val y=size.height*.19f
                if(b>a){
                    drawRect(color.copy(alpha=.45f),Offset(a,y),Size(b-a,size.height*.63f))
                    drawRect(Color.White,Offset(a,y),Size(b-a,size.height*.63f),style=Stroke(1.5f))
                }
            }
        }
    }
}

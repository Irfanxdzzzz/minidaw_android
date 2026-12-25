package game.papiano.midieditor.editor

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.safeGestures
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import game.papiano.midieditor.midi.MidiNote
import game.papiano.midieditor.midi.MidiFrame
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal val Panel = Color(0xFF101010)
internal val SurfaceDark = Color(0xFF000000)
internal val Line = Color(0xFF272727)
internal val Accent = Color(0xFFF3F3F3)
internal val TextMuted = Color(0xFFA7A7A7)
internal val Selection = Color(0xFFFFFFFF)
internal val TrackColors = listOf(Color(0xFFD17DA7), Color(0xFF78B4CE), Color(0xFF8DB57C), Color(0xFFD2AD73), Color(0xFFAE9BD1), Color(0xFF6EB8A8))
internal fun trackColor(index: Int) = TrackColors[index.mod(TrackColors.size)]

internal data class CcPoint(val trackId: Long, val id: Long, val tick: Long, val value: Int)
internal data class SelectionFrame(val start: Offset, val end: Offset) {
    val rect get() = Rect(min(start.x,end.x),min(start.y,end.y),max(start.x,end.x),max(start.y,end.y))
}
private data class MarkedFrame(val tickA:Long,val tickB:Long,val keyA:Int,val keyB:Int,val ids:Set<Long>)
private data class NoteDrag(val note: MidiNote, val resize: Boolean, val end: Offset)
private fun noteRect(g:RollGeometry,n:MidiNote):Rect {
    val left = g.x(n.startTick); val right = max(left+3f,g.x(n.endTick))
    return Rect(left, g.y(n.key)+1, right, g.y(n.key)+g.rowHeight-1)
}
private fun hit(g:RollGeometry,notes:List<MidiNote>,p:Offset):MidiNote? =
    notes.asReversed().firstOrNull { n ->
        val r = noteRect(g,n)
        p.x >= r.left - 3 && p.x <= r.right + 4 && p.y >= r.top && p.y <= r.bottom
    }
private fun DrawScope.label(text:String,x:Float,y:Float,paint:Paint,color:Int=android.graphics.Color.LTGRAY) {
    paint.color=color
    drawContext.canvas.nativeCanvas.drawText(text,x,y,paint)
}

@Composable
internal fun PianoRollCanvas(
    modifier: Modifier,
    notes: List<MidiNote>, ghostNotes: List<MidiNote>, selected: Set<Long>, color: Color,
    leftTick: Long, visibleTicks: Long, topKey: Int, keyCount: Int, ppq: Int, grid: Long,
    playhead: Long, selectTool: Boolean, canPaste: Boolean,
    onSeek: (Long)->Unit, onAdd:(Int,Long)->Unit, onSelect:(Set<Long>)->Unit,
    onEdit:(MidiNote,Long,Long,Int)->Unit, onPan:(Long,Int)->Unit,
    onHold:(Long,Int)->Unit, onPreview:(Int)->Unit, onZoom:(Float,Float)->Unit
) {
    val den = LocalDensity.current
    val insets=WindowInsets.displayCutout.union(WindowInsets.safeGestures)
    val safeLeft=insets.getLeft(den,LocalLayoutDirection.current).toFloat()
    val safeTop=insets.getTop(den).toFloat()
    val gutterPx=with(den){38.dp.toPx()}+safeLeft
    val rulerPx=with(den){25.dp.toPx()}+safeTop
    val paint = remember(den){Paint(Paint.ANTI_ALIAS_FLAG).apply{textSize=with(den){10.sp.toPx()}}}
    val visibleNotes=remember(notes,leftTick,visibleTicks,topKey,keyCount){notes.filter{n->n.endTick>=leftTick && n.startTick<=leftTick+visibleTicks && n.key<=topKey && n.key>topKey-keyCount}}
    val visibleGhost=remember(ghostNotes,leftTick,visibleTicks,topKey,keyCount){ghostNotes.filter{n->n.endTick>=leftTick && n.startTick<=leftTick+visibleTicks && n.key<=topKey && n.key>topKey-keyCount}}
    val current by rememberUpdatedState(visibleNotes)
    val selectMode by rememberUpdatedState(selectTool)
    val pasteMode by rememberUpdatedState(canPaste)
    val geometry = { w:Float,h:Float -> RollGeometry(w,h,leftTick,visibleTicks,topKey,keyCount,gutterPx,rulerPx,grid) }
    var frame by remember { mutableStateOf<SelectionFrame?>(null) }
    var marked by remember { mutableStateOf<MarkedFrame?>(null) }
    LaunchedEffect(selected){if(marked?.ids!=selected)marked=null}
    LaunchedEffect(notes){marked=null}
    val zoom by rememberUpdatedState(onZoom)
    var drag by remember { mutableStateOf<NoteDrag?>(null) }
    val add by rememberUpdatedState(onAdd); val seek by rememberUpdatedState(onSeek)
    val select by rememberUpdatedState(onSelect); val edit by rememberUpdatedState(onEdit)
    val pan by rememberUpdatedState(onPan); val hold by rememberUpdatedState(onHold)
    val preview by rememberUpdatedState(onPreview)
    Canvas(
        modifier.background(SurfaceDark).semantics { contentDescription = "Piano roll. Hold and drag to select an area; Editing tools has accessible controls." }
          .pointerInput(leftTick,visibleTicks,topKey,keyCount,grid,gutterPx,rulerPx) {
              awaitEachGesture {
                  val geom = geometry(size.width.toFloat(),size.height.toFloat())
                  val down = awaitFirstDown(requireUnconsumed=false)
                  val initial = down.position
                  val note = if (initial.x >= gutterPx && initial.y >= rulerPx) hit(geom,current,initial) else null
                  // Wait for a release or movement; no data is changed during a gesture.
                  var last = down
                  var moved = false
                  var released = false
                  var pinchStart:List<Offset>?=null
                  val quick = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                      while (!released && !moved) {
                          val event=awaitPointerEvent()
                          if(event.changes.count{it.pressed}>1) {
                              pinchStart=event.changes.filter{it.pressed}.take(2).map{it.position}
                              event.changes.forEach{it.consume()}
                              moved=true
                              break
                          }
                          val c=event.changes.firstOrNull{it.id==down.id} ?: break
                          last=c
                          if (!c.pressed){ released=true; break }
                          if ((c.position-initial).getDistance()>viewConfiguration.touchSlop) moved=true
                      }
                      true
                  }
                  if(pinchStart!=null){
                      val start=pinchStart!!
                      var finish=start
                      while(true){
                          val event=awaitPointerEvent()
                          val pair=event.changes.filter{it.pressed}.take(2)
                          if(pair.size<2)break
                          finish=pair.map{it.position}
                          pair.forEach{it.consume()}
                      }
                      val initialGap=start[1]-start[0];val finalGap=finish[1]-finish[0]
                      val floor=with(den){28.dp.toPx()}
                      val ratio=(finalGap.getDistance()/initialGap.getDistance().coerceAtLeast(floor)).coerceIn(.25f,4f)
                      val x=if(abs(initialGap.x)>=floor)(abs(finalGap.x)/abs(initialGap.x)).coerceIn(.25f,4f) else 1f
                      val y=if(abs(initialGap.y)>=floor)(abs(finalGap.y)/abs(initialGap.y)).coerceIn(.25f,4f) else 1f
                      if(abs(x-1f)>.08f || abs(y-1f)>.08f)zoom(x,y) else if(abs(ratio-1f)>.08f)zoom(ratio,1f)
                      return@awaitEachGesture
                  }
                  val longPress = quick == null
                  if (released) {
                      marked=null
                      when {
                          initial.x>=safeLeft && initial.x<gutterPx && initial.y>=rulerPx -> preview(geom.keyAt(initial.y))
                          initial.y < rulerPx && initial.x >= gutterPx -> seek(geom.snapTick(geom.tickAt(initial.x)))
                          initial.x >= gutterPx && initial.y >= rulerPx && note!=null -> {
                              select(setOf(note.onEventId));hold(geom.snapTick(geom.tickAt(initial.x)),geom.keyAt(initial.y))
                          }
                          initial.x >= gutterPx && initial.y >= rulerPx && !selectMode -> add(geom.keyAt(initial.y),geom.snapTick(geom.tickAt(initial.x)))
                          else -> select(emptySet())
                      }
                      return@awaitEachGesture
                  }
                  val region = initial.x >= gutterPx && initial.y >= rulerPx
                  val drawingFrame = region && (longPress || selectMode)
                  val editing = region && !drawingFrame && note != null
                  val resize = editing && noteRect(geom,note!!).width > with(den){18.dp.toPx()} && (noteRect(geom,note!!).right-initial.x) <= min(with(den){14.dp.toPx()},noteRect(geom,note!!).width/3f)
                  if (drawingFrame) frame=SelectionFrame(initial,last.position)
                  else if (editing) drag=NoteDrag(note!!,resize,last.position-initial)
                  var end=last.position
                  var cancelled=false
                  try {
                      while(last.pressed) {
                          val event = awaitPointerEvent()
                          if(event.changes.count{it.pressed}>1){cancelled=true;break}
                          val c = event.changes.firstOrNull{it.id==down.id} ?: break
                          last=c; end=c.position
                          if ((end-initial).getDistance()>viewConfiguration.touchSlop) moved=true
                          if (drawingFrame) frame=SelectionFrame(initial,end)
                          else if(editing) drag=NoteDrag(note!!,resize,end-initial)
                          c.consume()
                      }
                      if(!cancelled) {
                          when {
                              drawingFrame && moved -> {
                                  val bounds=SelectionFrame(initial,end).rect
                                  val a=geom.tickAt(bounds.left);val b=geom.tickAt(bounds.right)
                                  val k1=geom.keyAt(bounds.top);val k2=geom.keyAt(bounds.bottom)
                                  val ids=MidiFrame.select(current,a,b,k1,k2)
                                  marked=MarkedFrame(a,b,k1,k2,ids)
                                  select(ids)
                                  // Action strip anchors above the marked rectangle, not across note content.
                                  hold(geom.snapTick(a),k1)
                              }
                              longPress && region && !moved -> {
                                  marked=null
                                  // A destination hold after Copy is a fresh placement, not a stale source selection.
                                  select(if(note!=null && !pasteMode)setOf(note.onEventId) else emptySet())
                                  hold(geom.snapTick(geom.tickAt(initial.x)),geom.keyAt(initial.y))
                              }
                              editing && moved -> {
                                  val n=note!!
                                  marked=null
                                  select(setOf(n.onEventId))
                                  val dx=((end.x-initial.x)/geom.pxPerTick).roundToLong()
                                  val pitch=(n.key-((end.y-initial.y)/geom.rowHeight).roundToInt()).coerceIn(0,127)
                                  if(resize) edit(n,n.startTick,max(n.startTick+1,geom.snapTick(n.endTick+dx)),n.key)
                                  else {
                                      val start=geom.snapTick(n.startTick+dx)
                                      edit(n,start,start+(n.endTick-n.startTick),pitch)
                                  }
                              }
                              initial.y < rulerPx && region.not() && initial.x>=gutterPx -> seek(geom.snapTick(geom.tickAt(end.x)))
                              moved -> pan(-((end.x-initial.x)/geom.pxPerTick).roundToLong(),((end.y-initial.y)/geom.rowHeight).roundToInt())
                          }
                      }
                  } finally {frame=null;drag=null}
              }
          }
    ) {
        val g=geometry(size.width,size.height)
        if(size.width<=g.gutter || size.height<=g.ruler) return@Canvas
        for (i in 0 until keyCount) {
            val key=topKey-i
            if(key<0) break
            val y=g.y(key)
            drawRect(if(isBlack(key))Color(0xFF090909) else Color(0xFF141414),Offset(g.gutter,y),Size(size.width-g.gutter,g.rowHeight))
            drawRect(if(isBlack(key))Color(0xFF222222) else Color(0xFFE7E7E7),Offset(0f,y),Size(g.gutter,g.rowHeight-1))
            if(key.mod(12)==0) {
                label(midiKeyName(key),safeLeft+4f,y+g.rowHeight*0.72f,paint,if(isBlack(key))android.graphics.Color.WHITE else android.graphics.Color.DKGRAY)
                drawLine(Line.copy(alpha=.95f),Offset(g.gutter,y),Offset(size.width,y),1.2f)
            } else drawLine(Line.copy(alpha=.5f),Offset(g.gutter,y),Offset(size.width,y),.7f)
        }
        drawRect(Panel,Offset.Zero,Size(size.width,g.ruler))
        label("KEY",safeLeft+4f,safeTop+(g.ruler-safeTop)*.68f,paint)
        val beat=ppq.toLong().coerceAtLeast(1L)
        val step=if(grid>0) max(1L,grid) else beat
        val minStep=if(visibleTicks/step>300)beat else step
        var t=(leftTick/minStep)*minStep
        val end=leftTick+visibleTicks
        while(t<=end) {
            val x=g.x(t)
            if(x>=g.gutter) {
                val major=t%(beat*4)==0L
                val quarter=t%beat==0L
                drawLine(if(major)Color(0xFF404040) else if(quarter)Color(0xFF292929) else Line.copy(alpha=.7f),Offset(x,if(quarter)0f else g.ruler),Offset(x,size.height),if(major)1.4f else .7f)
                if(major) label("q"+(t/beat+1),x+4,safeTop+(g.ruler-safeTop)*.68f,paint)
            }
            t+=minStep
        }
        drawLine(Line,Offset(g.gutter,0f),Offset(g.gutter,size.height),1.4f)
        clipRect(g.gutter,g.ruler,size.width,size.height) {
            fun render(n:MidiNote, ghost:Boolean) {
                if(!g.visibleKey(n.key) || n.endTick<leftTick || n.startTick>leftTick+visibleTicks) return
                val r=noteRect(g,n)
                val marked=n.onEventId in selected
                val fill=if(ghost)TextMuted.copy(alpha=.20f) else if(marked)color.copy(alpha=1f)else color.copy(alpha=.60f + n.velocity/127f*.36f)
                drawRect(fill,r.topLeft,r.size)
                if(!ghost) {
                    if(marked)drawRect(Selection,r.topLeft,r.size,style=Stroke(1.4f))
                    if(r.width>with(den){20.dp.toPx()})drawRect(Color.Black.copy(alpha=.16f),Offset(r.right-3,r.top),Size(3f,r.height))
                    if(r.width>with(den){30.dp.toPx()} && r.height>=paint.textSize+2f)label(midiKeyName(n.key),r.left+4,r.top+r.height*.76f,paint,android.graphics.Color.BLACK)
                }
            }
            visibleGhost.forEach{render(it,true)}
            visibleNotes.forEach{n ->
                val move=drag
                if(move?.note?.onEventId==n.onEventId) {
                    val diff=(move.end.x/g.pxPerTick).roundToLong()
                    if(move.resize) render(n.copy(endTick=max(n.startTick+1,g.snapTick(n.endTick+diff))),false)
                    else {
                        val start=g.snapTick(n.startTick+diff)
                        render(n.copy(startTick=start,endTick=start+(n.endTick-n.startTick),key=(n.key-(move.end.y/g.rowHeight).roundToInt()).coerceIn(0,127)),false)
                    }
                } else render(n,false)
            }
            val activeRect=frame?.rect ?: marked?.let{m->
                Rect(g.x(min(m.tickA,m.tickB)),g.y(max(m.keyA,m.keyB)),
                    g.x(max(m.tickA,m.tickB)),g.y(min(m.keyA,m.keyB))+g.rowHeight)
            }
            activeRect?.let { r ->
                val clipped=Rect(r.left.coerceAtLeast(g.gutter),r.top.coerceAtLeast(g.ruler),r.right.coerceAtMost(size.width),r.bottom.coerceAtMost(size.height))
                if(clipped.width>0&&clipped.height>0){
                    drawRect(Selection.copy(alpha=.10f),clipped.topLeft,clipped.size)
                    drawRect(Selection.copy(alpha=.90f),clipped.topLeft,clipped.size,style=Stroke(1.8f))
                    val handle=with(den){4.dp.toPx()}
                    listOf(clipped.topLeft,Offset(clipped.right,clipped.top),Offset(clipped.left,clipped.bottom),clipped.bottomRight).forEach{corner->
                        drawRect(Selection,corner-Offset(handle/2,handle/2),Size(handle,handle))
                    }
                }
            }
            val x=g.x(playhead)
            if(x in g.gutter..size.width) drawLine(Accent,Offset(x,g.ruler),Offset(x,size.height),1.7f)
        }
    }
}

@Composable
internal fun VelocityCanvas(
    modifier: Modifier, notes: List<MidiNote>, selected: Set<Long>, color: Color,
    leftTick: Long, visibleTicks: Long, ppq:Int, playhead:Long,
    onEdit:(List<MidiNote>,Int)->Unit, onSelect:(Set<Long>)->Unit
) {
    val den=LocalDensity.current
    val safeLeft=WindowInsets.displayCutout.union(WindowInsets.safeGestures).getLeft(den,LocalLayoutDirection.current).toFloat()
    val gutter=with(den){38.dp.toPx()}+safeLeft
    val visible=remember(notes,leftTick,visibleTicks){notes.filter{it.startTick in leftTick..leftTick+visibleTicks}}
    val currentNotes by rememberUpdatedState(visible)
    val allCurrentNotes by rememberUpdatedState(notes)
    val selection by rememberUpdatedState(selected)
    val callback by rememberUpdatedState(onEdit); val select by rememberUpdatedState(onSelect)
    var sample by remember { mutableStateOf<Pair<Set<Long>,Int>?>(null) }
    val paint=remember(den){Paint(Paint.ANTI_ALIAS_FLAG).apply{textSize=with(den){9.sp.toPx()}}}
    fun closest(items:List<MidiNote>,x:Float,width:Float):MidiNote? {
        val scale=max(1f,width-gutter)/visibleTicks
        val visible=items.filter { it.startTick in leftTick..leftTick+visibleTicks }
        return visible.minByOrNull { abs(gutter+(it.startTick-leftTick)*scale-x) }?.takeIf { abs(gutter+(it.startTick-leftTick)*scale-x)<max(with(den){18.dp.toPx()},scale*ppq*.125f) }
    }
    Canvas(modifier.background(SurfaceDark).semantics { contentDescription="Velocity bars. Drag up or down or open Edit notes for exact velocity." }
        .pointerInput(leftTick,visibleTicks,gutter){
            awaitEachGesture {
                val down=awaitFirstDown(requireUnconsumed=false)
                if(down.position.x<gutter) return@awaitEachGesture
                val n=closest(currentNotes.filter{it.onEventId in selection},down.position.x,size.width.toFloat())?:closest(currentNotes,down.position.x,size.width.toFloat())?:return@awaitEachGesture
                val ids=if(n.onEventId in selection && selection.isNotEmpty())selection else setOf(n.onEventId)
                fun value(y:Float)=((1f-y/size.height)*127f).roundToInt().coerceIn(1,127)
                var v=value(down.position.y);sample=ids to v
                try {
                    var change=down
                    while(change.pressed) {
                        change=awaitPointerEvent().changes.firstOrNull{it.id==down.id}?:break
                        v=value(change.position.y);sample=ids to v;change.consume()
                    }
                    select(ids);callback(allCurrentNotes.filter{it.onEventId in ids},v)
                } finally { sample=null }
            }
        }
    ){
        val scale=max(1f,size.width-gutter)/visibleTicks
        drawRect(Panel,Offset.Zero,Size(gutter,size.height))
        label("127",safeLeft+5f,paint.textSize+2,paint);label("64",safeLeft+5f,size.height*.52f+paint.textSize*.3f,paint);label("1",safeLeft+5f,size.height-4,paint)
        drawLine(Line,Offset(gutter,size.height*.5f),Offset(size.width,size.height*.5f))
        var beat=(leftTick/ppq)*ppq
        while(beat<leftTick+visibleTicks){
            val x=gutter+(beat-leftTick)*scale
            if(x>=gutter)drawLine(Line,Offset(x,0f),Offset(x,size.height),.7f)
            beat+=ppq
        }
        clipRect(gutter,0f,size.width,size.height) {
            visible.forEach { n ->
                if(n.startTick in leftTick..leftTick+visibleTicks) {
                    val x=gutter+(n.startTick-leftTick)*scale
                    val v=sample?.takeIf{n.onEventId in it.first}?.second?:n.velocity
                    val y=size.height*(1-v/127f)
                    val active=n.onEventId in selected || sample?.first?.contains(n.onEventId)==true
                    drawLine(if(active)Selection else color,Offset(x,y),Offset(x,size.height),if(active)4f else 3f)
                    drawCircle(if(active)Selection else color,3.5f,Offset(x,y))
                }
            }
            val x=gutter+(playhead-leftTick)*scale
            if(x in gutter..size.width)drawLine(Accent,Offset(x,0f),Offset(x,size.height),1.5f)
        }
    }
}

@Composable
internal fun SustainCanvas(
    modifier:Modifier, points:List<CcPoint>, previousValue:Int,
    leftTick:Long,visibleTicks:Long,grid:Long,ppq:Int,playhead:Long,
    selected:Long?, onEdit:(CcPoint?,Long,Int)->Unit,onSelect:(CcPoint?)->Unit
) {
    val den=LocalDensity.current
    val safeLeft=WindowInsets.displayCutout.union(WindowInsets.safeGestures).getLeft(den,LocalLayoutDirection.current).toFloat()
    val gutter=with(den){38.dp.toPx()}+safeLeft
    val paint=remember(den){Paint(Paint.ANTI_ALIAS_FLAG).apply{textSize=with(den){9.sp.toPx()}}}
    val visiblePoints=remember(points,leftTick,visibleTicks){points.filter{it.tick in leftTick..leftTick+visibleTicks}}
    val current by rememberUpdatedState(visiblePoints); val edit by rememberUpdatedState(onEdit);val select by rememberUpdatedState(onSelect)
    var dragPoint by remember { mutableStateOf<CcPoint?>(null) }
    Canvas(modifier.background(SurfaceDark).semantics { contentDescription="Sustain CC64 channel lane. Tap a value or drag a point; CC list provides exact editing." }
        .pointerInput(leftTick,visibleTicks,grid,gutter){
            awaitEachGesture {
                val scale=max(1f,size.width-gutter)/visibleTicks
                fun value(y:Float)=((1-y/size.height)*127).roundToInt().coerceIn(0,127)
                fun tick(x:Float)=snapTo(leftTick+((x-gutter)/scale).roundToLong(),grid)
                val down=awaitFirstDown(requireUnconsumed=false)
                if(down.position.x<gutter)return@awaitEachGesture
                val existing=current.minByOrNull { abs(gutter+(it.tick-leftTick)*scale-down.position.x) }?.takeIf {
                    abs(gutter+(it.tick-leftTick)*scale-down.position.x)<with(den){18.dp.toPx()}
                }
                var pos=down.position; var moved=false
                var c=down
                try {
                    while(c.pressed) {
                        c=awaitPointerEvent().changes.firstOrNull{it.id==down.id}?:break
                        pos=c.position; if((pos-down.position).getDistance()>viewConfiguration.touchSlop)moved=true
                        if(moved)dragPoint=CcPoint(existing?.trackId?:-1,existing?.id?:-1,tick(pos.x),value(pos.y))
                        c.consume()
                    }
                    if(existing!=null && !moved)select(existing)
                    else edit(existing,tick(pos.x),value(pos.y))
                } finally {dragPoint=null}
            }
        }
    ){
        val scale=max(1f,size.width-gutter)/visibleTicks
        fun x(t:Long)=gutter+(t-leftTick)*scale
        fun y(v:Int)=size.height*(1-v/127f)
        drawRect(Panel,Offset.Zero,Size(gutter,size.height))
        label("127",safeLeft+5f,paint.textSize+2,paint);label("64",safeLeft+5f,size.height*.52f+paint.textSize*.3f,paint);label("0",safeLeft+5f,size.height-4,paint)
        drawLine(Line,Offset(gutter,y(64)),Offset(size.width,y(64)))
        var beat=(leftTick/ppq)*ppq
        while(beat<leftTick+visibleTicks){if(x(beat)>=gutter)drawLine(Line,Offset(x(beat),0f),Offset(x(beat),size.height),.7f);beat+=ppq}
        val lane=(visiblePoints.filter{it.id!=dragPoint?.id}+listOfNotNull(dragPoint)).sortedBy{it.tick}
        clipRect(gutter,0f,size.width,size.height){
            var last=Offset(gutter,y(previousValue))
            lane.filter{it.tick in leftTick..leftTick+visibleTicks}.forEach{p->
                val pos=Offset(x(p.tick), y(p.value))
                drawLine(Accent, last, Offset(pos.x,last.y),2f)
                drawLine(Accent,Offset(pos.x,last.y),pos,2f)
                drawCircle(if(p.id==selected)Selection else Accent,5.5f,Offset(pos.x,pos.y.coerceIn(5.5f,size.height-5.5f)))
                last=pos
            }
            drawLine(Accent,last,Offset(size.width,last.y),2f)
            if(x(playhead) in gutter..size.width)drawLine(Selection.copy(alpha=.6f),Offset(x(playhead),0f),Offset(x(playhead),size.height),1f)
        }
    }
}

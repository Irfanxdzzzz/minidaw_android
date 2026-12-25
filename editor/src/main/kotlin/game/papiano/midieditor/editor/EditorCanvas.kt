package game.papiano.midieditor.editor

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import game.papiano.midieditor.midi.MidiNote
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal val Panel = Color(0xFF17191C)
internal val SurfaceDark = Color(0xFF101214)
internal val Line = Color(0xFF303338)
internal val Accent = Color(0xFFFFAB40)
internal val TextMuted = Color(0xFFAEB2B8)
internal val Selection = Color(0xFFEDF4FF)
internal val TrackColors = listOf(Color(0xFFEFAD54), Color(0xFF70B6D4), Color(0xFFA2C282), Color(0xFFD696B4), Color(0xFFB6A7E1), Color(0xFF6BBCA9))
internal fun trackColor(index: Int) = TrackColors[index.mod(TrackColors.size)]

internal data class CcPoint(val trackId: Long, val id: Long, val tick: Long, val value: Int)
internal data class SelectionFrame(val start: Offset, val end: Offset) {
    val rect get() = Rect(min(start.x,end.x),min(start.y,end.y),max(start.x,end.x),max(start.y,end.y))
}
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
    onHold:(Long,Int)->Unit, onPreview:(Int)->Unit
) {
    val den = LocalDensity.current
    val gutterPx=with(den){38.dp.toPx()}; val rulerPx=with(den){25.dp.toPx()}
    val paint = remember(den){Paint(Paint.ANTI_ALIAS_FLAG).apply{textSize=with(den){10.sp.toPx()}}}
    val visibleNotes=remember(notes,leftTick,visibleTicks,topKey,keyCount){notes.filter{n->n.endTick>=leftTick && n.startTick<=leftTick+visibleTicks && n.key<=topKey && n.key>topKey-keyCount}}
    val visibleGhost=remember(ghostNotes,leftTick,visibleTicks,topKey,keyCount){ghostNotes.filter{n->n.endTick>=leftTick && n.startTick<=leftTick+visibleTicks && n.key<=topKey && n.key>topKey-keyCount}}
    val current by rememberUpdatedState(visibleNotes)
    val selectMode by rememberUpdatedState(selectTool)
    val pasteMode by rememberUpdatedState(canPaste)
    val geometry = { w:Float,h:Float -> RollGeometry(w,h,leftTick,visibleTicks,topKey,keyCount,gutterPx,rulerPx,grid) }
    var frame by remember { mutableStateOf<SelectionFrame?>(null) }
    var drag by remember { mutableStateOf<NoteDrag?>(null) }
    val add by rememberUpdatedState(onAdd); val seek by rememberUpdatedState(onSeek)
    val select by rememberUpdatedState(onSelect); val edit by rememberUpdatedState(onEdit)
    val pan by rememberUpdatedState(onPan); val hold by rememberUpdatedState(onHold)
    val preview by rememberUpdatedState(onPreview)
    Canvas(
        modifier.background(SurfaceDark).semantics { contentDescription = "Piano roll. Use Edit notes for non-gesture controls." }
          .pointerInput(leftTick,visibleTicks,topKey,keyCount,grid) {
              awaitEachGesture {
                  val geom = geometry(size.width.toFloat(),size.height.toFloat())
                  val down = awaitFirstDown(requireUnconsumed=false)
                  val initial = down.position
                  val note = if (initial.x >= gutterPx && initial.y >= rulerPx) hit(geom,current,initial) else null
                  // Wait for a release or movement; no data is changed during a gesture.
                  var last = down
                  var moved = false
                  var released = false
                  val quick = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                      while (!released && !moved) {
                          val event=awaitPointerEvent()
                          if(event.changes.count{it.pressed}>1) {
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
                  val longPress = quick == null
                  if (released) {
                      when {
                          initial.x < gutterPx && initial.y >= rulerPx -> preview(geom.keyAt(initial.y))
                          initial.y < rulerPx && initial.x >= gutterPx -> seek(geom.snapTick(geom.tickAt(initial.x)))
                          initial.x >= gutterPx && initial.y >= rulerPx && note!=null -> select(setOf(note.onEventId))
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
                                  select(current.filter { noteRect(geom,it).overlaps(bounds) }.map{it.onEventId}.toSet())
                                  if(longPress)hold(geom.snapTick(geom.tickAt(end.x)),geom.keyAt(end.y))
                              }
                              longPress && region && !moved -> {
                                  if(note!=null) select(setOf(note.onEventId))
                                  hold(geom.snapTick(geom.tickAt(initial.x)),geom.keyAt(initial.y))
                              }
                              editing && moved -> {
                                  val n=note!!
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
                              pasteMode && longPress && region -> hold(geom.snapTick(geom.tickAt(initial.x)),geom.keyAt(initial.y))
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
            drawRect(if(isBlack(key))Color(0xFF1A1C1F) else Color(0xFF26292D),Offset(g.gutter,y),Size(size.width-g.gutter,g.rowHeight))
            drawRect(if(isBlack(key))Color(0xFF242628) else Color(0xFFDDDFE2),Offset(0f,y),Size(g.gutter,g.rowHeight-1))
            if(key.mod(12)==0) {
                label(midiKeyName(key),4f,y+g.rowHeight*0.72f,paint,if(isBlack(key))android.graphics.Color.WHITE else android.graphics.Color.DKGRAY)
                drawLine(Line.copy(alpha=.95f),Offset(g.gutter,y),Offset(size.width,y),1.2f)
            } else drawLine(Line.copy(alpha=.5f),Offset(g.gutter,y),Offset(size.width,y),.7f)
        }
        drawRect(Panel,Offset.Zero,Size(size.width,g.ruler))
        label("KEY",4f,g.ruler*.68f,paint)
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
                drawLine(if(major)Color(0xFF555A61) else if(quarter)Color(0xFF3C4046) else Line.copy(alpha=.7f),Offset(x,if(quarter)0f else g.ruler),Offset(x,size.height),if(major)1.4f else .7f)
                if(major) label("q"+(t/beat+1),x+4,g.ruler*.68f,paint)
            }
            t+=minStep
        }
        drawLine(Line,Offset(g.gutter,0f),Offset(g.gutter,size.height),1.4f)
        clipRect(g.gutter,g.ruler,size.width,size.height) {
            fun render(n:MidiNote, ghost:Boolean) {
                if(!g.visibleKey(n.key) || n.endTick<leftTick || n.startTick>leftTick+visibleTicks) return
                val r=noteRect(g,n)
                val marked=n.onEventId in selected
                val fill=if(ghost)TextMuted.copy(alpha=.22f) else color.copy(alpha=.48f + n.velocity/127f*.52f)
                drawRect(fill,r.topLeft,r.size)
                if(!ghost) {
                    drawRect(if(marked)Selection else color.copy(alpha=.93f),r.topLeft,r.size, style=Stroke(if(marked)2.3f else 1f))
                    drawRect(Color.Black.copy(alpha=.18f),Offset(r.right-4,r.top),Size(4f,r.height))
                    if(r.width>36 && r.height>=12f) label(midiKeyName(n.key),r.left+4,r.top+r.height*.76f,paint,android.graphics.Color.BLACK)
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
            frame?.rect?.let { r ->
                drawRect(Selection.copy(alpha=.12f),r.topLeft,r.size)
                drawRect(Selection,r.topLeft,r.size,style=Stroke(1.8f))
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
    val den=LocalDensity.current; val gutter=with(den){38.dp.toPx()}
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
        .pointerInput(leftTick,visibleTicks){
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
        label("127",5f,paint.textSize+2,paint);label("64",5f,size.height*.52f+paint.textSize*.3f,paint);label("1",5f,size.height-4,paint)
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
    val den=LocalDensity.current; val gutter=with(den){38.dp.toPx()}
    val paint=remember(den){Paint(Paint.ANTI_ALIAS_FLAG).apply{textSize=with(den){9.sp.toPx()}}}
    val visiblePoints=remember(points,leftTick,visibleTicks){points.filter{it.tick in leftTick..leftTick+visibleTicks}}
    val current by rememberUpdatedState(visiblePoints); val edit by rememberUpdatedState(onEdit);val select by rememberUpdatedState(onSelect)
    var dragPoint by remember { mutableStateOf<CcPoint?>(null) }
    Canvas(modifier.background(SurfaceDark).semantics { contentDescription="Sustain CC64 channel lane. Tap a value or drag a point; CC list provides exact editing." }
        .pointerInput(leftTick,visibleTicks,grid){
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
        label("127",5f,paint.textSize+2,paint);label("64",5f,size.height*.52f+paint.textSize*.3f,paint);label("0",5f,size.height-4,paint)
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

@Composable
internal fun SongTrackCanvas(
    modifier:Modifier,notes:List<MidiNote>,left:Long,visible:Long,ppq:Int,playhead:Long,color:Color,
    onChoose:(Long)->Unit
) {
    val choose by rememberUpdatedState(onChoose)
    val visibleNotes=remember(notes,left,visible){notes.filter{it.endTick>=left && it.startTick<=left+visible}}
    val minKey=remember(notes){notes.minOfOrNull{it.key}?:0}
    val maxKey=remember(notes){notes.maxOfOrNull{it.key}?:127}
    Canvas(modifier.semantics{contentDescription="Track timeline. Tap to open piano roll at this position."}
        .pointerInput(left,visible){detectTapGestures{p->choose((left+p.x/size.width*visible).roundToLong().coerceAtLeast(0))}}){
        val scale=size.width/visible
        val pitchSpan=(maxKey-minKey+1).coerceAtLeast(12)
        fun x(t:Long)=(t-left)*scale
        var tick=(left/ppq)*ppq
        while(tick<left+visible){
            if(x(tick)>=0)drawLine(Line.copy(alpha=if(tick%(ppq*4L)==0L)1f else .55f),Offset(x(tick),0f),Offset(x(tick),size.height),.7f)
            tick+=ppq
        }
        clipRect(0f,0f,size.width,size.height) {
            visibleNotes.forEach{n->
                val y=(maxKey-n.key).toFloat()/pitchSpan*(size.height-4f)+2f
                drawRect(color,Offset(x(n.startTick),y),Size(max(2f,x(n.endTick)-x(n.startTick)),max(1.5f,(size.height/pitchSpan).coerceAtMost(3f))))
            }
            if(x(playhead) in 0f..size.width)drawLine(Accent,Offset(x(playhead),0f),Offset(x(playhead),size.height),1.5f)
        }
    }
}

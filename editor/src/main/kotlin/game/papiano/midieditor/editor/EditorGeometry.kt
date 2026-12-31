package game.papiano.midieditor.editor

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToLong
import game.papiano.midieditor.midi.MidiClip
import game.papiano.midieditor.midi.NoteTransform

/** Rect edges are in physical canvas pixels. A fractional-width MIDI note can end
 * between pixel centers; allow the final colored pixel's coordinate to own its edge.
 * Below six pixels only, admit at most 1.5px or 40% from either edge, preserving at
 * least 20% of the note for MOVE. Medium/wide notes retain their exact old quarter
 * and radius rules. Ownership between adjacent notes is decided by the caller. */
internal fun horizontalResizePart(left:Float,right:Float,x:Float,radius:Float):NoteTransform? {
    if(!left.isFinite()||!right.isFinite()||!x.isFinite()||!radius.isFinite()||right<left||radius<0f)return null
    val width=right-left
    if(!width.isFinite())return null
    val quarter=width*.25f
    val depth=min(radius,if(width<6f)min(width*.40f,max(quarter,1.5f)) else quarter)
    val l=abs(x-left);val r=abs(x-right)
    val nearLeft=l<=radius && x<=left+depth
    val nearRight=r<=radius && x>=right-depth
    return when {
        nearLeft&&nearRight->if(l<=r)NoteTransform.LEFT else NoteTransform.RIGHT
        nearLeft->NoteTransform.LEFT
        nearRight->NoteTransform.RIGHT
        else->null
    }
}

/** All editing locations are MIDI ticks, not seconds or screen pixels. */
internal data class RollGeometry(
    val width: Float,
    val height: Float,
    val leftTick: Long,
    val visibleTicks: Long,
    val topKey: Int,
    val keyCount: Int,
    val gutter: Float,
    val ruler: Float,
    val grid: Long
) {
    val noteWidth = max(1f, width - gutter)
    val rowHeight = max(1f, (height - ruler) / keyCount)
    val pxPerTick get() = noteWidth / max(1L, visibleTicks).toFloat()
    fun x(tick: Long): Float = gutter + (tick - leftTick) * pxPerTick
    fun y(key: Int): Float = ruler + (topKey - key) * rowHeight
    fun tickAt(x: Float): Long = (leftTick + ((x - gutter) / pxPerTick).roundToLong()).coerceAtLeast(0L)
    fun keyAt(y: Float): Int = (topKey - floor((y - ruler) / rowHeight).toInt()).coerceIn(0, 127)
    fun snapTick(tick: Long): Long = snapTo(tick, grid)
    fun visibleKey(key: Int): Boolean = key <= topKey && key > topKey-keyCount
}
internal fun snapTo(tick: Long, grid: Long): Long =
    if (grid <= 0L) tick.coerceAtLeast(0L) else ((tick.coerceAtLeast(0L).toDouble()/grid).roundToLong()*grid)
/** Translate the project grid into the hidden clip source domain, not the other way around. */
internal fun projectGridSource(source:Long,step:Long,offset:Long):Long =
    if(step<=0)source else (snapTo((source+offset).coerceAtLeast(0),step)-offset).coerceAtLeast(0)
private val keyNames=Array(128){key->arrayOf("C","C♯","D","D♯","E","F","F♯","G","G♯","A","A♯","B")[key%12]+(key/12-1)}
internal fun midiKeyName(key:Int)=keyNames[key.coerceIn(0,127)]
internal fun isBlack(key:Int)=when(key.mod(12)){1,3,6,8,10->true;else->false}

// The backs of the keys are on the outside (left). At the playing edge beside
// the grid, an accidental row exposes the faces of both neighbouring naturals.
// Preserve the compact painted key width; a separate neutral 4dp edge inside
// the rail keeps the velocity grip at an accessible 48dp without masking notes.
internal const val RollKeyWidth = 44f
internal const val RollGutterWidth = 48f
internal const val RailBlackEnd = .60f

/** Label ink is on the white playing edge, outside the ends of the black keys.
 * Its vertical budget is the distance to the next C, not one chromatic row.
 * This keeps octave names legible at the 64-key overview without crowding them. */
internal data class OctaveMark(val baseline:Float,val scale:Float)
internal fun octaveMark(center:Float,row:Float,inkWidth:Float,ascent:Float,descent:Float,
                        availableWidth:Float,pad:Float,top:Float,bottom:Float):OctaveMark? {
    if(inkWidth<=0f || descent<=ascent || row<=0f || bottom<=top)return null
    val scale=minOf(1f,(availableWidth-2*pad)/inkWidth,(row*12f-2*pad)/(descent-ascent))
    if(scale<=0f)return null
    val baseline=center-(ascent+descent)*scale*.5f
    return if(baseline+ascent*scale>=top+pad && baseline+descent*scale<=bottom-pad)
        OctaveMark(baseline,scale) else null
}

internal enum class RollPinchAxis { TIME, PITCH, BOTH }

internal fun rollPinchAxis(dx:Float,dy:Float):RollPinchAxis = when {
    kotlin.math.abs(dx)>kotlin.math.abs(dy)*1.6f -> RollPinchAxis.TIME
    kotlin.math.abs(dy)>kotlin.math.abs(dx)*1.6f -> RollPinchAxis.PITCH
    else -> RollPinchAxis.BOTH
}
/** A diagonal pinch is not a uniform magnifier: moving fingers sideways must
 * not inflate pitch. Ignore a crossed or nearly coincident component. */
internal fun pinchAxisRatio(before:Float,after:Float,minSeparation:Float):Double =
    if(!before.isFinite() || !after.isFinite() || before*after<=0f ||
        abs(before)<minSeparation || abs(after)<minSeparation)1.0
    else (after/before).toDouble().coerceIn(.5,2.0)

internal fun railPitch(rowKey:Int, fractionDown:Float, fractionAcross:Float):Int =
    if(!isBlack(rowKey)||fractionAcross<=RailBlackEnd)rowKey
    else if(fractionDown<.5f)rowKey+1 else rowKey-1

internal val gmInstruments = listOf(
    "Acoustic Grand Piano","Bright Acoustic Piano","Electric Grand Piano","Honky-tonk Piano","Electric Piano 1","Electric Piano 2","Harpsichord","Clavinet",
    "Celesta","Glockenspiel","Music Box","Vibraphone","Marimba","Xylophone","Tubular Bells","Dulcimer",
    "Drawbar Organ","Percussive Organ","Rock Organ","Church Organ","Reed Organ","Accordion","Harmonica","Tango Accordion",
    "Acoustic Guitar (nylon)","Acoustic Guitar (steel)","Electric Guitar (jazz)","Electric Guitar (clean)","Electric Guitar (muted)","Overdriven Guitar","Distortion Guitar","Guitar Harmonics",
    "Acoustic Bass","Electric Bass (finger)","Electric Bass (pick)","Fretless Bass","Slap Bass 1","Slap Bass 2","Synth Bass 1","Synth Bass 2",
    "Violin","Viola","Cello","Contrabass","Tremolo Strings","Pizzicato Strings","Orchestral Harp","Timpani",
    "String Ensemble 1","String Ensemble 2","Synth Strings 1","Synth Strings 2","Choir Aahs","Voice Oohs","Synth Voice","Orchestra Hit",
    "Trumpet","Trombone","Tuba","Muted Trumpet","French Horn","Brass Section","Synth Brass 1","Synth Brass 2",
    "Soprano Sax","Alto Sax","Tenor Sax","Baritone Sax","Oboe","English Horn","Bassoon","Clarinet",
    "Piccolo","Flute","Recorder","Pan Flute","Blown Bottle","Shakuhachi","Whistle","Ocarina",
    "Lead 1 (square)","Lead 2 (sawtooth)","Lead 3 (calliope)","Lead 4 (chiff)","Lead 5 (charang)","Lead 6 (voice)","Lead 7 (fifths)","Lead 8 (bass + lead)",
    "Pad 1 (new age)","Pad 2 (warm)","Pad 3 (polysynth)","Pad 4 (choir)","Pad 5 (bowed)","Pad 6 (metallic)","Pad 7 (halo)","Pad 8 (sweep)",
    "FX 1 (rain)","FX 2 (soundtrack)","FX 3 (crystal)","FX 4 (atmosphere)","FX 5 (brightness)","FX 6 (goblins)","FX 7 (echoes)","FX 8 (sci-fi)",
    "Sitar","Banjo","Shamisen","Koto","Kalimba","Bagpipe","Fiddle","Shanai",
    "Tinkle Bell","Agogo","Steel Drums","Woodblock","Taiko Drum","Melodic Tom","Synth Drum","Reverse Cymbal",
    "Guitar Fret Noise","Breath Noise","Seashore","Bird Tweet","Telephone Ring","Helicopter","Applause","Gunshot"
)

/** View density is measured in dp. The roll spans at most 64 pitches. A song
 * overview may fit the complete arrangement, beyond the ordinary 12 dp per beat.
 * Keep navigation extent separate: long projects remain freely pannable. */
internal data class ZoomWindow(val widthDp:Float,val heightDp:Float,val songEnd:Long?=null,val clipLength:Long?=null){
    fun maxSpan(ppq:Int):Double {
        val beat=ppq.coerceAtLeast(1).toDouble()
        val ordinary=beat*(widthDp/12f).toDouble().coerceIn(4.0,256.0)
        return songEnd?.let{maxOf(ordinary,beat*128.0,it.toDouble()+beat*4.0)}?:maxOf(ordinary,clipLength?.toDouble()?:0.0)
    }
    fun minSpan(ppq:Int)=ppq.coerceAtLeast(1)*((widthDp/260f).toDouble().coerceIn(.5,8.0))
    val maxPitches get()=64.0
    val minPitches get()=minOf(maxPitches,(heightDp/64f).toDouble().coerceIn(1.0,16.0))
    fun horizontalSpan(request:Double,ppq:Int)=request.coerceIn(minSpan(ppq).coerceAtLeast(1.0),maxSpan(ppq))
}

/** Fractional viewport lives in draw state, so pan and pinch are continuous, not quarter jumps. */
internal data class RollViewport(
    val left:Double,val span:Double,val top:Double,val pitches:Double,val window:ZoomWindow?=null
){
    /** Preserve px-per-pitch when the velocity panel opens or closes. Retaining
     * the center pitch avoids a jump to an unrelated octave in a narrow lane. */
    fun withWindow(next:ZoomWindow):RollViewport {
        val old=window?:return copy(window=next)
        val rows=(pitches*next.heightDp/old.heightDp.coerceAtLeast(1f)).coerceIn(next.minPitches,next.maxPitches)
        return copy(top=top+(rows-pitches)*.5,pitches=rows,window=next)
    }
    fun clamped(ppq:Int,duration:Long,minimumLeft:Double=0.0):RollViewport{
        val extent=maxOf(ppq*4096.0,duration.toDouble()+ppq*16.0,window?.clipLength?.toDouble()?:0.0)
        val time=span.coerceIn((window?.minSpan(ppq)?: (ppq/2.0)).coerceAtLeast(1.0),minOf(extent,window?.maxSpan(ppq)?:extent))
        val pitch=pitches.coerceIn(window?.minPitches?:8.0,window?.maxPitches?:64.0)
        return copy(left=left.coerceIn(minimumLeft,(extent-time).coerceAtLeast(minimumLeft)),
            span=time,top=top.coerceIn(pitch-1.0,127.0),pitches=pitch)
    }
    fun transform(previousX:Double,previousY:Double,currentX:Double,currentY:Double,
                  zoomX:Double,zoomY:Double,ppq:Int,duration:Long,minimumLeft:Double=0.0):RollViewport {
        val extent=maxOf(ppq*4096.0,duration.toDouble()+ppq*16.0,window?.clipLength?.toDouble()?:0.0)
        val newSpan=(span/zoomX.coerceIn(.25,4.0)).coerceIn((window?.minSpan(ppq)?: (ppq/2.0)).coerceAtLeast(1.0),minOf(extent,window?.maxSpan(ppq)?:extent))
        val newPitches=(pitches/zoomY.coerceIn(.25,4.0)).coerceIn(window?.minPitches?:8.0,window?.maxPitches?:64.0)
        // Time increases right. Pitch decreases downward. Preserve both coordinates beneath
        // the centroid, including centroid translation (two-finger pan).
        val tick=left+previousX*span
        val pitch=top-previousY*pitches
        return copy(left=tick-currentX*newSpan,span=newSpan,top=pitch+currentY*newPitches,pitches=newPitches)
            .clamped(ppq,duration,minimumLeft)
    }
    val startTick:Long get()=kotlin.math.floor(left).toLong().coerceAtLeast(0)
    val endTick:Long get()=kotlin.math.ceil(left+span).toLong().coerceAtLeast(startTick)
    // At the extreme overview do not squeeze a 65th sliver into the rail.
    // Keep logical top fractional so tiny touch deltas still accumulate when panning.
    val displayTop:Double get()=if(kotlin.math.ceil(top)-floor(top-pitches)>64.0)floor(top) else top
    val lowKey:Int get()=(kotlin.math.floor(displayTop-pitches).toInt()+1).coerceIn(0,127)
    val highKey:Int get()=kotlin.math.ceil(displayTop).toInt().coerceIn(0,127)
}

/** Project-time viewport projected to the clip's source space. Preserve tick density
 * and the focal tick's relative pixel location even if the two gutters differ. A short
 * clip is shown with dim, non-editable margins instead of forcing a whole-clip zoom. */
internal fun inheritClipViewport(
    clip:MidiClip,arrangementLeft:Long,arrangementSpan:Long,arrangementWidth:Float,rollWidth:Float,
    focusProjectTick:Long,vertical:RollViewport,ppq:Int,duration:Long
):RollViewport {
    val span=arrangementSpan.coerceAtLeast(1).toDouble()
    val nextSpan=if(arrangementWidth>0f&&rollWidth>0f)span*rollWidth/arrangementWidth else span
    val focus=focusProjectTick.coerceIn(clip.startTick,clip.endTick-1).toDouble()
    val fraction=((focus-arrangementLeft)/span).coerceIn(0.0,1.0)
    val sourceFocus=focus-clip.offset
    return boundClipViewport(vertical.copy(left=sourceFocus-fraction*nextSpan,span=nextSpan),
        (clip.startTick-clip.offset)..(clip.endTick-clip.offset),clip.offset,ppq,duration)
}
internal fun boundClipViewport(v:RollViewport,bounds:LongRange?,offset:Long,ppq:Int,duration:Long):RollViewport {
    val minimum=if(bounds!=null)-offset.toDouble() else 0.0
    val base=v.clamped(ppq,maxOf(duration,bounds?.last?:0L),minimum)
    if(bounds==null)return base
    // Keep a real editable intersection. Never clamp the span to the clip's duration.
    val first=bounds.first.toDouble()
    val last=bounds.last.toDouble()
    val visibleMin=maxOf(minimum,first-base.span+minOf(1.0,last-first))
    val visibleMax=maxOf(visibleMin,last-minOf(1.0,last-first))
    return base.copy(left=base.left.coerceIn(visibleMin,visibleMax))
}
/** Arrangement playback uses the clip window; navigating the source editor never resizes it.
 * Project tick zero is the left edge even when a moved clip has a nonzero source offset. */
internal fun sourceWorkspaceViewport(v:RollViewport,offset:Long,ppq:Int,duration:Long):RollViewport {
    val minLeft=-offset.toDouble()
    val base=v.clamped(ppq,duration,minLeft)
    val limit=maxOf(minLeft,0x0fffffffL.toDouble()-offset-base.span)
    return base.copy(left=v.left.coerceIn(minLeft,limit))
}
/** A source editor may be looking well beyond the last event (or before source zero
 * after moving a clip). Its navigation limits are project ticks, not audio duration. */
internal fun RollViewport.sourceTransform(oldX:Double,oldY:Double,newX:Double,newY:Double,
    scaleX:Double,scaleY:Double,ppq:Int,offset:Long):RollViewport {
    val limit=(0x0fffffffL-offset).coerceAtLeast(0L)
    return sourceWorkspaceViewport(transform(oldX,oldY,newX,newY,scaleX,scaleY,ppq,limit,-offset.toDouble()),offset,ppq,limit)
}

/** Explicit overview, never applied as an automatic side effect of entering a clip. */
internal fun RollViewport.fitSourceClip(clip:MidiClip,ppq:Int):RollViewport {
    val width=clip.endTick-clip.startTick
    return sourceWorkspaceViewport(copy(left=clip.startTick.toDouble()-clip.offset,
        span=width.toDouble(),window=window?.copy(clipLength=width)),clip.offset,ppq,width)
}

internal fun RollViewport.projectStart(offset:Long):Long =
    kotlin.math.floor(left+offset).toLong().coerceAtLeast(0L)
internal fun RollViewport.projectEnd(offset:Long):Long =
    kotlin.math.ceil(left+span+offset).toLong().coerceAtLeast(projectStart(offset)+1L)

internal data class PreviewWindow(val ticks:LongRange,val lowKey:Int,val highKey:Int)

/** Project-time query for read-only notes. Don't spend the small ghost budget on
 * offscreen time/pitch padding; every returned bucket must intersect the visible roll. */
internal fun referenceWindow(view:RollViewport,activeOffset:Long):PreviewWindow =
    PreviewWindow(view.projectStart(activeOffset)..view.projectEnd(activeOffset),view.lowKey,view.highKey)

/** Both endpoints are SOURCE coordinates. v.endTick clamps empty negative-time
 * note queries to zero; using it for grid painting would traverse a moved clip's
 * entire offset on every frame. Work here depends on visible width only. */
internal fun RollViewport.sourceGridLines(offset:Long,step:Long):LongProgression {
    require(step>0)
    val first=projectStart(offset)/step*step-offset
    return first..(projectEnd(offset)-offset) step step
}

/** Never draw sub-pixel grids/labels at very distant zoom. The step remains beat/subdivision aligned. */
internal fun adaptiveGridStep(ppq:Int,grid:Long,span:Double,width:Float,minSpacing:Float):Long {
    val needed=kotlin.math.ceil(span*minSpacing.coerceAtLeast(1f)/width.coerceAtLeast(1f)).toLong().coerceAtLeast(1)
    val quarter=ppq.toLong().coerceAtLeast(1)
    var step=(if(grid>0)grid else quarter/4).coerceAtLeast(1)
    while(step<needed&&step<quarter)step=(step*2).coerceAtMost(quarter)
    if(step<needed){
        step=quarter
        while(step<needed&&step<Long.MAX_VALUE/2)step*=2
    }
    return step
}

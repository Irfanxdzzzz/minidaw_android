package game.papiano.midieditor.editor

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToLong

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
internal fun midiKeyName(key: Int) = listOf("C","C♯","D","D♯","E","F","F♯","G","G♯","A","A♯","B")[key.coerceIn(0,127)%12] + (key/12-1)
internal fun isBlack(key: Int) = key.mod(12) in setOf(1,3,6,8,10)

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

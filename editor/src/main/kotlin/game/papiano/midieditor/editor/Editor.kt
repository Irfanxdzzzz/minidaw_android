package game.papiano.midieditor.editor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import game.papiano.midieditor.audio.MidiTransport
import game.papiano.midieditor.audio.SoundFontEngine
import game.papiano.midieditor.midi.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.roundToInt

private enum class Lane { NONE, VELOCITY, SUSTAIN, KEYS }
private enum class EditorDialog { TRACK, NEW_TRACK, CHANNEL, PROGRAM, VOLUME, PAN, TEMPO, NOTES, CC_LIST, SNAP, RENAME, PLAY_NOTE, RECORD_VELOCITY, MIDI_INPUT, SELECT_LIST, SEEK }
private data class LiveNote(val track:Long,val channel:Int,val key:Int,val tick:Long,val velocity:Int)
private fun MidiTrack.channels():List<Int> {
    val messages=events.mapNotNull{(it.message as? MidiMessage.Channel)?.channel}.distinct().sorted()
    if(messages.isNotEmpty())return messages
    val prefix=events.firstNotNullOfOrNull{e->
        (e.message as? MidiMessage.Meta)?.takeIf{it.type==0x20}?.data?.singleOrNull()?.takeIf{it in 0..15}
    }
    return listOfNotNull(prefix)
}

@Composable
fun EditorScreen(
    project: MidiProject,
    onProjectChange:(MidiProject)->Unit,
    onHome:()->Unit,
    onExport:()->Unit,
    engine:SoundFontEngine,
    onPickSoundFont:()->Unit
) {
    // The host owns persistence and project selection; each editor session owns one undo stack.
    val editor=remember { MidiEditor(project) }
    var model by remember{mutableStateOf(editor.project)}
    val notify by rememberUpdatedState(onProjectChange)
    val transport=remember(engine){MidiTransport(engine)}
    val scope=rememberCoroutineScope()
    val owner=LocalLifecycleOwner.current
    val context=LocalContext.current
    val compact=LocalConfiguration.current.screenWidthDp<620
    val hardware=remember(context){HardwareMidi(context)}
    var hardwareStatus by remember{mutableStateOf("No MIDI device connected")}
    val allNotes=remember(model){model.notes()}
    val notesByTrack=remember(model){allNotes.groupBy{it.trackId}}
    var trackId by remember {mutableLongStateOf(model.tracks.firstOrNull{t->t.events.any{it.message is MidiMessage.Channel}}?.id?:model.tracks.first().id)}
    var channel by remember {mutableIntStateOf(model.tracks.firstOrNull{it.id==trackId}?.channels()?.firstOrNull() ?:0)}
    val track=model.tracks.firstOrNull{it.id==trackId}?:model.tracks.first()
    val trackIndex=model.tracks.indexOf(track)
    val color = trackColor(trackIndex)
    val trackNotes=notesByTrack[track.id].orEmpty()
    var selection by remember {mutableStateOf<Set<Long>>(emptySet())}
    val chosen=remember(trackNotes,selection){trackNotes.filter{it.onEventId in selection}}
    var clipboard by remember{mutableStateOf<List<MidiNote>>(emptyList())}
    var left by remember{mutableLongStateOf(0)}
    var quarters by remember{mutableIntStateOf(8)}
    val visibleTicks=model.ppq.toLong()*quarters
    var top by remember{mutableIntStateOf((trackNotes.firstOrNull()?.key?.plus(7)?:72).coerceIn(15,127))}
    var keyCount by remember{mutableIntStateOf(16)}
    var playhead by remember{mutableLongStateOf(0)}
    var playing by remember{mutableStateOf(false)}
    var recording by remember{mutableStateOf(false)}
    var metronome by remember{mutableStateOf(false)}
    var ready by remember{mutableStateOf(engine.isReady)}
    var snapDiv by remember{mutableIntStateOf(4)}
    val grid=if(snapDiv==0)0L else (model.ppq.toLong()/snapDiv).coerceAtLeast(1)
    var selectTool by remember{mutableStateOf(false)}
    var songView by remember{mutableStateOf(false)}
    var lane by remember{mutableStateOf(Lane.NONE)}
    var ghost by remember{mutableStateOf(false)}
    var noteLengthDiv by remember{mutableIntStateOf(2)}
    var defaultVelocity by remember{mutableIntStateOf(100)}
    var fixedVelocity by remember{mutableStateOf(false)}
    var keyboardBase by remember{mutableIntStateOf(48)}
    var livePedalOverride by remember{mutableStateOf<Int?>(null)}
    var ccSelected by remember{mutableStateOf<CcPoint?>(null)}
    var dialog by remember{mutableStateOf<EditorDialog?>(null)}
    var holdTarget by remember{mutableStateOf<Pair<Long,Int>?>(null)}
    var message by remember{mutableStateOf("")}
    val held=remember{mutableMapOf<Int,LiveNote>()}
    var recordOriginTick by remember{mutableLongStateOf(0L)}
    var recordOriginNs by remember{mutableLongStateOf(0L)}
    val displayTickKey=if(playing||recording)playhead/(model.ppq/4).coerceAtLeast(1) else playhead
    val channelState=remember(model,displayTickKey,playing,recording,channel){model.channelStateAt(playhead)[channel]}
    val pedalActive=(livePedalOverride?:channelState.sustain)>=64
    val trackChannels=remember(track){track.channels()}
    val ccPoints=remember(model,channel){
        model.timeline().mapNotNull { entry ->
            val m=entry.event.message as? MidiMessage.Channel ?: return@mapNotNull null
            if(m.channel==channel && m.command==0xb0 && m.data1==64)CcPoint(entry.trackId,entry.event.id,entry.event.tick,m.data2) else null
        }
    }

    fun publish() {
        model=editor.project
        if(model.tracks.none{it.id==trackId}) {
            trackId=model.tracks.first().id
            channel=model.tracks.first().channels().firstOrNull()?:channel
        }
        selection=selection.intersect(model.notes().map{it.onEventId}.toSet())
        notify(model)
    }
    fun update(action:()->Unit) {
        if(playing && !recording) {
            playhead=transport.positionTick
            transport.pause()
            playing=false
        }
        try {
            action(); publish()
        } catch (e:IllegalArgumentException) { message=e.message?:"MIDI value is out of range" }
    }
    fun clockTick():Long = if(recording) {
        // Preserve original performance timing, independent of visual grid and display polling.
        val elapsedUs=((System.nanoTime()-recordOriginNs).coerceAtLeast(0))/1000
        if(transport.isPlaying) transport.positionTick else model.tickAtMicros(model.microsAtTick(recordOriginTick)+elapsedUs)
    } else playhead
    fun applyChannel(ch:Int=channel) {
        val state=model.channelStateAt(playhead)[ch]
        engine.setInstrument(ch,state.bankMsb*128+state.bankLsb,state.program)
        engine.controlChange(ch,7,state.volume)
        engine.controlChange(ch,10,state.pan)
        engine.controlChange(ch,64,if(ch==channel)livePedalOverride?:state.sustain else state.sustain)
    }
    fun noteDownChannel(key:Int,vel:Int,ch:Int) {
        if(!ready){message="Load a SoundFont to hear notes.";return}
        if (held.containsKey(key)) return
        if(!playing && !recording) applyChannel(ch)
        held[key]=LiveNote(track.id,ch,key,clockTick(),vel)
        engine.noteOn(ch,key,vel)
    }
    fun noteDown(key:Int,vel:Int)=noteDownChannel(key,vel,channel)
    fun noteUp(key:Int,commit:Boolean=true) {
        val n=held.remove(key)?:return
        engine.noteOff(n.channel,key)
        if(recording && commit){
            val end=max(n.tick+1,clockTick())
            update{editor.insertNote(n.track,n.channel,n.key,n.tick,end,n.velocity)}
        }
    }
    fun releaseHeld(commit:Boolean=true) {
        held.keys.toList().forEach{noteUp(it,commit)}
        val overrideValue=livePedalOverride
        if(overrideValue!=null){
            engine.controlChange(channel,64,0)
            if(recording && commit && overrideValue>=64)update{editor.setChannelControl(track.id,channel,clockTick(),64,0)}
            livePedalOverride=null
        }
        engine.allNotesOff()
    }
    fun stop(reset:Boolean=false) {
        releaseHeld()
        if(reset){transport.stop();playhead=0;left=0L}
        else{if(recording)playhead=clockTick();transport.pause()}
        recording=false;playing=false
    }
    fun seek(tick:Long) {
        if(recording) stop()
        val target=tick.coerceAtLeast(0L)
        if(!playing)releaseHeld()
        livePedalOverride=null
        playhead=target
        transport.seek(playhead)
        playing=transport.isPlaying
    }
    fun selectTrack(id:Long) {
        if(recording || playing)stop()
        releaseHeld()
        trackId=id
        val newTrack=model.tracks.firstOrNull{it.id==id}?:return
        val channels=newTrack.channels()
        if(channel !in channels && channels.isNotEmpty())channel=channels.first()
        val first=model.notes().firstOrNull{it.trackId==id}
        if(first!=null) top=(first.key+keyCount/2).coerceIn(keyCount-1,127)
        selection=emptySet();ccSelected=null
    }
    fun startPlay() {
        if(!ready){message="Load a SoundFont before playback.";return}
        releaseHeld();transport.play(model,playhead)
        playing=transport.isPlaying
        if(!playing)message=transport.lastError?:"No playable notes from this position."
    }
    fun startRecord() {
        if(!ready){message="Load a SoundFont before recording.";return}
        stop()
        lane=Lane.KEYS;songView=false
        recordOriginTick=playhead
        recordOriginNs=System.nanoTime()
        transport.play(model,playhead,minimumEndTick=playhead+model.ppq*4096L)
        if(!transport.isPlaying){message="Unable to start recording transport.";return}
        recording=true;playing=true
        // Restore the selected channel configuration even if this track has no earlier notes.
        applyChannel()
    }
    fun preview(key:Int,vel:Int=defaultVelocity,ch:Int=channel) {
        if(!ready){message="Load a SoundFont to hear notes.";return}
        if(held.containsKey(key))return
        noteDownChannel(key,vel,ch)
        val audition=held[key]
        scope.launch{delay(240);if(audition!=null && held[key]===audition)noteUp(key)}
    }
    fun addNote(key:Int,tick:Long) {
        val end=tick+(model.ppq/noteLengthDiv).toLong().coerceAtLeast(1)
        update{editor.insertNote(track.id,channel,key,tick,end,defaultVelocity)}
        preview(key)
    }
    fun copySelected() {
        if(chosen.isEmpty()){message="Select notes to copy.";return}
        clipboard=chosen;message="${chosen.size} note(s) copied. Hold a destination or use Paste."
    }
    fun pasteAt(tick:Long,key:Int?=null) {
        if(clipboard.isEmpty())return
        val minTick=clipboard.minOf{it.startTick}
        // Preserve relative pitch and original channels by default; visual selection isn't a split.
        val requested=key?.minus(clipboard.minOf{it.key})?:0
        val transpose=requested.coerceIn(-clipboard.minOf{it.key},127-clipboard.maxOf{it.key})
        update{editor.pasteNotes(clipboard,track.id,tick-minTick,transpose,null)}
        message="Pasted ${clipboard.size} note(s).";holdTarget=null
    }
    fun snapSelected() {
        if(grid==0L){dialog=EditorDialog.SNAP;return}
        update{editor.editNotes(chosen){n->val tick=snapTo(n.startTick,grid);n.copy(startTick=tick,endTick=tick+max(1,n.endTick-n.startTick))}}
    }
    fun ccEdit(p:CcPoint?,tick:Long,v:Int) {
        if(p==null)update{editor.setChannelControl(track.id,channel,tick,64,v)}
        else update {
            editor.transact{old -> old.copy(tracks=old.tracks.map { t ->
                if(t.id!=p.trackId)t else t.copy(events=t.events.map{e->
                    if(e.id!=p.id)e else e.copy(tick=tick,message=MidiMessage.Channel(0xb0 or channel,64,v))
                }.sortedBy{it.tick})
            })}
        }
        ccSelected=null
        if(!playing)engine.controlChange(channel,64,v)
    }
    fun deleteCc(p:CcPoint) {update{editor.deleteEvents(p.trackId,setOf(p.id))};ccSelected=null}
    fun togglePedal() {
        val effective=livePedalOverride?:model.channelStateAt(clockTick())[channel].sustain
        val value=if(effective>=64)0 else 127
        livePedalOverride=value
        engine.controlChange(channel,64,value)
        if(recording) update{editor.setChannelControl(track.id,channel,clockTick(),64,value)}
    }

    val hardwareReceive by rememberUpdatedState<(Int,Int,Int)->Unit>({status,d1,d2->
        // Route the chosen hardware port to the currently selected MIDI channel.
        when(status and 0xf0) {
            0x90 -> if(d2==0)noteUp(d1) else if(ready)noteDown(d1,d2)
            0x80 -> noteUp(d1)
            0xb0 -> when(d1) {
                64 -> {
                    livePedalOverride=d2
                    engine.controlChange(channel,64,d2)
                    if(recording)update{editor.setChannelControl(track.id,channel,clockTick(),64,d2)}
                }
                120,123 -> releaseHeld()
            }
        }
    })
    val currentStop by rememberUpdatedState(::stop)
    DisposableEffect(owner,transport) {
        val observer=LifecycleEventObserver{_,event->if(event==Lifecycle.Event.ON_STOP){currentStop(false);hardware.close();hardwareStatus="No MIDI device connected"}}
        owner.lifecycle.addObserver(observer)
        onDispose{
            owner.lifecycle.removeObserver(observer)
            currentStop(false)
            hardware.close()
            transport.close()
        }
    }
    val latestVisible by rememberUpdatedState(visibleTicks)
    LaunchedEffect(transport) {
        while(true){
            ready=engine.isReady
            if(recording){
                playhead=clockTick()
                if(!transport.isPlaying){currentStop(false);message="Recording ended."; }
            } else if(playing){
                playhead=transport.positionTick
                playing=transport.isPlaying
            }
            if(playing && playhead >= left+latestVisible*9/10)left=(playhead/model.ppq)*model.ppq
            delay(32)
        }
    }
    BackHandler {stop();onHome()}

    Column(Modifier.fillMaxSize().background(SurfaceDark)) {
        Row(Modifier.fillMaxWidth().background(Panel).padding(horizontal=4.dp),verticalAlignment=Alignment.CenterVertically) {
            Control(if(compact)"‹" else "‹ Projects","Back to projects",onClick={stop();onHome()})
            Column(Modifier.widthIn(min=64.dp,max=154.dp).weight(1f).heightIn(min=48.dp).clickable{dialog=EditorDialog.RENAME}.padding(horizontal=8.dp),verticalArrangement=Arrangement.Center){
                Text(model.name,fontWeight=FontWeight.SemiBold,fontSize=14.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
                Text("MIDI  /  TYPE 1",fontSize=10.sp,color=TextMuted,maxLines=1)
            }
            Control(if(playing&&!recording)if(compact)"Ⅱ" else "Pause" else if(compact)"▶" else "Play",if(playing)"Pause playback" else "Play project",active=playing&&!recording,enabled=!recording,onClick={if(playing)stop()else startPlay()})
            Control(if(compact)"■" else "Stop","Stop and rewind",onClick={stop(true)})
            Control(if(compact)if(recording)"■" else "●" else if(recording)"■ Rec" else "● Rec","Live record MIDI",active=recording,onClick={if(recording)stop() else startRecord()})
            Control("${model.bpmAt(playhead).roundToInt()} BPM","Edit tempo",enabled=!recording,onClick={dialog=EditorDialog.TEMPO})
            Control(if(compact)"Met" else "Click","Metronome",active=metronome,onClick={metronome=!metronome;transport.setMetronome(metronome)})
            Control(if(compact)"MID" else "Export","Export MIDI file",onClick={stop();onExport()})
        }
        HorizontalDivider(color=Line)
        Row(Modifier.weight(1f).fillMaxWidth()) {
            Column(Modifier.width(154.dp).fillMaxHeight().background(Panel)) {
                Row(Modifier.fillMaxWidth().padding(start=8.dp,end=2.dp),verticalAlignment=Alignment.CenterVertically){
                    Text("TRACKS",fontSize=11.sp,color=TextMuted,fontWeight=FontWeight.Medium,modifier=Modifier.weight(1f))
                    Control("+","Add track",enabled=!recording,onClick={dialog=EditorDialog.NEW_TRACK})
                }
                LazyColumn(Modifier.weight(1f).fillMaxWidth()){
                    items(model.tracks,key={it.id}){t->
                        val i=model.tracks.indexOf(t)
                        val channels=t.channels()
                        Row(Modifier.fillMaxWidth().heightIn(min=48.dp).background(if(t.id==track.id)Color(0xFF303236)else Panel)
                            .clickable(enabled=!recording,role=Role.Button){selectTrack(t.id)}.semantics{contentDescription="Track ${t.name}, ${if(channels.isEmpty())"no MIDI channel" else channels.joinToString{(it+1).toString()}}"}
                            ,verticalAlignment=Alignment.CenterVertically){
                            Box(Modifier.width(4.dp).height(34.dp).background(trackColor(i)))
                            Column(Modifier.weight(1f).padding(horizontal=8.dp)){
                                Text(t.name.ifBlank{"Track ${i+1}"},fontSize=12.sp,maxLines=1,overflow=TextOverflow.Ellipsis,fontWeight=FontWeight.Medium)
                                Text(if(channels.isEmpty())"Metadata" else "CH "+channels.joinToString(","){(it+1).toString()},fontSize=10.sp,color=TextMuted,maxLines=1,overflow=TextOverflow.Ellipsis)
                            }
                            Text("${notesByTrack[t.id].orEmpty().size}",fontSize=10.sp,color=TextMuted,modifier=Modifier.padding(end=7.dp))
                        }
                        HorizontalDivider(color=Line,thickness=.5.dp)
                    }
                }
                // Track identity and MIDI channel are intentionally separate controls.
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                    Control("Track","Track options",modifier=Modifier.weight(1f),enabled=!recording,onClick={dialog=EditorDialog.TRACK})
                    Control("CH ${channel+1}","Choose MIDI channel",modifier=Modifier.weight(1f),enabled=!recording,onClick={dialog=EditorDialog.CHANNEL})
                }
                Row(Modifier.fillMaxWidth()){
                    Control("Vol ${channelState.volume}","Channel volume CC7",modifier=Modifier.weight(1f),enabled=!recording,onClick={dialog=EditorDialog.VOLUME})
                    Control("Pan ${channelState.pan}","Channel pan CC10",modifier=Modifier.weight(1f),enabled=!recording,onClick={dialog=EditorDialog.PAN})
                }
                Control(if(channel==9)"Drums • ${channelState.program+1}" else gmInstruments[channelState.program],"Instrument and bank for channel ${channel+1}",modifier=Modifier.fillMaxWidth(),enabled=!recording,onClick={dialog=EditorDialog.PROGRAM})
            }
            Box(Modifier.width(1.dp).fillMaxHeight().background(Line))
            Column(Modifier.weight(1f).fillMaxHeight()) {
                Row(Modifier.fillMaxWidth().background(Panel).horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically){
                    Control("Roll","Open piano roll",active=!songView,enabled=!recording,onClick={songView=false})
                    Control("Song","Open multitrack overview",active=songView,enabled=!recording,onClick={songView=true})
                    Box(Modifier.width(8.dp))
                    Control("Undo",enabled=editor.canUndo&&!recording,onClick={if(editor.undo())publish()})
                    Control("Redo",enabled=editor.canRedo&&!recording,onClick={if(editor.redo())publish()})
                    Control(when(snapDiv){0->"Snap off";1->"Snap ¼";3->"Snap ⅛T";6->"Snap 1/16T";else->"Snap 1/${snapDiv*4}"},"Choose snap grid",active=snapDiv!=0,onClick={dialog=EditorDialog.SNAP})
                    Control("Select","Selection tool, alternative to long hold",active=selectTool,onClick={selectTool=!selectTool})
                    Control("Notes","Edit notes with exact values",enabled=!recording,onClick={dialog=EditorDialog.NOTES})
                    Control("Select list","Select multiple notes without gestures",enabled=!recording,onClick={dialog=EditorDialog.SELECT_LIST})
                    Control("Copy",enabled=chosen.isNotEmpty(),onClick=::copySelected)
                    Control("Paste",enabled=clipboard.isNotEmpty()&&!recording,onClick={pasteAt(playhead)})
                    Control("Snap", "Snap selected notes to grid",enabled=chosen.isNotEmpty()&&!recording,onClick=::snapSelected)
                    Control("Delete","Delete selected notes",enabled=chosen.isNotEmpty()&&!recording,onClick={update{editor.deleteNotes(chosen)};selection=emptySet()})
                    Control("Ghost","Show notes in other tracks",active=ghost,onClick={ghost=!ghost})
                }
                HorizontalDivider(color=Line)
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()){
                    if(songView) {
                        SongOverview(model,track.id,left,visibleTicks,playhead,
                            onChoose={id,tick->selectTrack(id);seek(tick);songView=false},
                            modifier=Modifier.fillMaxSize())
                    } else PianoRollCanvas(
                        Modifier.fillMaxSize(),trackNotes,if(ghost)allNotes.filter{it.trackId!=track.id}else emptyList(),selection,color,
                        left,visibleTicks,top,keyCount,model.ppq,grid,playhead,selectTool,clipboard.isNotEmpty(),
                        {tick->if(!recording)seek(tick)},{k,t->if(!recording)addNote(k,t)},{selection=it},
                        {n,s,e,k->if(!recording)update{editor.updateNote(n,startTick=s,endTick=e,key=k)}},
                        {delta,pitch->left=(left+delta).coerceAtLeast(0);top=(top+pitch).coerceIn(keyCount-1,127)},
                        {tick,key->holdTarget=tick to key},{preview(it)})
                    holdTarget?.let{target->
                        // Place the popup around the hold target. Dropdown positioning itself
                        // clamps the menu to available window bounds.
                        val anchorX=(38f+(maxWidth.value-38f)*((target.first-left).toDouble()/visibleTicks).toFloat()).coerceIn(0f,maxWidth.value)
                        val anchorY=(25f+(maxHeight.value-25f)*(top-target.second+.5f)/keyCount).coerceIn(0f,maxHeight.value)
                        Box(Modifier.offset(anchorX.dp,anchorY.dp).size(1.dp)){
                            DropdownMenu(expanded=true,onDismissRequest={holdTarget=null}){
                                DropdownMenuItem(text={Text("Copy ${chosen.size} selected")},enabled=chosen.isNotEmpty(),onClick={copySelected();holdTarget=null})
                                DropdownMenuItem(text={Text("Snap selected")},enabled=chosen.isNotEmpty()&&!recording,onClick={snapSelected();holdTarget=null})
                                DropdownMenuItem(text={Text("Delete selected")},enabled=chosen.isNotEmpty()&&!recording,onClick={update{editor.deleteNotes(chosen)};selection=emptySet();holdTarget=null})
                                DropdownMenuItem(text={Text("Paste at ${target.first} • ${midiKeyName(target.second)}")},enabled=clipboard.isNotEmpty()&&!recording,onClick={pasteAt(target.first,target.second)})
                                DropdownMenuItem(text={Text("Add note here")},enabled=!recording,onClick={addNote(target.second,target.first);holdTarget=null})
                            }
                        }
                    }
                }
                when(lane){
                    Lane.VELOCITY -> VelocityCanvas(Modifier.fillMaxWidth().height(66.dp),trackNotes,selection,color,left,visibleTicks,model.ppq,playhead,
                        onEdit={ns,v->if(!recording)update{editor.editNotes(ns){it.copy(velocity=v)}}},onSelect={selection=it})
                    Lane.SUSTAIN -> {
                        val before=ccPoints.lastOrNull{it.tick<left}?.value?:0
                        SustainCanvas(Modifier.fillMaxWidth().height(66.dp),ccPoints,before,left,visibleTicks,grid,model.ppq,playhead,ccSelected?.id,
                            onEdit={p,t,v->if(!recording)ccEdit(p,t,v)},onSelect={ccSelected=it})
                    }
                    Lane.KEYS -> KeyboardPad(Modifier.fillMaxWidth().height(76.dp),keyboardBase,if(fixedVelocity)defaultVelocity else null,::noteDown,{noteUp(it)})
                    Lane.NONE -> Unit
                }
                HorizontalDivider(color=Line)
                Row(Modifier.fillMaxWidth().background(Panel).horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically) {
                    Control("Vel","Velocity lane",active=lane==Lane.VELOCITY,enabled=!recording,onClick={lane=if(lane==Lane.VELOCITY)Lane.NONE else Lane.VELOCITY;songView=false})
                    Control("CC64","Sustain channel lane",active=lane==Lane.SUSTAIN,enabled=!recording,onClick={lane=if(lane==Lane.SUSTAIN)Lane.NONE else Lane.SUSTAIN;songView=false})
                    Control("Keys","Live keyboard",active=lane==Lane.KEYS,enabled=!recording,onClick={lane=if(lane==Lane.KEYS)Lane.NONE else Lane.KEYS;songView=false})
                    Control("SF2","Choose SoundFont",enabled=!recording,onClick={stop();onPickSoundFont()})
                    if(lane==Lane.KEYS){
                        Control("Pedal","Toggle sustain pedal",active=pedalActive,onClick=::togglePedal)
                        Control("Oct−","Keyboard down one octave",enabled=keyboardBase>=12,onClick={releaseHeld();keyboardBase=(keyboardBase-12).coerceAtLeast(0)})
                        Control("Oct+","Keyboard up one octave",enabled=keyboardBase<=96,onClick={releaseHeld();keyboardBase=(keyboardBase+12).coerceAtMost(108)})
                        Control("Velocity","Live velocity settings",onClick={dialog=EditorDialog.RECORD_VELOCITY})
                        Control("Play note","Accessible live note input",onClick={dialog=EditorDialog.PLAY_NOTE})
                        Control("MIDI in","Connect hardware MIDI input",enabled=!recording,onClick={dialog=EditorDialog.MIDI_INPUT})
                    }
                    if(lane==Lane.SUSTAIN){
                        Control("CC list","Exact sustain edits",onClick={dialog=EditorDialog.CC_LIST})
                        Control("CC on","Insert sustain on at playhead",onClick={if(!recording)ccEdit(null,playhead,127)})
                        Control("CC off","Insert sustain off at playhead",onClick={if(!recording)ccEdit(null,playhead,0)})
                        Control("Delete CC","Delete selected sustain event",enabled=ccSelected!=null&&!recording,onClick={ccSelected?.let(::deleteCc)})
                    }
                    Control("◀","Pan timeline left",onClick={left=(left-visibleTicks/2).coerceAtLeast(0)})
                    Control("▶","Pan timeline right",onClick={left+=visibleTicks/2})
                    Control("Zoom +","Zoom in horizontally",enabled=quarters>2,onClick={quarters=(quarters/2).coerceAtLeast(2)})
                    Control("Zoom −","Zoom out horizontally",enabled=quarters<128,onClick={quarters=(quarters*2).coerceAtMost(128)})
                    Control("Pitch ↑","Show higher notes",onClick={top=(top+12).coerceAtMost(127)})
                    Control("Pitch ↓","Show lower notes",onClick={top=(top-12).coerceAtLeast(keyCount-1)})
                    Control("Keys +","Zoom in pitch axis",enabled=keyCount>8,onClick={keyCount=(keyCount-4).coerceAtLeast(8)})
                    Control("Keys −","Zoom out pitch axis",enabled=keyCount<40,onClick={keyCount=(keyCount+4).coerceAtMost(40);top=top.coerceAtLeast(keyCount-1)})
                    Control("Follow","Center timeline on playhead",onClick={left=(playhead-visibleTicks/3).coerceAtLeast(0)})
                    Control("Seek","Seek to exact tick",enabled=!recording,onClick={dialog=EditorDialog.SEEK})
                }
            }
        }
        Row(Modifier.fillMaxWidth().background(Color(0xFF0C0E10)).padding(horizontal=8.dp,vertical=3.dp),verticalAlignment=Alignment.CenterVertically) {
            Text(if(recording)"● RECORDING" else if(playing)"PLAYING" else if(ready)"READY" else "SOUNDFONT NOT LOADED",fontSize=10.sp,color=if(recording)Color(0xFFFF7777)else if(ready)Accent else TextMuted)
            Spacer(Modifier.width(10.dp))
            Text("Tick $playhead  •  CH ${channel+1}  •  ${chosen.size} selected",fontSize=10.sp,color=TextMuted,maxLines=1)
            Spacer(Modifier.width(8.dp))
            Text(message,modifier=Modifier.weight(1f).semantics{liveRegion=LiveRegionMode.Polite},fontSize=10.sp,color=Color.White,maxLines=1,overflow=TextOverflow.Ellipsis)
            if(model.unmatchedNoteEvents().isNotEmpty())Text("${model.unmatchedNoteEvents().size} unpaired MIDI events",fontSize=10.sp,color=Accent,maxLines=1)
        }
    }

    when(dialog){
        EditorDialog.RENAME -> TextDialog("Project name",model.name,"Save",{dialog=null}){value->
            update{editor.renameProject(value)};dialog=null
        }
        EditorDialog.TEMPO -> TempoDialog(model.bpmAt(playhead),playhead,{dialog=null}){bpm,tick->
            if(recording||playing)stop()
            val tempoTrack=model.tempoEvents().lastOrNull{it.tick==tick}?.trackId?:model.tracks.first().id
            update{editor.setTempo(tempoTrack,tick,bpm)};dialog=null
        }
        EditorDialog.NEW_TRACK -> {
            val used=model.timeline().mapNotNull{(it.event.message as? MidiMessage.Channel)?.channel}.toSet()
            val free=(0..15).firstOrNull{it!=9 && it !in used}?:channel
            NewTrackDialog("Track ${model.tracks.size+1}",free,used,{dialog=null}){name,ch->
                update{trackId=editor.addTrack(name,ch)}
                channel=ch; selection=emptySet();ccSelected=null; dialog=null
            }
        }
        EditorDialog.TRACK -> TrackDialog(track.name,trackIndex,model.tracks.size,{dialog=null},
            onRename={name->update{editor.renameTrack(track.id,name)};dialog=null},
            onMove={index-> update{editor.moveTrack(track.id,index)}},
            onDelete={update{editor.deleteTrack(track.id)};selectTrack(model.tracks.first().id);dialog=null})
        EditorDialog.CHANNEL -> ChannelDialog(channel,trackChannels,{dialog=null}){c,remap->
            if(recording)stop()
            releaseHeld()
            if(remap)update{editor.setTrackChannel(track.id,channel,c)}
            channel=c;ccSelected=null;dialog=null
        }
        EditorDialog.PROGRAM -> ProgramDialog(channel,channelState.program,channelState.bankMsb,channelState.bankLsb,playhead,{dialog=null}) {program,msb,lsb,tick->
            if(playing)stop()
            update{editor.setChannelProgram(track.id,channel,tick,program,msb,lsb)}
            if(!engine.setInstrument(channel,msb*128+lsb,program))message="Instrument selection was saved; check SoundFont availability."
            else if(ready && channel!=9 && !engine.hasPreset(msb*128+lsb,program))message="MIDI bank/program saved. This SoundFont may not contain that preset."
            dialog=null
        }
        EditorDialog.VOLUME,EditorDialog.PAN -> {
            val volume=dialog==EditorDialog.VOLUME
            val cc=if(volume)7 else 10
            ChannelValueDialog(if(volume)"Channel ${channel+1} volume • CC7" else "Channel ${channel+1} pan • CC10",
                if(volume)channelState.volume else channelState.pan,playhead,{dialog=null}) {value,tick->
                update{editor.setChannelControl(track.id,channel,tick,cc,value)}
                engine.controlChange(channel,cc,value);dialog=null
            }
        }
        EditorDialog.SNAP -> SnapDialog(snapDiv,noteLengthDiv,{dialog=null}){div,length->snapDiv=div;noteLengthDiv=length;dialog=null}
        EditorDialog.SELECT_LIST -> SelectNotesDialog(trackNotes,selection,{dialog=null}){ids->selection=ids;dialog=null}
        EditorDialog.SEEK -> SeekDialog(playhead,{dialog=null}){tick->seek(tick);left=(tick-visibleTicks/3).coerceAtLeast(0);dialog=null}
        EditorDialog.NOTES -> NotesDialog(trackNotes,chosen.firstOrNull(),channel,playhead,defaultVelocity,model.ppq,{dialog=null},
            onSelect={n->selection=setOf(n.onEventId);left=(n.startTick-visibleTicks/4).coerceAtLeast(0);top=(n.key+keyCount/2).coerceIn(keyCount-1,127)},
            onSave={n,key,start,end,velocity,ch->
                if(!recording){
                    update{
                        if(n==null)editor.insertNote(track.id,ch,key,start,end,velocity)
                        else editor.updateNote(n,startTick=start,endTick=end,key=key,velocity=velocity,channel=ch)
                    }
                }
            },
            onDelete={n->if(!recording)update{editor.deleteNote(n)}},
            onPreview={key,vel,ch->preview(key,vel,ch)})
        EditorDialog.CC_LIST -> CcDialog(ccPoints,ccSelected,playhead,channel,{dialog=null},onSave={p,t,v->if(!recording)ccEdit(p,t,v)},onDelete={p->if(!recording)deleteCc(p)})
        EditorDialog.PLAY_NOTE -> ValueDialog("Play MIDI key",60,0,127,"The note plays with the selected channel instrument. In record mode it is recorded.", {dialog=null}){key->preview(key);dialog=null}
        EditorDialog.MIDI_INPUT -> MidiInputDialog(hardware,hardwareStatus,channel,{dialog=null},onDisconnect={
            if(recording||playing)stop() else releaseHeld()
            hardware.close();hardwareStatus="No MIDI device connected";dialog=null
        },onConnect={choice->
            if(recording||playing)stop() else releaseHeld()
            hardware.connect(choice,{status->
                hardwareStatus=status;message=status
                if(status.contains("disconnected")) {
                    currentStop(false)
                }
            },{status,d1,d2->hardwareReceive(status,d1,d2)})
            dialog=null
        })
        EditorDialog.RECORD_VELOCITY -> RecordVelocityDialog(fixedVelocity,defaultVelocity,{dialog=null}){fixed,v->fixedVelocity=fixed;defaultVelocity=v;dialog=null}
        null -> Unit
    }
}

@Composable
internal fun Control(text:String,description:String=text,active:Boolean=false,enabled:Boolean=true,modifier:Modifier=Modifier,onClick:()->Unit){
    Box(modifier.heightIn(min=48.dp).widthIn(min=48.dp)
        .background(if(active)Accent.copy(alpha=.14f) else Color.Transparent)
        .then(if(active)Modifier.border(1.dp,Accent.copy(alpha=.55f)) else Modifier)
        .semantics{contentDescription=description;if(active)stateDescription="Active"}
        .clickable(enabled=enabled,role=Role.Button,onClick=onClick)
        .padding(horizontal=8.dp,vertical=5.dp),
        contentAlignment=Alignment.Center){
        Text(text,fontSize=12.sp,color=if(!enabled)TextMuted.copy(alpha=.45f)else if(active)Accent else Color(0xFFE4E7EB),
            fontWeight=if(active)FontWeight.SemiBold else FontWeight.Medium,maxLines=1,overflow=TextOverflow.Ellipsis)
    }
}

@Composable
private fun SongOverview(model:MidiProject,selected:Long,left:Long,visibleTicks:Long,playhead:Long,
                         onChoose:(Long,Long)->Unit,modifier:Modifier=Modifier){
    val notes=remember(model){model.notes().groupBy{it.trackId}}
    Column(modifier.background(SurfaceDark)){
        Row(Modifier.fillMaxWidth().height(26.dp).background(Panel).padding(horizontal=8.dp),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically) {
            Text("SONG  /  ${model.tracks.size} tracks",fontSize=10.sp,color=TextMuted)
            Text("Quarter ${left/model.ppq+1}–${(left+visibleTicks)/model.ppq+1}",fontSize=10.sp,color=TextMuted)
        }
        LazyColumn(Modifier.weight(1f)) {
            items(model.tracks,key={it.id}){track->
                val color=trackColor(model.tracks.indexOf(track))
                Row(Modifier.fillMaxWidth().height(48.dp).background(if(track.id==selected)Panel else SurfaceDark),verticalAlignment=Alignment.CenterVertically){
                    Text(track.name.ifBlank{"Track"},Modifier.width(94.dp).padding(horizontal=7.dp).clickable{onChoose(track.id,left)},
                        color=if(track.id==selected)Accent else TextMuted,fontSize=11.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
                    SongTrackCanvas(Modifier.weight(1f).fillMaxHeight(),notes[track.id].orEmpty(),left,visibleTicks,model.ppq,playhead,color){t->onChoose(track.id,t)}
                }
                HorizontalDivider(color=Line,thickness=.5.dp)
            }
        }
    }
}

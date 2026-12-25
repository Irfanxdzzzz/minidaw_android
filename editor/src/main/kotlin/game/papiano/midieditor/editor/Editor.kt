package game.papiano.midieditor.editor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.Canvas
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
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
private enum class EditorDialog { TRACK, NEW_TRACK, CHANNEL, PROGRAM, VOLUME, PAN, TEMPO, NOTES, CC_LIST, SNAP, RENAME, PLAY_NOTE, RECORD_VELOCITY, MIDI_INPUT, SELECT_LIST, SEEK, PROJECT_MENU, TRACK_MENU, TOOLS_MENU, VIEW_MENU, KEYBOARD_MENU, CC_MENU, TRACK_LIST }
private data class EditorContext(val trackId:Long,val tick:Long,val key:Int?,val x:Float,val y:Float)
private data class MenuAction(val label:String,val detail:String?=null,val enabled:Boolean=true,val action:()->Unit)
private enum class TransportIcon { BACK, PLAY, PAUSE, STOP, RECORD, TOOLS, MORE, CLOSE }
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
    val controlInsets=WindowInsets.displayCutout.union(WindowInsets.safeGestures)
    val density=LocalDensity.current
    val direction=LocalLayoutDirection.current
    val rollGutterDp=38f+with(density){controlInsets.getLeft(density,direction).toDp().value}
    val rollRulerDp=25f+with(density){controlInsets.getTop(density).toDp().value}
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
    val chosen=remember(allNotes,selection){allNotes.filter{it.onEventId in selection}}
    var clipboard by remember{mutableStateOf(MidiClipboard.empty())}
    var left by remember{mutableLongStateOf(0)}
    var quarters by remember{mutableIntStateOf(16)}
    var arrangementQuarters by remember{mutableIntStateOf(32)}
    var arrangementLeft by remember{mutableLongStateOf(0)}
    var songView by remember{mutableStateOf(true)}
    val visibleTicks=model.ppq.toLong()*(if(songView)arrangementQuarters else quarters)
    var top by remember{mutableIntStateOf((trackNotes.firstOrNull()?.key?.plus(7)?:72).coerceIn(15,127))}
    var keyCount by remember{mutableIntStateOf(24)}
    var playhead by remember{mutableLongStateOf(0)}
    var playing by remember{mutableStateOf(false)}
    var recording by remember{mutableStateOf(false)}
    var metronome by remember{mutableStateOf(false)}
    var ready by remember{mutableStateOf(engine.isReady)}
    var snapDiv by remember{mutableIntStateOf(4)}
    val grid=if(snapDiv==0)0L else (model.ppq.toLong()/snapDiv).coerceAtLeast(1)
    var selectTool by remember{mutableStateOf(false)}
    var lane by remember{mutableStateOf(Lane.NONE)}
    var ghost by remember{mutableStateOf(false)}
    var noteLengthDiv by remember{mutableIntStateOf(2)}
    var defaultVelocity by remember{mutableIntStateOf(100)}
    var fixedVelocity by remember{mutableStateOf(false)}
    var keyboardBase by remember{mutableIntStateOf(48)}
    var livePedalOverride by remember{mutableStateOf<Int?>(null)}
    var ccSelected by remember{mutableStateOf<CcPoint?>(null)}
    var dialog by remember{mutableStateOf<EditorDialog?>(null)}
    var contextTarget by remember{mutableStateOf<EditorContext?>(null)}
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
    fun update(action:()->Unit):Boolean {
        if(playing && !recording) {
            playhead=transport.positionTick
            transport.pause()
            playing=false
        }
        try {
            action(); publish(); return true
        } catch (e:IllegalArgumentException) { message=e.message?:"MIDI value is out of range"; return false }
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
    fun releaseHeld(commit:Boolean=true,silenceBacking:Boolean=true) {
        held.keys.toList().forEach{noteUp(it,commit)}
        val overrideValue=livePedalOverride
        if(overrideValue!=null){
            // Restore the backing track's actual authored pedal during live navigation.
            val restore=if(silenceBacking)0 else model.channelStateAt(playhead)[channel].sustain
            engine.controlChange(channel,64,restore)
            if(recording && commit && overrideValue>=64)update{editor.setChannelControl(track.id,channel,clockTick(),64,0)}
            livePedalOverride=null
        }
        if(silenceBacking)engine.allNotesOff()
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
        releaseHeld(silenceBacking=!playing)
        livePedalOverride=null
        playhead=target
        transport.seek(playhead)
        playing=transport.isPlaying
    }
    fun selectTrack(id:Long) {
        if(id==trackId)return
        if(recording)stop()
        releaseHeld(silenceBacking=!playing)
        trackId=id
        val newTrack=model.tracks.firstOrNull{it.id==id}?:return
        val channels=newTrack.channels()
        if(channel !in channels && channels.isNotEmpty())channel=channels.first()
        val first=model.notes().firstOrNull{it.trackId==id}
        if(first!=null) top=(first.key+keyCount/2).coerceIn(keyCount-1,127)
        selection=emptySet();ccSelected=null
    }
    fun openRoll(id:Long,atTick:Long?=null,preserveSelection:Boolean=false) {
        if(recording)return
        val fromArrangement=songView
        val previousSelection=selection
        val newTrackNotes=model.notes().filter{it.trackId==id}
        selectTrack(id)
        if(fromArrangement)arrangementLeft=left
        songView=false;lane=Lane.NONE;contextTarget=null;selectTool=false
        selection=if(preserveSelection)previousSelection.intersect(newTrackNotes.map{it.onEventId}.toSet())else emptySet()
        // A pressed clip opens at its actual tick; the transport position is independent.
        val focus=atTick?:if(fromArrangement)arrangementLeft else playhead
        val windowStart=(focus/model.ppq)*model.ppq
        left=windowStart
        val inWindow=newTrackNotes.filter{it.endTick>=windowStart && it.startTick<=windowStart+model.ppq*quarters.toLong()}
        val visibleNotes=if(inWindow.isNotEmpty())inWindow else newTrackNotes
        if(visibleNotes.isNotEmpty()){
            val low=visibleNotes.minOf{it.key};val high=visibleNotes.maxOf{it.key}
            keyCount=(high-low+5).coerceIn(16,48)
            top=(high+2).coerceIn(keyCount-1,127)
        } else {keyCount=24;top=74}
    }
    fun backWorkspace() {
        contextTarget=null
        if(!songView){
            if(recording)stop() else releaseHeld(silenceBacking=!playing)
            songView=true;lane=Lane.NONE;selection=emptySet();selectTool=false;left=arrangementLeft
        } else { stop();onHome() }
    }
    fun zoomTime(direction:Int){
        contextTarget=null
        val old=if(songView)arrangementQuarters else quarters
        val next=(if(direction<0)old/2 else old*2).coerceIn(2,256)
        if(songView)arrangementQuarters=next else quarters=next
    }
    fun openLane(next:Lane){
        if(recording && next!=Lane.KEYS)return
        if(songView)openRoll(track.id)
        if(lane==Lane.KEYS && next!=Lane.KEYS)releaseHeld(silenceBacking=!playing)
        lane=if(lane==next)Lane.NONE else next
        contextTarget=null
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
        if(songView)openRoll(track.id,playhead)
        lane=Lane.KEYS;contextTarget=null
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
        if(selection.isEmpty()){message="Select notes to copy.";return}
        clipboard=MidiClipboard.capture(model,selection)
        if(!clipboard.isEmpty) message="${clipboard.size} notes copied. Hold a destination to paste."
        contextTarget=null
    }
    fun pasteAt(id:Long,tick:Long,key:Int?=null) {
        if(clipboard.isEmpty)return
        val safeKey=key?.coerceIn(clipboard.originKey-clipboard.minKey,127-(clipboard.maxKey-clipboard.originKey))
        var inserted=emptyList<MidiNote>()
        if(update{inserted=editor.pasteFrame(clipboard,id,tick,safeKey)}) {
            selection=inserted.map{it.onEventId}.toSet();message="Pasted ${inserted.size} notes."
        }
        contextTarget=null
    }
    fun snapSelected() {
        if(grid==0L){dialog=EditorDialog.SNAP;return}
        update{editor.snapFrame(selection,grid)}
        contextTarget=null
    }
    fun deleteSelected() {
        if(update{editor.deleteFrame(selection)})selection=emptySet()
        contextTarget=null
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
    BackHandler { if(contextTarget!=null)contextTarget=null else backWorkspace() }
    // One workspace, one transport. Arrangement and note editing are different surfaces;
    // project/track/authoring controls are discovered through explicit contextual menus.
    Column(Modifier.fillMaxSize().background(SurfaceDark)) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            Column(Modifier.fillMaxSize()) {
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()){
                    if(songView) {
                        ArrangementScreen(
                            model=model,trackId=track.id,selected=selection,leftTick=left,
                            visibleTicks=visibleTicks,playhead=playhead,selectionMode=selectTool,
                            onSelectTrack={id->selectTrack(id);contextTarget=null},
                            onOpenTrack={id->openRoll(id)},
                            onOpenTrackAt={id,tick->openRoll(id,tick)},
                            onSelectNotes={selection=it},
                            onContext={target->
                                if(trackId!=target.trackId)selectTrack(target.trackId)
                                selection=target.selection
                                contextTarget=EditorContext(target.trackId,target.tick,null,target.targetX,target.targetY)
                            },
                            onSeek={tick->contextTarget=null;if(!recording)seek(tick)},
                            onPan={delta->contextTarget=null;left=(left+delta).coerceAtLeast(0)},
                            onZoom={zoomTime(it)},onAddTrack={dialog=EditorDialog.NEW_TRACK},
                            canPaste=!clipboard.isEmpty,modifier=Modifier.fillMaxSize()
                        )
                    } else {
                        val rollWidth=maxWidth.value
                        val rollHeight=maxHeight.value
                        PianoRollCanvas(
                            Modifier.fillMaxSize(),trackNotes,if(ghost)allNotes.filter{it.trackId!=track.id}else emptyList(),
                            selection,color,left,visibleTicks,top,keyCount,model.ppq,grid,playhead,selectTool,!clipboard.isEmpty,
                            onSeek={tick->contextTarget=null;if(!recording)seek(tick)},
                            onAdd={k,t->contextTarget=null;selection=emptySet();if(!recording)addNote(k,t)},
                            onSelect={selection=it;contextTarget=null},
                            onEdit={n,start,end,key->contextTarget=null;if(!recording)update{editor.updateNote(n,startTick=start,endTick=end,key=key)}},
                            onPan={delta,pitch->contextTarget=null;left=(left+delta).coerceAtLeast(0);top=(top+pitch).coerceIn(keyCount-1,127)},
                            onHold={tick,key->
                                val x=(rollGutterDp+(rollWidth-rollGutterDp)*((tick-left).toDouble()/visibleTicks).toFloat())/rollWidth.coerceAtLeast(1f)
                                val y=(rollRulerDp+(rollHeight-rollRulerDp)*(top-key+.5f)/keyCount)/rollHeight.coerceAtLeast(1f)
                                contextTarget=EditorContext(track.id,tick,key,x.coerceIn(0f,1f),y.coerceIn(0f,1f))
                            },
                            onPreview={contextTarget=null;preview(it)},
                            onZoom={x,y->
                                contextTarget=null
                                quarters=(quarters/x.coerceIn(.25f,4f)).roundToInt().coerceIn(2,256)
                                keyCount=(keyCount/y.coerceIn(.25f,4f)).roundToInt().coerceIn(8,64)
                                top=top.coerceIn(keyCount-1,127)
                            }
                        )
                    }
                    contextTarget?.let{target->
                        val items=buildList {
                            if(selection.isNotEmpty()){
                                add(MenuAction("Copy",enabled=!recording){copySelected()})
                                add(MenuAction("Delete",enabled=!recording){deleteSelected()})
                                add(MenuAction("Snap",enabled=!recording){snapSelected()})
                            }
                            if(!clipboard.isEmpty)add(MenuAction("Paste",enabled=!recording){pasteAt(target.trackId,target.tick,target.key)})
                            if(songView){
                                add(MenuAction("Edit",enabled=!recording){openRoll(target.trackId,target.tick,preserveSelection=true)})
                                add(MenuAction("More",enabled=!recording){contextTarget=null;dialog=EditorDialog.TRACK_MENU})
                            } else {
                                if(selection.isEmpty() && target.key!=null)add(MenuAction("Add note",enabled=!recording){addNote(target.key,target.tick);contextTarget=null})
                                if(selection.isNotEmpty())add(MenuAction("Edit",enabled=!recording){contextTarget=null;dialog=EditorDialog.NOTES})
                                add(MenuAction("More"){contextTarget=null;dialog=EditorDialog.TOOLS_MENU})
                            }
                        }
                        ContextStrip(target.x,target.y,items,Modifier.fillMaxSize())
                    }
                }
                if(!songView && lane!=Lane.NONE){
                    HorizontalDivider(color=Line)
                    val laneName=when(lane){Lane.VELOCITY->"Velocity";Lane.SUSTAIN->"Sustain · CC64";Lane.KEYS->"Keyboard";Lane.NONE->""}
                    Row(Modifier.fillMaxWidth().background(Panel).windowInsetsPadding(controlInsets.only(WindowInsetsSides.Horizontal)),verticalAlignment=Alignment.CenterVertically){
                        Text(laneName,Modifier.padding(horizontal=12.dp).weight(1f),fontSize=12.sp,color=Color.White,fontWeight=FontWeight.Medium)
                        when(lane){
                            Lane.VELOCITY->Control("Edit","Exact velocity values",onClick={dialog=EditorDialog.NOTES})
                            Lane.SUSTAIN->{
                                if(ccSelected!=null)Control("Delete","Delete selected sustain event",enabled=!recording,onClick={ccSelected?.let(::deleteCc)})
                                TransportAction(TransportIcon.MORE,"Sustain options",onClick={dialog=EditorDialog.CC_MENU})
                            }
                            Lane.KEYS->{
                                Control("Pedal","Toggle sustain pedal",active=pedalActive,onClick=::togglePedal)
                                Control("−","Keyboard down one octave",enabled=keyboardBase>=12,onClick={releaseHeld(silenceBacking=recording||!playing);keyboardBase=(keyboardBase-12).coerceAtLeast(0)})
                                Text(midiKeyName(keyboardBase),fontSize=12.sp,color=TextMuted)
                                Control("+","Keyboard up one octave",enabled=keyboardBase<=96,onClick={releaseHeld(silenceBacking=recording||!playing);keyboardBase=(keyboardBase+12).coerceAtMost(108)})
                                TransportAction(TransportIcon.MORE,"Keyboard options",onClick={dialog=EditorDialog.KEYBOARD_MENU})
                            }
                            Lane.NONE->Unit
                        }
                        TransportAction(TransportIcon.CLOSE,"Close ${laneName} lane",enabled=!recording,onClick={if(lane==Lane.KEYS)releaseHeld(silenceBacking=!playing);lane=Lane.NONE})
                    }
                    when(lane){
                        Lane.VELOCITY->VelocityCanvas(Modifier.fillMaxWidth().height(78.dp),trackNotes,selection,color,left,visibleTicks,model.ppq,playhead,
                            onEdit={ns,v->if(!recording)update{editor.editNotes(ns){it.copy(velocity=v)}}},onSelect={selection=it})
                        Lane.SUSTAIN->SustainCanvas(Modifier.fillMaxWidth().height(78.dp),ccPoints,ccPoints.lastOrNull{it.tick<left}?.value?:0,
                            left,visibleTicks,grid,model.ppq,playhead,ccSelected?.id,
                            onEdit={p,t,v->if(!recording)ccEdit(p,t,v)},onSelect={ccSelected=it})
                        Lane.KEYS->KeyboardPad(Modifier.fillMaxWidth().background(SurfaceDark).windowInsetsPadding(controlInsets.only(WindowInsetsSides.Horizontal)).height(88.dp),keyboardBase,if(fixedVelocity)defaultVelocity else null,::noteDown,{noteUp(it)},activeColor=color)
                        Lane.NONE->Unit
                    }
                }
            }
            // Feedback is transient, not an always-visible diagnostic footer.
            if(message.isNotBlank()){
                LaunchedEffect(message){delay(2400);message=""}
                Text(message,Modifier.align(Alignment.TopCenter).padding(8.dp)
                    .background(Color(0xFF1C1C1E),RoundedCornerShape(8.dp)).padding(horizontal=12.dp,vertical=6.dp)
                    .semantics{liveRegion=LiveRegionMode.Polite},color=Color.White,fontSize=12.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
            }
        }
        HorizontalDivider(color=Line)
        Row(Modifier.fillMaxWidth().background(Panel).windowInsetsPadding(controlInsets.only(WindowInsetsSides.Horizontal+WindowInsetsSides.Bottom)).height(52.dp),verticalAlignment=Alignment.CenterVertically){
            TransportAction(TransportIcon.BACK,if(songView)"Back to projects" else "Back to arrangement",onClick=::backWorkspace)
            Column(Modifier.weight(1f).padding(end=4.dp),verticalArrangement=Arrangement.Center){
                Text(if(songView)model.name else track.name.ifBlank{"Track ${trackIndex+1}"},fontSize=14.sp,color=Color.White,fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis)
                Text(if(recording)"Recording" else if(songView)"Arrangement" else if(selectTool)"Select area" else "Piano roll",
                    fontSize=11.sp,color=TextMuted,maxLines=1)
            }
            TransportAction(if(playing&&!recording)TransportIcon.PAUSE else TransportIcon.PLAY,
                if(playing&&!recording)"Pause playback" else "Play project",active=playing&&!recording,enabled=!recording,
                onClick={if(playing)stop()else startPlay()})
            TransportAction(TransportIcon.STOP,"Stop and rewind",onClick={stop(true)})
            TransportAction(TransportIcon.RECORD,if(recording)"Stop live recording" else "Live record MIDI",active=recording,onClick={if(recording)stop()else startRecord()})
            Control("${model.bpmAt(playhead).roundToInt()} BPM","Edit tempo",enabled=!recording,onClick={dialog=EditorDialog.TEMPO})
            TransportAction(TransportIcon.TOOLS,"Editing tools",active=selectTool||(!songView&&lane!=Lane.NONE),onClick={contextTarget=null;dialog=EditorDialog.TOOLS_MENU})
            TransportAction(TransportIcon.MORE,"Project menu",onClick={contextTarget=null;dialog=EditorDialog.PROJECT_MENU})
        }
    }

    when(dialog){
        EditorDialog.PROJECT_MENU -> ActionMenu("Project",listOf(
            MenuAction("Undo",enabled=editor.canUndo&&!recording){if(editor.undo())publish();dialog=null},
            MenuAction("Redo",enabled=editor.canRedo&&!recording){if(editor.redo())publish();dialog=null},
            MenuAction("Export MIDI","Save a .mid file"){stop();dialog=null;onExport()},
            MenuAction("Rename project",enabled=!recording){dialog=EditorDialog.RENAME},
            MenuAction("Tempo","BPM and tempo changes",enabled=!recording){dialog=EditorDialog.TEMPO},
            MenuAction(if(metronome)"Metronome on" else "Metronome off"){metronome=!metronome;transport.setMetronome(metronome);dialog=null},
            MenuAction("SoundFont",if(ready)engine.soundFontName else "Choose an SF2 sound",enabled=!recording){stop();dialog=null;onPickSoundFont()}
        ),{dialog=null})
        EditorDialog.TOOLS_MENU -> ActionMenu(if(songView)"Arrangement tools" else "Piano roll tools",buildList{
            add(MenuAction(if(selectTool)"Selection mode on" else "Select area","Drag an area or hold and drag",enabled=!recording){selectTool=!selectTool;dialog=null})
            add(MenuAction("Select notes","Choose notes without gestures",enabled=!recording){dialog=EditorDialog.SELECT_LIST})
            if(selection.isNotEmpty()){
                add(MenuAction("Copy ${selection.size} notes",enabled=!recording){copySelected();dialog=null})
                add(MenuAction("Snap selection",enabled=!recording){snapSelected();if(dialog!=EditorDialog.SNAP)dialog=null})
                add(MenuAction("Delete selection",enabled=!recording){deleteSelected();dialog=null})
            }
            if(!clipboard.isEmpty)add(MenuAction("Paste at cursor",enabled=!recording){pasteAt(track.id,playhead);dialog=null})
            if(songView) {
                add(MenuAction("Tracks","Open or configure a track"){dialog=EditorDialog.TRACK_LIST})
                add(MenuAction("Add track",enabled=!recording){dialog=EditorDialog.NEW_TRACK})
            } else {
                add(MenuAction("Edit notes","Exact note values",enabled=!recording){dialog=EditorDialog.NOTES})
                add(MenuAction(if(lane==Lane.VELOCITY)"Hide velocity" else "Velocity",enabled=!recording){openLane(Lane.VELOCITY);dialog=null})
                add(MenuAction(if(lane==Lane.SUSTAIN)"Hide sustain" else "Sustain",enabled=!recording){openLane(Lane.SUSTAIN);dialog=null})
                add(MenuAction(if(lane==Lane.KEYS)"Hide keyboard" else "Keyboard",enabled=!recording){openLane(Lane.KEYS);dialog=null})
            }
            add(MenuAction("Grid","Snap and note length",enabled=!recording){dialog=EditorDialog.SNAP})
            add(MenuAction("View","Zoom, position and navigation"){dialog=EditorDialog.VIEW_MENU})
        },{dialog=null})
        EditorDialog.TRACK_LIST -> ActionMenu("Tracks",model.tracks.map{t->MenuAction(t.name.ifBlank{"Track ${model.tracks.indexOf(t)+1}"},"Open piano roll"){openRoll(t.id);dialog=null}}, {dialog=null})
        EditorDialog.TRACK_MENU -> ActionMenu(track.name.ifBlank{"Track ${trackIndex+1}"},listOf(
            MenuAction("Edit track","Open piano roll"){openRoll(track.id);dialog=null},
            MenuAction("Track properties","Rename, move or remove"){dialog=EditorDialog.TRACK},
            MenuAction("MIDI channel","Channel ${channel+1}"){dialog=EditorDialog.CHANNEL},
            MenuAction("Instrument",gmInstruments[channelState.program]){dialog=EditorDialog.PROGRAM},
            MenuAction("Volume","CC7 · ${channelState.volume}"){dialog=EditorDialog.VOLUME},
            MenuAction("Pan","CC10 · ${channelState.pan}"){dialog=EditorDialog.PAN}
        ),{dialog=null})
        EditorDialog.VIEW_MENU -> ActionMenu("View",buildList{
            add(MenuAction("Zoom in"){zoomTime(-1);dialog=null})
            add(MenuAction("Zoom out"){zoomTime(1);dialog=null})
            add(MenuAction("Move timeline left"){left=(left-visibleTicks/2).coerceAtLeast(0);dialog=null})
            add(MenuAction("Move timeline right"){left+=visibleTicks/2;dialog=null})
            if(!songView){
                add(MenuAction("Higher notes"){top=(top+12).coerceAtMost(127);dialog=null})
                add(MenuAction("Lower notes"){top=(top-12).coerceAtLeast(keyCount-1);dialog=null})
                add(MenuAction("Larger keys"){keyCount=(keyCount-4).coerceAtLeast(8);dialog=null})
                add(MenuAction("Smaller keys"){keyCount=(keyCount+4).coerceAtMost(64);top=top.coerceAtLeast(keyCount-1);dialog=null})
                add(MenuAction(if(ghost)"Hide other tracks" else "Show other tracks"){ghost=!ghost;dialog=null})
            }
            add(MenuAction("Go to playhead"){left=(playhead-visibleTicks/3).coerceAtLeast(0);dialog=null})
            add(MenuAction("Seek to tick",enabled=!recording){dialog=EditorDialog.SEEK})
        },{dialog=null})
        EditorDialog.KEYBOARD_MENU -> ActionMenu("Keyboard",listOf(
            MenuAction("Touch velocity","Fixed or position based"){dialog=EditorDialog.RECORD_VELOCITY},
            MenuAction("Play note","Accessible note input"){dialog=EditorDialog.PLAY_NOTE},
            MenuAction("MIDI input","Connect hardware",enabled=!recording){dialog=EditorDialog.MIDI_INPUT}
        ),{dialog=null})
        EditorDialog.CC_MENU -> ActionMenu("Sustain",listOf(
            MenuAction("Edit CC64 values"){dialog=EditorDialog.CC_LIST},
            MenuAction("Pedal on at cursor",enabled=!recording){ccEdit(null,playhead,127);dialog=null},
            MenuAction("Pedal off at cursor",enabled=!recording){ccEdit(null,playhead,0);dialog=null},
            MenuAction("Delete selected CC",enabled=ccSelected!=null&&!recording){ccSelected?.let(::deleteCc);dialog=null}
        ),{dialog=null})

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
            releaseHeld(silenceBacking=!playing)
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
        EditorDialog.SELECT_LIST -> SelectNotesDialog(if(songView)allNotes else trackNotes,selection,{dialog=null}){ids->selection=ids;dialog=null}
        EditorDialog.SEEK -> SeekDialog(playhead,{dialog=null}){tick->seek(tick);left=(tick-visibleTicks/3).coerceAtLeast(0);dialog=null}
        EditorDialog.NOTES -> NotesDialog(trackNotes,chosen.firstOrNull{it.trackId==track.id},channel,playhead,defaultVelocity,model.ppq,{dialog=null},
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
        .background(if(active)Color(0xFF242426) else Color.Transparent,RoundedCornerShape(6.dp))
        .semantics{contentDescription=description;if(active)stateDescription="Active"}
        .clickable(enabled=enabled,role=Role.Button,onClick=onClick)
        .padding(horizontal=8.dp,vertical=5.dp),
        contentAlignment=Alignment.Center){
        Text(text,fontSize=12.sp,color=if(!enabled)TextMuted.copy(alpha=.45f)else Color.White,
            fontWeight=if(active)FontWeight.SemiBold else FontWeight.Medium,maxLines=1,overflow=TextOverflow.Ellipsis)
    }
}


@Composable
private fun TransportAction(icon:TransportIcon,description:String,active:Boolean=false,enabled:Boolean=true,onClick:()->Unit){
    val tint=if(enabled)Color.White else TextMuted.copy(alpha=.42f)
    Box(Modifier.size(48.dp)
        .background(if(active)Color(0xFF28282A) else Color.Transparent,RoundedCornerShape(8.dp))
        .semantics{contentDescription=description;if(active)stateDescription="Active"}
        .clickable(enabled=enabled,role=Role.Button,onClick=onClick),contentAlignment=Alignment.Center){
        Canvas(Modifier.size(23.dp)){
            val w=size.width;val h=size.height;val stroke=w*.085f
            fun line(x1:Float,y1:Float,x2:Float,y2:Float)=drawLine(tint,Offset(x1*w,y1*h),Offset(x2*w,y2*h),stroke,cap=androidx.compose.ui.graphics.StrokeCap.Round)
            when(icon){
                TransportIcon.BACK->{line(.68f,.17f,.32f,.50f);line(.32f,.50f,.68f,.83f)}
                TransportIcon.PLAY->{drawPath(Path().apply{moveTo(w*.28f,h*.16f);lineTo(w*.83f,h*.5f);lineTo(w*.28f,h*.84f);close()},tint)}
                TransportIcon.PAUSE->{drawRect(tint,Offset(w*.25f,h*.18f),Size(w*.17f,h*.64f));drawRect(tint,Offset(w*.58f,h*.18f),Size(w*.17f,h*.64f))}
                TransportIcon.STOP->drawRect(tint,Offset(w*.23f,h*.23f),Size(w*.54f,h*.54f))
                TransportIcon.RECORD->if(active)drawRect(tint,Offset(w*.24f,h*.24f),Size(w*.52f,h*.52f))else drawCircle(tint,w*.31f)
                TransportIcon.MORE->{for(i in 0..2)drawCircle(tint,w*.065f,Offset(w*(.2f+i*.3f),h*.5f))}
                TransportIcon.CLOSE->{line(.23f,.23f,.77f,.77f);line(.23f,.77f,.77f,.23f)}
                TransportIcon.TOOLS->{
                    line(.2f,.18f,.2f,.82f);line(.5f,.18f,.5f,.82f);line(.8f,.18f,.8f,.82f)
                    listOf(.2f to .38f,.5f to .65f,.8f to .43f).forEach{(x,y)->drawCircle(Panel,w*.10f,Offset(x*w,y*h));drawCircle(tint,w*.095f,Offset(x*w,y*h),style=Stroke(stroke))}
                }
            }
        }
    }
}

@Composable
private fun ActionMenu(title:String,items:List<MenuAction>,onDismiss:()->Unit){
    Dialog(onDismissRequest=onDismiss,properties=DialogProperties(usePlatformDefaultWidth=false)){
        Surface(Modifier.widthIn(max=356.dp).fillMaxWidth(.9f).padding(vertical=12.dp),
            shape=RoundedCornerShape(16.dp),color=Panel,contentColor=Color.White,border=androidx.compose.foundation.BorderStroke(1.dp,Line)){
            Column(Modifier.heightIn(max=androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp.dp-32.dp)){
                Row(Modifier.fillMaxWidth().padding(start=16.dp),verticalAlignment=Alignment.CenterVertically){
                    Text(title,Modifier.weight(1f),fontSize=17.sp,fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis)
                    TransportAction(TransportIcon.CLOSE,"Close menu",onClick=onDismiss)
                }
                HorizontalDivider(color=Line)
                Column(Modifier.weight(1f,fill=false).verticalScroll(rememberScrollState())){
                    items.forEach{item->
                        Row(Modifier.fillMaxWidth().heightIn(min=48.dp).clickable(enabled=item.enabled,role=Role.Button,onClick=item.action).padding(horizontal=16.dp,vertical=8.dp),
                            verticalAlignment=Alignment.CenterVertically){
                            Column(Modifier.weight(1f)){
                                Text(item.label,color=if(item.enabled)Color.White else TextMuted.copy(alpha=.45f),fontSize=14.sp,fontWeight=FontWeight.Medium)
                                item.detail?.let{Text(it,color=TextMuted,fontSize=11.sp,maxLines=2,overflow=TextOverflow.Ellipsis)}
                            }
                            if(item.detail!=null)Text("›",fontSize=20.sp,color=TextMuted)
                        }
                        HorizontalDivider(color=Line.copy(alpha=.55f),thickness=.5.dp)
                    }
                }
            }
        }
    }
}

@Composable
private fun ContextStrip(x:Float,y:Float,items:List<MenuAction>,modifier:Modifier=Modifier){
    if(items.isEmpty())return
    val safe=WindowInsets.displayCutout.union(WindowInsets.safeGestures)
    val density=LocalDensity.current
    val direction=LocalLayoutDirection.current
    val safeLeft=with(density){safe.getLeft(density,direction).toDp().value}
    val safeRight=with(density){safe.getRight(density,direction).toDp().value}
    val safeTop=with(density){safe.getTop(density).toDp().value}
    val safeBottom=with(density){safe.getBottom(density).toDp().value}
    BoxWithConstraints(modifier){
        // The overlay itself is not a touch-catching scrim. Only the action strip is interactive.
        val requested=(items.size*66f+12f).dp
        val width=minOf(requested,maxWidth-(safeLeft+safeRight+12f).dp).coerceAtLeast(48.dp)
        val minX=safeLeft+6f
        val maxX=(maxWidth.value-width.value-safeRight-6f).coerceAtLeast(minX)
        val anchor=(maxWidth.value*x-width.value/2f).coerceIn(minX,maxX)
        val yDp=maxHeight.value*y
        val minY=safeTop+2f
        val maxY=(maxHeight.value-safeBottom-50f).coerceAtLeast(minY)
        val vertical=(if(yDp>=minY+56f)yDp-54f else yDp+6f).coerceIn(minY,maxY)
        Row(Modifier.offset(anchor.dp,vertical.dp).widthIn(max=width)
            .background(Panel,RoundedCornerShape(9.dp)).border(1.dp,Line,RoundedCornerShape(9.dp))
            .horizontalScroll(rememberScrollState()).padding(horizontal=3.dp),verticalAlignment=Alignment.CenterVertically){
            items.forEachIndexed{i,item->
                Control(item.label,item.label,enabled=item.enabled,onClick=item.action)
                if(i<items.lastIndex)Box(Modifier.width(1.dp).height(24.dp).background(Line))
            }
        }
    }
}

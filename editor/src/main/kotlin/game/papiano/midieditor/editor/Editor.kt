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
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import kotlin.math.roundToLong
import kotlin.math.max
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class Lane { NONE, VELOCITY, SUSTAIN, KEYS }
private enum class EditorDialog { TRACK, NEW_TRACK, CHANNEL, PROGRAM, VOLUME, PAN, TEMPO, NOTES, CC_LIST, SNAP, RENAME, PLAY_NOTE, RECORD_VELOCITY, MIDI_INPUT, SELECT_LIST, SEEK, PROJECT_MENU, TRACK_MENU, TOOLS_MENU, VIEW_MENU, KEYBOARD_MENU, VELOCITY_MENU, LENGTH, CC_MENU, TRACK_LIST }
private data class EditorContext(val trackId:Long,val tick:Long,val key:Int?,val x:Float,val y:Float)
private data class MenuAction(val label:String,val detail:String?=null,val enabled:Boolean=true,val action:()->Unit)
private enum class TransportIcon { BACK, PLAY, PAUSE, STOP, RECORD, TOOLS, MORE, CLOSE }
private data class EditorCommand(val action:()->Unit,val after:(Boolean)->Unit)
private data class PreparedEdit(val project:MidiProject,val undo:Boolean,val redo:Boolean,val error:String?=null,val selection:Set<Long>?=null)
private data class LiveNote(val track:Long,val channel:Int,val key:Int,val tick:Long,val velocity:Int)
private fun MidiTrack.channels():List<Int> = channelNumbers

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
    var model by remember{mutableStateOf(editor.project,referentialEqualityPolicy())}
    val notify by rememberUpdatedState(onProjectChange)
    val transport=remember(engine){MidiTransport(engine)}
    val scope=rememberCoroutineScope()
    val owner=LocalLifecycleOwner.current
    val context=LocalContext.current
    val controlInsets=WindowInsets.displayCutout.union(WindowInsets.safeGestures)
    val hardware=remember(context){HardwareMidi(context)}
    var hardwareStatus by remember{mutableStateOf("No MIDI device connected")}
    val noteIndex=model.noteIndex
    val controlIndex=model.controlIndex
    var trackId by remember {mutableLongStateOf(model.tracks.firstOrNull{it.hasChannelEvents}?.id?:model.tracks.first().id)}
    var channel by remember {mutableIntStateOf(model.tracks.firstOrNull{it.id==trackId}?.channels()?.firstOrNull() ?:0)}
    val track=model.tracks.firstOrNull{it.id==trackId}?:model.tracks.first()
    val trackIndex=model.tracks.indexOf(track)
    val color = trackColor(trackIndex)
    val trackNotes=noteIndex.notesForTrack(track.id)
    var selection by remember {mutableStateOf<Set<Long>>(emptySet(),referentialEqualityPolicy())}
    var clipboard by remember{mutableStateOf(MidiClipboard.empty())}
    var arrangementLeft by remember{mutableLongStateOf(0)}
    var arrangementSpan by remember{mutableLongStateOf(model.ppq*32L)}
    val arrangementCache=remember{ArrangementCache()}
    var songView by remember{mutableStateOf(true)}
    val rollViewport=remember{mutableStateOf(RollViewport(0.0,model.ppq*16.0,74.0,24.0))}
    val savedRolls=remember{mutableMapOf<Long,RollViewport>()}
    val interaction=remember(trackId,songView){RollInteraction()}
    val playheadState=remember{mutableLongStateOf(0L)}
    var playhead by playheadState
    val slowTick=remember{mutableLongStateOf(0L)}
    var transportPending by remember{mutableStateOf(false)}
    val transportRequest=remember{longArrayOf(0)}
    val commands=remember{ArrayDeque<EditorCommand>()}
    val afterCommands=remember{mutableListOf<()->Unit>()}
    var editBusy by remember{mutableStateOf(false)}
    var canUndo by remember{mutableStateOf(editor.canUndo)}
    var canRedo by remember{mutableStateOf(editor.canRedo)}
    var takeCommitPending by remember{mutableStateOf(false)}
    val takeNotes=remember{mutableListOf<NewMidiNote>()}
    val takeControls=remember{mutableListOf<RecordedControl>()}
    val recordedPreview=remember{mutableStateListOf<NewMidiNote>()}
    var playing by remember{mutableStateOf(false)}
    var recording by remember{mutableStateOf(false)}
    var metronome by remember{mutableStateOf(false)}
    var ready by remember{mutableStateOf(engine.isReady)}
    var snapDiv by remember{mutableIntStateOf(4)}
    val grid=if(snapDiv==0)0L else (model.ppq.toLong()/snapDiv).coerceAtLeast(1)
    var selectTool by remember{mutableStateOf(false)}
    var keyboardOpen by remember{mutableStateOf(false)}
    var velocityOpen by remember{mutableStateOf(false)}
    var pianoShare by remember{mutableFloatStateOf(.22f)}
    var veloShare by remember{mutableFloatStateOf(.27f)}
    var sustainShare by remember{mutableFloatStateOf(.20f)}
    var sustainOpen by remember{mutableStateOf(false)}
    var follow by remember{mutableStateOf(false)}
    var ghost by remember{mutableStateOf(false)}
    var noteLengthDiv by remember{mutableIntStateOf(2)}
    var defaultVelocity by remember{mutableIntStateOf(100)}
    var fixedVelocity by remember{mutableStateOf(false)}
    var keyboardBase by remember{mutableIntStateOf(48)}
    var livePedalOverride by remember{mutableStateOf<Int?>(null)}
    var ccSelected by remember{mutableStateOf<CcPoint?>(null)}
    var sustainSelected by remember{mutableStateOf<SustainHold?>(null)}
    var dialog by remember{mutableStateOf<EditorDialog?>(null)}
    var contextTarget by remember{mutableStateOf<EditorContext?>(null)}
    var message by remember{mutableStateOf("")}
    val held=remember{mutableMapOf<Int,LiveNote>()}
    var recordOriginTick by remember{mutableLongStateOf(0L)}
    var recordOriginNs by remember{mutableLongStateOf(0L)}
    fun cursorTick()=playheadState.longValue
    fun setCursor(tick:Long){playheadState.longValue=tick;slowTick.longValue=tick}
    fun cancelPending(){transportRequest[0]++;transportPending=false}
    fun viewLeft()=if(songView)arrangementLeft else rollViewport.value.startTick
    fun viewSpan()=if(songView)arrangementSpan else rollViewport.value.span.roundToLong().coerceAtLeast(1)
    fun changeRoll(v:RollViewport){rollViewport.value=v.clamped(model.ppq,model.durationTicks)}
    fun changeArrangement(left:Long,span:Long){
        val extent=maxOf(model.ppq*4096L,(model.durationTicks.toDouble()+model.ppq*16.0).toLong())
        arrangementSpan=span.coerceIn((model.ppq/2L).coerceAtLeast(1),extent)
        arrangementLeft=left.coerceIn(0,(extent-arrangementSpan).coerceAtLeast(0))
    }

    fun publish(next:MidiProject,undo:Boolean,redo:Boolean){
        canUndo=undo;canRedo=redo
        if(next===model)return
        model=next
        if(model.tracks.none{it.id==trackId}){
            trackId=model.tracks.first().id
            channel=model.tracks.first().channels().firstOrNull()?:channel
        }
        notify(model)
    }
    fun afterEdits(action:()->Unit){
        if(editBusy)afterCommands.add(action) else action()
    }
    // One serialized edit worker owns MidiEditor mutations. Immutable snapshots and their
    // indexes are prepared off the UI thread; only the committed revision is published on main.
    fun update(after:(Boolean)->Unit={},action:()->Unit){
        if(transportPending){cancelPending();transport.pause()}
        if(playing&&!recording){
            setCursor(transport.positionTick);transport.pause();playing=false
        }
        commands.addLast(EditorCommand(action,after))
        if(editBusy)return
        editBusy=true
        scope.launch{
            while(commands.isNotEmpty()){
                val command=commands.removeFirst()
                val previousSelection=selection
                val result=withContext(Dispatchers.Default){
                    try{
                        command.action()
                        val next=editor.project
                        next.noteIndex.byId(-1L)
                        next.tracks.forEach{t->next.noteIndex.notesForTrack(t.id).firstOrNull()?.let{next.noteIndex.byId(it.onEventId)}}
                        next.controlIndex
                        next.durationTicks;next.tempoEvents();next.timeSignatureEvents();next.bpmAt(0L)
                        val remaining=if(previousSelection.any{next.noteIndex.byId(it)==null})
                            previousSelection.filterTo(linkedSetOf()){next.noteIndex.byId(it)!=null} else previousSelection
                        PreparedEdit(next,editor.canUndo,editor.canRedo,selection=remaining)
                    }catch(e:Exception){
                        if(e is CancellationException)throw e
                        PreparedEdit(editor.project,editor.canUndo,editor.canRedo,e.message?:"MIDI edit could not be completed")
                    }
                }
                if(result.error==null){
                    if(selection===previousSelection&&result.selection!=null)selection=result.selection
                    publish(result.project,result.undo,result.redo);command.after(true)
                }
                else{message=result.error;command.after(false)}
            }
            editBusy=false
            val waiting=afterCommands.toList();afterCommands.clear();waiting.forEach{it()}
        }
    }
    // Determine no-op per dequeued transaction, not relative to an older UI snapshot when
    // another command may already be in the worker queue.
    fun changed(done:(Boolean)->Unit,action:()->Unit){
        var changed=false
        update(after={ok->done(ok&&changed)}){val old=editor.project;action();changed=editor.project!==old}
    }
    fun clockTick():Long = if(recording) {
        // Preserve original performance timing, independent of visual grid and display polling.
        val elapsedUs=((System.nanoTime()-recordOriginNs).coerceAtLeast(0))/1000
        if(transport.isPlaying) transport.positionTick else model.tickAtMicros(model.microsAtTick(recordOriginTick)+elapsedUs)
    } else playhead
    fun applyChannel(ch:Int=channel) {
        val state=model.channelStateAt(ch,cursorTick())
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
            val saved=NewMidiNote(n.track,n.channel,n.key,n.tick,end,n.velocity)
            takeNotes.add(saved);recordedPreview.add(saved)
        }
    }
    fun releaseHeld(commit:Boolean=true,silenceBacking:Boolean=true) {
        held.keys.toList().forEach{noteUp(it,commit)}
        val overrideValue=livePedalOverride
        if(overrideValue!=null){
            // Restore the backing track's actual authored pedal during live navigation.
            val restore=if(silenceBacking)0 else model.channelStateAt(channel,cursorTick()).sustain
            engine.controlChange(channel,64,restore)
            if(recording && commit && overrideValue>=64)takeControls.add(RecordedControl(track.id,channel,clockTick(),64,0))
            livePedalOverride=null
        }
        if(silenceBacking)engine.allNotesOff()
    }
    fun commitTake(){
        if(takeCommitPending||(takeNotes.isEmpty()&&takeControls.isEmpty()))return
        val notes=takeNotes.toList();val controls=takeControls.toList()
        takeCommitPending=true
        update(after={ok->
            takeCommitPending=false
            if(ok){takeNotes.clear();takeControls.clear();recordedPreview.removeAll(notes.toSet())}
            else message="Recording not saved: $message. Use Stop to retry."
        }){editor.commitRecording(notes,controls)}
    }
    fun stop(reset:Boolean=false){
        cancelPending()
        val wasRecording=recording
        val at=if(wasRecording)clockTick()else if(playing)transport.positionTick else cursorTick()
        releaseHeld()
        if(reset)transport.stop()else transport.pause()
        recording=false;playing=false
        setCursor(if(reset)0L else at)
        if(reset){
            if(songView)changeArrangement(0,arrangementSpan)
            else changeRoll(rollViewport.value.copy(left=0.0))
        }
        if(wasRecording||takeNotes.isNotEmpty()||takeControls.isNotEmpty())commitTake()
    }
    fun seek(tick:Long){
        if(recording)stop()
        val target=tick.coerceAtLeast(0L)
        releaseHeld(silenceBacking=!playing)
        livePedalOverride=null;setCursor(target)
        val request=++transportRequest[0];transportPending=true
        scope.launch {
            val ok=withContext(Dispatchers.Default){transport.seek(target)}
            if(request==transportRequest[0]){
                transportPending=false;playing=transport.isPlaying
                if(!ok)message=transport.lastError?:"Seek failed."
            }
        }
    }
    fun selectTrack(id:Long){
        if(id==trackId)return
        if(recording)stop()
        releaseHeld(silenceBacking=!playing)
        if(!songView)savedRolls[trackId]=rollViewport.value
        val newTrack=model.tracks.firstOrNull{it.id==id}?:return
        trackId=id
        val channels=newTrack.channels()
        if(channel !in channels&&channels.isNotEmpty())channel=channels.first()
        selection=emptySet();ccSelected=null;sustainSelected=null
    }
    fun openRoll(id:Long,atTick:Long?=null,preserveSelection:Boolean=false){
        if(recording)return
        val previousSelection=selection
        if(!songView)savedRolls[trackId]=rollViewport.value
        val previous=savedRolls[id]
        selectTrack(id)
        songView=false;contextTarget=null;selectTool=false
        selection=if(preserveSelection)previousSelection.filterTo(linkedSetOf()){model.noteIndex.byId(it)?.trackId==id}else emptySet()
        val focus=atTick?:previous?.startTick?:arrangementLeft
        if(previous!=null){
            changeRoll(previous.copy(left=if(atTick!=null)(focus-previous.span*.12).coerceAtLeast(0.0)else previous.left))
        }else{
            val start=(focus-model.ppq*1L).coerceAtLeast(0)
            val span=model.ppq*16.0
            val sample=model.noteIndex.preview(id,start,(start+span).toLong(),maxItems=256)
            val first=model.noteIndex.notesForTrack(id).firstOrNull()
            val low=sample.minOfOrNull{it.key}?:first?.key?:48
            val high=sample.maxOfOrNull{it.key}?:first?.key?:72
            val pitches=(high-low+5).toDouble().coerceIn(16.0,48.0)
            changeRoll(RollViewport(start.toDouble(),span,(high+2).toDouble(),pitches))
        }
    }
    fun backWorkspace(){
        contextTarget=null
        if(!songView){
            if(recording)stop()else releaseHeld(silenceBacking=!playing)
            savedRolls[trackId]=rollViewport.value
            songView=true;selection=emptySet();selectTool=false;follow=false
        }else{stop();afterEdits(onHome)}
    }
    fun zoomTime(direction:Int){
        contextTarget=null
        val factor=if(direction<0)1.55 else 1/1.55
        if(songView){
            val center=arrangementLeft+arrangementSpan*.5
            val span=(arrangementSpan/factor).roundToLong().coerceAtLeast(1)
            changeArrangement((center-span*.5).roundToLong(),span)
        }else changeRoll(rollViewport.value.transform(.5,.5,.5,.5,factor,1.0,model.ppq,model.durationTicks))
    }
    fun openLane(next:Lane){
        if(songView)openRoll(track.id)
        when(next){
            Lane.VELOCITY->velocityOpen=!velocityOpen
            Lane.SUSTAIN->{
                if(recording)return
                
                sustainOpen=!sustainOpen;sustainSelected=null
            }
            Lane.KEYS->{
                if(keyboardOpen&&recording)return
                if(keyboardOpen)releaseHeld(silenceBacking=!playing)
                keyboardOpen=!keyboardOpen
                
            }
            Lane.NONE->Unit
        }
        contextTarget=null
    }
    fun startPlay(){
        if(!ready){message="Load a SoundFont before playback.";return}
        if(transportPending)return
        if(editBusy){message="Finishing edits…";return}
        releaseHeld()
        val request=++transportRequest[0];val snapshot=model;val tick=cursorTick()
        transportPending=true
        scope.launch{
            val ok=withContext(Dispatchers.Default){transport.play(snapshot,tick)}
            if(request==transportRequest[0]){
                transportPending=false;playing=ok&&transport.isPlaying
                if(!playing)message=transport.lastError?:"No playable notes from this position."
            }
        }
    }
    fun startRecord(){
        if(!ready){message="Load a SoundFont before recording.";return}
        if(transportPending||editBusy){message="Finishing edits…";return}
        stop()
        if(takeNotes.isNotEmpty()||takeControls.isNotEmpty()){message="Save the previous recording first.";return}
        if(songView)openRoll(track.id,cursorTick())
        keyboardOpen=true;contextTarget=null
        val request=++transportRequest[0];val snapshot=model;val start=cursorTick()
        transportPending=true
        scope.launch{
            val ok=withContext(Dispatchers.Default){transport.play(snapshot,start,minimumEndTick=start+snapshot.ppq*4096L)}
            if(request==transportRequest[0]){
                transportPending=false
                if(!ok||!transport.isPlaying){message=transport.lastError?:"Unable to start recording.";return@launch}
                recordOriginTick=start;recordOriginNs=System.nanoTime();recording=true;playing=true
                applyChannel()
            }
        }
    }
    fun preview(key:Int,vel:Int=defaultVelocity,ch:Int=channel) {
        if(!ready){message="Load a SoundFont to hear notes.";return}
        if(held.containsKey(key))return
        noteDownChannel(key,vel,ch)
        val audition=held[key]
        scope.launch{delay(240);if(audition!=null && held[key]===audition)noteUp(key)}
    }
    fun addNote(key:Int,tick:Long){
        val id=track.id;val ch=channel;val velocity=defaultVelocity
        val end=tick+(model.ppq/noteLengthDiv).toLong().coerceAtLeast(1)
        val pending=NewMidiNote(id,ch,key,tick,end,velocity)
        recordedPreview.add(pending)
        update(after={recordedPreview.remove(pending)}){editor.insertNote(id,ch,key,tick,end,velocity)}
        preview(key)
    }
    fun copySelected(){
        if(selection.isEmpty()){message="Select notes to copy.";return}
        val snapshot=model;val ids=selection
        contextTarget=null
        scope.launch{
            val result=withContext(Dispatchers.Default){runCatching{MidiClipboard.capture(snapshot,ids)}}
            result.onSuccess{clip->clipboard=clip;if(!clip.isEmpty)message="${clip.size} notes copied. Hold a destination to paste."}
                .onFailure{message=it.message?:"Copy failed."}
        }
    }
    fun pasteAt(id:Long,tick:Long,key:Int?=null){
        val clip=clipboard
        if(clip.isEmpty)return
        val safeKey=key?.coerceIn(clip.originKey-clip.minKey,127-(clip.maxKey-clip.originKey))
        var inserted=emptyList<MidiNote>()
        update(after={ok->if(ok){selection=inserted.map{it.onEventId}.toSet();message="Pasted ${inserted.size} notes."}}){
            inserted=editor.pasteFrame(clip,id,tick,safeKey)
        }
        contextTarget=null
    }
    fun snapSelected(){
        if(grid==0L){dialog=EditorDialog.SNAP;return}
        val ids=selection;val step=grid
        update{editor.snapFrame(ids,step)};contextTarget=null
    }
    fun deleteSelected(){
        val ids=selection
        update(after={ok->if(ok)selection=selection-ids}){editor.deleteFrame(ids)}
        contextTarget=null
    }
    fun ccEdit(p:CcPoint?,tick:Long,v:Int){
        val id=track.id;val ch=channel
        update(after={ok->if(ok&&!playing&&channel==ch)engine.controlChange(ch,64,v)}){
            if(p==null)editor.setChannelControl(id,ch,tick,64,v)
            else editor.moveControlPoint(p.trackId,p.id,tick,v)
        }
        ccSelected=null;sustainSelected=null
    }
    fun deleteCc(p:CcPoint){update{editor.deleteControlPoint(p.trackId,p.id)};ccSelected=null;sustainSelected=null}
    fun addSustain(start:Long,end:Long,done:(Boolean)->Unit){
        if(recording){done(false);return}
        val id=track.id;val ch=channel
        changed(done){editor.insertSustainSpan(id,ch,start,end)}
        sustainSelected=null
    }
    fun editSustain(hold:SustainHold,start:Long,end:Long,done:(Boolean)->Unit){
        if(recording){done(false);return}
        changed(done){editor.moveSustainHold(hold,start,end)}
        sustainSelected=null
    }
    fun deleteSustain(){
        val hold=sustainSelected?:return
        update(after={ok->if(ok)sustainSelected=null}){editor.deleteSustainHold(hold)}
    }
    fun togglePedal() {
        val effective=livePedalOverride?:model.channelStateAt(channel,clockTick()).sustain
        val value=if(effective>=64)0 else 127
        livePedalOverride=value
        engine.controlChange(channel,64,value)
        if(recording)takeControls.add(RecordedControl(track.id,channel,clockTick(),64,value))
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
                    if(recording)takeControls.add(RecordedControl(track.id,channel,clockTick(),64,d2))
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
    val latestFollow by rememberUpdatedState(follow)
    LaunchedEffect(engine){
        while(isActive){
            val available=engine.isReady
            if(ready!=available)ready=available
            delay(if(available)700 else 180)
        }
    }
    LaunchedEffect(transport,playing,recording){
        if(!playing&&!recording)return@LaunchedEffect
        var lastText=0L
        while(isActive&&transport.isPlaying){
            val now=withFrameNanos{it}
            if(transportPending)continue // Old transport position is not a valid post-seek result.
            val tick=transport.positionTick
            if(playheadState.longValue!=tick)playheadState.longValue=tick
            if(now-lastText>=250_000_000L){slowTick.longValue=tick;lastText=now}
            // Following is opt-in; never jump the viewport during ordinary pan/zoom/edit.
            if(latestFollow&&!recording&&tick>=viewLeft()+viewSpan()*9/10){
                if(songView)changeArrangement((tick-viewSpan()/6).coerceAtLeast(0),arrangementSpan)
                else changeRoll(rollViewport.value.copy(left=(tick-viewSpan()/6).coerceAtLeast(0).toDouble()))
            }
        }
        if(recording){currentStop(false);message="Recording ended."}
        else if(playing){setCursor(transport.positionTick);playing=false}
    }
    val keyboardLift by rememberUpdatedState({openLane(Lane.KEYS)})
    BackHandler {if(contextTarget!=null)contextTarget=null else backWorkspace()}
    BoxWithConstraints(Modifier.fillMaxSize().background(SurfaceDark)) {
    val density=LocalDensity.current
    val endInsets=with(density){controlInsets.getBottom(density).toDp()+controlInsets.getTop(density).toDp()}
    val paneRange=(maxHeight-endInsets-40.dp-18.dp-(if(!velocityOpen)18.dp else 0.dp)).value.coerceAtLeast(1f)
    val heights=allocatePanes(paneRange,if(keyboardOpen)pianoShare else 0f,if(velocityOpen)veloShare else 0f,if(sustainOpen)sustainShare else 0f)
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Bottom))){
        // A dedicated grip above the roll ruler; it cannot compete with bar labels.
        if(!songView)DirectionGrip(
            modifier=Modifier.fillMaxWidth().background(Panel)
                .windowInsetsPadding(controlInsets.only(WindowInsetsSides.Horizontal+WindowInsetsSides.Top)).height(18.dp),
            description="Swipe down to close piano roll",direction=1,label=null,onActivate=::backWorkspace
        )
        Box(Modifier.weight(1f).fillMaxWidth()){
            Column(Modifier.fillMaxSize()){
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()){
                    if(songView){
                        ArrangementScreen(
                            model=model,cache=arrangementCache,trackId=track.id,selected=selection,leftTick=arrangementLeft,visibleTicks=arrangementSpan,
                            playhead=0L,selectionMode=selectTool,
                            onSelectTrack={id->selectTrack(id);contextTarget=null},
                            onOpenTrack={id->openRoll(id)},onOpenTrackAt={id,tick->openRoll(id,tick)},
                            onSelectNotes={selection=it},
                            onContext={target->
                                if(trackId!=target.trackId)selectTrack(target.trackId)
                                selection=target.selection;contextTarget=EditorContext(target.trackId,target.tick,null,target.targetX,target.targetY)
                            },
                            onSeek={tick->contextTarget=null;if(!recording)seek(tick)},
                            onPan={delta->contextTarget=null;follow=false;changeArrangement(arrangementLeft+delta,arrangementSpan)},
                            onZoom={follow=false;zoomTime(it)},onAddTrack={dialog=EditorDialog.NEW_TRACK},
                            canPaste=!clipboard.isEmpty,modifier=Modifier.fillMaxSize(),
                            onViewportChange={l,v->contextTarget=null;follow=false;changeArrangement(l,v)},
                            playheadProvider={playheadState.longValue}
                        )
                    }else{
                        PianoRollCanvas(
                            modifier=Modifier.fillMaxSize(),index=noteIndex,trackId=track.id,ghost=ghost,selected=selection,color=color,
                            viewport=rollViewport,ppq=model.ppq,duration=model.durationTicks,grid=grid,
                            playheadProvider={playheadState.longValue},selectTool=selectTool,editable=!recording,interaction=interaction,
                            onSeek={tick->contextTarget=null;if(!recording)seek(tick)},
                            onAdd={k,t->contextTarget=null;selection=emptySet();if(!recording)addNote(k,t)},
                            onSelect={selection=it;contextTarget=null},
                            onTransform={ids,dt,dk,resize,done->contextTarget=null
                                if(!recording)changed(done){editor.transformFrame(ids,dt,dk,resize)}else done(false)},
                            onManipulate={contextTarget=null;follow=false},
                            onHold={tick,key,x,y->contextTarget=EditorContext(track.id,tick,key,x,y)},
                            onPreview={contextTarget=null;preview(it)},
                            onViewportChanged={contextTarget=null;follow=false;savedRolls[track.id]=rollViewport.value},
                            meters=remember(noteIndex){buildMeters(model)},
                            recordedPreview={recordedPreview}
                        )
                    }
                    contextTarget?.let{target->
                        val items=buildList{
                            if(selection.isNotEmpty()){
                                add(MenuAction("Copy",enabled=!recording){copySelected()})
                                if(!songView)add(MenuAction("Length",enabled=!recording){contextTarget=null;dialog=EditorDialog.LENGTH})
                                add(MenuAction("Delete",enabled=!recording){deleteSelected()})
                                add(MenuAction("Snap",enabled=!recording){snapSelected()})
                            }
                            if(!clipboard.isEmpty)add(MenuAction("Paste",enabled=!recording){pasteAt(target.trackId,target.tick,target.key)})
                            if(songView){
                                add(MenuAction("Edit",enabled=!recording){openRoll(target.trackId,target.tick,preserveSelection=true)})
                                add(MenuAction("More",enabled=!recording){contextTarget=null;dialog=EditorDialog.TRACK_MENU})
                            }else{
                                if(selection.isEmpty()&&target.key!=null)add(MenuAction("Add note",enabled=!recording){addNote(target.key,target.tick);contextTarget=null})
                                if(selection.isNotEmpty())add(MenuAction("Edit",enabled=!recording){contextTarget=null;dialog=EditorDialog.NOTES})
                                add(MenuAction("More"){contextTarget=null;dialog=EditorDialog.TOOLS_MENU})
                            }
                        }
                        ContextStrip(target.x,target.y,items,Modifier.fillMaxSize())
                    }
                }
                if(!songView && sustainOpen){
                    Box(Modifier.fillMaxWidth().height(heights.sustain.dp)){
                        SustainCanvas(Modifier.fillMaxSize(),controlIndex,channel,color,rollViewport,
                            model.ppq,grid,{interaction.scrub.value?:playheadState.longValue},sustainSelected,!recording,
                            onAdd=::addSustain,onSelect={sustainSelected=it},onEdit=::editSustain)
                        PaneGrip("CC64","Sustain options",Modifier.align(Alignment.CenterStart).windowInsetsPadding(controlInsets.only(WindowInsetsSides.Start)).width(48.dp).fillMaxHeight(),
                            paneRange,{sustainShare=(sustainShare+it).coerceIn(.10f,.62f)},{dialog=EditorDialog.CC_MENU})
                        HorizontalDivider(Modifier.align(Alignment.TopCenter),color=Line)
                    }
                }
                if(!songView&&velocityOpen){
                    Box(Modifier.fillMaxWidth().height(heights.velocity.dp)){
                        VelocityCanvas(Modifier.fillMaxSize(),noteIndex,track.id,selection,color,rollViewport,
                            model.ppq,{interaction.scrub.value?:playheadState.longValue},interaction,!recording,onEdit={ids,v,done->if(!recording){changed(done){
                                editor.editNotes(ids.mapNotNull(editor.project.noteIndex::byId)){it.copy(velocity=v)}
                            }}else done(false)},onSelect={selection=it})
                        PaneGrip("Vel","Velocity options",Modifier.align(Alignment.CenterStart).windowInsetsPadding(controlInsets.only(WindowInsetsSides.Start)).width(48.dp).fillMaxHeight(),
                            paneRange,{veloShare=(veloShare+it).coerceIn(.10f,.62f)},{dialog=EditorDialog.VELOCITY_MENU})
                        HorizontalDivider(Modifier.align(Alignment.TopCenter),color=Line)
                    }
                }else if(!songView){
                    DirectionGrip(
                        modifier=Modifier.fillMaxWidth().background(Panel).windowInsetsPadding(controlInsets.only(WindowInsetsSides.Horizontal)).height(18.dp),
                        description="Swipe up to show velocity lane",direction=-1,label="Velocity",onActivate={velocityOpen=true;contextTarget=null}
                    )
                }
            }
            if(message.isNotBlank()){
                LaunchedEffect(message){delay(2400);message=""}
                Text(message,Modifier.align(Alignment.BottomCenter).padding(6.dp)
                    .background(Color(0xFF1C1C1E),RoundedCornerShape(6.dp)).padding(horizontal=10.dp,vertical=5.dp)
                    .semantics{liveRegion=LiveRegionMode.Polite},color=Color.White,fontSize=12.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
            }
        }
        // 30dp visible chrome; 40dp inner interaction strip with 48dp horizontal targets.
        // The title/handle lifts only the piano. The velocity grip is a separate touch region.
        Box(Modifier.fillMaxWidth().background(SurfaceDark)
            .height(40.dp)){
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(30.dp).background(Panel))
            Row(Modifier.fillMaxSize().windowInsetsPadding(controlInsets.only(WindowInsetsSides.Horizontal)),verticalAlignment=Alignment.CenterVertically){
                TransportAction(TransportIcon.BACK,if(songView)"Back to projects" else "Back to arrangement",onClick=::backWorkspace)
                Box(Modifier.weight(1f).fillMaxHeight().liftGesture(-1,"Swipe up to show piano keyboard"){keyboardLift()}.padding(horizontal=4.dp),
                    contentAlignment=Alignment.CenterStart){
                    Column{
                        Box(Modifier.width(26.dp).height(2.dp).background(TextMuted,RoundedCornerShape(1.dp)))
                        Spacer(Modifier.height(2.dp))
                        Text(if(transportPending)"Preparing…" else if(editBusy)"Saving…" else if(recording)"Recording" else if(songView)model.name else track.name.ifBlank{"Track ${trackIndex+1}"},
                            fontSize=12.sp,color=Color.White,fontWeight=FontWeight.Medium,maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                }
                TransportAction(if(playing&&!recording)TransportIcon.PAUSE else TransportIcon.PLAY,
                    if(playing&&!recording)"Pause playback" else "Play project",active=playing&&!recording,enabled=!recording&&!transportPending&&!editBusy,
                    onClick={if(playing)stop()else startPlay()})
                TransportAction(TransportIcon.STOP,"Stop and rewind",onClick={stop(true)})
                TransportAction(TransportIcon.RECORD,if(recording)"Stop live recording" else "Live record MIDI",active=recording,enabled=!transportPending&&!editBusy,onClick={if(recording)stop()else startRecord()})
                TempoChip(model,slowTick,enabled=!recording,onClick={dialog=EditorDialog.TEMPO})
                TransportAction(TransportIcon.TOOLS,"Editing tools",active=selectTool||(!songView&&(keyboardOpen||velocityOpen||sustainOpen)),onClick={contextTarget=null;dialog=EditorDialog.TOOLS_MENU})
                TransportAction(TransportIcon.MORE,"Project menu",onClick={contextTarget=null;dialog=EditorDialog.PROJECT_MENU})
            }
        }
        if(!songView&&keyboardOpen){
            Row(Modifier.fillMaxWidth().height(heights.piano.dp).background(SurfaceDark)
                .windowInsetsPadding(controlInsets.only(WindowInsetsSides.Horizontal))){
                PaneGrip(midiKeyName(keyboardBase),"Keyboard options",Modifier.width(48.dp).fillMaxHeight(),paneRange,
                    {pianoShare=(pianoShare+it).coerceIn(.10f,.62f)},{dialog=EditorDialog.KEYBOARD_MENU})
                KeyboardPad(Modifier.weight(1f).fillMaxHeight(),keyboardBase,if(fixedVelocity)defaultVelocity else null,
                    ::noteDown,{noteUp(it)},activeColor=color)
            }
        }
    }
    }

    val dialogTick=if(dialog!=null)remember(dialog){cursorTick()}else 0L
    val channelState=if(dialog!=null)remember(controlIndex,channel,dialogTick){controlIndex.stateAt(channel,dialogTick)}else null
    when(dialog){
        EditorDialog.PROJECT_MENU -> ActionMenu("Project",listOf(
            MenuAction("Undo",enabled=canUndo&&!recording){update{editor.undo()};dialog=null},
            MenuAction("Redo",enabled=canRedo&&!recording){update{editor.redo()};dialog=null},
            MenuAction("Export MIDI","Save a .mid file"){stop();dialog=null;afterEdits(onExport)},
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
                if(!songView)add(MenuAction("Set note length",enabled=!recording){dialog=EditorDialog.LENGTH})
                add(MenuAction("Snap selection",enabled=!recording){snapSelected();if(dialog!=EditorDialog.SNAP)dialog=null})
                add(MenuAction("Delete selection",enabled=!recording){deleteSelected();dialog=null})
            }
            if(!clipboard.isEmpty)add(MenuAction("Paste at cursor",enabled=!recording){pasteAt(track.id,cursorTick());dialog=null})
            if(songView) {
                add(MenuAction("Tracks","Open or configure a track"){dialog=EditorDialog.TRACK_LIST})
                add(MenuAction("Add track",enabled=!recording){dialog=EditorDialog.NEW_TRACK})
            } else {
                add(MenuAction("Edit notes","Exact note values",enabled=!recording){dialog=EditorDialog.NOTES})
                add(MenuAction(if(velocityOpen)"Hide velocity" else "Velocity",enabled=!recording){openLane(Lane.VELOCITY);dialog=null})
                add(MenuAction(if(sustainOpen)"Hide sustain" else "Sustain",enabled=!recording){openLane(Lane.SUSTAIN);dialog=null})
                add(MenuAction(if(keyboardOpen)"Hide keyboard" else "Keyboard",enabled=!recording){openLane(Lane.KEYS);dialog=null})
            }
            add(MenuAction("Grid","Snap and note length",enabled=!recording){dialog=EditorDialog.SNAP})
            add(MenuAction("View","Zoom, position and navigation"){dialog=EditorDialog.VIEW_MENU})
        },{dialog=null})
        EditorDialog.TRACK_LIST -> ActionMenu("Tracks",model.tracks.map{t->MenuAction(t.name.ifBlank{"Track ${model.tracks.indexOf(t)+1}"},"Open piano roll"){openRoll(t.id);dialog=null}}, {dialog=null})
        EditorDialog.TRACK_MENU -> ActionMenu(track.name.ifBlank{"Track ${trackIndex+1}"},listOf(
            MenuAction("Edit track","Open piano roll"){openRoll(track.id);dialog=null},
            MenuAction("Track properties","Rename, move or remove"){dialog=EditorDialog.TRACK},
            MenuAction("MIDI channel","Channel ${channel+1}"){dialog=EditorDialog.CHANNEL},
            MenuAction("Instrument",gmInstruments[channelState!!.program]){dialog=EditorDialog.PROGRAM},
            MenuAction("Volume","CC7 · ${channelState!!.volume}"){dialog=EditorDialog.VOLUME},
            MenuAction("Pan","CC10 · ${channelState!!.pan}"){dialog=EditorDialog.PAN}
        ),{dialog=null})
        EditorDialog.VIEW_MENU -> ActionMenu("View",buildList{
            add(MenuAction("Zoom in"){zoomTime(-1);dialog=null})
            add(MenuAction("Zoom out"){zoomTime(1);dialog=null})
            add(MenuAction("Move timeline left"){if(songView)changeArrangement(arrangementLeft-arrangementSpan/2,arrangementSpan)else changeRoll(rollViewport.value.copy(left=rollViewport.value.left-rollViewport.value.span/2));dialog=null})
            add(MenuAction("Move timeline right"){if(songView)changeArrangement(arrangementLeft+arrangementSpan/2,arrangementSpan)else changeRoll(rollViewport.value.copy(left=rollViewport.value.left+rollViewport.value.span/2));dialog=null})
            if(!songView){
                add(MenuAction("Higher notes"){changeRoll(rollViewport.value.copy(top=rollViewport.value.top+12));dialog=null})
                add(MenuAction("Lower notes"){changeRoll(rollViewport.value.copy(top=rollViewport.value.top-12));dialog=null})
                add(MenuAction("Larger keys"){changeRoll(rollViewport.value.transform(.5,.5,.5,.5,1.0,1.45,model.ppq,model.durationTicks));dialog=null})
                add(MenuAction("Smaller keys"){changeRoll(rollViewport.value.transform(.5,.5,.5,.5,1.0,1/1.45,model.ppq,model.durationTicks));dialog=null})
                add(MenuAction(if(ghost)"Hide other tracks" else "Show other tracks"){ghost=!ghost;dialog=null})
            }
            add(MenuAction("Go to playhead"){val t=(cursorTick()-viewSpan()/3).coerceAtLeast(0);if(songView)changeArrangement(t,arrangementSpan)else changeRoll(rollViewport.value.copy(left=t.toDouble()));dialog=null})
            add(MenuAction(if(follow)"Stop following playhead" else "Follow playhead"){follow=!follow;dialog=null})
            add(MenuAction("Seek to tick",enabled=!recording){dialog=EditorDialog.SEEK})
        },{dialog=null})
        EditorDialog.KEYBOARD_MENU -> ActionMenu("Keyboard",listOf(
            MenuAction("Lower octave",enabled=keyboardBase>=12){releaseHeld(silenceBacking=!playing);keyboardBase-=12;dialog=null},
            MenuAction("Higher octave",enabled=keyboardBase<=96){releaseHeld(silenceBacking=!playing);keyboardBase+=12;dialog=null},
            MenuAction("Toggle sustain pedal"){togglePedal();dialog=null},
            MenuAction("Hide piano keyboard",enabled=!recording){openLane(Lane.KEYS);dialog=null},
            MenuAction("Touch velocity","Fixed or position based"){dialog=EditorDialog.RECORD_VELOCITY},
            MenuAction("Play note","Accessible note input"){dialog=EditorDialog.PLAY_NOTE},
            MenuAction("MIDI input","Connect hardware",enabled=!recording){dialog=EditorDialog.MIDI_INPUT}
        ),{dialog=null})
        EditorDialog.VELOCITY_MENU -> ActionMenu("Velocity",listOf(
            MenuAction("Exact velocity values"){dialog=EditorDialog.NOTES},
            MenuAction("Hide velocity lane"){velocityOpen=false;dialog=null}
        ),{dialog=null})
        EditorDialog.CC_MENU -> ActionMenu("Sustain",listOf(
            MenuAction("Hide sustain track"){sustainOpen=false;sustainSelected=null;dialog=null},
            MenuAction("Edit CC64 values"){dialog=EditorDialog.CC_LIST},
            MenuAction("Pedal on at cursor",enabled=!recording){ccEdit(null,cursorTick(),127);dialog=null},
            MenuAction("Pedal off at cursor",enabled=!recording){ccEdit(null,cursorTick(),0);dialog=null},
            MenuAction("Delete selected hold",enabled=sustainSelected!=null&&!recording){deleteSustain();dialog=null}
        ),{dialog=null})

        EditorDialog.RENAME -> TextDialog("Project name",model.name,"Save",{dialog=null}){value->
            update{editor.renameProject(value)};dialog=null
        }
        EditorDialog.TEMPO -> TempoDialog(model.bpmAt(dialogTick),dialogTick,{dialog=null}){bpm,tick->
            if(recording||playing)stop()
            val tempoTrack=model.tempoEvents().lastOrNull{it.tick==tick}?.trackId?:model.tracks.first().id
            update{editor.setTempo(tempoTrack,tick,bpm)};dialog=null
        }
        EditorDialog.NEW_TRACK -> {
            val used=remember(noteIndex){model.tracks.asSequence().filter{it.hasChannelEvents}.flatMap{it.channelNumbers.asSequence()}.toSet()}
            val free=(0..15).firstOrNull{it!=9 && it !in used}?:channel
            NewTrackDialog("Track ${model.tracks.size+1}",free,used,{dialog=null}){name,ch->
                var created=-1L
                update(after={ok->if(ok){selectTrack(created);channel=ch;selection=emptySet();ccSelected=null}}){created=editor.addTrack(name,ch)}
                dialog=null
            }
        }
        EditorDialog.TRACK -> TrackDialog(track.name,trackIndex,model.tracks.size,{dialog=null},
            onRename={name->update{editor.renameTrack(track.id,name)};dialog=null},
            onMove={index-> update{editor.moveTrack(track.id,index)}},
            onDelete={val id=track.id;update(after={ok->if(ok)selectTrack(model.tracks.first().id)}){editor.deleteTrack(id)};dialog=null})
        EditorDialog.CHANNEL -> ChannelDialog(channel,track.channels(),{dialog=null}){c,remap->
            if(recording)stop()
            releaseHeld(silenceBacking=!playing)
            val id=track.id;val old=channel
            if(remap)update(after={ok->if(ok&&trackId==id){channel=c;ccSelected=null}}){editor.setTrackChannel(id,old,c)}
            else{channel=c;ccSelected=null}
            dialog=null
        }
        EditorDialog.PROGRAM -> ProgramDialog(channel,channelState!!.program,channelState!!.bankMsb,channelState!!.bankLsb,dialogTick,{dialog=null}) {program,msb,lsb,tick->
            if(playing)stop()
            val id=track.id;val ch=channel
            update(after={ok->if(ok){
                if(!engine.setInstrument(ch,msb*128+lsb,program))message="Instrument saved; check SoundFont availability."
                else if(ready&&ch!=9&&!engine.hasPreset(msb*128+lsb,program))message="This SoundFont may not contain that preset."
            }}){editor.setChannelProgram(id,ch,tick,program,msb,lsb)}
            dialog=null
        }
        EditorDialog.VOLUME,EditorDialog.PAN -> {
            val volume=dialog==EditorDialog.VOLUME
            val cc=if(volume)7 else 10
            ChannelValueDialog(if(volume)"Channel ${channel+1} volume • CC7" else "Channel ${channel+1} pan • CC10",
                if(volume)channelState!!.volume else channelState!!.pan,dialogTick,{dialog=null}) {value,tick->
                val id=track.id;val ch=channel
                update(after={ok->if(ok)engine.controlChange(ch,cc,value)}){editor.setChannelControl(id,ch,tick,cc,value)}
                dialog=null
            }
        }
        EditorDialog.LENGTH -> {
            val ids=selection;val first=ids.firstOrNull()?.let(noteIndex::byId)
            LengthDialog(first?.let{(it.endTick-it.startTick).coerceAtLeast(1)}?:1,ids.size,{dialog=null}){ticks->
                if(!recording&&ids.isNotEmpty())update{editor.setFrameLength(ids,ticks)}
                dialog=null
            }
        }
        EditorDialog.SNAP -> SnapDialog(snapDiv,noteLengthDiv,{dialog=null}){div,length->snapDiv=div;noteLengthDiv=length;dialog=null}
        EditorDialog.SELECT_LIST -> SelectNotesDialog(if(songView)model.notes() else trackNotes,selection,{dialog=null}){ids->selection=ids;dialog=null}
        EditorDialog.SEEK -> SeekDialog(dialogTick,{dialog=null}){tick->seek(tick);val l=(tick-viewSpan()/3).coerceAtLeast(0);if(songView)changeArrangement(l,arrangementSpan)else changeRoll(rollViewport.value.copy(left=l.toDouble()));dialog=null}
        EditorDialog.NOTES -> NotesDialog(trackNotes,selection.asSequence().mapNotNull(noteIndex::byId).firstOrNull{it.trackId==track.id},channel,dialogTick,defaultVelocity,model.ppq,{dialog=null},
            onSelect={n->selection=setOf(n.onEventId);val v=rollViewport.value;changeRoll(v.copy(left=(n.startTick-v.span/4).coerceAtLeast(0.0),top=n.key+v.pitches/2))},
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
        EditorDialog.CC_LIST -> {
            val points by produceState<List<CcPoint>>(emptyList(),controlIndex,channel){value=withContext(Dispatchers.Default){controlIndex.query(channel,64,0,model.durationTicks).map{entry->
                val m=entry.event.message as MidiMessage.Channel
                CcPoint(entry.trackId,entry.event.id,entry.event.tick,m.data2)
            }}}
            CcDialog(points,ccSelected,dialogTick,channel,{dialog=null},onSave={p,t,v->if(!recording)ccEdit(p,t,v)},onDelete={p->if(!recording)deleteCc(p)})
        }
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
    Box(Modifier.width(48.dp).height(40.dp)
        .semantics{contentDescription=description;if(active)stateDescription="Active"}
        .clickable(enabled=enabled,role=Role.Button,onClick=onClick),contentAlignment=Alignment.Center){
        if(active)Box(Modifier.size(30.dp).background(Color(0xFF28282A),RoundedCornerShape(6.dp)))
        Canvas(Modifier.size(20.dp)){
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

/** Directional grip is separate from timeline gestures and icon hit boxes. Tap is an accessible
 * equivalent; swiping in the intended direction activates once at release. */
private fun Modifier.liftGesture(direction:Int,description:String,onActivate:()->Unit):Modifier =
    semantics{contentDescription=description;role=Role.Button;onClick(label=description){onActivate();true}}
        .pointerInput(direction,description){
            awaitEachGesture{
                val down=awaitFirstDown(requireUnconsumed=false)
                var current=down;var dy=0f;var accepted=false
                while(current.pressed){
                    current=awaitPointerEvent().changes.firstOrNull{it.id==down.id}?:break
                    dy=current.position.y-down.position.y
                    if(dy*direction>viewConfiguration.touchSlop){accepted=true;current.consume()}
                }
                if(accepted&&dy*direction>viewConfiguration.touchSlop*1.25f ||
                    !accepted&&abs(dy)<=viewConfiguration.touchSlop)onActivate()
            }
        }

@Composable
private fun DirectionGrip(modifier:Modifier,description:String,direction:Int,label:String?,onActivate:()->Unit){
    val latest by rememberUpdatedState(onActivate)
    Box(modifier.liftGesture(direction,description){latest()},contentAlignment=Alignment.Center){
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)){
            Box(Modifier.width(28.dp).height(2.dp).background(TextMuted,RoundedCornerShape(1.dp)))
            if(label!=null)Text(label,fontSize=10.sp,color=TextMuted)
        }
    }
}
@Composable
private fun CompactLaneHeader(title:String,insets:WindowInsets,content:@Composable RowScope.()->Unit){
    Row(Modifier.fillMaxWidth().background(Panel).windowInsetsPadding(insets.only(WindowInsetsSides.Horizontal)).height(26.dp),
        verticalAlignment=Alignment.CenterVertically){
        Text(title,Modifier.padding(start=9.dp).weight(1f),fontSize=11.sp,color=Color.White,fontWeight=FontWeight.Medium)
        content()
    }
}
@Composable
private fun LaneAction(text:String,description:String,enabled:Boolean=true,active:Boolean=false,onClick:()->Unit){
    Box(Modifier.widthIn(min=44.dp).height(26.dp)
        .semantics{contentDescription=description;if(active)stateDescription="Active"}
        .clickable(enabled=enabled,role=Role.Button,onClick=onClick).padding(horizontal=7.dp),
        contentAlignment=Alignment.Center){
        if(active)Box(Modifier.matchParentSize().background(Color(0xFF2B2B2B),RoundedCornerShape(4.dp)))
        Text(text,fontSize=11.sp,color=if(enabled)Color.White else TextMuted.copy(alpha=.4f))
    }
}
@Composable
private fun PedalChip(index:MidiControlIndex,channel:Int,slowTick:LongState,overrideValue:Int?,onClick:()->Unit){
    val tick=slowTick.longValue
    val active=(overrideValue?:index.valueAt(channel,64,tick))>=64
    LaneAction("Pedal","Toggle sustain pedal",active=active,onClick=onClick)
}
@Composable
private fun TempoChip(model:MidiProject,slowTick:LongState,enabled:Boolean,onClick:()->Unit){
    val tick=slowTick.longValue
    val bpm=model.bpmAt(tick).roundToInt()
    Box(Modifier.width(60.dp).height(40.dp).semantics{contentDescription="Edit tempo";stateDescription="$bpm BPM"}
        .clickable(enabled=enabled,role=Role.Button,onClick=onClick),contentAlignment=Alignment.Center){
        Text("$bpm BPM",fontSize=11.sp,color=if(enabled)Color.White else TextMuted)
    }
}

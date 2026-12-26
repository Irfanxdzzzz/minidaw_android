package game.papiano.midieditor.editor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import game.papiano.midieditor.audio.MidiCaptureClock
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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

private enum class Lane { VELOCITY, SUSTAIN }
private enum class EditorDialog { TRACK, NEW_TRACK, NEW_CHANNEL_TRACK, PROGRAM, VOLUME, PAN, TEMPO, NOTES, CC_LIST, SNAP, RENAME, PLAY_NOTE, RECORD_TARGET, RECORD_VELOCITY, TAKE_RECOVERY, MIDI_INPUT, SELECT_LIST, SEEK, PROJECT_MENU, TRACK_MENU, TOOLS_MENU, VIEW_MENU, KEYBOARD_MENU, VELOCITY_MENU, LENGTH, CLIP_SPLIT, CLIP_RESIZE, CLIP_MOVE, CC_MENU, TRACK_LIST, PASTE_POSITION, REMOVE_TARGET }
private data class RemoveTarget(val snapshot:MidiProject,val row:Long,val channel:Int?,val title:String,val affected:Int)
private data class PastePlacement(val snapshot:MidiProject,val clip:MidiClipClipboard?,val notes:MidiClipboard?,
    val timeline:Boolean,val targetTrackId:Long,val tick:Long,val key:Int,val geometry:List<GhostNote>,
    val duration:Long,val originTick:Long,val originTrack:Long,val originKey:Int,val sameOriginOccupied:Boolean,val ownerClipId:Long?,val requestId:Long){
    val atSource get()=sameOriginOccupied&&targetTrackId==originTrack&&tick==originTick&&key==originKey
}
private data class PasteCheck(val request:PastePlacement,val error:String?,val plan:MidiPastePlan?)
private data class EditorContext(val trackId:Long,val tick:Long,val key:Int?,val x:Float,val y:Float,val clip:MidiClip?=null,val pasteTick:Long?=null)
private data class MenuAction(val label:String,val detail:String?=null,val enabled:Boolean=true,val action:()->Unit)
private val Chrome=Color(0xFF1C1E20)
private val ChromeBorder=Color(0xFF333538)
private enum class TransportIcon { BACK, PLAY, PAUSE, STOP, RECORD, TOOLS, MORE, CLOSE }
private data class EditorCommand(val action:()->Unit,val after:(Boolean)->Unit)
private data class PreparedEdit(val project:MidiProject,val undo:Boolean,val redo:Boolean,val error:String?=null,val selection:Set<Long>?=null)
private sealed interface InputSource {
    data object TOUCH:InputSource
    data object AUDITION:InputSource
    data class Hardware(val incomingChannel:Int):InputSource
}
private data class VoiceKey(val channel:Int,val key:Int)
private data class LivePress(val tick:Long,val velocity:Int)
private class LiveNote(val track:Long,val channel:Int,val key:Int) {
    val counts=mutableMapOf<InputSource,Int>()
    val owners get()=counts.keys
    val presses=ArrayDeque<LivePress>()
    fun press(source:InputSource,tick:Long,velocity:Int){
        counts[source]=(counts[source]?:0)+1
        presses.addLast(LivePress(tick,velocity))
    }
}
private fun MidiTrack.channels():List<Int> = channelNumbers

@Composable
fun EditorScreen(
    project: MidiProject,
    onProjectChange:(MidiProject)->Unit,
    onHome:()->Unit,
    onExport:()->Unit,
    engine:SoundFontEngine,
    onTakeCheckpoint:(PendingChannelTake?)->Unit={},
    recoveredTake:PendingChannelTake?=null
) {
    // The host owns persistence and project selection; each editor session owns one undo stack.
    val editor=remember { MidiEditor(project) }
    var model by remember{mutableStateOf(editor.project,referentialEqualityPolicy())}
    var modelPublication by remember{mutableLongStateOf(0L)}
    val notify by rememberUpdatedState(onProjectChange)
    val checkpointSink by rememberUpdatedState(onTakeCheckpoint)
    val transport=remember(engine){MidiTransport(engine)}
    val scope=rememberCoroutineScope()
    val owner=LocalLifecycleOwner.current
    val context=LocalContext.current
    val debugUi=(context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)!=0
    val controlInsets=WindowInsets.displayCutout.union(WindowInsets.safeGestures)
    val hardware=remember(context){HardwareMidi(context)}
    var hardwareStatus by remember{mutableStateOf("No MIDI device connected")}
    val noteIndex=model.noteIndex
    val controlIndex=model.controlIndex
    var trackId by remember {mutableLongStateOf(model.tracks.firstOrNull{it.hasChannelEvents}?.id?:model.tracks.first().id)}
    var channel by remember {mutableIntStateOf(model.tracks.firstOrNull{it.id==trackId}?.channels()?.firstOrNull() ?:0)}
    val track=model.tracks.firstOrNull{it.id==trackId}?:model.tracks.first()
    val trackIndex=model.tracks.indexOf(track)
    val color = trackColor(track.channelNumbers.singleOrNull()?:trackIndex)
    val trackNotes=noteIndex.notesForTrack(track.id)
    var selection by remember {mutableStateOf<Set<Long>>(emptySet(),referentialEqualityPolicy())}
    var selectionFrame by remember{mutableStateOf<MidiSelectionBounds?>(null)}
    var clipboard by remember{mutableStateOf(MidiClipboard.empty())}
    var clipClipboard by remember{mutableStateOf<MidiClipClipboard?>(null)}
    var clipboardProjectTick by remember{mutableLongStateOf(0L)}
    var clipboardOwnerId by remember{mutableStateOf<Long?>(null)}
    var clipboardSourceIds by remember{mutableStateOf<Set<Long>>(emptySet())}
    val copyGeneration=remember{longArrayOf(0L)}
    var pastePending by remember{mutableStateOf<PastePlacement?>(null,referentialEqualityPolicy())}
    var pasteCheck by remember{mutableStateOf<PasteCheck?>(null)}
    val hasClipboard=!clipboard.isEmpty||clipClipboard!=null
    var arrangementLeft by remember{mutableLongStateOf(0)}
    var arrangementSpan by remember{mutableLongStateOf(model.ppq*32L)}
    val arrangementCache=remember{ArrangementCache()}
    var songView by remember{mutableStateOf(true)}
    var automationView by remember{mutableStateOf(false)}
    var mixedPedalView by remember{mutableStateOf(false)}
    val automationViewport=remember{mutableStateOf(RollViewport(0.0,model.ppq*16.0,74.0,24.0))}
    val rollViewport=remember{mutableStateOf(RollViewport(0.0,model.ppq*16.0,74.0,24.0))}
    val savedRolls=remember{mutableMapOf<Long,RollViewport>()}
    val savedClipPitches=remember{mutableMapOf<Pair<Long,Long>,RollViewport>()}
    var arrangementGridWidth by remember{mutableFloatStateOf(0f)}
    var rollGridWidth by remember{mutableFloatStateOf(0f)}
    var selectedArrangementClip by remember{mutableStateOf<Pair<Long,Long>?>(null)}
    var removeTarget by remember{mutableStateOf<RemoveTarget?>(null,referentialEqualityPolicy())}
    var selectedClipId by remember{mutableStateOf<Long?>(null)}
    val interaction=remember(trackId,songView){RollInteraction()}
    val playheadState=remember{mutableLongStateOf(0L)}
    var playhead by playheadState
    val slowTick=remember{mutableLongStateOf(0L)}
    var transportPending by remember{mutableStateOf(false)}
    var transportError by remember{mutableStateOf<String?>(null)}
    val transportRequest=remember{longArrayOf(0)}
    val exactPlaybackEnd=remember{longArrayOf(0L)}
    val commands=remember{ArrayDeque<EditorCommand>()}
    val afterCommands=remember{mutableListOf<()->Unit>()}
    var editBusy by remember{mutableStateOf(false)}
    var canUndo by remember{mutableStateOf(editor.canUndo)}
    var canRedo by remember{mutableStateOf(editor.canRedo)}
    var takeCommitPending by remember{mutableStateOf(false)}
    var leaveAfterTake by remember{mutableStateOf<(() -> Unit)?>(null)}
    var failedTakeAction by remember{mutableStateOf<(() -> Unit)?>(null)}
    var takeFailure by remember{mutableStateOf(recoveredTake!=null)}
    val takeNotes=remember{recoveredTake?.notes.orEmpty().toMutableList()}
    val takeControls=remember{recoveredTake?.controls.orEmpty().toMutableList()}
    val recordedPreview=remember{mutableStateListOf<NewMidiNote>().apply{addAll(recoveredTake?.notes.orEmpty())}}
    val takeDirty=remember{booleanArrayOf(false)}
    var playing by remember{mutableStateOf(false)}
    var recording by remember{mutableStateOf(false)}
    var metronome by remember{mutableStateOf(false)}
    var ready by remember{mutableStateOf(engine.isReady)}
    var snapDiv by remember{mutableIntStateOf(4)}
    val grid=if(snapDiv==0)0L else (model.ppq.toLong()/snapDiv).coerceAtLeast(1)
    var selectTool by remember{mutableStateOf(false)}
    var transportExpanded by remember{mutableStateOf(true)}
    var drawerExpanded by remember{mutableStateOf(false)}
    var velocityOpen by remember{mutableStateOf(false)}
    var pianoShare by remember{mutableFloatStateOf(.22f)}
    var veloShare by remember{mutableFloatStateOf(.27f)}
    var sustainShare by remember{mutableFloatStateOf(.20f)}
    var sustainOpen by remember{mutableStateOf(false)}
    val sustainPreference=remember{mutableStateMapOf<Int,Boolean>()}
    var follow by remember{mutableStateOf(false)}
    var ghost by remember{mutableStateOf(false)}
    var noteLengthDiv by remember{mutableIntStateOf(2)}
    var lastNoteDuration by remember{mutableLongStateOf((model.ppq/2L).coerceAtLeast(1L))}
    var defaultVelocity by remember{mutableIntStateOf(100)}
    var fixedVelocity by remember{mutableStateOf(false)}
    var keyboardBase by remember{mutableIntStateOf(48)}
    // Most recently authored pedal value wins on the routed output. Flushing one port must
    // restore another live owner's pedal, or the backing lane's actual value, not a global panic.
    val pedalOwners=remember{linkedMapOf<InputSource,Int>()}
    var livePedalOverride by remember{mutableStateOf<Int?>(null)}
    var ccSelected by remember{mutableStateOf<CcPoint?>(null)}
    var sustainSelected by remember{mutableStateOf<SustainHold?>(null)}
    var dialog by remember{mutableStateOf<EditorDialog?>(if(recoveredTake!=null)EditorDialog.TAKE_RECOVERY else null)}
    var contextTarget by remember{mutableStateOf<EditorContext?>(null)}
    var clipTarget by remember{mutableStateOf<EditorContext?>(null)}
    var message by remember{mutableStateOf("")}
    val held=remember{mutableMapOf<VoiceKey,LiveNote>()}
    val auditionTickets=remember{mutableMapOf<VoiceKey,Long>()}
    var recordTrackId by remember{mutableStateOf<Long?>(recoveredTake?.notes?.firstOrNull()?.trackId)}
    var recordChannel by remember{mutableStateOf<Int?>(recoveredTake?.channel)}
    var takeId by remember{mutableStateOf<String?>(recoveredTake?.id)}
    var recordEndTick by remember{mutableLongStateOf(recoveredTake?.endTick?:0L)}
    var recordOriginTick by remember{mutableLongStateOf(recoveredTake?.startTick?:0L)}
    val hardwareCutoff=remember{longArrayOf(Long.MIN_VALUE)}
    var recordClock by remember{mutableStateOf<MidiCaptureClock?>(null)}
    fun cursorTick()=playheadState.longValue
    fun setCursor(tick:Long){playheadState.longValue=tick;slowTick.longValue=tick}
    fun cancelPending(){transportRequest[0]++;transportPending=false}
    fun viewLeft()=if(songView)arrangementLeft else if(automationView)automationViewport.value.startTick else rollViewport.value.startTick
    fun viewSpan()=if(songView)arrangementSpan else (if(automationView)automationViewport.value else rollViewport.value).span.roundToLong().coerceAtLeast(1)
    fun activeClip()=selectedClipId?.let{id->model.clipsForTrack(trackId).firstOrNull{it.id==id}}
    fun clipBounds():LongRange?=activeClip()?.let{c->
        (c.startTick-c.offset)..(c.endTick-c.offset)
    }
    fun clampRoll(v:RollViewport)=sourceWorkspaceViewport(v,activeClip()?.offset?:0L,model.ppq,model.durationTicks)
    fun changeRoll(v:RollViewport){rollViewport.value=clampRoll(v)}
    fun changeAutomation(v:RollViewport){
        automationViewport.value=boundClipViewport(v,clipBounds(),activeClip()?.offset?:0L,model.ppq,model.geometryEndTicks)
    }
    fun cancelPaste(){copyGeneration[0]++;pastePending=null;pasteCheck=null;contextTarget=null}
    fun selectedTimelineClip():MidiClip?=selectedArrangementClip?.let{(row,id)->model.clipsForTrack(row).firstOrNull{it.id==id}}
    fun sourceView(clip:MidiClip,focusProjectTick:Long,vertical:RollViewport):RollViewport=
        inheritClipViewport(clip,arrangementLeft,arrangementSpan,arrangementGridWidth,rollGridWidth,focusProjectTick,vertical,model.ppq,model.durationTicks)
    fun rememberClipPitch(){
        if(!songView&&!automationView)activeClip()?.let{savedClipPitches[it.trackId to it.id]=rollViewport.value}
    }
    fun sourceCursor(tick:Long=cursorTick()):Long{
        val c=activeClip()?:return tick
        return (tick-c.offset).coerceIn(c.startTick-c.offset,c.endTick-c.offset-1)
    }
    fun withinClip(start:Long,end:Long):Boolean=clipBounds()?.let{start>=it.first&&end<=it.last&&end>start}?:true
    fun ownedCopy(project:MidiProject,n:MidiNote,ownerClipId:Long?=selectedClipId)=
        ownerClipId!=null&&project.isClipOwnedNote(n.trackId,ownerClipId,n.onEventId)
    fun checkClipNotes(project:MidiProject,ids:Set<Long>,bounds:LongRange?){
        if(bounds==null)return
        for(id in ids){
            val n=requireNotNull(project.noteIndex.byId(id)){"Note no longer exists"}
            require(ownedCopy(project,n)||n.startTick>=bounds.first&&n.endTick<=bounds.last){"Note crosses a clip edge. Open Edit notes to change the whole note’s pitch or velocity."}
        }
    }
    fun changeArrangement(left:Long,span:Long){
        val extent=arrangementExtent(model)
        arrangementSpan=span.coerceIn((model.ppq/2L).coerceAtLeast(1),extent)
        arrangementLeft=left.coerceIn(0,(extent-arrangementSpan).coerceAtLeast(0))
    }

    fun publish(next:MidiProject,undo:Boolean,redo:Boolean){
        canUndo=undo;canRedo=redo
        if(next===model)return
        model=next
        modelPublication++
        cancelPaste();selectionFrame=null
        if(selectedArrangementClip!=null&&selectedTimelineClip()==null)selectedArrangementClip=null
        val missingTrack=model.tracks.none{it.id==trackId}
        val missingClip=!songView&&selectedClipId!=null&&next.clipsForTrack(trackId).none{it.id==selectedClipId}
        val wrongAutomation=!songView&&automationView&&!mixedPedalView&&next.sustainChannelForTrack(trackId)==null
        if(missingTrack){
            trackId=model.tracks.first().id
            channel=model.tracks.first().channels().firstOrNull()?:channel
        }
        if(missingTrack||missingClip||wrongAutomation){
            songView=true;automationView=false;mixedPedalView=false;velocityOpen=false;selectedClipId=null;selection=emptySet();ccSelected=null;sustainSelected=null
            contextTarget=null;follow=false
        }else if(!songView&&!automationView&&selectedClipId!=null){
            changeRoll(rollViewport.value)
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
                val warmOwner=if(!songView&&!automationView)selectedClipId?.let{trackId to it} else null
                val result=withContext(Dispatchers.Default){
                    try{
                        command.action()
                        val next=editor.project
                        next.noteIndex.byId(-1L)
                        next.tracks.forEach{t->next.noteIndex.notesForTrack(t.id).firstOrNull()?.let{next.noteIndex.byId(it.onEventId)}}
                        warmOwner?.let{(row,clip)->if(next.tracks.any{it.id==row})next.rollNoteIndex(row,clip)}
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
    fun editClip(action:ClipEdit,done:(Boolean)->Unit={}){
        if(recording||editBusy){done(false);return}
        contextTarget=null;clipTarget=null
        changed(done){
            when(action){
                is ClipEdit.Split->editor.splitClip(action.trackId,action.clipId,action.tick)
                is ClipEdit.Resize->editor.resizeClip(action.trackId,action.clipId,action.start,action.end)
                is ClipEdit.Move->editor.moveClip(action.trackId,action.clipId,action.start)
            }
        }
    }
    fun clockTick(atNs:Long=System.nanoTime()):Long = if(recording){
        recordClock?.tickAt(atNs)?:recordOriginTick
    }else playhead
    fun applyChannel(ch:Int=channel) {
        val timeline=model.playbackView()
        val tick=cursorTick();val state=timeline.channelStateAt(ch,tick)
        val activeBank=timeline.controlIndex.soundingBankAt(ch,tick)
        engine.setInstrument(ch,activeBank,state.program)
        // Restore a pending CC0/32 without applying it until an actual program change.
        if(activeBank!=state.bankMsb*128+state.bankLsb){
            engine.controlChange(ch,0,state.bankMsb);engine.controlChange(ch,32,state.bankLsb)
        }
        engine.controlChange(ch,7,state.volume)
        engine.controlChange(ch,10,state.pan)
        engine.controlChange(ch,64,if(ch==channel)livePedalOverride?:state.sustain else state.sustain)
    }
    fun noteDownChannel(key:Int,vel:Int,ch:Int,source:InputSource=InputSource.TOUCH,eventNs:Long?=null) {
        if(!ready||transportPending){if(!ready)message="Audio is unavailable.";return}
        val targetChannel=if(recording)recordChannel?:ch else ch
        val voice=VoiceKey(targetChannel,key)
        val current=held[voice]
        val start=clockTick(eventNs?:System.nanoTime())
        if(current!=null){
            // Monitor the same note-on stream the take exports. The SF2 engine and SMF
            // both release overlapping same-key voices FIFO on the one routed channel.
            // A UI audition must not retrigger a note that is physically held.
            if(source==InputSource.AUDITION)return
            if(source is InputSource.Hardware || source !in current.owners){
                current.press(source,start,vel);engine.noteOn(targetChannel,key,vel)
            }
            return
        }
        if(!playing && !recording)applyChannel(targetChannel)
        val ownerTrack=if(recording)recordTrackId?:trackId else trackId
        held[voice]=LiveNote(ownerTrack,targetChannel,key).also{it.press(source,start,vel)}
        engine.noteOn(targetChannel,key,vel)
    }
    fun noteDown(key:Int,vel:Int)=noteDownChannel(key,vel,channel,InputSource.TOUCH)
    fun savePress(n:LiveNote,press:LivePress,end:Long){
        val saved=NewMidiNote(n.track,n.channel,n.key,press.tick,max(press.tick+1,end),press.velocity)
        takeNotes.add(saved);recordedPreview.add(saved);takeDirty[0]=true
    }
    fun finishVoice(voice:VoiceKey,commit:Boolean,eventNs:Long?=null){
        val n=held.remove(voice)?:return
        repeat(n.presses.size){engine.noteOff(n.channel,n.key)}
        if(recording&&commit){
            val end=clockTick(eventNs?:System.nanoTime())
            n.presses.forEach{savePress(n,it,end)}
        }
    }
    fun releaseOwner(voice:VoiceKey,source:InputSource,eventNs:Long?=null){
        val n=held[voice]?:return
        val count=n.counts[source]?:return
        if(count==1)n.counts.remove(source) else n.counts[source]=count-1
        // SMF has no per-voice ID. Paired FIFO on the one routed channel preserves both
        // actual note-ons (including velocities) and both note-off times for same-key overlaps.
        val press=n.presses.removeFirst()
        engine.noteOff(n.channel,n.key)
        if(recording)savePress(n,press,clockTick(eventNs?:System.nanoTime()))
        if(n.owners.isEmpty())finishVoice(voice,false,eventNs)
    }
    fun noteUp(key:Int,source:InputSource=InputSource.TOUCH,eventNs:Long?=null){
        val voice=held.keys.firstOrNull{it.key==key&&held[it]?.owners?.contains(source)==true}?:return
        releaseOwner(voice,source,eventNs)
    }
    fun releaseHeld(commit:Boolean=true,silenceBacking:Boolean=true) {
        held.keys.toList().forEach{finishVoice(it,commit)}
        val overrideValue=livePedalOverride
        if(overrideValue!=null){
            // Restore the backing track's actual authored pedal during live navigation.
            val restore=if(silenceBacking)0 else model.playbackView().channelStateAt(channel,cursorTick()).sustain
            engine.controlChange(channel,64,restore)
            if(recording && commit && overrideValue>=64){takeControls.add(RecordedControl(recordTrackId?:trackId,recordChannel?:channel,clockTick(),64,0));takeDirty[0]=true}
            livePedalOverride=null
        }
        pedalOwners.clear()
        if(silenceBacking)engine.allNotesOff()
    }
    fun checkpointTake(){
        val id=takeId?:return
        val ch=recordChannel?:return
        val end=if(recording)clockTick()else recordEndTick
        val notes=takeNotes.toMutableList()
        if(recording)for(n in held.values){
            if(n.channel==ch)for(press in n.presses)notes.add(NewMidiNote(n.track,n.channel,n.key,press.tick,max(end,press.tick+1),press.velocity))
        }
        val controls=takeControls.toMutableList()
        if(controls.lastOrNull{it.controller==64}?.value?.let{it>=64}==true)
            controls.add(RecordedControl(recordTrackId?:trackId,ch,end.coerceAtLeast(recordOriginTick),64,0))
        if(notes.isEmpty()&&controls.isEmpty())return
        checkpointSink(PendingChannelTake(id,ch,recordOriginTick,maxOf(recordOriginTick+1,end,notes.maxOfOrNull{it.endTick}?:0L),notes,controls))
        takeDirty[0]=false
    }
    fun commitTake(){
        if(takeCommitPending)return
        val ch=recordChannel?:return
        if(takeNotes.isEmpty()&&takeControls.isEmpty()){
            recordChannel=null;recordTrackId=null;takeId=null;takeFailure=false;checkpointSink(null)
            val action=leaveAfterTake;leaveAfterTake=null;action?.invoke();return
        }
        val notes=takeNotes.toList();val controls=takeControls.toList()
        checkpointTake()
        val id=takeId
        val start=recordOriginTick;val end=maxOf(start+1,recordEndTick,notes.maxOfOrNull{it.endTick}?:start)
        var created:Long?=null
        takeCommitPending=true
        update(after={ok->
            takeCommitPending=false
            if(ok){
                takeNotes.clear();takeControls.clear();recordedPreview.removeAll(notes.toSet())
                recordTrackId=null;recordChannel=null;takeId=null;checkpointSink(null)
                created?.let{id->trackId=id;channel=ch;selection=emptySet();ccSelected=null;sustainSelected=null}
                takeFailure=false;failedTakeAction=null
                val action=leaveAfterTake;leaveAfterTake=null;if(action!=null)afterCommands.add(action)
            }else {
                takeFailure=true;message="Recording not saved: $message. Retry or explicitly discard the unsaved take."
                failedTakeAction=leaveAfterTake;leaveAfterTake=null;dialog=EditorDialog.TAKE_RECOVERY
            }
        }){created=editor.commitChannelTake(ch,start,end,notes,controls,takeId=id)}
    }
    fun stop(reset:Boolean=false){
        hardwareCutoff[0]=hardware.inputBoundary()
        cancelPending()
        val wasRecording=recording
        val at=if(wasRecording)clockTick()else if(playing)transport.positionTick else cursorTick()
        releaseHeld()
        if(reset)transport.stop()else transport.pause()
        recording=false;playing=false;recordClock=null
        if(wasRecording)recordEndTick=at
        setCursor(if(reset)0L else at)
        if(reset){
            if(songView)changeArrangement(0,arrangementSpan)
            else if(automationView)changeAutomation(automationViewport.value.copy(left=0.0))
            else changeRoll(rollViewport.value.copy(left=0.0))
        }
        if(wasRecording||recordChannel!=null)commitTake()
    }
    fun resolveTakeThen(action:()->Unit){
        if(recording||recordChannel!=null||takeCommitPending){
            if(takeFailure){failedTakeAction=action;dialog=EditorDialog.TAKE_RECOVERY;return}
            leaveAfterTake=action
            if(!takeCommitPending)stop()
        }else{stop();afterEdits(action)}
    }
    fun discardFailedTake(){
        takeNotes.clear();takeControls.clear();recordedPreview.clear()
        recordChannel=null;recordTrackId=null;takeId=null;takeFailure=false;checkpointSink(null)
        val action=failedTakeAction;failedTakeAction=null;dialog=null;action?.invoke()
    }
    fun seek(tick:Long){
        if(recording||transportPending||takeCommitPending||takeFailure)return
        val target=tick.coerceAtLeast(0L)
        releaseHeld(silenceBacking=!playing)
        livePedalOverride=null;setCursor(target)
        val request=++transportRequest[0];val ticket=transport.reserveRequest();transportPending=true
        scope.launch {
            val ok=withContext(Dispatchers.Default){transport.seekReserved(ticket,target)}
            if(request==transportRequest[0]){
                transportPending=false;playing=transport.isPlaying
                if(!ok)message=transport.lastError?:"Seek failed."
            }
        }
    }
    fun selectTrack(id:Long){
        if(id==trackId||recording||transportPending||takeCommitPending||takeFailure)return
        cancelPaste()
        releaseHeld(silenceBacking=!playing)
        if(!songView)savedRolls[trackId]=rollViewport.value
        rememberClipPitch()
        val resolved=model.pedalLaneForTrack(id)?:id
        val newTrack=model.tracks.firstOrNull{it.id==resolved}?:return
        trackId=newTrack.id
        val channels=newTrack.channels()
        if(channel !in channels&&channels.isNotEmpty())channel=channels.first()
        selection=emptySet();selectionFrame=null;ccSelected=null;sustainSelected=null
    }
    fun hasChannel(id:Long)=model.tracks.firstOrNull{it.id==id}?.channelNumbers?.isNotEmpty()==true
    fun createAt(id:Long,tick:Long,onGridLine:Boolean=false){
        if(recording||editBusy||transportPending||takeCommitPending||takeFailure)return
        val resolved=model.pedalLaneForTrack(id)?:id
        if(!hasChannel(resolved)){message="Add a MIDI channel before creating clips.";return}
        selectTrack(resolved);contextTarget=null;clipTarget=null;dialog=null
        val step=if(onGridLine)1L else grid
        var placed=0L;var created=-1L
        update(after={ok->if(ok){selection=emptySet();selectedArrangementClip=resolved to created;setCursor(placed)}}){
            created=editor.createDefaultClip(resolved,tick,step)
            placed=editor.project.clipsForTrack(resolved).first{it.id==created}.startTick
        }
    }
    fun openAutomation(id:Long,ch:Int,clip:MidiClip,focusProjectTick:Long=cursorTick()){
        if(recording||transportPending||takeCommitPending||takeFailure)return
        cancelPaste()
        selectTrack(id);channel=ch;selectedClipId=clip.id;automationView=true;mixedPedalView=false;songView=false
        selection=emptySet();ccSelected=null;sustainSelected=null;contextTarget=null;selectTool=false
        changeAutomation(sourceView(clip,focusProjectTick,RollViewport(0.0,1.0,74.0,24.0)))
    }
    fun openSustainChannel(){
        if(recording||transportPending||takeCommitPending||takeFailure)return
        val ch=channel
        if(model.tracks.none{ch in it.channelNumbers})return
        cancelPaste();rememberClipPitch()
        fun choose(id:Long){
            songView=true;automationView=false;mixedPedalView=false;selectedClipId=null;selectTrack(id)
            channel=ch;contextTarget=null;selection=emptySet();ccSelected=null;sustainSelected=null;dialog=null
        }
        val id=model.sustainTrackForChannel(ch)
        if(id!=null){choose(id);return}
        // Imported mixed note/controller tracks already own their raw CC64 messages.
        // Open the actual channel automation without inventing another SMF track.
        if(model.controlIndex.hasController(ch,64)){
            val backing=model.backingPedalTrackId(track.id,ch)
            val representative=model.tracks.firstOrNull{it.id==backing}
                ?:model.tracks.firstOrNull{ch in it.channelNumbers&&model.pedalLaneForTrack(it.id)==null}?:return
            val previous=if(songView)RollViewport(arrangementLeft.toDouble(),arrangementSpan.toDouble(),74.0,24.0)
                else if(automationView)automationViewport.value else rollViewport.value.copy(left=rollViewport.value.left+(activeClip()?.offset?:0L))
            val span=if(songView&&arrangementGridWidth>0f&&rollGridWidth>0f)previous.span*rollGridWidth/arrangementGridWidth else previous.span
            val head=cursorTick().toDouble();val focus=if(head in previous.left..(previous.left+previous.span))head else previous.left+previous.span/2
            val fraction=((focus-previous.left)/previous.span).coerceIn(0.0,1.0)
            selectTrack(representative.id);channel=ch;selectedClipId=null;automationView=true;mixedPedalView=true;songView=false
            changeAutomation(previous.copy(left=focus-fraction*span,span=span));selection=emptySet();ccSelected=null;sustainSelected=null;dialog=null
            return
        }
        var created=-1L
        update(after={ok->if(ok)choose(created)}){created=editor.ensureSustainTrack(ch)}
    }
    fun openRoll(id:Long,atTick:Long?=null,preserveSelection:Boolean=false,clip:MidiClip?=null){
        if(recording||transportPending||takeCommitPending||takeFailure)return
        if(!hasChannel(id)){selectTrack(id);contextTarget=null;return}
        if(clip==null){
            val resolved=model.pedalLaneForTrack(id)?:id
            val tick=atTick?:cursorTick()
            val existing=model.clipsForTrack(resolved).firstOrNull{tick>=it.startTick&&tick<it.endTick}
            if(existing!=null){openRoll(resolved,tick-existing.offset,preserveSelection,existing);return}
            // Opening a track in a gap only focuses the row; creation is an explicit action.
            selectTrack(id);contextTarget=null;return
        }
        cancelPaste();rememberClipPitch()
        if(songView||automationView)velocityOpen=false
        model.sustainChannelForTrack(id)?.let{ch->openAutomation(id,ch,clip,atTick?.let(clip::timelineAt)?:cursorTick());return}
        automationView=false;mixedPedalView=false
        val previousSelection=selection
        if(!songView)savedRolls[trackId]=rollViewport.value
        val previous=savedRolls[id]
        selectTrack(id)
        selectedClipId=clip?.id
        songView=false;contextTarget=null;selectTool=false
        selection=if(preserveSelection)previousSelection.filterTo(linkedSetOf()){model.noteIndex.byId(it)?.trackId==id}else emptySet()
        val focus=atTick?:previous?.startTick?:arrangementLeft
        if(clip!=null){
            val a=clip.startTick-clip.offset;val b=clip.endTick-clip.offset
            val provisional=sourceView(clip,clip.timelineAt(focus),RollViewport(a.toDouble(),1.0,74.0,24.0))
            val queryStart=maxOf(a,kotlin.math.floor(provisional.left).toLong());val queryEnd=minOf(b,kotlin.math.ceil(provisional.left+provisional.span).toLong())
            val sample=if(queryStart<queryEnd)model.rollNoteIndex(id,clip.id).preview(id,queryStart,queryEnd,maxItems=256)else emptyList()
            val low=sample.minOfOrNull{it.key}?:48;val high=sample.maxOfOrNull{it.key}?:72
            val pitch=savedClipPitches[id to clip.id]?:RollViewport(a.toDouble(),1.0,(high+2).toDouble(),
                (high-low+5).toDouble().coerceIn(16.0,48.0))
            changeRoll(provisional.copy(top=pitch.top,pitches=pitch.pitches))
        }else if(previous!=null){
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
        if(pastePending!=null){cancelPaste();return}
        contextTarget=null
        rememberClipPitch()
        if(!songView){
            if(recording)stop()else releaseHeld(silenceBacking=!playing)
            savedRolls[trackId]=rollViewport.value
            songView=true;automationView=false;mixedPedalView=false;velocityOpen=false;selectedClipId=null;selection=emptySet();selectTool=false;follow=false
        }else resolveTakeThen(onHome)
    }
    fun zoomTime(direction:Int){
        contextTarget=null
        val factor=if(direction<0)1.55 else 1/1.55
        if(songView){
            val center=arrangementLeft+arrangementSpan*.5
            val span=(arrangementSpan/factor).roundToLong().coerceAtLeast(1)
            changeArrangement((center-span*.5).roundToLong(),span)
        }else if(automationView)changeAutomation(automationViewport.value.transform(.5,.5,.5,.5,factor,1.0,model.ppq,model.geometryEndTicks,activeClip()?.let{-it.offset.toDouble()}?:0.0))
        else changeRoll(rollViewport.value.transform(.5,.5,.5,.5,factor,1.0,model.ppq,model.durationTicks,activeClip()?.let{-it.offset.toDouble()}?:0.0))
    }
    val ownsRecordedPedal=remember(modelPublication,channel){model.hasRecordedPedal(channel)}
    val mixedHasTake=mixedPedalView&&ownsRecordedPedal
    val protectedInlinePedal=if(!sustainOpen)false else remember(modelPublication,channel,ownsRecordedPedal){
        val pedal=model.sustainTrackForChannel(channel)
        (pedal!=null&&model.clipLayout.any{it.trackId==pedal})||ownsRecordedPedal
    }
    LaunchedEffect(songView,automationView,channel,controlIndex){
        if(!songView&&!automationView)sustainOpen=sustainPreference[channel]?:controlIndex.hasController(channel,64)
    }
    fun openLane(next:Lane){
        if(songView)openRoll(track.id)
        when(next){
            Lane.VELOCITY->velocityOpen=!velocityOpen
            Lane.SUSTAIN->{
                if(recording)return
                sustainOpen=!sustainOpen;sustainPreference[channel]=sustainOpen;sustainSelected=null
            }
        }
        contextTarget=null
    }
    fun startPlay(){
        cancelPaste()
        transportError=null
        if(!ready){transportError="Audio output is not ready.";message=transportError!!;return}
        if(transportPending)return
        if(editBusy){transportError="Finishing edits…";message=transportError!!;return}
        releaseHeld()
        val snapshot=model
        val tick=cursorTick()
        val request=++transportRequest[0]
        val ticket=transport.reserveRequest()
        transportPending=true
        scope.launch{
            val prepared=withContext(Dispatchers.Default){
                val playback=snapshot.playbackView()
                val finalTick=playback.durationTicks
                val requested=if(finalTick>0L && tick>=finalTick)0L else tick
                Triple(transport.playReserved(ticket,playback,requested),requested,finalTick)
            }
            if(request==transportRequest[0]){
                exactPlaybackEnd[0]=prepared.third
                if(prepared.first && prepared.second!=tick){
                    setCursor(prepared.second)
                    if(songView)changeArrangement(0L,arrangementSpan)
                    else if(automationView)changeAutomation(automationViewport.value.copy(left=0.0))
                    else changeRoll(rollViewport.value.copy(left=0.0))
                }
                transportPending=false;playing=prepared.first&&transport.isPlaying
                if(debugUi)android.util.Log.d("MiniDawGrip","play request result started=${prepared.first} playing=$playing ready=${engine.isReady} error=${transport.lastError}")
                if(!playing){
                    transportError=transport.lastError?:"No playable notes from this position."
                    message=transportError!!
                }
            }
        }
    }
    val hasRecordTarget=remember(model){model.tracks.any{model.pedalLaneForTrack(it.id)==null&&it.channelNumbers.isNotEmpty()}}
    fun startRecord(){
        cancelPaste()
        if(!hasRecordTarget){message="Add a MIDI channel before recording.";return}
        if(!ready){message="Audio is unavailable.";return}
        if(takeFailure){dialog=EditorDialog.TAKE_RECOVERY;return}
        if(transportPending||editBusy||takeCommitPending){message="Finishing edits…";return}
        dialog=EditorDialog.RECORD_TARGET
    }
    fun startRecordTarget(target:RecordingTarget){
        if(!ready||transportPending||editBusy)return
        stop()
        if(takeNotes.isNotEmpty()||takeControls.isNotEmpty()){message="Save the previous recording first.";return}
        val ch=target.channel
        val representative=model.tracks.firstOrNull{model.pedalLaneForTrack(it.id)==null&&ch in it.channelNumbers}
        if(representative==null){message="Choose an existing MIDI channel.";return}
        selectTrack(representative.id);channel=ch
        selectedClipId=null;automationView=false;velocityOpen=false;songView=true;selection=emptySet()
        transportExpanded=true;contextTarget=null
        val request=++transportRequest[0];val ticket=transport.reserveRequest();val snapshot=model;val start=cursorTick()
        transportPending=true
        scope.launch{
            val started=withContext(Dispatchers.Default){transport.playReserved(ticket,snapshot.playbackView(),start,minimumEndTick=start+snapshot.ppq*4096L)}
            if(request==transportRequest[0]){
                transportPending=false
                if(debugUi)android.util.Log.d("MiniDawGrip","record request channel=$ch started=$started playing=${transport.isPlaying} ready=${engine.isReady} error=${transport.lastError}")
                if(!started||!transport.isPlaying){message=transport.lastError?:"Unable to start recording.";return@launch}
                trackId=representative.id;channel=ch
                val capture=transport.captureClock()
                if(capture==null){transport.pause();message="Recording clock is unavailable.";return@launch}
                // Input accepted while the worker was preparing belongs to the previous state.
                hardwareCutoff[0]=hardware.inputBoundary();releaseHeld(silenceBacking=false)
                recordOriginTick=start;recordEndTick=start;recordClock=capture
                takeId=java.util.UUID.randomUUID().toString();takeDirty[0]=false
                recordTrackId=representative.id;recordChannel=ch;recording=true;playing=true
                follow=true
                if(start<arrangementLeft||start>=arrangementLeft+arrangementSpan)changeArrangement((start-arrangementSpan/6).coerceAtLeast(0),arrangementSpan)
                applyChannel(ch)
            }
        }
    }
    fun preview(key:Int,vel:Int=defaultVelocity,ch:Int=channel) {
        if(!ready){message="Audio is unavailable.";return}
        val actualChannel=if(recording)recordChannel?:ch else ch
        val voice=VoiceKey(actualChannel,key)
        // Retrigger an audition-only voice. A physical key still held by touch or hardware
        // must never be cut off by the audition timer.
        val prior=held[voice]
        if(prior?.owners==setOf(InputSource.AUDITION)){
            if(!recording)finishVoice(voice,false)else finishVoice(voice,true)
        }
        noteDownChannel(key,vel,ch,InputSource.AUDITION)
        val audition=held[voice]
        val ticket=(auditionTickets[voice]?:0L)+1L
        auditionTickets[voice]=ticket
        scope.launch{delay(240);if(auditionTickets[voice]==ticket){
            auditionTickets.remove(voice)
            if(audition!=null&&held[voice]===audition)releaseOwner(voice,InputSource.AUDITION)
        }}
    }
    fun addNote(key:Int,tick:Long){
        val id=track.id;val ch=channel;val velocity=defaultVelocity
        if(ch !in track.channelNumbers)return
        val ownerClipId=activeClip()?.id
        val rawEnd=tick+lastNoteDuration.coerceIn(1L,0x0fffffffL)
        val end=clipBounds()?.let{rawEnd.coerceAtMost(it.last)}?:rawEnd
        if(!withinClip(tick,end))return
        val pending=NewMidiNote(id,ch,key,tick,end,velocity)
        val optimistic=OptimisticInsert(pending)
        val owner=interaction
        owner.insertions.add(optimistic)
        update(after={ok->
            if(ok)optimistic.committed=activeClip()?.let{model.rollNoteIndex(id,it.id)}?:model.noteIndex else owner.insertions.remove(optimistic)
        }){editor.insertNote(id,ch,key,tick,end,velocity,ownerClipId=ownerClipId)}
        preview(key)
    }
    fun beginPaste(id:Long,tick:Long,key:Int?=null){
        if(recording||editBusy||transportPending||automationView||(clipboard.isEmpty&&clipClipboard==null))return
        if(!hasChannel(id)){message="Place a copy on a MIDI channel.";return}
        val copiedClip=clipClipboard
        if(copiedClip!=null&&!songView){message="Place a copied clip on the arrangement.";return}
        val notes=clipboard.takeUnless{it.isEmpty}
        val originKey=copiedClip?.originKey?:notes?.originKey?:0
        val mappedKey=key?:originKey
        // Build only a bounded detached display shape; no MIDI IDs or mutation.
        val visual=(copiedClip?.previewNotes(512)?:notes?.previewNotes(512).orEmpty()).map{
            GhostNote(it.startOffset,it.endOffset,it.pitchOffset,it.onTrackOffset)
        }
        val originalTick=if(songView)clipboardProjectTick else clipboardProjectTick-(activeClip()?.offset?:0L)
        pasteCheck=null
        pastePending=PastePlacement(model,copiedClip,notes,songView,id,tick,mappedKey,visual,
            copiedClip?.durationTicks?:notes?.durationTicks?:0L,originalTick,
            copiedClip?.originTrackId?:notes?.originTrackId?:id,originKey,
            if(copiedClip!=null)model.clipsForTrack(copiedClip.originTrackId).any{it.startTick==copiedClip.originTick}
            else (songView||clipboardOwnerId==activeClip()?.id)&&clipboardSourceIds.any{model.noteIndex.byId(it)!=null},if(songView)null else activeClip()?.id,++copyGeneration[0])
        // The placement strip owns its own status. A recent "notes copied"
        // snackbar must not obscure its visible Cancel / Position / Place controls.
        message="";contextTarget=null;follow=false
    }
    fun copySelected(){
        if(selection.isEmpty()){message="Select notes to copy.";return}
        val snapshot=model;val ids=selection;val bounds=clipBounds();val arrangementCopy=songView
        val offset=if(arrangementCopy)0L else activeClip()?.offset?:0L
        val markedBounds=selectionFrame;val copiedOwner=if(arrangementCopy)null else selectedClipId
        val request=++copyGeneration[0];contextTarget=null
        scope.launch{
            val result=withContext(Dispatchers.Default){runCatching{
                checkClipNotes(snapshot,ids,bounds)
                MidiClipboard.capture(snapshot,ids,timeline=arrangementCopy,bounds=markedBounds)
            }}
            if(request!=copyGeneration[0])return@launch
            result.onSuccess{clip->
                clipboard=clip;clipClipboard=null;clipboardOwnerId=copiedOwner;clipboardProjectTick=clip.originTick+offset;clipboardSourceIds=ids
                if(!clip.isEmpty&&model===snapshot)
                    beginPaste(if(arrangementCopy)clip.originTrackId else track.id,clip.originTick,clip.originKey)
            }.onFailure{message="Copy failed: ${it.message?:"Invalid selection"}. Previous clipboard kept."}
        }
    }
    fun copyTimelineClip(clip:MidiClip){
        val snapshot=model;val request=++copyGeneration[0];contextTarget=null
        scope.launch{
            val result=withContext(Dispatchers.Default){runCatching{MidiClipClipboard.capture(snapshot,clip.trackId,clip.id)}}
            if(request!=copyGeneration[0])return@launch
            result.onSuccess{clipClipboard=it;clipboardOwnerId=null;clipboard=MidiClipboard.empty();clipboardProjectTick=it.originTick
                clipboardSourceIds=emptySet();if(model===snapshot)beginPaste(it.originTrackId,it.originTick)}
                .onFailure{message="Copy failed: ${it.message?:"Unsupported clip"}. Previous clipboard kept."}
        }
    }
    fun beginPasteAtOrigin(){
        val id=if(songView)clipClipboard?.originTrackId?:clipboard.originTrackId else track.id
        val target=model.tracks.firstOrNull{it.id==id}?.id?:track.id
        val tick=if(songView)clipboardProjectTick else clipboardProjectTick-(activeClip()?.offset?:0L)
        beginPaste(target,tick)
    }
    fun relocatePaste(id:Long,tick:Long,key:Int?=null){
        val p=pastePending?:return
        if(p.snapshot!==model||p.timeline!=songView){cancelPaste();return}
        val nextKey=key?:p.key
        // Compose compares effect keys by value: clearing a valid check for an identical
        // target leaves Place permanently disabled because validation never restarts.
        if(p.targetTrackId==id&&p.tick==tick&&p.key==nextKey)return
        pasteCheck=null;pastePending=p.copy(targetTrackId=id,tick=tick,key=nextKey)
    }
    val placement=pastePending
    LaunchedEffect(placement){
        if(placement==null)return@LaunchedEffect
        // A ghost initially sits on its source. No MIDI is changed, and no expensive
        // plan is needed until the user actually picks a destination.
        if(placement.atSource){
            pasteCheck=PasteCheck(placement,null,null)
            return@LaunchedEffect
        }
        val snapshot=model
        val result=withContext(Dispatchers.Default){runCatching<MidiPastePlan?>{
            val p=placement
            require(p.snapshot===snapshot){"Project changed; place a fresh copy"}
            require(snapshot.tracks.firstOrNull{it.id==p.targetTrackId}?.channelNumbers?.isNotEmpty()==true){"Place a copy on a MIDI channel"}
            if(p.clip!=null){p.snapshot.validateClipPaste(p.clip,p.targetTrackId,p.tick);null}
            else{
                val c=requireNotNull(p.notes)
                val plan=p.snapshot.planPaste(c,p.targetTrackId,p.tick,p.key,timeline=p.timeline,ownerClipId=p.ownerClipId)
                // Check every actual note endpoint, not the whole frame including empty rows.
                val neutral=snapshot.tracks.filter{it.channelNumbers.isEmpty()}.mapTo(HashSet()){it.id}
                require(plan.destinationTrackIds.none{it in neutral}){"Choose MIDI channel tracks for all copied notes"}
                plan
            }
        }}
        if(pastePending===placement)pasteCheck=PasteCheck(placement,result.exceptionOrNull()?.let{it.message?:"Invalid paste location"},result.getOrNull())
    }
    fun confirmPaste(){
        val p=pastePending?:return;val check=pasteCheck?:return
        if(check.request!==p||p.atSource||check.error!=null||recording||editBusy||transportPending||p.snapshot!==model||p.timeline!=songView)return
        var inserted=emptyList<MidiNote>();var created:Long?=null
        update(after={ok->if(ok){
            if(created!=null){selectedArrangementClip=p.targetTrackId to created!!;selection=emptySet()}
            else {selection=inserted.map{it.onEventId}.toSet();selectionFrame=null}
            message=if(created!=null)"Clip pasted." else "Pasted ${inserted.size} notes."
            cancelPaste()
        }}){
            require(editor.project===p.snapshot){"Project changed. Place the copy again."}
            if(p.clip!=null)created=editor.pasteClip(p.clip,p.targetTrackId,p.tick)
            else inserted=editor.pasteFrame(requireNotNull(check.plan))
        }
    }
    fun snapSelected(){
        if(grid==0L){dialog=EditorDialog.SNAP;return}
        val ids=selection;val step=grid;val bounds=clipBounds();val owner=if(songView)null else selectedClipId
        update{
            checkClipNotes(editor.project,ids,bounds)
            // The visible grid and exact form use project time on both screens. The MIDI
            // core maps each complete note back into its own clip and validates the range.
            editor.snapFrame(ids,step,timeline=true,ownerClipId=owner)
        };contextTarget=null
    }
    fun deleteSelected(){
        val ids=selection;val bounds=clipBounds();val inArrangement=songView
        update(after={ok->if(ok)selection=selection-ids}){checkClipNotes(editor.project,ids,bounds);editor.deleteFrame(ids,timeline=inArrangement)}
        contextTarget=null
    }
    fun requireRawPedal(project:MidiProject,ch:Int){
        require(!project.hasRecordedPedal(ch)){"Recorded pedal stays attached to its take"}
        val pedal=project.sustainTrackForChannel(ch)
        require(pedal==null||project.clipLayout.none{it.trackId==pedal}){"Edit the arranged sustain clip instead"}
    }
    fun ccEdit(p:CcPoint?,tick:Long,v:Int,done:(Boolean)->Unit={}){
        val id=track.id;val ch=channel;val pedalClip=if(automationView)activeClip()else null;val bounds=if(pedalClip!=null)clipBounds() else null
        changed({ok->if(ok&&!playing&&channel==ch)engine.controlChange(ch,64,v);done(ok)}){
            require(bounds==null || (tick in bounds.first until bounds.last && (p==null || p.tick in bounds.first until bounds.last))){"Pedal point is outside this clip"}
            require(p==null || !editor.project.isRecordedTake(p.trackId)){"Recorded pedal belongs to its take"}
            if(pedalClip==null)requireRawPedal(editor.project,ch)
            if(p==null&&pedalClip==null)require(editor.project.controlIndex.query(ch,64,tick,tick).none{editor.project.isRecordedTake(it.trackId)}){"A recorded pedal point already occupies this time"}
            if(p==null && pedalClip!=null)editor.setClipPedal(id,pedalClip.id,tick,v)
            else if(p==null)editor.setBackingPedalPoint(id,ch,tick,v)
            else editor.moveControlPoint(p.trackId,p.id,tick,v)
        }
        ccSelected=null;sustainSelected=null
    }
    fun deleteCc(p:CcPoint){
        val ch=channel;val raw=(if(automationView)activeClip()else null)==null
        update{
            if(raw)requireRawPedal(editor.project,ch)
            require(!editor.project.isRecordedTake(p.trackId)){"Recorded pedal belongs to its take"}
            editor.deleteControlPoint(p.trackId,p.id)
        }
        ccSelected=null;sustainSelected=null
    }
    fun addSustain(start:Long,end:Long,done:(Boolean)->Unit){
        if(recording||protectedInlinePedal){done(false);return}
        val id=track.id;val ch=channel
        changed(done){requireRawPedal(editor.project,ch);editor.insertSustainSpan(id,ch,start,end)}
        sustainSelected=null
    }
    fun editSustain(hold:SustainHold,start:Long,end:Long,done:(Boolean)->Unit){
        if(recording||protectedInlinePedal){done(false);return}
        changed(done){requireRawPedal(editor.project,hold.channel);editor.moveSustainHold(hold,start,end)}
        sustainSelected=null
    }
    fun deleteSustain(){
        if(recording||protectedInlinePedal)return
        val hold=sustainSelected?:return
        update(after={ok->if(ok)sustainSelected=null}){requireRawPedal(editor.project,hold.channel);editor.deleteSustainHold(hold)}
    }
    fun applyLivePedal(owner:InputSource,value:Int,atNs:Long){
        pedalOwners.remove(owner);pedalOwners[owner]=value
        livePedalOverride=value
        val out=if(recording)recordChannel?:channel else channel
        engine.controlChange(out,64,value)
        if(recording){takeControls.add(RecordedControl(recordTrackId?:trackId,out,clockTick(atNs),64,value));takeDirty[0]=true}
    }
    fun togglePedal() {
        val effective=livePedalOverride?:model.playbackView().channelStateAt(channel,clockTick()).sustain
        applyLivePedal(InputSource.TOUCH,if(effective>=64)0 else 127,System.nanoTime())
    }
    fun releaseHardware(incoming:Int?,resetPedal:Boolean,atNs:Long){
        fun matches(s:InputSource)=s is InputSource.Hardware && (incoming==null||s.incomingChannel==incoming)
        for((voice,n) in held.toMap())for((source,count) in n.counts.filterKeys(::matches))repeat(count){releaseOwner(voice,source,atNs)}
        if(resetPedal && pedalOwners.keys.any(::matches)){
            val effectiveOwner=pedalOwners.keys.last()
            pedalOwners.keys.removeAll(::matches)
            if(matches(effectiveOwner)){
                val out=if(recording)recordChannel?:channel else channel
                livePedalOverride=pedalOwners.values.lastOrNull()
                val tick=clockTick(atNs)
                val restore=livePedalOverride?:model.playbackView().channelStateAt(out,tick).sustain
                engine.controlChange(out,64,restore)
                if(recording){takeControls.add(RecordedControl(recordTrackId?:trackId,out,tick,64,restore));takeDirty[0]=true}
            }
        }
    }
    val hardwareReceive by rememberUpdatedState<(CapturedMidi)->Unit>(receive@{m->
        // A pre-arm message, including an old release, must not alter a new take.
        if(m.nanos<hardwareCutoff[0])return@receive
        if(m.isFlush){releaseHardware(null,true,m.nanos);return@receive}
        val incoming=m.status and 15
        val source=InputSource.Hardware(incoming)
        when(m.status and 0xf0){
            0x90 -> if(m.d2==0)noteUp(m.d1,source,m.nanos) else if(ready)noteDownChannel(m.d1,m.d2,channel,source,m.nanos)
            0x80 -> noteUp(m.d1,source,m.nanos)
            0xb0 -> when(m.d1){
                64 -> applyLivePedal(source,m.d2,m.nanos)
                123 -> releaseHardware(incoming,false,m.nanos) // All notes off respects sustain.
                120 -> releaseHardware(incoming,true,m.nanos)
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
    LaunchedEffect(recording){
        if(recording)while(isActive){delay(250);if(takeDirty[0]||held.isNotEmpty())checkpointTake()}
    }
    LaunchedEffect(transport,playing,recording){
        if(!playing&&!recording)return@LaunchedEffect
        var lastText=0L
        while(isActive&&(transport.isPlaying||transportPending)){
            val now=withFrameNanos{it}
            if(transportPending)continue // Old transport position is not a valid post-seek result.
            val tick=transport.positionTick
            if(playheadState.longValue!=tick)playheadState.longValue=tick
            if(now-lastText>=250_000_000L){slowTick.longValue=tick;lastText=now}
            // Following is opt-in; never jump the viewport during ordinary pan/zoom/edit.
            val displayTick=if(songView)tick else tick-(activeClip()?.offset?:0L)
            if(latestFollow&&displayTick>=viewLeft()+viewSpan()*9/10){
                if(songView)changeArrangement((displayTick-viewSpan()/6).coerceAtLeast(0),arrangementSpan)
                else if(automationView)changeAutomation(automationViewport.value.copy(left=(displayTick-viewSpan()/6).coerceAtLeast(0).toDouble()))
                else changeRoll(rollViewport.value.copy(left=(displayTick-viewSpan()/6).coerceAtLeast(0).toDouble()))
            }
        }
        if(recording){currentStop(false);message="Recording ended."}
        else if(playing){
            val ended=transport.lastError==null&&(transport.positionTick==0L||transport.positionTick>=exactPlaybackEnd[0])
            if(ended)currentStop(true)
            else{setCursor(transport.positionTick);playing=false;transportError=transport.lastError}
        }
    }
    val rollMeters=if(songView)emptyList() else {
        val projection=remember(modelPublication){arrangementCache.read(model)}
        val loaded=remember(projection){mutableStateOf(projection.initialMeters(),referentialEqualityPolicy())}
        LaunchedEffect(projection){
            if(loaded.value.isEmpty())loaded.value=withContext(Dispatchers.Default){projection.prepareMeters()}
        }
        loaded.value
    }
    val rollIndex=if(!songView&&!automationView)activeClip()?.let{model.rollNoteIndex(track.id,it.id)}?:noteIndex else noteIndex
    val otherTrackPlayback by produceState<MidiNoteIndex?>(null,modelPublication,ghost,songView,automationView){
        value=null
        if(ghost&&!songView&&!automationView){val snapshot=model;value=withContext(Dispatchers.Default){snapshot.playbackView().noteIndex}}
    }
    BackHandler {if(pastePending!=null)cancelPaste() else if(contextTarget!=null)contextTarget=null else if(drawerExpanded)drawerExpanded=false else backWorkspace()}
    BoxWithConstraints(Modifier.fillMaxSize().background(SurfaceDark)) {
    val workspaceWidth=maxWidth
    val density=LocalDensity.current
    val layoutDirection=LocalLayoutDirection.current
    val safeLeftDp=with(density){controlInsets.getLeft(density,layoutDirection).toDp().value}
    val safeRightDp=with(density){controlInsets.getRight(density,layoutDirection).toDp().value}
    val usableWidth=usableWorkspaceDp(workspaceWidth.value,safeLeftDp,safeRightDp)
    val backMeasurer=rememberTextMeasurer()
    val backWidth=with(density){backMeasurer.measure(AnnotatedString("Back"),style=TextStyle(fontSize=13.sp,fontWeight=FontWeight.SemiBold),maxLines=1).size.width.toDp().value+12f}
    val bottomCutout=with(density){WindowInsets.displayCutout.getBottom(density).toDp()}
    val showTransport=showTransportChrome(transportExpanded,recording)
    val transportHeight=if(showTransport)48.dp else 18.dp
    val keyboardRange=(maxHeight-bottomCutout-transportHeight).value.coerceAtLeast(1f)
    val keyboardHeight=allocatePanes(keyboardRange,if(recording)pianoShare else 0f,0f,0f).piano
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Bottom))){
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()){
            // Actual post-inset, post-transport body height. This layout is not affected by
            // an unconsumed safe gesture inset or a screenshot's artificial font density.
            val measuredBodyHeight=maxHeight
            val paneRange=measuredBodyHeight.value.coerceAtLeast(1f)
            val heights=allocatePanes(paneRange,0f,if(velocityOpen&&!automationView&&!songView)veloShare else 0f,
                if(sustainOpen&&!automationView&&!songView)sustainShare else 0f)
            if(debugUi)LaunchedEffect(measuredBodyHeight,velocityOpen,veloShare>=.90f,sustainOpen,showTransport){
                android.util.Log.d("MiniDawGrip","body=${measuredBodyHeight.value}dp paneRange=$paneRange velocity=${heights.velocity} sustain=${heights.sustain} expanded=${veloShare>=.90f}")
            }
            Row(Modifier.fillMaxSize()){
            Box(Modifier.weight(1f).fillMaxHeight()){
            Column(Modifier.fillMaxSize()){
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()){
                    val direction=LocalLayoutDirection.current
                    val safeLeft=controlInsets.getLeft(density,direction).toFloat()
                    val safeRight=controlInsets.getRight(density,direction).toFloat()
                    val leading=if(direction==androidx.compose.ui.unit.LayoutDirection.Ltr)safeLeft else safeRight
                    val widthPx=with(density){maxWidth.toPx()}
                    val available=usableWorkspaceDp(maxWidth.value,with(density){safeLeft.toDp().value},with(density){safeRight.toDp().value})
                    val arrWidth=(widthPx-with(density){arrangementRailDp(available,density.fontScale).dp.toPx()}-leading).coerceAtLeast(1f)
                    val noteWidth=(widthPx-with(density){48.dp.toPx()}-safeLeft).coerceAtLeast(1f)
                    SideEffect{arrangementGridWidth=arrWidth;rollGridWidth=noteWidth}
                    val pasteVisual=pastePending?.let{p->PasteVisual(p.targetTrackId,p.tick,p.key,p.geometry,p.duration,p.clip!=null,
                        pasteCheck?.takeIf{it.request===p}?.let{it.error==null},p.notes?.bounds!=null,(p.notes?.maxKey?:p.originKey)-p.originKey,p.notes?.maxTrackOffset?:0)}
                    if(songView){
                        ArrangementScreen(
                            model=model,cache=arrangementCache,trackId=track.id,selected=selection,leftTick=arrangementLeft,visibleTicks=arrangementSpan,
                            playhead=0L,selectionMode=selectTool,
                            onSelectTrack={id->selectTrack(id);contextTarget=null},
                            onOpenTrack={id->openRoll(id)},onOpenTrackAt={id,tick->openRoll(id,tick)},
                            onSelectNotes={selection=it;selectionFrame=null},onSelectionFrame={selectionFrame=it},
                            onContext={target->
                                if(songView&&dialog==null&&pastePending==null&&!recording&&!transportPending&&!takeCommitPending&&!takeFailure){
                                    if(trackId!=target.trackId)selectTrack(target.trackId)
                                    if(playing)seek(target.tick)else setCursor(target.tick)
                                    selection=target.selection;selectedArrangementClip=target.clip?.let{it.trackId to it.id};contextTarget=EditorContext(target.trackId,target.tick,null,target.targetX,target.targetY,target.clip,target.pasteTick)
                                }
                            },
                            onHydrateClipSelection={clip,ids->
                                if(songView&&dialog==null&&pastePending==null&&contextTarget?.clip==clip&&selectedTimelineClip()==clip){
                                    selection=ids;selectionFrame=null
                                }
                            },
                            onSeek={tick->contextTarget=null;if(!recording)seek(tick)},
                            onPan={delta->contextTarget=null;follow=false;changeArrangement(arrangementLeft+delta,arrangementSpan)},
                            onZoom={follow=false;zoomTime(it)},onAddTrack={dialog=EditorDialog.NEW_TRACK},
                            onAddChannelTrack={ch->if(!recording&&!transportPending&&!takeFailure){channel=ch;dialog=EditorDialog.NEW_CHANNEL_TRACK}},
                            onOpenSustain={ch->if(!recording&&!transportPending&&!takeFailure){channel=ch;openSustainChannel()}},
                            selectedChannel=channel,onDismissContext={contextTarget=null},accessibleMarker={slowTick.longValue},
                            onClipChange=::editClip,
                            onCreateClip={id,tick->
                                createAt(id,tick,true)
                            },
                            onOpenClip={clip,marker->
                                openRoll(clip.trackId,(marker?:clip.startTick)-clip.offset,clip=clip)
                                if(marker!=null&&!songView&&selectedClipId==clip.id){
                                    if(playing)seek(marker)else setCursor(marker)
                                }
                            },
                            recordingPreview={recordedPreview},recordingTrack=recordTrackId,recordingChannel=recordChannel,
                            recordingStartTick=recordOriginTick,
                            interactionLocked=recording||transportPending||editBusy||takeCommitPending||takeFailure,
                            canPaste=hasClipboard,modifier=Modifier.fillMaxSize(),selectedClip=selectedTimelineClip(),
                            onChooseClip={selectedArrangementClip=it?.let{c->c.trackId to c.id}},
                            pasteVisual=pasteVisual,onPlacePaste={id,tick->relocatePaste(id,tick)},editGrid=grid,
                            onResizeExact={selectedTimelineClip()?.let{c->clipTarget=EditorContext(c.trackId,c.startTick,null,.5f,.5f,c);dialog=EditorDialog.CLIP_RESIZE}},
                            onBeginRulerPan={follow=false},
                            onViewportChange={l,v->contextTarget=null;follow=false;changeArrangement(l,v)},
                            playheadProvider={playheadState.longValue}
                        )
                    }else if(automationView){
                        val snapshot=model
                        val pedalClip=activeClip()
                        val pedalChannel=channel
                        val mixedProjected=mixedHasTake
                        val laneIndex=if(mixedProjected){
                            val prepared=remember(modelPublication){mutableStateOf<MidiControlIndex?>(null)}
                            LaunchedEffect(modelPublication){prepared.value=withContext(Dispatchers.Default){snapshot.playbackView().controlIndex}}
                            prepared.value
                        }else controlIndex
                        if(laneIndex==null)Text("Loading pedal preview…",color=TextMuted,modifier=Modifier.align(Alignment.Center))
                        else Cc64Automation(Modifier.fillMaxSize(),laneIndex,modelPublication,channel,automationViewport,model.ppq,
                            model.geometryEndTicks,grid,rollMeters,color,ccSelected,
                            !recording&&!transportPending&&!mixedProjected,{playheadState.longValue-(activeClip()?.offset?:0L)},
                            onSeek={seek(activeClip()?.timelineAt(it)?:it)},onSelect={ccSelected=it},onEdit={point,tick,value,done->
                                ccEdit(point,tick,value){ok->done(ok,modelPublication)}
                            },onViewportChanged={follow=false},timeBounds=clipBounds(),isPointEditable={id->!snapshot.isRecordedTake(id)},
                            timelineOffset=pedalClip?.offset?:0L,
                            // Cc64Automation resolves this exact audible initial value on its worker.
                            initialValue={source->snapshot.playbackView().controlIndex.valueAt(pedalChannel,64,pedalClip?.timelineAt(source)?:source)},displayOnly=mixedProjected)
                    }else{
                        PianoRollCanvas(
                            modifier=Modifier.fillMaxSize(),index=rollIndex,trackId=track.id,ghost=ghost,otherTrackPlayback=otherTrackPlayback,selected=selection,color=color,
                            viewport=rollViewport,ppq=model.ppq,duration=model.durationTicks,grid=grid,
                            timeBounds=clipBounds(),sourceOwner=activeClip()?.let{it.sourceStart..it.sourceEnd},
                            isOwnedCopy={ownedCopy(model,it)},
                            playheadProvider={playheadState.longValue-(activeClip()?.offset?:0L)},selectTool=selectTool,editable=!recording&&!editBusy&&!transportPending,interaction=interaction,
                            onSeek={tick->contextTarget=null;if(!recording)seek(activeClip()?.timelineAt(tick)?:tick)},
                            onAdd={k,t->contextTarget=null;selection=emptySet();selectionFrame=null;if(!recording)addNote(k,t)},
                            onSelect={selection=it;selectionFrame=null;contextTarget=null},onSelectionFrame={selectionFrame=it},
                            onTransform={ids,dt,dk,part,done->contextTarget=null
                                if(!recording){
                                    val bounds=clipBounds()
                                    changed({ok->
                                        if(ok&&part!=NoteTransform.MOVE&&ids.size==1)model.noteIndex.byId(ids.first())?.let{lastNoteDuration=(it.endTick-it.startTick).coerceAtLeast(1L)}
                                        done(ok)
                                    }){
                                        if(bounds!=null)for(id in ids){
                                            val n=requireNotNull(editor.project.noteIndex.byId(id))
                                            if(ownedCopy(editor.project,n))continue
                                            val newStart=if(part==NoteTransform.RIGHT)n.startTick else Math.addExact(n.startTick,dt)
                                            val newEnd=if(part==NoteTransform.LEFT)n.endTick else Math.addExact(n.endTick,dt)
                                            require(n.startTick>=bounds.first&&n.endTick<=bounds.last&&newStart>=bounds.first&&newEnd<=bounds.last&&newEnd>=newStart){"This edit would cross the clip boundary"}
                                        }
                                        editor.transformFrame(ids,dt,dk,part)
                                    }
                                }else done(false)},
                            onManipulate={contextTarget=null;follow=false},
                            onHold={tick,key,x,y->contextTarget=EditorContext(track.id,tick,key,x,y)},
                            onPreview={contextTarget=null;preview(it)},
                            onViewportChanged={contextTarget=null;follow=false;savedRolls[track.id]=rollViewport.value},
                            meters=rollMeters,
                            recordedPreview={recordedPreview},timelineOffset=activeClip()?.offset?:0L,velocityVisible=velocityOpen,
                            pasteVisual=pasteVisual,onPlacePaste={tick,key->relocatePaste(track.id,tick,key)},onResizeExact={dialog=EditorDialog.NOTES}
                        )
                    }
                    contextTarget?.let{target->
                        val items=buildList{
                            if(selection.isNotEmpty()&&(!songView||target.clip==null)){
                                add(MenuAction("Copy",enabled=!recording){copySelected()})
                                if(!songView)add(MenuAction("Length",enabled=!recording){contextTarget=null;dialog=EditorDialog.LENGTH})
                                add(MenuAction("Delete",enabled=!recording){deleteSelected()})
                                add(MenuAction("Snap",enabled=!recording){snapSelected()})
                            }
                            if(hasClipboard && hasChannel(target.trackId) && model.pedalLaneForTrack(target.trackId)==null)add(MenuAction("Paste",enabled=!recording){beginPaste(target.trackId,target.pasteTick?.let{t->val off=if(songView)0L else activeClip()?.offset?:0L; snapTo((t+off).coerceAtLeast(0L),grid)-off}?:target.tick,target.key)})
                            if(songView){
                                val clip=target.clip
                                if(clip!=null){
                                    add(MenuAction("Edit",enabled=!recording){
                                        val current=selectedTimelineClip()
                                        val latest=contextTarget
                                        if(current!=null&&latest!=null&&latest.clip==current)openRoll(current.trackId,
                                            latest.tick.coerceIn(current.startTick,current.endTick-1)-current.offset,
                                            preserveSelection=true,clip=current)
                                    })
                                    if(model.pedalLaneForTrack(clip.trackId)==null)add(MenuAction("Copy clip",enabled=!recording){
                                        if(contextTarget==target&&selectedTimelineClip()==clip)copyTimelineClip(clip)
                                    })
                                }
                                if(clip==null&&hasChannel(target.trackId))
                                    add(MenuAction("+ New clip",enabled=!recording&&!editBusy){if(contextTarget==target)createAt(target.trackId,target.tick,true)})
                                if(clip!=null){
                                    if(target.tick>clip.startTick&&target.tick<clip.endTick)
                                        add(MenuAction("Split here",enabled=!recording&&!editBusy){if(contextTarget==target&&selectedTimelineClip()==clip)editClip(ClipEdit.Split(clip.trackId,clip.id,target.tick))})
                                    add(MenuAction("Split clip",enabled=!recording&&!editBusy&&clip.endTick-clip.startTick>=2){if(contextTarget==target&&selectedTimelineClip()==clip){clipTarget=target;contextTarget=null;dialog=EditorDialog.CLIP_SPLIT}})
                                    add(MenuAction("Resize clip",enabled=!recording&&!editBusy){if(contextTarget==target&&selectedTimelineClip()==clip){clipTarget=target;contextTarget=null;dialog=EditorDialog.CLIP_RESIZE}})
                                    add(MenuAction("Delete clip",enabled=!recording&&!editBusy){if(contextTarget==target&&selectedTimelineClip()==clip){contextTarget=null;update{editor.deleteClip(clip.trackId,clip.id)}}})
                                    add(MenuAction("Move clip",enabled=!recording&&!editBusy){if(contextTarget==target&&selectedTimelineClip()==clip){clipTarget=target;contextTarget=null;dialog=EditorDialog.CLIP_MOVE}})
                                }
                                if(clip!=null && selection.isNotEmpty())add(MenuAction("Notes",enabled=!recording){contextTarget=null;dialog=EditorDialog.TOOLS_MENU})
                                add(MenuAction("More",enabled=!recording){contextTarget=null;dialog=EditorDialog.TRACK_MENU})
                            }else{
                                if(selection.isEmpty()&&target.key!=null)add(MenuAction("Add note",enabled=!recording){addNote(target.key,target.tick);contextTarget=null})
                                if(selection.isNotEmpty())add(MenuAction("Edit",enabled=!recording){contextTarget=null;dialog=EditorDialog.NOTES})
                                add(MenuAction("More"){contextTarget=null;dialog=EditorDialog.TOOLS_MENU})
                            }
                        }
                        ContextStrip(target.x,target.y,items,songView,Modifier.fillMaxSize())
                    }
                    pastePending?.let{p->
                        val check=pasteCheck?.takeIf{it.request===p}
                        Column(Modifier.align(Alignment.BottomCenter).windowInsetsPadding(controlInsets.only(WindowInsetsSides.Horizontal))
                            .background(Panel,RoundedCornerShape(8.dp)).border(.5.dp,Line,RoundedCornerShape(8.dp))
                            .padding(horizontal=2.dp),horizontalAlignment=Alignment.CenterHorizontally){
                            // A short one-row action strip leaves the actual piano-roll ghost visible.
                            // Only explain real errors or the neutral original position, not transient work.
                            val issue=check?.error?:if(p.atSource)"Tap or drag to move copy" else null
                            if(issue!=null)Text(issue,Modifier.padding(horizontal=6.dp).semantics{liveRegion=LiveRegionMode.Polite},
                                fontSize=11.sp,color=TextMuted,maxLines=2,overflow=TextOverflow.Ellipsis)
                            Row(Modifier.horizontalScroll(rememberScrollState()),verticalAlignment=Alignment.CenterVertically){
                                Control("Cancel","Cancel paste",onClick=::cancelPaste)
                                Control("Position","Set paste position",onClick={dialog=EditorDialog.PASTE_POSITION})
                                Control("Place","Confirm paste",enabled=!p.atSource&&check!=null&&check.error==null&&!editBusy,onClick=::confirmPaste)
                            }
                        }
                    }
                }
                if(!songView&&!automationView && sustainOpen){
                    val displayClip=activeClip()
                    val timelineView=remember(displayClip){derivedStateOf{
                        val v=rollViewport.value
                        v.copy(left=displayClip?.let{v.left+it.offset}?:v.left)
                    }}
                    Box(Modifier.fillMaxWidth().height(heights.sustain.dp)){
                        // A recorded take or arranged pedal can contribute synthetic boundaries and
                        // shifted events. Render what plays; never pass derived IDs into source edits.
                        val laneIndex=if(protectedInlinePedal){
                            val snapshot=model
                            // New revision owns a new slot immediately. Old projected data never
                            // becomes an editable fallback while the replacement is being prepared.
                            val prepared=remember(modelPublication){mutableStateOf<MidiControlIndex?>(null)}
                            LaunchedEffect(modelPublication){prepared.value=withContext(Dispatchers.Default){snapshot.playbackView().controlIndex}}
                            prepared.value
                        }else controlIndex
                        if(laneIndex==null)Text("Loading pedal preview…",color=TextMuted,
                            modifier=Modifier.align(Alignment.Center).semantics{liveRegion=LiveRegionMode.Polite})
                        else SustainCanvas(Modifier.fillMaxSize(),laneIndex,channel,color,timelineView,
                            model.ppq,grid,{interaction.scrub.value?.let{displayClip?.timelineAt(it)?:it}?:playheadState.longValue},sustainSelected,!recording&&!editBusy&&!transportPending&&!protectedInlinePedal,
                            onAdd=::addSustain,onSelect={sustainSelected=it},onEdit=::editSustain,
                            projectedReadOnly=protectedInlinePedal,onInspect={dialog=EditorDialog.CC_MENU},timeBounds=displayClip?.let{it.startTick..it.endTick})
                        PaneGrip(if(protectedInlinePedal)"View" else "CC64","Sustain options",Modifier.align(Alignment.CenterStart).windowInsetsPadding(controlInsets.only(WindowInsetsSides.Start)).width(48.dp).fillMaxHeight(),
                            paneRange,{sustainShare=(sustainShare+it).coerceIn(.10f,.62f)},{dialog=EditorDialog.CC_MENU})
                        HorizontalDivider(Modifier.align(Alignment.TopCenter),color=Line)
                    }
                }
                if(!songView&&!automationView&&velocityOpen){
                    Box(Modifier.fillMaxWidth().height(heights.velocity.dp)){
                        VelocityCanvas(Modifier.fillMaxSize(),rollIndex,track.id,selection,color,rollViewport,
                            model.ppq,{interaction.scrub.value?:playheadState.longValue-(activeClip()?.offset?:0L)},interaction,!recording&&!editBusy&&!transportPending,onEdit={ids,v,done->if(!recording){val bounds=clipBounds();changed(done){
                                checkClipNotes(editor.project,ids,bounds)
                                editor.editNotes(ids.mapNotNull(editor.project.noteIndex::byId)){it.copy(velocity=v)}
                            }}else done(false)},onSelect={selection=it;selectionFrame=null},timelineOffset=activeClip()?.offset?:0L,timeBounds=clipBounds(),isOwnedCopy={ownedCopy(model,it)})
                        HorizontalDivider(Modifier.align(Alignment.TopCenter),color=Line)
                    }
                }
            }
            // Controls sit in the existing keyboard/value gutter. Neither one displaces the
            // grid, masks ruler taps, nor changes the pitch range when the lane is closed.
            if(!songView){
                // A closed velocity grip belongs to the note rail, never to the inline
                // sustain lane. With velocity open, its entire target fits the actual lane.
                // Padding keeps the pointer node stable while the lane opens or closes.
                val velocityGripBottom=if(velocityOpen)0.dp else heights.sustain.dp
                val velocityGripHeight=if(velocityOpen)heights.velocity.dp
                    else minOf(48.dp,(paneRange-heights.sustain).coerceAtLeast(0f).dp)
                if(!automationView)VelocityRailGrip(Modifier.align(AbsoluteAlignment.BottomLeft)
                    .padding(bottom=velocityGripBottom)
                    .windowInsetsPadding(controlInsets.only(WindowInsetsSides.Left)).width(48.dp)
                    .height(velocityGripHeight), velocityOpen,heights.velocity/paneRange,paneRange,
                    onChange={share->contextTarget=null;velocityOpen=share>0f;if(velocityOpen)veloShare=share.coerceIn(.10f,.95f)},
                    onTap={if(velocityOpen)dialog=EditorDialog.VELOCITY_MENU else {contextTarget=null;veloShare=.27f;velocityOpen=true}})
            }
            SettingsDrawerHandle(drawerExpanded,Modifier.align(AbsoluteAlignment.CenterRight)
                .then(if(drawerExpanded) Modifier else Modifier.windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Right)))){
                drawerExpanded=!drawerExpanded;contextTarget=null
            }
            if(!showTransport)Box(Modifier.align(Alignment.BottomEnd).windowInsetsPadding(controlInsets.only(WindowInsetsSides.End)).size(48.dp)
                .semantics{contentDescription="Show transport"}.dawFocusOutline().clickable(role=Role.Button){transportExpanded=true},contentAlignment=Alignment.Center){
                DawIcon(DawGlyph.CHEVRON_UP,Modifier.size(18.dp),DawChrome.Muted)
            }
            }
            if(drawerExpanded){
                val endInset=if(layoutDirection==androidx.compose.ui.unit.LayoutDirection.Ltr)safeRightDp else safeLeftDp
                val drawerWidth=(inspectorContentDp(usableWidth,density.fontScale)+endInset).dp.coerceAtMost(workspaceWidth)
                ChannelSettingsDrawer(Modifier.width(drawerWidth).fillMaxHeight().windowInsetsPadding(controlInsets.only(WindowInsetsSides.End)),
                    controlIndex,channel,slowTick,recording||transportPending||takeCommitPending||takeFailure,
                    onProgram={dialog=EditorDialog.PROGRAM},onVolume={dialog=EditorDialog.VOLUME},onPan={dialog=EditorDialog.PAN},
                    existingChannels=track.channelNumbers.toList(),onFocusChannel={next->
                        if(next in track.channelNumbers&&next!=channel&&!recording){
                            releaseHeld(silenceBacking=!playing);channel=next;ccSelected=null;sustainSelected=null
                        }
                    },
                    onSustain={drawerExpanded=false;openSustainChannel()},onInput={dialog=EditorDialog.MIDI_INPUT},
                    onGrid={dialog=EditorDialog.SNAP},onProject={dialog=EditorDialog.PROJECT_MENU})
            }
            }
            if(message.isNotBlank()){
                LaunchedEffect(message){delay(2400);message=""}
                Text(message,Modifier.align(Alignment.BottomCenter).padding(6.dp)
                    .background(Color(0xFF1C1C1E),RoundedCornerShape(6.dp)).padding(horizontal=10.dp,vertical=5.dp)
                    .semantics{liveRegion=LiveRegionMode.Polite},color=Color.White,fontSize=12.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
            }
        }
        if(showTransport) Box(Modifier.fillMaxWidth().background(SurfaceDark).height(48.dp)){
            Box(Modifier.align(Alignment.Center).fillMaxWidth().height(34.dp).background(Chrome))
            HorizontalDivider(Modifier.align(Alignment.TopCenter),color=ChromeBorder,thickness=.5.dp)
            val compactTransport=transportNeedsScroll(usableWidth,backWidth,songView)
            // When too narrow, scroll the actual transport rather than squeezing or
            // dropping buttons. The same controls and project state remain mounted.
            Row(Modifier.fillMaxSize().windowInsetsPadding(controlInsets.only(WindowInsetsSides.Horizontal))
                .semantics{contentDescription="Transport controls"}
                .then(if(compactTransport)Modifier.horizontalScroll(rememberScrollState()) else Modifier),verticalAlignment=Alignment.CenterVertically){
                TransportAction(TransportIcon.BACK,if(songView)"Back to projects" else "Back to arrangement",onClick=::backWorkspace)
                Box((if(compactTransport)Modifier.width(48.dp)else Modifier.weight(1f)).fillMaxHeight().liftGesture(1,"Hide transport"){if(!recording&&!transportPending)transportExpanded=false}.padding(horizontal=4.dp),
                    contentAlignment=Alignment.CenterStart){
                    Column{
                        Box(Modifier.width(26.dp).height(2.dp).background(TextMuted,RoundedCornerShape(1.dp)))
                        Spacer(Modifier.height(2.dp))
                        // No permanent track + bar-range caption: the ruler owns
                        // location. Keep real operation states and the project title.
                        val status=when{
                            transportPending->"Preparing…"
                            editBusy->"Saving…"
                            recording->"Recording"
                            songView->model.name
                            automationView->"Sustain Pedal · Ch ${channel+1}"
                            else->null
                        }
                        if(status!=null)Text(status,fontSize=12.sp,color=Color.White,fontWeight=FontWeight.Medium,
                            maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                }
                if(!songView)Box(Modifier.size(48.dp)
                    .liftGesture(1,if(automationView)"Swipe down to close sustain editor" else "Swipe down to close piano roll",::backWorkspace),
                    contentAlignment=Alignment.Center){
                    Box(Modifier.width(16.dp).height(2.dp).background(DawChrome.Ink,RoundedCornerShape(1.dp)))
                }
                TransportAction(if(playing&&!recording)TransportIcon.PAUSE else TransportIcon.PLAY,
                    if(playing&&!recording)"Pause playback" else "Play project",active=playing&&!recording,enabled=!recording&&!transportPending&&!editBusy,
                    status=transportError,
                    onClick={if(playing)stop()else startPlay()})
                TransportAction(TransportIcon.STOP,"Stop and rewind",onClick={stop(true)})
                TransportAction(TransportIcon.RECORD,if(recording)"Stop live recording" else "Live record MIDI",active=recording,enabled=!transportPending&&!editBusy&&(recording||hasRecordTarget),onClick={if(recording)stop()else if(takeFailure)dialog=EditorDialog.TAKE_RECOVERY else startRecord()})
                TempoChip(model,slowTick,enabled=!recording,onClick={dialog=EditorDialog.TEMPO})
                TransportAction(TransportIcon.TOOLS,"Editing tools",enabled=!transportPending&&!takeCommitPending,active=selectTool||(!songView&&(velocityOpen||sustainOpen||recording)),onClick={contextTarget=null;dialog=EditorDialog.TOOLS_MENU})
                TransportAction(TransportIcon.MORE,"Project menu",enabled=!transportPending&&!takeCommitPending,onClick={contextTarget=null;dialog=EditorDialog.PROJECT_MENU})
            }
        }
        else DirectionGrip(
            modifier=Modifier.fillMaxWidth().height(18.dp).background(Chrome)
                .windowInsetsPadding(controlInsets.only(WindowInsetsSides.Horizontal)),
            description="Swipe up to restore transport",direction=-1,label=null,
            onActivate={transportExpanded=true}
        )
        if(recording){
            Row(Modifier.fillMaxWidth().height(keyboardHeight.dp).background(SurfaceDark)
                .windowInsetsPadding(controlInsets.only(WindowInsetsSides.Horizontal))){
                PaneGrip(midiKeyName(keyboardBase),"Keyboard options",Modifier.width(48.dp).fillMaxHeight(),keyboardRange,
                    {pianoShare=(pianoShare+it).coerceIn(.10f,.62f)},{dialog=EditorDialog.KEYBOARD_MENU})
                KeyboardPad(Modifier.weight(1f).fillMaxHeight(),keyboardBase,if(fixedVelocity)defaultVelocity else null,
                    ::noteDown,{noteUp(it)},activeColor=color)
            }
        }
    }
    }

    val dialogTick=if(dialog!=null)remember(dialog){cursorTick()}else 0L
    val channelState=if(dialog!=null)remember(model,channel,dialogTick){model.playbackView().channelStateAt(channel,dialogTick)}else null
    fun askRemove(ch:Int?){
        if(recording||editBusy||transportPending||takeCommitPending||takeFailure)return
        if(ch!=null&&ch !in track.channelNumbers || ch==null&&model.tracks.size==1&&track.channelNumbers.isEmpty())return
        removeTarget=RemoveTarget(model,track.id,ch,track.name.ifBlank{"Track ${trackIndex+1}"},
            if(ch==null)1 else model.tracks.count{ch in it.channelNumbers})
        dialog=EditorDialog.REMOVE_TARGET
    }
    when(dialog){
        EditorDialog.PROJECT_MENU -> ActionMenu("Project",listOf(
            MenuAction("Undo",enabled=canUndo&&!recording){update{editor.undo()};dialog=null},
            MenuAction("Redo",enabled=canRedo&&!recording){update{editor.redo()};dialog=null},
            MenuAction("Export MIDI","Save a .mid file"){dialog=null;resolveTakeThen(onExport)},
            MenuAction("Rename project",enabled=!recording){dialog=EditorDialog.RENAME},
            MenuAction("Tempo","BPM and tempo changes",enabled=!recording){dialog=EditorDialog.TEMPO},
            MenuAction(if(metronome)"Metronome on" else "Metronome off"){metronome=!metronome;transport.setMetronome(metronome);dialog=null}
        ),{dialog=null})
        EditorDialog.TOOLS_MENU -> ActionMenu(if(songView)"Arrangement tools" else if(automationView)"Sustain Pedal" else "Piano roll tools",buildList{
            if(automationView){
                if(mixedHasTake)add(MenuAction("Playback view","Recorded pedal stays attached to its take",enabled=false){})
                else {
                add(MenuAction("Edit CC64 values"){dialog=EditorDialog.CC_LIST})
                add(MenuAction("Add pedal point"){ccSelected=null;dialog=EditorDialog.CC_LIST})
                if(ccSelected!=null)add(MenuAction("Delete selected point"){ccSelected?.let(::deleteCc);dialog=null})
                add(MenuAction("Pedal on at cursor"){ccEdit(null,if(automationView)sourceCursor()else cursorTick(),127);dialog=null})
                add(MenuAction("Pedal off at cursor"){ccEdit(null,if(automationView)sourceCursor()else cursorTick(),0);dialog=null})
                }
            }else{
            add(MenuAction(if(selectTool)"Selection mode on" else "Select area","Drag an area or hold and drag",enabled=!recording){selectTool=!selectTool;dialog=null})
            add(MenuAction("Select notes","Choose notes without gestures",enabled=!recording){dialog=EditorDialog.SELECT_LIST})
            if(selection.isNotEmpty()){
                add(MenuAction("Copy ${selection.size} notes",enabled=!recording){copySelected();dialog=null})
                if(!songView)add(MenuAction("Set note length",enabled=!recording){dialog=EditorDialog.LENGTH})
                add(MenuAction("Snap selection",enabled=!recording){snapSelected();if(dialog!=EditorDialog.SNAP)dialog=null})
                add(MenuAction("Delete selection",enabled=!recording){deleteSelected();dialog=null})
            }
            if(hasClipboard && track.channelNumbers.isNotEmpty() && model.pedalLaneForTrack(track.id)==null){
                add(MenuAction("Paste preview",enabled=!recording){beginPasteAtOrigin();dialog=null})
                add(MenuAction("Paste at cursor",enabled=!recording){beginPaste(track.id,cursorTick()-(if(songView)0L else activeClip()?.offset?:0L));dialog=null})
            }
            if(songView)selectedTimelineClip()?.takeIf{model.pedalLaneForTrack(it.trackId)==null}?.let{c->add(MenuAction("Copy clip",enabled=!recording){copyTimelineClip(c);dialog=null})}
            if(songView) {
                add(MenuAction("Tracks","Open or configure a track"){dialog=EditorDialog.TRACK_LIST})
            } else {
                add(MenuAction("Edit notes","Exact note values",enabled=!recording){dialog=EditorDialog.NOTES})
                add(MenuAction(if(velocityOpen)"Hide velocity" else "Velocity",enabled=!recording){openLane(Lane.VELOCITY);dialog=null})
                add(MenuAction(if(sustainOpen)"Hide sustain" else "Sustain",enabled=!recording){openLane(Lane.SUSTAIN);dialog=null})
                add(MenuAction("Sustain Pedal", "Channel ${channel+1} CC64",enabled=!recording){dialog=null;openSustainChannel()})
                if(recording)add(MenuAction("Keyboard options"){dialog=EditorDialog.KEYBOARD_MENU})
            }
            }
            add(MenuAction("Grid","Snap and note length",enabled=!recording){dialog=EditorDialog.SNAP})
            add(MenuAction("View","Zoom, position and navigation"){dialog=EditorDialog.VIEW_MENU})
        },{dialog=null})
        EditorDialog.TRACK_LIST -> ActionMenu("Tracks",model.tracks.map{t->MenuAction(t.name.ifBlank{"Track ${model.tracks.indexOf(t)+1}"},"Open piano roll"){dialog=null;openRoll(t.id)}}, {dialog=null})
        EditorDialog.TRACK_MENU -> ActionMenu(track.name.ifBlank{"Track ${trackIndex+1}"},buildList{
            if(track.channelNumbers.isNotEmpty())add(MenuAction("New clip","One bar at the selected grid line"){createAt(track.id,cursorTick())})
            add(MenuAction("Track properties","Rename or reorder"){dialog=EditorDialog.TRACK})
            if(channel in track.channelNumbers){
                add(MenuAction("Instrument",presetName(channel,controlIndex.stateAt(channel,0L).program,controlIndex.soundingBankAt(channel,0L))){dialog=EditorDialog.PROGRAM})
                add(MenuAction("Volume","CC7 · ${channelState!!.volume}"){dialog=EditorDialog.VOLUME})
                add(MenuAction("Pan","CC10 · ${channelState!!.pan}"){dialog=EditorDialog.PAN})
                add(MenuAction("Delete channel ${channel+1}",enabled=!recording&&!editBusy){askRemove(channel)})
            }
            add(MenuAction("Delete track",enabled=!recording&&!editBusy&&(model.tracks.size>1||track.channelNumbers.isNotEmpty())){askRemove(null)})
        },{dialog=null})
        EditorDialog.VIEW_MENU -> ActionMenu("View",buildList{
            add(MenuAction("Zoom in"){zoomTime(-1);dialog=null})
            add(MenuAction("Zoom out"){zoomTime(1);dialog=null})
            add(MenuAction("Move timeline left"){follow=false;if(songView)changeArrangement(arrangementLeft-arrangementSpan/2,arrangementSpan)else if(automationView)changeAutomation(automationViewport.value.copy(left=automationViewport.value.left-automationViewport.value.span/2)) else changeRoll(rollViewport.value.copy(left=rollViewport.value.left-rollViewport.value.span/2));dialog=null})
            add(MenuAction("Move timeline right"){follow=false;if(songView)changeArrangement(arrangementLeft+arrangementSpan/2,arrangementSpan)else if(automationView)changeAutomation(automationViewport.value.copy(left=automationViewport.value.left+automationViewport.value.span/2)) else changeRoll(rollViewport.value.copy(left=rollViewport.value.left+rollViewport.value.span/2));dialog=null})
            if(!songView&&!automationView){
                add(MenuAction("Higher notes"){changeRoll(rollViewport.value.copy(top=rollViewport.value.top+12));dialog=null})
                add(MenuAction("Lower notes"){changeRoll(rollViewport.value.copy(top=rollViewport.value.top-12));dialog=null})
                add(MenuAction("Larger keys"){changeRoll(rollViewport.value.transform(.5,.5,.5,.5,1.0,1.45,model.ppq,model.durationTicks));dialog=null})
                add(MenuAction("Smaller keys"){changeRoll(rollViewport.value.transform(.5,.5,.5,.5,1.0,1/1.45,model.ppq,model.durationTicks));dialog=null})
                add(MenuAction(if(ghost)"Hide other tracks" else "Show other tracks"){ghost=!ghost;dialog=null})
            }
            add(MenuAction("Go to playhead"){val t=((if(songView)cursorTick() else sourceCursor())-viewSpan()/3).coerceAtLeast(0);if(songView)changeArrangement(t,arrangementSpan)else if(automationView)changeAutomation(automationViewport.value.copy(left=t.toDouble()))else changeRoll(rollViewport.value.copy(left=t.toDouble()));dialog=null})
            add(MenuAction(if(follow)"Stop following playhead" else "Follow playhead"){follow=!follow;dialog=null})
            add(MenuAction("Seek to tick",enabled=!recording){dialog=EditorDialog.SEEK})
        },{dialog=null})
        EditorDialog.KEYBOARD_MENU -> ActionMenu("Keyboard",listOf(
            MenuAction("Lower octave",enabled=keyboardBase>=12){releaseHeld(silenceBacking=!playing);keyboardBase-=12;dialog=null},
            MenuAction("Higher octave",enabled=keyboardBase<=96){releaseHeld(silenceBacking=!playing);keyboardBase+=12;dialog=null},
            MenuAction("Toggle sustain pedal"){togglePedal();dialog=null},
            MenuAction("Touch velocity","Fixed or position based"){dialog=EditorDialog.RECORD_VELOCITY},
            MenuAction("Play note","Accessible note input"){dialog=EditorDialog.PLAY_NOTE},
            MenuAction("MIDI input","Connect hardware",enabled=!recording){dialog=EditorDialog.MIDI_INPUT}
        ),{dialog=null})
        EditorDialog.VELOCITY_MENU -> ActionMenu("Velocity",listOf(
            MenuAction("Expand velocity"){veloShare=.95f;dialog=null},
            MenuAction("Restore velocity height"){veloShare=.27f;dialog=null},
            MenuAction("Exact velocity values"){dialog=EditorDialog.NOTES},
            MenuAction("Hide velocity lane"){velocityOpen=false;dialog=null}
        ),{dialog=null})
        EditorDialog.CC_MENU -> if(protectedInlinePedal)ActionMenu("Sustain · playback view",listOf(
            MenuAction("Edit channel pedal","Take pedal stays attached to its recording"){sustainOpen=false;sustainPreference[channel]=false;sustainSelected=null;dialog=null;openSustainChannel()},
            MenuAction("Hide sustain track"){sustainOpen=false;sustainPreference[channel]=false;sustainSelected=null;dialog=null}
        ),{dialog=null}) else ActionMenu("Sustain",listOf(
            MenuAction("Hide sustain track"){sustainOpen=false;sustainPreference[channel]=false;sustainSelected=null;dialog=null},
            MenuAction("Edit CC64 values"){dialog=EditorDialog.CC_LIST},
            MenuAction("Pedal on at cursor",enabled=!recording){ccEdit(null,if(automationView)sourceCursor()else cursorTick(),127);dialog=null},
            MenuAction("Pedal off at cursor",enabled=!recording){ccEdit(null,if(automationView)sourceCursor()else cursorTick(),0);dialog=null},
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
        EditorDialog.NEW_CHANNEL_TRACK -> {
            val ch=channel
            TextDialog("New track • Channel ${ch+1}","Track ${model.tracks.size+1}","Create",{dialog=null}){name->
                var created=-1L
                update(after={ok->if(ok){selectTrack(created);channel=ch;selection=emptySet();ccSelected=null}}){
                    created=editor.addChannelTrack(name,ch)
                }
                dialog=null
            }
        }
        EditorDialog.NEW_TRACK -> {
            val used=remember(model.noteIndex){model.tracks.asSequence().flatMap{it.channelNumbers.asSequence()}.toSet()}
            val available=(0..15).filterTo(linkedSetOf()){it !in used}
            val free=available.firstOrNull{it!=9}?:available.firstOrNull()?:0
            NewChannelDialog(free,available,{dialog=null}){name,ch,program->
                var created=-1L
                update(after={ok->if(ok){selectTrack(created);channel=ch;selection=emptySet();ccSelected=null}}){
                    require(editor.project.tracks.none{ch in it.channelNumbers}){"That MIDI channel already exists; add a track to it instead"}
                    created=editor.addTrack(name,ch,program)
                }
                dialog=null
            }
        }
        EditorDialog.TRACK -> TrackDialog(track.name,trackIndex,model.tracks.size,{dialog=null},
            onRename={name->update{editor.renameTrack(track.id,name)};dialog=null},
            onMove={index->update{editor.moveTrack(track.id,index)}})
        EditorDialog.REMOVE_TARGET -> {
            val target=removeTarget
            if(target==null)LaunchedEffect(Unit){dialog=null}
            else{
                val ch=target.channel
                val title=if(ch==null)"Delete track?" else "Delete channel ${ch+1}?"
                val scopeText=if(ch==null){
                    val detail=when{
                        target.snapshot.sustainChannelForTrack(target.row)!=null->"Remove this channel’s backing pedal automation. Recorded takes stay."
                        target.snapshot.isRecordedTake(target.row)->"Remove the notes and pedal recorded in this take. Other tracks stay."
                        else->"Remove this track’s notes and clips. Other tracks keep their shared instrument and pedal settings."
                    }
                    "“${target.title}” · $detail"
                }else "Remove channel ${ch+1} from ${target.affected} ${if(target.affected==1)"track" else "tracks"}. Other channels and their notes stay in the project."
                val dismiss={removeTarget=null;dialog=null}
                DawModal(title,dismiss,if(ch==null)"Delete track" else "Delete channel",
                    enabled=!recording&&!editBusy&&!transportPending&&!takeCommitPending&&!takeFailure&&model===target.snapshot,
                    onConfirm={
                        if(model===target.snapshot&&!recording&&!editBusy&&!transportPending&&!takeCommitPending&&!takeFailure){
                            releaseHeld();dismiss()
                            update(after={ok->if(ok){
                                val surviving=model.tracks.firstOrNull{it.id==target.row&&it.channelNumbers.isNotEmpty()}
                                    ?:model.tracks.firstOrNull{it.channelNumbers.isNotEmpty()}?:model.tracks.first()
                                trackId=surviving.id
                                channel=channel.takeIf{it in surviving.channelNumbers}?:surviving.channelNumbers.firstOrNull()?:0
                                songView=true;automationView=false;mixedPedalView=false;selectedClipId=null;selectedArrangementClip=null
                                selection=emptySet();selectionFrame=null;sustainSelected=null;ccSelected=null;clipTarget=null;contextTarget=null
                                cancelPaste();clipboard=MidiClipboard.empty();clipClipboard=null;clipboardOwnerId=null;clipboardSourceIds=emptySet()
                                velocityOpen=false;drawerExpanded=false
                                message=if(ch==null)"Track deleted. Undo is in Project." else "Channel ${ch+1} deleted. Undo is in Project."
                            }}){
                                require(editor.project===target.snapshot){"Project changed. Choose what to delete again."}
                                if(ch==null)editor.deleteTrack(target.row) else editor.deleteChannel(ch)
                            }
                        }
                    },dangerous=true){
                    Text(scopeText,color=DawChrome.Ink,fontSize=14.sp)
                    Text("You can undo this edit.",color=TextMuted,fontSize=12.sp)
                }
            }
        }
        EditorDialog.PROGRAM -> {
            val ch=channel
            val startState=model.playbackView().channelStateAt(ch,0L)
            val initialBank=model.playbackView().controlIndex.soundingBankAt(ch,0L)
            InstrumentPicker(ch,startState.program,initialBank,{dialog=null}){program->
                dialog=null
                if(playing)stop()
                val shown=model
                val id=shown.tracks.firstOrNull{shown.pedalLaneForTrack(it.id)==null&&ch in it.channelNumbers}?.id?:track.id
                update(after={ok->if(ok){
                    val pos=cursorTick();val sounding=model.playbackView().channelStateAt(ch,pos)
                    val bank=model.playbackView().controlIndex.soundingBankAt(ch,pos)
                    if(!engine.setInstrument(ch,bank,sounding.program))message="Instrument saved; audio unavailable."
                }}){
                    require(editor.project===shown){"Project changed. Choose the instrument again."}
                    // Preserve later automation and any same-tick pending bank intended
                    // for a subsequent program change. The core makes this idempotent.
                    editor.setInitialGmInstrument(id,ch,program)
                }
            }
        }
        EditorDialog.VOLUME,EditorDialog.PAN -> {
            val volume=dialog==EditorDialog.VOLUME
            val cc=if(volume)7 else 10
            ChannelValueDialog(if(volume)"Channel ${channel+1} volume • CC7" else "Channel ${channel+1} pan • CC10",
                if(volume)channelState!!.volume else channelState!!.pan,dialogTick,{dialog=null}) {value,tick->
                val ch=channel;val id=model.tracks.firstOrNull{model.pedalLaneForTrack(it.id)==null&&ch in it.channelNumbers}?.id?:track.id
                update(after={ok->if(ok)engine.controlChange(ch,cc,value)}){editor.setChannelControl(id,ch,tick,cc,value)}
                dialog=null
            }
        }
        EditorDialog.CLIP_SPLIT,EditorDialog.CLIP_RESIZE,EditorDialog.CLIP_MOVE -> {
            val target=clipTarget;val clip=target?.clip
            if(clip!=null){
                val mode=when(dialog){EditorDialog.CLIP_SPLIT->0;EditorDialog.CLIP_RESIZE->1;else->2}
                ClipEditDialog(when(mode){0->"Split clip";1->"Resize clip";else->"Move clip"},
                    clip.startTick,clip.endTick,requireNotNull(target).tick,mode,{dialog=null;clipTarget=null}){a,b->
                    val action=when(mode){
                        0->ClipEdit.Split(clip.trackId,clip.id,a)
                        1->ClipEdit.Resize(clip.trackId,clip.id,a,b)
                        else->ClipEdit.Move(clip.trackId,clip.id,a)
                    }
                    dialog=null;editClip(action)
                }
            }else LaunchedEffect(Unit){dialog=null}
        }
        EditorDialog.PASTE_POSITION -> {
            pastePending?.let{p->
                val offset=if(p.timeline)0L else activeClip()?.offset?:0L
                PastePositionDialog(p.tick+offset,p.key,model.tracks.indexOfFirst{it.id==p.targetTrackId}+1,model.tracks.size,p.timeline,!p.timeline&&p.clip==null,
                    {dialog=null}){tick,key,row->
                    val id=if(p.timeline)model.tracks[row-1].id else p.targetTrackId
                    relocatePaste(id,tick-offset,key)
                    if(p.timeline&&tick !in arrangementLeft..(arrangementLeft+arrangementSpan))changeArrangement((tick-arrangementSpan/3).coerceAtLeast(0L),arrangementSpan)
                    else if(!p.timeline&&(tick-offset).toDouble() !in rollViewport.value.left..(rollViewport.value.left+rollViewport.value.span))
                        changeRoll(rollViewport.value.copy(left=(tick-offset)-rollViewport.value.span/3))
                    dialog=null
                }
            }?:LaunchedEffect(Unit){dialog=null}
        }
        EditorDialog.LENGTH -> {
            val ids=selection;val first=ids.firstOrNull()?.let(noteIndex::byId)
            LengthDialog(first?.let{(it.endTick-it.startTick).coerceAtLeast(1)}?:1,ids.size,{dialog=null}){ticks->
                if(!recording&&ids.isNotEmpty()){
                    val bounds=clipBounds()
                    update(after={ok->if(ok)lastNoteDuration=ticks}){
                        if(bounds!=null)for(id in ids){
                            val note=requireNotNull(editor.project.noteIndex.byId(id))
                            if(ownedCopy(editor.project,note))continue
                            require(note.startTick>=bounds.first&&note.endTick<=bounds.last&&ticks<=bounds.last-note.startTick){"This edit would cross the clip boundary"}
                        }
                        editor.setFrameLength(ids,ticks)
                    }
                }
                dialog=null
            }
        }
        EditorDialog.SNAP -> SnapDialog(snapDiv,noteLengthDiv,{dialog=null}){div,length,lengthTouched->snapDiv=div;if(lengthTouched){noteLengthDiv=length;lastNoteDuration=(model.ppq/length.toLong()).coerceAtLeast(1L)};dialog=null}
        EditorDialog.SELECT_LIST -> {
            val bounds=clipBounds()
            val clip=activeClip()
            val useTimeline=songView;val snapshot=model
            val initialIds=remember(dialog){selection}
            val available by produceState<Pair<List<NoteChoice>,Set<Long>>?>(null,snapshot,track.id,useTimeline,bounds){
                value=null;value=withContext(Dispatchers.Default){
                    val names=snapshot.tracks.mapIndexed{i,t->t.id to t.name.ifBlank{"Track ${i+1}"}}.toMap()
                    val candidates=if(useTimeline)snapshot.notes() else if(bounds!=null)
                        rollIndex.notesForTrack(track.id).filter{it.startTick>=bounds.first&&it.endTick<=bounds.last||ownedCopy(snapshot,it,clip?.id)}
                        else trackNotes
                    val choices=candidates.mapNotNull{n->
                        val parts=if(useTimeline)snapshot.visibleParts(n).sortedBy{it.startTick}
                            else listOf(n.copy(startTick=clip?.timelineAt(n.startTick)?:n.startTick,endTick=clip?.timelineAt(n.endTick)?:n.endTick))
                        if(parts.isEmpty())null else NoteChoice(n,names.getValue(n.trackId),parts)
                    }.sortedWith(compareBy<NoteChoice>{it.parts.first().startTick}.thenBy{it.note.onEventId})
                    choices to choices.mapNotNullTo(linkedSetOf()){it.note.onEventId.takeIf(initialIds::contains)}
                }
            }
            val shown=available
            if(shown==null)ActionMenu("Loading notes",emptyList(),{dialog=null})
            else SelectNotesDialog(shown.first,shown.second,{dialog=null}){ids->selection=ids;selectionFrame=null;dialog=null}
        }
        EditorDialog.SEEK -> SeekDialog(dialogTick,{dialog=null}){tick->seek(tick);val l=((if(automationView)sourceCursor(tick)else if(songView)tick else sourceCursor(tick))-viewSpan()/3).coerceAtLeast(0);if(songView)changeArrangement(l,arrangementSpan)else if(automationView)changeAutomation(automationViewport.value.copy(left=l.toDouble()))else changeRoll(rollViewport.value.copy(left=l.toDouble()));dialog=null}
        EditorDialog.NOTES -> if(songView||automationView||activeClip()==null){
            LaunchedEffect(Unit){dialog=null;message="Open a note clip to edit its notes."}
        }else{
            val bounds=clipBounds()
            val snapshot=model;val owner=selectedClipId
            val notes by produceState<List<MidiNote>?>(null,rollIndex,track.id,bounds,owner){
                value=null;value=withContext(Dispatchers.Default){if(bounds==null)trackNotes
                    else rollIndex.notesForTrack(track.id).filter{it.startTick<bounds.last&&it.endTick>=bounds.first||ownedCopy(snapshot,it,owner)}}
            }
            if(notes==null)ActionMenu("Loading notes",emptyList(),{dialog=null})
            else NotesDialog(notes.orEmpty(),selection.asSequence().mapNotNull(rollIndex::byId).firstOrNull{it.trackId==track.id},channel,(if(songView)dialogTick else sourceCursor(dialogTick)).let{t->bounds?.let{t.coerceIn(it.first,(it.last-1).coerceAtLeast(it.first))}?:t},defaultVelocity,model.ppq,{dialog=null},
            onSelect={n->selection=setOf(n.onEventId);selectionFrame=null;val v=rollViewport.value;changeRoll(v.copy(left=(n.startTick-v.span/4),top=n.key+v.pitches/2))},
            onSave={n,key,start,end,velocity,ch,whole->
                if(!recording){
                    val bounds=clipBounds();val ownerClipId=activeClip()?.id
                    update(after={ok->if(ok&&!whole&&(n==null||n.endTick-n.startTick!=end-start))lastNoteDuration=(end-start).coerceAtLeast(1L)}){
                        if(whole){
                            require(n!=null&&bounds!=null&&(n.startTick<bounds.first||n.endTick>bounds.last)&&
                                editor.project.noteIndex.byId(n.onEventId)==n&&start==n.startTick&&end==n.endTick&&ch==n.channel){"The original note changed. Reopen Edit notes."}
                        }else if(bounds!=null&&(n==null||!ownedCopy(editor.project,n,ownerClipId)))require(start>=bounds.first&&end<=bounds.last&&(n==null||n.startTick>=bounds.first&&n.endTick<=bounds.last)){"This edit would cross the clip boundary"}
                        if(n==null)editor.insertNote(track.id,ch,key,start,end,velocity,ownerClipId=ownerClipId)
                        else editor.updateNote(n,startTick=start,endTick=end,key=key,velocity=velocity,channel=ch)
                    }
                }
            },
            onDelete={n->if(!recording){val bounds=clipBounds();update{checkClipNotes(editor.project,setOf(n.onEventId),bounds);editor.deleteNote(n)}}},
            onPreview={key,vel,ch->preview(key,vel,ch)},bounds=bounds,offset=activeClip()?.offset?:0L,defaultDuration=lastNoteDuration,isOwnedCopy={ownedCopy(snapshot,it,owner)})
        }
        EditorDialog.CC_LIST -> {
            val c=if(automationView)activeClip() else null
            val bounds=c?.let{it.sourceAt(it.startTick)..it.sourceAt(it.endTick)}
            // The immutable control index was already resolved at EditorScreen entry.
            // An empty channel needs no worker request, loading-only dialog or hidden form.
            // Keep non-empty controller filtering and projection on a worker.
            val points:List<CcPoint>?=if(!controlIndex.hasController(channel,64))emptyList()else{
                val loaded by produceState<List<CcPoint>?>(null,controlIndex,channel,c){
                    value=null
                    value=withContext(Dispatchers.Default){
                        controlIndex.query(channel,64,bounds?.first?:0,bounds?.let{it.last-1}?:model.durationTicks)
                            .filter{!model.isRecordedTake(it.trackId)}.map{entry->
                                val m=entry.event.message as MidiMessage.Channel
                                CcPoint(entry.trackId,entry.event.id,c?.timelineAt(entry.event.tick)?:entry.event.tick,m.data2)
                            }
                    }
                }
                loaded
            }
            CcDialog(points.orEmpty(),ccSelected?.let{p->p.copy(tick=c?.timelineAt(p.tick)?:p.tick)},
                c?.let{dialogTick.coerceIn(it.startTick,it.endTick-1)}?:dialogTick,channel,{dialog=null},onSave={p,t,v->
                    if(!recording){
                        if(c!=null && t !in c.startTick until c.endTick)message="Pedal point is outside this clip"
                        else ccEdit(p?.let{it.copy(tick=c?.sourceAt(it.tick)?:it.tick)},c?.sourceAt(t)?:t,v)
                    }
                },onDelete={p->if(!recording)deleteCc(p)},loaded=points!=null,tickRange=c?.let{it.startTick until it.endTick})
        }
        EditorDialog.PLAY_NOTE -> ValueDialog("Play MIDI key",60,0,127,"The note plays with the selected channel instrument. In record mode it is recorded.", {dialog=null}){key->preview(key);dialog=null}
        EditorDialog.MIDI_INPUT -> MidiInputDialog(hardware,hardwareStatus,channel,{dialog=null},onDisconnect={
            hardwareCutoff[0]=hardware.inputBoundary();releaseHardware(null,true,System.nanoTime())
            hardware.close();hardwareStatus="No MIDI device connected";dialog=null
        },onConnect={choice->
            hardwareCutoff[0]=hardware.inputBoundary();releaseHardware(null,true,System.nanoTime())
            hardware.connect(choice,{status->
                hardwareStatus=status;message=status
            },{event->hardwareReceive(event)})
            dialog=null
        })
        EditorDialog.TAKE_RECOVERY -> DawModal("Unsaved recording",
            onDismiss={dialog=null;failedTakeAction=null},confirm="Retry save",
            onConfirm={leaveAfterTake=failedTakeAction;failedTakeAction=null;takeFailure=false;dialog=null;commitTake()},
            cancelLabel="Keep editing"){
            Text("Your take is still available. Retry saving before leaving, or explicitly discard it.")
            DawAction("Discard take",::discardFailedTake,modifier=Modifier.fillMaxWidth(),kind=DawActionKind.DANGER,icon=DawGlyph.TRASH)
        }
        EditorDialog.RECORD_TARGET -> {
            val targets=remember(model,dialogTick){
                val index=model.playbackView().controlIndex
                model.tracks.asSequence().filter{model.pedalLaneForTrack(it.id)==null}
                    .flatMap{it.channelNumbers.asSequence()}.distinct().sorted().map{ch->
                        val state=index.stateAt(ch,dialogTick)
                        RecordingTarget(ch,presetName(ch,state.program,index.soundingBankAt(ch,dialogTick)))
                    }.toList()
            }
            RecordingTargetDialog(targets,channel,{dialog=null}){target->
                dialog=null;startRecordTarget(target)
            }
        }
        EditorDialog.RECORD_VELOCITY -> RecordVelocityDialog(fixedVelocity,defaultVelocity,{dialog=null}){fixed,v->fixedVelocity=fixed;defaultVelocity=v;dialog=null}
        null -> Unit
    }
}

@Composable
internal fun Control(text:String,description:String=text,active:Boolean=false,enabled:Boolean=true,modifier:Modifier=Modifier,pill:Boolean=false,onClick:()->Unit){
    val shape=if(pill)DawChrome.ChipShape else DawChrome.ActionShape
    val fill=when{pill&&active&&enabled->DawChrome.Ink;active->DawChrome.Selected;pill->DawChrome.Field;else->Color.Transparent}
    val ink=when{!enabled->DawChrome.Disabled;pill&&active->DawChrome.Background;else->DawChrome.Ink}
    Box(modifier.heightIn(min=48.dp).widthIn(min=48.dp)
        .clip(shape).background(fill)
        .then(if(active||pill)Modifier.border(1.dp,if(pill&&active&&enabled)fill else DawChrome.Border,shape) else Modifier)
        .semantics{contentDescription=description;if(active)stateDescription="Active"}
        .dawFocusOutline().clickable(enabled=enabled,role=Role.Button,onClick=onClick)
        .padding(horizontal=8.dp,vertical=5.dp),
        contentAlignment=Alignment.Center){
        Text(text,fontSize=12.sp,color=ink,
            fontWeight=if(active)FontWeight.SemiBold else FontWeight.Medium,maxLines=1,overflow=TextOverflow.Ellipsis)
    }
}


@Composable
private fun TransportAction(icon:TransportIcon,description:String,active:Boolean=false,enabled:Boolean=true,status:String?=null,onClick:()->Unit){
    val tint=if(enabled)Color.White else TextMuted.copy(alpha=.42f)
    // A word, rather than a second anonymous left chevron near the drawer.
    // Natural width lets a scaled font grow; all transport actions retain a 48dp target.
    val breadth=if(icon==TransportIcon.BACK)Modifier.widthIn(min=48.dp)else Modifier.width(48.dp)
    Box(breadth.height(48.dp)
        .semantics{contentDescription=description;if(status!=null)stateDescription=status else if(active)stateDescription="Active"}
        .dawFocusOutline().clickable(enabled=enabled,role=Role.Button,onClick=onClick),contentAlignment=Alignment.Center){
        if(icon==TransportIcon.BACK){
            Text("Back",Modifier.padding(horizontal=6.dp),color=tint,fontSize=13.sp,fontWeight=FontWeight.SemiBold,maxLines=1)
            return@Box
        }
        if(active)Box(Modifier.size(30.dp).background(Color(0xFF28282A),RoundedCornerShape(6.dp)))
        val glyph=when(icon){
            TransportIcon.BACK->DawGlyph.CHEVRON_LEFT
            TransportIcon.PLAY->DawGlyph.PLAY
            TransportIcon.PAUSE->DawGlyph.PAUSE
            TransportIcon.STOP->DawGlyph.STOP
            TransportIcon.RECORD->if(active)DawGlyph.STOP else DawGlyph.RECORD
            TransportIcon.MORE->DawGlyph.MORE
            TransportIcon.CLOSE->DawGlyph.CLOSE
            TransportIcon.TOOLS->DawGlyph.SLIDERS
        }
        DawIcon(glyph,Modifier.size(20.dp),tint)
    }
}

private fun menuGlyph(label:String):DawGlyph?=when{
    label.startsWith("Copy")->DawGlyph.COPY
    label.startsWith("Split")->DawGlyph.SCISSORS
    label.startsWith("Delete")||label.startsWith("Discard")->DawGlyph.TRASH
    label=="Export MIDI"->DawGlyph.DOWNLOAD
    label.startsWith("Rename")||label=="Edit notes"->DawGlyph.PENCIL
    label.startsWith("Add track")||label.startsWith("Add channel")||label=="New clip"->DawGlyph.PLUS
    label=="Instrument"->DawGlyph.PIANO
    label=="Volume"->DawGlyph.VOLUME
    label=="Sustain Pedal"->DawGlyph.AUDIO_LINES
    label=="Grid"||label=="Grid & snap"||label=="Project settings"->DawGlyph.SLIDERS
    else->null
}

@Composable
private fun ActionMenu(title:String,items:List<MenuAction>,onDismiss:()->Unit){
    Dialog(onDismissRequest=onDismiss,properties=DialogProperties(usePlatformDefaultWidth=false)){
        BoxWithConstraints(Modifier.widthIn(max=390.dp).fillMaxWidth(.94f).padding(vertical=8.dp)){
            Surface(Modifier.fillMaxWidth().heightIn(max=maxHeight.coerceAtMost(540.dp)),
                shape=DawChrome.PanelShape,color=DawChrome.Panel,contentColor=DawChrome.Ink,
                border=androidx.compose.foundation.BorderStroke(1.dp,DawChrome.Line)){
                Column{
                    Row(Modifier.fillMaxWidth().padding(start=16.dp),verticalAlignment=Alignment.CenterVertically){
                        Text(title,Modifier.weight(1f).semantics{heading()},fontSize=17.sp,fontWeight=FontWeight.SemiBold,maxLines=2,overflow=TextOverflow.Ellipsis)
                        TransportAction(TransportIcon.CLOSE,"Close menu",onClick=onDismiss)
                    }
                    HorizontalDivider(color=DawChrome.Line)
                    Column(Modifier.weight(1f,fill=false).verticalScroll(rememberScrollState())){
                        items.forEach{item->
                            val glyph=menuGlyph(item.label)
                            val ink=if(!item.enabled)DawChrome.Disabled else if(glyph==DawGlyph.TRASH)DawChrome.Danger else DawChrome.Ink
                            Row(Modifier.fillMaxWidth().heightIn(min=48.dp).dawFocusOutline().clickable(enabled=item.enabled,role=Role.Button,onClick=item.action)
                                .padding(horizontal=16.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically,
                                horizontalArrangement=Arrangement.spacedBy(10.dp)){
                                if(glyph!=null)DawIcon(glyph,Modifier.size(19.dp),ink)
                                Column(Modifier.weight(1f)){
                                    Text(item.label,color=ink,fontSize=14.sp,fontWeight=FontWeight.Medium)
                                    item.detail?.let{Text(it,color=DawChrome.Muted,fontSize=12.sp,maxLines=2,overflow=TextOverflow.Ellipsis)}
                                }
                            }
                            HorizontalDivider(color=DawChrome.Line.copy(alpha=.7f),thickness=.5.dp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ContextStrip(x:Float,y:Float,items:List<MenuAction>,arrangement:Boolean,modifier:Modifier=Modifier){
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
        val keepClear=if(arrangement)arrangementRowDp(maxHeight.value-safeTop,density.fontScale)else 6f
        val vertical=workspaceMenuTop(maxHeight.value,yDp,keepClear,safeTop,safeBottom)
        Row(Modifier.offset(anchor.dp,vertical.dp).widthIn(max=width)
            .clip(DawChrome.ActionShape).background(DawChrome.Panel).border(1.dp,DawChrome.Border,DawChrome.ActionShape)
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
    composed {
        val activate by rememberUpdatedState(onActivate)
        val context=LocalContext.current
        val debug=(context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)!=0
        fun fired(kind:String){
            if(debug)android.util.Log.d("MiniDawGrip","$description activated via $kind")
            activate()
        }
        // A dedicated grip owns DOWN through UP. No competing parent tap/drag detectors,
        // and no activation on perpendicular motion, cancellation or a second pointer.
        this.semantics{
            contentDescription=description;role=Role.Button
            onClick(label=description){fired("accessibility");true}
        }.dawFocusOutline().onKeyEvent{event->
            if(event.key==Key.Enter||event.key==Key.Spacebar||event.key==Key.DirectionCenter){
                if(event.type==KeyEventType.KeyUp)fired("keyboard")
                true
            }else false
        }.focusable().pointerInput(direction,description){
            awaitEachGesture{
                val down=awaitFirstDown(requireUnconsumed=true)
                down.consume()
                if(debug)android.util.Log.d("MiniDawGrip","$description down (target $size)")
                var last=down
                var cancelled=false
                var moved=false
                while(last.pressed){
                    val event=awaitPointerEvent()
                    if(event.changes.any{it.id!=down.id&&it.pressed}){cancelled=true;break}
                    val next=event.changes.firstOrNull{it.id==down.id}
                    if(next==null||next.isConsumed){cancelled=true;break}
                    last=next
                    val delta=last.position-down.position
                    if(delta.getDistance()>viewConfiguration.touchSlop)moved=true
                    last.consume()
                }
                val delta=last.position-down.position
                val swiped=moved && delta.y*direction>viewConfiguration.touchSlop && abs(delta.y)>abs(delta.x)
                if(debug)android.util.Log.d("MiniDawGrip","$description end moved=$moved swiped=$swiped cancelled=$cancelled")
                if(!cancelled&&!last.pressed){
                    if(swiped)fired("swipe")else if(!moved)fired("tap")
                }
            }
        }
    }

@Composable
private fun DirectionGrip(modifier:Modifier,description:String,direction:Int,label:String?,onActivate:()->Unit){
    val latest by rememberUpdatedState(onActivate)
    Box(modifier.liftGesture(direction,description){latest()},contentAlignment=if(direction>0&&label==null)Alignment.TopCenter else Alignment.Center){
        Row(Modifier.padding(top=if(direction>0&&label==null)10.dp else 0.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)){
            Box(Modifier.width(if(direction>0&&label==null)16.dp else 28.dp).height(2.dp).background(if(direction>0&&label==null)Color.White else TextMuted,RoundedCornerShape(1.dp)))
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
        .dawFocusOutline().clickable(enabled=enabled,role=Role.Button,onClick=onClick).padding(horizontal=7.dp),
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
    Box(Modifier.width(60.dp).height(48.dp).semantics{contentDescription="Edit tempo";stateDescription="$bpm BPM"}
        .dawFocusOutline().clickable(enabled=enabled,role=Role.Button,onClick=onClick),contentAlignment=Alignment.Center){
        val ink=if(enabled)Color.White else TextMuted
        if(LocalDensity.current.fontScale>1.25f)Column(horizontalAlignment=Alignment.CenterHorizontally){
            Text(bpm.toString(),fontSize=10.sp,lineHeight=11.sp,color=ink,maxLines=1,softWrap=false)
            Text("BPM",fontSize=8.sp,lineHeight=9.sp,color=ink,maxLines=1,softWrap=false)
        }else Text("$bpm BPM",fontSize=11.sp,color=ink,maxLines=1,softWrap=false)
    }
}

@Composable private fun ChannelSettingsDrawer(modifier:Modifier,index:MidiControlIndex,channel:Int,cursor:LongState,
    locked:Boolean,onProgram:()->Unit,onVolume:()->Unit,onPan:()->Unit,
    existingChannels:List<Int>,onFocusChannel:(Int)->Unit,onSustain:()->Unit,onInput:()->Unit,onGrid:()->Unit,onProject:()->Unit){
    val state=index.stateAt(channel,cursor.longValue)
    BoxWithConstraints(modifier.background(Panel).semantics{contentDescription="Channel settings panel"}){
        val compactPair=maxWidth>=180.dp&&LocalDensity.current.fontScale<=1.3f
        val enabled=!locked
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())){
            if(existingChannels.size>1){
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup()){
                    existingChannels.sorted().forEach{ch->
                        Box(Modifier.sizeIn(minWidth=48.dp,minHeight=48.dp).semantics{contentDescription="Channel "+(ch+1)}
                            .dawFocusOutline().selectable(ch==channel,enabled=enabled,role=Role.RadioButton){onFocusChannel(ch)},contentAlignment=Alignment.Center){
                            Text("CH "+(ch+1),fontSize=11.sp,color=if(ch==channel)DawChrome.Ink else DawChrome.Muted)
                        }
                    }
                }
            }else Text(if(existingChannels.isEmpty())"No MIDI channel" else "CH "+(channel+1),
                Modifier.padding(start=8.dp,top=6.dp),color=DawChrome.Muted,fontSize=10.sp)
            if(channel in existingChannels){
            val initial=remember(channel,index){presetName(channel,index.stateAt(channel,0L).program,index.soundingBankAt(channel,0L))}
            InspectorRow("Instrument",initial,enabled=enabled,stacked=true,onClick=onProgram)
            HorizontalDivider(color=Line)
            if(compactPair){
                Row(Modifier.fillMaxWidth()){
                    InspectorRow("Volume",state.volume.toString(),Modifier.weight(1f),enabled,stacked=true,onClick=onVolume)
                    InspectorRow("Pan",state.pan.toString(),Modifier.weight(1f),enabled,stacked=true,onClick=onPan)
                }
            }else{
                InspectorRow("Volume",state.volume.toString(),enabled=enabled,onClick=onVolume)
                HorizontalDivider(color=Line)
                InspectorRow("Pan",state.pan.toString(),enabled=enabled,onClick=onPan)
            }
            HorizontalDivider(color=Line)
            InspectorRow("Sustain Pedal",enabled=enabled,onClick=onSustain)
            HorizontalDivider(color=Line)
            }
            InspectorRow("MIDI input",enabled=enabled,onClick=onInput)
            HorizontalDivider(color=Line)
            InspectorRow("Grid & snap",enabled=enabled,onClick=onGrid)
            HorizontalDivider(color=Line)
            InspectorRow("Project settings",enabled=enabled,onClick=onProject)
        }
    }
}

@Composable private fun InspectorRow(label:String,value:String?=null,modifier:Modifier=Modifier,
    enabled:Boolean,stacked:Boolean=false,onClick:()->Unit){
    val ink=if(enabled)DawChrome.Ink else DawChrome.Disabled
    val detail=if(enabled)DawChrome.Muted else DawChrome.Disabled
    Row(modifier.fillMaxWidth().heightIn(min=48.dp).semantics{if(value!=null)stateDescription=value}
        .dawFocusOutline().clickable(enabled=enabled,role=Role.Button,onClick=onClick)
        .padding(horizontal=8.dp,vertical=4.dp),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(6.dp)){
        Column(Modifier.weight(1f)){
            Text(label,fontSize=12.sp,fontWeight=FontWeight.Medium,color=ink)
            if(stacked&&value!=null)Text(value,fontSize=11.sp,color=detail,maxLines=2,overflow=TextOverflow.Ellipsis)
        }
        if(!stacked&&value!=null)Text(value,fontSize=12.sp,color=ink,maxLines=1)
        else if(value==null)DawIcon(DawGlyph.CHEVRON_RIGHT,Modifier.size(14.dp),detail)
    }
}

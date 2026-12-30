package game.papiano.midieditor.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import game.papiano.midieditor.midi.MidiNote
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
private fun Modal(title:String,onDismiss:()->Unit,confirm:String="Done",enabled:Boolean=true,onConfirm:()->Unit,
                  dangerous:Boolean=false,content:@Composable ColumnScope.()->Unit){
    DawModal(title,onDismiss,confirm,enabled,onConfirm,dangerous=dangerous,showCancel=confirm!="Close",content=content)
}
@Composable
private fun NumberField(value:String,onChange:(String)->Unit,label:String,modifier:Modifier=Modifier,error:Boolean=false,decimal:Boolean=false){
    DawTextField(value,onValueChange={s->if(s.all{it.isDigit()||(decimal&&it=='.')} && s.length<=18)onChange(s)},label=label,modifier=modifier,
        isError=error,keyboardOptions=KeyboardOptions(keyboardType=if(decimal)KeyboardType.Decimal else KeyboardType.Number))
}
@Composable
private fun ChoiceRow(text:String,selected:Boolean,onClick:()->Unit){
    Row(Modifier.fillMaxWidth().heightIn(min=48.dp).clip(DawChrome.ActionShape)
        .background(if(selected)DawChrome.Selected else Color.Transparent)
        .dawFocusOutline().selectable(selected=selected,role=Role.RadioButton,onClick=onClick).padding(horizontal=8.dp,vertical=6.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)){
        DawSelectionIndicator(selected)
        Text(text,fontSize=13.sp,color=DawChrome.Ink)
    }
}
@Composable
internal fun TextDialog(title:String,initial:String,action:String,onDismiss:()->Unit,onSave:(String)->Unit){
    var text by remember{mutableStateOf(initial)}
    Modal(title,onDismiss,action,text.isNotBlank() && text.length<=100,{onSave(text.trim())}){
        DawTextField(text,{text=it.take(100)},"Name",modifier=Modifier.fillMaxWidth())
    }
}
@Composable
internal fun TempoDialog(initial:Double,playhead:Long,onDismiss:()->Unit,onSave:(Double,Long)->Unit){
    var text by remember{mutableStateOf(initial.toString())};var atStart by remember{mutableStateOf(playhead==0L)}
    val value=text.toDoubleOrNull()
    val valid=value!=null && value in 4.0..1000.0
    Modal("Project tempo",onDismiss,"Set BPM",valid,{onSave(value!!,if(atStart)0 else playhead)}){
        NumberField(text,{text=it},"BPM",Modifier.fillMaxWidth(),!valid,true)
        ChoiceRow("Start of project (tick 0)",atStart){atStart=true}
        if(playhead>0)ChoiceRow("At playhead (tick $playhead)",!atStart){atStart=false}
        Text("Imported tempo changes elsewhere in the song are preserved.",color=TextMuted,fontSize=12.sp)
    }
}
@Composable
internal fun TrackDialog(initial:String,index:Int,count:Int,onDismiss:()->Unit,onRename:(String)->Unit,onMove:(Int)->Unit){
    var name by remember{mutableStateOf(initial)}
    Modal("Track options",onDismiss,"Save name",name.isNotBlank(),{onRename(name.trim())}){
        DawTextField(name,{name=it.take(100)},"Track name",modifier=Modifier.fillMaxWidth())
        Row{
            Control("Move up","Move track earlier",enabled=index>0,onClick={onMove(index-1)})
            Control("Move down","Move track later",enabled=index<count-1,onClick={onMove(index+1)})
        }
    }
}
// Exact presets present in the included GM bank, not a synthetic 128-melodic-program drum list.
internal val bundledKits=listOf(0 to "Standard",8 to "Room",16 to "Power",24 to "Electronic",
    25 to "TR 808",32 to "Jazz",40 to "Brush",48 to "Orchestra")
private val melodyPresets=gmInstruments.mapIndexed{i,n->i to n}
internal fun presetName(channel:Int,program:Int,bank:Int=0):String =
    if(bank!=0)"Imported preset" else if(channel==9)bundledKits.firstOrNull{it.first==program}?.second?:"Imported kit"
    else gmInstruments.getOrNull(program)?:"Imported preset"

@Composable
internal fun InstrumentPicker(channel:Int,initial:Int,initialBank:Int,onDismiss:()->Unit,onPick:(Int)->Unit){
    var search by remember(channel){mutableStateOf("")}
    val filtered=remember(channel,search){
        val q=search.trim()
        (if(channel==9)bundledKits else melodyPresets).filter{(_,name)->name.contains(q,ignoreCase=true)}
    }
    val list=rememberLazyListState()
    LaunchedEffect(channel,search){list.scrollToItem(0)}
    Dialog(onDismissRequest=onDismiss,properties=DialogProperties(usePlatformDefaultWidth=false)){
        BoxWithConstraints(Modifier.widthIn(max=460.dp).fillMaxWidth(.94f).padding(vertical=8.dp)){
            Surface(Modifier.fillMaxWidth().heightIn(max=maxHeight.coerceAtMost(520.dp)),shape=DawChrome.PanelShape,
                color=DawChrome.Panel,contentColor=DawChrome.Ink,border=androidx.compose.foundation.BorderStroke(1.dp,DawChrome.Line)){
                Column{
                    Row(Modifier.fillMaxWidth().padding(start=12.dp),verticalAlignment=Alignment.CenterVertically){
                        Text((if(channel==9)"Drum kit" else "Instrument")+" · CH "+(channel+1),
                            Modifier.weight(1f).semantics{heading()},fontSize=16.sp,fontWeight=androidx.compose.ui.text.font.FontWeight.SemiBold,
                            maxLines=2,overflow=TextOverflow.Ellipsis)
                        Box(Modifier.size(48.dp).semantics{contentDescription="Close instrument list"}.dawFocusOutline().clickable(role=Role.Button,onClick=onDismiss),
                            contentAlignment=Alignment.Center){DawIcon(DawGlyph.CLOSE,Modifier.size(18.dp),DawChrome.Ink)}
                    }
                    // Selection applies to the song's starting voice, not later imported automation.
                    // Search stays in the same vertical list as the presets, so an IME, enlarged
                    // text, or a short landscape display can never squeeze results off screen.
                    LazyColumn(Modifier.fillMaxWidth().weight(1f,fill=false).selectableGroup(),
                        state=list,contentPadding=PaddingValues(start=8.dp,end=8.dp,bottom=6.dp)){
                        item(key="search"){
                            Column{
                                Text("At song start",Modifier.padding(start=8.dp,bottom=4.dp),color=TextMuted,fontSize=11.sp)
                                DawTextField(search,{search=it},"Find instrument",Modifier.fillMaxWidth(),leadingGlyph=DawGlyph.SEARCH)
                            }
                        }
                        if(filtered.isEmpty())item(key="none"){Text("No matching instrument",Modifier.padding(12.dp),color=TextMuted,fontSize=13.sp)}
                        items(filtered,key={it.first}){(program,name)->
                            ChoiceRow(name,initialBank==0&&initial==program){onPick(program)}
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ValueDialog(title:String,initial:Int,min:Int,max:Int,description:String,onDismiss:()->Unit,onSave:(Int)->Unit){
    var text by remember{mutableStateOf(initial.toString())}
    val value=text.toIntOrNull();val valid=value!=null && value in min..max
    Modal(title,onDismiss,"Apply",valid,{onSave(value!!)}){
        Text(description,fontSize=12.sp,color=TextMuted)
        NumberField(text,{text=it},"Value ($min–$max)",Modifier.fillMaxWidth(),!valid)
        DawSlider(value=(value?:initial).coerceIn(min,max).toFloat(),onValueChange={text=it.roundToInt().toString()},valueRange=min.toFloat()..max.toFloat())
    }
}
@Composable
internal fun SnapDialog(initial:Int,length:Int,onDismiss:()->Unit,onSave:(Int,Int,Boolean)->Unit){
    var div by remember{mutableIntStateOf(initial)};var noteLength by remember{mutableIntStateOf(length)};var lengthTouched by remember{mutableStateOf(false)}
    Modal("Grid & new notes",onDismiss,"Apply",true,{onSave(div,noteLength,lengthTouched)}){
        Text("Snap grid",color=TextMuted,fontSize=12.sp)
        val opts=listOf(0 to "Free",1 to "¼",2 to "⅛",4 to "1/16",8 to "1/32",16 to "1/64",3 to "⅛ triplet",6 to "1/16 triplet")
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){opts.forEach{(d,label)->Control(label,active=d==div,pill=true,onClick={div=d})}}
        Text("Default note length",color=TextMuted,fontSize=12.sp)
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){listOf(1 to "¼",2 to "⅛",4 to "1/16",8 to "1/32").forEach{(d,label)->Control(label,active=d==noteLength,pill=true,onClick={noteLength=d;lengthTouched=true})}}
        Text("Live recording always keeps original timing. Snap selected notes explicitly after recording.",fontSize=12.sp,color=TextMuted)
    }
}
@Composable
internal fun RecordVelocityDialog(initialFixed:Boolean,initial:Int,onDismiss:()->Unit,onSave:(Boolean,Int)->Unit){
    var fixed by remember{mutableStateOf(initialFixed)};var value by remember{mutableStateOf(initial.toString())}
    val v=value.toIntOrNull();val valid=(v!=null && v in 1..127)
    Modal("Touch velocity",onDismiss,"Apply",valid,{onSave(fixed,v!!)}){
        ChoiceRow("Position-based (soft at rear, louder at front)",!fixed){fixed=false}
        ChoiceRow("Fixed touch velocity",fixed){fixed=true}
        NumberField(value,{value=it},"Default velocity (1–127)",Modifier.fillMaxWidth(),!valid)
        DawSlider(value=(v?:initial).coerceIn(1,127).toFloat(),onValueChange={value=it.roundToInt().toString()},valueRange=1f..127f)
    }
}
@Composable
internal fun NotesDialog(notes:List<MidiNote>,initial:MidiNote?,channel:Int,playhead:Long,defaultVelocity:Int,ppq:Int,onDismiss:()->Unit,
                         onSelect:(MidiNote)->Unit,onSave:(MidiNote?,Int,Long,Long,Int,Int,Boolean)->Unit,onDelete:(MidiNote)->Unit,
                         onPreview:(Int,Int,Int)->Unit,bounds:LongRange?=null,offset:Long=0L,defaultDuration:Long=ppq/2L,isOwnedCopy:(MidiNote)->Boolean={false}) {
    var chosenId by remember{mutableStateOf(initial?.onEventId)}
    val note=remember(notes,chosenId){chosenId?.let{id->notes.firstOrNull{it.onEventId==id}}}
    val sourceFree=note!=null&&isOwnedCopy(note)
    val partial=!sourceFree&&note!=null&&bounds!=null&&(note.startTick<bounds.first||note.endTick>bounds.last)
    var whole by remember(chosenId,partial){mutableStateOf(false)}
    // The normal inspector speaks in project ticks, the same coordinate system as the ruler
    // and exported MIDI. Source ticks stay internal, especially for clips moved earlier.
    val timed=bounds?.let{(it.first+offset)..(it.last+offset)}
    var key by remember(note){mutableStateOf((note?.key?:60).toString())}
    var tick by remember(note){mutableStateOf(((note?.startTick?:playhead)+offset).toString())}
    val initialEnd=playhead+defaultDuration.coerceIn(1L,0x0fffffffL)
    var end by remember(note){mutableStateOf(((note?.endTick?:bounds?.let{initialEnd.coerceAtMost(it.last)}?:initialEnd)+offset).toString())}
    var vel by remember(note){mutableStateOf((note?.velocity?:defaultVelocity).toString())}
    var ch by remember(note){mutableStateOf(((note?.channel?:channel)+1).toString())}
    val k=key.toIntOrNull();val v=vel.toIntOrNull();val c=ch.toIntOrNull()
    val start=tick.toLongOrNull();val finish=end.toLongOrNull()
    val valuesOk=k!=null&&k in 0..127&&v!=null&&v in 1..127
    val boundOk=sourceFree||timed==null||(start!=null&&finish!=null&&start in timed&&finish in timed)
    val valid=valuesOk&&if(partial)whole else boundOk&&c!=null&&c in 1..16&&start!=null&&finish!=null&&start>=0&&(finish>start||note!=null&&finish==start)
    Modal("Notes • exact values",onDismiss,if(note==null)"Add note" else if(whole)"Save whole note" else "Save note",valid,{
        if(partial&&whole&&note!=null)onSave(note,k!!,note.startTick,note.endTick,v!!,note.channel,true)
        else onSave(note,k!!,start!!-offset,finish!!-offset,v!!,c!!-1,false)
        onDismiss()
    }){
        Row(verticalAlignment=Alignment.CenterVertically){
            Text("${notes.size} notes",fontSize=12.sp,modifier=Modifier.weight(1f),color=TextMuted)
            Control("New note",active=note==null,pill=true,onClick={chosenId=null})
            if(note!=null&&!partial)Control("Delete note",onClick={onDelete(note);chosenId=null})
        }
        if(timed!=null)Text("Project ticks ${timed.first}–${timed.last} · end exclusive",color=TextMuted,fontSize=12.sp)
        if(!partial&&!boundOk)Text("The note must stay within this clip.",color=MaterialTheme.colorScheme.error,fontSize=12.sp)
        if(notes.isNotEmpty())LazyColumn(Modifier.fillMaxWidth().height(95.dp)){
            items(notes,key={it.onEventId}){n->
                val visibleStart=maxOf(n.startTick,bounds?.first?:0L)+offset
                ChoiceRow("${midiKeyName(n.key)} • tick $visibleStart • vel ${n.velocity} • ch ${n.channel+1}",chosenId==n.onEventId){chosenId=n.onEventId;onSelect(n)}
            }
        }
        if(partial){
            Text("This note crosses a clip edge. Changing its pitch or velocity affects every part of the original note. Timing and other notes stay unchanged.",color=TextMuted,fontSize=12.sp)
            if(!whole)Control("Edit whole note",onClick={whole=true})
        }
        if(!partial||whole){
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                NumberField(key,{key=it},"MIDI key",Modifier.weight(1f),(k==null || k !in 0..127))
                NumberField(vel,{vel=it},"Velocity",Modifier.weight(1f),(v==null || v !in 1..127))
                if(!partial)NumberField(ch,{ch=it},"Channel",Modifier.weight(1f),(c==null || c !in 1..16))
            }
            if(!partial)Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                NumberField(tick,{tick=it},"Start tick",Modifier.weight(1f),start==null)
                NumberField(end,{end=it},"End tick",Modifier.weight(1f),finish==null||start==null||(finish<start||note==null&&finish==start))
            }
        }
        Control("Audition ${k?.takeIf{it in 0..127}?.let(::midiKeyName)?:""}","Audition note",enabled=valuesOk&&c!=null&&c in 1..16,onClick={onPreview(k!!,v!!,c!!-1)})
    }
}
@Composable
internal fun CcDialog(points:List<CcPoint>,initial:CcPoint?,playhead:Long,channel:Int,onDismiss:()->Unit,onSave:(CcPoint?,Long,Int)->Unit,onDelete:(CcPoint)->Unit,loaded:Boolean=true,tickRange:LongRange?=null){
    var chosenId by remember{mutableStateOf(initial?.id)}
    val p=remember(points,chosenId){chosenId?.let{id->points.firstOrNull{it.id==id}?:initial?.takeIf{it.id==id}}}
    var tick by remember(p){mutableStateOf((p?.tick?:playhead).toString())};var value by remember(p){mutableStateOf((p?.value?:127).toString())}
    val t=tick.toLongOrNull();val v=value.toIntOrNull()
    val valid=loaded&&t!=null && t>=0 && (tickRange==null||t in tickRange) && (v!=null && v in 0..127)
    Modal("Channel ${channel+1} • sustain CC64",onDismiss,if(p==null)"Insert" else "Save event",valid,{onSave(p,t!!,v!!);onDismiss()}){
        if(!loaded){Text("Loading controller points…",color=TextMuted);return@Modal}
        Text("0–63 off, 64–127 on in General MIDI. Exact values are exported, including intermediate values.",fontSize=12.sp,color=TextMuted)
        if(tickRange!=null)Text("Clip ticks ${tickRange.first}–${tickRange.last}",fontSize=12.sp,color=TextMuted)
        Row(verticalAlignment=Alignment.CenterVertically){
            Text("${points.size} events",modifier=Modifier.weight(1f),fontSize=12.sp)
            Control("New CC",active=p==null,pill=true,onClick={chosenId=null})
            if(p!=null)Control("Delete CC",onClick={onDelete(p);chosenId=null})
        }
        if(points.isNotEmpty())LazyColumn(Modifier.fillMaxWidth().height(96.dp)){
            items(points,key={it.id}){e->ChoiceRow("Tick ${e.tick} • value ${e.value} • ${if(e.value>=64)"ON" else "OFF"}",chosenId==e.id){chosenId=e.id}}
        }
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
            NumberField(tick,{tick=it},"Tick",Modifier.weight(1f),t==null||t<0||(tickRange!=null&&t !in tickRange))
            NumberField(value,{value=it},"Value (0–127)",Modifier.weight(1f),(v==null || v !in 0..127))
        }
        DawSlider(value=(v?:127).coerceIn(0,127).toFloat(),onValueChange={value=it.roundToInt().toString()},valueRange=0f..127f)
    }
}

@Composable
internal fun MidiInputDialog(hardware:HardwareMidi,status:String,channel:Int,onDismiss:()->Unit,
                            onDisconnect:()->Unit,onConnect:(MidiInputChoice)->Unit) {
    var choices by remember{mutableStateOf(hardware.choices())}
    Modal("MIDI input",onDismiss,"Close",true,onDismiss) {
        Text(status,fontSize=12.sp,color=TextMuted)
        Text("Already-connected Android MIDI devices. Notes, velocity and sustain are routed to selected channel ${channel+1}. Pair Bluetooth devices in Android settings first.",fontSize=12.sp,color=TextMuted)
        Row{
            Control("Refresh",onClick={choices=hardware.choices()})
            Control("Disconnect",onClick=onDisconnect)
        }
        if(choices.isEmpty())Text("No MIDI output ports detected.",fontSize=13.sp)
        else choices.forEach{choice->
            Row(Modifier.fillMaxWidth().heightIn(min=48.dp).clickable(role=Role.Button){onConnect(choice)},verticalAlignment=Alignment.CenterVertically){
                Text(choice.name,modifier=Modifier.weight(1f),fontSize=13.sp)
                Text("Connect",fontSize=12.sp,color=Accent)
            }
        }
    }
}

@Composable
internal fun ChannelValueDialog(title:String,initial:Int,playhead:Long,onDismiss:()->Unit,onSave:(Int,Long)->Unit) {
    var value by remember{mutableStateOf(initial.toString())}
    var atStart by remember{mutableStateOf(true)}
    val v=value.toIntOrNull();val valid=v!=null && v in 0..127
    Modal(title,onDismiss,"Apply",valid,{onSave(v!!,if(atStart)0L else playhead)}) {
        Text("Applies to every track that shares this MIDI channel.",fontSize=12.sp,color=TextMuted)
        NumberField(value,{value=it},"Value (0–127)",Modifier.fillMaxWidth(),!valid)
        DawSlider(value=(v?:initial).coerceIn(0,127).toFloat(),onValueChange={value=it.roundToInt().toString()},valueRange=0f..127f)
        ChoiceRow("At project start",atStart){atStart=true}
        if(playhead>0)ChoiceRow("At playhead (tick $playhead)",!atStart){atStart=false}
    }
}
@Composable
internal fun SeekDialog(initial:Long,onDismiss:()->Unit,onSeek:(Long)->Unit) {
    var value by remember{mutableStateOf(initial.toString())}
    val v=value.toLongOrNull();val valid=v!=null && v>=0
    Modal("Seek to MIDI tick",onDismiss,"Seek",valid,{onSeek(v!!)}) {
        NumberField(value,{value=it},"Tick",Modifier.fillMaxWidth(),!valid)
    }
}
@Composable
internal fun PastePositionDialog(initialTick:Long,initialKey:Int,initialRow:Int,rowNames:List<String>,
    showRow:Boolean,showKey:Boolean,onDismiss:()->Unit,onSet:(Long,Int,Int)->Unit){
    var tick by remember(initialTick){mutableStateOf(initialTick.coerceAtLeast(0).toString())}
    var key by remember(initialKey){mutableStateOf(initialKey.toString())}
    var row by remember(initialRow){mutableIntStateOf(initialRow.takeIf{it in 1..rowNames.size}?:1)}
    val t=tick.toLongOrNull();val k=key.toIntOrNull()
    val valid=t!=null&&t in 0L..0x0fffffffL&&k!=null&&k in 0..127&&(!showRow||row in 1..rowNames.size)
    Modal("Position copy",onDismiss,"Preview",valid,{onSet(t!!,k!!,row)}){
        Text("Move the preview only. Place confirms the copy.",fontSize=12.sp,color=TextMuted)
        NumberField(tick,{tick=it},"Project tick",Modifier.fillMaxWidth(),t==null||t !in 0L..0x0fffffffL)
        if(showKey)NumberField(key,{key=it},"Pitch (0–127)",Modifier.fillMaxWidth(),k==null||k !in 0..127)
        if(showRow){
            var search by remember{mutableStateOf("")}
            val query=search.trim()
            val matches=remember(rowNames,query){
                if(query.isEmpty())rowNames.indices.toList()
                else rowNames.indices.filter{rowNames[it].contains(query,ignoreCase=true)}
            }
            val selectedIndex=matches.indexOf(row-1).coerceAtLeast(0)
            val list=rememberLazyListState(initialFirstVisibleItemIndex=selectedIndex)
            // Re-anchor only on filter changes. Selecting a row must not scroll
            // the choice list beneath the user's finger.
            LaunchedEffect(query){if(matches.isNotEmpty())list.scrollToItem(selectedIndex)}
            if(rowNames.size>12)DawTextField(search,{search=it.take(100)},"Find destination track",modifier=Modifier.fillMaxWidth())
            if(row-1 !in matches && row in 1..rowNames.size)
                Text("Selected: "+rowNames[row-1],fontSize=12.sp,color=TextMuted)
            if(matches.isEmpty())Text("No matching note tracks",fontSize=12.sp,color=TextMuted)
            else LazyColumn(Modifier.fillMaxWidth().heightIn(max=192.dp).selectableGroup(),state=list){
                items(matches.size,key={matches[it]}){i->
                    val source=matches[i]
                    ChoiceRow(rowNames[source],row==source+1){row=source+1}
                }
            }
        }
    }
}
/** One selectable source voice can have several sounding ranges on the arrangement. */
internal data class NoteChoice(val note:MidiNote,val trackName:String,val parts:List<MidiNote>)
@Composable
internal fun SelectNotesDialog(notes:List<NoteChoice>,initial:Set<Long>,onDismiss:()->Unit,onApply:(Set<Long>)->Unit) {
    var ids by remember{mutableStateOf(initial,referentialEqualityPolicy())}
    val scope=rememberCoroutineScope();var selecting by remember{mutableStateOf(false)}
    val generation=remember{longArrayOf(0L)}
    Modal("Select notes",onDismiss,"Select ${ids.size}",!selecting,{onApply(ids)}) {
        Row {
            Control("Select all",enabled=!selecting,onClick={
                val token=++generation[0];selecting=true
                scope.launch{
                    val result=withContext(Dispatchers.Default){notes.mapTo(linkedSetOf()){it.note.onEventId}}
                    if(token==generation[0]){ids=result;selecting=false}
                }
            })
            Control("Clear",onClick={generation[0]++;selecting=false;ids=emptySet()})
        }
        if(notes.isEmpty())Text("This track has no notes.")
        else LazyColumn(Modifier.fillMaxWidth().height(140.dp)) {
            items(notes,key={it.note.onEventId}){choice->
                val n=choice.note
                val selected=n.onEventId in ids
                Row(Modifier.fillMaxWidth().heightIn(min=48.dp).clip(DawChrome.ActionShape)
                    .background(if(selected)DawChrome.Selected else Color.Transparent)
                    .toggleable(value=selected,enabled=!selecting,role=Role.Checkbox){checked->ids=if(checked)ids+n.onEventId else ids-n.onEventId}
                    .padding(horizontal=8.dp,vertical=6.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    DawSelectionIndicator(selected)
                    val first=choice.parts.first()
                    val rest=if(choice.parts.size>1)" · ${choice.parts.size} linked parts" else ""
                    Text("${midiKeyName(n.key)} • tick ${first.startTick} • ch ${n.channel+1} · ${choice.trackName}$rest",fontSize=13.sp)
                }
            }
        }
    }
}

@Composable internal fun LengthDialog(initial:Long,n:Int,onDismiss:()->Unit,onApply:(Long)->Unit){
    var text by remember(initial){mutableStateOf(initial.toString())}
    val duration=text.toLongOrNull()?.takeIf{it>0}
    Modal("Note length",onDismiss,"Apply",duration!=null&&n>0,{duration?.let(onApply)}){
        Text("Set the duration of $n selected note(s). Start times stay unchanged.",color=TextMuted,fontSize=13.sp)
        NumberField(text,{text=it},"Duration (ticks)",Modifier.fillMaxWidth(),error=duration==null)
    }
}

/** Exact clip operations are an accessible counterpart to edge and body drag. */
@Composable internal fun ClipEditDialog(title:String,initialStart:Long,initialEnd:Long,splitAt:Long?,
    mode:Int,destinations:List<String>,initialRow:Int,onDismiss:()->Unit,onApply:(Long,Long,Int)->Unit){
    var row by remember(initialRow){mutableIntStateOf(initialRow)}
    var startText by remember(initialStart,initialEnd,splitAt,mode){mutableStateOf(
        (if(mode==0) splitAt?.coerceIn(initialStart+1,(initialEnd-1).coerceAtLeast(initialStart+1))?:initialStart+1
        else initialStart).toString())}
    var endText by remember(initialStart,initialEnd){mutableStateOf(initialEnd.toString())}
    val start=startText.toLongOrNull();val end=endText.toLongOrNull()
    val valid=when(mode){
        0->start!=null&&start>initialStart&&start<initialEnd
        1->start!=null&&end!=null&&start>=0&&end>start
        else->start!=null&&start>=0
    }
    Modal(title,onDismiss,"Apply",valid,{onApply(start!!,if(mode==1)end!! else initialEnd,row)}){
        Text("Timeline position: $initialStart–$initialEnd ticks",color=TextMuted,fontSize=12.sp)
        NumberField(startText,{startText=it},if(mode==0)"Split tick" else "Start tick",Modifier.fillMaxWidth(),error=start==null)
        if(mode==1)NumberField(endText,{endText=it},"End tick",Modifier.fillMaxWidth(),error=end==null)
        if(mode==0)Text("Create two clips at this position.",color=TextMuted,fontSize=12.sp)
        if(mode==2 && destinations.size>1){
            Text("Destination track",color=TextMuted,fontSize=12.sp)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max=144.dp).selectableGroup(),
                state=rememberLazyListState(initialFirstVisibleItemIndex=initialRow.coerceAtLeast(0))){
                items(destinations.size){i->ChoiceRow(destinations[i],row==i){row=i}}
            }
        }
    }
}


internal data class RecordingTarget(val channel:Int,val instrument:String)
@Composable internal fun RecordingTargetDialog(targets:List<RecordingTarget>,preferredChannel:Int,
    onDismiss:()->Unit,onStart:(RecordingTarget)->Unit){
    var selected by remember(targets){mutableStateOf(targets.firstOrNull{it.channel==preferredChannel}?:targets.firstOrNull())}
    Modal("Record MIDI",onDismiss,"Start recording",selected!=null,{selected?.let(onStart)}){
        Text("Choose a channel and its instrument. A new recording track will be created on that channel.",color=TextMuted,fontSize=12.sp)
        if(targets.isEmpty())Text("Add a MIDI channel before recording.")
        else LazyColumn(Modifier.fillMaxWidth().heightIn(max=210.dp)){
            items(targets,key={it.channel}){target->
                ChoiceRow("Channel ${target.channel+1} · ${target.instrument}",selected==target){selected=target}
            }
        }
    }
}

@Composable internal fun NewChannelDialog(defaultChannel:Int,available:Set<Int>,onDismiss:()->Unit,onAdd:(String,Int,Int)->Unit){
    var channel by remember{mutableIntStateOf(defaultChannel)}
    var program by remember{mutableIntStateOf(0)}
    var search by remember{mutableStateOf("")}
    var name by remember{mutableStateOf("")}
    val instruments=remember(search){gmInstruments.withIndex().filter{it.value.contains(search.trim(),ignoreCase=true)}}
    val focus=LocalFocusManager.current
    val context=LocalContext.current
    val debug=(context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)!=0
    // Searching is not selecting: an instrument hidden by search cannot silently be created.
    val chosenVisible=channel==9 || instruments.any{it.index==program}
    fun selectProgram(index:Int){
        program=index
        focus.clearFocus(force=true)
        if(debug)android.util.Log.d("MiniDawGrip","selected program=$index")
    }
    val channelChoices:@Composable (Boolean)->Unit={compact->
        Text("Unused MIDI channels",fontSize=13.sp,color=TextMuted)
        if(compact){
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup(),
                horizontalArrangement=Arrangement.spacedBy(4.dp)){
                for(c in 0..15)ChannelChoice(c,channel,c in available,Modifier.width(48.dp)){channel=c}
            }
        }else{
            Column(Modifier.fillMaxWidth().selectableGroup(),verticalArrangement=Arrangement.spacedBy(4.dp)){
                for(row in 0..3)Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(4.dp)){
                    for(c in row*4 until row*4+4)ChannelChoice(c,channel,c in available,Modifier.weight(1f)){channel=c}
                }
            }
        }
        Text(if(available.isEmpty())"All channels are in use. Add a track inside an existing channel."
             else "Channel ${channel+1}",fontSize=12.sp,color=TextMuted)
    }
    val nameInput:@Composable ()->Unit={
        DawTextField(name,{name=it.take(100)},"Track name (optional)",modifier=Modifier.fillMaxWidth())
    }
    val searchInput:@Composable ()->Unit={
        DawTextField(search,{search=it},"Find instrument",modifier=Modifier.fillMaxWidth(),leadingGlyph=DawGlyph.SEARCH)
    }
    val summary:@Composable ()->Unit={
        if(chosenVisible)Text("Selected instrument: ${gmInstruments[program]}",fontSize=12.sp,color=Color.White,
            maxLines=2,overflow=TextOverflow.Ellipsis)
        else Text(if(instruments.isEmpty())"No matching instrument." else "Select a result or clear the search.",
            fontSize=12.sp,color=TextMuted,maxLines=2,overflow=TextOverflow.Ellipsis)
    }
    // AlertDialog's narrow platform width plus nested vertical scrolling clipped the
    // entire filtered instrument list in landscape. The wide dialog reserves an actual
    // visible result pane; its channel settings and result list scroll independently in
    // sibling columns, never in nested vertical scroll containers.
    Dialog(onDismissRequest=onDismiss,properties=DialogProperties(usePlatformDefaultWidth=false)){
        BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal=12.dp,vertical=8.dp),contentAlignment=Alignment.Center){
            val fontScale=LocalDensity.current.fontScale
            // An IME, short desktop window or scaled labels can consume the
            // fixed result-pane height. Prefer one scrollable form when short.
            val wide=maxWidth>=480.dp&&maxHeight>=(if(fontScale>1.3f)300.dp else 226.dp)
            val short=maxHeight<350.dp
            Surface(Modifier.widthIn(max=720.dp).fillMaxWidth().heightIn(max=520.dp).fillMaxHeight(),
                shape=DawChrome.PanelShape,color=DawChrome.Panel,contentColor=DawChrome.Ink,
                border=androidx.compose.foundation.BorderStroke(1.dp,DawChrome.Line)){
                Column(Modifier.fillMaxSize().padding(horizontal=14.dp,vertical=10.dp),
                    verticalArrangement=Arrangement.spacedBy(6.dp)){
                    Text("Create MIDI channel",fontSize=18.sp,color=Color.White)
                    if(wide){
                        Row(Modifier.fillMaxWidth().weight(1f),horizontalArrangement=Arrangement.spacedBy(14.dp)){
                            Column(Modifier.weight(.92f).fillMaxHeight().verticalScroll(rememberScrollState()),
                                verticalArrangement=Arrangement.spacedBy(6.dp)){
                                // A 4x4 grid hides the optional field on a short landscape
                                // phone. Keep 48dp items, but scroll the channel choices horizontally.
                                channelChoices(short)
                                nameInput()
                            }
                            Column(Modifier.weight(1.08f).fillMaxHeight(),
                                verticalArrangement=Arrangement.spacedBy(6.dp)){
                                if(channel==9){
                                    Text("General MIDI percussion channel.",color=TextMuted)
                                }else{
                                    searchInput()
                                    LazyColumn(Modifier.fillMaxWidth().weight(1f).selectableGroup()){
                                        items(instruments,key={it.index}){item->
                                            ChoiceRow(item.value,program==item.index){selectProgram(item.index)}
                                        }
                                    }
                                    summary()
                                }
                            }
                        }
                    }else{
                        // Compact or unusually narrow screen: one lazy scroller owns the
                        // form and instrument results. After filtering, bring the search
                        // and its new results into the viewport, keeping footer actions fixed.
                        val list=rememberLazyListState()
                        LaunchedEffect(search,channel){
                            if(channel!=9&&search.isNotBlank())list.scrollToItem(2)
                        }
                        LazyColumn(Modifier.fillMaxWidth().weight(1f),state=list,
                            verticalArrangement=Arrangement.spacedBy(6.dp)){
                            item(key="channels"){Column(verticalArrangement=Arrangement.spacedBy(6.dp)){channelChoices(true)}}
                            item(key="name"){nameInput()}
                            if(channel==9)item(key="percussion"){Text("General MIDI percussion channel.",color=TextMuted)}
                            else{
                                item(key="search"){searchInput()}
                                item(key="selected"){summary()}
                                items(instruments,key={it.index}){item->
                                    ChoiceRow(item.value,program==item.index){selectProgram(item.index)}
                                }
                            }
                        }
                    }
                    HorizontalDivider(color=DawChrome.Line)
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically){
                        DawAction("Cancel",onDismiss,modifier=Modifier.weight(1f))
                        DawAction("Create channel",onClick={
                            val selectedProgram=if(channel==9)0 else program
                            if(debug)android.util.Log.d("MiniDawGrip","create channel=$channel program=$selectedProgram")
                            focus.clearFocus(force=true)
                            onAdd(name.trim().ifBlank{if(channel==9)"Drums" else gmInstruments[selectedProgram]},channel,selectedProgram)
                        },enabled=channel in available&&chosenVisible,modifier=Modifier.weight(1f),kind=DawActionKind.PRIMARY)
                    }
                }
            }
        }
    }
}

@Composable private fun ChannelChoice(c:Int,channel:Int,enabled:Boolean,modifier:Modifier,onSelect:()->Unit){
    val chosen=c==channel&&enabled
    Box(modifier.heightIn(min=48.dp).clip(DawChrome.ActionShape)
        .background(if(chosen)DawChrome.Ink else DawChrome.Field)
        .border(1.dp,if(chosen)DawChrome.Ink else DawChrome.Border,DawChrome.ActionShape)
        .selectable(selected=c==channel,enabled=enabled,role=Role.RadioButton,onClick=onSelect),
        contentAlignment=Alignment.Center){
        Text((c+1).toString(),color=if(!enabled)DawChrome.Disabled else if(chosen)DawChrome.Background else DawChrome.Ink,fontSize=13.sp,fontWeight=if(chosen)androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Medium)
    }
}

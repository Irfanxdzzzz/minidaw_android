package game.papiano.midieditor.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import game.papiano.midieditor.midi.MidiNote
import kotlin.math.roundToInt

@Composable
private fun Modal(title:String,onDismiss:()->Unit,confirm:String="Done",enabled:Boolean=true,onConfirm:()->Unit,content:@Composable ColumnScope.()->Unit){
    val height=LocalConfiguration.current.screenHeightDp
    AlertDialog(onDismissRequest=onDismiss,title={Text(title,fontSize=18.sp)},
        text={Column(Modifier.fillMaxWidth().heightIn(max=(height-145).coerceAtLeast(105).dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp),content=content)},
        confirmButton={TextButton(onClick=onConfirm,enabled=enabled,modifier=Modifier.heightIn(min=48.dp)){Text(confirm)}},
        dismissButton={TextButton(onClick=onDismiss,modifier=Modifier.heightIn(min=48.dp)){Text("Cancel")}},
        containerColor=Panel,titleContentColor=Color.White,textContentColor=Color(0xFFE1E4E8))
}
@Composable
private fun NumberField(value:String,onChange:(String)->Unit,label:String,modifier:Modifier=Modifier,error:Boolean=false,decimal:Boolean=false){
    OutlinedTextField(value,onValueChange={s->if(s.all{it.isDigit()||(decimal&&it=='.')} && s.length<=18)onChange(s)},modifier=modifier,
        label={Text(label,maxLines=1)},singleLine=true,isError=error,
        keyboardOptions=KeyboardOptions(keyboardType=if(decimal)KeyboardType.Decimal else KeyboardType.Number))
}
@Composable
private fun ChoiceRow(text:String,selected:Boolean,onClick:()->Unit){
    Row(Modifier.fillMaxWidth().heightIn(min=48.dp).semantics{this.selected=selected}.clickable(role=Role.RadioButton,onClick=onClick),verticalAlignment=Alignment.CenterVertically){
        RadioButton(selected=selected,onClick=null,modifier=Modifier.padding(horizontal=8.dp))
        Text(text,fontSize=13.sp)
    }
}
@Composable
internal fun TextDialog(title:String,initial:String,action:String,onDismiss:()->Unit,onSave:(String)->Unit){
    var text by remember{mutableStateOf(initial)}
    Modal(title,onDismiss,action,text.isNotBlank() && text.length<=100,{onSave(text.trim())}){
        OutlinedTextField(text,{text=it.take(100)},label={Text("Name")},singleLine=true,modifier=Modifier.fillMaxWidth())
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
internal fun NewTrackDialog(initial:String,defaultChannel:Int,used:Set<Int>,onDismiss:()->Unit,onAdd:(String,Int)->Unit){
    var name by remember{mutableStateOf(initial)};var ch by remember{mutableIntStateOf(defaultChannel)}
    Modal("New MIDI track",onDismiss,"Create",name.isNotBlank(),{onAdd(name.trim(),ch)}){
        OutlinedTextField(name,{name=it.take(100)},label={Text("Track name")},singleLine=true,modifier=Modifier.fillMaxWidth())
        Text("Channel (1–16)",fontSize=13.sp)
        ChannelGrid(ch){ch=it}
        Text(if(ch in used)"Channel ${ch+1} is shared. Its current instrument, pedal and channel controls stay shared." else if(ch==9)"Channel 10 is the General MIDI percussion channel." else "Unused MIDI channel. Set its instrument in the channel panel.",fontSize=12.sp,color=TextMuted)
    }
}
@Composable
private fun ChannelGrid(selected:Int,onChoose:(Int)->Unit){
    Column {
        for(row in 0..3){
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(1.dp)){
                for(c in row*4 until row*4+4){
                    Box(Modifier.weight(1f).heightIn(min=48.dp).background(if(c==selected)Accent.copy(alpha=.2f)else SurfaceDark)
                        .semantics{this.selected=c==selected}.clickable(role=Role.RadioButton){onChoose(c)},contentAlignment=Alignment.Center){Text((c+1).toString(),color=if(c==selected)Accent else Color.White,fontSize=13.sp)}
                }
            }
        }
    }
}
@Composable
internal fun ChannelDialog(current:Int,existing:List<Int>,onDismiss:()->Unit,onSave:(Int,Boolean)->Unit){
    var ch by remember{mutableIntStateOf(current)};var remap by remember{mutableStateOf(false)}
    Modal("MIDI channel",onDismiss,"Apply",true,{onSave(ch,remap)}){
        Text(if(existing.isEmpty())"This track has no channel messages." else "Existing channels: "+existing.joinToString(", "){(it+1).toString()},fontSize=12.sp,color=TextMuted)
        ChannelGrid(ch){ch=it}
        ChoiceRow("Select channel for new notes and controls",!remap){remap=false}
        ChoiceRow("Move this track's channel ${current+1} events to ${ch+1}",remap){remap=true}
        Text("Tracks are separate containers; instruments, volume, pan and sustain apply to the MIDI channel.",fontSize=12.sp,color=TextMuted)
    }
}
@Composable
internal fun TrackDialog(initial:String,index:Int,count:Int,onDismiss:()->Unit,onRename:(String)->Unit,onMove:(Int)->Unit,onDelete:()->Unit){
    var name by remember{mutableStateOf(initial)};var confirmDelete by remember{mutableStateOf(false)}
    Modal("Track options",onDismiss,if(confirmDelete)"Delete track" else "Save name",if(confirmDelete)count>1 else name.isNotBlank(),{if(confirmDelete)onDelete()else onRename(name.trim())}){
        if(confirmDelete)Text("Delete this track and its events? The edit can be undone. If imported notes cross track boundaries, delete those note pairs first.")
        else{
            OutlinedTextField(name,{name=it.take(100)},label={Text("Track name")},singleLine=true,modifier=Modifier.fillMaxWidth())
            Row{
                Control("Move up","Move track earlier",enabled=index>0,onClick={onMove(index-1)})
                Control("Move down","Move track later",enabled=index<count-1,onClick={onMove(index+1)})
                Control("Delete track",enabled=count>1,onClick={confirmDelete=true})
            }
            Text("Changing track order changes event order at identical MIDI ticks; track identity stays intact.",fontSize=12.sp,color=TextMuted)
        }
    }
}
@Composable
internal fun ProgramDialog(channel:Int,initial:Int,msb:Int,lsb:Int,playhead:Long,onDismiss:()->Unit,onSave:(Int,Int,Int,Long)->Unit){
    var p by remember{mutableStateOf(initial.toString())};var m by remember{mutableStateOf(msb.toString())};var l by remember{mutableStateOf(lsb.toString())}
    var search by remember{mutableStateOf("")};var atStart by remember{mutableStateOf(true)}
    val program=p.toIntOrNull();val bankM=m.toIntOrNull();val bankL=l.toIntOrNull()
    val valid=(program!=null && program in 0..127) && (bankM!=null && bankM in 0..127) && (bankL!=null && bankL in 0..127)
    val filtered=remember(search){gmInstruments.withIndex().filter{it.value.contains(search,ignoreCase=true)||it.index.toString()==search}}
    Modal("Channel ${channel+1} instrument",onDismiss,"Apply",valid,{onSave(program!!,bankM!!,bankL!!,if(atStart)0L else playhead)}){
        Text("General MIDI program (0–127). All tracks on this channel use the same program at each tick.",fontSize=12.sp,color=TextMuted)
        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
            NumberField(p,{p=it},"Program",Modifier.weight(1f),(program==null || program !in 0..127))
            NumberField(m,{m=it},"Bank MSB",Modifier.weight(1f),(bankM==null || bankM !in 0..127))
            NumberField(l,{l=it},"Bank LSB",Modifier.weight(1f),(bankL==null || bankL !in 0..127))
        }
        Text(program?.let{gmInstruments.getOrNull(it)}?:"Choose a valid program",fontSize=13.sp,color=Accent)
        OutlinedTextField(search,{search=it},label={Text("Find GM instrument")},singleLine=true,modifier=Modifier.fillMaxWidth())
        LazyColumn(Modifier.fillMaxWidth().height(134.dp)){
            items(filtered,key={it.index}){entry->
                ChoiceRow("${entry.index.toString().padStart(3,'0')}  ${entry.value}",entry.index==program){p=entry.index.toString()}
            }
        }
        ChoiceRow("Set at the beginning (recommended)",atStart){atStart=true}
        if(playhead>0)ChoiceRow("Change instrument at tick $playhead",!atStart){atStart=false}
        Text("Custom bank/program availability depends on the loaded SoundFont. MIDI retains the bank and program numbers.",fontSize=12.sp,color=TextMuted)
    }
}
@Composable
internal fun ValueDialog(title:String,initial:Int,min:Int,max:Int,description:String,onDismiss:()->Unit,onSave:(Int)->Unit){
    var text by remember{mutableStateOf(initial.toString())}
    val value=text.toIntOrNull();val valid=value!=null && value in min..max
    Modal(title,onDismiss,"Apply",valid,{onSave(value!!)}){
        Text(description,fontSize=12.sp,color=TextMuted)
        NumberField(text,{text=it},"Value ($min–$max)",Modifier.fillMaxWidth(),!valid)
        Slider(value=(value?:initial).coerceIn(min,max).toFloat(),onValueChange={text=it.roundToInt().toString()},valueRange=min.toFloat()..max.toFloat())
    }
}
@Composable
internal fun SnapDialog(initial:Int,length:Int,onDismiss:()->Unit,onSave:(Int,Int)->Unit){
    var div by remember{mutableIntStateOf(initial)};var noteLength by remember{mutableIntStateOf(length)}
    Modal("Grid & new notes",onDismiss,"Apply",true,{onSave(div,noteLength)}){
        Text("Snap grid",color=TextMuted,fontSize=12.sp)
        val opts=listOf(0 to "Free",1 to "¼",2 to "⅛",4 to "1/16",8 to "1/32",16 to "1/64",3 to "⅛ triplet",6 to "1/16 triplet")
        Row(Modifier.horizontalScroll(rememberScrollState())){opts.forEach{(d,label)->Control(label,active=d==div,onClick={div=d})}}
        Text("Default note length",color=TextMuted,fontSize=12.sp)
        Row(Modifier.horizontalScroll(rememberScrollState())){listOf(1 to "¼",2 to "⅛",4 to "1/16",8 to "1/32").forEach{(d,label)->Control(label,active=d==noteLength,onClick={noteLength=d})}}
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
        Slider(value=(v?:initial).coerceIn(1,127).toFloat(),onValueChange={value=it.roundToInt().toString()},valueRange=1f..127f)
    }
}
@Composable
internal fun NotesDialog(notes:List<MidiNote>,initial:MidiNote?,channel:Int,playhead:Long,defaultVelocity:Int,ppq:Int,onDismiss:()->Unit,
                         onSelect:(MidiNote)->Unit,onSave:(MidiNote?,Int,Long,Long,Int,Int)->Unit,onDelete:(MidiNote)->Unit,onPreview:(Int,Int,Int)->Unit){
    var chosenId by remember{mutableStateOf(initial?.onEventId)}
    val note=remember(notes,chosenId){chosenId?.let{id->notes.firstOrNull{it.onEventId==id}}}
    var key by remember(note){mutableStateOf((note?.key?:60).toString())}
    var tick by remember(note){mutableStateOf((note?.startTick?:playhead).toString())}
    var end by remember(note){mutableStateOf((note?.endTick?:playhead+ppq/2).toString())}
    var vel by remember(note){mutableStateOf((note?.velocity?:defaultVelocity).toString())}
    var ch by remember(note){mutableStateOf(((note?.channel?:channel)+1).toString())}
    val k=key.toIntOrNull();val start=tick.toLongOrNull();val finish=end.toLongOrNull();val v=vel.toIntOrNull();val c=ch.toIntOrNull()
    val valid=(k!=null && k in 0..127) && (v!=null && v in 1..127) && (c!=null && c in 1..16) && start!=null && finish!=null && start>=0 && (finish>start || note!=null&&finish==start)
    Modal("Notes • exact values",onDismiss,if(note==null)"Add note" else "Save note",valid,{onSave(note,k!!,start!!,finish!!,v!!,c!!-1);onDismiss()}){
        Row(verticalAlignment=Alignment.CenterVertically){
            Text("${notes.size} notes",fontSize=12.sp,modifier=Modifier.weight(1f),color=TextMuted)
            Control("New note",active=note==null,onClick={chosenId=null})
            if(note!=null)Control("Delete note",onClick={onDelete(note);chosenId=null})
        }
        if(notes.isNotEmpty())LazyColumn(Modifier.fillMaxWidth().height(95.dp)){
            items(notes,key={it.onEventId}){n->
                ChoiceRow("${midiKeyName(n.key)} • tick ${n.startTick} • vel ${n.velocity} • ch ${n.channel+1}",chosenId==n.onEventId){chosenId=n.onEventId;onSelect(n)}
            }
        }
        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
            NumberField(key,{key=it},"MIDI key",Modifier.weight(1f),(k==null || k !in 0..127))
            NumberField(vel,{vel=it},"Velocity",Modifier.weight(1f),(v==null || v !in 1..127))
            NumberField(ch,{ch=it},"Channel",Modifier.weight(1f),(c==null || c !in 1..16))
        }
        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
            NumberField(tick,{tick=it},"Start tick",Modifier.weight(1f),start==null)
            NumberField(end,{end=it},"End tick",Modifier.weight(1f),finish==null||start==null||(finish<start||note==null&&finish==start))
        }
        Control("Audition ${k?.takeIf{it in 0..127}?.let(::midiKeyName)?:""}","Audition note",enabled=(k!=null && k in 0..127) && (v!=null && v in 1..127) && (c!=null && c in 1..16),onClick={onPreview(k!!,v!!,c!!-1)})
    }
}
@Composable
internal fun CcDialog(points:List<CcPoint>,initial:CcPoint?,playhead:Long,channel:Int,onDismiss:()->Unit,onSave:(CcPoint?,Long,Int)->Unit,onDelete:(CcPoint)->Unit){
    var chosenId by remember{mutableStateOf(initial?.id)}
    val p=remember(points,chosenId){chosenId?.let{id->points.firstOrNull{it.id==id}}}
    var tick by remember(p){mutableStateOf((p?.tick?:playhead).toString())};var value by remember(p){mutableStateOf((p?.value?:127).toString())}
    val t=tick.toLongOrNull();val v=value.toIntOrNull()
    val valid=t!=null && t>=0 && (v!=null && v in 0..127)
    Modal("Channel ${channel+1} • sustain CC64",onDismiss,if(p==null)"Insert" else "Save event",valid,{onSave(p,t!!,v!!);onDismiss()}){
        Text("0–63 off, 64–127 on in General MIDI. Exact values are exported, including intermediate values.",fontSize=12.sp,color=TextMuted)
        Row(verticalAlignment=Alignment.CenterVertically){
            Text("${points.size} events",modifier=Modifier.weight(1f),fontSize=12.sp)
            Control("New CC",active=p==null,onClick={chosenId=null})
            if(p!=null)Control("Delete CC",onClick={onDelete(p);chosenId=null})
        }
        if(points.isNotEmpty())LazyColumn(Modifier.fillMaxWidth().height(96.dp)){
            items(points,key={it.id}){e->ChoiceRow("Tick ${e.tick} • value ${e.value} • ${if(e.value>=64)"ON" else "OFF"}",chosenId==e.id){chosenId=e.id}}
        }
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
            NumberField(tick,{tick=it},"Tick",Modifier.weight(1f),t==null)
            NumberField(value,{value=it},"Value (0–127)",Modifier.weight(1f),(v==null || v !in 0..127))
        }
        Slider(value=(v?:127).coerceIn(0,127).toFloat(),onValueChange={value=it.roundToInt().toString()},valueRange=0f..127f)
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
        Slider(value=(v?:initial).coerceIn(0,127).toFloat(),onValueChange={value=it.roundToInt().toString()},valueRange=0f..127f)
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
internal fun SelectNotesDialog(notes:List<MidiNote>,initial:Set<Long>,onDismiss:()->Unit,onApply:(Set<Long>)->Unit) {
    var ids by remember{mutableStateOf(initial)}
    Modal("Select notes",onDismiss,"Select ${ids.size}",true,{onApply(ids)}) {
        Row {
            Control("Select all",onClick={ids=notes.map{it.onEventId}.toSet()})
            Control("Clear",onClick={ids=emptySet()})
        }
        if(notes.isEmpty())Text("This track has no notes.")
        else LazyColumn(Modifier.fillMaxWidth().height(140.dp)) {
            items(notes,key={it.onEventId}){n->
                val selected=n.onEventId in ids
                Row(Modifier.fillMaxWidth().heightIn(min=48.dp).clickable(role=Role.Checkbox){ids=if(selected)ids-n.onEventId else ids+n.onEventId},verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(checked=selected,onCheckedChange=null,modifier=Modifier.padding(horizontal=8.dp))
                    Text("${midiKeyName(n.key)} • tick ${n.startTick} • ch ${n.channel+1}",fontSize=13.sp)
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

package game.papiano.midieditor

import game.papiano.midieditor.midi.OwnedMidiNote
import game.papiano.midieditor.midi.ClipNoteSpan
import game.papiano.midieditor.midi.MidiNote
import game.papiano.midieditor.midi.MidiClip
import game.papiano.midieditor.midi.MidiCodec
import game.papiano.midieditor.midi.MidiProject
import game.papiano.midieditor.midi.PendingChannelTake
import game.papiano.midieditor.midi.NewMidiNote
import game.papiano.midieditor.midi.RecordedControl
import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

data class ProjectInfo(val id: String, val name: String, val modified: Long)
data class OpenProject(val id: String, val project: MidiProject,val committedTakeId:String?=project.committedTakeId)

internal const val MAX_MIDI_BYTES = 32 * 1024 * 1024

internal fun InputStream.readBounded(limit: Int): ByteArray {
    val result = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        if (count == 0) continue
        require(result.size() <= limit - count) { "File is larger than the supported limit" }
        result.write(buffer, 0, count)
    }
    return result.toByteArray()
}

/** Private local file: metadata + canonical SMF Type 1, committed with atomic replacement. */
class ProjectStore(private val directory: File) {
    init { check(directory.mkdirs() || directory.isDirectory) }
    private fun file(id: String): File {
        require(UUID.fromString(id).toString() == id) { "Invalid project ID" }
        return File(directory, "$id.mdw")
    }

    @Synchronized
    fun create(project: MidiProject): OpenProject {
        val opened = OpenProject(UUID.randomUUID().toString(), project)
        save(opened)
        return opened
    }

    @Synchronized
    fun save(opened: OpenProject) {
        val normalized = normalizeName(opened.project.name)
        val bytes = MidiCodec.writeSource(opened.project) // project display name is stored in the wrapper, not the SMF
        require(bytes.size <= MAX_MIDI_BYTES) { "Project exceeds the file limit" }
        val target = file(opened.id)
        val temp = File.createTempFile("save-", ".tmp", directory)
        try {
            FileOutputStream(temp).use { output ->
                val data = DataOutputStream(BufferedOutputStream(output))
                data.writeInt(MAGIC)
                data.writeUTF(normalized)
                data.writeInt(bytes.size)
                data.write(bytes)
                if (opened.project.clipLayout.isNotEmpty()) {
                    val rows=opened.project.tracks.mapIndexed { i,t->t.id to i.toLong() }.toMap()
                    writeClips(data,opened.project.clipLayout.map { it.copy(trackId=rows.getValue(it.trackId)) })
                }
                opened.committedTakeId?.let{data.writeInt(TAKE_MAGIC);data.writeUTF(it)}
                if(opened.project.ownedNotes.isNotEmpty()){
                    val rows=opened.project.tracks.mapIndexed{i,t->t.id to i.toLong()}.toMap()
                    writeOwned(data,opened.project.ownedNotes.map{o->o.copy(note=o.note.copy(trackId=rows.getValue(o.note.trackId),offTrackId=rows.getValue(o.note.offTrackId)))})
                }
                data.flush()
                output.fd.sync()
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    @Synchronized
    fun open(id: String): OpenProject = DataInputStream(BufferedInputStream(file(id).inputStream())).use {
        val name = readName(it)
        val size = it.readInt()
        require(size in 14..MAX_MIDI_BYTES) { "Invalid project data size" }
        val bytes = ByteArray(size)
        it.readFully(bytes)
        val metadata=readMetadata(it);val clips=metadata.first
        val source=MidiCodec.read(bytes,name)
        require(clips.all { c->c.trackId>=0L && c.trackId<source.tracks.size.toLong() }) { "Invalid stored clip track" }
        var fresh=source.tracks.maxOf{t->t.events.maxOfOrNull{e->e.id}?:-1L}
        val restored=source.copy(clipLayout=clips,committedTakeId=metadata.second,ownedNotes=metadata.third.map{o->
            o.copy(note=o.note.copy(onEventId=++fresh,offEventId=++fresh))
        })
        // Load prepares the arranged playback snapshot on the caller's storage worker.
        // Invalid arrangements surface in the import/open error path, never during gestures.
        restored.playbackView()
        OpenProject(id,restored)
    }

    @Synchronized
    fun list(): List<ProjectInfo> = directory.listFiles { f -> f.isFile && f.extension == "mdw" }
        .orEmpty().mapNotNull { f ->
            runCatching {
                val id = f.nameWithoutExtension
                file(id)
                DataInputStream(BufferedInputStream(f.inputStream())).use {
                    ProjectInfo(id, readName(it), f.lastModified())
                }
            }.getOrNull()
        }.sortedByDescending { it.modified }

    @Synchronized
    fun rename(id: String, newName: String) {
        val normalized = normalizeName(newName)
        val target = file(id)
        val temp = File.createTempFile("rename-", ".tmp", directory)
        try {
            DataInputStream(BufferedInputStream(target.inputStream())).use { input ->
                val previous = readName(input)
                val size = input.readInt()
                require(size in 14..MAX_MIDI_BYTES) { "Invalid project data size" }
                if (previous == normalized) return
                FileOutputStream(temp).use { raw ->
                    val output = DataOutputStream(BufferedOutputStream(raw))
                    output.writeInt(MAGIC)
                    output.writeUTF(normalized)
                    output.writeInt(size)
                    // Only the wrapper changed. Preserve every original embedded SMF byte.
                    val buffer = ByteArray(16 * 1024)
                    var remaining = size
                    while (remaining > 0) {
                        val n = minOf(buffer.size, remaining)
                        input.readFully(buffer, 0, n)
                        output.write(buffer, 0, n)
                        remaining -= n
                    }
                    val metadata=readMetadata(input)
                    if(metadata.first.isNotEmpty())writeClips(output,metadata.first)
                    metadata.second?.let{output.writeInt(TAKE_MAGIC);output.writeUTF(it)}
                    if(metadata.third.isNotEmpty())writeOwned(output,metadata.third)
                    output.flush()
                    raw.fd.sync()
                }
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    @Synchronized
    fun delete(id: String) {
        check(file(id).delete()) { "Could not delete project" }
        journal(id).delete()
    }

    // MDW1 readers below remain compatible with original files with no trailer.
    // Public .mid files never contain this private metadata. Track ordinals survive SMF reparse.
    private fun writeClips(out:DataOutputStream, clips:List<MidiClip>) {
        require(clips.size in 1..65536){"Too many arrangement clips"}
        val owners=clips.any{it.pedalOwner}
        val extended=owners || clips.any{it.automationOrigin!=it.sourceStart||it.deleted}
        out.writeInt(if(owners)CLIP_MAGIC_3 else if(extended)CLIP_MAGIC_2 else CLIP_MAGIC);out.writeInt(clips.size)
        for(c in clips) {
            out.writeLong(c.id);out.writeLong(c.trackId);out.writeLong(c.sourceStart);out.writeLong(c.sourceEnd)
            out.writeLong(c.startTick);out.writeLong(c.endTick);out.writeLong(c.offset)
            if(extended){out.writeLong(c.automationOrigin);out.writeBoolean(c.deleted)}
            if(owners)out.writeBoolean(c.pedalOwner)
        }
    }
    private fun trailer(input:DataInputStream):Int? {
        val first=input.read()
        if(first<0)return null
        return (first shl 24) or (input.readUnsignedByte() shl 16) or (input.readUnsignedByte() shl 8) or input.readUnsignedByte()
    }
    private fun readMetadata(input:DataInputStream):Triple<List<MidiClip>,String?,List<OwnedMidiNote>> {
        var magic=trailer(input)
        val clips=if(magic==CLIP_MAGIC || magic==CLIP_MAGIC_2 || magic==CLIP_MAGIC_3){
            val owners=magic==CLIP_MAGIC_3
            val extended=magic!=CLIP_MAGIC
            val n=input.readInt();require(n in 1..65536){"Invalid arrangement size"}
            List(n){ val c=MidiClip(input.readLong(),input.readLong(),input.readLong(),input.readLong(),input.readLong(),input.readLong(),input.readLong());if(extended)c.copy(automationOrigin=input.readLong(),deleted=input.readBoolean(),pedalOwner=owners && input.readBoolean()) else c }.also{magic=trailer(input)}
        }else emptyList()
        val take=if(magic==TAKE_MAGIC)input.readUTF().also{require(UUID.fromString(it).toString()==it);magic=trailer(input)}else null
        val notes=if(magic==OWN_MAGIC)readOwned(input).also{magic=trailer(input)}else emptyList()
        require(magic==null){"Invalid project metadata"}
        return Triple(clips,take,notes)
    }
    private fun writeOwned(out:DataOutputStream,notes:List<OwnedMidiNote>){
        val size=notes.sumOf{33L+24L*it.spans.size}
        require(size<=MAX_MIDI_BYTES){"Private notes exceed the project limit"}
        out.writeInt(OWN_MAGIC);out.writeInt(notes.size)
        for(o in notes){
            val n=o.note
            out.writeInt(n.trackId.toInt());out.writeInt(n.offTrackId.toInt())
            out.writeLong(n.startTick);out.writeLong(n.endTick)
            out.writeByte(n.channel);out.writeByte(n.key);out.writeByte(n.velocity)
            out.writeByte(o.offCommand);out.writeByte(o.releaseVelocity);out.writeInt(o.spans.size)
            for(span in o.spans){out.writeLong(span.clipId);out.writeLong(span.from);out.writeLong(span.until)}
        }
    }
    private fun readOwned(input:DataInputStream):List<OwnedMidiNote>{
        val count=input.readInt()
        require(count in 1..minOf(MidiCodec.MAX_EVENTS/2,MAX_MIDI_BYTES/57)){"Invalid private note count"}
        var budget=MAX_MIDI_BYTES.toLong()
        return List(count){i->
            val on=input.readInt().toLong();val off=input.readInt().toLong()
            val start=input.readLong();val end=input.readLong()
            val ch=input.readUnsignedByte();val key=input.readUnsignedByte();val vel=input.readUnsignedByte()
            val command=input.readUnsignedByte();val release=input.readUnsignedByte();val spans=input.readInt()
            budget-=33L+24L*spans
            require(spans in 1..65536 && budget>=0){"Invalid private note spans"}
            OwnedMidiNote(MidiNote(on,i.toLong()*2,i.toLong()*2+1,ch,key,start,end,vel,off),command,release,
                List(spans){ClipNoteSpan(input.readLong(),input.readLong(),input.readLong())})
        }
    }
    private fun journal(id:String)=File(directory,file(id).name+".take")

    /** A small private draft, never an exported MIDI or a project row. Atomic replacement
     * keeps the previous complete checkpoint if power is lost during writing. */
    @Synchronized fun writeTake(id:String,take:PendingChannelTake) {
        require(UUID.fromString(take.id).toString()==take.id)
        require(take.channel in 0..15 && take.startTick>=0 && take.endTick>=take.startTick)
        require(take.notes.size.toLong()*2+take.controls.size<=MidiCodec.MAX_EVENTS)
        val target=journal(id)
        val temp=File.createTempFile("take-", ".tmp",directory)
        try{
            FileOutputStream(temp).use{raw->
                val out=DataOutputStream(BufferedOutputStream(raw))
                out.writeInt(TAKE_MAGIC);out.writeUTF(take.id);out.writeInt(take.channel);out.writeLong(take.startTick);out.writeLong(take.endTick)
                out.writeInt(take.notes.size)
                for(n in take.notes){out.writeInt(n.key);out.writeLong(n.startTick);out.writeLong(n.endTick);out.writeInt(n.velocity)}
                out.writeInt(take.controls.size)
                for(c in take.controls){out.writeLong(c.tick);out.writeInt(c.controller);out.writeInt(c.value)}
                out.flush();raw.fd.sync()
            }
            Files.move(temp.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        }finally{temp.delete()}
    }
    @Synchronized fun pendingTake(id:String,committed:String?):PendingChannelTake? {
        val path=journal(id)
        if(!path.exists())return null
        val take=DataInputStream(BufferedInputStream(path.inputStream())).use{input->
            require(input.readInt()==TAKE_MAGIC){"Invalid recording recovery data"}
            val key=input.readUTF();require(UUID.fromString(key).toString()==key)
            val channel=input.readInt();require(channel in 0..15)
            val start=input.readLong();val end=input.readLong();require(start>=0 && end>=start)
            val count=input.readInt();require(count in 0..MidiCodec.MAX_EVENTS/2)
            val notes=List(count){NewMidiNote(0,channel,input.readInt(),input.readLong(),input.readLong(),input.readInt())}
            val cc=input.readInt();require(cc>=0 && cc+count*2<=MidiCodec.MAX_EVENTS)
            val controls=List(cc){RecordedControl(0,channel,input.readLong(),input.readInt(),input.readInt())}
            require(input.read()==-1)
            PendingChannelTake(key,channel,start,end,notes,controls)
        }
        if(take.id==committed){path.delete();return null}
        return take
    }
    @Synchronized fun quarantineTake(id:String){
        val path=journal(id)
        if(path.exists())Files.move(path.toPath(),File(directory,path.name+".corrupt-"+UUID.randomUUID()).toPath(),StandardCopyOption.ATOMIC_MOVE)
    }
    @Synchronized fun discardTake(id:String){val path=journal(id);if(path.exists())check(path.delete()){"Could not clear recording recovery"}}

    private fun readName(input: DataInputStream): String {
        require(input.readInt() == MAGIC) { "Not a MiniDAW project" }
        return normalizeName(input.readUTF())
    }

    companion object {
        private const val OWN_MAGIC = 0x4f574e31 // OWN1 private clip-local notes
        private const val TAKE_MAGIC = 0x54414b31 // TAK1
        private const val CLIP_MAGIC_3 = 0x434c5033 // CLP3: durable canonical pedal ownership
        private const val CLIP_MAGIC_2 = 0x434c5032 // CLP2: retain pedal inheritance across split
        private const val CLIP_MAGIC = 0x434c5031 // CLP1
        private const val MAGIC = 0x4d445731 // MDW1
        fun normalizeName(value: String): String = value.trim()
            .replace(Regex("[\\p{Cntrl}]"), "").trim().take(80)
            .also { require(it.isNotBlank()) { "Enter a project name" } }

        fun exportFileName(name: String): String {
            // Projects with valid names keep their spelling. Avoid hidden extension-only
            // filenames, and ensure a missing/legacy project label still has a MIDI basename.
            val safe = name.trim().replace(Regex("[\\p{Cntrl}]"), "").trim().take(80)
                .replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().trimEnd('.').trim()
            val extension = Regex("(?i)\\.midi?$").find(safe)
            val base = (if (extension==null) safe else safe.substring(0,extension.range.first))
                .trim('.',' ').ifBlank { "Project" }
            return base + (extension?.value ?: ".mid")
        }
    }
}

package game.papiano.midieditor

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import game.papiano.midieditor.audio.SoundFontEngine
import game.papiano.midieditor.midi.MidiCodec
import game.papiano.midieditor.midi.MidiProject
import game.papiano.midieditor.midi.PendingChannelTake
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ProjectSession(val id: String)

class AppModel(application: Application, private val exportState: SavedStateHandle) : AndroidViewModel(application) {
    private val resolver = application.contentResolver
    private val store by lazy { ProjectStore(File(application.filesDir, "projects")) }
    private val audioDirectory = File(application.filesDir, "soundfont")
    private val bankPrefs = application.getSharedPreferences("minidaw-soundfont", 0)
    // Immutable selected files + one atomic preference commit keep bytes and display name
    // together across crashes. Existing installations have custom.sf2 but no bank preference.
    private fun selectedBank():Pair<File,String>? {
        val key=bankPrefs.getString("file",null)
        if(key=="builtin")return null
        if(key!=null && !Regex("bank-[a-zA-Z0-9-]+[.]sf2").matches(key))return null
        val f=File(audioDirectory,key?:"custom.sf2")
        return if(f.isFile)f to (bankPrefs.getString("name",null)?:"Custom SoundFont") else null
    }
    private fun installSavedBank():Boolean {
        val selected=selectedBank()
        return selected?.let{engine.loadSoundFont(it.first.absolutePath,it.second)}==true || engine.loadDefaultSoundFont()
    }
    private fun bankStatus()=engine.soundFontName ?: "SoundFont unavailable"
    val engine = SoundFontEngine(application)
    var projects by mutableStateOf(emptyList<ProjectInfo>())
        private set
    // Navigation observes only the opened project, not every note edit. The editor
    // owns its live state; the latest immutable snapshot is kept separately for
    // persistence/export and Activity recreation.
    var current by mutableStateOf<ProjectSession?>(null, referentialEqualityPolicy())
        private set
    private var working: OpenProject? = null
    fun editorSnapshot(): MidiProject? = working?.project
    private var recoveredDraft:PendingChannelTake?=null
    fun recoveredTake():PendingChannelTake?=recoveredDraft
    private var draftWriting:Job?=null
    private var pendingDraft:Pair<String,PendingChannelTake?>?=null

    /** Conflated capture checkpoints: audio/gesture callbacks never wait for disk. A completed
     * take remains recoverable until the same ID is atomically committed with the project. */
    fun checkpointTake(take:PendingChannelTake?){
        val opened=working?:return
        val previous=recoveredDraft
        recoveredDraft=take
        if(take==null && previous!=null && opened.committedTakeId==previous.id){
            requestAutosave(opened,immediate=true)
            return
        }
        pendingDraft=opened.id to take
        if(draftWriting?.isActive==true)return
        draftWriting=viewModelScope.launch{
            while(true){
                val entry=pendingDraft?:break
                pendingDraft=null
                try{
                    withContext(Dispatchers.IO){ storageLock.withLock{
                        val draft=entry.second
                        if(draft==null)store.discardTake(entry.first)else store.writeTake(entry.first,draft)
                    }}
                }catch(e:CancellationException){throw e}
                catch(e:Exception){
                    val detail=e.message ?: "storage error"
                    show("Recording recovery checkpoint failed: "+detail)
                }
            }
        }
    }
    private fun showProject(opened: OpenProject,draft:PendingChannelTake?=null) {
        recoveredDraft=draft
        working = opened
        editorActive = true
        current = ProjectSession(opened.id)
        saved = true
        ensureOutputForEditor()
    }
    private var operationBusy by mutableStateOf(false)
    private var writingExport by mutableStateOf(false)
    val busy: Boolean get() = operationBusy || writingExport
    var soundFontStatus by mutableStateOf("Loading SoundFont")
        private set
    var soundFontLoading by mutableStateOf(true)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var saved by mutableStateOf(true)
        private set
    private val storageLock = Mutex()
    private val audioLock = Mutex()
    @Volatile private var foreground = false
    @Volatile private var editorActive = false
    private val autosave = AutosaveQueue<OpenProject>()
    private var autosaveWorker: Job? = null
    private var autosaveWake: CompletableDeferred<Unit>? = null
    private val exportFiles = StagedMidiExports(File(application.noBackupFilesDir, "midi-exports"))
    internal var preparedExport by mutableStateOf<ExportRequest?>(null)
        private set
    private val pickerTokenKey = "minidaw-create-document-token"
    private val initialBankReady = CompletableDeferred<Unit>()
    private var fontResultQueued = false

    init {
        viewModelScope.launch {
            try {
                projects = withContext(Dispatchers.IO) { store.list() }
            } catch (e: Exception) {
                show("Cannot open projects: ${e.message ?: "storage error"}")
            }
        }
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                audioLock.withLock {
                    runCatching { installSavedBank() && (!foreground || !editorActive || engine.start()) }.getOrDefault(false)
                }
            }
            soundFontLoading = fontResultQueued
            soundFontStatus = if (fontResultQueued) "Loading SoundFont" else bankStatus()
            initialBankReady.complete(Unit)
            if (!loaded && !fontResultQueued) show("SoundFont could not start. MIDI editing and export are still available.")
            else ensureOutputForEditor()
        }
    }

    fun show(value: String) { message = value }
    fun clearMessage(value: String) { if (message == value) message = null }

    private fun operation(block: suspend () -> Unit) {
        if (busy) return
        operationBusy = true
        viewModelScope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { show(e.message ?: "Operation failed") }
            finally { operationBusy = false }
        }
    }

    /** Heavy lazy MIDI analysis is completed on a worker before the editor receives
     * its first immutable snapshot. No first-frame full-song sort/index on Compose. */
    private fun prepareForEditor(project: MidiProject): MidiProject {
        val notes = project.noteIndex
        // Prime each reused per-track ID table before a selection or edit.
        project.tracks.forEach { track ->
            notes.notesForTrack(track.id).firstOrNull()?.let { notes.byId(it.onEventId) }
        }
        project.controlIndex
        project.durationTicks
        project.tempoEvents()
        project.timeSignatureEvents()
        project.bpmAt(0L)
        return project
    }

    fun create(name: String) = operation {
        val project = withContext(Dispatchers.Default) {
            prepareForEditor(MidiProject.blank(ProjectStore.normalizeName(name)))
        }
        showProject(withContext(Dispatchers.IO) { storageLock.withLock { store.create(project) } })
    }

    fun open(id: String) = operation {
        val (opened,recovery)=withContext(Dispatchers.IO){storageLock.withLock{
            val p=store.open(id)
            p to runCatching{store.pendingTake(id,p.committedTakeId)}.onFailure{store.quarantineTake(id)}
        }}
        withContext(Dispatchers.Default){prepareForEditor(opened.project)}
        showProject(opened,recovery.getOrNull())
        if(recovery.isFailure)show("Recording recovery was corrupt. Its file was retained; the project is safe.")
    }

    fun importMidi(uri: Uri) = operation {
        val (name, bytes) = withContext(Dispatchers.IO) {
            val rawName = documentName(uri) ?: "Imported MIDI"
            val cleanName = rawName.replace(Regex("(?i)\\.(midi|mid)$"), "").trim().take(80).ifBlank { "Imported MIDI" }
            val data = resolver.openInputStream(uri)?.use { it.readBounded(MAX_MIDI_BYTES) }
                ?: error("Could not read selected file")
            ProjectStore.normalizeName(cleanName) to data
        }
        val project = withContext(Dispatchers.Default) {
            prepareForEditor(MidiCodec.read(bytes, name))
        }
        showProject(withContext(Dispatchers.IO) { storageLock.withLock { store.create(project) } })
        show("MIDI imported")
    }

    fun rename(id: String, name: String) = operation {
        projects = withContext(Dispatchers.IO) { storageLock.withLock { store.rename(id, name); store.list() } }
        show("Project renamed")
    }

    fun delete(id: String) = operation {
        projects = withContext(Dispatchers.IO) { storageLock.withLock { store.delete(id); store.list() } }
        show("Project deleted")
    }

    fun update(project: MidiProject) {
        val previous = working ?: return
        if (project === previous.project) return
        val next = previous.copy(project = project,committedTakeId=project.committedTakeId?.takeIf{it==recoveredDraft?.id}?:previous.committedTakeId)
        working = next
        saved = false
        requestAutosave(next)
    }

    /**
     * One writer, one pending newest snapshot. Debounce only the start of a
     * write, not the write itself: cancelling blocking serialization would
     * still make old encodings compete with new edits and audio.
     */
    private fun requestAutosave(snapshot: OpenProject, immediate: Boolean = false) {
        autosave.offer(snapshot, immediate)
        if (immediate) autosaveWake?.complete(Unit)
        if (autosaveWorker?.isActive == true) return
        autosaveWorker = viewModelScope.launch {
            while (autosave.hasPending) {
                if (!autosave.isUrgent) {
                    val wake = CompletableDeferred<Unit>()
                    autosaveWake = wake
                    try { withTimeoutOrNull(650L) { wake.await() } }
                    finally { autosaveWake = null }
                }
                val target = autosave.take() ?: continue
                try { persist(target) }
                finally { autosave.finish(target) }
            }
        }
    }

    private suspend fun persist(snapshot: OpenProject) {
        try {
            val recoveryError=withContext(Dispatchers.IO){ storageLock.withLock{
                store.save(snapshot)
                snapshot.committedTakeId?.let{key->
                    runCatching{store.pendingTake(snapshot.id,key)}.exceptionOrNull()?.also{store.quarantineTake(snapshot.id)}
                }
            }}
            if(recoveryError!=null)show("Project saved. A corrupt recording recovery file was retained separately.")
            if (working === snapshot) saved = true
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (working === snapshot) {
                saved = false
                val detail=e.message ?: "storage error"
                show("Auto-save failed: $detail. Your changes remain open.")
            }
        }
    }

    fun flush() {
        val snapshot = working ?: return
        if (!saved) requestAutosave(snapshot, immediate = true)
    }

    fun home() = operation {
        val snapshot = working ?: return@operation
        if (!saved) requestAutosave(snapshot, immediate = true)
        autosaveWorker?.join()
        draftWriting?.join()
        if (!saved) return@operation
        val closing = working ?: return@operation
        val nextProjects = withContext(Dispatchers.IO) { storageLock.withLock { store.list() } }
        // Do not lose a new edit that happened while the last save/list was in flight.
        if (working !== closing || !saved) return@operation
        projects = nextProjects
        working = null
        recoveredDraft=null
        editorActive = false
        current = null
        pauseOutputIfInactive()
    }

    /** Snapshot the exact edit that was confirmed, including a just-committed recording. */
    fun prepareExport() {
        val snapshot = working?.project ?: return show("Open a project before exporting MIDI.")
        if (busy || preparedExport != null || exportState.get<String>(pickerTokenKey) != null)
            return show("An operation is already in progress. Finish it before exporting again.")
        operation {
            preparedExport = withContext(Dispatchers.IO) { exportFiles.prepare(snapshot) }
        }
    }

    /** In the same main-thread turn, bind the token to this Activity's single chooser and launch.
     * The restored ActivityResultRegistry can deliver to a brand-new AppModel at Home. */
    internal fun markExportLaunched(request: ExportRequest): Boolean {
        if (preparedExport != request || exportState.get<String>(pickerTokenKey) != null) return false
        exportState[pickerTokenKey] = request.token
        preparedExport = null
        return true
    }

    fun finishExport(uri: Uri?) {
        val token = exportState.remove<String>(pickerTokenKey)
        if (token == null) {
            if (uri != null) show("Export request unavailable. No MIDI was written. Open the project and export again.")
            return
        }
        if (uri == null) {
            viewModelScope.launch(Dispatchers.IO) { exportFiles.discard(token) }
            return
        }
        // A returned URI has already been granted for this request. Do not silently drop
        // it via the general busy guard; the snapshot no longer depends on current navigation.
        writingExport = true
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    exportFiles.open(token).use { input ->
                        val output = resolver.openOutputStream(uri, "wt") ?: error("Cannot create MIDI file")
                        output.use { input.copyTo(it); it.flush() }
                    }
                }
                show("MIDI exported")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { show("MIDI export failed: " + (e.message ?: "Cannot write the selected file") + ". Your project is safe.") }
            finally {
                withContext(NonCancellable + Dispatchers.IO) { exportFiles.discard(token) }
                writingExport = false
            }
        }
    }

    fun pickSoundFont(uri: Uri) {
        if (fontResultQueued || (soundFontLoading && initialBankReady.isCompleted))
            return show("Another SoundFont is loading. Select the file again when it finishes.")
        // A returned chooser result can arrive before bundled-bank initialization after
        // process recreation. Retain the legitimate selection and serialize it, don't drop it.
        fontResultQueued = true
        soundFontLoading = true
        soundFontStatus = "Loading SoundFont"
        viewModelScope.launch {
            initialBankReady.await()
            try {
                val displayName = withContext(Dispatchers.IO) { documentName(uri) }
                require(displayName?.endsWith(".sf2", ignoreCase = true) == true) { "Select a SoundFont (.sf2) file" }
                val name=displayName.orEmpty().filterNot { it.isISOControl() }.take(160).ifBlank { "Custom SoundFont" }
                withContext(Dispatchers.IO) { audioLock.withLock {
                    check(audioDirectory.isDirectory || audioDirectory.mkdirs()) { "Cannot open SoundFont storage" }
                    val previous=selectedBank();val old=previous?.first;val oldName=previous?.second?:"Custom SoundFont"
                    val next=File(audioDirectory,"bank-${java.util.UUID.randomUUID()}.sf2")
                    var installed=false
                    try {
                        resolver.openInputStream(uri)?.use { input ->
                            FileOutputStream(next).use { output ->
                                val buffer=ByteArray(65536); var copied=0L
                                while(true){
                                    val count=input.read(buffer)
                                    if(count<0)break
                                    copied+=count
                                    require(copied<=128L*1024*1024){"SoundFont exceeds 128 MiB"}
                                    output.write(buffer,0,count)
                                }
                                output.fd.sync()
                            }
                        } ?: error("Cannot open SoundFont")
                        require(engine.loadSoundFont(next.absolutePath,name)) { engine.lastError ?: "Invalid or unsupported SoundFont" }
                        if(!bankPrefs.edit().putString("file",next.name).putString("name",name).commit()){
                            if(old!=null && old.isFile)engine.loadSoundFont(old.absolutePath,oldName)
                            else engine.loadDefaultSoundFont()
                            error("Cannot save the selected SoundFont")
                        }
                        installed=true
                        old?.delete()
                    } finally { if(!installed)next.delete() }
                } }
                soundFontStatus=bankStatus()
                show("SoundFont loaded")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                soundFontStatus = bankStatus()
                show(e.message ?: "SoundFont loading failed")
            } finally {
                fontResultQueued = false
                soundFontLoading = false
                ensureOutputForEditor()
            }
        }
    }

    /** Reset only the app's private selection. The user's original SAF file is untouched. */
    fun restoreDefaultSoundFont() {
        if(soundFontLoading)return
        soundFontLoading=true
        viewModelScope.launch{
            try {
                withContext(Dispatchers.IO){audioLock.withLock{
                    val old=selectedBank()
                    require(engine.loadDefaultSoundFont()){engine.lastError?:"Cannot load General MIDI"}
                    if(!bankPrefs.edit().putString("file","builtin").remove("name").commit()){
                        old?.let{engine.loadSoundFont(it.first.absolutePath,it.second)}
                        error("Cannot save the default SoundFont selection")
                    }
                    old?.first?.delete()
                }}
                show("General MIDI restored")
            }catch(e:CancellationException){throw e}
            catch(e:Exception){show(e.message?:"Could not restore General MIDI")}
            finally{soundFontStatus=bankStatus();soundFontLoading=false;ensureOutputForEditor()}
        }
    }

    /** The project browser preloads the bank but does not run an idle audio
     * callback. Output starts asynchronously only for the foreground workspace. */
    private fun ensureOutputForEditor() {
        if (!foreground || !editorActive || soundFontLoading) return
        viewModelScope.launch {
            val started = withContext(Dispatchers.IO) {
                audioLock.withLock {
                    !foreground || !editorActive || engine.isReady || engine.start()
                }
            }
            if (!started && foreground && editorActive) {
                soundFontStatus = "Audio output unavailable"
                show(engine.lastError ?: "Audio output unavailable")
            }
        }
    }

    private fun pauseOutputIfInactive() {
        viewModelScope.launch(Dispatchers.IO) {
            audioLock.withLock { if (!foreground || !editorActive) engine.stop() }
        }
    }

    fun resumeAudio() {
        foreground = true
        ensureOutputForEditor()
    }

    fun suspendAudio() {
        foreground = false
        pauseOutputIfInactive()
    }

    private fun documentName(uri: Uri): String? =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    override fun onCleared() {
        foreground = false
        editorActive = false
        // ViewModelScope is cancelled when the owner finishes. A final dirty
        // snapshot can still be committed atomically after an in-flight save;
        // neither disk serialization nor native worker join blocks main.
        preparedExport?.let { abandoned -> CoroutineScope(Dispatchers.IO).launch { exportFiles.discard(abandoned.token) } }
        val finalOpened=working
        val finalSnapshot=finalOpened?.takeIf{!saved}
        val finalDraft=recoveredDraft
        val finalStorageLock = storageLock
        val finalEngine = engine
        val finalAudioLock = audioLock
        if(finalOpened!=null)CoroutineScope(Dispatchers.IO).launch {
            try{
                finalStorageLock.withLock{
                    // Persist the last captured immutable checkpoint even when ViewModelScope
                    // was cancelled before its journal worker obtained the storage lock.
                    if(finalDraft!=null)store.writeTake(finalOpened.id,finalDraft)
                    if(finalSnapshot!=null)store.save(finalSnapshot)
                    // The completed project is durable before deleting its draft. A failed save
                    // leaves the prior checkpoint intact, so reopen can offer recovery.
                    if(finalDraft==null)store.discardTake(finalOpened.id)
                }
            }catch(_:Exception){android.util.Log.w("MiniDAW","Final local project or recording recovery save failed")}
        }
        CoroutineScope(Dispatchers.IO).launch {
            finalAudioLock.withLock { finalEngine.close() }
        }
        super.onCleared()
    }
}

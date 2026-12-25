package game.papiano.midieditor

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import game.papiano.midieditor.audio.SoundFontEngine
import game.papiano.midieditor.midi.MidiCodec
import game.papiano.midieditor.midi.MidiProject
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AppModel(application: Application) : AndroidViewModel(application) {
    private val resolver = application.contentResolver
    private val store = ProjectStore(File(application.filesDir, "projects"))
    private val audioDirectory = File(application.filesDir, "soundfont").apply { mkdirs() }
    private val soundFont = File(audioDirectory, "custom.sf2")
    val engine = SoundFontEngine(application)
    var projects by mutableStateOf(emptyList<ProjectInfo>())
        private set
    var current by mutableStateOf<OpenProject?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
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
    private var autosaveJob: Job? = null
    private var pendingExport: MidiProject? = null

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
                    runCatching {
                        val fontLoaded = if (soundFont.exists()) engine.loadSoundFont(soundFont.absolutePath) else false
                        (fontLoaded || engine.loadDefaultSoundFont()) && (!foreground || engine.start())
                    }.getOrDefault(false)
                }
            }
            soundFontLoading = false
            soundFontStatus = if (loaded) {
                if (soundFont.exists()) "SoundFont ready" else "General MIDI SoundFont ready"
            } else "SoundFont unavailable"
            if (!loaded) show("SoundFont could not start. MIDI editing and export are still available.")
        }
    }

    fun show(value: String) { message = value }
    fun clearMessage(value: String) { if (message == value) message = null }

    private fun operation(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        viewModelScope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { show(e.message ?: "Operation failed") }
            finally { busy = false }
        }
    }

    fun create(name: String) = operation {
        val project = MidiProject.blank(ProjectStore.normalizeName(name))
        current = withContext(Dispatchers.IO) { storageLock.withLock { store.create(project) } }
        saved = true
    }

    fun open(id: String) = operation {
        current = withContext(Dispatchers.IO) { storageLock.withLock { store.open(id) } }
        saved = true
    }

    fun importMidi(uri: Uri) = operation {
        current = withContext(Dispatchers.IO) {
            val rawName = documentName(uri) ?: "Imported MIDI"
            val name = rawName.replace(Regex("(?i)\\.(midi|mid)$"), "").trim().take(80).ifBlank { "Imported MIDI" }
            val bytes = resolver.openInputStream(uri)?.use { it.readBounded(MAX_MIDI_BYTES) }
                ?: error("Could not read selected file")
            val project = MidiCodec.read(bytes, ProjectStore.normalizeName(name))
            storageLock.withLock { store.create(project) }
        }
        saved = true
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
        val previous = current ?: return
        if (project == previous.project) return
        val next = previous.copy(project = project)
        current = next
        saved = false
        autosaveJob?.cancel()
        autosaveJob = viewModelScope.launch {
            delay(250)
            persist(next)
        }
    }

    private suspend fun persist(snapshot: OpenProject) {
        try {
            withContext(Dispatchers.IO) { storageLock.withLock { store.save(snapshot) } }
            if (current == snapshot) saved = true
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            saved = false
            show("Auto-save failed: ${e.message ?: "storage error"}. Your changes remain open.")
        }
    }

    fun flush() {
        val snapshot = current ?: return
        if (saved) return
        autosaveJob?.cancel()
        autosaveJob = viewModelScope.launch { persist(snapshot) }
    }

    fun home() = operation {
        val snapshot = current ?: return@operation
        autosaveJob?.cancelAndJoin()
        persist(snapshot)
        if (!saved) return@operation
        projects = withContext(Dispatchers.IO) { storageLock.withLock { store.list() } }
        current = null
    }

    fun prepareExport(): String? {
        val snapshot = current?.project ?: return null
        pendingExport = snapshot
        return ProjectStore.exportFileName(snapshot.name)
    }

    fun cancelExport() { pendingExport = null }

    fun exportMidi(uri: Uri) {
        val snapshot = pendingExport ?: return
        pendingExport = null
        operation {
            withContext(Dispatchers.IO) {
                val bytes = MidiCodec.write(snapshot)
                resolver.openOutputStream(uri, "wt")?.use { it.write(bytes); it.flush() }
                    ?: error("Cannot create MIDI file")
            }
            show("MIDI exported")
        }
    }

    fun pickSoundFont(uri: Uri) {
        if (soundFontLoading) return
        soundFontLoading = true
        soundFontStatus = "Loading SoundFont"
        viewModelScope.launch {
            try {
                val displayName = withContext(Dispatchers.IO) { documentName(uri) }
                require(displayName?.endsWith(".sf2", ignoreCase = true) == true) { "Select a SoundFont (.sf2) file" }
                withContext(Dispatchers.IO) { audioLock.withLock {
                    val tmp = File.createTempFile("font-", ".sf2", audioDirectory)
                    try {
                        val limit = 128L * 1024L * 1024L
                        var copied = 0L
                        resolver.openInputStream(uri)?.use { input ->
                            FileOutputStream(tmp).use { output ->
                                val buffer = ByteArray(65536)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    copied += count
                                    require(copied <= limit) { "SoundFont exceeds 128 MiB" }
                                    output.write(buffer, 0, count)
                                }
                                output.fd.sync()
                            }
                        } ?: error("Cannot open SoundFont")
                        require(engine.loadSoundFont(tmp.absolutePath)) { engine.lastError ?: "Invalid or unsupported SoundFont" }
                        if (foreground) check(engine.start()) { engine.lastError ?: "Audio device unavailable" }
                        java.nio.file.Files.move(tmp.toPath(), soundFont.toPath(),
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    } finally { tmp.delete() }
                } }
                soundFontStatus = displayName ?: "SoundFont ready"
                show("SoundFont loaded")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                soundFontStatus = if (engine.isReady) "SoundFont ready" else "SoundFont unavailable"
                show(e.message ?: "SoundFont loading failed")
            } finally { soundFontLoading = false }
        }
    }

    fun resumeAudio() {
        foreground = true
        if (soundFontLoading) return
        viewModelScope.launch {
            val started = withContext(Dispatchers.IO) {
                audioLock.withLock { !foreground || engine.isReady || engine.start() }
            }
            if (!started && foreground) {
                soundFontStatus = "Audio output unavailable"
                show(engine.lastError ?: "Audio output unavailable")
            }
        }
    }

    fun suspendAudio() {
        foreground = false
        viewModelScope.launch(Dispatchers.IO) {
            audioLock.withLock { if (!foreground) engine.stop() }
        }
    }

    private fun documentName(uri: Uri): String? =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    override fun onCleared() {
        engine.close()
        super.onCleared()
    }
}

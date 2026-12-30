package game.papiano.midieditor

import android.app.Application
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.platform.app.InstrumentationRegistry
import game.papiano.midieditor.midi.MidiCodec
import game.papiano.midieditor.midi.MidiEditor
import game.papiano.midieditor.midi.MidiProject
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Cold model contract using isolated ViewModelStores and actual provider-selected files. The
 * separate installed-APK smoke verifies real system process death + ActivityResult redelivery. */
class ExportLifecycleTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private val resolver get() = app.contentResolver
    private fun fresh(state:SavedStateHandle, owner:ViewModelStore):AppModel {
        val holder = object : ViewModelStoreOwner { override val viewModelStore = owner }
        return ViewModelProvider(holder,object:ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T:ViewModel> create(modelClass:Class<T>):T = AppModel(app,state) as T
        })[AppModel::class.java]
    }
    private fun displayName(uri:Uri):String=checkNotNull(resolver.query(uri,arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),null,null,null)).use{
        check(it.moveToFirst());it.getString(0)
    }
    private fun output(name:String, bytes:ByteArray, overrideMime:String?=null): Uri {
        val uri=checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply{
            put(MediaStore.MediaColumns.DISPLAY_NAME,name)
            // Match the production CreateDocument contract for MIDI. Explicit
            // audio/midi made MediaProvider append .rtx to a .mid title on CI #84.
            put(MediaStore.MediaColumns.MIME_TYPE,overrideMime?:when(name.substringAfterLast(".")){"mp3"->"audio/mpeg";"wav"->"audio/wav";else->"application/octet-stream"})
            put(MediaStore.MediaColumns.RELATIVE_PATH,"Download/MiniDAW-instrumentation/")
        }))
        checkNotNull(resolver.openOutputStream(uri)).use{it.write(bytes)}
        return uri
    }
    private fun bytes(uri:Uri) = checkNotNull(resolver.openInputStream(uri)).use{it.readBytes()}

    @Test fun coldBusyModelWritesExactOldSnapshotAndLostOrCancelledRequestNeverOpensDestination() {
        val a=ViewModelStore();val b=ViewModelStore();val c=ViewModelStore()
        val state=SavedStateHandle()
        val source=ui.runOnIdle{fresh(state,a)}
        val sentinel=byteArrayOf(0x35,0x26,0x17)
        val name="Returned-${System.nanoTime()}.mid"
        val target=output(name,sentinel)
        try {
            assertEquals("Provider must actually create a .mid destination",name,displayName(target))
            assertTrue("Compatible provider MIME: "+resolver.getType(target),
                MidiExportDestination.compatibleMime(resolver.getType(target)))
            ui.runOnIdle{source.create("Portable export")}
            ui.waitUntil(20_000){ui.runOnIdle{source.current!=null && !source.busy}}
            val project=MidiEditor(MidiProject.blank("Exact source"))
            project.insertNote(project.project.tracks.first().id,2,69,123,456,98)
            val expected=MidiCodec.write(project.project)
            ui.runOnIdle{source.update(project.project);source.prepareExport()}
            ui.waitUntil(20_000){ui.runOnIdle{source.preparedExport!=null}}
            val request=ui.runOnIdle{checkNotNull(source.preparedExport).also { assertTrue(source.markExportLaunched(it)) }}
            val restored=ui.runOnIdle{SavedStateHandle(state.keys().associateWith { state.get<Any>(it) })}
            project.insertNote(project.project.tracks.first().id,2,77,612,700,64)
            val originalId=ui.runOnIdle { checkNotNull(source.current).id.also {
                source.update(project.project); source.home()
            } }
            ui.waitUntil(20_000){ui.runOnIdle{source.current==null && !source.busy}}
            ui.runOnIdle{source.delete(originalId)}
            ui.waitUntil(20_000){ui.runOnIdle{!source.busy}}
            ui.runOnIdle{a.clear()}
            val cold=ui.runOnIdle{fresh(restored,b).also {
                assertNull(it.current)
                it.create("Unrelated newer project")
                assertTrue("Existing operation must not swallow the picker result",it.busy)
                it.finishExport(target)
            }}
            // Diagnose a real wrong-title/MIME warning instead of obscuring it in a timeout.
            ui.waitUntil(20_000){ui.runOnIdle{!cold.busy}}
            assertEquals("Exact completed valid destination; title="+displayName(target)+" MIME="+resolver.getType(target),
                "MIDI exported",ui.runOnIdle{cold.message})
            assertEquals(name,displayName(target))
            assertTrue(MidiExportDestination.compatibleMime(resolver.getType(target)))
            assertArrayEquals("Never export the newer project instead",expected,bytes(target))
            val dir=File(app.noBackupFilesDir,"midi-exports")
            assertFalse(File(dir,"${request.token}.mid").exists())

            // Cancel a new chooser and discard only its staged payload.
            ui.runOnIdle{cold.prepareExport()}
            ui.waitUntil(20_000){ui.runOnIdle{cold.preparedExport!=null}}
            val cancelled=ui.runOnIdle{checkNotNull(cold.preparedExport).also {
                assertTrue(cold.markExportLaunched(it));cold.finishExport(null)
            }}
            ui.waitUntil(10_000){!File(dir,"${cancelled.token}.mid").exists()}
            checkNotNull(resolver.openOutputStream(target,"wt")).use { it.write(sentinel) }
            ui.runOnIdle{cold.finishExport(target)}
            assertTrue(ui.runOnIdle{cold.message.orEmpty().contains("No MIDI was written")})
            assertArrayEquals(sentinel,bytes(target))

            // Even a syntactically valid saved token cannot truncate the chosen destination
            // when its private staged bytes are missing.
            val expired=ui.runOnIdle{fresh(SavedStateHandle(state.keys().associateWith { request.token }),c).also{it.finishExport(target)}}
            ui.waitUntil(10_000){ui.runOnIdle{!expired.busy && expired.message.orEmpty().contains("Export request expired")}}
            assertArrayEquals(sentinel,bytes(target))
            val temporaryId=ui.runOnIdle{checkNotNull(cold.current).id.also{cold.home()}}
            ui.waitUntil(20_000){ui.runOnIdle{cold.current==null && !cold.busy}}
            ui.runOnIdle{cold.delete(temporaryId)}
            ui.waitUntil(20_000){ui.runOnIdle{!cold.busy}}
        } finally {ui.runOnIdle{a.clear();b.clear();c.clear()};resolver.delete(target,null,null)}
    }

    @Test fun unsupportedProviderTitleWarnsButKeepsExactWrittenMidiAndProject() {
        val badName="Unsupported-"+System.nanoTime()+".txt"
        assertWarnAndPreserveBadDestination(badName,"text/plain",badName)
    }

    @Test fun actualMediaProviderMidiMimeSuffixRewriteWarnsAndKeepsValidSmf(){
        val requested="Provider-midi-"+System.nanoTime()+".mid"
        val mime="audio/midi"
        val preferred=android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
        val sentinel=byteArrayOf(0x27,0x65)
        val real=output(requested,sentinel,mime)
        var delegated=false
        try {
            val actual=displayName(real)
            // Always exercise the real problematic MIME first. On pinned API35
            // #84 this became Returned-…mid.rtx; on a platform where the
            // provider genuinely returns a valid .mid, test explicit bad
            // suffix separately rather than assuming every device rewrites it.
            if(!MidiExportDestination.hasMidiExtension(actual)){
                val suffix=checkNotNull(preferred){"Unexpected provider suffix: $requested -> $actual"}
                val expected="$requested.$suffix"
                assertEquals("Provider MIME extension rewrite",expected,actual)
                assertFalse(MidiExportDestination.hasMidiExtension(actual))
                android.util.Log.i("MiniDawExport","Actual MIME suffix rewrite: requested=$requested returned=$actual")
                delegated=true
                assertWarnAndPreserveBadDestination(requested,mime,expected,real)
            }else{
                assertTrue(MidiExportDestination.hasMidiExtension(actual))
                val bad="$requested.rtx"
                android.util.Log.i("MiniDawExport","Platform returned the valid requested suffix; testing actual unsupported compound title $bad")
                assertWarnAndPreserveBadDestination(bad,"application/octet-stream",bad)
            }
        }finally{
            if(!delegated)resolver.delete(real,null,null)
        }
    }

    private fun assertWarnAndPreserveBadDestination(requested:String,mime:String,badName:String,supplied:Uri?=null){
        val owner=ViewModelStore()
        val state=SavedStateHandle()
        val source=ui.runOnIdle{fresh(state,owner)}
        val sentinel=byteArrayOf(0x27,0x65)
        val target=supplied?:output(requested,sentinel,mime)
        var projectId:String?=null
        try{
            assertEquals("Actual provider-returned title, not requested input",badName,displayName(target))
            assertFalse("Direct MediaStore URI is not rename-capable SAF document",
                android.provider.DocumentsContract.isDocumentUri(app,target))
            assertArrayEquals(sentinel,bytes(target))
            ui.runOnIdle{source.create("Untitled")}
            ui.waitUntil(20_000){ui.runOnIdle{source.current!=null&&!source.busy}}
            projectId=ui.runOnIdle{checkNotNull(source.current).id}
            val edit=MidiEditor(MidiProject.blank("Untitled"))
            edit.insertNote(edit.project.tracks.first().id,0,60,0,480,100)
            val original=edit.project
            ui.runOnIdle{source.update(original);source.prepareExport()}
            ui.waitUntil(20_000){ui.runOnIdle{source.preparedExport!=null}}
            val request=ui.runOnIdle{
                checkNotNull(source.preparedExport).also{
                    assertEquals("Untitled.mid",it.fileName)
                    assertTrue(source.markExportLaunched(it))
                    source.finishExport(target)
                }
            }
            ui.waitUntil(20_000){ui.runOnIdle{!source.busy}}
            assertFalse(File(app.noBackupFilesDir,"midi-exports/${request.token}.mid").exists())
            assertTrue("Missing actionable filename warning: "+ui.runOnIdle{source.message},
                ui.runOnIdle{source.message.orEmpty().contains("filename could not be confirmed as .mid")})
            assertEquals("Unsupported provider must not be blindly renamed",badName,displayName(target))
            assertArrayEquals(MidiCodec.write(original),bytes(target))
            ui.runOnIdle{assertEquals(original,source.editorSnapshot());source.home()}
            ui.waitUntil(20_000){ui.runOnIdle{source.current==null&&!source.busy}}
        }finally{
            if(projectId!=null&&ui.runOnIdle{source.current==null&&!source.busy}){
                ui.runOnIdle{source.delete(checkNotNull(projectId))}
                ui.waitUntil(20_000){ui.runOnIdle{!source.busy}}
            }
            ui.runOnIdle{owner.clear()}
            resolver.delete(target,null,null)
        }
    }

    @Test fun realMp3RendersToPrivateSnapshotThenSavesThroughColdOwner() = realAudioThroughColdOwner(false)
    @Test fun realWavRendersToPrivateSnapshotThenSavesThroughColdOwner() = realAudioThroughColdOwner(true)
    private fun realAudioThroughColdOwner(wav:Boolean) {
        val ext=if(wav)"wav" else "mp3"
        val kind=if(wav)"WAV" else "MP3"
        val first=ViewModelStore();val second=ViewModelStore();val state=SavedStateHandle()
        val source=ui.runOnIdle{fresh(state,first)}
        val sentinel=byteArrayOf(42)
        val target=output("Audio-${System.nanoTime()}.$ext",sentinel)
        try {
            ui.runOnIdle{source.create("Mp3 smoke")}
            ui.waitUntil(20_000){ui.runOnIdle{source.current!=null && !source.busy}}
            val edit=MidiEditor(MidiProject.blank("Single pulse"))
            val track=edit.project.tracks.first().id
            edit.setProgram(track,3,0,41)
            edit.insertNote(track,3,69,120,360,100)
            edit.setControl(track,3,120,64,127);edit.setControl(track,3,480,64,0)
            if(wav){
                ui.runOnIdle{source.update(edit.project);source.prepareWav(emptySet());source.cancelRender()}
                ui.waitUntil(20_000){ui.runOnIdle{!source.busy}}
                assertNull(ui.runOnIdle{source.preparedExport})
                assertArrayEquals(sentinel,bytes(target))
            }
            ui.runOnIdle{source.update(edit.project);if(wav)source.prepareWav(emptySet())else source.prepareMp3(emptySet())}
            ui.waitUntil(45_000){ui.runOnIdle{!source.busy}}
            val request=ui.runOnIdle{checkNotNull(source.preparedExport){source.message.orEmpty()}.also{
                assertEquals("Single pulse.$ext",it.fileName); assertTrue(source.markExportLaunched(it))
            }}
            val restored=ui.runOnIdle{SavedStateHandle(state.keys().associateWith{state.get<Any>(it)})}
            assertArrayEquals(sentinel,bytes(target))
            ui.runOnIdle{first.clear()}
            val cold=ui.runOnIdle{fresh(restored,second).also{assertNull(it.current);it.finishExport(target)}}
            ui.waitUntil(20_000){ui.runOnIdle{!cold.busy && cold.message=="$kind exported"}}
            val extractor=android.media.MediaExtractor()
            try {
                extractor.setDataSource(app,target,null)
                assertEquals(1,extractor.trackCount)
                val fmt=extractor.getTrackFormat(0)
                assertEquals(if(wav)"audio/raw" else "audio/mpeg",fmt.getString(android.media.MediaFormat.KEY_MIME))
                assertEquals(2,fmt.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT))
                assertEquals(48000,fmt.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE))
                assertTrue(fmt.getLong(android.media.MediaFormat.KEY_DURATION)>=500_000L)
                extractor.selectTrack(0);assertTrue(extractor.sampleSize>0)
            } finally {extractor.release()}
            assertFalse(File(app.noBackupFilesDir,"midi-exports/${request.token}.$ext").exists())
        } finally {ui.runOnIdle{first.clear();second.clear()};resolver.delete(target,null,null)}
    }
}

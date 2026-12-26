package game.papiano.midieditor

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import game.papiano.midieditor.midi.MidiCodec
import game.papiano.midieditor.midi.MidiEditor
import game.papiano.midieditor.midi.MidiProject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Real launcher, activity-result contract, ContentResolver, storage, navigation and MIDI export.
 * Only the external document picker's response is injected; the test doesn't claim to cover OEM picker UIs. */
class ImportContractTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val resolver get() = inst.targetContext.contentResolver
    private val ownFiles = mutableListOf<Uri>()

    private fun document(name: String, bytes: ByteArray): Uri {
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, "audio/midi")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        ownFiles.add(uri)
        checkNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        return uri
    }
    @After fun cleanFixtureDocuments() { ownFiles.forEach { resolver.delete(it, null, null) } }

    private fun dispatch(action: String, uri: Uri?, launch: () -> Unit) {
        val filter = IntentFilter(action).apply { addCategory(Intent.CATEGORY_OPENABLE); addDataType("*/*") }
        val result = if (uri == null) Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            else Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri))
        val monitor = inst.addMonitor(filter, result, true)
        try {
            launch()
            rule.waitUntil(10_000) { monitor.hits > 0 }
        } finally { inst.removeMonitor(monitor) }
    }
    private fun openDocument(uri: Uri?) = dispatch(Intent.ACTION_OPEN_DOCUMENT, uri) {
        rule.onNodeWithText("Import MIDI").assertHasClickAction().performClick()
    }
    private fun home() {
        try {
            rule.waitUntil(15_000) {
                val ready=rule.runOnIdle {
                    val activity=rule.activity
                    val decor=activity.window.decorView
                    val bars=androidx.core.view.ViewCompat.getRootWindowInsets(decor)
                    androidx.lifecycle.ViewModelProvider(activity)[AppModel::class.java].current==null &&
                        activity.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT &&
                        decor.width>0 && decor.height>decor.width && decor.hasWindowFocus() &&
                        bars!=null && bars.isVisible(androidx.core.view.WindowInsetsCompat.Type.statusBars()) &&
                        bars.isVisible(androidx.core.view.WindowInsetsCompat.Type.navigationBars())
                }
                ready && rule.onNodeWithContentDescription("New project").isDisplayed()
            }
            rule.onNodeWithContentDescription("New project").assertIsDisplayed()
            rule.onNodeWithText("Import MIDI").assertIsDisplayed().assertHasClickAction()
        } catch(t:Throwable) {
            rule.onRoot().printToLog("MiniDawImportHome")
            runCatching { captureDashboardOnCleanCi("import-home-failure.png") }
            throw t
        }
    }
    private fun awaitText(label: String) = rule.waitUntil(15_000) {
        rule.onAllNodesWithText(label, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun captureDashboardOnCleanCi(name:String="dashboard-import.png",dialog:Boolean=false) {
        if (InstrumentationRegistry.getArguments().getString("minidawEvidence") != "true") return
        val image = (if(dialog)rule.onNode(isDialog()) else rule.onRoot()).captureToImage().asAndroidBitmap()
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/minidaw-ui-evidence/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null); throw e
        }
    }

    @Test fun cancelledAndInvalidDocumentsLeaveHomeUsable() {
        home()
        captureDashboardOnCleanCi()
        openDocument(null); home()
        openDocument(document("Bad-${System.nanoTime()}.mid", byteArrayOf(1, 2, 3, 4, 5)))
        awaitText("MThd")
        home()
        rule.onNodeWithText("Import MIDI").assertIsEnabled()
        // Recover without restarting the activity.
        rule.onNodeWithContentDescription("New project").performClick()
        val field=rule.onNode(hasSetTextAction()).assertIsDisplayed()
        val confirm=rule.onNodeWithText("Create").assertHasClickAction()
        val cancel=rule.onNodeWithText("Cancel").assertHasClickAction()
        captureDashboardOnCleanCi("home-create-dialog.png",true)
        field.performTouchInput{click(center)}
        field.performTextReplacement("")
        confirm.assertIsNotEnabled()
        field.performTextReplacement("A local draft")
        confirm.assertIsEnabled()
        field.performImeAction()
        // The native keyboard may finish animating after the semantics action. Verify the
        // actual input service has hidden it before evaluating the app-owned action target.
        var hidden=0
        rule.waitUntil(6000){
            val dump=android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand("dumpsys input_method"))
                .bufferedReader().use{it.readText()}
            val flags=Regex("""\bmInputShown\s*=\s*(true|false)\b""").findAll(dump).map{it.groupValues[1]}.toSet()
            hidden=if(flags==setOf("false"))hidden+1 else 0
            hidden>=2
        }
        cancel.assertIsDisplayed().performTouchInput{click(center)}
        home()
    }

    @Test fun importedDocumentOpensFromDashboardAndExportsTheSameChannelData() {
        val stem = "Import-${System.nanoTime()}"
        val seed = MidiEditor(MidiProject.blank(stem))
        val track = seed.project.tracks.first().id
        val ch = 2
        seed.setProgram(track, ch, 0, 41)
        seed.insertNote(track, ch, 60, 120, 420, 93)
        seed.setControl(track, ch, 200, 64, 111)
        seed.setControl(track, ch, 480, 64, 0)
        val source = MidiCodec.write(seed.project)
        val input = document("$stem.mid", source)
        val output = document("$stem-out.mid", byteArrayOf())
        home()
        openDocument(input)
        rule.waitUntil(15_000) { rule.onAllNodesWithContentDescription("Back to projects").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithContentDescription("Project menu").performClick()
        dispatch(Intent.ACTION_CREATE_DOCUMENT, output) {
            rule.onNodeWithText("Export MIDI").performScrollTo().performClick()
        }
        // Wait for complete bytes, *not* just for the project-menu animation.
        var exported: MidiProject? = null
        rule.waitUntil(15_000) {
            exported = runCatching { resolver.openInputStream(output)?.use { MidiCodec.read(it.readBytes()) } }.getOrNull()
            exported != null
        }
        val restored = checkNotNull(exported)
        val note = restored.notes().single()
        assertEquals(60, note.key); assertEquals(ch, note.channel); assertEquals(93, note.velocity)
        assertEquals(120L, note.startTick); assertEquals(420L, note.endTick)
        assertEquals(41, restored.channelStateAt(ch, 120L).program)
        assertEquals(111, restored.channelStateAt(ch, 220L).sustain)
        assertEquals(0, restored.channelStateAt(ch, 500L).sustain)
        assertArrayEquals(source, resolver.openInputStream(input)?.use { it.readBytes() })
        // Fully readable bytes do not guarantee finishExport() has released its operation.
        // Use Back once when the app can actually honor it; do not retry while rotating.
        rule.waitUntil(10_000){rule.runOnIdle{!androidx.lifecycle.ViewModelProvider(rule.activity)[AppModel::class.java].busy}}
        rule.onNodeWithContentDescription("Back to projects").assertIsEnabled().performClick()
        home()
        // A matching project title in the editor is not evidence of a finished return.
        val libraryRow=rule.onNodeWithContentDescription("Options for $stem",substring=true)
        libraryRow.assertIsDisplayed()
        rule.onNodeWithContentDescription("MIDI arrangement.",substring=true).assertDoesNotExist()
    }
}

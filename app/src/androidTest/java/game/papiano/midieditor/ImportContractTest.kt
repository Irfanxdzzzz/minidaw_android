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
import game.papiano.midieditor.editor.EditorViewportKey
import androidx.compose.ui.geometry.Offset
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
        // Three isolated test notes. The fixed external-style SMF includes running status,
        // two hands sharing channel 3, a separate piano on 6, and a late silent bank switch.
        // Do not generate the import with the same writer that is being verified.
        val ch = 2
        val source = listOf(
            "4d546864000000060001000401e0",
            "4d54726b0000002900ff0309436f6e647563746f7200ff510307a12000ff5804040218088360ff5103061a808120ff2f00",
            "4d54726b0000002a00ff030756696f6c61204c00b2000000200000c22900b2075778923c5d50b2406f815c823c2f3cff2f00",
            "4d54726b0000001f00ff030756696f6c61205210924865821c82480d7db2402637400000ff2f00",
            "4d54726b0000002c00ff03055069616e6f00b5000000200000c5008120953057817a85301f813eb5000200200300c52f28ff2f00"
        ).joinToString("").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val input = document("$stem.mid", source)
        val output = document("$stem-out.mid", byteArrayOf())
        home()
        openDocument(input)
        rule.waitUntil(15_000) { rule.onAllNodesWithContentDescription("MIDI arrangement.", substring = true).fetchSemanticsNodes().isNotEmpty() }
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
        val note = restored.notes().single { it.channel == ch && it.key == 60 }
        assertEquals(60, note.key); assertEquals(ch, note.channel); assertEquals(93, note.velocity)
        assertEquals(120L, note.startTick); assertEquals(420L, note.endTick)
        assertEquals(41, restored.channelStateAt(ch, 120L).program)
        assertEquals(111, restored.channelStateAt(ch, 220L).sustain)
        assertEquals(0, restored.channelStateAt(ch, 500L).sustain)
        assertEquals(listOf("Conductor", "Viola L", "Viola R", "Piano"), restored.tracks.map { it.name })
        assertEquals(3, restored.notes().size)
        assertEquals(38, restored.channelStateAt(ch, 450L).sustain)
        assertEquals(0, restored.channelStateAt(5, 420L).program)
        assertArrayEquals(source, resolver.openInputStream(input)?.use { it.readBytes() })
        if (InstrumentationRegistry.getArguments().getString("minidawEvidence") == "true") {
            // A copy FROM the document written by the app, not from the input/model/test writer.
            val evidence = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                // This is opaque test evidence, not the user-facing SAF file.
                // API 35 MediaProvider maps audio/midi to .rtx and appends that
                // extension to an explicit .mid name. Avoid that provider
                // remapping without touching the app's actual export contract.
                put(MediaStore.MediaColumns.DISPLAY_NAME, "interop-export.bin")
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/minidaw-ui-evidence/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
            try {
                checkNotNull(resolver.openInputStream(output)).use { inputStream ->
                    checkNotNull(resolver.openOutputStream(evidence)).use { inputStream.copyTo(it) }
                }
                check(resolver.update(evidence, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
                assertArrayEquals(
                    checkNotNull(resolver.openInputStream(output)).use { it.readBytes() },
                    checkNotNull(resolver.openInputStream(evidence)).use { it.readBytes() }
                )
            } catch (failure: Throwable) {
                resolver.delete(evidence, null, null)
                throw failure
            }
        }
        // Fully readable bytes do not guarantee finishExport() has released its operation.
        // Use Back once when the app can actually honor it; do not retry while rotating.
        rule.waitUntil(10_000){rule.runOnIdle{!androidx.lifecycle.ViewModelProvider(rule.activity)[AppModel::class.java].busy}}
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        home()
        // A matching project title in the editor is not evidence of a finished return.
        val libraryRow=rule.onNodeWithContentDescription("Options for $stem",substring=true)
        libraryRow.assertIsDisplayed()
        rule.onNodeWithContentDescription("MIDI arrangement.",substring=true).assertDoesNotExist()
    }

    // Independently encoded, original synthetic controller/isolated-note data, not user MIDI.
    // VOLUME and PEDAL occupy exact, identified SMF event fields, never arbitrary byte matches.
    private fun repairFixture(volume: Int, pedal: Int): ByteArray {
        fun octet(v: Int) = v.toString(16).padStart(2, '0')
        val data = listOf(
            "4d546864000000060001000301e0",
            "4d54726b0000002000ff0305536574757000ff510307a12000b007VV00b707VV00bf07VV00ff2f00",
            "4d54726b0000003200ff030b496e74726f206e6f74657300c0288170b040PP8170b040008b2090364e7880360bac0890472d7880471378ff2f00",
            "4d54726b0000001700ff03044261737300c221009223297882230d00ff2f00",
        ).joinToString("").replace("VV", octet(volume)).replace("PP", octet(pedal))
        return data.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    @Test fun repairedImportKeepsLongRestEditableAndExportsPedalOnOriginalChannelAndTrack() {
        home()
        val source = repairFixture(255, 100)
        val input = document("Recovered-${System.nanoTime()}.mid", source)
        val output = document("Recovered-out-${System.nanoTime()}.mid", byteArrayOf())
        openDocument(input)
        awaitText("Corrected 3 volume values (255 → 127)")
        fun desc(label: String, partial: Boolean = false) = rule.onNodeWithContentDescription(label, substring = partial)
        // Canvas instructions also mention "Editing tools"; only the exact button is actionable here.
        fun action(label: String) = rule.onNode(hasContentDescription(label) and hasClickAction())
            .assertIsEnabled().assertIsDisplayed()
        fun waitDesc(label: String) = rule.waitUntil(15_000) {
            rule.onAllNodesWithContentDescription(label, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        fun dialogText(s: String, partial: Boolean = false) =
            rule.onNode(hasText(s, substring = partial) and hasAnyAncestor(isDialog()) and hasClickAction())
        fun snapshot() = rule.runOnIdle {
            checkNotNull(androidx.lifecycle.ViewModelProvider(rule.activity)[AppModel::class.java].editorSnapshot())
        }
        waitDesc("MIDI arrangement.")
        val before = snapshot()
        assertEquals(listOf("Setup", "Intro notes", "Bass"), before.tracks.map { it.name })
        val intro = before.tracks[1].id
        val clip = before.clipsForTrack(intro).single()
        assertEquals(1920L, clip.startTick)
        assertEquals(7920L, clip.endTick)
        assertEquals(listOf(1920L,7680L), before.notes().filter { it.trackId == intro }.map { it.startTick })
        fun checkedReturn() {
            waitDesc("Piano roll.")
            assertEquals("Opening a row must not materialize clips or notes", before, snapshot())
            rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
            waitDesc("MIDI arrangement.")
        }
        // Import keeps the single long-rest clip editable. Rail options must not
        // silently open the piano roll from the project's intro gap.
        val rail = desc("Track 1: Intro notes")
        rail.performTouchInput { click(center) }
        dialogText("Volume").assertExists()
        desc("Piano roll.",partial=true).assertDoesNotExist()
        desc("Close menu").performClick()
        rule.waitUntil(10_000){rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()}
        val arrangement=desc("MIDI arrangement.",partial=true)
        fun tapClip(twice:Boolean){
            val view=arrangement.fetchSemanticsNode().config[EditorViewportKey]
            val y=rail.fetchSemanticsNode().boundsInRoot.center.y-arrangement.fetchSemanticsNode().boundsInRoot.top
            arrangement.performTouchInput {
                val p=Offset(((2400L-view.left)/view.span*width).toFloat(),y)
                if(twice)doubleClick(p)else click(p)
            }
        }
        tapClip(true);checkedReturn()
        tapClip(false);waitDesc("Edit")
        val open=arrangement.fetchSemanticsNode().config[
            androidx.compose.ui.semantics.SemanticsActions.CustomActions
        ].single { it.label=="Edit clip at playhead" }
        rule.runOnIdle { assertTrue(open.action()) }
        checkedReturn()

        // Select and edit the controller via its real displayed lane (no direct model edits).
        val pedalLabel = "Existing Sustain CC64 on channel 1"
        rule.onAllNodesWithContentDescription(pedalLabel).assertCountEquals(1)
        desc(pedalLabel).assertIsDisplayed()
        captureDashboardOnCleanCi("repaired-import-arrangement.png")
        val pedalSurface=arrangement
        val pedalY=desc(pedalLabel).fetchSemanticsNode().boundsInRoot.center.y-pedalSurface.fetchSemanticsNode().boundsInRoot.top
        pedalSurface.performTouchInput { click(androidx.compose.ui.geometry.Offset(width*.5f,pedalY)) }
        waitDesc("Sustain Pedal CC64 automation.")
        captureDashboardOnCleanCi("repaired-import-cc64.png")
        action("Editing tools").performClick()
        dialogText("Edit CC64 values").performScrollTo().performClick()
        awaitText("Tick 240 • value 100 • ON")
        dialogText("Tick 240 • value 100 • ON").performScrollTo().performClick()
        val value = rule.onNode(hasSetTextAction() and hasText("Value (0–127)") and hasAnyAncestor(isDialog()))
        value.performScrollTo().performTextReplacement("93")
        value.assertTextContains("93")
        // The native keyboard advertises Done, but Compose exposes ImeAction.Default.
        // Observe the actual keyboard and dismiss it with Back only when truly shown.
        // DawModal pins its footer outside the scrollable body; never scroll it.
        val automation = inst.uiAutomation
        fun shell(command: String): String = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand(command)
        ).bufferedReader().use { it.readText() }
        fun imeFlags(): Set<String> = Regex("""\bmInputShown\s*=\s*(true|false)\b""")
            .findAll(shell("dumpsys input_method")).map { it.groupValues[1] }.toSet()
        rule.waitForIdle()
        var stable = 0
        var previous = emptySet<String>()
        val keyboardSettledAt = android.os.SystemClock.elapsedRealtime() + 1000L
        rule.waitUntil(6000) {
            val flags = imeFlags()
            stable = if (flags.size == 1 && flags == previous) stable + 1 else 0
            previous = flags
            stable >= 1 && android.os.SystemClock.elapsedRealtime() >= keyboardSettledAt
        }
        if (previous == setOf("true")) {
            shell("input keyevent KEYCODE_BACK")
        }
        var hidden = 0
        rule.waitUntil(6000) {
            hidden = if (imeFlags() == setOf("false")) hidden + 1 else 0
            hidden >= 2
        }
        // Assert the dialog and the actual value survived keyboard dismissal.
        value.assertTextContains("93")
        val save = dialogText("Save event")
        save.assertIsDisplayed().assertIsEnabled()
        // A native Dialog is its own input window. Resolve the visible app-owned
        // Save label in screen coordinates, as the existing volume contract does.
        // Tap once, no retries and no direct dialog/model callback.
        fun saveRects(node: android.view.accessibility.AccessibilityNodeInfo?,
                      hits: MutableList<android.graphics.Rect>) {
            if (node == null || node.packageName?.toString() != inst.targetContext.packageName) return
            if (node.text?.toString() == "Save event" && node.isEnabled && node.isVisibleToUser) {
                val rect = android.graphics.Rect().also { node.getBoundsInScreen(it) }
                if (!rect.isEmpty) hits.add(rect)
            }
            for (i in 0 until node.childCount) saveRects(node.getChild(i), hits)
        }
        var target: android.graphics.Rect? = null
        rule.waitUntil(5000) {
            val hits = mutableListOf<android.graphics.Rect>()
            saveRects(automation.rootInActiveWindow, hits)
            target = hits.distinct().singleOrNull()
            target != null
        }
        val button = checkNotNull(target)
        assertEquals(setOf("false"), imeFlags())
        shell("input tap ${button.centerX()} ${button.centerY()}")
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Channel 1 • sustain CC64").fetchSemanticsNodes().isEmpty() }
        rule.waitUntil(10_000) { snapshot().channelStateAt(0,240L).sustain == 93 }
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        waitDesc("MIDI arrangement.")
        action("Project menu").performClick()
        dispatch(Intent.ACTION_CREATE_DOCUMENT, output) {
            dialogText("Export MIDI").performScrollTo().performClick()
        }
        // Independent byte oracle checks every track, channel, note and CC at its original tick.
        // In particular, hidden CH8/16 setup data must still be present in the exported document.
        val expected = repairFixture(127, 93)
        rule.waitUntil(15_000) {
            resolver.openInputStream(output)?.use { it.readBytes().size >= expected.size } == true
        }
        assertArrayEquals(expected, resolver.openInputStream(output)?.use { it.readBytes() })
        assertArrayEquals("Leave the input document untouched", source, resolver.openInputStream(input)?.use { it.readBytes() })
    }
}

package game.papiano.midieditor

import android.content.ContentValues
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import androidx.compose.ui.test.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.test.platform.app.InstrumentationRegistry
import android.graphics.Bitmap
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import game.papiano.midieditor.midi.*
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Drive the installed app at a measurable workload. This is an emulator regression,
 * not a substitute for release-mode device frame traces. Only synthetic non-song data. */
@RunWith(AndroidJUnit4::class)
class DenseProjectInteractionTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun waitFor(description: String) {
        ui.waitUntil(30_000) {
            ui.onAllNodesWithContentDescription(description, substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun fixture(): ByteArray {
        var id = 0L
        val tracks = List(2) { channel ->
            val name = if (channel == 0) "Timing" else "Control"
            val events = buildList {
                add(MidiEvent(0, id++, MidiMessage.Meta(3, name.map { it.code })))
                add(MidiEvent(0, id++, MidiMessage.Channel(0xc0 + channel, channel * 41)))
                add(MidiEvent(0, id++, MidiMessage.Channel(0xb0 + channel, 7, 91 + channel)))
                add(MidiEvent(0, id++, MidiMessage.Channel(0xb0 + channel, 64, 95)))
                add(MidiEvent(960, id++, MidiMessage.Channel(0xb0 + channel, 64, 0)))
                repeat(8192) { i ->
                    val start = (i / 8) * 48L
                    val key = 48 + (i % 8) * 2 + channel
                    add(MidiEvent(start, id++, MidiMessage.Channel(0x90 + channel, key, 64 + i % 55)))
                    add(MidiEvent(start + 24L, id++, MidiMessage.Channel(0x80 + channel, key)))
                }
            }
            MidiTrack(channel.toLong(), name, events)
        }
        return MidiCodec.write(MidiProject("Frame test", 480, tracks))
    }

    /** Measure real Window TOTAL_DURATION, not UI test waits. Also report elapsed wall
     * time separately: it includes test synchronization. The runner isn't the user's GPU. */
    private fun sample(label: String, action: () -> Unit): Long {
        val values = Collections.synchronizedList(mutableListOf<Long>())
        val dropped = AtomicInteger()
        val thread = HandlerThread("minidaw-frame-collector").apply { start() }
        val handler = Handler(thread.looper)
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, skipped ->
            val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            if (duration > 0) values.add(duration)
            dropped.addAndGet(skipped)
        }
        ui.runOnIdle { ui.activity.window.addOnFrameMetricsAvailableListener(listener, handler) }
        try {
            val before = SystemClock.elapsedRealtime()
            action()
            ui.waitForIdle()
            // Ensure at least one actual presentation while the measured view is visible.
            ui.runOnIdle { ui.activity.window.decorView.postInvalidateOnAnimation() }
            ui.waitUntil(5_000) { values.isNotEmpty() }
            val elapsed = SystemClock.elapsedRealtime() - before
            val done = CountDownLatch(1)
            handler.post { done.countDown() }
            assertTrue(done.await(2, TimeUnit.SECONDS))
            val sorted = synchronized(values) { values.sorted() }
            val p95 = sorted[((sorted.size * 95L + 99) / 100 - 1).toInt()]
            Log.i("MiniDawFrame", "notes=16384 action=$label frames=${sorted.size} " +
                "p95_ms=${p95/1e6} max_ms=${sorted.last()/1e6} " +
                "over_16_7ms=${sorted.count { it > 16_700_000L }} " +
                "listener_drops=${dropped.get()} automation_wall_ms=$elapsed")
            return sorted.last()
        } finally {
            ui.runOnIdle { ui.activity.window.removeOnFrameMetricsAvailableListener(listener) }
            thread.quitSafely()
        }
    }

    @Test fun importedDenseMidiMaximizesVelocityHidesTransportAndExportsWithoutMutation() {
        val ctx = ui.activity.applicationContext
        val resolver = ctx.contentResolver
        val created = mutableListOf<Uri>()
        fun document(suffix: String): Uri {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "minidaw-test-${System.nanoTime()}-$suffix.mid")
                put(MediaStore.MediaColumns.MIME_TYPE, "audio/midi")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/MiniDAW-instrumentation/")
            }
            return checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)).also(created::add)
        }
        val model = ui.runOnIdle { ViewModelProvider(ui.activity)[AppModel::class.java] }
        val bytes = fixture()
        try {
            val source = document("source")
            checkNotNull(resolver.openOutputStream(source)).use { it.write(bytes) }
            ui.runOnIdle { model.importMidi(source) } // Actual DocumentsUI result handler; picker itself not driven here.
            waitFor("Track 1: Timing")
            sample("open-roll") {
                ui.onNodeWithContentDescription("Track 1: Timing").performTouchInput { doubleClick(center) }
                // Row previews are intentionally prepared off-main. If the first double tap
                // opens options before the projection is ready, use the real accessible Edit.
                ui.waitUntil(30_000) {
                    ui.onAllNodesWithContentDescription("Back to arrangement").fetchSemanticsNodes().isNotEmpty() ||
                        ui.onAllNodesWithText("Edit").fetchSemanticsNodes().isNotEmpty()
                }
                if(ui.onAllNodesWithContentDescription("Back to arrangement").fetchSemanticsNodes().isEmpty())
                    ui.onNodeWithText("Edit").performClick()
                waitFor("Back to arrangement")
            }
            val worstByAction = linkedMapOf<String, MutableList<Long>>()
            fun timed(label: String, i: Int, block: () -> Unit) {
                worstByAction.getOrPut(label) { mutableListOf() }.add(sample("$label-$i", block))
            }
            fun options(item: String) {
                ui.onNodeWithContentDescription("Velocity options").performClick()
                ui.onNodeWithText(item).performScrollTo().performClick()
            }
            repeat(3) { i ->
                timed("velocity-open", i) {
                    val grip = ui.onNodeWithContentDescription("Swipe up to show velocity lane")
                    // Real touch motion on a small grip must escape the grip's bounds to
                    // cross touch slop. Also exercise the actual accessibility action.
                    when(i){
                        0->grip.performClick()
                        1->grip.performTouchInput{down(center);moveTo(center-Offset(0f,120f),150L);up()}
                        else->grip.performSemanticsAction(SemanticsActions.OnClick){it()}
                    }
                    waitFor("Velocity lane.")
                }
                timed("velocity-expand", i) {
                    options("Expand velocity")
                    val v = ui.onNodeWithContentDescription("Velocity lane.", substring = true)
                        .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    val roll = ui.onNodeWithContentDescription("Piano roll.", substring = true)
                        .fetchSemanticsNode().boundsInRoot
                    assertTrue("Expanded velocity is not the dominant editor lane: $v / $roll",
                        v.height >= 0.70f * (v.height + roll.height))
                }
                timed("hide-transport", i) {
                    ui.onNodeWithContentDescription("Hide transport").performClick()
                    waitFor("Show transport")
                    ui.onNodeWithContentDescription("Play project").assertDoesNotExist()
                    ui.onNodeWithContentDescription("Velocity lane.", substring = true).assertIsDisplayed()
                }
                ui.onNodeWithContentDescription("Show transport").performClick()
                waitFor("Play project")
                options("Restore velocity height")
                options("Hide velocity lane")
                ui.onNodeWithContentDescription("Velocity lane.", substring = true).assertDoesNotExist()
                ui.onNodeWithContentDescription("Swipe up to show piano keyboard").assertDoesNotExist()
            }
            // Reject reproducible severe freezes, not a single cold-start outlier.
            for ((action, samples) in worstByAction) {
                assertTrue("Repeated >700ms rendered frames during $action: $samples ns",
                    samples.count { it > 700_000_000L } < 2)
            }
            sample("return-to-arrangement") {
                ui.onNodeWithContentDescription("Back to arrangement").performClick()
                waitFor("Back to projects")
            }
            val out = document("export")
            ui.runOnIdle { assertNotNull(model.prepareExport()); model.exportMidi(out) }
            ui.waitUntil(30_000) { ui.runOnIdle { !model.busy } }
            // No model edits requested. Our fixture uses canonical explicit-status type 1:
            // note timing, track layout, velocity, CC7, CC64 and programs must survive byte-for-byte.
            val exported = checkNotNull(resolver.openInputStream(out)).use { it.readBytes() }
            assertArrayEquals(bytes, exported)
        } catch(failure:Throwable) {
            // Capture the entire device including Android overlays, before home cleanup.
            // Evidence is opt-in for the disposable runner, synthetic project only.
            if(InstrumentationRegistry.getArguments().getString("minidawEvidence")=="true"){
                runCatching{
                    Log.e("MiniDawFrame","Dense test UI just before cleanup: "+
                            ui.onRoot(useUnmergedTree=true).printToString().take(8000))
                    val image=InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
                    if(image!=null){
                        val uri=checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply{
                            put(MediaStore.MediaColumns.DISPLAY_NAME,"dense-failure.png")
                            put(MediaStore.MediaColumns.MIME_TYPE,"image/png")
                            put(MediaStore.MediaColumns.RELATIVE_PATH,"Download/minidaw-ui-evidence/")
                        }))
                        checkNotNull(resolver.openOutputStream(uri)).use{check(image.compress(Bitmap.CompressFormat.PNG,100,it))}
                        image.recycle()
                    }
                }
            }
            throw failure
        } finally {
            val id = ui.runOnIdle { model.current?.id }
            if (id != null) {
                ui.runOnIdle { model.home() }
                ui.waitUntil(30_000) { ui.runOnIdle { !model.busy } }
                if (ui.runOnIdle { model.current == null }) {
                    ui.runOnIdle { model.delete(id) }
                    ui.waitUntil(15_000) { ui.runOnIdle { !model.busy } }
                }
            }
            created.forEach { resolver.delete(it, null, null) }
        }
    }
}

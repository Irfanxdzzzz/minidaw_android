package game.papiano.midieditor.editor

import android.content.ContentValues
import android.graphics.Bitmap
import android.provider.MediaStore
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import game.papiano.midieditor.audio.SoundFontEngine
import game.papiano.midieditor.midi.MidiEditor
import game.papiano.midieditor.midi.MidiProject
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Exercise gesture arbitration and *rendered* feedback through the real editor, not a mock.
 * Deterministic short, synthetic one-note fixtures; nothing depends on an installed piano or audio route. */
class EditorProductionInteractionTest {
    @get:Rule val rule = createComposeRule()
    private val engine by lazy { SoundFontEngine(InstrumentationRegistry.getInstrumentation().targetContext) }
    private val changed = AtomicReference<MidiProject>()
    private var pxPerDp = 1f
    private val roll get() = desc("Piano roll.")
    private fun desc(prefix: String) = rule.onNodeWithContentDescription(prefix, substring = true)

    @After fun release() { engine.close() }

    private fun enter(duration: Long = 720L, height: MutableIntState = mutableIntStateOf(320),
                      fontScale: Float = 1f, secondNote: Boolean = false) {
        val seed = MidiEditor(MidiProject.blank("Touch regression"))
        seed.insertNote(seed.project.tracks.first().id, 0, 60, 960L, 960L + duration, 100)
        if (secondNote) seed.insertNote(seed.project.tracks.first().id, 0, 69, 2160L, 2400L, 81)
        val initial = seed.project
        changed.set(initial)
        rule.setContent {
            // Keep the same dp constraints whether adb gives the test Activity a portrait or landscape display.
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val outer = LocalDensity.current
                val density = with(outer) { minOf(maxWidth.toPx() / 640f, maxHeight.toPx() / 365f) }
                SideEffect { pxPerDp = density }
                CompositionLocalProvider(LocalDensity provides Density(density, fontScale)) {
                    Box(Modifier.size(640.dp, height.intValue.dp).testTag("evidence-stage")) {
                        MaterialTheme(colorScheme = darkColorScheme(primary = Color.White)) {
                            EditorScreen(initial, changed::set, {}, {}, engine, {})
                        }
                    }
                }
            }
        }
        rule.onNodeWithContentDescription("Track 1: Piano").performClick()
        rule.onNodeWithContentDescription("Edit").performClick()
        roll.assertIsDisplayed()
    }

    // Opt-in on the ephemeral Actions emulator only: do not leave test screenshots on a developer's device.
    private fun visualEvidence(label: String) {
        if (InstrumentationRegistry.getArguments().getString("minidawEvidence") != "true") return
        val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        val image = rule.onNodeWithTag("evidence-stage").captureToImage().asAndroidBitmap()
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$label.png"); put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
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

    private data class Ink(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val middle get() = Offset((left + right) / 2f, (top + bottom) / 2f)
    }

    // Find the rendered first track by its pink ink. Gray ruler, white playhead,
    // row labels and keyboard cannot satisfy this test; it does not depend on fixed pitch-row pixels.
    private fun isNote(c: Color) = c.red > .4f && c.red > c.green * 1.35f && c.blue > c.green * 1.13f
    private fun ink(): Ink? {
        val pixels = roll.captureToImage().toPixelMap()
        var l = pixels.width; var t = pixels.height; var r = -1; var b = -1
        for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
            if (isNote(pixels[x, y])) {
                l = minOf(l, x); t = minOf(t, y); r = maxOf(r, x); b = maxOf(b, y)
            }
        }
        return if (r < 0) null else Ink(l, t, r, b)
    }
    private fun waitForInk(): Ink {
        var found: Ink? = null
        rule.waitUntil(10_000) { found = ink(); found != null }
        return checkNotNull(found)
    }

    @Test fun stackedPanesRemainUsableInShortLandscapeWithLargeTextAndSemantics() {
        val height = mutableIntStateOf(350)
        enter(height = height, fontScale = 1.8f)
        // These are accessibility click actions, not animated swipes. A person who
        // can't hold/drag must still be able to open exactly the same two panels.
        desc("Swipe up to show velocity lane").assertHasClickAction().performClick()
        desc("Swipe up to show piano keyboard").assertHasClickAction().performClick()
        for (h in listOf(350, 280, 350)) {
            rule.runOnIdle { height.intValue = h }
            val r = roll.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val v = desc("Velocity lane.").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val k = desc("Live piano keyboard.").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val p = desc("Play project").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            // Prevent a semantic node with a collapsed/occluded body passing.
            assertTrue("roll collapsed at ${h}dp: $r", r.height >= 75f * pxPerDp)
            assertTrue("velocity collapsed at ${h}dp: $v", v.height >= 24f * pxPerDp)
            assertTrue("keyboard collapsed at ${h}dp: $k", k.height >= 32f * pxPerDp)
            assertTrue("stack out of order: $r / $v / $p / $k",
                r.bottom <= v.top + 1 && v.bottom <= p.top + 1 && p.bottom <= k.top + 1)
            if (h == 280) visualEvidence("stacked-280dp-font-1.8")
        }
        val grip = desc("Velocity options")
        val oldHeight = desc("Velocity lane.").fetchSemanticsNode().boundsInRoot.height
        val taller = grip.fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == "Make panel taller" }
        rule.runOnIdle { assertTrue(taller.action()) }
        val newHeight = desc("Velocity lane.").fetchSemanticsNode().boundsInRoot.height
        assertTrue("screen-reader resize must visibly move the boundary: $oldHeight → $newHeight", newHeight > oldHeight + 1)
        grip.performClick()
        rule.onNodeWithText("Hide velocity lane").performScrollTo().performClick()
        desc("Velocity lane.").assertDoesNotExist()
        desc("Live piano keyboard.").assertIsDisplayed()
        desc("Keyboard options").performClick()
        rule.onNodeWithText("Hide piano keyboard").performScrollTo().performClick()
        desc("Live piano keyboard.").assertDoesNotExist()
        roll.assertIsDisplayed()
    }

    @Test fun holdAndDragEndOfShortNoteUpdatesOnlyDurationAndSupportsUndoRedo() {
        enter(duration = 48L)
        val original = changed.get().notes().single()
        val body = waitForInk()
        assertTrue("fixture must exercise a note shorter than old 14dp resize cutoff", body.right - body.left < 14f * pxPerDp)
        val edge = Offset(body.right.toFloat(), body.middle.y)
        roll.performTouchInput {
            down(edge); advanceEventTime(750); moveBy(Offset(20 * pxPerDp, 0f))
            moveBy(Offset(65 * pxPerDp, 0f)); up()
        }
        rule.waitUntil(10_000) { changed.get().notes().singleOrNull()?.endTick?.let { it > original.endTick } == true }
        val edited = changed.get().notes().single()
        assertEquals(original.startTick, edited.startTick); assertEquals(original.key, edited.key)
        assertEquals(original.channel, edited.channel); assertEquals(original.velocity, edited.velocity)
        assertEquals(original.onEventId, edited.onEventId)
        fun history(action: String) {
            desc("Project menu").performClick()
            rule.onNodeWithText(action).performScrollTo().performClick()
        }
        history("Undo"); rule.waitUntil(10_000) { changed.get().notes().single().endTick == original.endTick }
        history("Redo"); rule.waitUntil(10_000) { changed.get().notes().single().endTick == edited.endTick }
    }

    @Test fun movingNoteErasesOldInkWhileFingerIsStillDownAndCommitsOnce() {
        enter(duration = 720L)
        val original = changed.get().notes().single()
        val before = waitForInk()
        val distance = maxOf(110f * pxPerDp, (before.right - before.left) * 2f)
        roll.performTouchInput {
            down(before.middle); moveBy(Offset(distance / 2, 0f)); moveBy(Offset(distance / 2, 0f))
        }
        // Pointer remains held across injection blocks. Inspect the actual display before UP;
        // a final model assertion alone misses the double-ink defect.
        try {
            rule.waitUntil(5_000) { ink()?.let { it.left > before.right + 2 } == true }
        } finally { roll.performTouchInput { up() } }
        rule.waitUntil(10_000) { changed.get().notes().singleOrNull()?.startTick?.let { it > original.startTick } == true }
        val after = changed.get().notes().single()
        assertEquals(original.onEventId, after.onEventId)
        assertEquals(original.endTick - original.startTick, after.endTick - after.startTick)
        assertEquals(original.key, after.key)
        rule.waitUntil(5_000) { ink()?.let { it.left > before.right + 2 } == true }
    }

    @Test fun movingMarkedAreaMovesItsEmptySpaceAndBothNotesAsOneUndo() {
        enter(duration = 240L, secondNote = true)
        val original = changed.get().notes().sortedBy { it.startTick }
        val before = waitForInk()
        val pad = 7f * pxPerDp
        val a = Offset(before.left - pad, before.top - pad)
        val b = Offset(before.right + pad, before.bottom + pad)
        val center = before.middle // no note lives between the two pitches
        fun centerRed(): Float = roll.captureToImage().toPixelMap()[center.x.toInt(), center.y.toInt()].red
        val originalGrid = centerRed()
        visualEvidence("frame-before")
        roll.performTouchInput {
            down(a); advanceEventTime(750); moveTo(b); up()
        }
        rule.waitUntil(10_000) { rule.onAllNodesWithContentDescription("Copy").fetchSemanticsNodes().isNotEmpty() }
        val dragStart = Offset(center.x, b.y - 1.5f * pad)
        val delta = b.x - a.x + pad * 4
        roll.performTouchInput { down(dragStart); moveBy(Offset(delta * .5f, 0f)); moveBy(Offset(delta * .5f, 0f)) }
        try {
            rule.waitUntil(5_000) { ink()?.let { it.left > before.right } == true }
            assertEquals("old gray selection fill must move too", originalGrid, centerRed(), .018f)
            visualEvidence("frame-during-drag")
        } finally { roll.performTouchInput { up() } }
        rule.waitUntil(10_000) { changed.get().notes().all { it.startTick > original.last().startTick } }
        val moved = changed.get().notes().sortedBy { it.startTick }
        assertEquals(2, moved.size)
        val offset = moved.first().startTick - original.first().startTick
        for ((n, m) in original.zip(moved)) {
            assertEquals(n.startTick + offset, m.startTick); assertEquals(n.endTick + offset, m.endTick)
            assertEquals(n.onEventId, m.onEventId); assertEquals(n.key, m.key); assertEquals(n.velocity, m.velocity)
        }
        desc("Project menu").performClick()
        rule.onNodeWithText("Undo").performScrollTo().performClick()
        rule.waitUntil(10_000) { changed.get().notes().sortedBy { it.startTick } == original }
    }


    @Test fun noOpVelocityGestureDoesNotPinBarToOldOnsetWhenRollNoteMoves() {
        enter()
        desc("Swipe up to show velocity lane").performClick()
        val lane = desc("Velocity lane.")
        val old = waitForInk()
        val rollLeft = roll.fetchSemanticsNode().boundsInRoot.left
        val laneLeft = lane.fetchSemanticsNode().boundsInRoot.left
        val oldX = old.left + rollLeft - laneLeft
        fun barAt(x: Float): Boolean {
            val pm = lane.captureToImage().toPixelMap()
            val y = (pm.height * .86f).toInt()
            val mid = x.toInt()
            for (pos in (mid - 3).coerceAtLeast(0)..(mid + 3).coerceAtMost(pm.width - 1)) {
                val c = pm[pos, y]
                if (isNote(c) || (c.red > .82f && c.green > .82f && c.blue > .82f)) return true
            }
            return false
        }
        rule.waitUntil(5_000) { barAt(oldX) }
        // 100 is the current velocity. There must be no revision just to clear a preview.
        lane.performTouchInput { click(Offset(oldX, height * (1f - 100f / 127f))) }
        rule.waitForIdle()
        assertEquals(100, changed.get().notes().single().velocity)
        val delta = 120f * pxPerDp
        roll.performTouchInput { down(old.middle); moveBy(Offset(delta / 2, 0f)); moveBy(Offset(delta / 2, 0f)) }
        try {
            rule.waitUntil(5_000) {
                val moved = ink()
                moved != null && moved.left > old.right && !barAt(oldX) && barAt(moved.left + rollLeft - laneLeft)
            }
        } finally { roll.performTouchInput { up() } }
        rule.waitUntil(10_000) { changed.get().notes().single().startTick > 960L }
        assertEquals(100, changed.get().notes().single().velocity)
    }

}

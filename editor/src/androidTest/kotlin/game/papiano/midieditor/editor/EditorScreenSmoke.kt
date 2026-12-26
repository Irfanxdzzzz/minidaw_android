package game.papiano.midieditor.editor

import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.safeGestures
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import game.papiano.midieditor.audio.SoundFontEngine
import game.papiano.midieditor.midi.MidiProject
import game.papiano.midieditor.midi.MidiEditor
import game.papiano.midieditor.midi.MidiMessage
import game.papiano.midieditor.midi.MidiCodec
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.*

/** Real full-screen workspace entry. Run on a phone/tablet/emulator in landscape. */
class EditorScreenSmoke {
    @get:Rule val rule=createAndroidComposeRule<EditorTestActivity>()
    private val palette=darkColorScheme(primary=Color.White,background=Color.Black,surface=Color(0xFF101010))
    private val rollDescription="Piano roll. Hold and drag to select an area; Editing tools has accessible controls."
    private fun awaitArrangementReady(){
        rule.waitUntil(10_000){
            val ready=rule.runOnIdle{
                val decor=rule.activity.window.decorView
                decor.hasWindowFocus() && decor.width>decor.height && decor.height>0
            }
            ready && rule.onAllNodesWithContentDescription("MIDI arrangement.",substring=true)
                .fetchSemanticsNodes().any{it.boundsInRoot.width>8f&&it.boundsInRoot.height>8f}
        }
    }
    private fun awaitOpenedRoll(){
        try {
            rule.waitUntil(10_000){rule.onAllNodesWithContentDescription(rollDescription).fetchSemanticsNodes().isNotEmpty()}
        }catch(e:AssertionError){
            rule.onRoot().printToLog("MiniDawOpenFailure")
            throw e
        }
    }
    private fun openRollFromContext(){
        awaitArrangementReady()
        val timeline=rule.onNodeWithContentDescription("MIDI arrangement.",substring=true)
        val add=rule.onNodeWithContentDescription("Add clip to Piano")
        rule.waitUntil(10_000){rule.onAllNodesWithContentDescription("Add clip to Piano").fetchSemanticsNodes().isNotEmpty()}
        add.performClick()
        rule.waitUntil(10_000){
            rule.onAllNodesWithContentDescription("Add clip to Piano").fetchSemanticsNodes().isEmpty() &&
                rule.onAllNodesWithText("Saving…").fetchSemanticsNodes().isEmpty()
        }
        rule.onAllNodes(isDialog()).assertCountEquals(0)
        rule.onNodeWithContentDescription(rollDescription).assertDoesNotExist()
        // A blank project's timeline shows eight bars; the default first-bar clip is now real.
        // Explicitly open its body, never rely on clip creation implicitly changing screens.
        timeline.performTouchInput { doubleClick(Offset(width / 16f,with(rule.density){35.dp.toPx()})) }
        awaitOpenedRoll()
        rule.onNodeWithContentDescription(rollDescription).assertExists()
        rule.onNodeWithContentDescription("Back to arrangement").assertExists()
    }
    private fun tools(item:String){
        rule.onNodeWithContentDescription("Editing tools").performClick()
        rule.onNodeWithText(item).performScrollTo().performClick()
    }
    private fun project(item:String){
        rule.onNodeWithContentDescription("Project menu").performClick()
        rule.onNodeWithText(item).performScrollTo().performClick()
    }

    @Test fun arrangementContextToDedicatedRollAndAccessibleNoteInsertExport() {
        val engine=SoundFontEngine(InstrumentationRegistry.getInstrumentation().targetContext)
        var state=MidiProject.blank("UI smoke")
        var exported=false
        try {
            rule.setContent{
                MaterialTheme(colorScheme=palette){
                    EditorScreen(state,{state=it},{},{exported=true},engine)
                }
            }
            rule.onNodeWithContentDescription("MIDI arrangement.",substring=true).assertExists()
            rule.onNodeWithContentDescription(rollDescription).assertDoesNotExist()
            rule.onNodeWithContentDescription("Back to projects").assertExists()
            openRollFromContext()
            // Channel configuration is not a persistent piano-roll panel.
            rule.onNodeWithText("MIDI channel").assertDoesNotExist()
            tools("Edit notes")
            rule.onNodeWithText("Notes • exact values").assertExists()
            rule.onNodeWithText("Add note").performClick()
            rule.waitUntil(10_000){state.notes().size==1}
            rule.runOnIdle{
                val note=state.notes().single()
                assertEquals(60,note.key)
                assertEquals(100,note.velocity)
                assertEquals(0,note.channel)
            }
            rule.onNodeWithContentDescription("Back to arrangement").performClick()
            rule.onNodeWithContentDescription("MIDI arrangement.",substring=true).assertExists()
            project("Export MIDI")
            rule.waitUntil(10_000){exported}
            rule.runOnIdle{assertTrue(exported)}
        } finally { engine.close() }
    }

    @Test fun markedFrameCopyDeleteLongHoldPasteUndoRedo() {
        val engine=SoundFontEngine(InstrumentationRegistry.getInstrumentation().targetContext)
        val seed=MidiEditor(MidiProject.blank("Clipboard"))
        seed.createClip(seed.project.tracks.first().id,0,7680)
        seed.insertNote(seed.project.tracks.first().id,0,60,960,1200,87)
        var state=seed.project
        var safeLeft=0f;var safeTop=0f
        try {
            rule.setContent {
                val den=LocalDensity.current
                val dir=LocalLayoutDirection.current
                val safe=WindowInsets.displayCutout.union(WindowInsets.safeGestures)
                SideEffect {safeLeft=safe.getLeft(den,dir).toFloat();safeTop=safe.getTop(den).toFloat()}
                MaterialTheme(colorScheme=palette) {
                    EditorScreen(state,{state=it},{},{},engine)
                }
            }
            // #42 showed the same injected double tap hit two distinct local
            // coordinates as Android changed window insets (-78 x / -63 y px).
            // Start after the real immersive surface has stable geometry, then
            // target the actual source note's interior via rendered viewport and row.
            awaitArrangementReady()
            val timeline=rule.onNodeWithContentDescription("MIDI arrangement.",substring=true)
            val row=rule.onNodeWithContentDescription("Track 1: Piano")
            var prior:List<Any>?=null
            var stableSince=0L
            rule.waitUntil(10_000){
                val native=rule.runOnIdle{
                    val decor=rule.activity.window.decorView
                    val insets=androidx.core.view.ViewCompat.getRootWindowInsets(decor)
                    val hidden=decor.hasWindowFocus()&&decor.width>decor.height&&insets!=null&&
                        !insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.statusBars())&&
                        !insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.navigationBars())&&
                        !insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())&&
                        rule.activity.resources.configuration.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE
                    if(hidden&&insets!=null)listOf(decor.width,decor.height,
                        insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.displayCutout()),
                        insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemGestures()))else null
                }
                if(native==null){prior=null;false}else{
                    val bounds=timeline.fetchSemanticsNode().boundsInRoot
                    val signature=native+listOf(bounds,row.fetchSemanticsNode().boundsInRoot,safeLeft,safeTop)
                    val now=android.os.SystemClock.elapsedRealtime()
                    if(signature!=prior){prior=signature;stableSince=now}
                    bounds.width>8f&&bounds.height>8f&&now-stableSince>=240L
                }
            }
            val b=timeline.fetchSemanticsNode().boundsInRoot
            val v=timeline.fetchSemanticsNode().config[EditorViewportKey]
            val r=row.fetchSemanticsNode().boundsInRoot
            val clip=seed.project.clipsForTrack(seed.project.tracks.first().id).single()
            fun timeX(t:Long)=((t-v.left)/v.span*b.width).toFloat()
            val target=Offset(timeX(960L),r.center.y-b.top)
            val edgeClearance=with(rule.density){14.dp.toPx()}
            assertTrue("Double tap must hit the actual clip body, not its edges: $v / $b / $r / $target",
                target.x in (timeX(clip.startTick)+edgeClearance)..(timeX(clip.endTick)-edgeClearance)&&
                    target.x in 0f..b.width&&target.y in 0f..b.height)
            android.util.Log.i("MiniDawOpenFailure","Stable immersive geometry $prior; double tap target=$target viewport=$v")
            timeline.performTouchInput{doubleClick(target)}
            try{awaitOpenedRoll()}catch(e:Throwable){
                runCatching{
                    val roots=rule.onAllNodes(isRoot(),useUnmergedTree=true)
                    for(i in 0 until roots.fetchSemanticsNodes().size)
                        roots[i].printToString().chunked(2400).forEach{android.util.Log.e("MiniDawOpenFailure","Root $i: $it")}
                }
                runCatching{
                    if(InstrumentationRegistry.getArguments().getString("minidawEvidence")=="true"){
                        val image=checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
                        val resolver=InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
                        val uri=checkNotNull(resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,android.content.ContentValues().apply{
                            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,"marked-frame-double-tap-failure.png")
                            put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"image/png")
                            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,"Download/minidaw-ui-evidence/")
                            put(android.provider.MediaStore.MediaColumns.IS_PENDING,1)
                        }))
                        try{
                            checkNotNull(resolver.openOutputStream(uri)).use{check(image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it))}
                            resolver.update(uri,android.content.ContentValues().apply{put(android.provider.MediaStore.MediaColumns.IS_PENDING,0)},null,null)
                        }catch(error:Exception){resolver.delete(uri,null,null);throw error}
                    }
                }
                throw e
            }
            val roll=rule.onNodeWithContentDescription(rollDescription)
            roll.assertExists()
            // Anchor the marquee to the visible synthetic note. The previous fixture
            // used a 1dp start beside the ruler/gutter and could become an edge gesture
            // when Android moved its cutout during the real landscape transition.
            var region: androidx.compose.ui.geometry.Rect?=null
            rule.waitUntil(10_000){
                val p=roll.captureToImage().toPixelMap()
                var l=p.width;var t=p.height;var r=-1;var b=-1
                for(y in 0 until p.height)for(x in 0 until p.width){
                    val c=p[x,y]
                    if(c.red>.4f&&c.red>c.green*1.35f&&c.blue>c.green*1.13f){l=minOf(l,x);t=minOf(t,y);r=maxOf(r,x);b=maxOf(b,y)}
                }
                if(r>=0)region=androidx.compose.ui.geometry.Rect(l.toFloat(),t.toFloat(),r.toFloat(),b.toFloat())
                region!=null
            }
            val noteBounds=checkNotNull(region)
            val pad=with(rule.density){8.dp.toPx()}
            roll.performTouchInput {
                down(noteBounds.topLeft-Offset(pad,pad))
                advanceEventTime(750)
                moveTo(noteBounds.bottomRight+Offset(pad,pad))
                up()
            }
            try {
                rule.waitUntil(10_000){rule.onAllNodesWithContentDescription("Copy").fetchSemanticsNodes().isNotEmpty()}
            }catch(e:Throwable){
                android.util.Log.i("MiniDawFrame","copy frame gesture failed noteBounds=$noteBounds")
                android.util.Log.i("MiniDawFrame",rule.onRoot().printToString())
                throw e
            }
            rule.onNodeWithContentDescription("Copy").performClick()
            rule.waitUntil(10_000){rule.onAllNodesWithContentDescription("Cancel paste").fetchSemanticsNodes().isNotEmpty()}
            rule.onNodeWithContentDescription("Confirm paste").assertIsDisplayed().assertIsNotEnabled()
            assertEquals(1,state.notes().size)
            rule.onNodeWithContentDescription("Cancel paste").performClick()
            tools("Delete selection")
            rule.waitUntil(10_000){state.notes().isEmpty()}
            rule.runOnIdle { assertTrue(state.notes().isEmpty()) }
            val viewport=roll.fetchSemanticsNode().config[EditorViewportKey]
            roll.performTouchInput { longClick(Offset(viewport.gutter+((2400-viewport.left)/viewport.span*(width-viewport.gutter)).toFloat(),height*.65f)) }
            rule.waitUntil(10_000){rule.onAllNodesWithContentDescription("Paste").fetchSemanticsNodes().isNotEmpty()}
            rule.onNodeWithContentDescription("Paste").performClick()
            rule.waitUntil(10_000){rule.onAllNodes(hasContentDescription("Confirm paste") and isEnabled()).fetchSemanticsNodes().isNotEmpty()}
            assertTrue("Preview must not write MIDI",state.notes().isEmpty())
            rule.onNodeWithContentDescription("Confirm paste").performClick()
            rule.waitUntil(10_000){state.notes().size==1}
            rule.runOnIdle {
                val note=state.notes().single()
                assertEquals(87,note.velocity)
                assertEquals(0,note.channel)
                assertEquals(240L,note.endTick-note.startTick)
            }
            project("Undo")
            rule.waitUntil(10_000){state.notes().isEmpty()}
            project("Redo")
            rule.waitUntil(10_000){state.notes().size==1}
        } finally {engine.close()}
    }

    @Test fun trackSettingsContextAndSharedChannelSustainWritesRealCc64() {
        val engine=SoundFontEngine(InstrumentationRegistry.getInstrumentation().targetContext)
        val seed=MidiEditor(MidiProject.blank("CC64"))
        seed.addTrack("Left hand",0)
        var state=seed.project
        var phase="enter editor"
        fun mark(step:String){phase=step;android.util.Log.i("MiniDawInlinePedal",step)}
        fun inDialog(label:String)=hasText(label) and hasAnyAncestor(isDialog())
        fun awaitModal(title:String) {
            mark("await modal $title")
            rule.waitUntil(10_000){
                rule.onAllNodes(inDialog(title)).fetchSemanticsNodes().size==1 &&
                    rule.runOnIdle{
                        val focus=android.view.inspector.WindowInspector.getGlobalWindowViews().singleOrNull{it.hasWindowFocus()}
                        focus!=null && focus!==rule.activity.window.decorView
                    }
            }
            rule.onNode(inDialog(title)).assertIsDisplayed()
        }
        fun awaitEditorFocus(){
            mark("await editor focus and native dialog dismissal")
            rule.waitUntil(10_000){
                rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() &&
                    rule.runOnIdle{
                        val decor=rule.activity.window.decorView
                        decor.hasWindowFocus() &&
                            androidx.core.view.ViewCompat.getRootWindowInsets(decor)
                                ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())==false
                    }
            }
        }
        try {
            rule.setContent {
                MaterialTheme(colorScheme=palette) {
                    EditorScreen(state,{state=it},{},{},engine)
                }
            }
            rule.onNodeWithContentDescription("Track 1: Piano").performClick()
            rule.waitUntil(10_000){rule.onAllNodesWithContentDescription("More").fetchSemanticsNodes().isNotEmpty()}
            rule.onNodeWithContentDescription("More").performClick()
            rule.onNodeWithText("MIDI channel").assertDoesNotExist()
            rule.onNodeWithText("Instrument").assertExists()
            rule.onNodeWithContentDescription("Close menu").performClick()
            openRollFromContext()
            tools("Sustain")
            val sustain=rule.onNodeWithContentDescription("Sustain options")
            val v=rule.onNodeWithContentDescription("Swipe up to show velocity lane")
            val pedalBounds=sustain.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val velocityBounds=v.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("Collapsed velocity handle overlaps the independent sustain grip: $velocityBounds / $pedalBounds",
                velocityBounds.bottom<=pedalBounds.top+1f || pedalBounds.bottom<=velocityBounds.top+1f ||
                velocityBounds.right<=pedalBounds.left+1f || pedalBounds.right<=velocityBounds.left+1f)
            // Real tap, not direct SemanticsActions.OnClick: the visible pedal
            // control must win dispatch even with the adjacent velocity grip.
            val tickMatcher=hasSetTextAction() and hasText("Tick") and hasAnyAncestor(isDialog())
            fun field()=rule.onNode(tickMatcher)
            fun openPedalMenu(){
                awaitEditorFocus()
                mark("single physical Sustain grip tap")
                sustain.assertIsDisplayed().assertHasClickAction().performTouchInput{click(center)}
                awaitModal("Sustain")
            }
            fun choosePedalAction(label:String){
                mark("select actual Sustain menu action $label")
                rule.onNode(inDialog(label)).performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
            }
            fun assertPedalCursor(expected:Long){
                openPedalMenu()
                choosePedalAction("Edit CC64 values")
                awaitModal("Channel 1 • sustain CC64")
                mark("await loaded CC64 Tick field, expected=$expected")
                rule.waitUntil(10_000){
                    rule.onAllNodes(tickMatcher).fetchSemanticsNodes().size==1 &&
                        rule.onAllNodes(inDialog("Loading controller points…")).fetchSemanticsNodes().isEmpty()
                }
                field().assert(SemanticsMatcher.expectValue(
                    androidx.compose.ui.semantics.SemanticsProperties.EditableText,
                    androidx.compose.ui.text.AnnotatedString(expected.toString())
                ))
                rule.onNode(inDialog("Insert")).assertIsDisplayed().assertIsEnabled()
                rule.onNode(inDialog("Cancel")).performClick()
                awaitEditorFocus()
            }
            fun seekExact(tick:Long){
                awaitEditorFocus()
                tools("View")
                rule.onNode(inDialog("Seek to tick")).performScrollTo().performClick()
                rule.waitUntil(10_000){rule.onAllNodes(tickMatcher).fetchSemanticsNodes().size==1}
                field().performTextClearance();field().performTextInput(tick.toString())
                rule.onNode(inDialog("Seek")).performClick()
                awaitEditorFocus()
                rule.waitUntil(10_000){rule.onAllNodes(hasContentDescription("Editing tools") and isEnabled()).fetchSemanticsNodes().isNotEmpty()}
            }
            fun events(project:MidiProject)=project.timeline().mapNotNull{
                val m=it.event.message as? MidiMessage.Channel
                if(m?.channel==0 && m.command==0xb0 && m.data1==64)it.event.tick to m.data2 else null
            }
            // Entering on the half-bar body must set the marker, even if the first
            // tap's background context lookup loses the race with the second tap.
            assertPedalCursor(960)
            openPedalMenu()
            choosePedalAction("Pedal on at cursor")
            rule.waitUntil(10_000){events(state)==listOf(960L to 127)}
            rule.runOnIdle {
                assertEquals(0,state.channelStateAt(0)[0].sustain)
                assertEquals(127,state.channelStateAt(960)[0].sustain)
                val wire=MidiCodec.read(MidiCodec.write(state))
                assertEquals(listOf(960L to 127),events(wire))
            }
            // Open velocity too, without closing sustain. Their two independent
            // hit targets must remain in their own visual lanes, rather than
            // expanding one target across the neighboring control.
            awaitEditorFocus()
            v.performTouchInput{click(center)}
            val openVelocity=rule.onNodeWithContentDescription("Velocity options").assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot
            val openSustain=sustain.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val actualVelocity=rule.onNodeWithContentDescription("Velocity lane.",substring=true)
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val actualSustain=rule.onNodeWithContentDescription("Sustain track.",substring=true)
                .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("Both lanes must retain separate stacked controls: $openVelocity / $openSustain",
                openSustain.bottom<=openVelocity.top+1f && actualSustain.bottom<=actualVelocity.top+1f &&
                    openVelocity.top>=actualVelocity.top-1f)
            seekExact(1440);assertPedalCursor(1440)
            openPedalMenu()
            choosePedalAction("Pedal off at cursor")
            val expected=listOf(960L to 127,1440L to 0)
            rule.waitUntil(10_000){events(state)==expected}
            rule.runOnIdle{
                val wire=MidiCodec.read(MidiCodec.write(state))
                assertEquals(expected,events(wire))
                assertEquals(0,wire.channelStateAt(959)[0].sustain)
                assertEquals(127,wire.channelStateAt(1439)[0].sustain)
                assertEquals(0,wire.channelStateAt(1440)[0].sustain)
            }
        }catch(t:Throwable){
            android.util.Log.e("MiniDawInlinePedal","Failure at $phase",t)
            runCatching{
                val windows=rule.runOnIdle{android.view.inspector.WindowInspector.getGlobalWindowViews().map{
                    "${it.javaClass.simpleName}:focus=${it.hasWindowFocus()},visibility=${it.visibility},size=${it.width}x${it.height}"
                }}
                android.util.Log.e("MiniDawInlinePedal","Native windows: $windows")
                val roots=rule.onAllNodes(isRoot(),useUnmergedTree=true)
                repeat(roots.fetchSemanticsNodes().size){i->roots[i].printToLog("MiniDawInlinePedal")}
            }
            runCatching{
                if(InstrumentationRegistry.getArguments().getString("minidawEvidence")=="true"){
                    val image=checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
                    val resolver=InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
                    val uri=checkNotNull(resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,android.content.ContentValues().apply{
                        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,"inline-pedal-smoke-failure.png")
                        put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"image/png")
                        put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,"Download/minidaw-ui-evidence/")
                        put(android.provider.MediaStore.MediaColumns.IS_PENDING,1)
                    }))
                    try{
                        checkNotNull(resolver.openOutputStream(uri)).use{check(image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it))}
                        resolver.update(uri,android.content.ContentValues().apply{put(android.provider.MediaStore.MediaColumns.IS_PENDING,0)},null,null)
                    }catch(e:Exception){resolver.delete(uri,null,null);throw e}
                }
            }
            throw t
        } finally {engine.close()}
    }

    @Test fun independentDrawerSwipesAndTopClose(){
        val engine=SoundFontEngine(InstrumentationRegistry.getInstrumentation().targetContext)
        try{
            rule.setContent{MaterialTheme(colorScheme=palette){EditorScreen(MidiProject.blank("Gestures"),{},{},{},engine)}}
            openRollFromContext()
            rule.onNodeWithContentDescription("Swipe up to show velocity lane").performTouchInput{
                down(center);moveTo(center+Offset(0f,-80f));up()
            }
            rule.onNodeWithContentDescription("Velocity lane.",substring=true).assertExists()
            rule.onNodeWithContentDescription("Swipe up to show piano keyboard").assertDoesNotExist()
            rule.onNodeWithContentDescription("Hide transport").performClick()
            rule.onNodeWithContentDescription("Show transport").performClick()
            rule.onNodeWithContentDescription("Play project").assertIsDisplayed()
            rule.onNodeWithContentDescription("Live piano keyboard.",substring=true).assertDoesNotExist()
            rule.onNodeWithContentDescription("Velocity lane.",substring=true).assertExists()
            rule.onNodeWithContentDescription("Swipe down to close piano roll").performTouchInput{
                down(center);moveTo(center+Offset(0f,95f));up()
            }
            rule.onNodeWithContentDescription("MIDI arrangement.",substring=true).assertExists()
        }finally{engine.close()}
    }
}

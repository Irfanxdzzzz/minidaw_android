package game.papiano.midieditor.editor

import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import game.papiano.midieditor.audio.SoundFontEngine
import game.papiano.midieditor.midi.MidiCodec
import game.papiano.midieditor.midi.MidiEditor
import game.papiano.midieditor.midi.MidiProject
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** These are actual Compose layouts at explicit logical DP constraints fitted to
 * the CI emulator framebuffer, not measurements from a physical UHD/TV/tablet. */
class ResponsiveEditorWindowTest {
    @get:Rule val rule=createAndroidComposeRule<EditorTestActivity>()
    private val engine by lazy{SoundFontEngine(InstrumentationRegistry.getInstrumentation().targetContext)}
    private val changed=AtomicReference<MidiProject>()
    private data class Profile(val label:String,val width:Int,val height:Int,val fontScale:Float=1f)
    private val profiles=listOf(
        Profile("Phone landscape",640,320),
        Profile("Short laptop window",480,250,1.2f),
        Profile("Phablet portrait",412,650,1.3f),
        Profile("Tablet 4:3",1024,768),
        Profile("Tablet portrait",768,1024,1.3f),
        Profile("FHD @ 2x logical",960,540),
        Profile("QHD @ 2x logical",1280,720),
        Profile("UHD @ 2x logical",1920,1080),
        Profile("FHD TV @ 1.5x logical",1280,720,1.2f),
        Profile("Wide desktop 21:9",1400,600),
    )
    private var pxPerDp=1f
    private val profile=mutableStateOf(profiles.first())
    private fun node(label:String)=rule.onNodeWithContentDescription(label,substring=label.endsWith("."))
    private fun await(label:String){
        rule.waitUntil(10_000){rule.onAllNodesWithContentDescription(label,substring=label.endsWith(".")).fetchSemanticsNodes().isNotEmpty()}
    }
    private fun rect(label:String)=node(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
    private fun stage()=rule.onNodeWithTag("responsive-editor-stage").fetchSemanticsNode().boundsInRoot
    private fun inside(stage:Rect,child:Rect)=child.left>=stage.left-2&&child.top>=stage.top-2&&child.right<=stage.right+2&&child.bottom<=stage.bottom+2
    private fun overlap(a:Rect,b:Rect)=minOf(a.right,b.right)-maxOf(a.left,b.left)>2 && minOf(a.bottom,b.bottom)-maxOf(a.top,b.top)>2
    private fun enter(){
        val sample=MidiEditor(MidiProject.blank("Responsive synthetic exercise"))
        val track=sample.project.tracks.first().id
        sample.createClip(track,0L,7680L)
        sample.insertNote(track,0,60,960L,1680L,92)
        sample.insertNote(track,0,65,2400L,2880L,81)
        val initial=sample.project
        changed.set(initial)
        rule.setContent{
            BoxWithConstraints(Modifier.fillMaxSize(),contentAlignment=Alignment.Center){
                val outer=LocalDensity.current
                val p=profile.value
                val scale=with(outer){minOf(maxWidth.toPx()/p.width,maxHeight.toPx()/p.height)}
                if(scale.isFinite()&&scale>0f){
                    SideEffect{pxPerDp=scale}
                    CompositionLocalProvider(LocalDensity provides Density(scale,p.fontScale)){
                        Box(Modifier.size(p.width.dp,p.height.dp).testTag("responsive-editor-stage")){
                            MaterialTheme(colorScheme=darkColorScheme(primary=Color.White)){
                                EditorScreen(initial,changed::set,{},{},engine)
                            }
                        }
                    }
                }
            }
        }
        await("MIDI arrangement.")
    }
    @After fun cleanup(){engine.close()}
    private fun resize(p:Profile){
        rule.runOnIdle{profile.value=p}
        rule.waitUntil(10_000){
            val r=stage()
            kotlin.math.abs(r.width/pxPerDp-p.width)<3f && kotlin.math.abs(r.height/pxPerDp-p.height)<3f
        }
        val r=stage()
        android.util.Log.i("MiniDawResponsive","profile=${p.label} logical=${p.width}x${p.height} font=${p.fontScale}; measured px=${r.width}x${r.height}; fitted local density=$pxPerDp")
    }
    private fun openRoll(){
        val a=node("MIDI arrangement."); val v=a.fetchSemanticsNode().config[EditorViewportKey]
        val y=rect("Track 1: Piano").center.y-a.fetchSemanticsNode().boundsInRoot.top
        a.performTouchInput{doubleClick(Offset(((1440L-v.left)/v.span*width).toFloat(),y))}
        await("Piano roll.")
    }

    @Test fun measuredWindowProfilesKeepTimelineAndControlsUsableDuringResize(){
        enter()
        openRoll()
        val initial=changed.get()
        val bytes=MidiCodec.write(initial)
        node("Editing tools").performClick()
        rule.onNodeWithText("View").performScrollTo().performClick()
        rule.onNodeWithText("Zoom in").performScrollTo().performClick()
        val origin=node("Piano roll.").fetchSemanticsNode().config[EditorViewportKey]
        node("Swipe up to show velocity lane").assertHasClickAction().performClick()
        await("Velocity lane.")
        node("Open settings drawer").performClick()
        await("Channel settings panel")
        for(p in profiles){
            resize(p)
            val frame=stage()
            val roll=rect("Piano roll.")
            val velo=rect("Velocity lane.")
            val inspector=rect("Channel settings panel")
            val play=rect("Play project")
            assertTrue("${p.label}: piano roll clipped/too short $roll / $frame",inside(frame,roll)&&roll.height>=24f*pxPerDp)
            assertTrue("${p.label}: velocity lane clipped $velo",inside(frame,velo)&&velo.height>=20f*pxPerDp)
            assertTrue("${p.label}: independent panels collide $roll / $velo / $inspector",!overlap(roll,velo)&&!overlap(roll,inspector)&&!overlap(velo,inspector))
            assertTrue("${p.label}: play must not cover the editing area $play",inside(frame,play)&&play.top>=velo.bottom-2)
            assertTrue("${p.label}: after inspector, the playable grid must still be substantial",roll.width>=140f*pxPerDp)
            val transport=node("Transport controls")
            val scrollable=transport.fetchSemanticsNode().config.contains(SemanticsActions.ScrollBy)
            // Compact windows scroll the same full-sized controls horizontally;
            // don't merely assert existence of an offscreen Project/Record button.
            for(action in listOf("Back to arrangement","Play project","Stop and rewind","Live record MIDI","Editing tools","Project menu")){
                val control=node(action).assertHasClickAction().assertIsEnabled()
                if(scrollable)control.performScrollTo()
                val r=control.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue("${p.label} control $action clipped: $r",inside(frame,r)&&r.width>=47f*pxPerDp-2&&r.height>=47f*pxPerDp-2)
            }
            if(scrollable)node("Back to arrangement").performScrollTo()
            val viewport=node("Piano roll.").fetchSemanticsNode().config[EditorViewportKey]
            assertEquals("${p.label}: resize changed selected clip time offset",origin.offset,viewport.offset)
            assertEquals("${p.label}: resize created a MIDI edit",initial,changed.get())
            assertArrayEquals(bytes,MidiCodec.write(changed.get()))
        }
        resize(profiles.first())
        val restored=node("Piano roll.").fetchSemanticsNode().config[EditorViewportKey]
        assertEquals("Returning to original window must retain explicit zoom",origin.span,restored.span,1.0)
        assertEquals("Returning to original window must retain time location",origin.left,restored.left,1.0)
        node("Close settings drawer").performClick()
        node("Velocity options").performClick()
        rule.onNodeWithText("Hide velocity lane").performScrollTo().performClick()
        node("Velocity lane.").assertDoesNotExist()
        node("Back to arrangement").performClick();await("MIDI arrangement.")
        assertArrayEquals(bytes,MidiCodec.write(changed.get()))
        openRoll()
        node("Piano roll.").assertIsDisplayed()
    }

    private fun dpad(code:Int,meta:Int=0){
        val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
        val now=SystemClock.uptimeMillis()
        for(action in listOf(KeyEvent.ACTION_DOWN,KeyEvent.ACTION_UP)){
            val event=KeyEvent(now,SystemClock.uptimeMillis(),action,code,0,meta,
                KeyCharacterMap.VIRTUAL_KEYBOARD,0,0,InputDevice.SOURCE_DPAD)
            assertTrue("Android rejected D-pad event $code / $action",automation.injectInputEvent(event,true))
        }
    }

    private fun scrollWheel(label:String,vertical:Float,meta:Int=0){
        val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
        val rect=node(label).fetchSemanticsNode().boundsInWindow
        val shift=rule.runOnIdle{
            val decor=rule.activity.window.decorView;val display=IntArray(2);val window=IntArray(2)
            decor.getLocationOnScreen(display);decor.getLocationInWindow(window)
            Offset((display[0]-window[0]).toFloat(),(display[1]-window[1]).toFloat())
        }
        val physicalCenter=rect.center+shift
        val properties=MotionEvent.PointerProperties().apply{id=0;toolType=MotionEvent.TOOL_TYPE_MOUSE}
        val coordinates=MotionEvent.PointerCoords().apply{
            x=physicalCenter.x;y=physicalCenter.y;setAxisValue(MotionEvent.AXIS_VSCROLL,vertical)
        }
        // A normal mouse first moves over its target; inject hover and the
        // actual scroll separately instead of relying on a stale hover location.
        for(action in listOf(MotionEvent.ACTION_HOVER_MOVE,MotionEvent.ACTION_SCROLL)){
            coordinates.setAxisValue(MotionEvent.AXIS_VSCROLL,if(action==MotionEvent.ACTION_SCROLL)vertical else 0f)
            val now=SystemClock.uptimeMillis()
            val event=MotionEvent.obtain(now,now,action,1,arrayOf(properties),arrayOf(coordinates),
                meta,0,1f,1f,0,0,InputDevice.SOURCE_MOUSE,0)
            try{assertTrue("Android rejected mouse event $action",automation.injectInputEvent(event,true))}
            finally{event.recycle()}
        }
    }

    @Test fun remoteAndKeyboardCanFocusAndActivateActualWorkspaceControls(){
        enter();resize(Profile("TV logical workspace",960,540))
        val original=MidiCodec.write(changed.get())
        fun focus(label:String){
            val target=node(label).assertIsDisplayed()
            target.performSemanticsAction(SemanticsActions.RequestFocus){assertTrue(it())}
            target.assertIsFocused()
        }
        // Use real Android DPAD_CENTER rather than SemanticsActions.OnClick.
        focus("Open settings drawer")
        dpad(KeyEvent.KEYCODE_DPAD_CENTER);await("Channel settings panel")
        focus("Close settings drawer")
        dpad(KeyEvent.KEYCODE_DPAD_CENTER)
        node("Channel settings panel").assertDoesNotExist()
        val a=node("MIDI arrangement.")
        val ruler=rule.onNodeWithContentDescription("Timeline ruler.",substring=true)
        val marker=ruler.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription]
        focus("MIDI arrangement.")
        val before=a.fetchSemanticsNode().config[EditorViewportKey]
        dpad(KeyEvent.KEYCODE_DPAD_RIGHT,KeyEvent.META_CTRL_ON)
        rule.waitUntil(10_000){a.fetchSemanticsNode().config[EditorViewportKey].left>before.left}
        assertEquals(marker,ruler.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription])
        dpad(KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.META_CTRL_ON)
        dpad(KeyEvent.KEYCODE_DPAD_CENTER);await("Piano roll.")
        val roll=node("Piano roll.")
        focus("Piano roll.")
        val beforeZoom=roll.fetchSemanticsNode().config[EditorViewportKey]
        dpad(KeyEvent.KEYCODE_DPAD_UP,KeyEvent.META_CTRL_ON)
        rule.waitUntil(10_000){roll.fetchSemanticsNode().config[EditorViewportKey].span<beforeZoom.span}
        val afterKey=roll.fetchSemanticsNode().config[EditorViewportKey]
        scrollWheel("Piano roll.",-1f,KeyEvent.META_CTRL_ON)
        rule.waitUntil(10_000){roll.fetchSemanticsNode().config[EditorViewportKey].span!=afterKey.span}
        assertEquals(beforeZoom.offset,roll.fetchSemanticsNode().config[EditorViewportKey].offset)
        assertArrayEquals(original,MidiCodec.write(changed.get()))
        focus("Swipe up to show velocity lane")
        dpad(KeyEvent.KEYCODE_DPAD_CENTER);await("Velocity lane.")
        node("Velocity lane.").assertIsDisplayed()
        focus("Back to arrangement")
        // Bare D-pad arrows must use normal spatial focus navigation instead of
        // being consumed as piano-roll movement. Traverse to a neighbouring
        // transport action using only a real DPAD event, then return via Back.
        dpad(KeyEvent.KEYCODE_DPAD_RIGHT)
        rule.waitUntil(10_000){
            listOf("Hide transport","Swipe down to close piano roll","Play project").any{label->
                rule.onAllNodes(hasContentDescription(label) and isFocused()).fetchSemanticsNodes().isNotEmpty()
            }
        }
        node("Back to arrangement").assertIsNotFocused()
        dpad(KeyEvent.KEYCODE_DPAD_LEFT)
        node("Back to arrangement").assertIsFocused()
        dpad(KeyEvent.KEYCODE_DPAD_CENTER);await("MIDI arrangement.")
        assertArrayEquals(original,MidiCodec.write(changed.get()))
    }
}

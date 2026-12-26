package game.papiano.midieditor

import android.os.Build
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import game.papiano.midieditor.editor.EditorViewportKey
import game.papiano.midieditor.midi.MidiCodec
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Targeted real Activity smoke. The CI runner may configure wm size/density
 * before starting this class. No display override or framebuffer capture is
 * done in instrumentation; the runner restores its own emulator configuration. */
@RunWith(AndroidJUnit4::class)
class ResponsiveDisplaySmoke {
    @get:Rule val rule=createAndroidComposeRule<MainActivity>()

    private fun n(label:String)=rule.onNodeWithContentDescription(label,substring=label.endsWith("."))
    private fun await(label:String){
        rule.waitUntil(15_000){rule.onAllNodesWithContentDescription(label,substring=label.endsWith(".")).fetchSemanticsNodes().isNotEmpty()}
    }
    private fun bounds(label:String)=n(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
    private fun disjoint(a:Rect,b:Rect)=minOf(a.right,b.right)-maxOf(a.left,b.left)<=2 ||
        minOf(a.bottom,b.bottom)-maxOf(a.top,b.top)<=2

    @Test fun homeNewProjectEditorControlsAndReopenAtActualDisplayConfiguration(){
        val args=InstrumentationRegistry.getArguments()
        val label=args.getString("minidawDisplayProfile")?:"runner-default"
        val expectedWidth=args.getString("minidawDisplayWidth")?.toIntOrNull()
        val expectedHeight=args.getString("minidawDisplayHeight")?.toIntOrNull()
        val expectedDensity=args.getString("minidawDisplayDensity")?.toIntOrNull()
        val name="Display smoke "+label+" "+System.nanoTime().toString().takeLast(8)
        val model=rule.runOnIdle{ViewModelProvider(rule.activity)[AppModel::class.java]}
        fun actualWindowReady():Boolean=rule.runOnIdle{
            val decor=rule.activity.window.decorView
            val insets=ViewCompat.getRootWindowInsets(decor)
            decor.hasWindowFocus()&&insets!=null&&!insets.isVisible(WindowInsetsCompat.Type.ime())
        }
        fun waitHome(){
            await("New project")
            rule.waitUntil(15_000){
                rule.runOnIdle{!model.busy&&model.current==null}&&actualWindowReady() &&
                    rule.onAllNodes(hasContentDescription("New project") and isEnabled()).fetchSemanticsNodes().size==1
            }
        }
        fun workspace(){
            await("MIDI arrangement.")
            rule.waitUntil(15_000){
                rule.runOnIdle{!model.busy&&model.current!=null}&&actualWindowReady() &&
                    rule.onAllNodes(hasContentDescription("Play project") and isEnabled()).fetchSemanticsNodes().size==1
            }
            n("Back to projects").assertIsDisplayed().assertHasClickAction().assertIsEnabled()
            for(action in listOf("Play project","Live record MIDI","Editing tools","Project menu")){
                n(action).assertIsDisplayed().assertHasClickAction().assertIsEnabled()
            }
        }
        fun measure(phase:String){
            rule.runOnIdle{
                val a=rule.activity
                val d=a.window.decorView
                val c=a.resources.configuration
                val metrics=if(Build.VERSION.SDK_INT>=30)a.windowManager.currentWindowMetrics.bounds else android.graphics.Rect(0,0,d.width,d.height)
                android.util.Log.i("MiniDawResponsiveDisplay","$label $phase bounds=${metrics.width()}x${metrics.height()} decor=${d.width}x${d.height} densityDpi=${c.densityDpi} dp=${c.screenWidthDp}x${c.screenHeightDp} smallest=${c.smallestScreenWidthDp} orientation=${c.orientation}")
                assertTrue("Activity had no actual rendered window",d.width>0&&d.height>0)
                if(expectedWidth!=null&&expectedHeight!=null){
                    val expected=listOf(expectedWidth,expectedHeight)
                    val actual=listOf(metrics.width(),metrics.height())
                    assertEquals("Wrong actual orientation at $phase for $label: $actual / $expected",
                        expectedWidth>expectedHeight,metrics.width()>metrics.height())
                    if(expectedWidth>expectedHeight)assertEquals(android.content.res.Configuration.ORIENTATION_LANDSCAPE,c.orientation)
                    // Fullscreen app bounds can differ from wm dimensions by system bars;
                    // do not silently pass unchanged phone or portrait at requested UHD.
                    for(i in 0..1)assertTrue("Expected display $expected, actual window $actual",
                        kotlin.math.abs(expected[i]-actual[i])<=maxOf(96,expected[i]/20))
                }
                if(expectedDensity!=null)assertEquals(expectedDensity,c.densityDpi)
            }
        }
        var ownedId:String?=null
        try{
            waitHome();measure("home")
            val new=n("New project").assertHasClickAction().assertIsDisplayed().assertIsEnabled().fetchSemanticsNode().boundsInRoot
            val import=rule.onNodeWithText("Import MIDI").assertIsDisplayed().assertHasClickAction().assertIsEnabled().fetchSemanticsNode().boundsInRoot
            val title=rule.onNodeWithText("Projects",useUnmergedTree=true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("Title, New and Import overlap",disjoint(new,title)&&disjoint(new,import))
            n("New project").performClick()
            val nameField=rule.onNode(hasSetTextAction()).assertIsDisplayed()
            nameField.performTextClearance();nameField.performTextInput(name)
            rule.onNodeWithText("Create").assertIsDisplayed().assertIsEnabled().performClick()
            workspace();measure("arrangement")
            ownedId=rule.runOnIdle{checkNotNull(model.current).id}
            val addClip=hasContentDescription("Add clip to Piano") and isEnabled() and hasClickAction()
            rule.waitUntil(15_000){
                rule.onAllNodes(addClip).fetchSemanticsNodes().let{nodes->
                    nodes.size==1&&nodes.single().boundsInRoot.width>1f&&nodes.single().boundsInRoot.height>1f
                }&&actualWindowReady()
            }
            rule.onNode(addClip).assertIsDisplayed().assertIsEnabled().performClick()
            // A persisted snapshot is not proof that the newly placed editor
            // and usable physical viewport have caught up with the transaction.
            rule.waitUntil(15_000){rule.runOnIdle{model.editorSnapshot()?.let{p->p.clipsForTrack(p.tracks.first().id).size==1}==true}}
            var samples=0
            var previous:Pair<Rect,Rect>?=null
            rule.waitUntil(10_000){
                val rail=rule.onAllNodes(hasContentDescription("Track 1: Piano") and isEnabled()).fetchSemanticsNodes().singleOrNull()
                val arr=rule.onAllNodesWithContentDescription("MIDI arrangement.",substring=true).fetchSemanticsNodes().singleOrNull()
                val next=if(rail!=null&&arr!=null)rail.boundsInRoot to arr.boundsInRoot else null
                samples=if(next!=null&&next==previous&&actualWindowReady()&&next.first.width>2&&next.second.width>2)samples+1 else 0
                previous=next
                samples>=2
            }
            val initial=rule.runOnIdle{checkNotNull(model.editorSnapshot())}
            val baseline=MidiCodec.write(initial)
            val arrangement=n("MIDI arrangement.");val v=arrangement.fetchSemanticsNode().config[EditorViewportKey]
            val y=bounds("Track 1: Piano").center.y-arrangement.fetchSemanticsNode().boundsInRoot.top
            arrangement.performTouchInput{doubleClick(Offset(((960L-v.left)/v.span*width).toFloat(),y))}
            await("Piano roll.");measure("piano-roll")
            val roll=bounds("Piano roll.")
            val play=bounds("Play project")
            assertTrue("Transport overlaps piano roll",disjoint(roll,play))
            n("Open settings drawer").performClick();await("Channel settings panel")
            val inspector=bounds("Channel settings panel")
            assertTrue("Inspector overlaps the active grid in wide/default editor",disjoint(bounds("Piano roll."),inspector))
            n("Close settings drawer").performClick()
            n("Swipe up to show velocity lane").performClick();await("Velocity lane.")
            assertTrue("Velocity editor overlaps piano roll",disjoint(bounds("Piano roll."),bounds("Velocity lane.")))
            n("Back to arrangement").assertIsDisplayed().assertIsEnabled().performClick();workspace()
            n("Back to projects").assertIsDisplayed().assertIsEnabled().performClick();waitHome()
            rule.onNodeWithText(name).assertIsDisplayed().assertIsEnabled().performClick()
            workspace();measure("reopened")
            val after=rule.runOnIdle{checkNotNull(model.editorSnapshot())}
            assertArrayEquals("Navigation/layout must not alter the MIDI",baseline,MidiCodec.write(after))
            assertEquals("Manual clip survives project reopen",initial.clipLayout,after.clipLayout)
        }finally{
            val id=ownedId?:rule.runOnIdle{model.projects.firstOrNull{it.name==name}?.id}
            if(id!=null){
                rule.runOnIdle{if(model.current?.id==id)model.home()}
                rule.waitUntil(10_000){rule.runOnIdle{!model.busy&&model.current==null}}
                rule.runOnIdle{model.delete(id)}
                rule.waitUntil(10_000){rule.runOnIdle{!model.busy&&model.projects.none{it.id==id}}}
            }
        }
    }
}

package game.papiano.midieditor

import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Actual Home/route composables in fitted logical windows, preserving one route
 * and one project list; the separate real Activity test measures OS display. */
class ResponsiveHomeLayoutTest {
    @get:Rule val rule=createComposeRule()
    private data class Window(val w:Int,val h:Int,val sizeClass:Int=Configuration.UI_MODE_TYPE_NORMAL,val smallest:Int=320,val scale:Float=1f,val multi:Boolean=false)

    @Test fun flexibleRouteMountsOnPre36TabletTelevisionDeskAndSplitWindow(){
        val initial=Window(1000,750,smallest=750)
        val window=mutableStateOf(initial)
        var mounts=0;var disposals=0
        rule.setContent{
            BoxWithConstraints(Modifier.fillMaxSize(),contentAlignment=Alignment.Center){
                val p=window.value
                val d=LocalDensity.current
                val scale=with(d){minOf(maxWidth.toPx()/p.w,maxHeight.toPx()/p.h)}
                val config=Configuration(LocalConfiguration.current).apply{
                    screenWidthDp=p.w;screenHeightDp=p.h;smallestScreenWidthDp=p.smallest
                    orientation=if(p.w>p.h)Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
                    uiMode=(uiMode and Configuration.UI_MODE_TYPE_MASK.inv()) or p.sizeClass
                }
                if(scale>0f&&scale.isFinite())CompositionLocalProvider(LocalDensity provides Density(scale,p.scale),LocalConfiguration provides config){
                    Box(Modifier.size(p.w.dp,p.h.dp)){
                        ProjectRouteSurface(false,{p.multi},{}) {
                            DisposableEffect(Unit){mounts++;onDispose{disposals++}}
                            androidx.compose.material3.Text("Responsive projects route")
                        }
                    }
                }
            }
        }
        rule.onNodeWithText("Responsive projects route").assertIsDisplayed()
        for(p in listOf(
            Window(720,960,smallest=720),Window(960,540,Configuration.UI_MODE_TYPE_TELEVISION,540),
            Window(980,540,Configuration.UI_MODE_TYPE_DESK,540),Window(430,380,multi=true),initial
        )){
            rule.runOnIdle{window.value=p}
            rule.onNodeWithText("Responsive projects route").assertIsDisplayed()
            rule.onNodeWithText("Use current window").assertDoesNotExist()
        }
        rule.runOnIdle{assertEquals(1,mounts);assertEquals(0,disposals)}
        // Policy itself must admit each independently, not just once-mounted content.
        for(p in listOf(initial,Window(960,540,Configuration.UI_MODE_TYPE_TELEVISION,540),
            Window(980,540,Configuration.UI_MODE_TYPE_DESK,540),Window(430,380,multi=true))){
            val c=Configuration().apply{
                screenWidthDp=p.w;screenHeightDp=p.h;smallestScreenWidthDp=p.smallest
                uiMode=p.sizeClass
            }
            assertTrue("Flexible policy rejected $p",flexibleProjectRoute(c,p.multi))
        }
        assertFalse(flexibleProjectRoute(Configuration().apply{
            screenWidthDp=412;screenHeightDp=780;smallestScreenWidthDp=412;uiMode=Configuration.UI_MODE_TYPE_NORMAL
        },false))
    }

    @Test fun homeHeaderImportAndNewStayAccessibleWithLongProjectNamesAcrossProfiles(){
        val windows=listOf(Window(360,640,scale=1.7f),Window(412,660,scale=1.3f),Window(520,300,scale=1.2f,multi=true),
            Window(1024,768,smallest=768),Window(768,1024,smallest=768),
            Window(1280,720,Configuration.UI_MODE_TYPE_TELEVISION,720),Window(1920,1080,Configuration.UI_MODE_TYPE_DESK,1080))
        val window=mutableStateOf(windows.first())
        var pxPerDp=1f;var imported=0;val created=mutableListOf<String>()
        rule.setContent{
            BoxWithConstraints(Modifier.fillMaxSize(),contentAlignment=Alignment.Center){
                val p=window.value
                val d=LocalDensity.current
                val scale=with(d){minOf(maxWidth.toPx()/p.w,maxHeight.toPx()/p.h)}
                if(scale>0f&&scale.isFinite()){
                    SideEffect{pxPerDp=scale}
                    CompositionLocalProvider(LocalDensity provides Density(scale,p.scale)){
                        Box(Modifier.size(p.w.dp,p.h.dp).testTag("responsive-home-stage")){
                            MaterialTheme(colorScheme=darkColorScheme(primary=Color.White)){
                                ProjectHome(listOf(ProjectInfo("one","Long named project for tablet and phone readability",0L)),false,
                                    onCreate={created.add(it)},onImport={imported++},onOpen={},onRename={_,_->},onDelete={})
                            }
                        }
                    }
                }
            }
        }
        for(p in windows){
            rule.runOnIdle{window.value=p}
            val stage=rule.onNodeWithTag("responsive-home-stage").fetchSemanticsNode().boundsInRoot
            assertEquals(p.w.toFloat(),stage.width/pxPerDp,3f)
            val new=rule.onNodeWithContentDescription("New project").assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            val title=rule.onNodeWithText("Projects",useUnmergedTree=true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val button=new.fetchSemanticsNode().boundsInRoot
            val import=rule.onNodeWithText("Import MIDI").assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            val importBounds=import.fetchSemanticsNode().boundsInRoot
            assertTrue("Header overlap $p",title.right<=button.left+2 && button.bottom<=importBounds.top+2)
            assertTrue("New button lost minimum target $p",button.width>=48*pxPerDp-2&&button.height>=48*pxPerDp-2)
            assertTrue("Wide home content exceeds readable max width $p",importBounds.width<=960*pxPerDp+2)
            new.performClick()
            rule.onNodeWithText("New project").assertIsDisplayed()
            rule.onNodeWithText("Cancel").assertIsDisplayed().performClick()
            import.performClick()
        }
        rule.runOnIdle{
            assertTrue("Cancel must not create a project",created.isEmpty())
            assertEquals("Each import launcher activated once",windows.size,imported)
        }
    }
}

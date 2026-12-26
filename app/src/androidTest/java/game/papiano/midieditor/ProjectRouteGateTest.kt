package game.papiano.midieditor

import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Deterministic wrong-order config/measurement and ignored rotation; production rule also
 * captures the first physical frame on the real Activity including recreation. */
class ProjectRouteGateTest {
    @get:Rule val rule=createComposeRule()

    @Test fun configurationAndDimensionsMustBothArriveAndOnceMountedTransientResizeKeepsContent(){
        var horizontal by mutableStateOf(false)
        var landscape by mutableStateOf(false)
        var keyboardShort by mutableStateOf(false)
        var mounts=0;var disposals=0
        fun notMounted(phase:String){
            try{rule.onNodeWithText("Live editor marker").assertDoesNotExist()}
            catch(t:AssertionError){
                val f=rule.onAllNodes(SemanticsMatcher.keyIsDefined(RouteFirstFrameKey),useUnmergedTree=true)
                    .fetchSemanticsNodes().map{it.config[RouteFirstFrameKey]}
                throw AssertionError("Mounted during $phase; observed first placed frame=$f, mounts=$mounts",t)
            }
        }
        rule.setContent{
            val real=LocalConfiguration.current
            val config=Configuration(real).apply{orientation=if(landscape)Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT;screenWidthDp=if(landscape)220 else 110;smallestScreenWidthDp=320}
            CompositionLocalProvider(LocalConfiguration provides config){
                Box(Modifier.size(if(horizontal)220.dp else 110.dp,if(horizontal)110.dp else if(keyboardShort)78.dp else 220.dp)){
                    ProjectRouteSurface(true,{false},{}) {
                        DisposableEffect(Unit){mounts++;onDispose{disposals++}}
                        Text("Live editor marker")
                    }
                }
            }
        }
        notMounted("portrait")
        rule.runOnIdle{horizontal=true} // physical window arrives first, config is still portrait
        notMounted("landscape measurement / portrait configuration")
        // Swap both at once: transient previous geometry must not admit the editor.
        rule.runOnIdle{horizontal=false;landscape=true}
        notMounted("landscape configuration / portrait measurement")
        rule.runOnIdle{keyboardShort=true} // stale portrait width, now w>h due to the IME
        notMounted("IME-shortened portrait width")
        rule.runOnIdle{horizontal=true}
        rule.onNodeWithText("Live editor marker").assertIsDisplayed()
        rule.runOnIdle{horizontal=false;landscape=false}
        rule.onNodeWithText("Live editor marker").assertIsDisplayed()
        rule.runOnIdle{assertEquals(1,mounts);assertEquals(0,disposals)}
    }
    @Test fun splitWindowUsesItsActualSizeWithoutWaitingForAnOrientationAndroidMayIgnore(){
        rule.setContent{
            val config=Configuration(LocalConfiguration.current).apply{orientation=Configuration.ORIENTATION_PORTRAIT;smallestScreenWidthDp=320}
            CompositionLocalProvider(LocalConfiguration provides config){
                Box(Modifier.size(160.dp,240.dp)){
                    ProjectRouteSurface(true,{true},{}){Text("Split window workspace")}
                }
            }
        }
        rule.onNodeWithText("Split window workspace").assertIsDisplayed()
        rule.onNodeWithText("Use current window").assertDoesNotExist()
    }
    @Test fun ignoredRotationOffersExplicitContinueWithoutOpeningEditorAutomatically(){
        var cancelled=0
        rule.setContent{
            val config=Configuration(LocalConfiguration.current).apply{orientation=Configuration.ORIENTATION_PORTRAIT;smallestScreenWidthDp=320}
            CompositionLocalProvider(LocalConfiguration provides config){
                Box(Modifier.size(220.dp,320.dp)){
                    ProjectRouteSurface(true,{false},{cancelled++}){Text("Adaptive workspace")}
                }
            }
        }
        rule.waitUntil(6000){rule.onAllNodesWithText("Use current window").fetchSemanticsNodes().isNotEmpty()}
        rule.onNodeWithText("Adaptive workspace").assertDoesNotExist()
        rule.onNodeWithText("Cancel opening").assertIsDisplayed().performClick()
        rule.runOnIdle{assertEquals(1,cancelled)}
        rule.onNodeWithText("Use current window").assertIsDisplayed().performClick()
        rule.onNodeWithText("Adaptive workspace").assertIsDisplayed()
    }
}

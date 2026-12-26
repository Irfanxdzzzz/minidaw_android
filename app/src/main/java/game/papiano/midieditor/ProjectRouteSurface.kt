package game.papiano.midieditor

import android.content.res.Configuration
import android.os.Build
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import game.papiano.midieditor.editor.DawAction
import game.papiano.midieditor.editor.DawActionKind
import kotlinx.coroutines.delay

internal data class RouteFirstFrame(val size:IntSize,val orientation:Int,val editor:Boolean)
internal val RouteFirstFrameKey=SemanticsPropertyKey<RouteFirstFrame>("First project route frame")

/** Android can deliver the new Configuration and new window constraints on different frames.
 * Decide once per route; a keyboard, resized window or picker must not tear down a live take. */
@Composable
internal fun ProjectRouteSurface(editor:Boolean,inMultiWindow:()->Boolean,onCancel:()->Unit,content:@Composable ()->Unit){
    val configuration=LocalConfiguration.current
    val requested=if(editor)Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
    var admitted by remember{mutableStateOf(false)}
    var allowChoice by remember{mutableStateOf(false)}
    var keepCurrent by remember{mutableStateOf(false)}
    var first by remember{mutableStateOf<RouteFirstFrame?>(null)}
    val flexible=inMultiWindow() || (Build.VERSION.SDK_INT>=36 && configuration.smallestScreenWidthDp>=600)
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)){
        val measured=constraints.maxWidth>0 && constraints.maxHeight>0 && constraints.hasBoundedWidth && constraints.hasBoundedHeight
        // An old portrait body shortened by a keyboard can already look horizontal.
        // Check its width against the new configuration as well, allowing side insets
        // and dp rounding rather than treating an IME-shrunken height as rotation.
        val expectedWidth=configuration.screenWidthDp
        val widthAgrees=expectedWidth<=0 || kotlin.math.abs(maxWidth.value-expectedWidth)<=maxOf(24f,expectedWidth*.10f)
        val matches=configuration.orientation==requested && widthAgrees && (if(editor)constraints.maxWidth>constraints.maxHeight else constraints.maxHeight>constraints.maxWidth)
        if(admitted || measured && (matches || flexible || keepCurrent)){
            SideEffect{if(!admitted)admitted=true}
            Box(Modifier.fillMaxSize().onSizeChanged{size->
                if(first==null && size.width>0 && size.height>0)first=RouteFirstFrame(size,configuration.orientation,editor)
            }.semantics{first?.let{this[RouteFirstFrameKey]=it}}){content()}
        }else{
            // Rotation may be ignored even on a phone (OEM settings, desktop mode). Never
            // mount the wrong phone layout on a timer: offer the real current window instead.
            LaunchedEffect(Unit){delay(1800L);allowChoice=true}
            Column(Modifier.align(Alignment.Center).verticalScroll(rememberScrollState()).padding(16.dp),horizontalAlignment=Alignment.CenterHorizontally){
                Text(if(editor)"Opening workspace…" else "Opening projects…",color=Color.White,
                    modifier=Modifier.semantics{liveRegion=LiveRegionMode.Polite})
                if(allowChoice){
                    Spacer(Modifier.height(8.dp))
                    DawAction("Use current window",{keepCurrent=true},kind=DawActionKind.PRIMARY)
                    if(editor)DawAction("Cancel opening",onCancel)
                }
            }
        }
    }
}

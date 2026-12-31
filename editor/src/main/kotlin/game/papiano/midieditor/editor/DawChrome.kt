package game.papiano.midieditor.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/** Shared, deliberately neutral app-owned chrome; MIDI track colors stay independent. */
object DawChrome {
    val Background=Color(0xFF000000)
    val Panel=Color(0xFF141414)
    val Field=Color(0xFF1C1C1C)
    val Selected=Color(0xFF242424)
    val Line=Color(0xFF333333)
    val Border=Color(0xFF494949)
    val Ink=Color(0xFFF4F4F4)
    val Muted=Color(0xFFACACAC)
    val Disabled=Color(0xFF747474)
    val Danger=Color(0xFFFFA4A9)
    val DangerPanel=Color(0xFF382024)
    // A single matte popup edge; no lit rim, bevel or tonal elevation.
    val PopupFill=Color(0xFF191B1D)
    val PopupEdge=Color(0xFF474A4D)
    val PopupPrimary=Color(0xFFFFFFFF)
    val FieldOutline=Color(0xFF777C80)
    val PanelShape=RoundedCornerShape(10.dp)
    val ActionShape=RoundedCornerShape(6.dp)
    val ChipShape=RoundedCornerShape(50)
}

/** Tabler 24px actions. Two high-contrast Lucide edge chevrons remain separate.
 * Both upstream license notices and source hashes ship in assets/licenses. */
enum class DawGlyph(internal val resource:Int){
    CHEVRON_LEFT(R.drawable.mdw_ic_chevron_left),
    CHEVRON_RIGHT(R.drawable.mdw_ic_chevron_right),
    CHEVRON_UP(R.drawable.mdw_ic_chevron_up),
    CLOSE(R.drawable.mdw_ic_x),
    MORE(R.drawable.mdw_ic_ellipsis),
    MORE_VERTICAL(R.drawable.mdw_ic_ellipsis_vertical),
    SLIDERS(R.drawable.mdw_ic_sliders_vertical),
    PLUS(R.drawable.mdw_ic_plus),
    DOWNLOAD(R.drawable.mdw_ic_download),
    FILE_MUSIC(R.drawable.mdw_ic_file_music),
    FILE_IMPORT(R.drawable.mdw_ic_file_import),
    METRONOME(R.drawable.mdw_ic_metronome),
    ZOOM_IN(R.drawable.mdw_ic_zoom_in),
    ZOOM_OUT(R.drawable.mdw_ic_zoom_out),
    CLIPBOARD(R.drawable.mdw_ic_clipboard),
    PIANO(R.drawable.mdw_ic_piano),
    RECORD(R.drawable.mdw_ic_circle),
    PLAY(R.drawable.mdw_ic_play),
    PAUSE(R.drawable.mdw_ic_pause),
    STOP(R.drawable.mdw_ic_square),
    UNDO(R.drawable.mdw_ic_undo_edit),
    REDO(R.drawable.mdw_ic_redo_edit),
    CHECK(R.drawable.mdw_ic_check),
    PENCIL(R.drawable.mdw_ic_pencil),
    TRASH(R.drawable.mdw_ic_trash),
    VOLUME(R.drawable.mdw_ic_volume_2),
    SEARCH(R.drawable.mdw_ic_search),
    COPY(R.drawable.mdw_ic_copy),
    SCISSORS(R.drawable.mdw_ic_scissors),
    AUDIO_LINES(R.drawable.mdw_ic_audio_lines)
}

@Composable
fun DawIcon(glyph:DawGlyph,modifier:Modifier=Modifier.size(20.dp),tint:Color=DawChrome.Ink){
    Icon(painterResource(glyph.resource),contentDescription=null,modifier=modifier,tint=tint)
}

@Composable
internal fun DawEdgeChevron(expanded:Boolean,modifier:Modifier=Modifier){
    Image(painterResource(if(expanded)R.drawable.mdw_ic_chevron_right_edge else R.drawable.mdw_ic_chevron_left_edge),
        contentDescription=null,modifier=modifier)
}

/** One solid surface for app-owned overlays; never lift it using a cast shadow. */
@Composable
internal fun DawPopupSurface(modifier:Modifier,content:@Composable ()->Unit){
    Surface(modifier=modifier,shape=DawChrome.PanelShape,color=DawChrome.PopupFill,
        contentColor=DawChrome.Ink,tonalElevation=0.dp,shadowElevation=0.dp,
        border=androidx.compose.foundation.BorderStroke(1.dp,DawChrome.PopupEdge),content=content)
}

/** A fixed optical column keeps labels aligned; the complete row is the button. */
@Composable
fun DawMenuRow(label:String,onClick:()->Unit,glyph:DawGlyph?=null,detail:String?=null,
               enabled:Boolean=true,dangerous:Boolean=false,reserveIcon:Boolean=true){
    val ink=when { !enabled->DawChrome.Disabled; dangerous->DawChrome.Danger; else->DawChrome.Ink }
    Row(Modifier.fillMaxWidth().heightIn(min=48.dp).dawFocusOutline()
        .clickable(enabled=enabled,role=Role.Button,onClick=onClick)
        .padding(horizontal=16.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(12.dp)){
        if(reserveIcon||glyph!=null)Box(Modifier.size(20.dp),contentAlignment=Alignment.Center){
            if(glyph!=null)DawIcon(glyph,Modifier.size(20.dp),ink)
        }
        Column(Modifier.weight(1f)){
            Text(label,color=ink,fontSize=14.sp,fontWeight=FontWeight.Medium)
            if(detail!=null)Text(detail,color=if(enabled)DawChrome.Muted else DawChrome.Disabled,fontSize=12.sp)
        }
    }
}

enum class DawActionKind { PRIMARY, QUIET, DANGER }

/** The visual button and its real interaction bounds are the same; no duplicate icon semantics. */
@Composable
fun DawAction(text:String,onClick:()->Unit,modifier:Modifier=Modifier,enabled:Boolean=true,
              kind:DawActionKind=DawActionKind.QUIET,description:String?=null,icon:DawGlyph?=null){
    val fill=when{
        !enabled->DawChrome.Field
        kind==DawActionKind.PRIMARY->DawChrome.PopupPrimary
        kind==DawActionKind.DANGER->DawChrome.DangerPanel
        else->Color.Transparent
    }
    val ink=when{
        !enabled->DawChrome.Disabled
        kind==DawActionKind.PRIMARY->DawChrome.Background
        kind==DawActionKind.DANGER->DawChrome.Danger
        else->DawChrome.Ink
    }
    val shape=DawChrome.ActionShape
    Row(modifier.heightIn(min=48.dp).widthIn(min=48.dp)
        .clip(shape).background(fill)
        .then(if(description!=null)Modifier.semantics{contentDescription=description}else Modifier)
        .dawFocusOutline().clickable(enabled=enabled,role=Role.Button,onClick=onClick)
        .padding(horizontal=12.dp,vertical=9.dp),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.Center){
        if(icon!=null){
            DawIcon(icon,Modifier.size(18.dp),ink)
            Spacer(Modifier.width(6.dp))
        }
        Text(text,fontSize=14.sp,fontWeight=FontWeight.SemiBold,color=ink,maxLines=2,overflow=TextOverflow.Ellipsis)
    }
}

/** Keep native text/IME/selection/accessibility mechanics. Only the app field appearance changes. */
@Composable
fun DawTextField(value:String,onValueChange:(String)->Unit,label:String,modifier:Modifier=Modifier,
                 keyboardOptions:KeyboardOptions=KeyboardOptions.Default,isError:Boolean=false,leadingGlyph:DawGlyph?=null){
    OutlinedTextField(value=value,onValueChange=onValueChange,modifier=modifier,shape=DawChrome.ActionShape,
        label={Text(label,fontSize=12.sp,maxLines=1,overflow=TextOverflow.Ellipsis)},
        leadingIcon=if(leadingGlyph!=null){{DawIcon(leadingGlyph,Modifier.size(18.dp),DawChrome.Muted)}}else null,
        textStyle=MaterialTheme.typography.bodyMedium.copy(fontSize=14.sp),
        singleLine=true,keyboardOptions=keyboardOptions,isError=isError,
        colors=OutlinedTextFieldDefaults.colors(
            focusedTextColor=DawChrome.Ink,unfocusedTextColor=DawChrome.Ink,
            focusedContainerColor=DawChrome.Field,unfocusedContainerColor=DawChrome.Field,
            errorContainerColor=DawChrome.Field,
            focusedBorderColor=DawChrome.Ink,unfocusedBorderColor=DawChrome.FieldOutline,
            focusedLabelColor=DawChrome.Ink,unfocusedLabelColor=DawChrome.Muted,
            errorLabelColor=DawChrome.Danger,errorBorderColor=DawChrome.Danger,
            cursorColor=DawChrome.Ink,errorCursorColor=DawChrome.Danger))
}

/** Standard Dialog owns the window and focus. Its app panel measures current constraints,
 * leaves the platform keyboard/document picker native, and never forces a full-height sheet. */
@Composable
fun DawModal(title:String,onDismiss:()->Unit,confirm:String,enabled:Boolean=true,onConfirm:()->Unit,
             dangerous:Boolean=false,cancelLabel:String="Cancel",showCancel:Boolean=true,content:@Composable ColumnScope.()->Unit){
    Dialog(onDismissRequest=onDismiss,properties=DialogProperties(usePlatformDefaultWidth=false)){
        BoxWithConstraints(Modifier.widthIn(max=480.dp).fillMaxWidth(.94f).padding(vertical=8.dp),
            contentAlignment=Alignment.Center){
            val height=maxHeight.coerceAtMost(540.dp)
            val largeText=LocalDensity.current.fontScale>1.3f
            val stackFooter=showCancel&&maxWidth<(if(largeText)264.dp else 208.dp)
            // Normally keep commands pinned. An IME/short resizable window can
            // leave less space than the header and footer; then the *whole* dialog
            // scrolls so both fields and commands remain reachable.
            val wholeScroll=height<(if(largeText)218.dp else 184.dp)+(if(stackFooter)52.dp else 0.dp)
            val outerScroll=rememberScrollState();val bodyScroll=rememberScrollState()
            DawPopupSurface(Modifier.fillMaxWidth().heightIn(max=height)){
                Column(if(wholeScroll)Modifier.verticalScroll(outerScroll)else Modifier){
                    Text(title,Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=13.dp).semantics{heading()},
                        color=DawChrome.Ink,fontSize=18.sp,fontWeight=FontWeight.SemiBold)
                    Column(Modifier.fillMaxWidth().then(if(wholeScroll)Modifier else Modifier.weight(1f,fill=false).verticalScroll(bodyScroll))
                        .padding(start=16.dp,end=16.dp,top=2.dp,bottom=12.dp),verticalArrangement=Arrangement.spacedBy(8.dp),content=content)
                    HorizontalDivider(color=DawChrome.Line)
                    val kind=if(dangerous)DawActionKind.DANGER else DawActionKind.PRIMARY
                    if(stackFooter){
                        Column(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=10.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
                            DawAction(cancelLabel,onDismiss,Modifier.fillMaxWidth())
                            DawAction(confirm,onConfirm,Modifier.fillMaxWidth(),enabled=enabled,kind=kind)
                        }
                    }else Row(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=10.dp),
                        horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically){
                        if(showCancel)DawAction(cancelLabel,onDismiss,Modifier.weight(1f))
                        DawAction(confirm,onConfirm,Modifier.weight(1f),enabled=enabled,kind=kind)
                    }
                }
            }
        }
    }
}

/** Retain the Material Slider's range semantics, keyboard input and 48dp handling.
 * Custom draw only the neutral, slim ruler and thumb (no default purple track). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DawSlider(value:Float,onValueChange:(Float)->Unit,valueRange:ClosedFloatingPointRange<Float>){
    val rtl=LocalLayoutDirection.current==LayoutDirection.Rtl
    Slider(value=value,onValueChange=onValueChange,valueRange=valueRange,modifier=Modifier.fillMaxWidth(),
        colors=SliderDefaults.colors(thumbColor=DawChrome.Ink,activeTrackColor=DawChrome.Ink,inactiveTrackColor=DawChrome.Border),
        thumb={
            Box(Modifier.size(18.dp).background(DawChrome.Ink,RoundedCornerShape(9.dp)))
        },track={state->
            Canvas(Modifier.fillMaxWidth().height(4.dp)){
                val fraction=((state.value-valueRange.start)/(valueRange.endInclusive-valueRange.start).coerceAtLeast(.001f)).coerceIn(0f,1f)
                val corner=CornerRadius(2.dp.toPx())
                drawRoundRect(DawChrome.Border,cornerRadius=corner)
                val w=size.width*fraction
                if(w>0f)drawRoundRect(DawChrome.Ink,Offset(if(rtl)size.width-w else 0f,0f),Size(w,size.height),corner)
            }
        })
}

/** Selection visuals are drawn once; the parent keeps native selectable/toggleable semantics. */
@Composable
internal fun DawSelectionIndicator(selected:Boolean,modifier:Modifier=Modifier){
    Box(modifier.size(22.dp).background(if(selected)DawChrome.Ink else Color.Transparent,DawChrome.ActionShape)
        .border(1.dp,if(selected)DawChrome.Ink else DawChrome.Border,DawChrome.ActionShape),
        contentAlignment=Alignment.Center){
        if(selected)DawIcon(DawGlyph.CHECK,Modifier.size(16.dp),DawChrome.Background)
    }
}

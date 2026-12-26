package game.papiano.midieditor

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Real portrait dashboard, real document URI and native SF2 validation; only the external
 * Android document chooser result is injected. Activity recreation is not process death. */
class SoundFontSelectionContractTest {
    @get:Rule val rule=createAndroidComposeRule<MainActivity>()
    private val inst get()=InstrumentationRegistry.getInstrumentation()
    private val resolver get()=inst.targetContext.contentResolver

    private fun fixture(name:String,valid:Boolean):Uri {
        val uri=checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply{
            put(MediaStore.MediaColumns.DISPLAY_NAME,name)
            put(MediaStore.MediaColumns.MIME_TYPE,"application/octet-stream")
            put(MediaStore.MediaColumns.IS_PENDING,1)
        }))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { out ->
                if(valid)inst.targetContext.assets.open("soundfonts/TimGM6mb.sf2").use{it.copyTo(out)}
                else out.write(byteArrayOf(0x45,0x23,0x01,0x10))
            }
            resolver.update(uri,ContentValues().apply{put(MediaStore.MediaColumns.IS_PENDING,0)},null,null)
            return uri
        } catch(e:Exception) {
            resolver.delete(uri,null,null);throw e
        }
    }
    private fun name(uri:Uri):String=checkNotNull(resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)).use {
        check(it.moveToFirst());it.getString(0)
    }
    private fun select(uri:Uri) {
        val monitor=inst.addMonitor(
            IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply{addCategory(Intent.CATEGORY_OPENABLE);addDataType("*/*")},
            Instrumentation.ActivityResult(Activity.RESULT_OK,Intent().setData(uri)),true)
        try {
            rule.onNodeWithContentDescription("Project actions").performClick()
            rule.onNodeWithText("SoundFont").assertHasClickAction().performClick()
            rule.waitUntil(10_000){monitor.hits>0}
        } finally { inst.removeMonitor(monitor) }
    }
    private fun restore() {
        rule.onNodeWithContentDescription("Project actions").performClick()
        rule.onNodeWithText("Use included SoundFont").assertHasClickAction().performClick()
    }
    @Test fun returnedSelectionDuringColdBankInitializationIsLoadedAndNotSilentlyDropped() {
        val owner=object:ViewModelStoreOwner{override val viewModelStore=ViewModelStore()}
        val valid=fixture("ColdStart-${System.nanoTime()}.sf2",true)
        val expected=name(valid)
        try {
            val model=rule.runOnIdle {
                val factory=object:ViewModelProvider.Factory{
                    @Suppress("UNCHECKED_CAST")
                    override fun <T:ViewModel> create(modelClass:Class<T>):T =
                        AppModel(inst.targetContext.applicationContext as Application,SavedStateHandle()) as T
                }
                ViewModelProvider(owner,factory)[AppModel::class.java].also {
                    assertTrue("Cold native initialization not finished",it.soundFontLoading)
                    it.pickSoundFont(valid)
                }
            }
            rule.waitUntil(30_000){rule.runOnIdle{!model.soundFontLoading && model.engine.soundFontName==expected}}
            val prefs=inst.targetContext.getSharedPreferences("minidaw-soundfont",0)
            assertEquals(expected,prefs.getString("name",null))
            assertEquals(5969788L,File(File(inst.targetContext.filesDir,"soundfont"),
                checkNotNull(prefs.getString("file",null))).length())
            rule.runOnIdle{assertTrue(model.engine.presetCount>0);model.restoreDefaultSoundFont()}
            rule.waitUntil(30_000){rule.runOnIdle{!model.soundFontLoading && model.engine.soundFontName=="General MIDI"}}
        } finally {rule.runOnIdle{owner.viewModelStore.clear()};resolver.delete(valid,null,null)}
    }
    @Test fun selectedSoundFontUsesRealNameInvalidFileKeepsPreviousAndIncludedBankIsRestorable() {
        val model=rule.runOnIdle{ViewModelProvider(rule.activity)[AppModel::class.java]}
        val valid=fixture("Studio-${System.nanoTime()}.sf2",true)
        val invalid=fixture("Broken-${System.nanoTime()}.sf2",false)
        val visibleName=name(valid)
        val prefs=inst.targetContext.getSharedPreferences("minidaw-soundfont",0)
        try {
            rule.waitUntil(30_000){rule.runOnIdle{!model.soundFontLoading}}
            select(valid)
            rule.waitUntil(30_000){rule.runOnIdle{!model.soundFontLoading && model.engine.soundFontName==visibleName}}
            rule.runOnIdle {
                assertEquals(visibleName,model.soundFontStatus)
                assertFalse("Project browser must not run an idle audio output",model.engine.isReady)
                assertTrue("A real SF2 has presets",model.engine.presetCount>0)
            }
            // Verify durable settings/file pair directly; Activity.recreate alone retains ViewModel.
            val savedFile=checkNotNull(prefs.getString("file",null))
            assertEquals(visibleName,prefs.getString("name",null))
            val privateFile=File(File(inst.targetContext.filesDir,"soundfont"),savedFile)
            assertTrue(privateFile.isFile)
            assertEquals(5969788L,privateFile.length())
            rule.activityRule.scenario.recreate()
            rule.waitUntil(15_000){rule.onAllNodesWithContentDescription("Project actions").fetchSemanticsNodes().isNotEmpty()}
            val recreated=rule.runOnIdle{ViewModelProvider(rule.activity)[AppModel::class.java]}
            rule.runOnIdle{assertEquals(visibleName,recreated.engine.soundFontName)}
            select(invalid)
            rule.waitUntil(30_000){rule.runOnIdle{!recreated.soundFontLoading && recreated.engine.lastError!=null}}
            rule.runOnIdle {
                assertEquals("A rejected bank must retain the previous display name",visibleName,recreated.engine.soundFontName)
                assertEquals("Stopped output is not an unavailable SoundFont",visibleName,recreated.soundFontStatus)
                assertTrue(recreated.engine.presetCount>0)
            }
            assertEquals(savedFile,prefs.getString("file",null))
            assertEquals(visibleName,prefs.getString("name",null))
            restore()
            rule.waitUntil(30_000){rule.runOnIdle{!recreated.soundFontLoading && recreated.engine.soundFontName=="General MIDI"}}
            rule.runOnIdle{assertTrue(recreated.engine.presetCount>0)}
            assertEquals("builtin",prefs.getString("file",null))
            assertFalse(privateFile.exists())
            // The selected document belongs to the caller, and restoring defaults must not remove it.
            assertEquals(visibleName,name(valid))
        } finally {
            resolver.delete(valid,null,null);resolver.delete(invalid,null,null)
            // Avoid contaminating other instrumentation cases with the custom fixture.
            val current=rule.runOnIdle{ViewModelProvider(rule.activity)[AppModel::class.java]}
            if(rule.runOnIdle{current.engine.soundFontName!="General MIDI" && !current.soundFontLoading}) {
                rule.runOnIdle{current.restoreDefaultSoundFont()}
                rule.waitUntil(30_000){rule.runOnIdle{!current.soundFontLoading}}
            }
        }
    }
}

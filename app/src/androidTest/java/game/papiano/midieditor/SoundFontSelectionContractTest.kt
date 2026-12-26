package game.papiano.midieditor

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Bundled GM is the only supported app bank. Test legacy private selections
 * on actual native initialization without deleting any previously stored bank. */
class SoundFontSelectionContractTest {
    @get:Rule val rule=createAndroidComposeRule<MainActivity>()
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private val prefs get()=context.getSharedPreferences("minidaw-soundfont",0)
    private fun digest(file:File):ByteArray {
        val md=MessageDigest.getInstance("SHA-256")
        file.inputStream().use{input->
            val buffer=ByteArray(64*1024)
            while(true){
                val n=input.read(buffer)
                if(n<0)break
                if(n>0)md.update(buffer,0,n)
            }
        }
        return md.digest()
    }
    private fun assertGm(model:AppModel) {
        rule.waitUntil(30_000){rule.runOnIdle{!model.soundFontLoading}}
        rule.runOnIdle {
            assertEquals("General MIDI",model.engine.soundFontName)
            assertEquals("General MIDI",model.soundFontStatus)
            assertTrue("Bundled actual GM presets must be native-loaded",model.engine.presetCount>=128)
            assertTrue("Acoustic Grand Piano preset missing",model.engine.hasPreset(0,0))
            assertTrue("Viola preset missing",model.engine.hasPreset(0,41))
            assertFalse("Project browser must not run idle audio output",model.engine.isReady)
        }
    }
    private fun withLegacySelection(explicit:Boolean) {
        // Finish the Activity's own cold startup before installing the migration
        // fixture; its asynchronous initialization must not overwrite our seed.
        val home=rule.runOnIdle{ViewModelProvider(rule.activity)[AppModel::class.java]}
        assertGm(home)
        rule.onNodeWithContentDescription("New project").assertIsDisplayed().assertHasClickAction()
        rule.onNodeWithText("Import MIDI").assertIsDisplayed().assertHasClickAction()
        rule.onNodeWithContentDescription("Project actions").assertDoesNotExist()
        rule.onNodeWithText("SoundFont",substring=true).assertDoesNotExist()
        val owner=object:ViewModelStoreOwner{override val viewModelStore=ViewModelStore()}
        val directory=File(context.filesDir,"soundfont")
        assertTrue(directory.isDirectory||directory.mkdirs())
        val legacy=File(directory,if(explicit)"bank-test-${java.util.UUID.randomUUID()}.sf2" else "custom.sf2")
        val existed=legacy.exists()
        val previousFile=prefs.getString("file",null)
        val previousName=prefs.getString("name",null)
        try {
            if(!existed){
                context.assets.open("soundfonts/TimGM6mb.sf2").use{input->
                    legacy.outputStream().use{input.copyTo(it)}
                }
                assertEquals(5969788L,legacy.length())
            }
            val bytesBefore=digest(legacy)
            val lengthBefore=legacy.length()
            val editor=prefs.edit().putString("name","Legacy user bank")
            if(explicit)editor.putString("file",legacy.name) else editor.remove("file")
            assertTrue(editor.commit())
            val migrated=rule.runOnIdle{
                val factory=object:ViewModelProvider.Factory{
                    @Suppress("UNCHECKED_CAST")
                    override fun <T:ViewModel> create(modelClass:Class<T>):T =
                        AppModel(context.applicationContext as Application,SavedStateHandle()) as T
                }
                ViewModelProvider(owner,factory)[AppModel::class.java]
            }
            assertGm(migrated)
            assertEquals("builtin",prefs.getString("file",null))
            assertFalse("Old display name must not survive migration",prefs.contains("name"))
            assertTrue("Disabling imports must not delete previously stored user bank",legacy.isFile)
            assertEquals(lengthBefore,legacy.length())
            assertArrayEquals(bytesBefore,digest(legacy))
        }finally{
            rule.runOnIdle{owner.viewModelStore.clear()}
            // Restore only this fixture's metadata and remove only the file it made.
            val restore=prefs.edit()
            if(previousFile==null)restore.remove("file")else restore.putString("file",previousFile)
            if(previousName==null)restore.remove("name")else restore.putString("name",previousName)
            assertTrue(restore.commit())
            if(!existed)assertTrue(legacy.delete()||!legacy.exists())
        }
    }
    @Test fun explicitLegacyBankSelectionUsesBundledGmWithoutDeletingBank()=withLegacySelection(true)
    @Test fun implicitLegacyCustomBankUsesBundledGmWithoutDeletingBank()=withLegacySelection(false)
}

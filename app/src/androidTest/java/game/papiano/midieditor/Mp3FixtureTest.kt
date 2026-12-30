package game.papiano.midieditor

import android.content.ContentValues
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import game.papiano.midieditor.audio.SoundFontEngine
import game.papiano.midieditor.midi.*
import java.io.File
import org.junit.Test
import org.junit.Assert.*

/** Non-musical calibration impulses. CI independently decodes the files produced on Android. */
class Mp3FixtureTest {
    @Test fun exportSevenIndependentSoundFontCalibrationFixtures() {
        val app=InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val evidence=InstrumentationRegistry.getArguments().getString("minidawEvidence")=="true"
        SoundFontEngine(app).use { engine ->
        for(name in listOf("dry","pedal","mute","volume","quiet","strings","shift")){
            val e=MidiEditor(MidiProject.blank("Test"))
            val id=e.project.tracks.first().id
            val channel=3
            e.setProgram(id,channel,0,if(name=="strings")41 else 0)
            e.setControl(id,channel,0,7,if(name=="volume")0 else 100)
            e.setTempo(id,480,60.0)
            e.insertNote(id,channel,69,if(name=="shift")720 else 480,if(name=="shift")840 else 600,if(name=="quiet")32 else 110)
            if(name=="pedal"){e.setControl(id,channel,480,64,127);e.setControl(id,channel,960,64,0)}
            e.setControl(id,channel,1440,1,0)
            val tmp=File.createTempFile("mp3-fixture-", ".mp3", app.cacheDir)
            try {
                val progress=mutableListOf<Int>()
                engine.renderMp3(e.project,if(name=="mute")setOf(id) else emptySet(),tmp,{},progress::add)
                assertEquals(100,progress.last());assertTrue(progress.zipWithNext().all { it.first<=it.second })
                assertTrue(tmp.length()>10_000)
                if(evidence){
                    val resolver=app.contentResolver
                    val uri=checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply{
                        put(MediaStore.MediaColumns.DISPLAY_NAME,"$name.mp3")
                        put(MediaStore.MediaColumns.MIME_TYPE,"audio/mpeg")
                        put(MediaStore.MediaColumns.RELATIVE_PATH,"Download/minidaw-ui-evidence/mp3-fixtures/")
                        put(MediaStore.MediaColumns.IS_PENDING,1)
                    }))
                    try{
                        checkNotNull(resolver.openOutputStream(uri)).use { out -> tmp.inputStream().use { it.copyTo(out) } }
                        resolver.update(uri,ContentValues().apply{put(MediaStore.MediaColumns.IS_PENDING,0)},null,null)
                    }catch(e:Exception){resolver.delete(uri,null,null);throw e}
                }
            } finally { tmp.delete() }
        }
        }
    }
}

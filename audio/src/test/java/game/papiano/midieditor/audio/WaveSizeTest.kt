package game.papiano.midieditor.audio

import org.junit.Assert.*
import org.junit.Test

class WaveSizeTest {
    @Test fun riffSizeIncludesStereoFramesAndMaximumReleaseWithoutOverflow() {
        val max=(0xffff_ffffL-36L)/4L
        val tail=48_000L*12
        assertEquals(44L+4L*(48000+tail), OfflineAudio.estimatedBytes(AudioExportFormat.WAV,48000))
        assertEquals(44L+4L*max,OfflineAudio.estimatedBytes(AudioExportFormat.WAV,max-tail))
        for (invalid in listOf(0,-1,max-tail+1,Long.MAX_VALUE))
            assertTrue(runCatching { OfflineAudio.estimatedBytes(AudioExportFormat.WAV,invalid) }.isFailure)
    }
}

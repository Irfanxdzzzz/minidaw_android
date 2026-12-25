package game.papiano.midieditor.midi

import org.junit.Test

/** Integrate the executable regression suite with Gradle's standard JUnit XML report. */
class MidiCoreTest {
    @Test fun smokeSuite() = MidiCoreSmoke.main(emptyArray())
}

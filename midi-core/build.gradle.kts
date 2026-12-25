import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins { kotlin("jvm") }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies { testImplementation("junit:junit:4.13.2") }

// Dependency-free executable checks, including independent javax.sound.midi inspection.
tasks.register<JavaExec>("midiSmokeTest") {
    group = "verification"
    dependsOn(tasks.testClasses)
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("game.papiano.midieditor.midi.MidiCoreSmoke")
}
tasks.check { dependsOn("midiSmokeTest") }

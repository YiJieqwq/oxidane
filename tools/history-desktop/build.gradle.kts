plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose") version "1.13.0"
}

kotlin {
    jvm()
    jvmToolchain(17)
    sourceSets.jvmTest.dependencies { implementation(kotlin("test")) }
    sourceSets.jvmMain.dependencies {
        implementation(project(":tools:history-reader"))
        implementation("org.jetbrains.compose.material3:material3:1.13.0")
    }
}

compose.desktop.application {
    mainClass = "io.oxidane.desktop.ReaderWindowKt"
}

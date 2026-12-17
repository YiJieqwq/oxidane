plugins {
    id("org.jetbrains.kotlin.multiplatform")
}

kotlin {
    jvm()
    jvmToolchain(17)

    sourceSets.commonMain.dependencies {
        api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    }
    sourceSets.commonTest.dependencies {
        implementation(kotlin("test"))
    }
}

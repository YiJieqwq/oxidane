plugins {
    id("org.jetbrains.kotlin.multiplatform")
}

kotlin {
    jvm()
    jvmToolchain(17)
    sourceSets.jvmMain.dependencies {
        implementation(project(":oxidanium"))
    }
}

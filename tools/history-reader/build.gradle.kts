plugins {
    id("org.jetbrains.kotlin.multiplatform")
}

kotlin {
    jvm()
    jvmToolchain(17)
    sourceSets.jvmMain.dependencies {
        implementation(project(":oxidanium"))
        implementation("com.google.code.gson:gson:2.11.0")
    }
    sourceSets.jvmTest.dependencies { implementation(kotlin("test")) }
}

val readerJar = tasks.named<Jar>("jvmJar")
tasks.register<Sync>("cliClasspath") {
    from(readerJar)
    from(configurations.named("jvmRuntimeClasspath"))
    into(layout.buildDirectory.dir("cli/lib"))
}

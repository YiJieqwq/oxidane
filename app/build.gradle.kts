plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.hydrion.hub"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    buildToolsVersion = "37.0.0"
    ndkVersion = "28.2.13676358"
    externalNativeBuild {
        ndkBuild { path = file("src/main/jni/Android.mk") }
    }

    defaultConfig {
        applicationId = "io.hydrion.hub.timeline.dev"
        minSdk = 26
        targetSdk = 35
        versionCode = 24
        versionName = "0.1.23"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        proguardFile("r8-compat.pro")
    }
    // Explicit, offline device fixture. Ordinary builds have no additional variant or entry point.
    if (providers.gradleProperty("hydrionTimelineQa").orNull == "true") {
        buildTypes.create("timelineQa") {
            initWith(buildTypes.getByName("release"))
            applicationIdSuffix = ".timelineqa"
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            matchingFallbacks += "release"
        }
        sourceSets.getByName("timelineQa") {
            kotlin.directories += "src/debug/java"
            res.srcDir("src/debug/res")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions.unitTests.isIncludeAndroidResources = true
    buildFeatures {
        compose = true
    }
}

// Robolectric runs on the host JVM. Exercise the same no-replace syscall on Linux.
if (System.getProperty("os.name") == "Linux") {
    val jni = file("src/main/jni/project_publish.c")
    val headers = file(System.getProperty("java.home")).resolve("include")
    val lib = layout.buildDirectory.file("host-jni/liboxidane_publish.so").get().asFile
    val compileHostPublisher by tasks.registering(Exec::class) {
        inputs.file(jni)
        outputs.file(lib)
        commandLine("cc", "-shared", "-fPIC", "-Wall", "-Wextra", "-Werror",
            "-I$headers", "-I$headers/linux", jni, "-o", lib)
    }
    tasks.withType<Test>().configureEach {
        dependsOn(compileHostPublisher)
        jvmArgs("-Djava.library.path=${lib.parent}:${System.getProperty("java.library.path")}")
    }
}

dependencies {
    implementation(project(":oxidanium"))
    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("org.commonmark:commonmark:0.24.0")
    implementation("com.patrykandpatrick.vico:compose:1.14.0")
    testImplementation(project(":tools:history-reader"))
    testImplementation(composeBom)
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}

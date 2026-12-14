plugins {
    id("com.android.application") version "8.9.2"
    id("org.jetbrains.kotlin.android") version "2.1.20"
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.20"
}

android {
    namespace = "app.ruinn.android"
    compileSdk = 35
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    defaultConfig {
        applicationId = "app.ruinn.android"
        minSdk = 30
        ndk { abiFilters += setOf("arm64-v8a", "armeabi-v7a", "x86_64") }
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    testOptions.unitTests.isIncludeAndroidResources = true
    buildFeatures { compose = true }
    sourceSets["main"].jniLibs.srcDir("build/rust")
    sourceSets["main"].assets.srcDir("../licenses")
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.compose.ui:ui-test-junit4:1.8.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest:1.8.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.8.0")
    androidTestImplementation("androidx.test:runner:1.6.2")
}

val rust by
    tasks.registering(Exec::class) {
        workingDir(rootDir)
        commandLine("bash", "native/build.sh")
        inputs.files(fileTree("../native") { exclude("target/**") })
        outputs.dir("build/rust")
    }

tasks.named("preBuild") { dependsOn(rust) }

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

val hostRust by
    tasks.registering(Exec::class) {
        workingDir(rootDir)
        commandLine("cargo", "build", "--locked", "--manifest-path", "native/Cargo.toml")
    }

tasks.withType<Test>().configureEach {
    dependsOn(hostRust)
    systemProperty("java.library.path", rootProject.file("native/target/debug").absolutePath)
    systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
    listOf("https.proxyHost", "https.proxyPort", "javax.net.ssl.trustStore").forEach { key ->
        System.getProperty(key)?.let { systemProperty(key, it) }
    }
}

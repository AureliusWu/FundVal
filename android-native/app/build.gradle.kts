import org.gradle.api.tasks.Sync

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.github.aureliuswu.fundval.nativepreview"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.github.aureliuswu.fundval.nativepreview"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0-preview"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildTypes.named("debug") {
        if (providers.gradleProperty("previewUnsigned").orNull == "true") signingConfig = null
    }
    buildFeatures { compose = true }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    val compose = platform("androidx.compose:compose-bom:2025.04.01")
    implementation(compose)
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui")
    testImplementation("junit:junit:4.13.2")
    implementation("com.google.code.gson:gson:2.11.0")
    androidTestImplementation(compose)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.6.2")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}


// Package only the existing public, source-controlled names/codes/pinyin catalog.
val generatedWatchlistAssets = layout.buildDirectory.dir("generated/watchlistAssets")
val bundleFundCatalog by tasks.registering(Sync::class) {
    from(rootProject.layout.projectDirectory.file("../data/fund-catalog.json"))
    into(generatedWatchlistAssets)
}
android.sourceSets.getByName("main").assets.srcDir(generatedWatchlistAssets)
tasks.named("preBuild").configure { dependsOn(bundleFundCatalog) }

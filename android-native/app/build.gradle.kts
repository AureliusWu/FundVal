import org.gradle.api.tasks.Sync

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The production artifact is opt-in and has no signing configuration here.
val productionEnabled = providers.gradleProperty("fundvalProduction").orNull?.let {
    require(it == "true" || it == "false") { "fundvalProduction must be true or false" }
    it == "true"
} ?: false
val productionName = providers.gradleProperty("fundvalProductionVersionName").orNull
val productionCode = providers.gradleProperty("fundvalProductionVersionCode").orNull?.toIntOrNull()
val productionPrevious = providers.gradleProperty("fundvalProductionPreviousVersionCode").orNull?.toIntOrNull()

if (productionEnabled) {
    require(productionName?.matches(Regex("(0|[1-9][0-9]{0,5})\\.(0|[1-9][0-9]{0,5})\\.(0|[1-9][0-9]{0,5})")) == true &&
        productionName != "0.0.0") { "Set -PfundvalProductionVersionName to a stable, non-placeholder X.Y.Z" }
    require(productionCode != null && productionCode in 1..2_100_000_000) {
        "Set -PfundvalProductionVersionCode to an Android version code in 1..2100000000"
    }
    require(productionPrevious != null && productionPrevious in 0 until productionCode) {
        "Set -PfundvalProductionPreviousVersionCode to the last signed .native version code (0 only before its first release); the new code must be greater"
    }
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
    flavorDimensions += "channel"
    productFlavors {
        create("preview") { dimension = "channel" }
        create("production") {
            dimension = "channel"
            applicationId = "io.github.aureliuswu.fundval.native"
            if (productionEnabled) {
                versionCode = requireNotNull(productionCode)
                versionName = requireNotNull(productionName)
            }
        }
    }
    buildTypes.named("release") {
        isDebuggable = false
        signingConfig = null
    }
    buildTypes.named("debug") {
        if (providers.gradleProperty("previewUnsigned").orNull == "true") signingConfig = null
    }
    buildFeatures { compose = true }
}

androidComponents {
    beforeVariants(selector().all()) { variant ->
        val isProduction = variant.productFlavors.any { it.first == "channel" && it.second == "production" }
        variant.enable = if (isProduction) productionEnabled && variant.buildType == "release" else variant.buildType == "debug"
    }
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

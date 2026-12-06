import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
    apply(plugin = "com.google.firebase.crashlytics")
}

val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
val hasReleaseKeystore = keystoreProperties.containsKey("storeFile")

android {
    namespace = "org.amnezia.tv"
    compileSdk = 36

    defaultConfig {
        // Shares the same Play Store applicationId as :mobile so Phone, Tablet, and
        // Android TV are distributed under one Google Play app via Multi-AAB / TV form factor.
        applicationId = "com.oktayibis.awgconnect"
        minSdk = 24
        // Google Play requires API 34+ for Android TV; 35 keeps us ahead of the 2026 deadline.
        targetSdk = 35
        // CI passes appVersionCode (mobile) and tvVersionCode (mobile + 1) so both AABs
        // have distinct versionCodes and Leanback devices prefer the TV bundle.
        val baseVersionCode = providers.gradleProperty("appVersionCode").orNull?.toInt() ?: 10
        versionCode = providers.gradleProperty("tvVersionCode").orNull?.toInt() ?: (baseVersionCode + 1)
        versionName = providers.gradleProperty("appVersionName").orNull ?: "1.0.0"
        val buildDate = providers.gradleProperty("appBuildDate").orNull
            ?: LocalDate.now(ZoneOffset.UTC).toString()
        buildConfigField("String", "BUILD_DATE", "\"$buildDate\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties["storeFile"] as String)
                storePassword = keystoreProperties["storePassword"] as String
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            ndk {
                debugSymbolLevel = "SYMBOL_TABLE"
            }
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        // Some dependencies ship this OSGi manifest.
        resources.excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation(project(":core"))

    val composeBom = platform("androidx.compose:compose-bom:2025.06.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Android TV specific Compose library (stable)
    implementation("androidx.tv:tv-material:1.0.0")

    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.1")

    implementation("androidx.core:core-ktx:1.16.0")

    // Basic crash & non-fatal error reporting (Crashlytics only — no Analytics / Ad ID)
    implementation(platform("com.google.firebase:firebase-bom:35.2.0"))
    implementation("com.google.firebase:firebase-crashlytics")

    // Official Google Play In-App Updates API
    implementation("com.google.android.play:app-update-ktx:2.1.0")
}

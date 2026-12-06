package org.amnezia.core.diagnostics

data class OpenSourceLicense(
    val name: String,
    val author: String,
    val license: String,
    val purpose: String,
    val url: String
)

object OpenSourceCredits {
    val androidLibraries: List<OpenSourceLicense> = listOf(
        OpenSourceLicense(
            name = "AWG Connect",
            author = "Oktay Ibis",
            license = "MIT License",
            purpose = "Open-source AmneziaWG & WireGuard client application",
            url = "https://github.com/oktayibis/amnezia-client"
        ),
        OpenSourceLicense(
            name = "AmneziaWG (amneziawg-android & amneziawg-go)",
            author = "Amnezia VPN / Privacy Technologies",
            license = "Apache-2.0 / MIT",
            purpose = "Obfuscated WireGuard 3.1 userspace tunnel engine",
            url = "https://github.com/amnezia-vpn/amneziawg-android"
        ),
        OpenSourceLicense(
            name = "WireGuard (wireguard-android & wireguard-go)",
            author = "Jason A. Donenfeld / WireGuard LLC",
            license = "Apache-2.0 / MIT",
            purpose = "Upstream WireGuard protocol & Android GoBackend foundation",
            url = "https://www.wireguard.com"
        ),
        OpenSourceLicense(
            name = "AndroidX, Jetpack Compose, Material 3, CameraX & TV",
            author = "Google / The Android Open Source Project",
            license = "Apache-2.0",
            purpose = "Modern UI toolkit, camera QR preview, and Android TV Leanback UI",
            url = "https://developer.android.com/jetpack"
        ),
        OpenSourceLicense(
            name = "Kotlin Coroutines & Kotlinx Serialization",
            author = "JetBrains s.r.o.",
            license = "Apache-2.0",
            purpose = "Structured concurrency and JSON profile serialization",
            url = "https://github.com/Kotlin"
        ),
        OpenSourceLicense(
            name = "JSch (mwiede fork)",
            author = "Matthias Wiedemann & JCraft",
            license = "BSD-3-Clause",
            purpose = "Pure-JVM SSH2 client for self-hosted VPS management",
            url = "https://github.com/mwiede/jsch"
        ),
        OpenSourceLicense(
            name = "ZXing Core",
            author = "ZXing Authors",
            license = "Apache-2.0",
            purpose = "On-device QR code generation for profile sharing",
            url = "https://github.com/zxing/zxing"
        ),
        OpenSourceLicense(
            name = "Google ML Kit Barcode Scanning",
            author = "Google LLC",
            license = "Google APIs Terms of Service",
            purpose = "On-device QR code scanning without cloud upload",
            url = "https://developers.google.com/ml-kit/vision/barcode-scanning"
        ),
        OpenSourceLicense(
            name = "Google Play In-App Updates",
            author = "Google LLC",
            license = "Play Core SDK Terms of Service",
            purpose = "Official Play Store in-app update prompts",
            url = "https://developer.android.com/guide/playcore/in-app-updates"
        ),
        OpenSourceLicense(
            name = "Firebase Crashlytics Android SDK",
            author = "Google Firebase",
            license = "Apache-2.0",
            purpose = "Anonymous crash traces & non-fatal technical error diagnostics",
            url = "https://github.com/firebase/firebase-android-sdk"
        )
    )
}

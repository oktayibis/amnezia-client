import Foundation
#if canImport(FirebaseCore) && canImport(FirebaseCrashlytics)
import FirebaseCore
import FirebaseCrashlytics
#endif

/// Basic, privacy-preserving crash and non-fatal error reporter for macOS.
/// Only initializes Firebase Crashlytics when `GoogleService-Info.plist` is bundled.
/// Never pass VPN private keys, server IPs, or SSH passwords into `log` or `record`.
enum CrashReporter {
    private static var isConfigured = false

    static func configure() {
        #if canImport(FirebaseCore) && canImport(FirebaseCrashlytics)
        guard !isConfigured,
              Bundle.main.path(forResource: "GoogleService-Info", ofType: "plist") != nil else {
            return
        }
        if FirebaseApp.app() == nil {
            FirebaseApp.configure()
        }
        let userOptIn = UserDefaults.standard.object(forKey: "awg_crash_reports_enabled") as? Bool ?? true
        let crashlytics = Crashlytics.crashlytics()
        #if DEBUG
        crashlytics.setCrashlyticsCollectionEnabled(false)
        #else
        crashlytics.setCrashlyticsCollectionEnabled(userOptIn)
        #endif
        crashlytics.setCustomValue("macos", forKey: "platform")
        isConfigured = true
        #endif
    }

    static func setCollectionEnabled(_ enabled: Bool) {
        #if canImport(FirebaseCore) && canImport(FirebaseCrashlytics)
        guard isConfigured else { return }
        #if !DEBUG
        Crashlytics.crashlytics().setCrashlyticsCollectionEnabled(enabled)
        #endif
        #endif
    }

    static func log(_ message: String) {
        #if canImport(FirebaseCore) && canImport(FirebaseCrashlytics)
        guard isConfigured else { return }
        Crashlytics.crashlytics().log(message)
        #endif
    }

    static func record(_ error: Error, context: String) {
        #if canImport(FirebaseCore) && canImport(FirebaseCrashlytics)
        guard isConfigured else { return }
        let crashlytics = Crashlytics.crashlytics()
        crashlytics.setCustomValue(context, forKey: "last_error_context")
        crashlytics.log("[\(context)] \(type(of: error))")
        crashlytics.record(error: error)
        #endif
    }
}

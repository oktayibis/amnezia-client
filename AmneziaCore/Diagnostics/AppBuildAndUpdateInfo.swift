import Foundation

public enum AppBuildInfo {
    /// Matches Vendor/WireGuardKit/Sources/WireGuardKitGo/go.mod.
    public static let awgCoreVersion = "amneziawg-go v3.1.20260828"

    public static var clientVersion: String {
        Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "1.0.0"
    }

    public static var buildNumber: String {
        Bundle.main.infoDictionary?["CFBundleVersion"] as? String ?? "1"
    }

    /// Reads `AWGBuildDate` stamped at release build time, falling back to the app binary's date.
    public static var lastUpdatedDate: String {
        if let stamped = Bundle.main.infoDictionary?["AWGBuildDate"] as? String,
           !stamped.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return stamped
        }
        if let exeURL = Bundle.main.executableURL,
           let attrs = try? FileManager.default.attributesOfItem(atPath: exeURL.path),
           let modDate = attrs[.modificationDate] as? Date {
            let formatter = DateFormatter()
            formatter.calendar = Calendar(identifier: .gregorian)
            formatter.timeZone = TimeZone(secondsFromGMT: 0)
            formatter.dateFormat = "yyyy-MM-dd"
            return formatter.string(from: modDate)
        }
        return "—"
    }
}

public enum AppUpdateStatus: Equatable, Sendable {
    case idle
    case checking
    case upToDate
    case updateAvailable(version: String, url: URL)
    case failed
}

public enum AppUpdateChecker {
    private static let latestReleaseAPI = URL(string: "https://api.github.com/repos/oktayibis/amnezia-client/releases/latest")!
    public static let releasesPageURL = URL(string: "https://github.com/oktayibis/amnezia-client/releases/latest")!

    private struct GitHubRelease: Decodable {
        let tag_name: String
        let html_url: String?
    }

    public static func checkForUpdate(currentVersion: String = AppBuildInfo.clientVersion) async -> AppUpdateStatus {
        var request = URLRequest(url: latestReleaseAPI)
        request.timeoutInterval = 8
        request.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        request.setValue("AWGConnect/\(currentVersion)", forHTTPHeaderField: "User-Agent")

        do {
            let (data, response) = try await URLSession.shared.data(for: request)
            guard let http = response as? HTTPURLResponse, (200...299).contains(http.statusCode) else {
                return .failed
            }
            let release = try JSONDecoder().decode(GitHubRelease.self, from: data)
            let latest = release.tag_name.trimmingCharacters(in: .whitespacesAndNewlines)
                .replacingOccurrences(of: "^v", with: "", options: .regularExpression)
            if isNewerVersion(latest, than: currentVersion) {
                let targetURL = release.html_url.flatMap(URL.init(string:)) ?? releasesPageURL
                return .updateAvailable(version: latest, url: targetURL)
            }
            return .upToDate
        } catch {
            return .failed
        }
    }

    public static func isNewerVersion(_ candidate: String, than current: String) -> Bool {
        let a = parseSemver(candidate)
        let b = parseSemver(current)
        let count = max(a.count, b.count)
        for i in 0..<count {
            let va = i < a.count ? a[i] : 0
            let vb = i < b.count ? b[i] : 0
            if va != vb { return va > vb }
        }
        return false
    }

    private static func parseSemver(_ raw: String) -> [Int] {
        let cleaned = raw
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "^v", with: "", options: .regularExpression)
            .split(separator: "-", maxSplits: 1)
            .first
            .map(String.init) ?? ""
        return cleaned.split(separator: ".").map { Int($0) ?? 0 }
    }
}

public struct OpenSourceLicense: Identifiable, Sendable {
    public let id: String
    public let name: String
    public let author: String
    public let license: String
    public let purpose: String
    public let url: URL

    public init(name: String, author: String, license: String, purpose: String, url: String) {
        self.id = name
        self.name = name
        self.author = author
        self.license = license
        self.purpose = purpose
        self.url = URL(string: url)!
    }
}

public enum OpenSourceCredits {
    public static let appleLibraries: [OpenSourceLicense] = [
        OpenSourceLicense(
            name: "AWG Connect",
            author: "Oktay Ibis",
            license: "MIT License",
            purpose: "Open-source AmneziaWG & WireGuard client application",
            url: "https://github.com/oktayibis/amnezia-client"
        ),
        OpenSourceLicense(
            name: "AmneziaWG (amneziawg-go & amneziawg-apple)",
            author: "Amnezia VPN / Privacy Technologies",
            license: "MIT License",
            purpose: "Obfuscated WireGuard 3.1 userspace Go tunnel engine",
            url: "https://github.com/amnezia-vpn/amneziawg-go"
        ),
        OpenSourceLicense(
            name: "WireGuard (WireGuardKit & wireguard-go)",
            author: "Jason A. Donenfeld / WireGuard LLC",
            license: "MIT License",
            purpose: "Upstream WireGuard protocol & Apple NetworkExtension bridge",
            url: "https://www.wireguard.com"
        ),
        OpenSourceLicense(
            name: "Firebase Crashlytics Apple SDK",
            author: "Google Firebase",
            license: "Apache-2.0",
            purpose: "Anonymous crash traces & non-fatal technical error diagnostics",
            url: "https://github.com/firebase/firebase-ios-sdk"
        ),
        OpenSourceLicense(
            name: "zlib",
            author: "Jean-loup Gailly & Mark Adler",
            license: "zlib License",
            purpose: "Qt-compatible compression & decompression for vpn:// URIs",
            url: "https://zlib.net"
        )
    ]
}

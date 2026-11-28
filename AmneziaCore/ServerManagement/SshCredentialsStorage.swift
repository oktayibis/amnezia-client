import Foundation

/// Persists SSH server connection profiles so users can reconnect in one tap.
public final class SshCredentialsStorage: @unchecked Sendable {
    public static let shared = SshCredentialsStorage()

    private let userDefaults: UserDefaults
    private let storageKey = "amnezia_ssh_saved_servers"
    private let lock = NSLock()

    public init(userDefaults: UserDefaults = .standard) {
        self.userDefaults = userDefaults
    }

    public func loadCredentials() -> [SshCredentials] {
        lock.withLock {
            guard let data = userDefaults.data(forKey: storageKey),
                  let items = try? JSONDecoder().decode([SshCredentials].self, from: data) else {
                return []
            }
            return items
        }
    }

    public func save(_ credentials: SshCredentials) {
        var existing = loadCredentials()
        existing.removeAll { $0.id == credentials.id || ($0.host == credentials.host && $0.port == credentials.port && $0.username == credentials.username) }
        existing.insert(credentials, at: 0)
        persist(existing)
    }

    public func delete(id: UUID) {
        var existing = loadCredentials()
        existing.removeAll { $0.id == id }
        persist(existing)
    }

    private func persist(_ items: [SshCredentials]) {
        lock.withLock {
            if let data = try? JSONEncoder().encode(items) {
                userDefaults.set(data, forKey: storageKey)
            }
        }
    }
}

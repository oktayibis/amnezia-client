import SwiftUI
import AmneziaCore

public struct SettingsView: View {
    @ObservedObject var appState: AppState
    @AppStorage("amnezia_kill_switch") private var isKillSwitchEnabled: Bool = false
    @AppStorage("amnezia_connect_on_launch") private var isConnectOnLaunch: Bool = false
    @AppStorage("amnezia_dns_provider") private var selectedDns: String = DnsProvider.serverDefault.rawValue
    @AppStorage("awg_crash_reports_enabled") private var isCrashReportsEnabled: Bool = true
    @State private var isDnsSheetPresented = false
    @State private var isSshManagerPresented = false
    @State private var isLicensesSheetPresented = false
    @State private var updateStatus: AppUpdateStatus = .idle

    public init(appState: AppState) {
        self.appState = appState
    }

    public var body: some View {
        NavigationStack {
            ZStack {
                Color.black.ignoresSafeArea()

                List {
                    // Security & Tunnel Options
                    Section(header: Text("TUNNEL & SECURITY").font(.system(size: 12, weight: .bold)).foregroundColor(.secondary)) {
                        Toggle(isOn: $isKillSwitchEnabled) {
                            VStack(alignment: .leading, spacing: 3) {
                                Text("Kill Switch")
                                    .font(.system(size: 15, weight: .medium))
                                    .foregroundColor(.white)
                                Text("Block internet if VPN connection drops unexpectedly")
                                    .font(.system(size: 12))
                                    .foregroundColor(.secondary)
                            }
                        }
                        .tint(.green)

                        Toggle(isOn: $isConnectOnLaunch) {
                            VStack(alignment: .leading, spacing: 3) {
                                Text("Connect on Launch")
                                    .font(.system(size: 15, weight: .medium))
                                    .foregroundColor(.white)
                                Text("Automatically connect to active server when app opens")
                                    .font(.system(size: 12))
                                    .foregroundColor(.secondary)
                            }
                        }
                        .tint(.green)
                    }
                    .listRowBackground(Color(white: 0.12))

                    // DNS Settings
                    Section(header: Text("DNS CONFIGURATION").font(.system(size: 12, weight: .bold)).foregroundColor(.secondary)) {
                        Button(action: { isDnsSheetPresented = true }) {
                            HStack {
                                VStack(alignment: .leading, spacing: 3) {
                                    Text("DNS Resolver")
                                        .font(.system(size: 15, weight: .medium))
                                        .foregroundColor(.white)
                                    Text(selectedDns)
                                        .font(.system(size: 12))
                                        .foregroundColor(.green)
                                }

                                Spacer()

                                Image(systemName: "chevron.right")
                                    .font(.system(size: 13, weight: .semibold))
                                    .foregroundColor(.secondary)
                            }
                        }
                    }
                    .listRowBackground(Color(white: 0.12))

                    // Server Administration (SSH)
                    Section(header: Text("SERVER ADMINISTRATION (SSH)").font(.system(size: 12, weight: .bold)).foregroundColor(.secondary)) {
                        Button(action: { isSshManagerPresented = true }) {
                            HStack {
                                Image(systemName: "terminal.fill")
                                    .foregroundColor(.cyan)
                                    .font(.system(size: 16))
                                VStack(alignment: .leading, spacing: 3) {
                                    Text("Server Manager & User Creation")
                                        .font(.system(size: 15, weight: .medium))
                                        .foregroundColor(.white)
                                    Text("Connect via SSH to provision AmneziaWG 3.1 or create & revoke VPN users")
                                        .font(.system(size: 12))
                                        .foregroundColor(.secondary)
                                }
                                Spacer()
                                Image(systemName: "chevron.right")
                                    .font(.system(size: 13, weight: .semibold))
                                    .foregroundColor(.secondary)
                            }
                        }
                    }
                    .listRowBackground(Color(white: 0.12))

                    // Developer / Simulator Mode
                    #if DEBUG
                    Section(header: Text("DEVELOPER / DIAGNOSTICS").font(.system(size: 12, weight: .bold)).foregroundColor(.secondary)) {
                        Toggle(isOn: Binding(
                            get: { appState.isSimulatedTunnel },
                            set: { appState.setSimulatedTunnel($0) }
                        )) {
                            VStack(alignment: .leading, spacing: 3) {
                                Text("Simulated Tunnel Engine")
                                    .font(.system(size: 15, weight: .medium))
                                    .foregroundColor(.white)
                                Text("Simulates connection flow and speed metrics (ideal for testing without Apple Developer entitlements)")
                                    .font(.system(size: 12))
                                    .foregroundColor(.secondary)
                            }
                        }
                        .tint(.yellow)
                    }
                    .listRowBackground(Color(white: 0.12))
                    #endif

                    // About & Open Source
                    Section(header: Text("ABOUT").font(.system(size: 12, weight: .bold)).foregroundColor(.secondary)) {
                        HStack {
                            Text("Client Version")
                                .foregroundColor(.white)
                            Spacer()
                            Text("v\(AppBuildInfo.clientVersion) (\(AppBuildInfo.buildNumber))")
                                .foregroundColor(.secondary)
                        }

                        HStack {
                            Text("AWG Core")
                                .foregroundColor(.white)
                            Spacer()
                            Text(AppBuildInfo.awgCoreVersion)
                                .foregroundColor(.cyan)
                                .font(.system(size: 13, design: .monospaced))
                        }

                        HStack {
                            Text("Last Updated")
                                .foregroundColor(.white)
                            Spacer()
                            Text(AppBuildInfo.lastUpdatedDate)
                                .foregroundColor(.secondary)
                        }

                        HStack {
                            Text("Protocols")
                                .foregroundColor(.white)
                            Spacer()
                            Text("AmneziaWG 3.1, WireGuard")
                                .foregroundColor(.secondary)
                        }

                        switch updateStatus {
                        case .updateAvailable(let version, let url):
                            Link(destination: url) {
                                HStack {
                                    Text("App Updates")
                                        .foregroundColor(.white)
                                    Spacer()
                                    Text("v\(version) available")
                                        .foregroundColor(.green)
                                        .fontWeight(.semibold)
                                    Image(systemName: "arrow.up.right")
                                        .font(.system(size: 12))
                                        .foregroundColor(.green)
                                }
                            }
                        default:
                            Button {
                                Task {
                                    updateStatus = .checking
                                    updateStatus = await AppUpdateChecker.checkForUpdate()
                                }
                            } label: {
                                HStack {
                                    Text("App Updates")
                                        .foregroundColor(.white)
                                    Spacer()
                                    Text(updateLabel)
                                        .foregroundColor(.secondary)
                                }
                            }
                        }

                        Link(destination: URL(string: "https://github.com/oktayibis/amnezia-client/blob/main/PRIVACY.md")!) {
                            HStack {
                                Text("Privacy Policy")
                                    .foregroundColor(.white)
                                Spacer()
                                Image(systemName: "arrow.up.right")
                                    .font(.system(size: 12))
                                    .foregroundColor(.secondary)
                            }
                        }

                        Link(destination: URL(string: "https://github.com/oktayibis/amnezia-client")!) {
                            HStack {
                                Text("Source Code (GitHub)")
                                    .foregroundColor(.white)
                                Spacer()
                                Image(systemName: "arrow.up.right")
                                    .font(.system(size: 12))
                                    .foregroundColor(.secondary)
                            }
                        }

                        Button {
                            isLicensesSheetPresented = true
                        } label: {
                            HStack {
                                Text("Open Source Licenses & Credits")
                                    .foregroundColor(.white)
                                Spacer()
                                Text("\(OpenSourceCredits.appleLibraries.count) libs")
                                    .foregroundColor(.green)
                                Image(systemName: "chevron.right")
                                    .font(.system(size: 12))
                                    .foregroundColor(.secondary)
                            }
                        }

                        Toggle(isOn: $isCrashReportsEnabled) {
                            VStack(alignment: .leading, spacing: 3) {
                                Text("Anonymous Crash Reports")
                                    .foregroundColor(.white)
                                Text("Sends anonymous crash traces via Firebase Crashlytics (no VPN keys, IPs, or traffic)")
                                    .font(.system(size: 11))
                                    .foregroundColor(.secondary)
                            }
                        }
                        .tint(.green)
                        .onChange(of: isCrashReportsEnabled) { enabled in
                            CrashReporter.setCollectionEnabled(enabled)
                        }
                    }
                    .listRowBackground(Color(white: 0.12))
                }
                .scrollContentBackground(.hidden)
            }
            .navigationTitle("Settings")
            .navigationBarTitleDisplayMode(.inline)
            .sheet(isPresented: $isDnsSheetPresented) {
                DnsSettingsView()
            }
            .sheet(isPresented: $isSshManagerPresented) {
                SshServerManagementView(appState: appState)
            }
            .sheet(isPresented: $isLicensesSheetPresented) {
                NavigationStack {
                    List(OpenSourceCredits.appleLibraries) { lib in
                        Link(destination: lib.url) {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(lib.name)
                                    .font(.system(size: 15, weight: .semibold))
                                    .foregroundColor(.white)
                                Text("\(lib.author) • \(lib.license)")
                                    .font(.system(size: 12, weight: .medium))
                                    .foregroundColor(.green)
                                Text(lib.purpose)
                                    .font(.system(size: 12))
                                    .foregroundColor(.secondary)
                            }
                            .padding(.vertical, 4)
                        }
                        .listRowBackground(Color(white: 0.12))
                    }
                    .scrollContentBackground(.hidden)
                    .background(Color.black.ignoresSafeArea())
                    .navigationTitle("Licenses & Credits")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .confirmationAction) {
                            Button("Done") { isLicensesSheetPresented = false }
                        }
                    }
                }
                .preferredColorScheme(.dark)
            }
            .task {
                if updateStatus == .idle {
                    updateStatus = await AppUpdateChecker.checkForUpdate()
                }
            }
        }
    }

    private var updateLabel: String {
        switch updateStatus {
        case .checking: return "Checking..."
        case .upToDate: return "Up to date"
        case .failed: return "Check again"
        case .idle: return "Check now"
        case .updateAvailable(let v, _): return "v\(v) available"
        }
    }
}

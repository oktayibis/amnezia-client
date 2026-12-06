import SwiftUI
import AmneziaCore

public struct MacSettingsView: View {
    @ObservedObject var appState: MacAppState
    @AppStorage("amnezia_mac_kill_switch") private var isKillSwitchEnabled: Bool = false
    @AppStorage("amnezia_mac_connect_on_launch") private var isConnectOnLaunch: Bool = false
    @AppStorage("amnezia_mac_dns_provider") private var selectedDns: String = DnsProvider.serverDefault.rawValue
    @AppStorage("amnezia_mac_custom_dns") private var customDnsIp: String = ""
    @AppStorage("awg_crash_reports_enabled") private var isCrashReportsEnabled: Bool = true
    @State private var isLicensesSheetPresented = false
    @State private var updateStatus: AppUpdateStatus = .idle

    public init(appState: MacAppState) {
        self.appState = appState
    }

    public var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 24) {
                Text("PREFERENCES")
                    .font(.system(size: 20, weight: .bold))
                    .foregroundColor(.white)

                // Security & Behavior Section
                VStack(alignment: .leading, spacing: 14) {
                    Text("TUNNEL & SECURITY")
                        .font(.system(size: 11, weight: .bold))
                        .foregroundColor(.secondary)

                    MacGlassCard {
                        VStack(spacing: 0) {
                            Toggle(isOn: $isKillSwitchEnabled) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text("Kill Switch")
                                        .font(.system(size: 14, weight: .medium))
                                    Text("Block all outgoing internet traffic if the VPN tunnel disconnects unexpectedly")
                                        .font(.system(size: 11))
                                        .foregroundColor(.secondary)
                                }
                            }
                            .padding(14)

                            Divider()

                            Toggle(isOn: $isConnectOnLaunch) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text("Connect on Launch")
                                        .font(.system(size: 14, weight: .medium))
                                    Text("Automatically establish tunnel to active server when AWG Connect launches")
                                        .font(.system(size: 11))
                                        .foregroundColor(.secondary)
                                }
                            }
                            .padding(14)
                        }
                    }
                }

                // DNS Section
                VStack(alignment: .leading, spacing: 14) {
                    Text("DNS CONFIGURATION")
                        .font(.system(size: 11, weight: .bold))
                        .foregroundColor(.secondary)

                    MacGlassCard {
                        VStack(alignment: .leading, spacing: 14) {
                            Picker("DNS Resolver", selection: $selectedDns) {
                                ForEach(DnsProvider.allCases) { provider in
                                    Text(provider.rawValue).tag(provider.rawValue)
                                }
                            }
                            .pickerStyle(.menu)

                            if selectedDns == DnsProvider.custom.rawValue {
                                TextField("Enter DNS Server IP (e.g. 9.9.9.9)", text: $customDnsIp)
                                    .textFieldStyle(.roundedBorder)
                            }

                            Text("Secure DNS resolves domain names inside the encrypted tunnel, preventing ISP eavesdropping.")
                                .font(.system(size: 11))
                                .foregroundColor(.secondary)
                        }
                        .padding(14)
                    }
                }

                // Diagnostics & Developer Mode
                #if DEBUG
                VStack(alignment: .leading, spacing: 14) {
                    Text("DEVELOPER / DIAGNOSTICS")
                        .font(.system(size: 11, weight: .bold))
                        .foregroundColor(.secondary)

                    MacGlassCard {
                        Toggle(isOn: Binding(
                            get: { appState.isSimulatedTunnel },
                            set: { appState.setSimulatedTunnel($0) }
                        )) {
                            VStack(alignment: .leading, spacing: 3) {
                                Text("Simulated Tunnel Engine")
                                    .font(.system(size: 14, weight: .medium))
                                Text("Simulates packet flow, bandwidth meters, and connection states. Ideal for local testing.")
                                    .font(.system(size: 11))
                                    .foregroundColor(.secondary)
                            }
                        }
                        .tint(.yellow)
                        .padding(14)
                    }
                }
                #endif

                // About Section
                VStack(alignment: .leading, spacing: 14) {
                    Text("ABOUT")
                        .font(.system(size: 11, weight: .bold))
                        .foregroundColor(.secondary)

                    MacGlassCard {
                        VStack(spacing: 10) {
                            HStack {
                                Text("Client Version")
                                    .foregroundColor(.white)
                                Spacer()
                                Text("v\(AppBuildInfo.clientVersion) (\(AppBuildInfo.buildNumber))")
                                    .foregroundColor(.secondary)
                            }

                            Divider()

                            HStack {
                                Text("AWG Core")
                                    .foregroundColor(.white)
                                Spacer()
                                Text(AppBuildInfo.awgCoreVersion)
                                    .foregroundColor(.cyan)
                                    .font(.system(size: 12, design: .monospaced))
                            }

                            Divider()

                            HStack {
                                Text("Last Updated")
                                    .foregroundColor(.white)
                                Spacer()
                                Text(AppBuildInfo.lastUpdatedDate)
                                    .foregroundColor(.secondary)
                            }

                            Divider()

                            HStack {
                                Text("Protocols Supported")
                                    .foregroundColor(.white)
                                Spacer()
                                Text("AmneziaWG 3.1, WireGuard")
                                    .foregroundColor(.secondary)
                            }

                            Divider()

                            HStack {
                                Text("App Updates")
                                    .foregroundColor(.white)
                                Spacer()
                                switch updateStatus {
                                case .updateAvailable(let version, let url):
                                    Link("Update to v\(version)", destination: url)
                                        .foregroundColor(.green)
                                default:
                                    Button(macUpdateLabel) {
                                        Task {
                                            updateStatus = .checking
                                            updateStatus = await AppUpdateChecker.checkForUpdate()
                                        }
                                    }
                                    .buttonStyle(.link)
                                }
                            }

                            Divider()

                            HStack {
                                Text("Privacy Policy")
                                    .foregroundColor(.white)
                                Spacer()
                                Link("Online Policy", destination: URL(string: "https://github.com/oktayibis/amnezia-client/blob/main/PRIVACY.md")!)
                            }

                            Divider()

                            HStack {
                                Text("Open Source Project")
                                    .foregroundColor(.white)
                                Spacer()
                                Link("GitHub Repository", destination: URL(string: "https://github.com/oktayibis/amnezia-client")!)
                            }

                            Divider()

                            HStack {
                                Text("Open Source Licenses & Credits")
                                    .foregroundColor(.white)
                                Spacer()
                                Button("View (\(OpenSourceCredits.appleLibraries.count) libs)") {
                                    isLicensesSheetPresented = true
                                }
                                .buttonStyle(.link)
                            }

                            Divider()

                            Toggle(isOn: $isCrashReportsEnabled) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text("Anonymous Crash Reports (Firebase Crashlytics)")
                                        .foregroundColor(.white)
                                    Text("Sends anonymous crash traces & non-fatal errors only. Never collects VPN keys, IPs, or traffic.")
                                        .font(.system(size: 10))
                                        .foregroundColor(.secondary)
                                }
                            }
                            .toggleStyle(.switch)
                            .onChange(of: isCrashReportsEnabled) { enabled in
                                CrashReporter.setCollectionEnabled(enabled)
                            }
                        }
                        .font(.system(size: 12))
                        .padding(14)
                    }
                }
            }
            .padding(24)
            .frame(maxWidth: 640)
            .sheet(isPresented: $isLicensesSheetPresented) {
                VStack(alignment: .leading, spacing: 14) {
                    HStack {
                        Text("Open Source Licenses & Credits")
                            .font(.system(size: 16, weight: .bold))
                        Spacer()
                        Button("Close") { isLicensesSheetPresented = false }
                    }
                    ScrollView {
                        VStack(alignment: .leading, spacing: 10) {
                            ForEach(OpenSourceCredits.appleLibraries) { lib in
                                Link(destination: lib.url) {
                                    VStack(alignment: .leading, spacing: 3) {
                                        Text(lib.name)
                                            .font(.system(size: 13, weight: .semibold))
                                            .foregroundColor(.white)
                                        Text("\(lib.author) • \(lib.license)")
                                            .font(.system(size: 11, weight: .medium))
                                            .foregroundColor(.green)
                                        Text(lib.purpose)
                                            .font(.system(size: 11))
                                            .foregroundColor(.secondary)
                                    }
                                    .frame(maxWidth: .infinity, alignment: .leading)
                                    .padding(10)
                                    .background(Color.white.opacity(0.06))
                                    .cornerRadius(8)
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }
                }
                .padding(20)
                .frame(width: 480, height: 420)
                .preferredColorScheme(.dark)
            }
            .task {
                if updateStatus == .idle {
                    updateStatus = await AppUpdateChecker.checkForUpdate()
                }
            }
        }
    }

    private var macUpdateLabel: String {
        switch updateStatus {
        case .checking: return "Checking..."
        case .upToDate: return "Up to date"
        case .failed: return "Check again"
        case .idle: return "Check for Updates"
        case .updateAvailable(let v, _): return "v\(v) available"
        }
    }
}

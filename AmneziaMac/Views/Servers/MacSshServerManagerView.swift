import SwiftUI
import AppKit
import AmneziaCore

public struct MacSshServerManagerView: View {
    @ObservedObject var appState: MacAppState

    // SSH Login Form
    @State private var host: String = ""
    @State private var portText: String = "22"
    @State private var username: String = "root"
    @State private var usePrivateKey: Bool = false
    @State private var password: String = ""
    @State private var privateKeyPem: String = ""
    @State private var saveCredentials: Bool = true
    @State private var savedServers: [SshCredentials] = []

    // Connected Session State
    @State private var isConnecting: Bool = false
    @State private var isBusy: Bool = false
    @State private var statusMessage: String? = nil
    @State private var errorMessage: String? = nil
    @State private var serverStatus: AmneziaServerStatus? = nil
    @State private var clients: [AmneziaRemoteClient] = []
    @State private var activeCredentials: SshCredentials? = nil

    // Create User State
    @State private var newClientName: String = ""
    @State private var createdBundle: CreatedClientBundle? = nil
    @State private var copiedToast: String? = nil

    // Maintenance & Updates State
    @State private var maintenanceActionTitle: String? = nil
    @State private var maintenanceReport: ServerMaintenanceReport? = nil
    @State private var isRebootConfirmPresented: Bool = false

    public init(appState: MacAppState) {
        self.appState = appState
        let defaultHost = appState.selectedProfile?.endpointHost ?? ""
        self._host = State(initialValue: defaultHost)
    }

    public var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                HStack {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("SERVER MANAGER (SSH)")
                            .font(.system(size: 20, weight: .bold))
                            .foregroundColor(.white)
                        Text("Provision AmneziaWG 3.1, inspect Docker status, and create or revoke VPN users over SSH")
                            .font(.system(size: 12))
                            .foregroundColor(.secondary)
                    }
                    Spacer()
                    if serverStatus != nil {
                        Button("Disconnect SSH") {
                            serverStatus = nil
                            clients = []
                            activeCredentials = nil
                            createdBundle = nil
                        }
                        .buttonStyle(.bordered)
                    }
                }

                if let status = serverStatus {
                    connectedStatusSection(status)
                    maintenanceAndUpdatesSection(status)
                    if let report = maintenanceReport {
                        maintenanceReportSection(report)
                    }
                    if let bundle = createdBundle {
                        createdBundleBanner(bundle)
                    }
                    if status.isContainerRunning {
                        clientsManagementSection(status)
                    }
                } else {
                    loginFormSection
                    if !savedServers.isEmpty {
                        savedServersSection
                    }
                }
            }
            .padding(24)
            .frame(maxWidth: 680)
        }
        .onAppear {
            savedServers = SshCredentialsStorage.shared.loadCredentials()
            if host.isEmpty, let first = savedServers.first {
                applySavedCredentials(first)
            }
        }
        .alert("SSH Server Manager", isPresented: Binding(
            get: { errorMessage != nil },
            set: { if !$0 { errorMessage = nil } }
        )) {
            Button("OK", role: .cancel) { errorMessage = nil }
        } message: {
            if let msg = errorMessage { Text(msg) }
        }
        .confirmationDialog("Reboot Remote Server?", isPresented: $isRebootConfirmPresented) {
            Button("Reboot Server Now", role: .destructive) {
                rebootRemoteServer()
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("This will restart your VPS (\(serverStatus?.host ?? host)).")
        }
    }

    // MARK: - Login Form

    private var loginFormSection: some View {
        MacGlassCard {
            VStack(alignment: .leading, spacing: 14) {
                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("Server IP / Hostname")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(.secondary)
                        TextField("94.138.209.154", text: $host)
                            .textFieldStyle(.roundedBorder)
                    }

                    VStack(alignment: .leading, spacing: 4) {
                        Text("Port")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(.secondary)
                        TextField("22", text: $portText)
                            .textFieldStyle(.roundedBorder)
                            .frame(width: 72)
                    }

                    VStack(alignment: .leading, spacing: 4) {
                        Text("Username")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(.secondary)
                        TextField("root", text: $username)
                            .textFieldStyle(.roundedBorder)
                            .frame(width: 120)
                    }
                }

                Picker("Authentication", selection: $usePrivateKey) {
                    Text("Password").tag(false)
                    Text("SSH Private Key").tag(true)
                }
                .pickerStyle(.segmented)

                if usePrivateKey {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("SSH Private Key (PEM / OpenSSH)")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(.secondary)
                        TextEditor(text: $privateKeyPem)
                            .font(.system(size: 11, design: .monospaced))
                            .frame(height: 90)
                            .cornerRadius(6)
                    }
                } else {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("SSH Password")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(.secondary)
                        SecureField("Enter root / sudo password", text: $password)
                            .textFieldStyle(.roundedBorder)
                    }
                }

                HStack {
                    Toggle("Remember Server Credentials", isOn: $saveCredentials)
                        .font(.system(size: 12))

                    Spacer()

                    Button(action: connectToServer) {
                        HStack(spacing: 6) {
                            if isConnecting {
                                ProgressView().controlSize(.small)
                            }
                            Text(isConnecting ? "Connecting..." : "Connect via SSH")
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.green)
                    .disabled(!canConnect || isConnecting)
                }
            }
            .padding(18)
        }
    }

    private var canConnect: Bool {
        let h = host.trimmingCharacters(in: .whitespacesAndNewlines)
        let u = username.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !h.isEmpty && !u.isEmpty else { return false }
        return usePrivateKey ? !privateKeyPem.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty : !password.isEmpty
    }

    private var savedServersSection: some View {
        MacGlassCard {
            VStack(alignment: .leading, spacing: 10) {
                Text("SAVED SSH SERVERS")
                    .font(.system(size: 11, weight: .bold))
                    .foregroundColor(.secondary)

                ForEach(savedServers) { item in
                    HStack {
                        Image(systemName: "terminal.fill")
                            .foregroundColor(.green)
                        Text("\(item.username)@\(item.host):\(item.port)")
                            .font(.system(size: 13, weight: .semibold, design: .monospaced))
                        Spacer()
                        Button("Connect") {
                            applySavedCredentials(item)
                            connectToServer()
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(.green)
                        .controlSize(.small)

                        Button(role: .destructive) {
                            SshCredentialsStorage.shared.delete(id: item.id)
                            savedServers = SshCredentialsStorage.shared.loadCredentials()
                        } label: {
                            Image(systemName: "trash")
                        }
                        .buttonStyle(.borderless)
                    }
                }
            }
            .padding(16)
        }
    }

    // MARK: - Connected Status & Actions

    private func connectedStatusSection(_ status: AmneziaServerStatus) -> some View {
        MacGlassCard {
            VStack(alignment: .leading, spacing: 14) {
                HStack {
                    Label("VPS: \(status.host) (\(status.osDescription))", systemImage: "server.rack")
                        .font(.system(size: 14, weight: .bold))
                        .foregroundColor(.green)

                    Spacer()

                    if !status.isContainerRunning {
                        Button(status.activeContainerName == nil ? "Install AmneziaWG 3.1" : "Start Container") {
                            provisionOrStartContainer()
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(.green)
                        .disabled(isBusy)
                    } else {
                        Button("Restart Container") {
                            restartContainer()
                        }
                        .buttonStyle(.bordered)
                        .disabled(isBusy)
                    }

                    Button("Refresh") {
                        refreshServerState()
                    }
                    .buttonStyle(.bordered)
                    .disabled(isBusy)
                }

                HStack(spacing: 24) {
                    statItem("Container", status.activeContainerName ?? "None")
                    statItem("Status", status.isContainerRunning ? "Running" : "Stopped")
                    statItem("Port", "\(status.serverPort)/udp")
                    statItem("Subnet", "\(status.subnetAddress)/24")
                    statItem("Engine", status.awgVersion.isEmpty ? (status.awgParameters.awg3 != nil ? "AmneziaWG 3.1" : "AmneziaWG") : status.awgVersion)
                    statItem("Users", "\(clients.count)")
                    if !status.memoryUsage.isEmpty {
                        statItem("RAM", status.memoryUsage)
                    }
                    if !status.diskUsage.isEmpty {
                        statItem("Disk", status.diskUsage)
                    }
                }

                if let msg = statusMessage {
                    Text(msg)
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundColor(.green)
                }
            }
            .padding(18)
        }
    }

    private func maintenanceAndUpdatesSection(_ status: AmneziaServerStatus) -> some View {
        MacGlassCard {
            VStack(alignment: .leading, spacing: 12) {
                HStack {
                    Label("UPDATES & SERVER MAINTENANCE", systemImage: "arrow.triangle.2.circlepath.circle.fill")
                        .font(.system(size: 12, weight: .bold))
                        .foregroundColor(.orange)

                    Spacer()

                    if let actionTitle = maintenanceActionTitle {
                        HStack(spacing: 6) {
                            ProgressView().controlSize(.small)
                            Text(actionTitle)
                                .font(.system(size: 11, weight: .semibold))
                                .foregroundColor(.orange)
                        }
                    }
                }

                HStack(spacing: 10) {
                    Button(action: runAmneziaUpdate) {
                        Label("Update Amnezia (AWG 3.1)", systemImage: "shield.lefthalf.filled.badge.checkmark")
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.purple)
                    .disabled(isBusy || !status.isContainerRunning)

                    Button(action: runServerOsUpdate) {
                        Label("Update Server OS", systemImage: "arrow.down.circle.fill")
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.orange)
                    .disabled(isBusy)

                    Button(action: viewServerLogs) {
                        Label("Logs & Health", systemImage: "doc.text.magnifyingglass")
                    }
                    .buttonStyle(.bordered)
                    .disabled(isBusy)

                    Spacer()

                    Button(role: .destructive, action: {
                        isRebootConfirmPresented = true
                    }) {
                        Label("Reboot VPS", systemImage: "power")
                    }
                    .buttonStyle(.bordered)
                    .disabled(isBusy)
                }
            }
            .padding(16)
        }
    }

    private func maintenanceReportSection(_ report: ServerMaintenanceReport) -> some View {
        MacGlassCard(cornerRadius: 12, strokeColor: .orange.opacity(0.35)) {
            VStack(alignment: .leading, spacing: 10) {
                HStack {
                    Image(systemName: report.succeeded ? "checkmark.seal.fill" : "exclamationmark.triangle.fill")
                        .foregroundColor(report.succeeded ? .green : .orange)
                    Text("\(report.title): \(report.summary)")
                        .font(.system(size: 13, weight: .bold))
                    Spacer()
                    Button("Copy Output") {
                        NSPasteboard.general.clearContents()
                        NSPasteboard.general.setString(report.logOutput, forType: .string)
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.small)

                    Button("Close") {
                        maintenanceReport = nil
                    }
                    .buttonStyle(.plain)
                    .foregroundColor(.secondary)
                }

                ScrollView {
                    Text(report.logOutput)
                        .font(.system(size: 11, design: .monospaced))
                        .foregroundColor(.green.opacity(0.9))
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                .frame(maxHeight: 160)
                .padding(8)
                .background(Color.black.opacity(0.35))
                .cornerRadius(8)
            }
            .padding(16)
        }
    }

    private func createdBundleBanner(_ bundle: CreatedClientBundle) -> some View {
        MacGlassCard(cornerRadius: 12, strokeColor: .green.opacity(0.4)) {
            VStack(alignment: .leading, spacing: 10) {
                HStack {
                    Image(systemName: "checkmark.seal.fill")
                        .foregroundColor(.green)
                    Text("Created User: \(bundle.client.clientName) (\(bundle.client.ipAddress))")
                        .font(.system(size: 14, weight: .bold))
                    Spacer()
                    Button("Dismiss") { createdBundle = nil }
                        .buttonStyle(.plain)
                        .foregroundColor(.secondary)
                }

                HStack(spacing: 10) {
                    Button("Add to This Mac") {
                        appState.addProfile(bundle.profile)
                        copiedToast = "Added '\(bundle.profile.name)' to local profiles!"
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.green)

                    Button("Copy vpn:// Link") {
                        NSPasteboard.general.clearContents()
                        NSPasteboard.general.setString(bundle.vpnUrl, forType: .string)
                        copiedToast = "Copied vpn:// link to clipboard!"
                    }
                    .buttonStyle(.bordered)

                    Button("Copy .conf") {
                        NSPasteboard.general.clearContents()
                        NSPasteboard.general.setString(bundle.wgQuickConfig, forType: .string)
                        copiedToast = "Copied wg-quick config to clipboard!"
                    }
                    .buttonStyle(.bordered)

                    if let toast = copiedToast {
                        Text(toast)
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(.green)
                    }
                }
            }
            .padding(16)
        }
    }

    private func clientsManagementSection(_ status: AmneziaServerStatus) -> some View {
        MacGlassCard {
            VStack(alignment: .leading, spacing: 14) {
                HStack {
                    Text("VPN USERS / CLIENTS (\(clients.count))")
                        .font(.system(size: 12, weight: .bold))
                        .foregroundColor(.secondary)

                    Spacer()

                    TextField("New user name (e.g. Oktay iPhone)", text: $newClientName)
                        .textFieldStyle(.roundedBorder)
                        .frame(width: 220)

                    Button("Create User") {
                        createNewUser()
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.green)
                    .disabled(newClientName.trimmingCharacters(in: .whitespaces).isEmpty || isBusy)
                }

                Divider()

                if clients.isEmpty {
                    Text("No users configured yet. Enter a user name above and click 'Create User'.")
                        .font(.system(size: 12))
                        .foregroundColor(.secondary)
                } else {
                    ForEach(clients) { client in
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                HStack(spacing: 8) {
                                    Text(client.clientName)
                                        .font(.system(size: 14, weight: .bold))
                                    Text(client.ipAddress)
                                        .font(.system(size: 11, design: .monospaced))
                                        .padding(.horizontal, 6)
                                        .padding(.vertical, 2)
                                        .background(Color.purple.opacity(0.25))
                                        .foregroundColor(.purple)
                                        .clipShape(Capsule())
                                }
                                Text("\(client.formattedHandshake) • \(client.formattedTraffic)")
                                    .font(.system(size: 11, design: .monospaced))
                                    .foregroundColor(.secondary)
                            }
                            Spacer()
                            Button(role: .destructive) {
                                revokeClient(client)
                            } label: {
                                Label("Revoke", systemImage: "trash")
                            }
                            .buttonStyle(.bordered)
                            .controlSize(.small)
                            .disabled(isBusy)
                        }
                        .padding(.vertical, 4)
                    }
                }
            }
            .padding(18)
        }
    }

    private func statItem(_ label: String, _ value: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(label)
                .font(.system(size: 10))
                .foregroundColor(.secondary)
            Text(value)
                .font(.system(size: 12, weight: .bold, design: .monospaced))
        }
    }

    // MARK: - Actions

    private func applySavedCredentials(_ creds: SshCredentials) {
        host = creds.host
        portText = "\(creds.port)"
        username = creds.username
        switch creds.authMethod {
        case .password(let pwd):
            usePrivateKey = false
            password = pwd
        case .privateKey(let pem, _):
            usePrivateKey = true
            privateKeyPem = pem
        }
    }

    private func currentCredentials() -> SshCredentials {
        let h = host.trimmingCharacters(in: .whitespacesAndNewlines)
        let p = UInt16(portText.trimmingCharacters(in: .whitespacesAndNewlines)) ?? 22
        let u = username.trimmingCharacters(in: .whitespacesAndNewlines)
        let auth: SshAuthMethod = usePrivateKey
            ? .privateKey(pem: privateKeyPem, passphrase: nil)
            : .password(password)
        return SshCredentials(host: h, port: p, username: u, authMethod: auth)
    }

    private func connectToServer() {
        let creds = currentCredentials()
        isConnecting = true
        errorMessage = nil
        statusMessage = nil

        Task {
            do {
                let mgr = AmneziaServerManager(credentials: creds)
                let status = try await mgr.inspectServer()
                var clientList = [AmneziaRemoteClient]()
                if status.isContainerRunning, let container = status.activeContainerName {
                    clientList = (try? await mgr.listClients(containerName: container)) ?? []
                }
                if saveCredentials {
                    SshCredentialsStorage.shared.save(creds)
                    savedServers = SshCredentialsStorage.shared.loadCredentials()
                }
                self.activeCredentials = creds
                self.serverStatus = status
                self.clients = clientList
                self.isConnecting = false
            } catch {
                self.isConnecting = false
                self.errorMessage = error.localizedDescription
            }
        }
    }

    private func refreshServerState() {
        guard let creds = activeCredentials else { return }
        isBusy = true

        Task {
            do {
                let mgr = AmneziaServerManager(credentials: creds)
                let status = try await mgr.inspectServer()
                var clientList = [AmneziaRemoteClient]()
                if status.isContainerRunning, let container = status.activeContainerName {
                    clientList = (try? await mgr.listClients(containerName: container)) ?? []
                }
                self.serverStatus = status
                self.clients = clientList
                self.isBusy = false
            } catch {
                self.isBusy = false
                self.errorMessage = error.localizedDescription
            }
        }
    }

    private func provisionOrStartContainer() {
        guard let creds = activeCredentials else { return }
        isBusy = true
        statusMessage = "Provisioning / starting AmneziaWG 3.1 container..."

        Task {
            do {
                let mgr = AmneziaServerManager(credentials: creds)
                let status = try await mgr.provisionAmneziaWg31Server()
                let clientList = (try? await mgr.listClients(containerName: status.activeContainerName)) ?? []
                self.serverStatus = status
                self.clients = clientList
                self.statusMessage = "AmneziaWG 3.1 container is running."
                self.isBusy = false
            } catch {
                self.isBusy = false
                self.errorMessage = error.localizedDescription
            }
        }
    }

    private func restartContainer() {
        guard let creds = activeCredentials else { return }
        isBusy = true
        statusMessage = "Restarting container..."

        Task {
            do {
                let mgr = AmneziaServerManager(credentials: creds)
                try await mgr.restartContainer(containerName: serverStatus?.activeContainerName)
                let status = try await mgr.inspectServer()
                let clientList = (try? await mgr.listClients(containerName: status.activeContainerName)) ?? []
                self.serverStatus = status
                self.clients = clientList
                self.statusMessage = "Container restarted."
                self.isBusy = false
            } catch {
                self.isBusy = false
                self.errorMessage = error.localizedDescription
            }
        }
    }

    private func createNewUser() {
        guard let creds = activeCredentials else { return }
        let name = newClientName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty else { return }
        isBusy = true
        copiedToast = nil

        Task {
            do {
                let mgr = AmneziaServerManager(credentials: creds)
                let bundle = try await mgr.createClient(
                    clientName: name,
                    containerName: serverStatus?.activeContainerName,
                    serverDescription: name
                )
                let updatedClients = (try? await mgr.listClients(containerName: serverStatus?.activeContainerName)) ?? []
                self.clients = updatedClients
                self.serverStatus?.clientCount = updatedClients.count
                self.newClientName = ""
                self.createdBundle = bundle
                self.statusMessage = "Created user '\(name)' (\(bundle.client.ipAddress))"
                self.isBusy = false
            } catch {
                self.isBusy = false
                self.errorMessage = error.localizedDescription
            }
        }
    }

    private func revokeClient(_ client: AmneziaRemoteClient) {
        guard let creds = activeCredentials else { return }
        isBusy = true

        Task {
            do {
                let mgr = AmneziaServerManager(credentials: creds)
                try await mgr.revokeClient(clientId: client.clientId, containerName: serverStatus?.activeContainerName)
                let updatedClients = (try? await mgr.listClients(containerName: serverStatus?.activeContainerName)) ?? []
                self.clients = updatedClients
                self.serverStatus?.clientCount = updatedClients.count
                self.statusMessage = "Revoked user '\(client.clientName)'"
                self.isBusy = false
            } catch {
                self.isBusy = false
                self.errorMessage = error.localizedDescription
            }
        }
    }

    private func runAmneziaUpdate() {
        guard let creds = activeCredentials else { return }
        isBusy = true
        maintenanceActionTitle = "Updating AmneziaWG..."

        Task {
            do {
                let mgr = AmneziaServerManager(credentials: creds, timeout: 60)
                let report = try await mgr.updateAmneziaContainer(containerName: serverStatus?.activeContainerName)
                let status = try await mgr.inspectServer()
                let updatedClients = (try? await mgr.listClients(containerName: status.activeContainerName)) ?? []
                self.serverStatus = status
                self.clients = updatedClients
                self.statusMessage = report.summary
                self.maintenanceReport = report
                self.maintenanceActionTitle = nil
                self.isBusy = false
            } catch {
                self.maintenanceActionTitle = nil
                self.isBusy = false
                self.errorMessage = error.localizedDescription
            }
        }
    }

    private func runServerOsUpdate() {
        guard let creds = activeCredentials else { return }
        isBusy = true
        maintenanceActionTitle = "Updating Server OS..."

        Task {
            do {
                let mgr = AmneziaServerManager(credentials: creds, timeout: 120)
                let report = try await mgr.updateServerPackages()
                let status = try await mgr.inspectServer()
                self.serverStatus = status
                self.statusMessage = report.summary
                self.maintenanceReport = report
                self.maintenanceActionTitle = nil
                self.isBusy = false
            } catch {
                self.maintenanceActionTitle = nil
                self.isBusy = false
                self.errorMessage = error.localizedDescription
            }
        }
    }

    private func viewServerLogs() {
        guard let creds = activeCredentials else { return }
        isBusy = true
        maintenanceActionTitle = "Fetching logs..."

        Task {
            do {
                let mgr = AmneziaServerManager(credentials: creds)
                let report = try await mgr.fetchServerLogs(containerName: serverStatus?.activeContainerName)
                self.maintenanceReport = report
                self.maintenanceActionTitle = nil
                self.isBusy = false
            } catch {
                self.maintenanceActionTitle = nil
                self.isBusy = false
                self.errorMessage = error.localizedDescription
            }
        }
    }

    private func rebootRemoteServer() {
        guard let creds = activeCredentials else { return }
        isBusy = true
        maintenanceActionTitle = "Rebooting VPS..."

        Task {
            let mgr = AmneziaServerManager(credentials: creds)
            try? await mgr.rebootServer()
            self.maintenanceActionTitle = nil
            self.isBusy = false
            self.statusMessage = "Reboot signal sent to \(creds.host). Wait ~30-60 seconds, then click Refresh."
        }
    }
}

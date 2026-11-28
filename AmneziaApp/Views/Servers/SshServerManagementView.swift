import SwiftUI
import CoreImage.CIFilterBuiltins
import AmneziaCore
#if canImport(UIKit)
import UIKit
#endif

public struct SshServerManagementView: View {
    @ObservedObject var appState: AppState
    @Environment(\.dismiss) private var dismiss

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

    // User Creation Modal
    @State private var isCreateUserSheetPresented: Bool = false
    @State private var newClientName: String = ""
    @State private var createdBundle: CreatedClientBundle? = nil

    // Server Updates & Maintenance State
    @State private var maintenanceActionTitle: String? = nil
    @State private var maintenanceReport: ServerMaintenanceReport? = nil
    @State private var isRebootConfirmPresented: Bool = false

    public init(appState: AppState, initialHost: String? = nil) {
        self.appState = appState
        let defaultHost = initialHost ?? appState.selectedProfile?.endpointHost ?? ""
        self._host = State(initialValue: defaultHost)
    }

    public var body: some View {
        NavigationStack {
            ZStack {
                Color.black.ignoresSafeArea()

                ScrollView(showsIndicators: false) {
                    VStack(spacing: 18) {
                        if let status = serverStatus {
                            connectedHeaderCard(status)
                            containerActionsCard(status)
                            updatesAndMaintenanceCard(status)
                            if status.isContainerRunning {
                                clientsSectionCard(status)
                            }
                        } else {
                            sshLoginFormCard
                            if !savedServers.isEmpty {
                                savedServersSection
                            }
                        }
                        Spacer(minLength: 28)
                    }
                    .padding(.horizontal, 20)
                    .padding(.top, 14)
                }
            }
            .navigationTitle("Server Manager (SSH)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    if serverStatus != nil {
                        Button("Disconnect") {
                            serverStatus = nil
                            clients = []
                            activeCredentials = nil
                        }
                        .foregroundColor(.orange)
                    }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") {
                        dismiss()
                    }
                    .foregroundColor(.white)
                }
            }
            .onAppear {
                savedServers = SshCredentialsStorage.shared.loadCredentials()
                if host.isEmpty, let first = savedServers.first {
                    applySavedCredentials(first)
                }
            }
            .sheet(isPresented: $isCreateUserSheetPresented) {
                createUserSheet
            }
            .sheet(item: Binding(
                get: { createdBundle.map { CreatedBundleSheetItem(bundle: $0) } },
                set: { if $0 == nil { createdBundle = nil } }
            )) { item in
                CreatedClientShareSheet(appState: appState, bundle: item.bundle)
            }
            .sheet(item: Binding(
                get: { maintenanceReport.map { MaintenanceReportSheetItem(report: $0) } },
                set: { if $0 == nil { maintenanceReport = nil } }
            )) { item in
                ServerMaintenanceLogSheet(report: item.report)
            }
            .confirmationDialog(
                "Reboot Remote Server?",
                isPresented: $isRebootConfirmPresented,
                titleVisibility: .visible
            ) {
                Button("Reboot Server Now", role: .destructive) {
                    rebootRemoteServer()
                }
                Button("Cancel", role: .cancel) {}
            } message: {
                Text("This will restart your VPS (\(serverStatus?.host ?? host)). Active VPN connections will briefly reconnect once the server boots back up.")
            }
            .alert("SSH Server Manager", isPresented: Binding(
                get: { errorMessage != nil },
                set: { if !$0 { errorMessage = nil } }
            )) {
                Button("OK", role: .cancel) { errorMessage = nil }
            } message: {
                if let msg = errorMessage { Text(msg) }
            }
        }
    }

    // MARK: - 1. SSH Login Card

    private var sshLoginFormCard: some View {
        GlassCard {
            VStack(alignment: .leading, spacing: 14) {
                HStack {
                    Label("CONNECT TO SERVER (SSH)", systemImage: "terminal.fill")
                        .font(.system(size: 11, weight: .bold, design: .rounded))
                        .tracking(1)
                        .foregroundColor(.green)
                    Spacer()
                }

                Text("Connect directly to your Linux VPS via SSH to install AmneziaWG 3.1, manage the Docker container, and create or revoke VPN users.")
                    .font(.system(size: 12))
                    .foregroundColor(.secondary)

                HStack(spacing: 10) {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("Server IP / Host")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(.secondary)
                        TextField("94.138.209.154", text: $host)
                            .font(.system(size: 14, design: .monospaced))
                            .padding(10)
                            .background(Color.white.opacity(0.07))
                            .cornerRadius(10)
                            .foregroundColor(.white)
                            .autocorrectionDisabled()
                            #if os(iOS)
                            .textInputAutocapitalization(.never)
                            #endif
                    }

                    VStack(alignment: .leading, spacing: 4) {
                        Text("SSH Port")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(.secondary)
                        TextField("22", text: $portText)
                            .font(.system(size: 14, design: .monospaced))
                            .frame(width: 72)
                            .padding(10)
                            .background(Color.white.opacity(0.07))
                            .cornerRadius(10)
                            .foregroundColor(.white)
                            #if os(iOS)
                            .keyboardType(.numberPad)
                            #endif
                    }
                }

                VStack(alignment: .leading, spacing: 4) {
                    Text("Username")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundColor(.secondary)
                    TextField("root", text: $username)
                        .font(.system(size: 14, design: .monospaced))
                        .padding(10)
                        .background(Color.white.opacity(0.07))
                        .cornerRadius(10)
                        .foregroundColor(.white)
                        .autocorrectionDisabled()
                        #if os(iOS)
                        .textInputAutocapitalization(.never)
                        #endif
                }

                Picker("Authentication", selection: $usePrivateKey) {
                    Text("Password").tag(false)
                    Text("SSH Key (Ed25519)").tag(true)
                }
                .pickerStyle(.segmented)

                if usePrivateKey {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("OpenSSH Ed25519 Private Key (PEM)")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(.secondary)
                        TextEditor(text: $privateKeyPem)
                            .font(.system(size: 11, design: .monospaced))
                            .foregroundColor(.white)
                            .frame(height: 100)
                            .padding(6)
                            .scrollContentBackground(.hidden)
                            .background(Color.white.opacity(0.07))
                            .cornerRadius(10)
                    }
                } else {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("SSH Password")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(.secondary)
                        SecureField("Enter root / sudo password", text: $password)
                            .font(.system(size: 14))
                            .padding(10)
                            .background(Color.white.opacity(0.07))
                            .cornerRadius(10)
                            .foregroundColor(.white)
                    }
                }

                Toggle("Remember Server Credentials", isOn: $saveCredentials)
                    .font(.system(size: 13))
                    .foregroundColor(.white)
                    .tint(.green)

                Button(action: connectToServer) {
                    HStack(spacing: 8) {
                        if isConnecting {
                            ProgressView()
                                .tint(.black)
                            Text("Connecting via SSH...")
                        } else {
                            Image(systemName: "bolt.horizontal.circle.fill")
                            Text("Connect & Inspect Server")
                        }
                    }
                    .font(.system(size: 15, weight: .bold, design: .rounded))
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 13)
                    .background(canConnect ? Color.green : Color.gray.opacity(0.3))
                    .foregroundColor(canConnect ? .black : .secondary)
                    .cornerRadius(12)
                }
                .disabled(!canConnect || isConnecting)
            }
        }
    }

    private var canConnect: Bool {
        let h = host.trimmingCharacters(in: .whitespacesAndNewlines)
        let u = username.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !h.isEmpty && !u.isEmpty else { return false }
        if usePrivateKey {
            return !privateKeyPem.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        } else {
            return !password.isEmpty
        }
    }

    private var savedServersSection: some View {
        GlassCard {
            VStack(alignment: .leading, spacing: 10) {
                Text("SAVED SSH SERVERS")
                    .font(.system(size: 11, weight: .bold, design: .rounded))
                    .foregroundColor(.secondary)

                ForEach(savedServers) { item in
                    HStack {
                        Button(action: {
                            applySavedCredentials(item)
                            connectToServer()
                        }) {
                            HStack(spacing: 10) {
                                Image(systemName: "server.rack")
                                    .foregroundColor(.green)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text("\(item.username)@\(item.host):\(item.port)")
                                        .font(.system(size: 13, weight: .bold, design: .monospaced))
                                        .foregroundColor(.white)
                                    Text(item.authMethod.isPassword ? "Password Auth" : "SSH Private Key")
                                        .font(.system(size: 11))
                                        .foregroundColor(.secondary)
                                }
                                Spacer()
                            }
                        }
                        .buttonStyle(.plain)

                        Button(action: {
                            SshCredentialsStorage.shared.delete(id: item.id)
                            savedServers = SshCredentialsStorage.shared.loadCredentials()
                        }) {
                            Image(systemName: "trash")
                                .font(.system(size: 13))
                                .foregroundColor(.red.opacity(0.8))
                        }
                    }
                    .padding(.vertical, 4)
                }
            }
        }
    }

    // MARK: - 2. Connected Server Header & Actions

    private func connectedHeaderCard(_ status: AmneziaServerStatus) -> some View {
        GlassCard {
            VStack(alignment: .leading, spacing: 12) {
                HStack {
                    Label("VPS STATUS", systemImage: "server.rack")
                        .font(.system(size: 11, weight: .bold, design: .rounded))
                        .tracking(1)
                        .foregroundColor(.green)

                    Spacer()

                    Button(action: refreshServerState) {
                        HStack(spacing: 4) {
                            if isBusy {
                                ProgressView().scaleEffect(0.7).tint(.green)
                            } else {
                                Image(systemName: "arrow.clockwise")
                            }
                            Text("Refresh")
                        }
                        .font(.system(size: 12, weight: .bold))
                        .foregroundColor(.green)
                    }
                    .disabled(isBusy)
                }

                LazyVGrid(columns: [GridItem(.flexible()), GridItem(.flexible())], spacing: 10) {
                    infoCell(title: "Host", value: status.host)
                    infoCell(title: "OS", value: status.osDescription)
                    infoCell(title: "Container", value: status.activeContainerName ?? "Not Installed")
                    infoCell(title: "Status", value: status.isContainerRunning ? "Running" : "Stopped", color: status.isContainerRunning ? .green : .orange)
                    infoCell(title: "UDP Port", value: "\(status.serverPort)")
                    infoCell(title: "Subnet", value: "\(status.subnetAddress)/24")
                    infoCell(title: "Engine", value: status.awgVersion.isEmpty ? (status.awgParameters.awg3 != nil ? "AmneziaWG 3.1" : "AmneziaWG") : status.awgVersion)
                    infoCell(title: "Users", value: "\(clients.count)")
                    if !status.memoryUsage.isEmpty {
                        infoCell(title: "RAM Usage", value: status.memoryUsage)
                    }
                    if !status.diskUsage.isEmpty {
                        infoCell(title: "Disk Usage", value: status.diskUsage)
                    }
                    if !status.uptime.isEmpty {
                        infoCell(title: "Uptime", value: status.uptime)
                    }
                    if status.isRebootRequired {
                        infoCell(title: "Kernel Reboot", value: "Reboot Recommended", color: .orange)
                    }
                }

                if let msg = statusMessage {
                    Text(msg)
                        .font(.system(size: 12, weight: .medium))
                        .foregroundColor(.green)
                }
            }
        }
    }

    private func containerActionsCard(_ status: AmneziaServerStatus) -> some View {
        GlassCard {
            VStack(alignment: .leading, spacing: 12) {
                Text("CONTAINER MANAGEMENT")
                    .font(.system(size: 11, weight: .bold, design: .rounded))
                    .tracking(1)
                    .foregroundColor(.cyan)

                HStack(spacing: 10) {
                    if !status.isContainerRunning {
                        Button(action: provisionOrStartContainer) {
                            HStack(spacing: 6) {
                                Image(systemName: "bolt.fill")
                                Text(status.activeContainerName == nil ? "Install AmneziaWG 3.1" : "Start Container")
                            }
                            .font(.system(size: 13, weight: .bold))
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 10)
                            .background(Color.green)
                            .foregroundColor(.black)
                            .cornerRadius(10)
                        }
                        .disabled(isBusy)
                    } else {
                        Button(action: restartContainer) {
                            HStack(spacing: 6) {
                                Image(systemName: "arrow.triangle.2.circlepath")
                                Text("Restart AWG")
                            }
                            .font(.system(size: 13, weight: .bold))
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 10)
                            .background(Color.cyan.opacity(0.2))
                            .foregroundColor(.cyan)
                            .cornerRadius(10)
                        }
                        .disabled(isBusy)

                        Button(action: {
                            newClientName = ""
                            isCreateUserSheetPresented = true
                        }) {
                            HStack(spacing: 6) {
                                Image(systemName: "person.badge.plus")
                                Text("Create User")
                            }
                            .font(.system(size: 13, weight: .bold))
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 10)
                            .background(Color.green)
                            .foregroundColor(.black)
                            .cornerRadius(10)
                        }
                        .disabled(isBusy)
                    }
                }
            }
        }
    }

    // MARK: - 2b. Updates & Server Maintenance Card

    private func updatesAndMaintenanceCard(_ status: AmneziaServerStatus) -> some View {
        GlassCard {
            VStack(alignment: .leading, spacing: 12) {
                HStack {
                    Label("UPDATES & SERVER MAINTENANCE", systemImage: "arrow.triangle.2.circlepath.circle.fill")
                        .font(.system(size: 11, weight: .bold, design: .rounded))
                        .tracking(1)
                        .foregroundColor(.orange)

                    Spacer()

                    if let actionTitle = maintenanceActionTitle {
                        HStack(spacing: 6) {
                            ProgressView().scaleEffect(0.7).tint(.orange)
                            Text(actionTitle)
                                .font(.system(size: 11, weight: .semibold))
                                .foregroundColor(.orange)
                        }
                    }
                }

                Text("Update AmneziaWG container packages & AWG 3.1 config (preserving all existing users and keys), install Linux security updates, or inspect server logs.")
                    .font(.system(size: 11.5))
                    .foregroundColor(.secondary)

                HStack(spacing: 10) {
                    Button(action: runAmneziaUpdate) {
                        HStack(spacing: 6) {
                            Image(systemName: "shield.lefthalf.filled.badge.checkmark")
                            Text("Update Amnezia")
                        }
                        .font(.system(size: 13, weight: .bold))
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 11)
                        .background(Color.purple.opacity(0.28))
                        .foregroundColor(.white)
                        .overlay(
                            RoundedRectangle(cornerRadius: 10)
                                .stroke(Color.purple.opacity(0.6), lineWidth: 1)
                        )
                        .cornerRadius(10)
                    }
                    .disabled(isBusy || !status.isContainerRunning)

                    Button(action: runServerOsUpdate) {
                        HStack(spacing: 6) {
                            Image(systemName: "arrow.down.circle.fill")
                            Text("Update Server OS")
                        }
                        .font(.system(size: 13, weight: .bold))
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 11)
                        .background(Color.orange.opacity(0.22))
                        .foregroundColor(.orange)
                        .overlay(
                            RoundedRectangle(cornerRadius: 10)
                                .stroke(Color.orange.opacity(0.5), lineWidth: 1)
                        )
                        .cornerRadius(10)
                    }
                    .disabled(isBusy)
                }

                HStack(spacing: 10) {
                    Button(action: viewServerLogs) {
                        HStack(spacing: 6) {
                            Image(systemName: "doc.text.magnifyingglass")
                            Text("Container Logs & Health")
                        }
                        .font(.system(size: 12, weight: .semibold))
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 10)
                        .background(Color.white.opacity(0.08))
                        .foregroundColor(.white)
                        .cornerRadius(10)
                    }
                    .disabled(isBusy)

                    Button(action: {
                        isRebootConfirmPresented = true
                    }) {
                        HStack(spacing: 6) {
                            Image(systemName: "power")
                            Text("Reboot VPS")
                        }
                        .font(.system(size: 12, weight: .semibold))
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 10)
                        .background(Color.red.opacity(0.16))
                        .foregroundColor(.red)
                        .cornerRadius(10)
                    }
                    .disabled(isBusy)
                }
            }
        }
    }

    // MARK: - 3. Users / Clients Section

    private func clientsSectionCard(_ status: AmneziaServerStatus) -> some View {
        GlassCard {
            VStack(alignment: .leading, spacing: 14) {
                HStack {
                    Label("VPN USERS / CLIENTS (\(clients.count))", systemImage: "person.2.fill")
                        .font(.system(size: 11, weight: .bold, design: .rounded))
                        .tracking(1)
                        .foregroundColor(.purple)

                    Spacer()

                    Button(action: {
                        newClientName = ""
                        isCreateUserSheetPresented = true
                    }) {
                        HStack(spacing: 4) {
                            Image(systemName: "plus.circle.fill")
                            Text("New User")
                        }
                        .font(.system(size: 12, weight: .bold))
                        .foregroundColor(.green)
                    }
                }

                if clients.isEmpty {
                    Text("No users found in clientsTable. Tap 'Create User' to issue a new AmneziaWG 3.1 profile.")
                        .font(.system(size: 12))
                        .foregroundColor(.secondary)
                        .padding(.vertical, 8)
                } else {
                    ForEach(clients) { client in
                        VStack(alignment: .leading, spacing: 6) {
                            Divider().background(Color.white.opacity(0.1))

                            HStack(alignment: .top) {
                                VStack(alignment: .leading, spacing: 3) {
                                    HStack(spacing: 8) {
                                        Text(client.clientName)
                                            .font(.system(size: 15, weight: .bold, design: .rounded))
                                            .foregroundColor(.white)

                                        if !client.ipAddress.isEmpty {
                                            Text(client.ipAddress)
                                                .font(.system(size: 11, weight: .semibold, design: .monospaced))
                                                .padding(.horizontal, 6)
                                                .padding(.vertical, 2)
                                                .background(Color.purple.opacity(0.25))
                                                .foregroundColor(.purple)
                                                .clipShape(Capsule())
                                        }
                                    }

                                    Text("\(client.formattedHandshake) • \(client.formattedTraffic)")
                                        .font(.system(size: 11, design: .monospaced))
                                        .foregroundColor(.secondary)

                                    if !client.creationDate.isEmpty {
                                        Text("Created: \(client.creationDate)")
                                            .font(.system(size: 10))
                                            .foregroundColor(.secondary.opacity(0.8))
                                    }
                                }

                                Spacer()

                                Button(role: .destructive, action: {
                                    revokeClient(client)
                                }) {
                                    Image(systemName: "trash.fill")
                                        .font(.system(size: 13))
                                        .foregroundColor(.red)
                                        .padding(8)
                                        .background(Color.red.opacity(0.15))
                                        .clipShape(Circle())
                                }
                                .disabled(isBusy)
                            }
                        }
                    }
                }
            }
        }
    }

    // MARK: - 4. Create User Sheet

    private var createUserSheet: some View {
        NavigationStack {
            ZStack {
                Color.black.ignoresSafeArea()

                VStack(alignment: .leading, spacing: 18) {
                    Text("Create a new VPN user on \(serverStatus?.host ?? host). A fresh Curve25519 keypair and IP will be assigned in `/opt/amnezia/awg/wg0.conf` and synced live without disconnecting existing users.")
                        .font(.system(size: 13))
                        .foregroundColor(.secondary)

                    VStack(alignment: .leading, spacing: 6) {
                        Text("User / Device Name")
                            .font(.system(size: 12, weight: .bold))
                            .foregroundColor(.secondary)

                        TextField("e.g. Oktay iPhone, Living Room TV, MacBook", text: $newClientName)
                            .font(.system(size: 15))
                            .padding(12)
                            .background(Color.white.opacity(0.08))
                            .cornerRadius(12)
                            .foregroundColor(.white)
                    }

                    Button(action: createNewUser) {
                        HStack(spacing: 8) {
                            if isBusy {
                                ProgressView().tint(.black)
                                Text("Generating Keys & Syncing wg0...")
                            } else {
                                Image(systemName: "person.badge.plus")
                                Text("Create User & Generate vpn:// Config")
                            }
                        }
                        .font(.system(size: 15, weight: .bold, design: .rounded))
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 14)
                        .background(newClientName.trimmingCharacters(in: .whitespaces).isEmpty ? Color.gray.opacity(0.3) : Color.green)
                        .foregroundColor(newClientName.trimmingCharacters(in: .whitespaces).isEmpty ? .secondary : .black)
                        .cornerRadius(14)
                    }
                    .disabled(newClientName.trimmingCharacters(in: .whitespaces).isEmpty || isBusy)

                    Spacer()
                }
                .padding(20)
            }
            .navigationTitle("New VPN User")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Cancel") {
                        isCreateUserSheetPresented = false
                    }
                    .foregroundColor(.white)
                }
            }
        }
        .presentationDetents([.medium])
    }

    private func infoCell(title: String, value: String, color: Color = .white) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title)
                .font(.system(size: 10))
                .foregroundColor(.secondary)
            Text(value)
                .font(.system(size: 13, weight: .bold, design: .monospaced))
                .foregroundColor(color)
                .lineLimit(1)
                .minimumScaleFactor(0.75)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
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
                HapticFeedback.notification(type: .success)
            } catch {
                self.isConnecting = false
                self.errorMessage = error.localizedDescription
                HapticFeedback.notification(type: .error)
            }
        }
    }

    private func refreshServerState() {
        guard let creds = activeCredentials else { return }
        isBusy = true
        statusMessage = nil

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
                self.statusMessage = "AmneziaWG 3.1 container is active."
                self.isBusy = false
                HapticFeedback.notification(type: .success)
            } catch {
                self.isBusy = false
                self.errorMessage = error.localizedDescription
                HapticFeedback.notification(type: .error)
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
                HapticFeedback.notification(type: .success)
            } catch {
                self.isBusy = false
                self.errorMessage = error.localizedDescription
                HapticFeedback.notification(type: .error)
            }
        }
    }

    private func createNewUser() {
        guard let creds = activeCredentials else { return }
        let name = newClientName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty else { return }
        isBusy = true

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
                self.isBusy = false
                self.isCreateUserSheetPresented = false
                self.createdBundle = bundle
                self.statusMessage = "Created user '\(name)' (\(bundle.client.ipAddress))"
                HapticFeedback.notification(type: .success)
            } catch {
                self.isBusy = false
                self.errorMessage = error.localizedDescription
                HapticFeedback.notification(type: .error)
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
                HapticFeedback.notification(type: .warning)
            } catch {
                self.isBusy = false
                self.errorMessage = error.localizedDescription
                HapticFeedback.notification(type: .error)
            }
        }
    }

    private func runAmneziaUpdate() {
        guard let creds = activeCredentials else { return }
        isBusy = true
        maintenanceActionTitle = "Updating AmneziaWG..."
        statusMessage = nil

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
                HapticFeedback.notification(type: .success)
            } catch {
                self.maintenanceActionTitle = nil
                self.isBusy = false
                self.errorMessage = error.localizedDescription
                HapticFeedback.notification(type: .error)
            }
        }
    }

    private func runServerOsUpdate() {
        guard let creds = activeCredentials else { return }
        isBusy = true
        maintenanceActionTitle = "Updating Server OS..."
        statusMessage = nil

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
                HapticFeedback.notification(type: .success)
            } catch {
                self.maintenanceActionTitle = nil
                self.isBusy = false
                self.errorMessage = error.localizedDescription
                HapticFeedback.notification(type: .error)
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
            self.statusMessage = "Reboot signal sent to \(creds.host). Wait ~30-60 seconds, then tap Refresh."
            HapticFeedback.notification(type: .warning)
        }
    }
}

private struct MaintenanceReportSheetItem: Identifiable {
    let report: ServerMaintenanceReport
    var id: String { report.title + report.summary }
}

public struct ServerMaintenanceLogSheet: View {
    let report: ServerMaintenanceReport
    @Environment(\.dismiss) private var dismiss

    public var body: some View {
        NavigationStack {
            ZStack {
                Color.black.ignoresSafeArea()

                VStack(alignment: .leading, spacing: 14) {
                    HStack(spacing: 10) {
                        Image(systemName: report.succeeded ? "checkmark.seal.fill" : "exclamationmark.triangle.fill")
                            .foregroundColor(report.succeeded ? .green : .orange)
                            .font(.system(size: 20))

                        Text(report.summary)
                            .font(.system(size: 13, weight: .semibold))
                            .foregroundColor(.white)
                    }
                    .padding(14)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Color.white.opacity(0.08))
                    .cornerRadius(12)

                    ScrollView {
                        Text(report.logOutput.isEmpty ? "No output returned." : report.logOutput)
                            .font(.system(size: 11.5, design: .monospaced))
                            .foregroundColor(.green.opacity(0.9))
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(12)
                    }
                    .background(Color(white: 0.08))
                    .cornerRadius(12)
                    .overlay(
                        RoundedRectangle(cornerRadius: 12)
                            .stroke(Color.white.opacity(0.12), lineWidth: 1)
                    )
                }
                .padding(18)
            }
            .navigationTitle(report.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("Copy Log") {
                        #if canImport(UIKit)
                        UIPasteboard.general.string = report.logOutput
                        #endif
                        HapticFeedback.notification(type: .success)
                    }
                    .foregroundColor(.cyan)
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }
                        .foregroundColor(.white)
                }
            }
        }
    }
}

private struct CreatedBundleSheetItem: Identifiable {
    let bundle: CreatedClientBundle
    var id: String { bundle.client.clientId }
}

public struct CreatedClientShareSheet: View {
    @ObservedObject var appState: AppState
    let bundle: CreatedClientBundle
    @Environment(\.dismiss) private var dismiss
    @State private var qrImage: Image? = nil
    @State private var copiedToast: String? = nil
    @State private var addedToDevice: Bool = false

    public var body: some View {
        NavigationStack {
            ZStack {
                Color.black.ignoresSafeArea()

                ScrollView {
                    VStack(spacing: 18) {
                        GlassCard {
                            VStack(spacing: 12) {
                                if let qrImage {
                                    qrImage
                                        .interpolation(.none)
                                        .resizable()
                                        .scaledToFit()
                                        .frame(width: 210, height: 210)
                                        .padding(12)
                                        .background(Color.white)
                                        .cornerRadius(16)
                                }

                                Text(bundle.client.clientName)
                                    .font(.system(size: 18, weight: .bold, design: .rounded))
                                    .foregroundColor(.white)

                                Text("\(bundle.client.ipAddress) • \(bundle.profile.endpointString) • AmneziaWG 3.1")
                                    .font(.system(size: 12, design: .monospaced))
                                    .foregroundColor(.green)
                            }
                        }

                        // 1-Tap Import to This Device
                        Button(action: {
                            appState.addProfile(bundle.profile)
                            addedToDevice = true
                            HapticFeedback.notification(type: .success)
                        }) {
                            HStack(spacing: 8) {
                                Image(systemName: addedToDevice ? "checkmark.circle.fill" : "iphone.and.arrow.forward")
                                Text(addedToDevice ? "Added to This Device" : "Import Profile to This Device")
                            }
                            .font(.system(size: 15, weight: .bold, design: .rounded))
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 14)
                            .background(addedToDevice ? Color.green.opacity(0.3) : Color.green)
                            .foregroundColor(addedToDevice ? .green : .black)
                            .cornerRadius(14)
                        }
                        .disabled(addedToDevice)

                        HStack(spacing: 12) {
                            Button(action: {
                                #if canImport(UIKit)
                                UIPasteboard.general.string = bundle.vpnUrl
                                #endif
                                copiedToast = "Copied vpn:// URL!"
                                HapticFeedback.notification(type: .success)
                            }) {
                                Label("Copy vpn://", systemImage: "doc.on.doc")
                                    .font(.system(size: 14, weight: .semibold))
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, 13)
                                    .background(Color.white.opacity(0.14))
                                    .foregroundColor(.white)
                                    .cornerRadius(12)
                            }

                            #if canImport(UIKit)
                            ShareLink(item: bundle.vpnUrl) {
                                Label("Share", systemImage: "square.and.arrow.up")
                                    .font(.system(size: 14, weight: .semibold))
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, 13)
                                    .background(Color.purple)
                                    .foregroundColor(.white)
                                    .cornerRadius(12)
                            }
                            #endif
                        }

                        if let toast = copiedToast {
                            Text(toast)
                                .font(.system(size: 12, weight: .bold))
                                .foregroundColor(.green)
                        }
                    }
                    .padding(20)
                }
            }
            .navigationTitle("User Created")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Done") { dismiss() }
                        .foregroundColor(.white)
                }
            }
            .onAppear {
                generateQr()
            }
        }
    }

    private func generateQr() {
        let context = CIContext()
        let filter = CIFilter.qrCodeGenerator()
        filter.setValue(Data(bundle.vpnUrl.utf8), forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        if let output = filter.outputImage,
           let cgImage = context.createCGImage(output, from: output.extent) {
            #if canImport(UIKit)
            qrImage = Image(uiImage: UIImage(cgImage: cgImage))
            #endif
        }
    }
}

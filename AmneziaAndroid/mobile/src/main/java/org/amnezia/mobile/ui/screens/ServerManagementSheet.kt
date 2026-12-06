@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package org.amnezia.mobile.ui.screens

import androidx.compose.material3.AlertDialog
import org.amnezia.core.ssh.SshHostKeyChangedException
import org.amnezia.core.ssh.SshHostKeyStore
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SystemUpdateAlt
import androidx.compose.material.icons.filled.Terminal
import org.amnezia.core.ssh.ServerMaintenanceOutput
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.amnezia.core.ssh.CreatedVpnUserResult
import org.amnezia.core.ssh.QrCodeGenerator
import org.amnezia.core.ssh.RemoteServerStatus
import org.amnezia.core.ssh.RemoteVpnUser
import org.amnezia.core.ssh.SshServerCredentials
import org.amnezia.core.ssh.SshServerManager
import org.amnezia.mobile.viewmodel.MobileAppState

@Composable
fun ServerManagementSheet(
    appState: MobileAppState,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scrollState = rememberScrollState()

    val defaultHost = remember {
        appState.selectedProfile.value?.host?.takeIf { it.isNotBlank() }
            ?: appState.settings.lastSshHost
    }

    var host by remember { mutableStateOf(defaultHost) }
    var portText by remember { mutableStateOf(appState.settings.lastSshPort.toString()) }
    var username by remember { mutableStateOf(appState.settings.lastSshUsername.ifBlank { "root" }) }
    var password by remember { mutableStateOf("") }
    var privateKey by remember { mutableStateOf("") }
    var usePrivateKey by remember { mutableStateOf(false) }

    var isBusy by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var hostKeyChanged by remember { mutableStateOf(false) }
    var userToRevoke by remember { mutableStateOf<RemoteVpnUser?>(null) }

    var serverStatus by remember { mutableStateOf<RemoteServerStatus?>(null) }
    var users by remember { mutableStateOf<List<RemoteVpnUser>>(emptyList()) }
    var newUserName by remember { mutableStateOf("") }
    var createdUserResult by remember { mutableStateOf<CreatedVpnUserResult?>(null) }
    var importedToDevice by remember { mutableStateOf(false) }
    var maintenanceOutput by remember { mutableStateOf<ServerMaintenanceOutput?>(null) }
    var confirmReboot by remember { mutableStateOf(false) }

    fun currentManager(): SshServerManager {
        val cleanHost = host.trim()
        val cleanPort = portText.trim().toIntOrNull() ?: 22
        val cleanUser = username.trim().ifEmpty { "root" }
        appState.settings.lastSshHost = cleanHost
        appState.settings.lastSshPort = cleanPort
        appState.settings.lastSshUsername = cleanUser

        return SshServerManager(
            SshServerCredentials(
                host = cleanHost,
                port = cleanPort,
                username = cleanUser,
                password = password,
                privateKey = privateKey,
                usePrivateKey = usePrivateKey
            )
        )
    }

    fun connectAndLoad() {
        if (host.isBlank()) {
            errorMessage = "Please enter the server IP or hostname"
            return
        }
        isBusy = true
        errorMessage = null
        hostKeyChanged = false
        statusMessage = "Connecting to ${host.trim()} over SSH..."
        scope.launch {
            try {
                val mgr = currentManager()
                val st = mgr.inspectServer()
                serverStatus = st
                users = if (st.containerRunning && st.containerName != null) {
                    mgr.listUsers(st.containerName)
                } else {
                    emptyList()
                }
                statusMessage = null
            } catch (e: Exception) {
                hostKeyChanged = e is SshHostKeyChangedException
                errorMessage = e.localizedMessage ?: "SSH connection failed"
                statusMessage = null
            } finally {
                isBusy = false
            }
        }
    }

    fun handleCreateUser() {
        val name = newUserName.trim()
        if (name.isEmpty()) {
            errorMessage = "Please enter a name for the new user (e.g. Oktay iPhone)"
            return
        }
        isBusy = true
        errorMessage = null
        importedToDevice = false
        statusMessage = "Creating user \"$name\" & syncing AmneziaWG 3.1..."
        scope.launch {
            try {
                val mgr = currentManager()
                val res = mgr.createUser(
                    clientName = name,
                    serverDescription = name,
                    containerName = serverStatus?.containerName
                )
                createdUserResult = res
                newUserName = ""
                val st = mgr.inspectServer()
                serverStatus = st
                users = if (st.containerName != null) mgr.listUsers(st.containerName) else emptyList()
                statusMessage = "User \"$name\" created (${res.user.clientIp})"
            } catch (e: Exception) {
                errorMessage = e.localizedMessage ?: "Failed to create user"
                statusMessage = null
            } finally {
                isBusy = false
            }
        }
    }

    fun handleRevokeUser(user: RemoteVpnUser) {
        isBusy = true
        errorMessage = null
        statusMessage = "Revoking \"${user.clientName}\"..."
        scope.launch {
            try {
                val mgr = currentManager()
                mgr.revokeUser(user.clientId, serverStatus?.containerName)
                if (createdUserResult?.user?.clientId == user.clientId) {
                    createdUserResult = null
                }
                val st = mgr.inspectServer()
                serverStatus = st
                users = if (st.containerName != null) mgr.listUsers(st.containerName) else emptyList()
                statusMessage = "Removed \"${user.clientName}\""
            } catch (e: Exception) {
                errorMessage = e.localizedMessage ?: "Failed to revoke user"
                statusMessage = null
            } finally {
                isBusy = false
            }
        }
    }

    fun handleRestartContainer() {
        isBusy = true
        errorMessage = null
        statusMessage = "Restarting AmneziaWG container..."
        scope.launch {
            try {
                val mgr = currentManager()
                val st = mgr.restartContainer(serverStatus?.containerName)
                serverStatus = st
                users = if (st.containerName != null && st.containerRunning) mgr.listUsers(st.containerName) else emptyList()
                statusMessage = "Container restarted"
            } catch (e: Exception) {
                errorMessage = e.localizedMessage ?: "Failed to restart container"
                statusMessage = null
            } finally {
                isBusy = false
            }
        }
    }

    fun handleProvisionAwg31() {
        isBusy = true
        errorMessage = null
        statusMessage = "Provisioning AmneziaWG 3.1 container over SSH..."
        scope.launch {
            try {
                val mgr = currentManager()
                val st = mgr.provisionAmneziaWg31(port = serverStatus?.serverPort ?: 49691)
                serverStatus = st
                users = if (st.containerName != null && st.containerRunning) mgr.listUsers(st.containerName) else emptyList()
                statusMessage = "AmneziaWG 3.1 container is active"
            } catch (e: Exception) {
                errorMessage = e.localizedMessage ?: "Provisioning failed"
                statusMessage = null
            } finally {
                isBusy = false
            }
        }
    }

    fun handleUpdateAmnezia() {
        isBusy = true
        errorMessage = null
        statusMessage = "Updating AmneziaWG container & upgrading wg0.conf to AWG 3.1..."
        scope.launch {
            try {
                val mgr = currentManager()
                val out = mgr.updateAmneziaContainer(serverStatus?.containerName)
                maintenanceOutput = out
                out.updatedStatus?.let { st ->
                    serverStatus = st
                    users = if (st.containerName != null && st.containerRunning) mgr.listUsers(st.containerName) else emptyList()
                }
                statusMessage = if (out.success) "AmneziaWG container updated to 3.1" else "Amnezia update finished with warnings"
            } catch (e: Exception) {
                errorMessage = e.localizedMessage ?: "Amnezia update failed"
                statusMessage = null
            } finally {
                isBusy = false
            }
        }
    }

    fun handleUpdateServerOs() {
        isBusy = true
        errorMessage = null
        statusMessage = "Updating Server OS & system packages (apt/dnf/apk)..."
        scope.launch {
            try {
                val mgr = currentManager()
                val out = mgr.updateServerOs()
                maintenanceOutput = out
                out.updatedStatus?.let { serverStatus = it }
                statusMessage = if (out.success) "Server OS packages updated" else "Server OS update finished with warnings"
            } catch (e: Exception) {
                errorMessage = e.localizedMessage ?: "Server OS update failed"
                statusMessage = null
            } finally {
                isBusy = false
            }
        }
    }

    fun handleFetchLogs() {
        isBusy = true
        errorMessage = null
        statusMessage = "Fetching container logs & server health..."
        scope.launch {
            try {
                val mgr = currentManager()
                maintenanceOutput = mgr.fetchContainerLogs(serverStatus?.containerName)
                statusMessage = "Loaded server & container logs"
            } catch (e: Exception) {
                errorMessage = e.localizedMessage ?: "Failed to fetch logs"
                statusMessage = null
            } finally {
                isBusy = false
            }
        }
    }

    fun handleRebootServer() {
        isBusy = true
        errorMessage = null
        confirmReboot = false
        statusMessage = "Triggering server reboot..."
        scope.launch {
            try {
                val mgr = currentManager()
                maintenanceOutput = mgr.rebootServer()
                statusMessage = "Reboot command sent. Reconnect in ~45 seconds."
            } catch (e: Exception) {
                errorMessage = e.localizedMessage ?: "Failed to reboot server"
                statusMessage = null
            } finally {
                isBusy = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(scrollState)
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Terminal,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column {
                        Text(
                            text = "Server & User Management",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Direct SSH provisioning & AmneziaWG 3.1 user creation",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                IconButton(onClick = onDismiss) {
                    Icon(imageVector = Icons.Default.Close, contentDescription = "Close")
                }
            }

            // SSH Credentials Card
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "SSH Connection",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = host,
                            onValueChange = { host = it },
                            label = { Text("Server IP / Host") },
                            placeholder = { Text("94.138.209.154") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = portText,
                            onValueChange = { portText = it },
                            label = { Text("Port") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.width(88.dp)
                        )
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = username,
                            onValueChange = { username = it },
                            label = { Text("Username") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = !usePrivateKey,
                            onClick = { usePrivateKey = false },
                            label = { Text("Password") }
                        )
                        FilterChip(
                            selected = usePrivateKey,
                            onClick = { usePrivateKey = true },
                            label = { Text("SSH Key") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.Key,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        )
                    }

                    if (!usePrivateKey) {
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text("SSH Password") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        OutlinedTextField(
                            value = privateKey,
                            onValueChange = { privateKey = it },
                            label = { Text("PEM / OpenSSH Private Key") },
                            placeholder = { Text("-----BEGIN OPENSSH PRIVATE KEY-----...") },
                            visualTransformation = VisualTransformation.None,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(100.dp)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(
                                onClick = {
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    val clip = clipboard?.primaryClip?.getItemAt(0)?.text?.toString()
                                    if (!clip.isNullOrBlank()) privateKey = clip.trim()
                                }
                            ) {
                                Icon(imageVector = Icons.Default.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Paste key from clipboard")
                            }
                        }
                    }

                    Button(
                        onClick = { connectAndLoad() },
                        enabled = !isBusy,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(100.dp)
                    ) {
                        if (isBusy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(
                            text = if (serverStatus == null) "Connect & Inspect Server" else "Reconnect / Refresh Server",
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            if (statusMessage != null) {
                Text(
                    text = statusMessage ?: "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
            }

            userToRevoke?.let { user ->
                AlertDialog(
                    onDismissRequest = { userToRevoke = null },
                    title = { Text("Remove ${user.clientName}?") },
                    text = { Text("This user's devices lose VPN access immediately. This cannot be undone.") },
                    confirmButton = {
                        TextButton(onClick = {
                            userToRevoke = null
                            handleRevokeUser(user)
                        }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
                    },
                    dismissButton = {
                        TextButton(onClick = { userToRevoke = null }) { Text("Cancel") }
                    }
                )
            }

            if (errorMessage != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = errorMessage ?: "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        if (hostKeyChanged) {
                            TextButton(onClick = {
                                SshHostKeyStore.forget(host.trim(), portText.trim().toIntOrNull() ?: 22)
                                connectAndLoad()
                            }) {
                                Text("I reinstalled this server: trust the new key")
                            }
                        }
                    }
                }
            }

            // Server Status & Actions
            serverStatus?.let { st ->
                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Server Status (${st.host})",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = if (st.containerRunning) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.errorContainer
                                }
                            ) {
                                Text(
                                    text = if (st.containerRunning) "RUNNING • AWG ${st.protocolVersion}" else "STOPPED",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }

                        Text(
                            text = "Container: ${st.containerName ?: "None"}  •  UDP Port: ${st.serverPort}  •  Subnet: ${st.subnetAddress}/24",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        val healthParts = buildList {
                            if (st.osName.isNotBlank()) add(st.osName)
                            if (st.uptimeText.isNotBlank()) add(st.uptimeText)
                            if (st.memoryUsageText.isNotBlank()) add("RAM ${st.memoryUsageText}")
                            if (st.diskUsageText.isNotBlank()) add("Disk ${st.diskUsageText}")
                        }
                        if (healthParts.isNotEmpty()) {
                            Text(
                                text = healthParts.joinToString("  •  "),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        if (st.rebootRequired) {
                            Text(
                                text = "System reboot required after recent OS updates (/var/run/reboot-required)",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (st.containerName != null) {
                                OutlinedButton(
                                    onClick = { handleRestartContainer() },
                                    enabled = !isBusy,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(imageVector = Icons.Default.RestartAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Restart")
                                }
                            }
                            OutlinedButton(
                                onClick = { handleProvisionAwg31() },
                                enabled = !isBusy,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(imageVector = Icons.Default.Build, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(if (st.containerName == null) "Install AWG 3.1" else "Repair AWG 3.1")
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                        Text(
                            text = "Updates & Server Maintenance",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { handleUpdateAmnezia() },
                                enabled = !isBusy && st.containerName != null,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(imageVector = Icons.Default.SystemUpdateAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Update Amnezia")
                            }
                            OutlinedButton(
                                onClick = { handleUpdateServerOs() },
                                enabled = !isBusy,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(imageVector = Icons.Default.SystemUpdateAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Update Server OS")
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { handleFetchLogs() },
                                enabled = !isBusy,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(imageVector = Icons.Default.Terminal, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Logs & Health")
                            }
                            if (!confirmReboot) {
                                OutlinedButton(
                                    onClick = { confirmReboot = true },
                                    enabled = !isBusy,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(imageVector = Icons.Default.PowerSettingsNew, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Reboot VPS")
                                }
                            } else {
                                Button(
                                    onClick = { handleRebootServer() },
                                    enabled = !isBusy,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.error,
                                        contentColor = MaterialTheme.colorScheme.onError
                                    ),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Confirm Reboot")
                                }
                            }
                        }

                        maintenanceOutput?.let { out ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(10.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = out.title,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = if (out.success) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                                        )
                                        TextButton(onClick = { maintenanceOutput = null }) {
                                            Text("Clear", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                    Text(
                                        text = out.logOutput.takeLast(1600),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }

                // Create User Section ("User Oluşturma")
                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.PersonAdd,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Create New VPN User",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = newUserName,
                                onValueChange = { newUserName = it },
                                label = { Text("User / Device Name") },
                                placeholder = { Text("e.g. Oktay iPhone, Living Room TV") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            Button(
                                onClick = { handleCreateUser() },
                                enabled = !isBusy && st.containerRunning
                            ) {
                                Icon(imageVector = Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Create")
                            }
                        }

                        // Newly Created User Share / QR / Import Box
                        createdUserResult?.let { created ->
                            HorizontalDivider()
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "Ready: ${created.user.clientName} (${created.user.clientIp})",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary
                                )

                                val qrBitmap = remember(created.vpnUrl) {
                                    QrCodeGenerator.generateQrBitmap(created.vpnUrl, 440)
                                }
                                qrBitmap?.let { bmp ->
                                    Image(
                                        bitmap = bmp.asImageBitmap(),
                                        contentDescription = "User VPN QR Code",
                                        modifier = Modifier
                                            .size(180.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(androidx.compose.ui.graphics.Color.White)
                                            .padding(6.dp)
                                    )
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = {
                                            appState.addProfile(created.profile)
                                            importedToDevice = true
                                        },
                                        enabled = !importedToDevice,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(
                                            imageVector = if (importedToDevice) Icons.Default.Check else Icons.Default.Download,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(if (importedToDevice) "Added to App" else "Add to Device")
                                    }

                                    OutlinedButton(
                                        onClick = {
                                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            // The link holds the private key: mark it sensitive so Android 13+ hides the preview.
                                            val clip = ClipData.newPlainText("VPN config", created.vpnUrl).apply {
                                                description.extras = android.os.PersistableBundle().apply {
                                                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                                                }
                                            }
                                            clipboard?.setPrimaryClip(clip)
                                            statusMessage = "Copied vpn:// link to clipboard"
                                        }
                                    ) {
                                        Icon(imageVector = Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Copy Link")
                                    }

                                    IconButton(
                                        onClick = {
                                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(Intent.EXTRA_SUBJECT, "${created.user.clientName} - AWG 3.1 Config")
                                                putExtra(Intent.EXTRA_TEXT, created.vpnUrl)
                                            }
                                            context.startActivity(Intent.createChooser(shareIntent, "Share VPN Config"))
                                        }
                                    ) {
                                        Icon(imageVector = Icons.Default.Share, contentDescription = "Share")
                                    }
                                }
                            }
                        }
                    }
                }

                // Existing Users List
                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Configured Users (${users.size})",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            IconButton(
                                onClick = { connectAndLoad() },
                                enabled = !isBusy,
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(imageVector = Icons.Default.Refresh, contentDescription = "Refresh users", modifier = Modifier.size(18.dp))
                            }
                        }

                        if (users.isEmpty()) {
                            Text(
                                text = "No users found in clientsTable / wg0.conf.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            users.forEachIndexed { index, user ->
                                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Surface(
                                        modifier = Modifier.size(36.dp),
                                        shape = CircleShape,
                                        color = if (user.isRecentlyActive) {
                                            MaterialTheme.colorScheme.primaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainerHigh
                                        }
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                imageVector = Icons.Default.Person,
                                                contentDescription = null,
                                                tint = if (user.isRecentlyActive) {
                                                    MaterialTheme.colorScheme.onPrimaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                },
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }

                                    Spacer(modifier = Modifier.width(10.dp))

                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = user.clientName,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = user.clientIp,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                        Text(
                                            text = "${user.formattedTraffic}  •  Handshake: ${user.formattedHandshakeAge}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }

                                    IconButton(
                                        onClick = { userToRevoke = user },
                                        enabled = !isBusy
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Delete,
                                            contentDescription = "Revoke user",
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

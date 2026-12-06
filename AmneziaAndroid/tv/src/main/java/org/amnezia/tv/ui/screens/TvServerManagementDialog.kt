package org.amnezia.tv.ui.screens

import org.amnezia.core.ssh.SshHostKeyChangedException
import org.amnezia.core.ssh.SshHostKeyStore
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.SystemUpdateAlt
import androidx.compose.material.icons.filled.Terminal
import org.amnezia.core.ssh.ServerMaintenanceOutput
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import org.amnezia.core.ssh.CreatedVpnUserResult
import org.amnezia.core.ssh.QrCodeGenerator
import org.amnezia.core.ssh.RemoteServerStatus
import org.amnezia.core.ssh.RemoteVpnUser
import org.amnezia.core.ssh.SshServerCredentials
import org.amnezia.core.ssh.SshServerManager
import org.amnezia.tv.ui.components.TvFocusableButton
import org.amnezia.tv.ui.components.TvFocusableCard
import org.amnezia.tv.ui.theme.ConnectingOrange
import org.amnezia.tv.ui.theme.CyberGreen
import org.amnezia.tv.ui.theme.ErrorRed
import org.amnezia.tv.ui.theme.NeonCyan
import org.amnezia.tv.ui.theme.SurfaceBorder
import org.amnezia.tv.ui.theme.SurfaceCard
import org.amnezia.tv.ui.theme.SurfaceDark
import org.amnezia.tv.ui.theme.TextPrimary
import org.amnezia.tv.ui.theme.TextSecondary
import org.amnezia.tv.viewmodel.TvAppState

@Composable
fun TvServerManagementDialog(
    appState: TvAppState,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val clipboardManager = LocalClipboardManager.current

    val defaultHost = remember {
        appState.selectedProfile.value?.host?.takeIf { it.isNotBlank() }
            ?: appState.settings.lastSshHost
    }

    var host by remember { mutableStateOf(defaultHost) }
    var hostKeyChanged by remember { mutableStateOf(false) }
    // Destructive actions need a second OK press: "reboot" or "revoke:<clientId>".
    var pendingConfirm by remember { mutableStateOf<String?>(null) }
    var portText by remember { mutableStateOf(appState.settings.lastSshPort.toString()) }
    var username by remember { mutableStateOf(appState.settings.lastSshUsername.ifBlank { "root" }) }
    var password by remember { mutableStateOf("") }

    var isBusy by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }

    var serverStatus by remember { mutableStateOf<RemoteServerStatus?>(null) }
    var users by remember { mutableStateOf<List<RemoteVpnUser>>(emptyList()) }
    var newUserName by remember { mutableStateOf("") }
    var createdResult by remember { mutableStateOf<CreatedVpnUserResult?>(null) }
    var importedToTv by remember { mutableStateOf(false) }
    var maintenanceOutput by remember { mutableStateOf<ServerMaintenanceOutput?>(null) }

    fun buildManager(): SshServerManager {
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
                password = password
            )
        )
    }

    fun connectAndInspect() {
        if (host.isBlank()) {
            errorText = "Enter server IP / hostname first"
            return
        }
        isBusy = true
        errorText = null
        statusText = "Connecting to ${host.trim()} via SSH..."
        // The user confirmed a reinstalled server: forget its old key before reconnecting.
        if (hostKeyChanged) {
            SshHostKeyStore.forget(host.trim(), portText.trim().toIntOrNull() ?: 22)
            hostKeyChanged = false
        }
        scope.launch {
            try {
                val mgr = buildManager()
                val st = mgr.inspectServer()
                serverStatus = st
                users = if (st.containerName != null && st.containerRunning) {
                    mgr.listUsers(st.containerName)
                } else {
                    emptyList()
                }
                statusText = "Connected to ${st.host} (${st.containerName ?: "no container"})"
            } catch (e: Exception) {
                hostKeyChanged = e is SshHostKeyChangedException
                errorText = e.localizedMessage ?: "SSH connection failed"
                statusText = null
            } finally {
                isBusy = false
            }
        }
    }

    fun createNewUser() {
        val name = newUserName.trim()
        if (name.isEmpty()) {
            errorText = "Enter a user name (e.g. Living Room TV, Oktay Phone)"
            return
        }
        isBusy = true
        errorText = null
        importedToTv = false
        statusText = "Creating user \"$name\" on server..."
        scope.launch {
            try {
                val mgr = buildManager()
                val res = mgr.createUser(
                    clientName = name,
                    serverDescription = name,
                    containerName = serverStatus?.containerName
                )
                createdResult = res
                newUserName = ""
                val st = mgr.inspectServer()
                serverStatus = st
                users = if (st.containerName != null) mgr.listUsers(st.containerName) else emptyList()
                statusText = "Created user \"$name\" (${res.user.clientIp})"
            } catch (e: Exception) {
                errorText = e.localizedMessage ?: "Failed to create user"
                statusText = null
            } finally {
                isBusy = false
            }
        }
    }

    fun revokeUser(user: RemoteVpnUser) {
        isBusy = true
        errorText = null
        statusText = "Revoking ${user.clientName}..."
        scope.launch {
            try {
                val mgr = buildManager()
                mgr.revokeUser(user.clientId, serverStatus?.containerName)
                if (createdResult?.user?.clientId == user.clientId) {
                    createdResult = null
                }
                val st = mgr.inspectServer()
                serverStatus = st
                users = if (st.containerName != null) mgr.listUsers(st.containerName) else emptyList()
                statusText = "Removed ${user.clientName}"
            } catch (e: Exception) {
                errorText = e.localizedMessage ?: "Failed to revoke user"
                statusText = null
            } finally {
                isBusy = false
            }
        }
    }

    fun restartContainer() {
        isBusy = true
        errorText = null
        statusText = "Restarting AmneziaWG container..."
        scope.launch {
            try {
                val mgr = buildManager()
                val st = mgr.restartContainer(serverStatus?.containerName)
                serverStatus = st
                users = if (st.containerName != null && st.containerRunning) mgr.listUsers(st.containerName) else emptyList()
                statusText = "Container restarted"
            } catch (e: Exception) {
                errorText = e.localizedMessage ?: "Failed to restart container"
                statusText = null
            } finally {
                isBusy = false
            }
        }
    }

    fun provisionAwg31() {
        isBusy = true
        errorText = null
        statusText = "Provisioning AmneziaWG 3.1 container..."
        scope.launch {
            try {
                val mgr = buildManager()
                val st = mgr.provisionAmneziaWg31(port = serverStatus?.serverPort ?: 49691)
                serverStatus = st
                users = if (st.containerName != null && st.containerRunning) mgr.listUsers(st.containerName) else emptyList()
                statusText = "AmneziaWG 3.1 provisioned & running"
            } catch (e: Exception) {
                errorText = e.localizedMessage ?: "Provisioning failed"
                statusText = null
            } finally {
                isBusy = false
            }
        }
    }

    fun updateAmnezia() {
        isBusy = true
        errorText = null
        statusText = "Updating AmneziaWG container & AWG 3.1 config..."
        scope.launch {
            try {
                val mgr = buildManager()
                val out = mgr.updateAmneziaContainer(serverStatus?.containerName)
                maintenanceOutput = out
                out.updatedStatus?.let { st ->
                    serverStatus = st
                    users = if (st.containerName != null && st.containerRunning) mgr.listUsers(st.containerName) else emptyList()
                }
                statusText = "AmneziaWG updated to 3.1!"
            } catch (e: Exception) {
                errorText = e.localizedMessage ?: "Amnezia update failed"
                statusText = null
            } finally {
                isBusy = false
            }
        }
    }

    fun updateServerOs() {
        isBusy = true
        errorText = null
        statusText = "Updating Server OS packages..."
        scope.launch {
            try {
                val mgr = buildManager()
                val out = mgr.updateServerOs()
                maintenanceOutput = out
                out.updatedStatus?.let { serverStatus = it }
                statusText = "Server OS packages updated!"
            } catch (e: Exception) {
                errorText = e.localizedMessage ?: "Server OS update failed"
                statusText = null
            } finally {
                isBusy = false
            }
        }
    }

    fun rebootVps() {
        isBusy = true
        errorText = null
        statusText = "Rebooting server..."
        scope.launch {
            try {
                val mgr = buildManager()
                maintenanceOutput = mgr.rebootServer()
                statusText = "Reboot triggered! Reconnect in ~45s."
            } catch (e: Exception) {
                errorText = e.localizedMessage ?: "Server reboot failed"
                statusText = null
            } finally {
                isBusy = false
            }
        }
    }

    val textFieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = CyberGreen,
        unfocusedBorderColor = SurfaceBorder,
        focusedTextColor = TextPrimary,
        unfocusedTextColor = TextPrimary,
        focusedContainerColor = SurfaceCard,
        unfocusedContainerColor = SurfaceCard
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.width(860.dp),
        containerColor = SurfaceDark,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(imageVector = Icons.Default.Terminal, contentDescription = null, tint = CyberGreen, modifier = Modifier.size(22.dp))
                    Spacer(modifier = Modifier.width(10.dp))
                    Text("SSH SERVER MANAGEMENT & USER CREATION", color = TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                }
                val statusMsg = errorText ?: statusText
                if (statusMsg != null) {
                    Text(
                        text = statusMsg,
                        color = if (errorText != null) ErrorRed else if (isBusy) ConnectingOrange else CyberGreen,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        },
        text = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Left Column: SSH Connection & Container Controls
                Column(
                    modifier = Modifier.weight(0.95f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("SSH CREDENTIALS", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = host,
                            onValueChange = { host = it },
                            placeholder = { Text("Server IP", color = TextSecondary, fontSize = 11.sp) },
                            singleLine = true,
                            colors = textFieldColors,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = portText,
                            onValueChange = { portText = it },
                            placeholder = { Text("22", color = TextSecondary, fontSize = 11.sp) },
                            singleLine = true,
                            colors = textFieldColors,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.width(74.dp)
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = username,
                            onValueChange = { username = it },
                            placeholder = { Text("root", color = TextSecondary, fontSize = 11.sp) },
                            singleLine = true,
                            colors = textFieldColors,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.weight(0.8f)
                        )
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            placeholder = { Text("SSH Password", color = TextSecondary, fontSize = 11.sp) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            colors = textFieldColors,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.weight(1.2f)
                        )
                    }

                    TvFocusableButton(
                        text = when {
                            isBusy -> "WORKING..."
                            hostKeyChanged -> "TRUST NEW KEY & CONNECT"
                            serverStatus == null -> "CONNECT SSH"
                            else -> "REFRESH SERVER"
                        },
                        icon = Icons.Default.Refresh,
                        isPrimary = true,
                        onClick = { if (!isBusy) connectAndInspect() },
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                    )

                    serverStatus?.let { st ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(SurfaceCard)
                                .border(1.dp, SurfaceBorder, RoundedCornerShape(10.dp))
                                .padding(10.dp)
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "${st.containerName ?: "No Container"} • ${if (st.containerRunning) "RUNNING (AWG ${st.protocolVersion})" else "STOPPED"}",
                                    color = if (st.containerRunning) CyberGreen else ConnectingOrange,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "UDP ${st.serverPort} • Subnet ${st.subnetAddress}/24 • ${users.size} Users",
                                    color = TextSecondary,
                                    fontSize = 11.sp
                                )
                                val healthLine = listOfNotNull(
                                    st.osName.ifBlank { null },
                                    st.memoryUsageText.takeIf { it.isNotBlank() }?.let { "RAM $it" },
                                    st.diskUsageText.takeIf { it.isNotBlank() }?.let { "Disk $it" }
                                ).joinToString(" • ")
                                if (healthLine.isNotEmpty()) {
                                    Text(text = healthLine, color = TextSecondary, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TvFocusableButton(
                                        text = "UPDATE AMNEZIA",
                                        icon = Icons.Default.SystemUpdateAlt,
                                        isPrimary = true,
                                        onClick = { if (!isBusy) updateAmnezia() },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 5.dp)
                                    )
                                    TvFocusableButton(
                                        text = "UPDATE OS",
                                        icon = Icons.Default.SystemUpdateAlt,
                                        isPrimary = false,
                                        onClick = { if (!isBusy) updateServerOs() },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 5.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TvFocusableButton(
                                        text = "RESTART",
                                        icon = Icons.Default.RestartAlt,
                                        isPrimary = false,
                                        onClick = { if (!isBusy) restartContainer() },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 5.dp)
                                    )
                                    TvFocusableButton(
                                        text = if (st.containerName == null) "INSTALL 3.1" else "REPAIR 3.1",
                                        icon = Icons.Default.Build,
                                        isPrimary = false,
                                        onClick = { if (!isBusy) provisionAwg31() },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 5.dp)
                                    )
                                    TvFocusableButton(
                                        text = if (pendingConfirm == "reboot") "PRESS AGAIN TO REBOOT" else "REBOOT",
                                        icon = Icons.Default.PowerSettingsNew,
                                        isPrimary = false,
                                        onClick = {
                                            if (!isBusy) {
                                                if (pendingConfirm == "reboot") {
                                                    pendingConfirm = null
                                                    rebootVps()
                                                } else {
                                                    pendingConfirm = "reboot"
                                                }
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 5.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // Right Column: Create User & Active Users List
                Column(
                    modifier = Modifier.weight(1.25f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("CREATE USER & MANAGE CLIENTS", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = newUserName,
                            onValueChange = { newUserName = it },
                            placeholder = { Text("New user name (e.g. Living Room TV)", color = TextSecondary, fontSize = 11.sp) },
                            singleLine = true,
                            colors = textFieldColors,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.weight(1f)
                        )
                        TvFocusableButton(
                            text = "CREATE USER",
                            icon = Icons.Default.PersonAdd,
                            isPrimary = true,
                            onClick = { if (!isBusy) createNewUser() },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                        )
                    }

                    // Created user QR + 1-click import to TV
                    createdResult?.let { created ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(SurfaceCard)
                                .border(1.dp, CyberGreen.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                                .padding(10.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                val qrBmp = remember(created.vpnUrl) {
                                    QrCodeGenerator.generateQrBitmap(created.vpnUrl, 240)
                                }
                                qrBmp?.let { bmp ->
                                    Image(
                                        bitmap = bmp.asImageBitmap(),
                                        contentDescription = "User QR Code",
                                        modifier = Modifier
                                            .size(84.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(Color.White)
                                            .padding(4.dp)
                                    )
                                }
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = "Created: ${created.user.clientName} (${created.user.clientIp})",
                                        color = CyberGreen,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TvFocusableButton(
                                            text = if (importedToTv) "ADDED TO TV" else "ADD TO THIS TV",
                                            icon = if (importedToTv) Icons.Default.Check else Icons.Default.Download,
                                            isPrimary = true,
                                            onClick = {
                                                if (!importedToTv) {
                                                    appState.addProfile(created.profile)
                                                    importedToTv = true
                                                    statusText = "Added ${created.user.clientName} to TV profiles!"
                                                }
                                            },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                        )
                                        TvFocusableButton(
                                            text = "COPY LINK",
                                            icon = Icons.Default.ContentCopy,
                                            isPrimary = false,
                                            onClick = {
                                                clipboardManager.setText(AnnotatedString(created.vpnUrl))
                                                statusText = "Copied vpn:// link to clipboard"
                                            },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Existing Users List
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 120.dp, max = 210.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(SurfaceCard)
                            .border(1.dp, SurfaceBorder, RoundedCornerShape(10.dp))
                            .padding(8.dp)
                    ) {
                        if (users.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(100.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = if (serverStatus == null) {
                                        "Connect via SSH on the left to list & create VPN users"
                                    } else {
                                        "No users found in clientsTable"
                                    },
                                    color = TextSecondary,
                                    fontSize = 11.sp
                                )
                            }
                        } else {
                            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                items(users, key = { it.clientId }) { user ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Text(
                                                    text = user.clientName,
                                                    color = TextPrimary,
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Spacer(modifier = Modifier.width(8.dp))
                                                Text(
                                                    text = user.clientIp,
                                                    color = NeonCyan,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                            }
                                            Text(
                                                text = "${user.formattedTraffic} • Handshake: ${user.formattedHandshakeAge}",
                                                color = TextSecondary,
                                                fontSize = 10.sp
                                            )
                                        }

                                        TvFocusableCard(
                                            onClick = {
                                                if (!isBusy) {
                                                    val key = "revoke:${user.clientId}"
                                                    if (pendingConfirm == key) {
                                                        pendingConfirm = null
                                                        revokeUser(user)
                                                    } else {
                                                        pendingConfirm = key
                                                    }
                                                }
                                            },
                                            defaultBorderColor = ErrorRed.copy(alpha = 0.4f)
                                        ) { isFocused ->
                                            Box(
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                if (pendingConfirm == "revoke:${user.clientId}") {
                                                    Text("OK AGAIN TO DELETE", color = ErrorRed, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                                } else {
                                                    Icon(
                                                        imageVector = Icons.Default.Delete,
                                                        contentDescription = "Revoke user",
                                                        tint = if (isFocused) ErrorRed else TextSecondary,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TvFocusableButton(
                text = "CLOSE",
                isPrimary = false,
                onClick = onDismiss,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
            )
        }
    )
}

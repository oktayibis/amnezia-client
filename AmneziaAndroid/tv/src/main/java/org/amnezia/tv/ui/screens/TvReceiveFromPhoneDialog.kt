package org.amnezia.tv.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.amnezia.core.diagnostics.CrashReporter
import org.amnezia.core.ssh.QrCodeGenerator
import org.amnezia.tv.importer.PhoneImportServer
import org.amnezia.tv.ui.components.TvFocusableButton
import org.amnezia.tv.ui.theme.CyberGreen
import org.amnezia.tv.ui.theme.ErrorRed
import org.amnezia.tv.ui.theme.SurfaceDark
import org.amnezia.tv.ui.theme.TextPrimary
import org.amnezia.tv.ui.theme.TextSecondary
import org.amnezia.tv.viewmodel.TvAppState

/**
 * Shows a QR code with a one-time local URL. The phone opens it in its browser, pastes the
 * config and sends it to the TV over the home network.
 */
@Composable
fun TvReceiveFromPhoneDialog(
    appState: TvAppState,
    onDismiss: () -> Unit
) {
    var url by remember { mutableStateOf<String?>(null) }
    var startError by remember { mutableStateOf<String?>(null) }
    var importedName by remember { mutableStateOf<String?>(null) }
    val closeFocus = remember { FocusRequester() }

    DisposableEffect(Unit) {
        val server = PhoneImportServer { config ->
            // Called on the server's socket thread: import on the main thread, where app state lives.
            runBlocking(Dispatchers.Main) {
                runCatching { appState.importFromText(config) }
                    .onSuccess { importedName = it.name }
                    .onFailure { CrashReporter.recordNonFatal("PhoneImport", it, "Config sent from phone could not be imported") }
                    .isSuccess
            }
        }
        val started = runCatching { server.start() }
        url = started.getOrNull()
        if (url == null) {
            startError = "This TV is not on a Wi-Fi or Ethernet network the phone can reach."
        }
        onDispose { server.stop() }
    }

    LaunchedEffect(Unit) { runCatching { closeFocus.requestFocus() } }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SurfaceDark,
        title = { Text("Send a config from your phone", color = TextPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
                val currentUrl = url
                if (currentUrl != null) {
                    val bitmap = remember(currentUrl) { QrCodeGenerator.generateQrBitmap(currentUrl, 360) }
                    if (bitmap != null) {
                        Box(
                            modifier = Modifier
                                .size(190.dp)
                                .background(Color.White, RoundedCornerShape(10.dp))
                                .padding(8.dp)
                        ) {
                            Image(bitmap = bitmap.asImageBitmap(), contentDescription = "QR code with the link to open on your phone")
                        }
                    }
                }
                Column(modifier = Modifier.width(360.dp)) {
                    val imported = importedName
                    when {
                        imported != null -> Text(
                            "Added \"$imported\". You can send another one or close this window.",
                            color = CyberGreen, fontSize = 15.sp, fontWeight = FontWeight.SemiBold
                        )
                        startError != null -> Text(startError ?: "", color = ErrorRed, fontSize = 14.sp)
                        else -> {
                            Text("1. Connect your phone to the same Wi-Fi as this TV.", color = TextPrimary, fontSize = 14.sp)
                            Spacer(Modifier.height(6.dp))
                            Text("2. Scan the QR code with the phone camera and open the link.", color = TextPrimary, fontSize = 14.sp)
                            Spacer(Modifier.height(6.dp))
                            Text("3. Paste the vpn:// key or .conf text and tap Send.", color = TextPrimary, fontSize = 14.sp)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "If the VPN is connected and the page does not load, disconnect first.",
                        color = TextSecondary, fontSize = 12.sp
                    )
                }
            }
        },
        confirmButton = {
            TvFocusableButton(
                text = if (importedName != null) "DONE" else "CLOSE",
                onClick = onDismiss,
                modifier = Modifier.focusRequester(closeFocus),
                isPrimary = importedName != null
            )
        }
    )
}

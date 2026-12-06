package org.amnezia.tv.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.amnezia.tv.ui.theme.CyberGreen
import org.amnezia.tv.ui.theme.DarkBackground
import org.amnezia.tv.ui.theme.SurfaceCard
import org.amnezia.tv.ui.theme.TextPrimary
import org.amnezia.tv.ui.theme.TextSecondary

import org.amnezia.tv.ui.components.TvFocusableButton

const val TV_PRIVACY_POLICY_URL = "https://github.com/oktayibis/amnezia-client/blob/main/PRIVACY.md"

/** First-launch VpnService disclosure for Android TV (fits single 540dp screen, D-pad friendly). */
@Composable
fun TvPrivacyNoticeScreen(onAccept: (crashReportsEnabled: Boolean) -> Unit) {
    var sendCrashReports by remember { mutableStateOf(false) }
    val agreeFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { agreeFocus.requestFocus() } }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
            .padding(horizontal = 72.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Default.Security,
            contentDescription = null,
            tint = CyberGreen,
            modifier = Modifier.size(36.dp)
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Your Privacy Comes First",
            color = TextPrimary,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "AWG Connect TV is an independent client for your own WireGuard and AmneziaWG servers.",
            color = TextSecondary,
            fontSize = 13.sp,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(14.dp))

        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .background(SurfaceCard, RoundedCornerShape(12.dp))
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Bullet(Icons.Default.VisibilityOff, "No tracking", "No ads, no analytics, no accounts, no logs of browsing or DNS.")
            Bullet(Icons.Default.Lock, "Configs stay on this device", "Server keys stored locally and never uploaded.")
            Bullet(Icons.Default.SwapHoriz, "Traffic goes to your server only", "All traffic is routed only to the VPN server you imported.")
        }

        Spacer(modifier = Modifier.height(8.dp))
        Text(text = "Full policy: $TV_PRIVACY_POLICY_URL", color = TextSecondary.copy(alpha = 0.7f), fontSize = 11.sp)
        Spacer(modifier = Modifier.height(14.dp))

        Text(
            text = "Optional crash reports send error traces, app/OS version, device model and a random install ID " +
                "to Google Firebase Crashlytics. Never keys, server addresses or traffic. Change it later in Settings.",
            color = TextSecondary,
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 680.dp)
        )
        Spacer(modifier = Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            TvFocusableButton(
                text = if (sendCrashReports) "Crash reports: ON" else "Crash reports: OFF",
                onClick = { sendCrashReports = !sendCrashReports },
                modifier = Modifier.widthIn(min = 240.dp),
                isPrimary = false
            )
            TvFocusableButton(
                text = "I Understand & Agree",
                onClick = { onAccept(sendCrashReports) },
                modifier = Modifier
                    .widthIn(min = 280.dp)
                    .focusRequester(agreeFocus),
                isPrimary = true
            )
        }
    }
}

@Composable
private fun Bullet(icon: ImageVector, title: String, text: String) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(imageVector = icon, contentDescription = null, tint = CyberGreen, modifier = Modifier.size(18.dp))
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = "$title: ",
            color = TextPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = text,
            color = TextSecondary,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
        )
    }
}

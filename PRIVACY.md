# Privacy Policy for AWG Connect

**Effective Date:** September 12, 2026  
**Last Updated:** December 6, 2026

**AWG Connect** ("the Application") is an independent, open-source, client-only application developed by Oktay Ibis. This Privacy Policy describes how information is handled when using the Application on **Android, Android TV, iOS, and macOS**.

---

### 1. Minimal Anonymous Crash Diagnostics (No Personal Data or Traffic Logging)
AWG Connect does **not** collect, store, transmit, log, track, monetize, or share any personal information, browsing history, DNS queries, traffic content, IP addresses, VPN server configurations, or advertising identifiers.

- **No User Accounts:** You do not need to register, provide an email address, or create an account to use the Application.
- **No Analytics, Ads, or Trackers:** There are no third-party behavioral analytics frameworks, advertising SDKs, or cross-app tracking libraries embedded in the Application.
- **Zero Traffic Logging:** The developer operates no VPN or backend servers and has no access to your IP address, browsing activity, connection timestamps, or transferred data volume.
- **Basic Crash Reporting (Firebase Crashlytics):** To diagnose app crashes and non-fatal technical errors (such as UI or camera initialization failures), the Application may send minimal, anonymous crash reports via **Google Firebase Crashlytics**. These reports contain only technical crash stack traces, app version, OS version, and device model—never your VPN keys, server endpoints, SSH credentials, or network traffic. Crash data is encrypted in transit and used solely to fix bugs and improve stability.

---

### 2. Use of Android `VpnService` and Apple `NetworkExtension`
Establishing encrypted VPN tunnels to user-configured WireGuard and AmneziaWG endpoints is the **core functionality** of AWG Connect:
- **Android & Android TV (`android.net.VpnService`):** The Application uses Android's system `VpnService` API (running as a user-visible `systemExempted` foreground service while connected) solely to create a local virtual network interface (`TUN`) and encrypt/decrypt packets between your device and the VPN server endpoint you import.
- **iOS & macOS (`NetworkExtension`):** The Application uses Apple's `NEPacketTunnelProvider` framework solely to establish and manage the local system VPN tunnel.
- **No Traffic Redirection or Manipulation:** AWG Connect does not redirect or manipulate user traffic from other apps for monetization, ad injection, or analytics. All tunnel traffic is encrypted end-to-end between your device and the server you explicitly configure.

---

### 3. Local Storage of Configurations and Optional SSH Credentials
All VPN server profiles (including server addresses, ports, WireGuard/AmneziaWG cryptographic keys, preshared keys, and obfuscation parameters) as well as any optional SSH credentials entered in the self-hosted VPS Server Manager are stored **exclusively on your local device**:
- On Android and Android TV, cloud and device backups are explicitly disabled (`android:allowBackup="false"`) so private keys never leave the device via system backups.
- On iOS and macOS, configurations are stored within the Application's local sandbox / App Group container.
- Optional SSH connections connect directly from your device to the VPS IP address you specify to manage your own AmneziaWG container; credentials and commands never pass through any server controlled by the developer.

---

### 4. Device Permissions
The Application requests only the minimal system permissions required for user-initiated features:
- **VPN Permission (`BIND_VPN_SERVICE` / `NetworkExtension`):** Required to establish the encrypted WireGuard/AmneziaWG tunnel on your device.
- **Foreground Service & Notifications (Android):** Used solely to keep the active VPN tunnel alive and display a persistent connection status notification with a quick Disconnect action.
- **Camera Access (Android & iOS, optional):** Used solely in real time when you choose to scan a VPN configuration QR code. Camera frames are processed strictly on-device (via Android ML Kit / Apple Vision) and are never saved or transmitted.
- **Photo Library / File Picker (optional):** Used only when you explicitly select a `.conf`, `.vpn`, `.json`, or QR image file to import.

---

### 5. Data Retention and Deletion
Because AWG Connect stores all profiles and settings locally on your device and collects nothing externally, you have complete control over your data at all times:
- You can delete individual server profiles or saved SSH entries directly inside the Application.
- Uninstalling the Application or clearing its storage in your operating system settings permanently deletes all locally stored configurations and keys.

---

### 6. Children's Privacy
Because the Application does not collect any personal data from any user, it does not knowingly collect information from children under the age of 13 or any other age group.

---

### 7. Open Source Verification
AWG Connect is open-source software licensed under the MIT License. Anyone can inspect the complete source code to independently verify our privacy practices:  
[https://github.com/oktayibis/amnezia-client](https://github.com/oktayibis/amnezia-client)

---

### 8. Changes to This Privacy Policy
If this Privacy Policy is updated, the revised policy will be published in this document with an updated revision date.

---

### 9. Contact
If you have any questions or feedback regarding this Privacy Policy, please open an issue on GitHub:  
[https://github.com/oktayibis/amnezia-client/issues](https://github.com/oktayibis/amnezia-client/issues)

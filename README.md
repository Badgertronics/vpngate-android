<p align="center">
  <img src="app/src/main/res/drawable/ic_logo.png" alt="VPN Gate Client Logo" width="140" height="140">
</p>

<h1 align="center">🛡️ VPN Gate Client for Android</h1>

<p align="center">
  <strong>A modern, open-source Android VPN client for the <a href="https://www.vpngate.net">VPN Gate</a> Academic Experiment Project (University of Tsukuba, Japan).</strong>
</p>

<p align="center">
  <img src="demo/demo.gif" alt="VPN Gate Android Demo" width="300">
</p>

Built with **Material Design 3 (Material You)**, offering native multi-protocol support, resilient multi-tier server fetching, parallel latency testing, and automated watchdog reconnection — targeting **Android 7.0+ (API 24)**.

---

## 📥 Downloads

Grab the latest APK from the **[Releases](https://github.com/Badgertronics/vpngate-android/releases/latest)** page:

| Architecture | APK File | Notes |
| :--- | :--- | :--- |
| **ARM64 (Recommended)** | `app-arm64-v8a-release.apk` | Most modern Android phones & tablets |
| **ARMv7** | `app-armeabi-v7a-release.apk` | Older 32-bit Android devices |
| **x86_64 / x86** | `app-x86_64-release.apk` / `app-x86-release.apk` | Emulators & ChromeOS |
| **Universal** | `app-universal-release.apk` | All ABIs bundled in one APK |

---

## ✨ Features

### 🔐 1. Multi-Protocol Support
- **MS-SSTP**: Native Kotlin SSTP + PPP/MS-CHAPv2 over HTTPS/TLS (port 443) — resilient against restrictive firewalls & DPI.
- **OpenVPN**: Native `ics-openvpn` engine (`:vpnLib`) supporting embedded `.ovpn` profiles over TCP/UDP.
- **SSL-VPN (SoftEther)**: Native C++ SoftEther engine with OpenSSL (`:SoftEtherClient`) connecting to the `VPNGATE` Virtual Hub.
- **L2TP / IPsec**: Guided setup for Android 11 and below using system VPN settings; clear notice on Android 12+ (where Google removed built-in L2TP/IPsec support).

### 🌐 2. Multi-Tier Server Fetching
- **Priority 1**: Direct `servers.csv` from GitHub raw and multi-CDN mirrors (Fastly, jsDelivr, gh-proxy).
- **Priority 2**: Live VPN Gate mirror sites loaded from `mirrors.json`.
- **Priority 3**: Instant offline startup using the bundled seed cache.

### ⚡ 3. Parallel Real Latency Measurement
- **Ping All**: Concurrently measures real device-to-relay TCP round-trip latency.
- **Real-Time Progress**: Live progress indicator with instant Stop/Cancel control.
- **Preserved Latencies**: Ping results are cached across connects, disconnects, and filter changes.

### 🔎 4. Advanced Sorting & Filtering
- Filter by country with normalized names and native flag emojis.
- Filter by protocol (`SSTP`, `OpenVPN`, `SSL-VPN`, `L2TP`).
- Search by country, hostname, IP address, or operator.
- Sort by: **Recommended**, **Real Ping**, **Speed**, **VPN Gate Ping**, **Sessions**, **Uptime**, **Total Traffic**, **Country**, or **Hostname**.

### 🔄 5. Watchdog & Auto-Reconnect
- **Connectivity Watchdog**: Probes configurable endpoints (`youtube.com`, `google.com`, `cloudflare.com`, `1.1.1.1`, `8.8.8.8`, or custom hosts).
- **Configurable Threshold & Interval**: Customize probe frequency and failure count before reconnecting.
- **Auto-Reconnect**: Automatically restores dropped tunnels with backoff delay.

### 🎨 6. Modern Mobile UI (Material Design 3)
- **Servers**: Search, filter, ping, sort, and inspect relay details.
- **Connect**: Animated status ring with mascot icons, one-tap toggle, server card, protocol chips, and live Rx/Tx transfer stats.
- **Logs**: Real-time diagnostic log viewer with copy & clear actions.
- **Settings**: Theme (System, Dark, Light), timeouts, watchdog, GitHub release update check/download, and support links.

---

## 🛠️ Requirements & Building

- **Android SDK**: `compileSdk 34`, `minSdk 24` (Android 7.0+), `targetSdk 34`
- **NDK / CMake**: NDK `26.3.11579264`, CMake `3.22.1` (for `:SoftEtherClient`)
- **Java**: JDK 17
- **Gradle**: 8.10+

```bash
# Build debug APK
./gradlew :app:assembleDebug

# Build release APKs (per-ABI + universal)
./gradlew :app:assembleRelease
```

---

## ☕ Support the Project

If this app helps you stay connected and browse freely, consider buying me a coffee — any support is genuinely appreciated:

- **Bitcoin (BTC)**: `bc1q3l2gxktlc3r9f6z325d920kqhv8kwctqdyvxmh`
- **Ethereum (ETH / ERC-20)**: `0x9C2Cde3575769e104E93bC934abbfE2D883e8dCa`
- **BNB Smart Chain (BEP20)**: `0x9C2Cde3575769e104E93bC934abbfE2D883e8dCa`

---

## 📜 Credits & License

- Created and maintained by **Mr. Honey Badger ([Badgertronics](https://github.com/Badgertronics))**.
- Relay infrastructure provided by the **[VPN Gate Project](https://www.vpngate.net)** (University of Tsukuba, Japan).
- Integrates open-source GPLv3 modules from [`SoftEther-Android-Module`](https://github.com/hoang-rio/SoftEther-Android-Module) (`SoftEtherClient/`, see [`SoftEtherClient/LICENSE`](SoftEtherClient/LICENSE) and [`SoftEtherClient/THIRD_PARTY_NOTICES.md`](SoftEtherClient/THIRD_PARTY_NOTICES.md)) and [`ics-openvpn`](https://github.com/schwabe/ics-openvpn) / [`vpngate-connector`](https://github.com/hoang-rio/vpngate-connector) (`vpnLib/`, see [`vpnLib/LICENSE`](vpnLib/LICENSE) and [`vpnLib/doc/ICS-OPENVPN-LICENSE.txt`](vpnLib/doc/ICS-OPENVPN-LICENSE.txt)).
- Distributed under the **GNU General Public License v3.0 (GPLv3)** — see the root [`LICENSE`](LICENSE) file for full terms. Third-party components (including OpenSSL under Apache License 2.0) retain their respective licenses and notices. Corresponding source code for all releases is available in this repository under the matching release tags.

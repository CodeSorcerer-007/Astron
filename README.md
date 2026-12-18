<div align="center">

<img src="Logo.png" alt="Astron Logo" width="140" />

# 🪐 Astron

**High-Performance Local & Remote File Transfer for Android**

[![Platform](https://img.shields.io/badge/Platform-Android_7.0+_(API_24+)--36-3DDC84?style=flat-square&logo=android&logoColor=white)](https://android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.3.20-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Compose](https://img.shields.io/badge/Jetpack_Compose-Material_3-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white)](https://developer.android.com/jetpack/compose)
[![Tests](https://img.shields.io/badge/Tests-188_JVM_Passing_(100%25)-success?style=flat-square&logo=checkmarx&logoColor=white)](docs/TEST_REPORT.md)
[![Verification](https://img.shields.io/badge/Pixel_3a_XL-8%2F8_UI_%26_Hardware_Passing-brightgreen?style=flat-square&logo=security&logoColor=white)](docs/TEST_REPORT.md)
[![Android CI](https://github.com/CodeSorcerer-007/Astron/actions/workflows/android-ci.yml/badge.svg)](https://github.com/CodeSorcerer-007/Astron/actions/workflows/android-ci.yml)
[![License](https://img.shields.io/badge/License-MIT-blue.svg?style=flat-square)](LICENSE)
[![Download Release APK](https://img.shields.io/badge/Download-Release_APK_(4.64_MB_signed_%2F_4.55_MB_R8)-orange?style=flat-square&logo=googleplay&logoColor=white)](apk/Astron-v1.0.0-release.apk)

<br/>

<a href="brag-output/astron-showcase.gif">
  <img src="brag-output/astron-showcase.gif" alt="Astron 20-Second Cinematic Showcase" width="100%" style="border-radius: 12px; box-shadow: 0 8px 30px rgba(37, 99, 235, 0.3);" />
</a>

<p><em>🎬 <b>20-Second Showcase:</b> Dual Light/Dark Pixel 3a XL UI, Split <code>.apks</code> + NFC Type 4 HCE Flow, 12 Honest Transports &amp; On-Device Verified Release — <a href="brag-output/brag.mp4">Watch 1080p MP4 with Audio</a> (<a href="brag-output/brag-plan.md">Plan</a>)</em></p>

</div>

---

### 📸 Screenshots (Google Pixel 3a XL)

<div align="center">

<table>
  <tr>
    <td align="center" width="33%">
      <img src="screenshots/home-dark.png" alt="Home Cosmic Obsidian Dark" width="220" /><br/>
      <b>Home (Cosmic Obsidian Dark)</b>
    </td>
    <td align="center" width="33%">
      <img src="screenshots/home-light.png" alt="Home Swiss Precision Light" width="220" /><br/>
      <b>Home (Swiss Light Theme)</b>
    </td>
    <td align="center" width="33%">
      <img src="screenshots/send-radar.png" alt="Send Radar and Peer Discovery" width="220" /><br/>
      <b>Send &amp; Proximity Radar</b>
    </td>
  </tr>
  <tr>
    <td align="center" width="33%">
      <img src="screenshots/receive-qr.png" alt="Receive QR and Direct Hotspot" width="220" /><br/>
      <b>Receive QR &amp; NFC HCE</b>
    </td>
    <td align="center" width="33%">
      <img src="screenshots/file-explorer.png" alt="Built-in File Explorer and APK Extractor" width="220" /><br/>
      <b>Built-in File Explorer (.apks)</b>
    </td>
    <td align="center" width="33%">
      <img src="screenshots/web-drop.png" alt="Web Drop Browser Micro-Server" width="220" /><br/>
      <b>Web Drop (Browser Share)</b>
    </td>
  </tr>
  <tr>
    <td align="center" width="33%">
      <img src="screenshots/light-drop.png" alt="Light Drop Optical Air-Gap" width="220" /><br/>
      <b>Light Drop (Optical QR Stream)</b>
    </td>
    <td align="center" width="33%">
      <img src="screenshots/diagnostics.png" alt="Live System Telemetry Sheet" width="220" /><br/>
      <b>Live System Telemetry</b>
    </td>
    <td align="center" width="33%">
      <img src="screenshots/settings.png" alt="Settings and Relay Configuration" width="220" /><br/>
      <b>Settings &amp; Controls</b>
    </td>
  </tr>
</table>

</div>

---

### ⚡ Why Astron?

Astron is built for uncompromising transfer speed, offline resilience, and cross-platform flexibility with zero cloud intermediaries.

| Feature | 🪐 Astron | 🍏 Apple AirDrop | 🤖 Google Quick Share | 🌐 LocalSend |
| :--- | :---: | :---: | :---: | :---: |
| **Parallel LAN Engine** | **⚡ Up to 3 TCP Streams** (32–512 KB chunks) | Single-stream Wi-Fi | Standard Wi-Fi Direct | HTTP LAN only |
| **Transports** | **🚀 12 Transports** (Honest Fallbacks) | 2 (Wi-Fi + BLE) | 3 (Direct, WebRTC, BT) | 1 (LAN only) |
| **Zero-App Web Sharing** | **✅ Web Drop** (Local HTTP Micro-Server) | ❌ Apple only | ❌ App required | ❌ App required |
| **Group Transfer** | **✅ 1-to-Many Multicast + XOR FEC** | ❌ 1-to-1 only | ❌ 1-to-1 only | ❌ 1-to-1 only |
| **Air-Gapped Mode** | **✅ Light Drop** (Optical QR stream) | ❌ Radio only | ❌ Radio only | ❌ Radio only |
| **Crash Resumability** | **✅ Byte-Level Seek** (Room WAL) | ❌ Restarts at 0% | ❌ Partial | ❌ Restarts at 0% |
| **WAN Traversal & Relay** | **✅ UPnP / STUN + Custom Relay** | ❌ Local only | ❌ Google Cloud relay | ❌ Subnet only |
| **Privacy & Telemetry** | **🔒 Local-First, Zero Telemetry** | Proprietary OS | Proprietary OS | Open source |

---

### 🌐 12 Transports

Astron prioritizes local high-bandwidth links and only enables remote relay transfers when you configure a self-hosted endpoint:

| Category | Transports | Key Capability |
| :--- | :--- | :--- |
| **High Speed** | • Multi-Stream LAN TCP<br/>• Wi-Fi Direct (P2P)<br/>• Offline SoftAP Hotspot | Up to 3 parallel TCP sockets with RTT-adaptive 32–512 KB chunks; auto-pauses NAN/NSD when starting a direct SoftAP hotspot. |
| **Cross-Platform & Broadcast** | • Web Drop (Browser HTTP)<br/>• Wi-Fi Multicast (1-to-Many) | Zero-install local browser transfers; UDP multicast with XOR parity FEC, `OP_NACK` retransmission & SHA-256 verification. |
| **Air-Gap & Proximity** | • Light Drop (Visual QR)<br/>• NFC HCE Type 4 + BLE v2 Beacons<br/>• Bluetooth Classic | Air-gapped QR sequence streaming; ISO-DEP HCE (`D2760000850101`) tap-to-pair replacing Beam; compact BLE discovery. |
| **Remote & Hardware** | • UPnP / STUN Direct WAN<br/>• Internet Relay (Self-Hosted WebSocket)<br/>• Wi-Fi Aware IPv6 NAN & USB OTG | UPnP/STUN NAT discovery, optional user-configured WebSocket relay, Wi-Fi Aware IPv6 data paths, and USB OTG export. |

---

### 🛡️ Security & Reliability

- **End-to-End Cryptography:** Ephemeral NIST P-256 ECDH key agreement with HKDF-SHA256 session keys across LAN TCP sockets, OkHttp WebSocket Internet Relay, Bluetooth Classic RFCOMM v2, and Wi-Fi Multicast (per-peer ECDH key wrap around a CSPRNG 256-bit group secret), AES-256-GCM encrypted manifests/chunks/FEC parity frames, 6-digit SAS verification codes (`computeSessionSas`), bounded TTL `approvedSessions`, strict negative `resumeOffset` validation, and constant-time token/SHA-256 verification.
- **Atomic `.astron_tmp` Staging:** Incoming LAN, Relay, Multicast, Bluetooth Classic, USB OTG, Light Drop, and WebDrop transfers stage into `.astron_tmp` files and commit atomically only after fail-closed SHA-256 / stream verification passes, deleting corrupt temporary files on mismatch, missing digest, or cancellation.
- **Strict Network Policy, TLS & Release Signing:** Cleartext disabled globally (`cleartextTrafficPermitted="false"`), mandatory `wss://` TLS for non-loopback Internet Relay servers (`ws://` permitted only for loopback testing), pseudonymous hashed relay room IDs (`deriveRelayRoomId`), origin-scoped CORS + HTTP `2xx`-gated WebDrop uploads, and release builds that fail fast unless signing credentials (or explicit `-Pastron.allowUnsignedRelease=true` CI override) are provided.
- **Android 14+ Platform Compliance:** Explicit `RECEIVER_EXPORTED` flags, dual `dataSync|connectedDevice` foreground service types, Android 14+ `READ_MEDIA_VISUAL_USER_SELECTED` partial media access + SAF system file picker, and `<queries>`-based `queryIntentActivities` app sharing without `QUERY_ALL_PACKAGES`.
- **Zero-Byte Stream Synchronization:** Explicit `FILE_START`/`FILE_END` framing prevents stream offset desync on empty files over internet relays.
- **Multicast Hybrid ARQ:** Proactive XOR parity forward error correction paired with reactive `OP_NACK` retransmissions for lossy Wi-Fi environments.
- **Interruption Proof:** Byte offsets saved per block to Room SQLite WAL; broken transfers resume at the exact byte (`OP_FILE_RESUME`).
- **Safe Database Migrations:** Non-destructive upgrade migrations preserve user transfer histories (`fallbackToDestructiveMigrationOnDowngrade`).
- **Sandboxed Storage:** Strict canonical path validation prevents Zip-Slip and directory traversal (`../../`).
- **Bounded Streaming I/O & Main-Thread Hygiene:** Off-main-thread `Dispatchers.IO` storage/IP loading, streaming cipher buffers, and dynamic `32 KB – 512 KB` chunk buffers without buffering whole files in JVM heap.
- **Data & Permission Hygiene:** `android:allowBackup="false"` with explicit exclusion rules, interactive Hotspot/Camera/Storage permission recovery UX, split APK (`.apks`) bundle packaging, and unified accessibility semantics (`Role.Switch` / `Role.Checkbox`).
- **Release Hardening & CI Gate:** `0` Android Lint errors and `0` code/resource/permission warnings (`lintDebug`), `8/8` on-device Pixel 3a XL instrumentation tests (`AstronUiInstrumentationTest` + `AstronComponentAndStorageInstrumentedTest`), pure-Kotlin RFC 4648 `Base64Compat` (`API 24+`), Android 14+ (`API 34+`) `PendingIntent` Quick Settings tiles, R8 code/resource shrinking (`4.55 MB` release binary), and automated GitHub Actions verification (`.github/workflows/android-ci.yml`).

---

### 🚀 Quick Start

#### Install Pre-Built APK
Direct release download (R8-minified & signed): [`apk/Astron-v1.0.0-release.apk`](apk/Astron-v1.0.0-release.apk) (4.64 MB / 4.43 MiB, Android 7.0+ / API 24–36) — or Debug build [`apk/app-debug.apk`](apk/app-debug.apk) (30.85 MB / 29.42 MiB).
```bash
adb install -r apk/Astron-v1.0.0-release.apk
```

#### Build & Test from Source
```bash
# Build Debug & Unsigned CI Release APKs (signed release requires ASTRON_KEYSTORE_* env vars)
.\gradlew.bat assembleDebug
.\gradlew.bat assembleRelease -Pastron.allowUnsignedRelease=true

# Run Android Lint (0 errors, 0 non-dependency warnings)
.\gradlew.bat lintDebug

# Run JVM Unit & Integration Tests (188 tests across 32 suites passing, 0 failures)
.\gradlew.bat testDebugUnitTest --rerun

# Compile On-Device Instrumentation Tests (run on connected device with am instrument)
.\gradlew.bat compileDebugAndroidTestKotlin
adb shell am instrument -w com.astron.app.test/androidx.test.runner.AndroidJUnitRunner
```

---

### 📚 Documentation

- 📐 **[Architecture Guide](docs/ARCHITECTURE.md):** Modular design, threading, and MVI state machine.
- 📡 **[Protocol Specification](docs/PROTOCOL.md):** Binary frame formats, opcodes, and FEC repair math.
- 🧪 **[Test & Verification Report](docs/TEST_REPORT.md):** 188 JVM unit/integration tests across 32 suites, 8/8 Pixel 3a XL instrumentation tests, and CI/Lint gates.
- 🎬 **[20-Second Showcase & Media](brag-output/brag-plan.md):** Hyperframes 1080p render ([MP4](brag-output/brag.mp4) • [GIF](brag-output/astron-showcase.gif) • [Poster](brag-output/brag.jpg) • [Share Copy](brag-output/share-copy.txt)).

---

### 📄 License
Released under the [MIT License](LICENSE). Copyright © 2026 Astron Core Team.

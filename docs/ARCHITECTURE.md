# 📐 Astron — Architecture Documentation

This document describes the architectural principles, module boundaries, data flow pipelines, and threading model implemented in **Astron**.

---

## 1. System Architecture Overview

Astron adheres to clean architectural separation with distinct layers:

```
┌────────────────────────────────────────────────────────┐
│                   UI & Presentation                     │
│   (Jetpack Compose, Material 3, Navigation Compose)    │
│   - CosmicStarfield Canvas Background                  │
│   - Network & Storage Diagnostics Modal Sheet          │
└───────────────────────────▲────────────────────────────┘
                            │ StateFlow / Events
┌───────────────────────────┴────────────────────────────┐
│                    Transfer Engine                     │
│    (State Machine, Progress EMA, Foreground Service)   │
│    (SoundFeedbackManager Synthesized Audio Feedback)   │
└───────────────▲────────────────────────▲───────────────┘
                │                        │
┌───────────────┴───────────────┐ ┌──────┴───────────────┐
│       Transport Layer         │ │     Storage & SAF    │
│  - LanTransport (Multi-Stream)│ │  - Downloads/Astron  │
│  - HotspotManager (Zero-Router│ │  - Streaming I/O     │
│  - WebDropServer (HTTP Micro) │ │  - Chunked Resume    │
│  - LightDropManager (Optical) │ │                      │
└───────────────▲───────────────┘ └──────▲───────────────┘
                │                        │
┌───────────────┴────────────────────────┴───────────────┐
│               Core Security & Utilities                │
│  - AES-256-GCM Encryption / SHA-256 Checksums         │
│  - Path Traversal Shield & Ephemeral Pairing Tokens    │
└────────────────────────────────────────────────────────┘
```

---

## 2. Module Boundaries & Responsibilities

### 2.1 Core Layer (`com.astron.app.core`)
- **`model/Models.kt`**: Domain contracts. Defines `TransferItem`, `TransferManifest`, `ManifestItem`, `PeerDevice` (with optional hotspot credentials), `TransportType`, `TransferSession`, `TransferPriority`, and `TransferHistoryRecord`.
- **`security/CryptoManager.kt`**:
  - Authenticated AES-256-GCM symmetric encryption and decryption.
  - Ephemeral NIST P-256 (secp256r1) Elliptic Curve Diffie-Hellman (ECDH) key agreement for Perfect Forward Secrecy (PFS) and 6-digit SAS (`computeSessionSas`) calculation for manual MitM verification.
  - Constant-time verification (`constantTimeEquals`) for tokens, hashes, and MAC tags to eliminate timing side-channel attacks.
  - Authenticated HMAC-SHA256 packet signatures and CSPRNG byte generation (`generateRandomBytes`).
  - Hardware-accelerated SHA-256 streaming hashing via `MessageDigest` (`computeSha256`, `sha256Hex`).
  - `sanitizeFilename(name)` path traversal defense stripping directory jumps (`../`), null bytes, control chars, and reserved OS symbols.
  - Ephemeral 32-character high-entropy pairing token generation.
- **`storage/StorageManager.kt`**:
  - Android Storage Access Framework (`ContentResolver`) URI resolution.
  - Target directory management in `Downloads/Astron`.
  - `RandomAccessFile` chunked I/O supporting seamless resume from arbitrary byte offsets.
  - Atomic rename of temporary files (`.astron_tmp`) only after SHA-256 checksum verification succeeds.
- **`util/`**:
  - `NetworkUtils.kt`: Discovers local active IPv4 addresses across Wi-Fi and SoftAP hotspot interfaces.
  - `PairingUtils.kt`: Generates and parses unified `astron://pair` QR codes (including optional `&token=` relay/pairing secret) and standard `WIFI:S:..;P:..;;` format, validating port bounds `1..65535`.
  - `Base64Compat.kt`: Pure-Kotlin RFC 4648 encoder/decoder safe for `API 24+` and JVM unit tests.
  - `AstronLog.kt`: `BuildConfig.DEBUG`-gated structured logger with `redactSecret` and `redactHost`.
  - `SoundFeedbackManager.kt`: Hardware-synthesized tone chimes for Transfer Start, Incoming Alerts, and Verified Completion with global one-tap mute state.
  - `QrCodeGenerator.kt`: High-contrast QR bitmaps via ZXing.
- **`nfc/AstronNfcHceService.kt` & `NfcManager.kt`**:
  - NFC Forum Type 4 Tag Host Card Emulation (`AID D2760000850101`, `Type4NdefTagEngine` ISO-DEP APDU state machine) paired with `NfcReaderMode` for reliable tap-to-pair across Android 10–16 without deprecated Android Beam.
- **`util/AppFileManager.kt` & `storage/FileBrowserManager.kt`**:
  - `<queries>`-backed `queryIntentActivities` package discovery (Android 11+ compliant without `QUERY_ALL_PACKAGES`), `MediaStore.Downloads` integration on API 29+, `OpenMultipleDocuments` SAF fallback for third-party documents/archives, Android 14+ `READ_MEDIA_VISUAL_USER_SELECTED` partial-access support, and automatic `.apks` split-APK ZIP packaging.

---

### 2.2 Transport Layer (`com.astron.app.transport`)

- **`lan/LanTransport.kt` (Multi-Stream TCP & Dynamic RTT Scaling)**:
  - **Discovery**: Zero-configuration discovery using `NsdManager` advertising `_astron._tcp.` on port `52737`.
  - **Encrypted Manifest, SAS & Bounds**: Enforces ECDH P-256 key agreement (`OP_HANDSHAKE_ECDH_REQ`/`RESP`, rejecting legacy unauthenticated `OP_HANDSHAKE_REQ`), derives a 6-digit SAS code (`onSecurityCodeDerived`), delivers `OP_MANIFEST_ENC` (`0x13`) encrypted via AES-256-GCM bound to the handshake `sessionId`, validates non-negative bounded `resumeOffset`, and fails closed (deleting `.astron_tmp`) if `checksumSha256` is blank or mismatches.
  - **Multi-Stream Socket Acceleration**: When `TransferPriority.MAX_SPEED` is enabled and multiple files are queued, spawns up to **3 parallel TCP sockets** with per-socket ECDH PFS, maximizing utilization on 5 GHz/6 GHz channels.
  - **Dynamic Chunk RTT Adaptation**: Automatically measures handshake and streaming round-trip time (RTT), dynamically scaling chunk buffer sizes from 32 KB (on high-jitter or congested links) up to 512 KB (on low-latency local Wi-Fi connections).
  - **Bounded TTL Session Cache**: Maintains an expiring (`15 min` TTL, capped at `64` entries) concurrent map keyed by `$sessionId:$senderDeviceId` and cleans entries on `OP_TRANSFER_COMPLETE` / `OP_CANCEL`.
  - **Socket Tuning**: Enforces `tcpNoDelay = true` and dynamic `sendBufferSize`/`receiveBufferSize` scaling from 64 KB up to 256 KB.

- **`hotspot/HotspotManager.kt` (Offline Zero-Router Hotspot)**:
  - **SoftAP Hotspot**: Initiates Android `LocalOnlyHotspot` (Android 8.0+, API 26+) after pausing `WifiAwareTransport` & NSD (`prepareForDirectHotspot()`) to prevent HAL channel conflicts, and surfaces explicit fallback to Wi-Fi Direct when SoftAP cannot start.
  - **Dynamic Credentials**: Extracts system-assigned SoftAP SSID and WPA2/WPA3 passphrase, packaging them into the receiver's pairing QR code.
  - **Client Auto-Connect**: Uses `WifiNetworkSpecifier` (API 29+) with a 25-second timeout to bind traffic directly to the receiver's hotspot without altering default internet routing.

- **`aware/WifiAwareTransport.kt` (Wi-Fi Aware NAN IPv6 Data Path)**:
  - IEEE 802.11aq Neighbor Awareness Networking with genuine `WifiAwareNetworkSpecifier` data-path establishment and peer IPv6 address negotiation (`establishDataPath` / `openResponderDataPath`).

- **`internet/InternetRelayTransport.kt` (Self-Hosted OkHttp WebSocket Relay)**:
  - Powered by `OkHttpClient` RFC 6455 WebSockets (`ws`/`wss`); disabled by default until configured in Settings (`Remote Internet Relay`).
  - Hashes `pairingCode` into a pseudonymous room ID (`deriveRelayRoomId`), performs ephemeral P-256 ECDH salted with the raw `pairingCode` (`ECDH_KEY`) with 6-digit SAS callback, rejects non-loopback `useTls = false`, gates sending on `PEER_CONNECTED` before control/file frames, never emits `COMPLETE` on mid-transfer cancellation, and enforces `.astron_tmp` staging + fail-closed constant-time SHA-256 verification.

- **`bluetooth/BluetoothClassicTransport.kt` (RFCOMM ECDH v2 Batch Protocol)**:
  - Uses `PROTOCOL_VERSION = 2` with P-256 ECDH key agreement (no plaintext secrets on the wire), 2 KB AES-256-GCM encrypted chunks, `.astron_tmp` staging + encrypted SHA-256 trailer verification, and multi-file batch streaming (`sendBatchPair` / `receiveBatchToFilePair`).

- **`usb/UsbOtgManager.kt` (USB Mass Storage Export)**:
  - Inspects physical mounted removable volumes (`StorageVolume` API 30+ / `/storage/<UUID>`), reporting explicit `UsbOtgState.Error` rather than fabricating an internal-storage fallback when unmounted, and stages exports through `.astron_tmp`.

- **`webdrop/WebDropServer.kt` (Zero-App HTTP Micro-Server)**:
  - Embedded micro HTTP server binding on `8080` with automatic fallback across `8080`–`8095`, holding `applicationContext` and lightweight `activeDisplayUrl`/`stopActiveServer()` companion hooks (zero static `Context` leak).
  - Serves `/`, `/logo.png`, `/api/status` & `/api/info` (via `kotlinx.serialization.json.Json`), `/download/{fileId}`, and `/upload` (`/api/upload`) with token-redacted logging and `.astron_tmp` upload staging.
  - Web client dynamically detects `window.crypto.subtle` availability and validates HTTP `2xx` XHR upload status before reporting completion (surfacing explicit error toasts on rejection).

- **`lightdrop/LightDropManager.kt` (Adaptive Optical Air-Gap)**:
  - Air-gapped visual transfer protocol transmitting sequenced QR frames through display-to-camera optical coupling using a pure-Kotlin RFC 4648 `Base64Compat` codec compatible with Android 7.0+ (`API 24+`) and JVM unit tests.
  - **Adaptive Densities**:
    - `RESILIENT` (128 Bytes/frame): Maximum scanning tolerance for low light or rapid movement.
    - `BALANCED` (256 Bytes/frame): Optimal default throughput and camera focus latency.
    - `ULTRA` (512 Bytes/frame): High throughput for 4K / macro smartphone lenses.
  - **Missing Frame Diagnostics**: `ReceiverSession` tracks sparse frame indices (`getMissingFrameIndices()`), allowing real-time UI reporting of dropped frames.

- **`ble/BleBeaconManager.kt` (BLE Background Beaconing)**:
  - Low-power Bluetooth Low Energy advertising (`ASTRON_SERVICE_UUID: 0000a570-0000-1000-8000-00805f9b34fb`) and scanning.
  - Allows instant peer discovery even when one device's screen is locked or Wi-Fi is sleeping.
  - Compact v1 (`<=16B`) and v2 (`<=20B`, optional IPv4 address) frames encoding device name, capabilities bitmask, and listening port with calibrated RSSI proximity mapping.

- **`upnp/UpnpPortMapper.kt` (UPnP / NAT-PMP WAN Port Mapping)**:
  - Multi-response SSDP M-SEARCH loop inspecting gateway responses up to `DISCOVERY_TIMEOUT_MS` rather than aborting on the first non-IGD reply.
  - SOAP RPC control protocol injecting temporary dynamic port mappings with caller-specified lease duration (`3600`s default on `openPortMapping`) and automatic lease teardown.

- **`stun/StunClient.kt` (RFC 5389 NAT Discovery & Traversal)**:
  - Pure-Kotlin RFC 5389 / RFC 8489 STUN client discovering public WAN IP and reflexive UDP/TCP port mapping.
  - Transparent fallback when router UPnP/NAT-PMP is disabled or on mobile hotspot networks.

- **`multicast/MulticastGroupManager.kt` (Wi-Fi Multicast 1-to-Many Group)**:
  - 1-to-many UDP Multicast engine streaming on `239.255.42.99:52738`.
  - Generates a CSPRNG 256-bit `groupSecret` wrapped per joining receiver via P-256 ECDH (`OP_ANNOUNCE` minimal header -> `OP_PEER_READY` -> encrypted `OP_GROUP_KEY` containing the secret + manifest), avoiding plaintext manifest or predictable session keys.
  - Encrypts both `OP_CHUNK` data frames and `OP_PARITY` FEC recovery frames with AES-256-GCM, stages writes in `.astron_tmp`, and fails closed on blank or mismatched SHA-256 digests.


---

### 2.3 Transfer Management Layer (`com.astron.app.transfer` & `service`)
- **`TransportRegistry.kt`**:
  - Centralized registry encapsulating all 12+ transport implementations and lifecycle teardown.
  - Decouples transport instantiation and lifecycle (`closeAll()`) from state coordination.
- **`TransferEngine.kt`**:
  - Central orchestrator coordinating sessions across LAN, Hotspot, Web Drop, Light Drop, and all transport routes via `TransportRegistry`.
  - Manages `StateFlow<TransferSession?>` with pause, resume, and cancellation mechanics.
  - Exponential Moving Average (EMA) transfer speed smoothing (`α = 0.25`).
  - Emits sensory audio feedback via `SoundFeedbackManager` on start, alert, and verified completion.
  - Dispatches completed records to `HistoryRepository`.
- **`TransferForegroundService.kt`**:
  - Foreground service with `FOREGROUND_SERVICE_TYPE_DATA_SYNC` / `connectedDevice`.
  - Maintains `PARTIAL_WAKE_LOCK` and Wi-Fi lock during active transfers to prevent Android Doze mode throttling.
  - Interactive notification with live progress bar, pause/resume, cancel, and a quick-action "Mute/Unmute Chimes" toggle for silent background transfers.
- **`AstronReceiveTileService.kt` & `AstronWebDropTileService.kt`**:
  - Quick Settings tiles launching Receive or Web Drop modes using Android 14+ (`API 34+`) `PendingIntent` (`FLAG_IMMUTABLE` + `startActivityAndCollapse`) with legacy `Intent` fallback on API 24–33.

---

### 2.4 Presentation Layer (`com.astron.app.ui`)
- **Modular Sub-Composable Architecture (`screens/home/components/`)**:
  - Deconstructed `HomeScreen` into 10 high-cohesion, isolated composables: `HomeTopBar`, `HomeWifiWarningBanner`, `InterruptedSessionCard`, `StorageTelemetryCard`, `PrimaryActionCards` (uniform gutter alignment across Send, Receive, and File Explorer), `QuickActionsSuite`, `LatestFileCard`, `RecentTransfersCard`, `HomePermissionSheet` (reachable via Diagnostics `Configure App Permissions`), `HomeDiagnosticsSheet` (`LiveDiagnosticsList` shared with `SettingsScreen`).
- **Off-Main-Thread & Lifecycle-Safe Presentation**: `HomeViewModel`, `ReceiveViewModel`, and `SettingsViewModel` resolve IPv4 interfaces and storage asynchronously on `Dispatchers.IO`; screens collect flows with `collectAsStateWithLifecycle()`; `FileBrowserScreen`, `IncomingTransferDialog`, and `LiveDiagnosticsList` use `produceState` on `Dispatchers.IO` for app icon rasterization, free-space queries, and hardware checks; `MainNavigation` persists `pendingSendItems` across process death via JSON `Saver`; and `IncomingTransferDialog` + `TransferScreen` display the 6-digit ECDH SAS security code when present.
- **Cosmic Celestial Theme**: Light theme and high-contrast Cosmic Obsidian Dark theme featuring WCAG AA accessible semantic tokens (`CosmicAccent`, `VerifiedAccent`, `ErrorAccent`), unified `Role.Switch`/`Role.Checkbox` toggle rows (zero `NAF` nodes), `strings.xml` i18n string extraction, and `failureReason` history diagnostics.
- **Runtime Permission UX**: `ReceiveScreen` invokes runtime Location/Nearby Wi-Fi permission prompts cleanly when starting Direct Hotspot with an inline `Grant Permission` recovery action; `FileBrowserScreen` handles Android 14+ partial photo access (`Allow More`) and SAF (`Browse System Files`).
- **Dynamic Micro-Interactions**:
  - `CosmicStarfield`: Procedurally rendered twinkling canvas background respecting system `ANIMATOR_DURATION_SCALE == 0f` reduced-motion preferences.
  - `HomeDiagnosticsSheet` / `LiveDiagnosticsList`: Unified telemetry view displaying network interfaces, local IPs, STA+AP concurrency, NFC HCE state, `.astron_tmp` atomic commit policy, permissions readiness, and storage metrics.
  - `TransferScreen`: Holographic speedometer gauge with live MB/s, ETA, and progress arc.

---

## 3. Memory & Threading Model

- **Bounded Streaming Footprint**: Uses streaming `CipherInputStream` / file-backed I/O with dynamic chunk buffers (`32 KB` – `512 KB` per socket chunk on LAN, `64 KB` buffers on Web Drop, `256`-chunk LRU cache on Multicast) so large files are transferred incrementally without loading whole files into RAM.
- **Coroutines & Thread Safety**:
  - `Dispatchers.IO`: File reads/writes, multi-stream TCP socket handling, HTTP server operations.
  - `Dispatchers.Default`: AES-256-GCM encryption/decryption, SHA-256 streaming hashing, CRC32 checks, and ZXing QR generation.
  - `Dispatchers.Main`: Jetpack Compose UI state binding and interaction dispatch.

---

## 4. Build, Release & Showcase Pipeline

- **R8 Release Packaging & Signing Policy**: Release builds enable `isMinifyEnabled = true` and `isShrinkResources = true` with `proguard-rules.pro`, fail fast if release signing credentials are absent unless `-Pastron.allowUnsignedRelease=true` is passed (for local/CI verification), and preserve HCE/Compose/Room entrypoints.
- **CI/CD Automation (`.github/workflows/android-ci.yml`)**: Compiles Debug, Unit Test, and AndroidTest Kotlin sources, executes `testDebugUnitTest`, enforces `lintDebug` (`0` errors), and archives Debug and Release APKs via GitHub Actions (`checkout@v7`, `setup-java@v6`, `setup-gradle@v6`, `upload-artifact@v7`).
- **Hyperframes Showcase (`brag-output/composition/`)**: Generates the 20-second 1080p audio-reactive product showcase (`brag-output/brag.mp4`), poster frame (`brag-output/brag.jpg`), and 960×540 README GIF (`brag-output/astron-showcase.gif`).

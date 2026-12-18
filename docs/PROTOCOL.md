# 📡 Astron — Protocol Specifications

This document defines the wire formats, framing models, and handshake sequences used by Astron's transfer mechanisms: **Astron LAN (Multi-Stream)**, **Zero-Router Direct Hotspot**, **Web Drop**, and **Light Drop (Adaptive Optical)**.

---

## 1. Astron LAN Protocol (Multi-Stream TCP Socket Transport)

### 1.1 Discovery via NSD (mDNS) & Direct QR Pairing
- **Service Type**: `_astron._tcp.`
- **Default Port**: `52737` (configurable / auto-fallback to `8989`)
- **TXT Record Attributes**:
  - `name`: Human-readable device name (e.g., `Astron Galaxy S24`)
  - `model`: Device hardware model string
  - `version`: Protocol version integer (`1`)
  - `token`: Ephemeral session pairing token

#### Pairing URI Format
```
astron://pair?name={deviceName}&ip={ipAddress}&port={port}&h_ssid={optionalHotspotSsid}&h_pass={optionalHotspotPass}
```

When `h_ssid` and `h_pass` are present, the initiating device recognizes that the receiver is operating in **Offline Zero-Router Hotspot Mode** and connects directly using `WifiNetworkSpecifier` before initiating the socket handshake.

---

### 1.2 Handshake & Ephemeral ECDH Key Agreement (Perfect Forward Secrecy)
All multi-byte integers are encoded in **Big-Endian (Network Byte Order)**.

```
Client (Sender)                               Server (Receiver)
       |                                              |
       | ------------ TCP Connect (Port 52737) ------> |
       |                                              |
       | ------------ [Opcode: 0x11 (HANDSHAKE_ECDH_REQ)] -> |
       | ------------ [Session ID UTF-8] ------------> |
       | ------------ [Sender Name UTF-8] -----------> |
       | ------------ [Sender PubKey Len (Int32 BE)]-> |
       | ------------ [Sender NIST P-256 PubKey DER] > |
       |                                              |  Derives Shared Secret:
       |                                              |  HKDF-SHA256(ECDH, Salt=SessionId)
       | <----------- [Opcode: 0x12 (HANDSHAKE_ECDH_RESP)] |
       | <----------- [Receiver PubKey Len (Int32 BE)]|
       | <----------- [Receiver NIST P-256 PubKey DER]|
       |                                              |
Derives Shared Secret:                                |
HKDF-SHA256(ECDH, Salt=SessionId)                     |
       |                                              |
       | === Authenticated AES-256-GCM Session Established ===
       |                                              |
```

*(Legacy `0x01 OP_HANDSHAKE_REQ` and unencrypted `0x03 OP_MANIFEST` downgrades are **rejected** by `LanTransport` on incoming connections; every LAN session mandates NIST P-256 ECDH + AES-256-GCM encrypted `0x13 OP_MANIFEST_ENC` bound to the handshake `sessionId`.)*

### 1.3 Multi-Stream Parallel Socket Acceleration & Encrypted Manifest (`OP_MANIFEST_ENC`)
When `TransferPriority.MAX_SPEED` is configured and multiple files are queued:
- The sender spawns up to **3 parallel TCP socket streams** to the receiver, each negotiating independent ephemeral ECDH keys.
- Manifest metadata (`TransferManifest` JSON containing filenames, sizes, and SHA-256 digests) is encrypted with the session AES-256-GCM key and transmitted with `OP_MANIFEST_ENC` (`0x13`), then acknowledged via `OP_MANIFEST_ACK` (`0x0A`).
- The receiver maintains a TTL-scoped (`15 min`) bounded (`64`-entry) `approvedSessions` map keyed by `$sessionId:$senderDeviceId` (evicted upon `OP_TRANSFER_COMPLETE` / `OP_CANCEL`) so parallel streams in the same transfer batch bypass duplicate authorization dialogs without leaving unbounded stale approvals.
- Sockets configure `tcpNoDelay = true` and `sendBufferSize`/`receiveBufferSize` up to **256 KB** to saturate 5 GHz / 6 GHz Wi-Fi links.

#### Manifest JSON Structure
```json
{
  "sessionId": "a1b2c3d4-e5f6-7890-abcd-ef1234567890",
  "senderDeviceName": "Astron Pixel 9 Pro",
  "timestamp": 1727960000000,
  "totalBytes": 104857600,
  "items": [
    {
      "id": "item-001",
      "name": "cosmic_voyage.mp4",
      "size": 104857600,
      "mimeType": "video/mp4",
      "sha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
      "startOffset": 0
    }
  ]
}
```

### 1.4 Binary Chunk Framing & Resume Offsets
For each file item in the manifest:

```
┌───────────────────────────┬──────────────────────────────────────────┐
│ Offset Marker (8 bytes)   │ Int64 BE start byte offset (for resume) │
├───────────────────────────┼──────────────────────────────────────────┤
│ Stream Payload (N bytes)  │ Adaptive binary chunks (32 KB - 512 KB)  │
├───────────────────────────┼──────────────────────────────────────────┤
│ SHA-256 Digest (32 bytes) │ Hardware SHA-256 validation digest       │
└───────────────────────────┴──────────────────────────────────────────┘
```

#### Dynamic Chunk RTT Adaptation Mechanism:
Astron dynamically calibrates chunk payload sizes based on live round-trip latency (RTT) measured during the TCP handshake and real-time socket write durations:
- **RTT < 15ms (Low-latency Gigabit / Local Wi-Fi)**: 512 KB chunks to minimize framing overhead and maximize channel saturation.
- **RTT < 40ms (5 GHz Wi-Fi)**: 256 KB chunks.
- **RTT < 100ms (Standard Wi-Fi)**: 128 KB chunks.
- **RTT < 200ms (Jittery / Congested Wi-Fi)**: 64 KB chunks.
- **RTT >= 200ms / High Jitter**: 32 KB chunks with socket backpressure back-off.

When all file bytes are streamed into `<target>.astron_tmp`, the receiver verifies the calculated SHA-256 hash against the manifest (failing closed and deleting `<target>.astron_tmp` if the manifest digest is blank or mismatches). Only verified transfers are atomically promoted to `Downloads/Astron/`. Both sides derive the same 6-digit SAS code (`CryptoManager.computeSessionSas`) from the ECDH session key and `sessionId` for optional visual verification. On `OP_FILE_RESUME` (`0x09`), negative or out-of-range offsets (`resumeOffset < 0 || resumeOffset > fileSize`) are rejected.

---

## 2. Zero-Router Direct Hotspot Architecture

When operating in locations without an external Wi-Fi router (outdoors, flights, subways, or secure labs):
1. Receiver activates Android `LocalOnlyHotspot` (Android 8.0+, API 26+).
2. The operating system assigns a dedicated SoftAP SSID (e.g. `AndroidShare_8492`) and WPA2/WPA3 passphrase.
3. Receiver encodes these credentials directly into the unified pairing QR code.
4. Sender scans the QR code; if not already on the same subnet, sender's `HotspotManager` utilizes Android `WifiNetworkSpecifier` (API 29+) to automatically bind to the receiver's local hotspot without touching cellular or system routing.
5. Standard high-speed TCP socket streaming begins over the direct SoftAP link.

---

## 3. Web Drop Protocol (Zero-App HTTP Micro-Server)

Web Drop allows any modern browser on iOS, macOS, Windows, Linux, or Android to transfer files without installing an app.

- **Port**: `8080` (with automatic bind fallback across `8080`–`8095`; server logs display port only without exposing `?token=`)
- **Authentication & CORS**: Requests other than `/logo.png` and `/favicon.ico` validate the 32-char session token via query (`?token=`), header (`X-Session-Token`), or cookie (`astron_token`) using constant-time comparison (`403 Forbidden` interactive PIN prompt when absent). `Access-Control-Allow-Origin` reflects only loopback or the device's active local IPv4 origin.
- **Endpoints**:
  - `GET /`: Serves the embedded dark-mode HTML5/CSS3/JS Web Drop client with dynamic `window.crypto.subtle` capability detection (`Token-Authenticated LAN Stream` on plain HTTP vs `Client AES-GCM Ready (< 50 MB)` on Secure Contexts) and explicit HTTP `2xx` verification in the XHR uploader.
  - `GET /logo.png`: Serves `res/drawable-nodpi/astron_logo.png` cleanly without DPI scaling.
  - `GET /api/status` & `GET /api/info`: Return serialized JSON (`{"deviceName":"...","filesCount":N}`) via `kotlinx.serialization`.
  - `GET /download/{fileId}`: Streams requested shared file with `Content-Disposition: attachment`.
  - `POST /upload` & `POST /api/upload`: Stream browser uploads (raw binary or AES-256-GCM pre-encrypted when `X-Encrypted: aes-256-gcm` under 50 MB) through `.astron_tmp` staging into `Downloads/Astron/` with `Content-Length` bounds (`10 GB` max).

---

## 4. Light Drop Protocol (Adaptive Zero-Radio Optical Air-Gap)

Light Drop uses visual high-density QR code sequencing to transmit files through screen-to-camera optical coupling. Designed for airplane mode, secure air-gapped facilities, or high-EMF radio silence.

### 4.1 Adaptive Optical Densities
| Density Profile | Chunk Size | Recommended Use Case |
| :--- | :--- | :--- |
| **Resilient** | 128 Bytes | Low-light, high-motion, or older camera sensors |
| **Balanced** | 256 Bytes | Default optimal speed and scanning reliability |
| **Ultra-Dense** | 512 Bytes | Maximum throughput for high-resolution 4K/macro cameras |

### 4.2 Visual Frame Wire Format
Each visual frame is encoded as a compact ASCII string:

```
ASTL:<version>:<sessionId>:<frameIndex>:<totalFrames>:<crc32>:<base64Payload>[:<encodedFileName>[:<fileSha256>]]
```

Where:
- `ASTL`: Protocol magic string identifier (`0x4153544C`).
- `version`: Protocol version integer (`1`).
- `sessionId`: Short unique hex integer for the transfer session.
- `frameIndex`: 0-indexed integer of the current packet.
- `totalFrames`: Total number of packets required to reconstruct the file.
- `crc32`: Long decimal CRC32 checksum of the decoded binary payload chunk.
- `base64Payload`: Standard RFC 4648 Base64 encoded payload chunk (pure-Kotlin `Base64Compat` for `API 24+` and JVM parity).
- `encodedFileName` / `fileSha256`: Optional RFC 4648 Base64-encoded filename and lowercase SHA-256 digest attached to frame `0` for end-to-end reconstruction verification.

### 4.3 Sparse Reconstruction & Missing Frame Diagnostics
1. Receiver camera scans QR frames at 12–25 FPS.
2. Receiver verifies CRC32 checksum against decoded payload bytes.
3. Received frames are indexed into a sparse map: `frames[frameIndex] = chunk`.
4. `getMissingFrameIndices()` tracks non-consecutive missed frames due to camera shake or frame drops.
5. Missing frame counts and indices (e.g. `Missing 2 frames: #3, #7`) are reported in real-time in the UI.
6. Sender loops continuously until all frames are acknowledged or captured.
7. Upon full reassembly, entire stream is verified with SHA-256 before disk persistence.

---

## 5. Acoustic Sensory Feedback Protocol

Astron utilizes hardware-synthesized audio cues via `SoundFeedbackManager` to provide instantaneous feedback without external audio asset bloat:
- **Transfer Start**: 80 ms resonant beep (`TONE_PROP_BEEP`) confirming link establishment.
- **Incoming Approval Alert**: Dual 100 ms alert chimes (`TONE_PROP_PROMPT`) notifying receiver of inbound file authorization.
- **Transfer Complete**: Two-stage harmonious confirmation chime (`TONE_PROP_ACK` -> 140 ms delay -> `TONE_PROP_PROMPT`) signalling SHA-256 verification success.

---

## 6. Low-Power BLE Background Beaconing Protocol

Astron utilizes Bluetooth Low Energy (BLE) background advertising to allow device presence detection even when one peer's screen is locked or Wi-Fi is sleeping:
- **Service UUID**: `0000a570-0000-1000-8000-00805f9b34fb` (`ASTRON_SERVICE_UUID`)
- **Astron Manufacturer ID**: `0x0570`
- **Advertisement Mode**: `ADVERTISE_MODE_LOW_POWER` / `TX_POWER_MEDIUM`
- **Scan Mode**: `SCAN_MODE_LOW_LATENCY` (foreground) / `SCAN_MODE_BALANCED` (background)

### 6.1 Beacon Packet Wire Layout (v1 16B / v2 20B Frame)
```
v1: [ Version=1 (1B) | Flags (1B) | Port (2B BE) | Device Name (up to 12B UTF-8) ]
v2: [ Version=2 (1B) | Flags (1B) | Port (2B BE) | IPv4 (4B) | Device Name (up to 12B UTF-8) ]
```
- **Flags Bitmask**:
  - `0x01` (`FLAG_LAN_READY`): Peer is listening on Wi-Fi LAN socket
  - `0x02` (`FLAG_HOTSPOT_ACTIVE`): SoftAP hotspot is broadcasting
  - `0x04` (`FLAG_RELAY_ACTIVE`): Connected to global WebSocket relay
- **RSSI Proximity Mapping**:
  - `RSSI >= -50 dBm`: Immediate proximity (< 1m, 98% signal)
  - `RSSI >= -65 dBm`: Near proximity (1–3m, 85% signal)
  - `RSSI >= -80 dBm`: Medium range (3–6m, 65% signal)
  - `RSSI < -80 dBm`: Far / perimeter (> 6m, 40% signal)

---

## 7. UPnP / NAT-PMP IGD Automatic WAN Port Forwarding

For direct Internet peer-to-peer transfers across residential routers without intermediary relay servers:
1. **SSDP Multicast Discovery**: Device broadcasts an M-SEARCH query to `239.255.255.250:1900` seeking `urn:schemas-upnp-org:device:InternetGatewayDevice:1`.
2. **IGD Location Parsing**: Discovers router XML device descriptor URL (e.g., `http://192.168.1.1:1900/rootDesc.xml`).
3. **WANIPConnection Discovery**: Locates `urn:schemas-upnp-org:service:WANIPConnection:1` or `WANPPPConnection:1` control endpoint.
4. **SOAP RPC Execution**:
   - `GetExternalIPAddress`: Fetches public residential WAN IP.
   - `AddPortMapping`: Injects a temporary lease mapping router port `52737` to device internal IP `192.168.1.X:52737`.
5. **Direct Connect**: Remote peer connects directly over public WAN IP at native Gigabit line speeds.
6. **Automatic Cleanup**: Mapping is leased for 3600s and explicitly cleared on session teardown via `DeletePortMapping`.

---

## 8. Wi-Fi Multicast Batch Group Protocol with Forward Error Correction (FEC)

For broadcasting the exact same batch of files to 5–50 devices simultaneously (classrooms, field teams, event audiences):
- **Multicast Group IP**: `239.255.42.99`
- **Multicast Port**: `52738`
- **Protocol Magic**: `0x4153544D` ("ASTM")
- **Chunk MTU Size**: 1,400 bytes (safely fits within standard 1,500-byte 802.11 MTU without IP packet fragmentation)
- **Lock Management**: Holds Android `WifiManager.MulticastLock` with power optimization.

### 8.1 Wire Opcodes & Security
- `0x01` (`OP_ANNOUNCE`): Minimal session header (`sessionId`, `senderDeviceName`, sender P-256 public key — zero plaintext filenames or secrets).
- `0x07` (`OP_PEER_READY`): Receiver join acknowledgment carrying receiver ephemeral P-256 public key.
- `0x08` (`OP_GROUP_KEY`): Sender unicasts AES-GCM wrapped CSPRNG 256-bit `groupSecret` + `TransferManifest` to each joined peer via pairwise ECDH.
- `0x02` (`OP_CHUNK`): AES-256-GCM encrypted file payload slice with item ID, sequence index, and CRC32.
- `0x03` (`OP_PARITY`): AES-256-GCM encrypted XOR parity packet covering the preceding 4 data chunks (never plaintext).
- `0x04` (`OP_ACK_REQ`): Sender synchronization barrier.
- `0x05` (`OP_NACK`): Receiver selective repeat request (backed by bounded 256-chunk sender LRU cache).
- `0x06` (`OP_COMPLETE`): Stream termination, triggering mandatory constant-time SHA-256 verification before promoting `.astron_tmp` staging files.

### 8.2 XOR Parity Reconstruction Mechanism
Astron bundles every 4 data chunks (`C0`, `C1`, `C2`, `C3`) with 1 parity chunk (`P = C0 ^ C1 ^ C2 ^ C3`).
If any single chunk (e.g., `C2`) is dropped by Wi-Fi interference:
$$\text{Recovered } C2 = C0 \oplus C1 \oplus C3 \oplus P$$
The missing packet is reconstructed in memory immediately without waiting for an `OP_NACK` retransmission round-trip.

---

## 9. Byte-Level Resume & Crash-Recovery Protocol

To guarantee resilience against network drops, battery exhaustion, or process termination during multi-gigabyte transfers:
1. **Periodic Checkpoint Persistence**: During streaming, `TransferEngine` records transferred byte progress to the encrypted Room SQLite WAL database every 10 MB or 1 second.
2. **Wire Negotiation (`OP_FILE_RESUME = 0x09`)**:
   - When a broken session restarts, the sender queries the receiver with `OP_FILE_RESUME` providing `itemId` and the recorded `startOffset`.
   - The sender seeks the file pointer using `RandomAccessFile.seek(startOffset)` or skip-stream.
   - The receiver re-opens the target `.astron_tmp` file with `StorageManager.FileWriteSession.seekTo(startOffset)` to resume writing seamlessly at the exact broken byte.
3. **Atomic Finalization**: Only when all file bytes are received and verified with SHA-256 is the temporary file atomically renamed to its permanent filename.

---

## 10. NFC Forum Type 4 HCE & Reader Handshake

For zero-tap pairing between Android 10–16 devices held back-to-back (replaces deprecated Android Beam):
- **Card Emulation**: `AstronNfcHceService` (`HostApduService`, AID `D2760000850101`) powered by `Type4NdefTagEngine` responds with the `NdefPairingPayload` while Receive screen is active.
- **Reader Mode**: `NfcManager` enables `FLAG_READER_NFC_A/B/F/V` on the sender screen to read the Type 4 HCE NDEF tag and negotiate the fastest shared transport.
- **MIME Type**: `application/vnd.com.astron.transfer`
- **NDEF Payload Schema (`NfcPairingPayload`)**:
  ```json
  {
    "deviceName": "Astron S24 Ultra",
    "hostIp": "192.168.1.188",
    "port": 52737,
    "sessionToken": "tok_beam_a79f12",
    "transportType": "LAN",
    "hotspotSsid": "Astron-SoftAP-Node",
    "hotspotPass": "passphrase123",
    "bluetoothMac": "AA:BB:CC:DD:EE:FF",
    "wifiDirectMac": "12:34:56:78:9A:BC",
    "preferredTransport": "AUTO",
    "supportedTransports": ["LAN", "WIFI_DIRECT", "BLUETOOTH", "HOTSPOT"]
  }
  ```
- **Negotiation Priority Hierarchy**:
  1. `LOCAL_WIFI` (if both on same subnet and IP is reachable).
  2. `WIFI_DIRECT` (if Wi-Fi Direct P2P radio is active).
  3. `HOTSPOT` (if receiver is advertising autonomous SoftAP credentials).
  4. `BLUETOOTH` (universal offline fallback when Wi-Fi radios are unavailable).

---

## 11. Internet Relay Protocol (OkHttp WebSocket + ECDH)

Used only when the user configures a custom relay server in Settings:
- **Transport**: OkHttp RFC 6455 WebSocket (`wss://` required for all non-loopback hosts; `ws://` permitted only for loopback hosts `127.0.0.1`, `localhost`, `::1`).
- **Room Isolation**: `JOIN` control frames send a pseudonymous room ID `SHA-256("Astron-Relay-Room-v2:" + pairingCode)[0..32]` so the relay server never learns the pairing secret.
- **Key Agreement**: After `PEER_CONNECTED`, sender and receiver exchange ephemeral NIST P-256 public keys (`ECDH_KEY`) and derive the AES-256-GCM key via HKDF-SHA256 salted with the raw `pairingCode` (also computing a 6-digit SAS code for UI confirmation).
- **Framing & Verification**: Control frames (`MANIFEST`, `FILE_START`, `FILE_END`, `COMPLETE`, `CANCEL`) are sent as text; file chunks are sent as AES-256-GCM binary frames. Receivers write into `.astron_tmp`, enforce non-blank constant-time SHA-256 verification per file, and abort cleanly without `COMPLETE` on mid-transfer cancellation.

---

## 12. Bluetooth Classic RFCOMM v2 Protocol

Used for zero-Wi-Fi fallback transfers over paired RFCOMM sockets:
- **Handshake (`PROTOCOL_VERSION = 2`)**: Exchanges 4-byte protocol version followed by ephemeral P-256 public keys (`Int32` length + DER key) and 16-byte session salt. No static secrets or pairing tokens cross the wire.
- **Framing (`sendBatchPair` / `receiveBatchToFilePair`)**: Sends `Int32 fileCount`, then per file sends UTF-8 filename, `Int64 size`, 2 KB AES-256-GCM encrypted payload chunks (`-1` clean EOF, `-2` abort), and a final encrypted UTF-8 SHA-256 trailer verified before committing `.astron_tmp` staging files.


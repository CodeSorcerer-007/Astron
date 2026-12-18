# Astron — Brag Plan (Current Release v1.0.0)

## What is this app?
Astron is a local-first, end-to-end encrypted Android file transfer app built with Kotlin 2.3.20, Jetpack Compose Material 3, and Room SQLite WAL, orchestrating 12 local and optional self-hosted transports down to air-gapped optical QR streaming.

## The angle
Every phone transfer tool promises magic until you leave the router behind, install split APKs, or hit Android 14+ platform breaks. Instead of inflated claims, Astron shows the working Android product: real `.apks` split-bundle packaging, NFC Type 4 HCE (`D2760000850101`), HAL-safe SoftAP hotspot with Wi-Fi Direct fallback, honest fail-fast relay rules, and verified builds pushed green in CI/CD.

## Hook (first 2.75s)
Alert cards slam into a Cosmic Obsidian void (`#060913`): *"Upload failed • Cloud quota exceeded"* and *"Peer unreachable behind strict NAT"*. Giant crisp headline lands: **"YOUR FILES SHOULDN'T NEED A CLOUD."**

## Key moments (the middle)
- Dual **Swiss Light (`#F8FAFC`)** & **Cosmic Obsidian Dark (`#060913`)** Pixel 3a XL Home screenshots (`home-light.png`, `home-dark.png`) orbit around Astron's glowing circular brand medallion (`Logo.png`).
- **Working-App Flow**: Real Pixel 3a XL screenshots of Built-in File Explorer (`file-explorer.png` showing 47 apps + `.apks` split bundles) → **NFC Type 4 HCE** + HAL-safe Direct Hotspot (`receive-qr.png`) → **Holographic Orbital Transfer** sweeping `0% -> 100%` across up to 3 parallel TCP sockets (`32–512 KB` RTT-adaptive chunks) with AES-256-GCM + Room WAL byte-offset checkpoints (`OP_FILE_RESUME`).
- **12-Transport Matrix**: Honest 2×3 staggered grid pairing **Multi-Stream LAN**, **SoftAP + Wi-Fi Direct**, **Multicast + XOR FEC**, **Web Drop HTTP Micro-Server**, **Light Drop Optical QR**, and **Self-Hosted Relay + Wi-Fi Aware IPv6 + USB OTG**.

## Outro / punchline
Emerald SHA-256 shield verification seal (`#34D399`) locks beside verified release engineering facts: **188 JVM Unit Tests (32 Suites)**, **8/8 Pixel 3a XL Instrumentation Tests**, **0 Lint Errors • GitHub CI Green**, **`4.55 MB` R8 Minified APK** — ending with the circular Astron medallion and `github.com/CodeSorcerer-007/Astron`.

## User flow worth showing
Built-in File Explorer selects split `.apks` bundle → Receiver exposes Pairing QR + NFC Type 4 HCE (`D2760000850101`) + HAL-safe Direct Hotspot → Live Transfer gauge fills `0% -> 100%` over parallel AES-256-GCM TCP streams with Room WAL byte-offset checkpointing and SHA-256 verification.

## Tone
- **Preset:** `cinematic`
- **Creative direction:** High-craft engineering showcase grounded in real dark/light Android Material 3 UI, zero emoji glyphs, and zero unverified claims.
- **Interpretation:** Fast, confident transitions synced to strong cues (`2.73s`, `8.74s`, `12.02s`, `16.38s`) with clean settled holds (>= 1.5s) on every headline and metric.

## Format: landscape — 1920x1080 (rendered at 30fps, plus high-palette 960x540 15fps `astron-showcase.gif` for README)
## Duration: 20.0 seconds

## Visual identity (from `ui/theme/Color.kt`)
- **Background:** `#060913` (Dark Cosmic Obsidian Void) + subtle radial glows `#2563EB` / `#7C3AED`
- **Surface / Cards:** `#0D1424` (Dark Glass Card), `#141F36` (Subtle Pill), `#FFFFFF` / `#F8FAFC` (Light Theme card showcase)
- **Border:** `#1E2D4A`
- **Primary Text:** `#F8FAFC` (Dark) / `#0F172A` (Light)
- **Secondary Text:** `#A3B3C6` (>= 8:1 WCAG AAA on Obsidian)
- **Accent:** `#60A5FA` (Sky-Cobalt Dark Accent) & `#2563EB` (Cobalt CTA Light)
- **Semantic Badges:** `#34D399` Verified Emerald, `#F87171` Alert Crimson, `#FBBF24` Warning Amber
- **Display & Body Font:** `Inter` (700, 900, 400 — bundled in Hyperframes)
- **Telemetry Font:** `JetBrains Mono` (400, 700 — bundled in Hyperframes)
- **Strongest visual element:** Circular `Logo.png` orbital medallion + light/dark dual Home cards + Holographic Orbital Speedometer + vector iconography (replacing legacy bitmap emojis).

## Share copy (draft)
Astron v1.0.0 ships local-first, AES-256-GCM encrypted Android file transfers across 12 honest transports—with split `.apks` bundling, NFC Type 4 HCE pairing, `188` unit + `8` Pixel 3a XL instrumentation tests, and a `4.55 MB` R8-minified APK.

## Audio direction
- **Role:** Steady cinematic electronic bed with restrained motion-matched UI & impact accents.
- **Music:** `happy-beats-business-moves-vol-12-by-ende-dot-app.mp3` (109.96 BPM, steady & clean for `cinematic`)
- **Music treatment:** Starts at `0.0s`, volume `0.32`, clean `0.8s` fade-in and `1.4s` fade-out ending at `20.0s`.
- **Music cue guidance:** Preset `happy-beats-business-moves-vol-12-by-ende-dot-app.music-cues.md` — strongCues at `8.74s` (NFC/Hotspot handshake), `13.11s` (Transport matrix center beat), `16.93s`/`17.47s` (Outro SHA-256 & CI verification reveal); regular beats align reveal at `2.73s` and transport cut at `12.02s`.
- **Audio-reactive treatment:** Subtle; RMS/bass modulates circular logo halo opacity/blur gently on settled showcase beats; zero waveform bars or heavy strobing.
- **SFX posture:** Moderate, low-HF-risk UI clicks (`click_003`), switches (`switch_007`), soft drops (`drop_001`), card slides (`card-slide-1`), glitch opener (`glitch_002`), and heavy bell verification chimes (`impactBell_heavy_000`, `_003`).
- **Restraint rule:** Zero loud repeating high-frequency clicks; no unverified speed/benchmark numbers anywhere in audio or visuals.

## Storyboard (20.0s Total)

### Scene 1 — Hook (`0.00s – 2.75s`) — 2.75s
Alert cards enter cleanly (`Cloud quota exceeded`, `Peer unreachable behind strict NAT`). Headline **"YOUR FILES SHOULDN'T NEED A CLOUD."** clears in via fast blur-in (`0.25s`) and holds still.
- Sequential/interaction: 2 staggered alert chips slide in (`0.20s`, `0.55s`).
- Audio intent: Tight digital interruption into grounded focus.
- Audio-coupled idea: `interface/glitch_002.ogg` on alert box slam (`0.20s`).
- Transition mood: Soft glow wipe (`2.70s` beat `2.73s`) → Scene 2.

### Scene 2 — Reveal & Dual Theme Showcase (`2.70s – 7.00s`) — 4.30s
Circular `Logo.png` scales in smoothly inside pulsing `#60A5FA` orbital ring + **"ASTRON v1.0.0 • Kotlin 2.3.20 • Material 3"**. Light Theme and Cosmic Obsidian Dark Theme Home UI cards flank both sides showing real **SEND / RECEIVE / FILE EXPLORER / Apps / Web Drop / Light Drop** layout.
- Sequential/interaction: Logo hero lands -> dual theme Home cards spread cleanly (`3.75s`).
- Audio intent: Confident reveal landing + gentle UI drop.
- Audio-coupled idea: `impact/impactSoft_medium_001.ogg` (`2.72s`) + `interface/drop_001.ogg` (`3.75s`).
- Transition mood: Clean carry-across shift → Scene 3.

### Scene 3 — Working-App User Flow (`6.95s – 12.10s`) — 5.15s
Interactive 3-stage pipeline: **Stage 1 (File Explorer)**: simulated cursor selects `Perplexity-2.107.0.apks (Split Bundle)` → **Stage 2 (Receive HCE)**: toggles **NFC Type 4 HCE (`D2760000850101`)** & HAL-safe Hotspot → **Stage 3 (Transfer)**: Holographic gauge sweeps `0% -> 100%` over **Up to 3 TCP Streams • 32–512 KB Chunks • Room WAL `OP_FILE_RESUME`**.
- Sequential/interaction: Animated SVG pointer clicks `.apks` bundle (`7.45s`), flips NFC/Hotspot toggle (`8.70s` on `8.74s` strongCue), triggers gauge sweep (`9.10s–11.60s`).
- Audio intent: Tactile click + switch feedback leading into momentum.
- Audio-coupled idea: `interface/click_003.ogg` (`7.45s`), `interface/switch_007.ogg` (`8.70s`).
- Transition mood: Clean blur-swap → Scene 4.

### Scene 4 — Honest 12-Transport Matrix (`12.00s – 16.45s`) — 4.45s
Heading **"12 TRANSPORTS. ZERO FAKE STUBS."** anchors top while 6 crisp glass cards arrive cleanly with SVG icons: Multi-Stream LAN TCP, SoftAP + Wi-Fi Direct Fallback, Multicast + XOR FEC, Web Drop HTTP Server, Light Drop Optical QR, and Self-Hosted Relay + Wi-Fi Aware IPv6 + USB OTG.
- Sequential/interaction: 6 staggered transport cards slide in smoothly (pairs aligned near `12.55s`, `13.11s`, `13.64s`, holding fully readable through `16.45s`).
- Audio intent: Crisp card arrival cadence without HF fatigue.
- Audio-coupled idea: `casino/card-slide-1.ogg` (`12.55s`), `interface/drop_001.ogg` (`13.11s`).
- Transition mood: Crisp hard/swell reveal (`16.38s`) → Scene 5.

### Scene 5 — Verified Release & Outro (`16.38s – 20.00s`) — 3.62s
Emerald shockwave rings expand from verified shield (`SHA-256 VERIFIED • ALLOW_BACKUP=FALSE • ZERO NAF`) beside 4 factual badge cards (**188 JVM Tests (32 Suites)**, **8/8 Pixel 3a XL Instrumentation**, **0 Lint Errors • GitHub CI Green**, **4.55 MB R8 Minified APK**), resolving into circular **Astron** medallion + `github.com/CodeSorcerer-007/Astron` holding cleanly to `20.00s`.
- Sequential/interaction: Verified seal slams (`16.40s`), 4 verification pills lock (`16.93s` strongCue), final lockup settles (`17.47s` strongCue through `20.00s`).
- Audio intent: Deep resonant bell victory + clean music fadeout (`18.6s–20.0s`).
- Audio-coupled idea: `impact/impactBell_heavy_000.ogg` (`16.40s`), `impact/impactBell_heavy_003.ogg` (`17.47s`).

**Music mood for this video:** `cinematic` (`happy-beats-business-moves-vol-12-by-ende-dot-app.mp3`, 109.96 BPM).
**Audio summary:** Tight digital glitch opener transitions via a soft impact into an upbeat cinematic pulse anchoring interactive UI clicks, card arrivals, and a dual heavy-bell verification resolution before clean fade-out.

# Hyperframes Composition Brief: Astron v1.0.0

## Objective
Create a 20-second, 1920×1080 @ 30fps launch showcase video for **Astron v1.0.0** reflecting the current verified Android codebase (zero unverified speed/MLO claims, zero broken emoji characters) and produce `brag-output/brag.mp4`, `brag-output/brag.jpg`, and README-ready `brag-output/astron-showcase.gif`.

## Output
- Composition directory: `e:\Astron\brag-output\composition/`
- Rendered video: `e:\Astron\brag-output\brag.mp4`
- Best poster frame: `e:\Astron\brag-output\brag.jpg`
- README showcase GIF: `e:\Astron\brag-output\astron-showcase.gif`
- Format: landscape — `1920x1080` (`brag.mp4`), `960x540` @ 15fps high-palette (`astron-showcase.gif`)
- Duration: `20` seconds

## Source Material
- Project root: `e:\Astron`
- Primary files read: `README.md`, `screenshots/*.png`, `app/src/main/java/com/astron/app/ui/theme/Color.kt`, `app/src/main/java/com/astron/app/core/model/Models.kt`, `app/src/main/java/com/astron/app/core/nfc/AstronNfcHceService.kt`, `docs/TEST_REPORT.md`, `Logo.png`
- Product name: **Astron v1.0.0**
- Tagline / strongest factual claim: **Local-First • AES-256-GCM + ECDH P-256 • 12 Transports • 4.55 MB R8 Release**
- Copy that must appear verbatim:
  - `YOUR FILES SHOULDN'T NEED A CLOUD.`
  - `ASTRON v1.0.0`
  - `12 TRANSPORTS. ZERO FAKE STUBS.`
  - `188 / 32 JVM Unit Tests • 8 / 8 Pixel 3a XL UI`
  - `0 Errors Lint & GitHub CI • 4.55 MB R8 Minified APK`
  - `github.com/CodeSorcerer-007/Astron`

## Creative Direction
- Tone preset: `cinematic`
- Creative direction: High-craft Android engineering showcase with Light + Cosmic Obsidian Dark UI cards, SVG vectors, and authentic user workflow animation.
- Interpretation: Sharp snap-in arrives with clean static reading holds, aligned to beat cues without bouncy UI or idle float loops.
- Hook: `0.0–2.75s` alert cards (`Cloud quota exceeded`, `Peer unreachable behind strict NAT`) → `"YOUR FILES SHOULDN'T NEED A CLOUD."`
- Outro / punchline: Emerald SHA-256 seal + CI/Test/Release scoreboard + circular Astron medallion + `github.com/CodeSorcerer-007/Astron`.
- Avoid:
  - Broken Unicode emoji glyphs (`[?]`) — use inline SVGs everywhere
  - Speculative speed claims (`250 MB/s`, `Wi-Fi 7 MLO`, `100 GB < 35 MB RAM`, `SubtleCrypto` in WebDrop, `105/105 tests`)
  - Full-screen linear gradients (use radial glows over `#060913`)
  - CSS transforms colliding with GSAP transforms, `from()` tweens, or unseeded `Math.random()`

## Visual Identity
- `--color-ground`: `#060913`
- `--color-surface`: `#0D1424`
- `--color-surface-subtle`: `#141F36`
- `--color-border`: `#1E2D4A`
- `--color-ink`: `#F8FAFC`
- `--color-ink-muted`: `#A3B3C6`
- `--color-accent`: `#60A5FA`
- `--color-cobalt`: `#2563EB`
- `--color-verified`: `#34D399`
- `--color-error`: `#F87171`
- `--color-amber`: `#FBBF24`
- Display & Body font: `Inter`
- Telemetry font: `JetBrains Mono`
- Logo visual: `assets/images/logo.png` circular-clipped inside glowing orbital medallion.

## Storyboard
1. `scene-1-hook` (`0.00s – 2.75s`) — Alert pills + *"YOUR FILES SHOULDN'T NEED A CLOUD."*
2. `scene-2-reveal` (`2.70s – 7.00s`) — Circular Logo reveal flanked by real Pixel 3a XL Swiss Light & Cosmic Obsidian Dark Home screenshots.
3. `scene-3-flow` (`6.95s – 12.10s`) — Real Pixel 3a XL Explorer & Receive QR screenshots + NFC Type 4 HCE toggle → Holographic gauge sweep (`Up to 3 TCP Streams • 32–512 KB • Room WAL`).
4. `scene-4-transports` (`12.00s – 16.45s`) — `"12 TRANSPORTS. ZERO FAKE STUBS."` 2×3 staggered SVG-icon card matrix.
5. `scene-5-outro` (`16.35s – 20.00s`) — SHA-256 emerald shockwaves + 188/32 unit / 8/8 device / 0 lint errors / 4.55 MB APK verification badges + Astron lockup.

## Audio
- Audio role: Steady cinematic music bed with low-HF-risk UI & impact SFX.
- Music: `assets/music/happy-beats-business-moves-vol-12-by-ende-dot-app.mp3` (`data-track-index="10"`, `data-volume="0.32"`, `data-fade-in="0.8"`, `data-fade-out="1.4"`).
- Cue source: Precomputed preset (`happy-beats-business-moves-vol-12-by-ende-dot-app.music-cues.md`, 109.96 BPM) + optional `audio-data.json` RMS energy modulation on logo/shield glow.
- SFX assets copied to `composition/assets/sfx/`:
  - `assets/sfx/interface/glitch_002.ogg` (`0.20s`, track 11)
  - `assets/sfx/impact/impactSoft_medium_001.ogg` (`2.72s`, track 12)
  - `assets/sfx/interface/drop_001.ogg` (`3.75s`, track 13)
  - `assets/sfx/interface/click_003.ogg` (`7.45s`, track 14)
  - `assets/sfx/interface/switch_007.ogg` (`8.70s`, track 15)
  - `assets/sfx/casino/card-slide-1.ogg` (`12.55s`, track 16)
  - `assets/sfx/interface/drop_001.ogg` (`13.11s`, track 17)
  - `assets/sfx/impact/impactBell_heavy_000.ogg` (`16.40s`, track 18)
  - `assets/sfx/impact/impactBell_heavy_003.ogg` (`17.47s`, track 19)

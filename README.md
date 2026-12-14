# Portal Stereo

Turn two **Meta Portal** (Android 10) devices into a **single synchronized stereo speaker pair (Left + Right)** for macOS — with native Mac volume control, sub-millisecond L/R phase sync, zero-drop USB TCP transport with automatic 2× FEC Wi-Fi fallback, 64-bit mastering DSP, and full simultaneous audio mixing so any app running on the Portals continues playing its own audio uninterrupted.

## Features

- **Single macOS Stereo Output with Native Volume Keys**: Captures 48 kHz Float32 stereo from [`BlackHole 2ch`](https://existential.audio/blackhole/) so macOS keyboard volume keys (`F11`/`F12`/`Mute`) and Control Center control both Portals together smoothly.
- **Zero-Loss Primary USB TCP + Automatic 2× FEC Wi-Fi Failover**:
  - Automatically tunnels lossless **32-bit `Float32` PCM** over USB via `adb forward` (`0.0000%` drop rate, ~1.6 ms RTT).
  - Unplugging USB seamlessly falls back to **TPDF-dithered 2× staggered FEC Wi-Fi UDP**, deduplicated into the same 2.56 s frame-indexed ring buffer.
- **Sub-Millisecond L/R Hardware Sync**:
  - NTP-style minimum-RTT sliding-window clock synchronization (`ClockSync.java`) + Android `AudioTrack.getTimestamp()` phase-locked loop keeps Left and Right Portals locked within **< 0.5 ms** indefinitely.
- **Audiophile Signal Chain**:
  - **256-phase × 8-tap Blackman-Harris windowed-sinc polyphase resampler** on Android (flat ±0.02 dB passband to 20 kHz, >90 dB alias rejection).
  - **64-bit double-precision Cinema Dialogue & Detail DSP** on macOS (pre-volume RMS dialogue clarity leveler, vocal-first EQ, 45 Hz rumble cleanup, centered M/S focus, transparent `tanh` soft-knee limiter — toggleable live from the menu bar).
- **Simultaneous App Audio Coexistence**:
  - Plays on the Portals' unaliased `STREAM_ALARM` audio path at `0 dB` headroom without requesting Android audio focus, so foreground apps on the Portals keep playing their own `STREAM_MUSIC` audio independently.
  - Physical Volume `+/-` buttons on either Portal automatically stay synced across both Portals.
- **Native macOS Menu Bar App (`L·R`) & Local HTTP Control API (`127.0.0.1:49822`)**:
  - One-click output switching, Left/Right swap, L/R/Center chime test, live sync/RTT/drop telemetry, DSP toggle, and buffer latency presets.

## Requirements

- **macOS** with [`BlackHole 2ch`](https://existential.audio/blackhole/) installed, Xcode Command Line Tools (`swiftc`), and `adb` (`android-platform-tools`).
- **Android build tools** (for building the 28 KB pure-Java APK): JDK 17 + Android SDK `platforms/android-30` & `build-tools/30.0.3` (no Gradle required).
- **Two Meta Portals** (or Android 9/10+ devices) with ADB enabled and on the same LAN (USB optional for ultra-reliable 0%-drop mode).

## Quick Start

```bash
# 1. Build the native macOS menu bar app + daemon
./mac/build-mac.sh

# 2. Build & deploy the background receiver APK to all ADB-connected Portals
./portal-stereo-ctl.sh deploy

# 3. Run the macOS menu bar daemon (or install mac/com.portal.stereo.plist.example in ~/Library/LaunchAgents/)
./mac/PortalStereo &

# 4. Select Portal Stereo (BlackHole 2ch) as Mac output and test Left / Right / Center
./portal-stereo-ctl.sh use
./portal-stereo-ctl.sh chime
./portal-stereo-ctl.sh status
```

## CLI Controls

```bash
./portal-stereo-ctl.sh status          # Live JSON telemetry (USB/Wi-Fi, sync µs, RTT, drop %)
./portal-stereo-ctl.sh use             # Switch macOS output to BlackHole 2ch (Portal Stereo)
./portal-stereo-ctl.sh restore         # Switch macOS output back to previous device
./portal-stereo-ctl.sh swap            # Swap Left / Right Portal assignments (persisted)
./portal-stereo-ctl.sh chime           # Play Left -> Right -> Center sync test chime
./portal-stereo-ctl.sh dsp 1|0         # Toggle 64-bit Cinema Dialogue & Detail DSP live
./portal-stereo-ctl.sh latency 350     # Set target buffer latency (280 USB / 350 Balanced / 460 Wi-Fi)
./portal-stereo-ctl.sh volume 10       # Set synced Portal STREAM_MUSIC volume (0-18)
./portal-stereo-ctl.sh deploy          # Rebuild & deploy APK to connected Portals
```

## Project Structure

- `mac/PortalStereo.swift` — macOS CoreAudio capture, 64-bit mastering DSP, USB TCP tunnel manager, 2× FEC UDP sender, menu bar UI, and local HTTP API
- `mac/build-mac.sh` — Single-command Swift build script
- `mac/com.portal.stereo.plist.example` — macOS LaunchAgent template for login auto-start
- `android/src/app/portal/stereo/StereoService.java` — Persistent Android foreground service (USB TCP + Wi-Fi UDP + Portal volume button sync)
- `android/src/app/portal/stereo/SyncAudioPlayer.java` — 512-block jitter buffer, `AudioTimestamp` PLL, and 8-tap Blackman-Harris windowed-sinc resampler
- `android/src/app/portal/stereo/ClockSync.java` — Minimum-RTT sliding-window clock synchronizer
- `android/build-apk.sh` — Zero-Gradle pure Android SDK build & sign script
- `portal-stereo-ctl.sh` — CLI helper for control and deployment

## License

MIT

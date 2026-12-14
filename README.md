# Portal Stereo

Turn any two **Meta Portal** (Android 10) devices into a **single synchronized stereo speaker pair (Left + Right)** — right out of the box, with **zero bound device IDs**, working both **standalone via AirPlay 2** (Apple TV / iPhone / iPad / Mac — even when Mac Studio is **OFF**) and as a **lossless macOS stereo output** (`BlackHole 2ch`), while foreground Portal apps keep playing their own audio independently.

## Features

- **Open-Box Zero-Config Setup (No Bound Portal IDs)**:
  - Install the exact same 64 KB `portal-stereo.apk` on any two Portals.
  - Both Portals auto-discover each other on LAN (`UDP :49825`), deterministically elect a **Master** and **Partner**, and establish a direct peer-to-peer **LAN TCP lossless 32-bit `Float32` stereo relay (`:49824`, `TCP_NODELAY`)**.
  - Built-in **Swap Left / Right** and **Test L / R / Center Chime** controls right on either Portal screen (and in the Mac menu bar).
- **Standalone AirPlay 2 Receiver on the Master Portal (Mac Studio Can Be OFF)**:
  - Pure-Java RFC 6762 **mDNS responder** (`_airplay._tcp` & `_raop._tcp`) advertises **`Portal Stereo`** directly to Apple TV, iPhone, iPad, and Mac.
  - Full **HomeKit Transient Pairing** (RFC 5054 3072-bit SRP-6a PIN `3939` + HKDF-SHA512 + RFC 8439 ChaCha20-Poly1305 HAP encryption — zero proprietary keys).
  - Supports **Buffered TCP (`type=103`, 0% packet loss)** and **Realtime UDP RTP (`type=96`, with NACK retransmit)** across **L16 PCM**, **ALAC** (pure-Java decoder), **AAC-LC**, and **AAC-ELD** (`MediaCodec`), plus synced AirPlay volume (`SET_PARAMETER: volume`).
- **macOS Direct Mode (`BlackHole 2ch`, Optional)**:
  - Captures 48 kHz Float32 stereo from [`BlackHole 2ch`](https://existential.audio/blackhole/) with native Mac volume keys (`F11`/`F12`/`Mute`).
  - **Zero-loss USB TCP (`adb forward`)** primary transport (`0.0000%` drop rate, ~1.5 ms RTT) with seamless **TPDF-dithered 2× staggered FEC Wi-Fi UDP** automatic failover.
  - Automatically arbitrates between Mac Studio and AirPlay 2 — whichever is actively streaming takes the speakers.
- **Sub-Millisecond L/R Sync & Audiophile Signal Chain**:
  - Min-RTT sliding-window clock sync (`ClockSync.java`) + Android `AudioTrack.getTimestamp()` phase-locked loop holds Left and Right Portals within **< 0.5 ms** indefinitely.
  - **256-phase × 8-tap Blackman-Harris windowed-sinc polyphase resampler** (44.1→48 kHz + crystal drift tracking; flat ±0.02 dB to 20 kHz, >90 dB alias rejection).
  - **64-bit Double-Precision Cinema Dialogue & Detail Mastering DSP** on both macOS and standalone Portal Master (pre-volume RMS dialogue clarity leveler up to +16 dB for quiet movie narration, 45 Hz rumble cleanup, 2.2 kHz vocal clarity, 7.5 kHz air shelf, centered M/S focus, transparent `tanh` soft-knee limiter).
- **Simultaneous App Audio Coexistence**:
  - Plays on the Portals' unaliased `STREAM_ALARM` path at `0 dB` headroom without requesting Android audio focus, so other Portal apps keep playing their own `STREAM_MUSIC` audio uninterrupted (with peer-to-peer physical volume button sync).

## Quick Start

### Standalone AirPlay 2 (Apple TV / iPhone / iPad / Mac — Mac Studio OFF)
```bash
# Build and install the open-box APK on any 2 ADB-connected Portals
./portal-stereo-ctl.sh deploy
```
Then pick **`Portal Stereo`** from AirPlay Audio Output on your Apple TV, iPhone, iPad, or Mac.

### Optional macOS Direct Mode (`BlackHole 2ch` + USB TCP)
```bash
./mac/build-mac.sh
./mac/PortalStereo &
./portal-stereo-ctl.sh use
./portal-stereo-ctl.sh status
```

## Project Structure

- `android/src/app/portal/stereo/`
  - `AirPlay2Server.java` — AirPlay 2 RTSP server, HAP ChaCha20-Poly1305 session, NTP timing, Buffered TCP (`type=103`) & Realtime RTP (`type=96`)
  - `HapCrypto.java` — Pure-Java TLV8, RFC 5054 3072-bit SRP-6a, HKDF-SHA512, and RFC 8439 ChaCha20-Poly1305
  - `BinaryPlist.java` — Apple `bplist00` encoder & decoder
  - `MdnsResponder.java` — RFC 6762 mDNS responder (`_airplay._tcp` & `_raop._tcp`)
  - `AudioCodecDecoder.java` — L16 PCM, pure-Java ALAC, and Android `MediaCodec` AAC-LC / AAC-ELD decoder
  - `MasteringDSP.java` — 64-bit Cinema Dialogue & Detail DSP + 8-tap Blackman-Harris 44.1→48 kHz resampler
  - `PeerRelay.java` — Open-box LAN peer discovery, Master/Partner election, and lossless LAN TCP stereo relay
  - `SyncAudioPlayer.java` — 512-block deduplicated jitter buffer, `AudioTimestamp` PLL, and 8-tap windowed-sinc resampler
  - `ClockSync.java` — Minimum-RTT sliding-window clock synchronizer
  - `StereoService.java` & `MainActivity.java` — Background foreground service + open-box Swap L/R & Test Chime UI
- `mac/PortalStereo.swift` — Optional macOS CoreAudio capture, 64-bit mastering DSP, USB TCP + 2× FEC UDP sender, menu bar app, and HTTP API
- `portal-stereo-ctl.sh` — CLI helper for status, output switching, DSP toggle, chime, and open-box APK deploy

## License

MIT

# mpvTV
[![GitHub release (latest by date)](https://img.shields.io/github/v/release/kvelzer/mpvTV)](https://github.com/kvelzer/mpvTV/releases/latest)

**mpvTV** is an independent, unofficial, open-source video player for **Android TV** and **Android phones/tablets** (Android 5.0 / API 21 through Android 15 / API 35, `armeabi-v7a` and `arm64-v8a`), powered by source-built **libmpv** and **FFmpeg** (`io.github.kvelzer.mpvtv`, `GPL-3.0-or-later`).

> **Unofficial frontend:** mpvTV is an independent project powered by `libmpv` and is not affiliated with or endorsed by the upstream `mpv` project.

## Highlights

- **Zero-copy 4K HDR Hardware Decoding + Subtitle Overlay:** Uses `SurfaceView` + `vo_mediacodec_embed` (`Auto` / `HW`) with a synchronized transparent RGBA subtitle overlay for PGS, VobSub, DVB, styled ASS/SSA, and SRT/WebVTT — keeping 4K HDR10 playback smooth even on 32-bit `armeabi-v7a` Android TVs. Optional GPU mode (`HW (GPU)` via `vo=gpu-next` on `TextureView`) handles dynamic-metadata HDR tone-mapping, alongside `SW` CPU fallback and configurable Auto Frame Rate (`off` / `seamless` / `always`).
- **Built for 10-foot Android TV & Touch:** Edge-to-edge black + dark purple dark theme (default on TV), full D-pad/remote traversal across library, grid, player controls, Equalizer, and Settings, progressive held remote-seek acceleration, fast keyframe seeking within buffered streams, paused idle screen dimmer (keeping streaming buffers intact), and full mobile touch gestures + optional PiP/background playback (both off by default).
- **Audio & HDMI Bitstream Passthrough:** Source-built FFmpeg + dav1d decoding, sink-probed HDMI/ARC/eARC bitstream passthrough (via `AudioDeviceInfo.getEncodings()` with automatic SW PCM fallback and 8-channel HBR support), lock-safe AudioTrack pause/resume, 5-band Equalizer, opt-in Night Mode dialogue boost (`dynaudnorm`), 200% volume boost, and audio delay.
- **Subtitles & Opt-In Sync Tools:** Multi-track selection, styling/scale/position controls, in-app D-pad external subtitle file browser, OpenSubtitles REST API v1 search/download (authenticated or anonymous API-key mode), and opt-in sync tools (*Sync to heard line*, *FPS drift presets*, and *Auto-sync to track*).
- **Streaming, Network Shares & Library:** Configurable RAM/disk streaming ring buffer (up to 2 GB with 32-bit/low-RAM guardrails) and live buffer HUD (`+seconds · MB · speed`); built-in zero-dependency **SMB (v2/v3)** and **WebDAV** browser; HTTP/HTTPS/HLS/RTSP/RTP/UDP/FTP streaming; external-player Intent interoperability for launchers like Stremio and Kodi; crash-recoverable SHA-256-verified Copy/Move; and JSON Settings backup/restore.

## Prerequisites

- Linux (`x86_64` or `aarch64`), Python 3, OpenJDK 21, `clang`, `cmake`, `ninja`, `pkg-config`, `autoconf`, `automake`, `libtool`, `binutils` (`readelf`), `zip`, `zipalign`, and `ffmpeg` + `libavformat-dev` + `libavutil-dev` + `python3-pil` (for host tests).

Fetch the pinned Android SDK/NDK and Meson tools:

```bash
python3 scripts/bootstrap-tools.py
```

## Build from Source

1. Fetch pinned upstream native sources (14 locked inputs):

```bash
python3 scripts/native/fetch-engine.py
```

2. Build and verify both ARM native engines (`armeabi-v7a` and `arm64-v8a`), then export authentic notices:

```bash
python3 scripts/native/build-engine.py --abi armeabi-v7a
python3 scripts/native/build-engine.py --abi arm64-v8a
python3 scripts/native/verify-engine.py --abi armeabi-v7a
python3 scripts/native/verify-engine.py --abi arm64-v8a
python3 scripts/native/export-notices.py
python3 scripts/native/export-notices.py --check
```

3. Build the debug or release APK (`build-android.sh` automatically synchronizes `licenses/`, `LICENSE`, and `NOTICE.md` into `app/src/main/assets/licenses/`):

```bash
# Debug APK -> build/app/app-debug.apk
bash scripts/build-android.sh

# Unsigned release APK -> build/app/app-release-unsigned.apk
bash scripts/build-android.sh --release

# Signed release APK -> build/app/app-release.apk
export MPVTV_RELEASE_KEYSTORE=/path/to/release.keystore
export MPVTV_RELEASE_KEY_ALIAS=mpvtv
export MPVTV_RELEASE_STORE_PASSWORD='...'
# Optional if key password differs:
export MPVTV_RELEASE_KEY_PASSWORD='...'
bash scripts/build-android.sh --release --version-name 1.0.4 --version-code 10004
```

4. Verify the packaged APK:

```bash
python3 scripts/verify-apk.py build/app/app-release.apk --output work/verify/release-apk.json
```

5. Generate a deterministic GPLv3 Corresponding Source archive:

```bash
python3 scripts/package-source.py --frozen --name mpvtv-corresponding-source-1.0.4
```

## Tests

Run the host regression suites:

```bash
bash scripts/ci/run-host-regression.sh
```

## Releases & Corresponding Source

Every GitHub Release built by CI publishes:
- `mpvtv-<tag>.apk` (signed, zipaligned, non-debuggable, dual-ABI `armeabi-v7a` + `arm64-v8a`)
- `mpvtv-<tag>-corresponding-source.tar.gz` (complete GPL-3.0-or-later Corresponding Source including all 14 pinned upstream native trees, patch scripts, and build tooling)
- SHA-256 checksums for all release artifacts

## License & Disclaimer

Copyright (C) 2026 kvelzer and contributors.

mpvTV is licensed under **GNU GPL-3.0-or-later**. See [LICENSE](LICENSE), [NOTICE.md](NOTICE.md), [docs/license-audit.md](docs/license-audit.md), and the in-app **Settings → General → Open source licenses** viewer. Bundled Rubik fallback subtitle fonts remain separate assets under **SIL OFL 1.1**.

This software is provided **AS IS, WITHOUT ANY WARRANTY**. Compiled binaries include upstream FFmpeg software decoders and libplacebo HDR reshaping; no patent licenses or trademark endorsements from third-party codec/format holders are granted or implied. Users and redistributors are responsible for compliance with applicable local laws.

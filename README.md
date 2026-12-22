<p align="center">
  <img src="assets/icon.png" width="84" alt="Secure Drop icon" />
</p>

<h1 align="center">Secure Drop</h1>

<p align="center">
  <strong>English</strong> | <a href="README.ru.md">Русский</a>
</p>

<p align="center">
  Fast, offline, post-quantum encrypted file &amp; clipboard transfer between <strong>Android</strong>, <strong>PC</strong>, and <strong>Android-to-Android</strong> over local Wi-Fi - no cloud, no accounts, no installation required on Windows.
</p>

## Screenshots

<p align="center">
  <img src="docs/screenshots/pc-desktop.png" width="760" alt="Secure Drop Windows desktop window" />
</p>

<p align="center">
  <img src="docs/screenshots/android-transfer.png" width="250" alt="Secure Drop Android transfer screen" />
  &nbsp;&nbsp;&nbsp;
  <img src="docs/screenshots/android-explorer.png" width="250" alt="Secure Drop Android built-in file explorer" />
</p>

---

## Highlights

- **Post-quantum hybrid encryption (Protocol v2)**
  - **ML-KEM-768 (NIST FIPS 203) + X25519 + PSK** authenticated key exchange with a transcript-bound HKDF combiner.
  - **TLS 1.3** with strict SHA-256 certificate pinning embedded in the QR code.
  - **One-time single-device QR:** once the phone finishes the handshake, the QR key is wiped from RAM and all other devices are rejected until you generate a new QR.
  - **Per-file AES-256-GCM keys**, directional counter nonces, **256-packet anti-replay window**, and single-pass **SHA-256 chunk-tree (`SD-TREE-V2`)** verification.
  - Ephemeral session keys live **in RAM only** and are destroyed on exit.
- **Fast & resilient on any Wi-Fi**
  - Resumable chunked uploads and parallel resumable downloads (512 KB chunks, 32 KB write slices).
  - AIMD adaptive concurrency (`1..8` upload / `1..6` download) that scales up on 5 GHz Wi-Fi and backs off cleanly on weak 1-2 bar links.
  - Real-time sliding-window throughput and ETA; instant cancellation (including from the Android notification shade).
- **1-click Windows Mobile Hotspot (optional)**
  - Start a WPA2 Wi-Fi hotspot directly from the PC app without disconnecting the laptop from the internet, then connect the phone via the built-in **Wi-Fi QR** tab.
- **Phone-to-Phone direct transfer over local Wi-Fi / Hotspot**
  - Tap **«Принять с телефона (QR)»** on any Android phone to start an embedded TLS 1.3 Protocol v2 server with a one-time QR code, scan it from a second phone, and exchange files, photos, or text in both directions with the same post-quantum encryption.
- **Native Android app (Kotlin + Jetpack Compose)**
  - Built-in **File Explorer** (also usable standalone without QR, remembers last folder) with Linux-style breadcrumbs, search, sorting, list/grid views, photo/video thumbnails, real APK icons, pull-to-refresh, recursive folder selection, and full file operations (**copy, cut, paste, single & batch rename, delete, new folder**).
  - **Android Share Sheet** support (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`) to send files or text from any app.
  - **1-tap APK install / file open** for newly received files and **fast local deletion** strictly for PC-verified files.
  - **Two-way clipboard exchange (photos, screenshots, files, paths & text):** 1-click **Paste** button (automatically picks up newly taken Android screenshots newer than the last clipboard text) plus an inline text/paste bar on both PC (`Ctrl+V` too) and Android (including keyboard clipboard media), and 1-click copy back to clipboard for received items - with automatic lossless metadata stripping (EXIF, GPS, XMP, C2PA, comments) on images.
  - Minimalist UI keeping protocol & encryption specs tucked inside **About (`i`)**, with 3 themes (**Journey**, **Light**, **Classic**) and matching Windows 10/11 titlebar tinting.

---

## Quick Start

1. Download **`SecureDrop-v2.5.0.exe`** (Windows) and **`SecureDrop-v2.5.0.apk`** (Android 8.0+) from [**Releases**](../../releases).
2. **PC <-> Phone:** run `SecureDrop-v2.5.0.exe` on your PC (it creates `принято/` and `отдать/` next to the executable), connect both devices to the same Wi-Fi (or click **«Раздать Wi-Fi»** on Windows), and scan the QR code in the Android app.
3. **Phone <-> Phone:** connect both phones to the same Wi-Fi (or one phone's hotspot), tap **«Принять с телефона (QR)»** on the first phone, and scan its QR code on the second phone.

> **Note on Windows SmartScreen:** the prebuilt `.exe` is a standalone PyInstaller binary without a paid code-signing certificate, so Windows Defender / SmartScreen may show a warning. You can inspect the code and build it yourself in one command below.

---

## Building from Source

### PC (Windows / Linux / macOS)

Requires Python 3.11+ with Tk (`tkinter`).

```bash
pip install -r requirements.txt
python transit.py
```

Run protocol v2 self-tests:

```bash
python test_protocol_v2.py
```

Build standalone Windows `.exe`:

```bat
build_exe.bat
```

Output: `dist\SecureDrop.exe`.

### Android (APK)

Requires JDK 17 and Android SDK (API 36).

```bash
cd android-app
gradle testDebugUnitTest assembleRelease
```

Output: `android-app/app/build/outputs/apk/release/app-release.apk`.

By default, release builds fall back to standard local debug signing so anyone can build out of the box. To sign with your own release keystore, either set `SECUREDROP_SIGNING_PROPS=/path/to/signing.properties` or create an untracked `android-app/signing.properties`:

```properties
storeFile=/path/to/release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

---

## Repository Layout

```text
.
├── transit.py               # PC desktop GUI + TLS 1.3 server
├── mlkem768.py              # Pure-Python FIPS 203 ML-KEM-768
├── sd_clipboard.py          # Windows clipboard files/images/paths + lossless image metadata stripper
├── sd_crypto.py             # Hybrid PQ-AKE, ReplayWindow, SessionManager, chunk-tree hash
├── sd_hotspot.py            # Windows WinRT Mobile Hotspot controller
├── sd_theme.py              # Desktop themes (Journey / Light / Classic)
├── test_protocol_v2.py      # End-to-end PC protocol v2 tests
├── SecureDrop.spec          # PyInstaller build spec
├── build_exe.bat            # Clean Windows .exe build script
├── requirements.txt         # Python dependencies
├── assets/                  # App icons (SVG, PNG, ICO)
└── android-app/             # Native Kotlin + Jetpack Compose Android app
```

---

## License

[MIT](LICENSE)

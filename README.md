# Telesor

Share your phone's camera and NFC reader with another Android device over an encrypted WiFi connection.

## The Problem

You have an Android device with no camera and no NFC reader, but your phone has both. You need the camera for video calls, QR scanning, and the NFC reader for passkey scanning on that device.

## The Solution

Telesor streams your phone's camera to the target device with an **in-app low-latency preview**, and relays NFC APDUs when a real reader is available. Two capabilities remain **open platform gaps** and are not claimed as working:

- **System-wide virtual camera** (all apps see it as a real camera) — requires signature-level platform integration; the in-app preview is the supported path.
- **Virtual NFC reader** (apps on an NFC-less device see a tag) — HCE emulates a *card* for an external physical reader; it does not create a reader.

## Architecture

```
Phone (Provider)                    Target Device (Consumer)
┌─────────────────────┐             ┌──────────────────────────┐
│  Telesor App        │             │  Telesor App             │
│                     │             │                          │
│  • CameraX capture  │◄──WiFi────►│  • H.264 decode          │
│  • H.264 encoding   │  encrypted │  • In-app preview        │
│  • NFC reader       │  AES-256   │  • HostApduService (HCE, │
│                     │            │    needs external reader)│
└─────────────────────┘             └──────────────────────────┘
```

## Features

- 📷 **Camera Streaming** — H.264 low-latency video from phone to target device, rendered in Telesor's own preview
- 🔐 **NFC Relay** — APDU forwarding for an external reader touching the consumer (requires real NFC+HCE on the consumer)
- 🔒 **End-to-End Encryption** — ECDH + AES-256-GCM with sequence-numbered, replay-protected records and directional keys
- 📡 **BLE Discovery** — Automatic device discovery; pairing authenticates with a 256-bit out-of-band token (QR/manual copy)
- 🔄 **Auto-Reconnect** — Exponential backoff reconnection with fresh transport keys per reconnect
- 🔋 **Battery Optimization** — Foreground service (`connectedDevice|camera`) with battery exemption support
- ⚙️ **Settings** — Paired-device history, battery controls

## Requirements

**Both roles: Android 12 (API 31) or newer.**

### Provider (phone with camera + NFC)
- Camera
- NFC (for relay feature)
- Bluetooth LE
- WiFi

### Consumer (target device)
- Bluetooth LE
- WiFi
- NFC + HCE (only for the NFC relay feature)

## Setup

### 1. Build and install Telesor

```bash
./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

> **Note:** If the gradle wrapper jar is missing, run `gradle wrapper` first with Gradle 8.11+ installed, or download it from the [Gradle distributions](https://services.gradle.org/distributions/).

### 2. Pair devices

1. Open Telesor on both devices
2. Select **Provider** on the phone, **Consumer** on the target device
3. Grant requested permissions
4. Transfer the 256-bit pairing token from the provider to the consumer (QR or manual copy) — it is never sent over Bluetooth
5. Devices connect automatically over WiFi after mutual authentication

## How It Works

### Pairing Flow
```
Provider                              Consumer
   │  BLE advertise (TLSR magic)  ←──── BLE scan
   │  GATT server ready           ────→ GATT connect
   │                              ────→ 256-bit token via QR/manual (out of band)
   │  Offer (pubkey + proofs)     ←────→ Answer + mutual proof confirmation
   │  (identities, roles, transcript bound; token never on BLE)
   │  HKDF directional keys       ────→ HKDF directional keys
   │  Read: WiFi IP:port          ────→   (only after validation)
   │                              ←──── TCP connect (encrypted)
   │  Authenticated Hello         ←───→ Authenticated Hello
   ✅ Connected                         ✅ Connected
```

### Camera Pipeline
```
CameraX → YUV_420_888 → I420 → MediaCodec H.264 → AES-256-GCM → TCP
TCP → AES-256-GCM → MediaCodec decode → Surface → in-app preview
```

### NFC Relay (requires external physical reader)
```
External NFC reader → touches consumer device
→ HostApduService receives APDU (async, main thread never blocked)
→ Encrypted relay to provider
→ Provider: IsoDep.transceive() on physical tag
→ Response relayed back
→ Consumer returns response to external reader
```

## Project Structure

```
app/src/main/kotlin/dev/telesor/
├── TelesorApp.kt                    # Application class
├── ble/
│   ├── BleConstants.kt             # UUIDs, magic bytes
│   ├── BleDiscoveryManager.kt      # BLE advertising & scanning
│   └── BlePairingServer.kt         # GATT pairing handshake
├── camera/
│   ├── CameraCapture.kt            # CameraX YUV frame capture
│   ├── CameraPreviewView.kt        # Compose SurfaceView wrapper
│   ├── CameraSessionManager.kt     # Full pipeline orchestrator
│   ├── CameraStreamSender.kt       # Encoded frame sender
│   ├── H264Decoder.kt              # Consumer-side MediaCodec decoder
│   ├── H264Encoder.kt              # Provider-side MediaCodec encoder
│   └── VirtualCameraManager.kt     # Android 15 VirtualCamera via Shizuku
├── crypto/
│   └── SessionCrypto.kt            # ECDH + AES-256-GCM
├── data/
│   ├── Models.kt                   # DeviceRole, PairedDevice, etc.
│   ├── Protocol.kt                 # Wire protocol (sealed interface)
│   └── TelesorPreferences.kt       # DataStore persistence
├── net/
│   ├── ConnectionManager.kt        # Connection lifecycle + auto-reconnect
│   └── TelesorChannel.kt           # Encrypted TCP channel
├── nfc/
│   ├── NfcReaderManager.kt         # Provider NFC reader
│   ├── NfcSessionManager.kt        # NFC relay orchestrator
│   └── RelayHostApduService.kt     # Consumer HCE service
├── service/
│   └── StreamingService.kt         # Foreground service
├── shizuku/
│   └── ShizukuHelper.kt            # Shizuku permission management
├── ui/
│   ├── MainActivity.kt             # Navigation + ConnectionManager
│   ├── screens/
│   │   ├── ConnectionScreen.kt     # Active session UI
│   │   ├── PairingScreen.kt        # BLE pairing UI
│   │   ├── PermissionGateScreen.kt # Runtime permission grants
│   │   ├── RoleSelectionScreen.kt  # Provider/Consumer selection
│   │   └── SettingsScreen.kt       # Paired devices, battery, about
│   └── theme/
│       └── Theme.kt                # Material 3 theme
└── util/
    ├── BatteryOptimizationHelper.kt # Battery exemption requests
    └── PermissionHelper.kt          # Runtime permission utilities
```

## Tech Stack

- **Language:** Kotlin 2.1
- **UI:** Jetpack Compose + Material 3
- **Camera:** CameraX
- **Video:** MediaCodec H.264 (hardware)
- **Crypto:** ECDH (secp256r1) + AES-256-GCM + HKDF (directional keys)
- **Transport:** BLE (discovery) + TCP (data)
- **NFC:** HostApduService (HCE) + IsoDep
- **Build:** Gradle 8.11 + AGP 8.7

## Security

- All traffic is encrypted with AES-256-GCM
- Pairing authenticates with a 256-bit out-of-band token; the token never crosses the BLE link
- Handshake proofs bind device identities, roles and the transcript (substituted keys or wrong tokens are rejected)
- Session keys derive via HKDF with directional separation; every TCP reconnect derives fresh transport keys
- AEAD records carry sequence numbers with tag/length/version bound as associated data (replay and tamper rejected)
- Ephemeral key pairs per session; no long-term keys are stored
- Paired-device list is connection history, not durable trust — every new user session requires pairing

## Known Limitations

- **No system-wide virtual camera** — Creating a virtual camera visible to other apps requires signature-level platform integration (valid Companion Device Manager association + `POLICY_TYPE_CAMERA` + `CREATE_VIRTUAL_DEVICE`). Shizuku cannot grant this to a normal app. Telesor's supported camera path is its own in-app preview. The experimental backend is disabled and states this honestly rather than pretending.
- **NFC relay needs an external reader** — HCE makes the consumer emulate a *card*; an external physical NFC reader must tap the consumer. Apps on an NFC-less consumer cannot see a virtual tag.
- **NFC relay latency** — APDU round-trip over WiFi adds ~10-50ms. Most protocols tolerate this, but time-critical ones may not.
- **Single camera stream** — Currently supports one camera direction at a time (front or back).
- **Hardware validation pending** — Encoder color fidelity across codec vendors, real-device GATT flows, and background-streaming policy are verified per `docs/HARDWARE-ACCEPTANCE.md`.

## ⚠️ Disclaimer

This is a **personal project** built to solve a specific problem I had. It is not professionally maintained — don't expect regular updates, timely issue responses, or guaranteed support. Use at your own risk.

Contributions are welcome, but please understand that review and merge timelines are best-effort.

## License

This project is licensed under the [GNU General Public License v3.0](LICENSE).

# Review Remediation Map

Maps every finding from `telesor-review-2026-09-06.md` to its fix, regression test,
or explicitly outstanding hardware/platform blocker. Baseline: `8673707` (v0.5.1),
branch `fix/review-remediation`, protocol v2 (wire-incompatible with v1 by design).

**Verification:** `./gradlew testDebugUnitTest lintDebug` — 86/86 unit tests green,
lint clean under JDK 17.

## P1 — Core functionality and security

### 1. The connected UI never activates the camera or NFC pipelines — FIXED

`StreamingService` is now a `LifecycleService` coordinator: it owns
`ConnectionManager`, `CameraSessionManager` and `NfcSessionManager` across
rotation, routes packets only after the authenticated Hello, and rebinds managers
to the new channel on reconnect. `MainActivity` starts+binds the service, gates
composition on service state, and passes real callbacks (start/stop camera,
surface lifecycle, NFC controls, disconnect) into the UI — no nullable no-op
defaults. The foreground service is started with `connectedDevice|camera` types
and a `FOREGROUND_SERVICE_CONNECTED_DEVICE` permission; UI unbind no longer
disconnects; notification Disconnect/Stop actions work.

*Test coverage:* unit tests cover packet serialization and crypto; the
service→UI wiring is covered by the hardware acceptance checklist
(`docs/HARDWARE-ACCEPTANCE.md`) because it requires Android framework components.

### 2. Virtual-camera creation does not actually run with Shizuku privileges — FIXED (disabled honestly)

The reflection-based creation path is disabled in production.
`VirtualCameraManager.create()` refuses to run unless explicitly enabled by
developer tooling, never fakes success, and exposes an honest user-facing reason
(`VIRTUAL_CAMERA_UNAVAILABLE_REASON`) in the UI and logs. The in-app preview is
the supported path. A real privileged PoC (valid CDM association,
`POLICY_TYPE_CAMERA`, signature-level `CREATE_VIRTUAL_DEVICE`) remains an **open
platform gap** — no fabricated Shizuku privilege path is claimed.

### 3. VirtualDevice cameras are not automatically cameras for every normal app — DOCUMENTED AS OPEN

README no longer claims system-wide transparency. The supported scope is the
in-app preview; third-party-app camera enumeration via VirtualDevice contexts,
an integrated receiving app, or a platform/HAL camera provider are recorded as
open architecture work in `docs/HARDWARE-ACCEPTANCE.md`.

### 4. HCE cannot replace a missing NFC reader — FIXED (capability-gated, honest UI)

The consumer's HCE relay is capability-gated: it requires real NFC/HCE hardware
and is labeled in the UI as requiring an **external physical reader** touching
the consumer. The virtual-reader promise (apps on an NFC-less consumer seeing a
tag) is not claimed anywhere; remote-APDU app integration remains an open item.
`ConnectionScreen` shows real NFC state with explicit start/stop controls.

### 5. The pairing code does not authenticate the ECDH exchange — FIXED (protocol v2)

Replaced the plaintext `CODE|PUBKEY|DEVICE_ID` scheme with a **256-bit
out-of-band token** (`SessionCrypto.generatePairingCode()` → 64 hex chars,
transferred by QR/manual copy, never sent over BLE/GATT). The handshake
(`ble/PairingHandshake.kt`) binds identities, roles and the transcript via
`SessionCrypto.proof()` (HMAC-SHA256 over token + fields), performs mutual
confirmation (offer → answer → proof), and rejects substituted keys, wrong
tokens, and role/identity substitution. Keys derive via HKDF with directional
separation; each TCP reconnect derives fresh transport keys from a new nonce
exchange. README MITM wording corrected.

*Tests:* `PairingHandshakeTest` — offer/answer/proof roundtrip, provider-identity
substitution, wrong token, consumer-id-as-provider rejection; `SessionCryptoTest`
— tamper, replay, direction separation, transport epochs.

### 6. TCP acceptance treated as authenticated, no liveness deadline — FIXED

`ConnectionManager` now requires an authenticated Hello (peer ID, role opposite
to local, protocol version match) within a finite 5s deadline before CONNECTED is
published; `TelesorChannel` sets a 5s `soTimeout` during handshake and 20s after,
with a 10s write watchdog. Missed Pongs fail via `withTimeout(15_000)` around the
ping await. Unauthenticated peers cannot occupy the slot beyond the deadline.

*Tests:* `TelesorChannelTest` — silent unauthenticated client hits the 5s
handshake timeout and a fresh provider accepts the next client; oversized record
lengths rejected without allocation; mismatched keys fail the first read.

## P2 — Reliability and correctness

### 7. Virtual camera destroyed before its asynchronous surface exists — CLOSED BY DISABLE

Moot in production: the virtual camera backend is disabled (finding 2). The
experimental path documents the required registration/stream-configuration
lifecycle split for a future platform integration.

### 8. Invalid pairing data acknowledged before validation — FIXED (protocol v2)

GATT no longer carries credentials: the pairing exchange is proof-based
(finding 5), WiFi metadata is only readable after the authenticated handshake,
and wrong-code/substitution attempts fail on both endpoints without a TCP
upgrade. Prepared-write handling validates offsets/overlap/cancel and bound
sizes; handshake stages time out and track terminal state so a mid-handshake
disconnect surfaces as an error instead of an indefinite wait.

*Tests:* `PairingHandshakeTest`, `PairingChunksTest` (min/max MTU roundtrip,
duplicate/out-of-order fragment rejection, oversized totals).

### 9. Cancelling a pending server accept leaks the listening socket — FIXED

`TelesorChannel.listen()` tracks the `ServerSocket` as a resource, closes it in
`finally`, and the `blocking{}` helper closes the channel on cancellation
(`invokeOnCancellation → close()`). `ConnectionManager` assigns `_channel`
before `accept()`/`connect()` block so teardown can reach it.

*Tests:* `TelesorChannelTest` — close during pending accept frees the port
(verified by rebind); cancelling the listen job closes the listener socket;
connect to a dead port fails within the deadline.

### 10. Auto-reconnect disabled after manual disconnect — FIXED

Reconnect policy is per-session: `start()` resets it during serialized session
startup after the previous session is fully torn down; consumer sessions stop
after 10 consecutive failures (ERROR state) instead of retrying forever.

### 11. NFC APDU handling blocks the main thread — FIXED

`RelayHostApduService.processCommandApdu` returns `null` immediately and
delivers asynchronously via `sendResponseApdu`; jobs are session-scoped with
unique generations so a late response cannot cross into another tag session;
cleanup runs in `finally` on success/timeout/send-failure/stop, and stop cleanup
is unconditional (no Activity required). Raw APDU logging removed.

*Tests:* `PendingApduResponsesTest` — expect/deliver/cancelAll semantics.

### 12. Queue overflow silently loses protocol messages — FIXED

Control delivery is reliable: `TelesorChannel` fails the connection explicitly on
congestion instead of dropping; encoded config/keyframes are never silently
dropped (`H264Encoder` propagates send failures); delta-frame overflow triggers
a real `PARAMETER_KEY_REQUEST_SYNC_FRAME` IDR recovery plus re-sent SPS/PPS
(`CameraSessionManager.handlePacket` → `RequestKeyFrame`). Raw capture frames
are the preferred drop point (bounded channel, KEEP_ONLY_LATEST).

*Tests:* `H264EncoderTest` — capability validation, odd dimensions, config
frame handling.

### 13. Flexible YUV does not guarantee packed I420 input — PARTIALLY FIXED, HARDWARE-BOUND PART OPEN

`H264Encoder` validates codec capabilities via `MediaCodecList` (encoder exists,
size supported) before configure, checks input-buffer capacity, and negotiates
the actual captured resolution. Full `getInputImage()` plane-stride input and
color-bar hardware verification remain on the hardware acceptance checklist —
they cannot be proven on the JVM.

### 14. Connection and sensor lifetimes do not match the background promise — FIXED

Service-owned lifecycle (finding 1) with `connectedDevice|camera` FGS types;
CameraX operations main-thread confined; NFC stop is unconditional and
idempotent; analyzer/callback executors are shut down; encoder/decoder teardown
is serialized (`H264Decoder` teardown lock — stop() racing decodeLoop's finally
is now safe and idempotent).

### 15. Paired-device management is never populated — FIXED (honest semantics)

`ConnectionManager` persists a `PairedDevice` entry **only after authenticated
handshake completion** (history, not durable trust — ephemeral keys are never
persisted). Settings forget now disconnects an actively connected peer first;
the list reflects persisted records on restart.

### 16. CI lint command fails — FIXED

`./gradlew testDebugUnitTest lintDebug` passes (86 tests, lint clean). The
API-35 boundary is encapsulated: `VirtualCameraManager` is `@RequiresApi(35)`
and its user-facing reason string moved to a top-level constant so API-31 code
can reference it without tripping `NewApi`. Lint was not suppressed.

## Further improvements

| Item | Status |
| --- | --- |
| Truthful capabilities (real camera/NFC probe in Hello) | Partial — capability detection wired through `ConnectionManager.detectCapabilities`; hardware probe validation on checklist |
| Replay/record integrity | Fixed — sequence-numbered AEAD records, AAD-bound tag/length/version, directional keys, fresh transport epoch per reconnect (`SessionCryptoTest`) |
| BLE robustness (bounded prepared writes, expiry, low-MTU) | Fixed — bounded chunks with offset/overlap/cancel validation, per-stage timeouts (`PairingChunksTest`, `PairingHandshakeTest`) |
| Permission UX | Fixed — location no longer mandatory (`neverForLocation`), notifications optional, camera gated on hardware, permanent-denial → app-settings action, battery switch reflects system state on resume |
| Documentation/version consistency | Fixed — README states Android 12 (API 31) minimum; Settings shows `BuildConfig.VERSION_NAME` |
| Battery controls | Fixed — permission-free settings-intent exemption, truthful state refresh on resume |
| Protocol stability | Fixed — explicit `SerialName`s on all wire types; debug/release cross-compat runs on the hardware checklist |
| State/failure propagation | Partial — encoder/decoder failures propagate to session state; full UI error surfacing on checklist |
| NFC privacy | Fixed — raw APDU logging removed |
| Testing depth | Improved — 86 unit tests incl. loopback transport suite; orchestration/GATT/codec/HCE remain instrumentation+hardware items |

## Residual risks / open items

1. **System-wide virtual camera** — open platform gap (signature-level
   integration or HAL provider required). In-app preview is the supported path.
2. **Virtual NFC reader for NFC-less consumers** — not provided by HCE; needs
   platform integration or an app-specific remote-APDU protocol.
3. **Hardware-only behaviors** — encoder color fidelity across planar/
   semiplanar codecs, real BLE GATT flows, HCE timing, FGS background camera
   policy: see `docs/HARDWARE-ACCEPTANCE.md`.
4. **Dependency updates** — lint suggests newer AndroidX/AGP versions; pinned
   versions kept for this remediation to keep the diff reviewable.

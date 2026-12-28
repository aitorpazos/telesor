# Status

Branch: `fix/review-remediation` (baseline 8673707, v0.5.1). Protocol v2 — wire-incompatible with v1.

## Done

- Phase 1 (crypto/pairing/transport): 256-bit OOB token pairing, proof-bound
  handshake (identities/roles/transcript), HKDF directional keys, replay-safe
  sequence-numbered AEAD records with AAD-bound headers, fresh transport epoch
  per TCP reconnect, cancellation-safe `TelesorChannel` (tracked listener,
  close-on-cancel, write watchdog, handshake/read deadlines).
- Phase 2 (service-owned wiring): `StreamingService` as `LifecycleService`
  coordinator owning ConnectionManager + camera/NFC managers across rotation;
  packet routing post-Hello; `connectedDevice|camera` FGS; MainActivity
  start/bind with real callbacks; UI unbind ≠ disconnect; ConnectionScreen NFC
  controls; virtual camera disabled with honest reason; virtual camera constant
  moved out of the API-35 class (lint clean).
- Phase 3 (codec/NFC/permissions): encoder capability validation +
  input-capacity check + real IDR sync-frame recovery; decoder teardown
  serialized and idempotent, bounded input waits; async HCE with session-scoped
  cancellation and unconditional cleanup; permission UX (no mandatory
  location/notifications, camera gated on hardware, permanent-denial settings
  action, truthful battery switch, BuildConfig version); forget disconnects
  active peer; paired history persisted post-authentication.
- Docs: `docs/REVIEW-REMEDIATION.md` (all 16 findings + further improvements
  mapped), `docs/HARDWARE-ACCEPTANCE.md`, README honesty pass (API 31 min,
  OOB token, no virtual-camera/virtual-reader overclaim).

## Verification

- `./gradlew compileDebugKotlin compileDebugAndroidTestKotlin` — clean
- `./gradlew testDebugUnitTest` — **86/86 green** (incl. 10 new loopback
  transport regression tests: handshake, frame gating, key mismatch, close
  unblocks reader, accept-cancel port reuse, listen-job cancel, oversized
  record rejection, unauthenticated timeout + recovery, bidirectional ordering,
  dead-port connect)
- `./gradlew lintDebug` — clean (no suppressions)

## Outstanding (not closeable locally)

- System-wide virtual camera: open platform gap (signature/HAL integration).
- Virtual NFC reader for NFC-less consumers: not provided by HCE; open.
- Hardware-only validation: encoder color fidelity (planar/semiplanar), real
  GATT flows, HCE timing, FGS background camera policy, debug↔release interop,
  30-min soak — see `docs/HARDWARE-ACCEPTANCE.md`.
- Dependency bumps suggested by lint intentionally deferred.

## Commits

All work committed on `fix/review-remediation` in conventional-commit slices;
nothing pushed or published.

- `b913086` feat!: authenticate pairing with 256-bit OOB token (protocol v2)
- `84e91d0` feat: service-owned streaming lifecycle and honest permission UX
- `edb4ed1` fix: codec capability validation, async HCE, serialized decoder teardown
- `855892e` build: enable BuildConfig generation and add lifecycle-service
- `b30968c` docs: review remediation map, hardware acceptance checklist, status

# Hardware Acceptance Checklist

Operations that cannot be verified on the JVM or in unit tests. Each item needs
two physical devices (one NFC/camera-capable provider, one consumer) on the same
WiFi network. Protocol v2 peers only — both builds must be from this revision or
newer.

## 1. Pairing (BLE + OOB token)

- [ ] Provider advertises; consumer discovers and connects over GATT
- [ ] 256-bit token transfer via QR/manual copy; wrong token rejected on both ends with visible error
- [ ] Pairing completes only after mutual proof confirmation; WiFi credentials never readable before validation
- [ ] Cancel/disconnect at every handshake stage terminates both endpoints with an error (no hung UI)
- [ ] Low-MTU phone (ATT MTU 23): chunked exchange completes; exact-boundary values roundtrip
- [ ] Second pairing attempt while one is active is rejected; attempts expire

## 2. Transport

- [ ] TCP connect + authenticated Hello within deadline; wrong protocol version refused with clear message
- [ ] Kill WiFi during stream: consumer reconnects with fresh transport keys (no key reuse), provider accepts
- [ ] Manual disconnect → re-pair → drop network → auto-reconnect still engages
- [ ] Silent (unauthenticated) TCP client times out; provider can accept a legitimate peer afterwards
- [ ] Airplane-mode toggle during active session: clean teardown, no leaked sockets (check `ss -tnp`)

## 3. Camera pipeline

- [ ] Provider: start/stop from UI and from notification; viewfinder passthrough renders
- [ ] Consumer: decoded stream renders to in-app preview; start/stop idempotent
- [ ] Color bars / test chart: verify color fidelity on both a planar and a semiplanar encoder (finding 13 residual)
- [ ] Odd resolutions (e.g. 1279×719): capability check falls back gracefully
- [ ] Saturate the link (low bitrate + high motion): stream degrades at IDR boundaries, recovers to decodable output; control packets (stop/NFC) still delivered
- [ ] Rotate provider and consumer during streaming: session survives (service-owned), no retained camera after stop
- [ ] Background the provider: streaming continues under FGS `camera` type; notification controls work

## 4. NFC relay (HCE topology)

- [ ] Consumer has real NFC+HCE; external physical reader touches the consumer
- [ ] APDU roundtrip latency acceptable for target protocol (FIDO2 test)
- [ ] Reader removed mid-transceive: session-scoped cleanup, no stale response delivered to the next tag session
- [ ] Consumer without NFC hardware: feature shown as unavailable (not silently broken)
- [ ] No APDU content in logcat

## 5. Virtual camera / virtual reader (OPEN platform gaps)

- [ ] Confirm in-app preview is the only camera path offered; virtual-camera UI shows the honest unavailable reason
- [ ] If a platform/HAL integration is ever attempted: validate third-party app camera enumeration on the target OS build before any UI promises

## 6. Permissions & system integration

- [ ] Fresh install: permission gate shows only needed permissions (no location on API 31+ scan, no notification requirement blocking start)
- [ ] Permanently denied permission: "Open settings" action appears and works
- [ ] Device without camera (consumer): no camera permission requested
- [ ] Battery exemption: switch reflects system state after returning from settings; no `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` abuse
- [ ] Forget paired device while connected: active session disconnects, list updates, restart shows persisted state
- [ ] Debug build ↔ release build (minified) interop: full pairing + streaming session

## 7. Soak

- [ ] 30-minute continuous stream: no leak growth (RSSI stable, `dumpsys meminfo` stable), latency bounded
- [ ] 10 connect/disconnect cycles: no port exhaustion, no executor/thread leaks (`adb shell ps -T | grep telesor`)

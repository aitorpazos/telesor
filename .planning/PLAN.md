# Review remediation

Baseline: 8673707. Branch: fix/review-remediation.

## Plan
1. Authenticate out-of-band pairing; bind identities/roles/keys; versioned directional records, transport deadlines/cancellation/reconnect tests.
2. Service-owned connection + camera/NFC routing, preview lifecycle, capability gating, persistent pairing history.
3. Safe codec queues/input/teardown; async HCE and deterministic cancellation; permissions/settings.
4. Unit/lint/debug/release verification and honest hardware acceptance checklist.

## Architecture decisions
- Replace unsafe six-digit exchange with a randomly generated 256-bit out-of-band token. Never send the token on BLE. A short code requires an audited PAKE, not our old hash-based scheme. Token transfer UX is less convenient but provides a defensible non-password authentication primitive.
- The system-wide camera and virtual NFC reader promises are NOT closed by an in-app preview or HCE. Disable misleading paths, retain explicit unsupported capability, and track platform integration as open. No fabricated Shizuku privilege/association or hardware validation.
- Saved peers are connection history, not durable trust. Each fresh user session requires pairing. Session reconnect uses new authenticated transport keys.

## Execution status
In progress. Coding CLI authentication was unavailable (expired OAuth / invalid refresh token); implementation performed directly. No external publishing/release authorized.

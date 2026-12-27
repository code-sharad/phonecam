# Contributing to PhoneCam

Thanks for contributing!

## Repository Layout

- `desktop/` — Desktop app (cross-platform Blood UI in `desktop/ui/`, Python workers, patched `scrcpy` client, optional Go WebRTC helper).
- `android/` — Android Companion app (Kotlin, Camera2, EGL/GLES2, MediaCodec, mTLS/QR pairing).
- `docs/` — Wire protocol spec, architectural decisions, setup guides, and empirical notes.
- `scripts/` — Pre-flight verification scripts.

## Before Opening a Pull Request

Run the checks relevant to the area you touched:

```bash
# Python workers
cd desktop && python3 -B -m unittest test_capture test_companion

# Go WebRTC helper (if desktop/native/webrtc/ changed)
cd desktop/native/webrtc && go test -race ./...

# Blood UI (if desktop/ui/ changed)
./desktop/build

# Android Companion (if android/ changed)
cd android && ./gradlew testDebugUnitTest assembleDebug

# Repo hygiene (ignores, large binaries, secret/PII scan)
./scripts/check-repo.sh
```

## Security & Privacy Guidelines

- Never commit private keys, certificates, keystores (`*.jks`, `*.keystore`, `*.pem`, `*.key`), `local.properties`, built binaries, APKs, or release tarballs.
- Never log or echo pairing tokens, 6-digit pairing codes, or raw device serial numbers.
- Use RFC 5737 documentation IPs (`192.0.2.x`, `198.51.100.x`, `203.0.113.x`) or standard mock ranges (`192.168.1.x`) in tests and docs.
- Keep `docs/companion-protocol.md` in sync whenever wire messages or framing change.

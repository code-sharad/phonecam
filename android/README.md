# PhoneCam Companion (Android)

Standalone Kotlin app (`com.phonecam.companion`) targeting **Android 12+ (`minSdk 31`, `compileSdk 35`, `arm64-v8a`)**. Uses Camera2, EGL/GLES2 real-time Studio Looks, `MediaCodec` (HEVC/H.264 + AAC), mTLS TCP on port `42100`, 6-digit PIN pairing, `NsdManager` (`_phonecam._tcp`), and optional WebRTC (`io.getstream:stream-webrtc-android`). No Play Services required.

## Prerequisites

- **JDK 17** (e.g. Eclipse Temurin 17)
- **Android SDK** with:
  - `platform-tools`
  - `platforms;android-35`
  - `build-tools;35.0.0`
- The Gradle wrapper (`./gradlew`, pinned to Gradle `8.10.2`) is included — no global Gradle install needed.

Configure `ANDROID_HOME` (or create an untracked `android/local.properties` with `sdk.dir=/path/to/android/sdk`).

## Build & Test

```bash
cd android

# Run JVM unit tests (Protocol, PairingManager, MediaTransform, StudioLook, LiveBitrate, AdtsHeader)
./gradlew testDebugUnitTest

# Build debug APK -> app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleDebug

# Install on a connected phone
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Release signing

GitHub Releases publishes `phonecam-companion.apk` from the signed Android
release build. The release workflow checks the APK against the certificate
SHA-256 fingerprint in the repository variable `PHONECAM_SIGNER_SHA256`.
It reads the keystore, passwords, and alias from the repository's
`PHONECAM_KEYSTORE_BASE64`, `PHONECAM_KEYSTORE_PASSWORD`,
`PHONECAM_KEY_ALIAS`, and `PHONECAM_KEY_PASSWORD` secrets.

Reuse the existing keystore for future releases and keep a secure backup
with access to its password. To build the release APK locally, provide
`PHONECAM_KEYSTORE_PATH` and the three signing credentials as environment
variables, run `./gradlew assembleRelease`, and check the certificate with
`apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk`.

## Live camera processing

The recording request prefers high-quality noise reduction and tone mapping and disables
edge enhancement when the camera advertises both the mode and a writable request key.
The camera may expose different controls for each lens. PhoneCam leaves private vendor
HDR settings untouched.

When supported, Camera2 face metadata guides exposure toward the largest confident face.
Metering updates at most four times per second and falls back to normal scene metering
after a second without a face. Tap-to-focus and exposure lock take priority.
The Natural preset bypasses Look adjustments at neutral slider settings, while camera
processing remains active. The GPU tracks face metadata at up to 11 Hz independently
of metering and fades the light out on detection loss.

Balanced samples the original camera texture on the GPU roughly six times a second.
A grid of 48 scene samples estimates the color of near-neutral midtones outside the
face. Dark, saturated and clipped samples receive little or no weight. A second grid
inside the face estimates local magenta and yellow casts and scales the shadow lift
down for bright faces or the torch. The correction fades toward neutral when there
are too few usable samples. The camera never sends pixels to the CPU for analysis.

Changes blend over time, with a faster update when the torch switches. AE/AF lock
holds the last estimate. Intensity blends the result with the camera feed, and manual
warmth and brightness apply afterward. For a neutral starting point, use Balanced
with warmth and brightness at zero. Other Looks keep their own color rendering.
The same correction applies to preview, recording and webcam. It cannot restore
clipped detail or reliably infer white balance from a uniformly colored scene.
Clean no longer adds sharpening.

If sensor cadence falls below 95% of the target for two consecutive one-second windows,
PhoneCam switches to FAST processing. A second sustained slowdown disables face metering.
The next stream retries the higher quality settings. This guard measures camera cadence,
not encoder delay or network congestion.

## Release Signing

Release builds (`./gradlew assembleRelease`) read signing credentials strictly from environment variables — never commit keystores or passwords:

| Env var | Description |
| --- | --- |
| `PHONECAM_KEYSTORE_PATH` | Path to `.jks` / `.keystore` file |
| `PHONECAM_KEYSTORE_PASSWORD` | Keystore password |
| `PHONECAM_KEY_ALIAS` | Key alias inside the keystore |
| `PHONECAM_KEY_PASSWORD` | Key password |

> **Important:** Keep the same release signing key across upgrades. Changing the signing key forces an uninstall/reinstall, which clears app-private mTLS identities and requires re-pairing.

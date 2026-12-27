# PhoneCam Companion (Android)

Standalone Kotlin app (`com.phonecam.companion`) targeting **Android 12+ (`minSdk 31`, `compileSdk 35`, `arm64-v8a`)**. Uses Camera2, EGL/GLES2 real-time Studio Looks, `MediaCodec` (HEVC/H.264 + AAC), mTLS TCP on port `42100`, offline ZXing QR pairing, `NsdManager` (`_phonecam._tcp`), and optional WebRTC (`io.getstream:stream-webrtc-android`). No Play Services required.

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

## Release Signing

Release builds (`./gradlew assembleRelease`) read signing credentials strictly from environment variables — never commit keystores or passwords:

| Env var | Description |
| --- | --- |
| `PHONECAM_KEYSTORE_PATH` | Path to `.jks` / `.keystore` file |
| `PHONECAM_KEYSTORE_PASSWORD` | Keystore password |
| `PHONECAM_KEY_ALIAS` | Key alias inside the keystore |
| `PHONECAM_KEY_PASSWORD` | Key password |

> **Important:** Keep the same release signing key across upgrades. Changing the signing key forces an uninstall/reinstall, which clears app-private mTLS identities and requires re-pairing.

# TINEAR

[한국어](README.md)

TINEAR is a local music player for Android car head units. It plays FLAC and DSF files from internal storage or a connected USB drive and supports folder browsing, a play queue, album art, and a home screen widget. No account is required.

The app uses [Kotlin and Jetpack Compose](android-app/). The [Rust playback engine](rust-core/) connects to Android through JNI, handles FLAC and DSF decoding, and sends audio to Oboe.

## Design goal

**TINEAR plays the source audio on the head unit so the vehicle's DSP can handle volume and sound tuning.** The playback path applies no app-level gain boost, EQ, loudness normalization, or limiter. This lets you use the EQ, crossover, and time alignment already available in your vehicle's DSP. If another app temporarily takes audio focus, TINEAR pauses playback.

- **FLAC** is decoded losslessly to PCM. TINEAR requests the source sample rate from Android and passes floating-point PCM to a stereo output stream.
- **DSF** is currently converted to PCM for playback. Android's shared audio path, the head unit's mixer, and the connection to the DSP may affect the sample rate or output level. Bit-perfect delivery to the DSP input needs to be verified on each device.

## Install or update on a head unit

[Download the signed APK](https://github.com/imleesg/tinear-public/releases/download/v1.14/TINEAR-1.14-signed.apk) · [Release notes](https://github.com/imleesg/tinear-public/releases/tag/v1.14)

1. Download `TINEAR-1.14-signed.apk`.
2. Copy the APK to the head unit, for example using a USB drive, and open it in the head unit's file manager.
3. If Android asks for permission, allow the file manager to **Install unknown apps**.
4. Select **Update**. The APK uses the same signing certificate as the original TINEAR 1.12 release, so it can update that installation in place.

If you use USB debugging, run `adb devices` to confirm the head unit is connected, then run the following command from the directory containing the APK.

```bash
adb install -r TINEAR-1.14-signed.apk
```

If Android reports a signature mismatch, check where the installed version came from. An in-place update requires the same signing certificate.

## Build requirements

- Linux and Bash. The [build script](build.sh) targets Arch Linux and Omarchy.
- JDK 17 and a Gradle version compatible with Android Gradle Plugin 8.9.1. The repository has no Gradle Wrapper.
- Android SDK Platform 36 and the Android NDK. For direct installation, install SDK Platform-Tools for `adb`.
- Rustup and Cargo. The [toolchain configuration](rust-toolchain.toml) pins Rust 1.100.1. The script installs the Android targets and installs `cargo-ndk` if needed.

The APK supports Android 8.0 (API 26) and later on ARM64 (`arm64-v8a`) and 32-bit ARM (`armeabi-v7a`).

## Build and install the APK

Clone the repository and run the build from its root directory. Set `ANDROID_HOME` to your SDK location if it differs from the example.

```bash
git clone https://github.com/imleesg/tinear-public.git
cd tinear-public
export ANDROID_HOME="$HOME/Android/Sdk"
./build.sh
```

The script builds the native Rust libraries into `android-app/src/main/jniLibs/` and uses Gradle to produce the APK. If the SDK contains several NDK versions, the script selects the newest one. To select a specific NDK or Gradle installation, set `ANDROID_NDK_HOME` to the NDK directory or `GRADLE` to the Gradle executable.

| Command | Result |
| --- | --- |
| `./build.sh` | Builds the debug APK at `dist/car-flac-tui.apk` |
| `./build.sh install` | Builds the debug APK and installs it on a connected device using `adb` |
| `./build.sh release` | Builds the unsigned release APK at `dist/TINEAR-1.14-release-unsigned.apk` |

For direct installation, enable USB debugging and confirm the connection with `adb devices`. When you first open TINEAR, grant storage access so it can browse your music folders. An unsigned release APK needs an Android app signature before installation.

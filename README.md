# TINEAR

TINEAR는 차량에서 사용하기 위해 만든 Android 로컬 음악 플레이어입니다. 기기의 내부 저장소나 연결된 USB 저장소에서 FLAC과 DSF 파일을 찾아 재생합니다. 폴더 탐색, 재생 대기열, 앨범 아트, 홈 화면 위젯을 지원합니다. 앱은 계정 로그인 없이 사용할 수 있습니다.

화면과 재생 서비스는 [Kotlin과 Jetpack Compose](android-app/)로 구성되어 있습니다. [Rust 재생 엔진](rust-core/)은 JNI로 연결되며 FLAC 및 DSF 처리와 Oboe를 통한 오디오 출력을 담당합니다.

## 빌드 준비

- Linux와 Bash. [빌드 스크립트](build.sh)는 Arch Linux 및 Omarchy 환경을 기준으로 작성되어 있습니다.
- JDK 17 및 Gradle. 이 저장소에는 Gradle Wrapper가 없으므로 Android Gradle Plugin 8.9.1과 호환되는 Gradle을 준비하세요.
- Android SDK Platform 36 및 Android NDK. 기기에 직접 설치하려면 SDK Platform-Tools의 `adb`도 필요합니다.
- Rustup과 Cargo. [툴체인 설정](rust-toolchain.toml)은 Rust 1.100.1을 지정합니다. 스크립트가 Android 대상과 필요한 경우 `cargo-ndk`를 설치합니다.

APK는 Android 8.0(API 26) 이상에서 실행되며, ARM64(`arm64-v8a`)와 32비트 ARM(`armeabi-v7a`)을 지원합니다.

## APK 빌드 및 설치

저장소를 복제한 뒤 프로젝트 루트에서 실행합니다. SDK가 다른 위치에 설치돼 있다면 `ANDROID_HOME` 경로를 실제 설치 위치로 바꾸세요.

```bash
git clone https://github.com/imleesg/tinear.git
cd tinear
export ANDROID_HOME="$HOME/Android/Sdk"
./build.sh
```

스크립트는 Rust 네이티브 라이브러리를 빌드해 `android-app/src/main/jniLibs/`에 넣은 뒤 Gradle로 APK를 만듭니다. SDK 아래에 NDK가 여러 버전 설치된 경우 스크립트가 가장 높은 버전을 선택합니다. 특정 NDK나 Gradle을 쓰려면 각각 `ANDROID_NDK_HOME`과 `GRADLE`에 설치 디렉터리와 실행 파일 경로를 지정하세요.

| 명령 | 결과 |
| --- | --- |
| `./build.sh` | 디버그 APK를 `dist/car-flac-tui.apk`에 생성 |
| `./build.sh install` | 디버그 APK를 빌드하고 `adb`로 연결된 기기에 설치 |
| `./build.sh release` | 서명되지 않은 APK를 `dist/TINEAR-1.12-release-unsigned.apk`에 생성 |

기기에 직접 설치하려면 USB 디버깅을 켜고 `adb devices`로 연결을 확인하세요. 앱을 처음 열 때 저장소 접근 권한을 허용하면 음악 폴더를 탐색할 수 있습니다. 서명되지 않은 릴리스 APK는 설치 전에 Android 앱 서명이 필요합니다.

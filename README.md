# TINEAR

TINEAR는 차량에서 사용하기 위해 만든 Android 로컬 음악 플레이어입니다. 기기의 내부 저장소나 연결된 USB 저장소에서 FLAC과 DSF 파일을 찾아 재생합니다. 폴더 탐색, 재생 대기열, 앨범 아트, 홈 화면 위젯을 지원합니다. 앱은 계정 로그인 없이 사용할 수 있습니다.

화면과 재생 서비스는 [Kotlin과 Jetpack Compose](android-app/)로 구성되어 있습니다. [Rust 재생 엔진](rust-core/)은 JNI로 연결되며 FLAC 및 DSF 처리와 Oboe를 통한 오디오 출력을 담당합니다.

## 개발 목적

**차량 DSP가 음량과 음색을 조정하고, TINEAR는 올인원에서 음원을 재생해 그 신호를 DSP로 전달합니다.** 차량에 이미 설치된 DSP의 EQ, 크로스오버, 시간 보정 기능을 활용할 수 있도록, TINEAR는 앱 자체의 증폭, EQ, 음량 정규화, 리미터를 적용하지 않는 재생 경로를 지향합니다. 다른 앱이 잠시 오디오 우선권을 요청하면 음량을 낮추는 대신 재생을 일시정지합니다.

- **FLAC**은 PCM으로 무손실 디코딩하고 원본 샘플레이트를 Android 출력 스트림에 요청합니다. 앱 내부에서는 PCM을 부동소수점 형식으로 표현하고 스테레오 스트림으로 전달합니다.
- **DSF**는 현재 PCM으로 변환해 출력합니다. Android의 공유 오디오 경로, 올인원의 믹서와 연결 방식에 따라 샘플레이트 변환이나 음량 처리가 추가될 수 있습니다. 차량 DSP 입력까지의 비트 퍼펙트 출력은 기기별 확인이 필요합니다.

## 올인원 설치 및 업데이트

[서명된 APK 다운로드](https://github.com/imleesg/tinear-public/releases/download/v1.13/TINEAR-1.13-signed.apk) · [차량용 업데이트 릴리스](https://github.com/imleesg/tinear-public/releases/tag/v1.13)

아래 설치 절차는 기존 1.13 배포본용입니다. 위의 DSP 출력 정책은 현재 소스에 반영되어 있습니다.

1. 위 링크에서 `TINEAR-1.13-signed.apk`를 다운로드합니다.
2. APK를 USB 메모리 등으로 올인원에 옮기고, 올인원의 파일 관리자에서 APK를 엽니다.
3. Android가 설치 권한을 요청하면 APK를 연 파일 관리자에 **알 수 없는 앱 설치**를 허용합니다.
4. **업데이트**를 선택합니다. 기존 TINEAR 1.12 배포본과 동일한 인증서로 서명되어 있어 기존 앱을 삭제하지 않고 덮어 설치할 수 있습니다.

USB 디버깅을 사용하는 경우, APK가 있는 폴더에서 `adb devices`로 올인원 연결을 확인한 뒤 아래 명령을 실행합니다.

```bash
adb install -r TINEAR-1.13-signed.apk
```

설치 시 서명이 다르다는 메시지가 나오면, 올인원에 설치된 버전의 배포 출처와 서명을 먼저 확인하세요. Android는 서명이 다른 APK를 기존 앱 위에 설치할 수 없습니다.

## 빌드 준비

- Linux와 Bash. [빌드 스크립트](build.sh)는 Arch Linux 및 Omarchy 환경을 기준으로 작성되어 있습니다.
- JDK 17 및 Gradle. 이 저장소에는 Gradle Wrapper가 없으므로 Android Gradle Plugin 8.9.1과 호환되는 Gradle을 준비하세요.
- Android SDK Platform 36 및 Android NDK. 기기에 직접 설치하려면 SDK Platform-Tools의 `adb`도 필요합니다.
- Rustup과 Cargo. [툴체인 설정](rust-toolchain.toml)은 Rust 1.100.1을 지정합니다. 스크립트가 Android 대상과 필요한 경우 `cargo-ndk`를 설치합니다.

APK는 Android 8.0(API 26) 이상에서 실행되며, ARM64(`arm64-v8a`)와 32비트 ARM(`armeabi-v7a`)을 지원합니다.

## APK 빌드 및 설치

저장소를 복제한 뒤 프로젝트 루트에서 실행합니다. SDK가 다른 위치에 설치돼 있다면 `ANDROID_HOME` 경로를 실제 설치 위치로 바꾸세요.

```bash
git clone https://github.com/imleesg/tinear-public.git
cd tinear-public
export ANDROID_HOME="$HOME/Android/Sdk"
./build.sh
```

스크립트는 Rust 네이티브 라이브러리를 빌드해 `android-app/src/main/jniLibs/`에 넣은 뒤 Gradle로 APK를 만듭니다. SDK 아래에 NDK가 여러 버전 설치된 경우 스크립트가 가장 높은 버전을 선택합니다. 특정 NDK나 Gradle을 쓰려면 각각 `ANDROID_NDK_HOME`과 `GRADLE`에 설치 디렉터리와 실행 파일 경로를 지정하세요.

| 명령 | 결과 |
| --- | --- |
| `./build.sh` | 디버그 APK를 `dist/car-flac-tui.apk`에 생성 |
| `./build.sh install` | 디버그 APK를 빌드하고 `adb`로 연결된 기기에 설치 |
| `./build.sh release` | 서명되지 않은 APK를 `dist/TINEAR-1.13-release-unsigned.apk`에 생성 |

기기에 직접 설치하려면 USB 디버깅을 켜고 `adb devices`로 연결을 확인하세요. 앱을 처음 열 때 저장소 접근 권한을 허용하면 음악 폴더를 탐색할 수 있습니다. 서명되지 않은 릴리스 APK는 설치 전에 Android 앱 서명이 필요합니다.

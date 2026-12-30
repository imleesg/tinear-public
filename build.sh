#!/usr/bin/env bash
# CAR FLAC TUI 다시 빌드 (Omarchy / Arch)
# 프로젝트 최상위 폴더에 두고 실행
#   ./build.sh            APK 빌드
#   ./build.sh install    디버그 빌드 후 adb 설치
#   ./build.sh release       최적화 Release APK (unsigned) 빌드
#   ./build.sh release-local Android 기존 키 + 로컬 PGP 서명
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"

die() { echo "오류: $*" >&2; exit 1; }
need() { command -v "$1" >/dev/null 2>&1 || die "$1 없음. $2"; }

need cargo  "rustup을 설치하세요."
need rustup "rustup을 설치하세요."
need java   "sudo pacman -S jdk17-openjdk"

# Android SDK 찾기
if [[ -z "${ANDROID_HOME:-}" ]]; then
  lp=$(find . -maxdepth 3 -name local.properties -print -quit)
  [[ -n "$lp" ]] && ANDROID_HOME=$(sed -n 's/^sdk\.dir=//p' "$lp")
  for d in "$HOME/Android/Sdk" "$HOME/Android/sdk" /opt/android-sdk; do
    [[ -z "${ANDROID_HOME:-}" && -d "$d" ]] && ANDROID_HOME=$d
  done
fi
[[ -d "${ANDROID_HOME:-}" ]] || die "Android SDK를 못 찾음. ANDROID_HOME=/경로 ./build.sh"
export ANDROID_HOME

# NDK 찾기 (가장 최신 버전)
if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  ANDROID_NDK_HOME=$(find "$ANDROID_HOME/ndk" -maxdepth 1 -mindepth 1 -type d 2>/dev/null | sort -V | tail -n1 || true)
  [[ -z "$ANDROID_NDK_HOME" && -d /opt/android-ndk ]] && ANDROID_NDK_HOME=/opt/android-ndk
fi
[[ -d "${ANDROID_NDK_HOME:-}" ]] || die "NDK를 못 찾음. ANDROID_NDK_HOME=/경로 ./build.sh"
export ANDROID_NDK_HOME

# Rust 프로젝트, Gradle, 앱 모듈 위치 찾기
skip=( -not -path '*/target/*' -not -path '*/build/*' )
cargo_toml=$(grep -rlE 'name *= *"car[_-]flac[_-]core"' --include=Cargo.toml --exclude-dir=target . | head -n1 || true)
[[ -n "$cargo_toml" ]] || die "car_flac_core의 Cargo.toml을 못 찾음"
# Gradle: gradlew가 있으면 사용, 없으면 시스템 gradle 또는 캐시에 받아둔 것 사용
gradlew=$(find . -maxdepth 4 -name gradlew "${skip[@]}" -print -quit)
if [[ -n "$gradlew" ]]; then
  gradle_dir=$(dirname "$gradlew")
  gradle_cmd=(bash ./gradlew)
else
  settings=$(find . -maxdepth 4 -name 'settings.gradle*' "${skip[@]}" -print -quit)
  [[ -n "$settings" ]] || settings=$(find . -maxdepth 4 -name 'build.gradle*' "${skip[@]}" -print -quit)
  [[ -n "$settings" ]] || die "Gradle 설정 파일을 못 찾음"
  gradle_dir=$(dirname "$settings")
  gradle_bin=${GRADLE:-$(command -v gradle || true)}
  [[ -n "$gradle_bin" ]] || gradle_bin=$(find "$HOME/.gradle/wrapper/dists" -type f -path '*/bin/gradle' 2>/dev/null | sort -V | tail -n1 || true)
  [[ -n "$gradle_bin" ]] || die "gradle을 못 찾음. GRADLE=/경로/bin/gradle ./build.sh"
  gradle_cmd=("$gradle_bin")
fi
manifest=$(find . -path '*/src/main/AndroidManifest.xml' "${skip[@]}" -print -quit)
[[ -n "$manifest" ]] || die "AndroidManifest.xml을 못 찾음"

rust_dir=$(dirname "$cargo_toml")
jni_dir=${JNI_DIR:-$(realpath "$(dirname "$manifest")/jniLibs")}

echo "SDK: $ANDROID_HOME"
echo "NDK: $ANDROID_NDK_HOME"
echo "Rust: $rust_dir  ->  $jni_dir"

rustup target add aarch64-linux-android armv7-linux-androideabi
cargo ndk --version >/dev/null 2>&1 || cargo install cargo-ndk --version 4.1.2 --locked

echo "== Rust 라이브러리 빌드"
(cd "$rust_dir" && cargo ndk -t arm64-v8a -t armeabi-v7a --platform 26 \
  -o "$jni_dir" build --release --locked)

# 제거된 심볼은 디버그/정적 심볼뿐이며 JNI 동적 심볼은 유지합니다.
for strip_bin in "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/*/bin/llvm-strip; do
  if [[ -x "$strip_bin" ]]; then
    "$strip_bin" --strip-unneeded "$jni_dir/arm64-v8a/libcar_flac_core.so" "$jni_dir/armeabi-v7a/libcar_flac_core.so"
    break
  fi
done

echo "== APK 빌드"
if [[ "${1:-}" == "release-local" ]]; then
  (cd "$gradle_dir" && "${gradle_cmd[@]}" :android-app:assembleRelease -PlocalTestSigning=true)
  apk="$gradle_dir/android-app/build/outputs/apk/release/android-app-release.apk"
  output=dist/TINEAR-1.13-release.apk
elif [[ "${1:-}" == "release" ]]; then
  (cd "$gradle_dir" && "${gradle_cmd[@]}" :android-app:assembleRelease)
  apk="$gradle_dir/android-app/build/outputs/apk/release/android-app-release-unsigned.apk"
  output=dist/TINEAR-1.13-release-unsigned.apk
else
  (cd "$gradle_dir" && "${gradle_cmd[@]}" assembleDebug)
  apk=$(find "$gradle_dir" -path '*/outputs/apk/debug/*.apk' -print -quit)
  output=dist/car-flac-tui.apk
fi
[[ -f "$apk" ]] || die "APK를 못 찾음"
mkdir -p dist
if [[ "${1:-}" == "release-local" ]]; then
  need gpg "GnuPG 개인키를 준비하세요."
  if [[ -t 0 ]]; then export GPG_TTY="$(tty)"; fi
  pgp_args=()
  [[ -z "${TINEAR_PGP_KEY:-}" ]] || pgp_args+=(--local-user "$TINEAR_PGP_KEY")
  signature=$(mktemp "$output.asc.XXXXXX")
  if gpg --yes "${pgp_args[@]}" --armor --detach-sign --output "$signature" "$apk" && gpg --verify "$signature" "$apk"; then
    cp "$apk" "$output"
    mv "$signature" "$output.asc"
    echo "PGP 검증 완료: $output.asc"
  else
    rm -f "$signature"
    die "PGP 서명 실패. 이전에 서명한 배포 파일은 변경되지 않았습니다."
  fi
else
  cp "$apk" "$output"
fi
echo "완료: $(realpath "$output")"

if [[ "${1:-}" == "install" ]]; then
  need adb "sudo pacman -S android-tools"
  adb install -r dist/car-flac-tui.apk
fi

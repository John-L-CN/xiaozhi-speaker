#!/usr/bin/env bash
# 一次性安装 Android 构建工具链（SDK/NDK/Rust targets/cargo-ndk/Gradle）
set -euo pipefail
export https_proxy=http://127.0.0.1:7890 http_proxy=http://127.0.0.1:7890
export PATH="$HOME/.cargo/bin:$PATH"
SDK=/home/AIcode/android-sdk
TOOLS=/home/AIcode/tools
mkdir -p "$SDK" "$TOOLS"
cd /tmp

echo "=== [1/5] cmdline-tools ==="
if [ ! -x "$SDK/cmdline-tools/latest/bin/sdkmanager" ]; then
  curl -fsSL -o cmdline.zip https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip
  rm -rf "$SDK/cmdline-tools-tmp"; mkdir -p "$SDK/cmdline-tools-tmp"
  unzip -q -o cmdline.zip -d "$SDK/cmdline-tools-tmp"
  mkdir -p "$SDK/cmdline-tools"
  rm -rf "$SDK/cmdline-tools/latest"
  mv "$SDK/cmdline-tools-tmp/cmdline-tools" "$SDK/cmdline-tools/latest"
fi

echo "=== [2/5] sdk packages ==="
export JAVA_HOME=$(dirname $(dirname $(readlink -f $(which java))))
yes | "$SDK/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$SDK" --licenses >/dev/null 2>&1 || true
"$SDK/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$SDK" \
  "platform-tools" "platforms;android-34" "build-tools;34.0.0" "ndk;27.2.12479018"

echo "=== [3/5] gradle ==="
if [ ! -x "$TOOLS/gradle-8.9/bin/gradle" ]; then
  curl -fsSL -o gradle.zip https://services.gradle.org/distributions/gradle-8.9-bin.zip
  unzip -q -o gradle.zip -d "$TOOLS"
fi

echo "=== [4/5] rust android targets ==="
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android i686-linux-android

echo "=== [5/5] cargo-ndk ==="
if ! command -v cargo-ndk >/dev/null; then
  curl -fsSL -o cargo-ndk.zip https://github.com/bbqsrc/cargo-ndk/releases/download/v3.5.4/cargo-ndk-linux.zip \
    && unzip -q -o cargo-ndk.zip -d "$TOOLS/cargo-ndk" \
    && cp "$TOOLS/cargo-ndk/cargo-ndk" "$HOME/.cargo/bin/cargo-ndk" \
    || cargo install cargo-ndk --locked
fi
echo "=== DONE ==="
"$SDK/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$SDK" --list_installed | tail -20

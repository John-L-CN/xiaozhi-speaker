#!/usr/bin/env bash
# 交叉编译 Rust 核心到 4 个 Android ABI，产物直接落到 jniLibs。
set -euo pipefail
export PATH="$HOME/.cargo/bin:$PATH"
export ANDROID_NDK_HOME=/home/AIcode/android-sdk/ndk/27.2.12479018
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT/rust/core"

if [ ! -d "$ANDROID_NDK_HOME" ]; then
  echo "找不到 NDK：$ANDROID_NDK_HOME" >&2
  exit 1
fi

cargo ndk \
  -t armeabi-v7a -t arm64-v8a -t x86 -t x86_64 \
  -o "$ROOT/android/app/src/main/jniLibs" \
  build --release

echo "--- 产物 ---"
find "$ROOT/android/app/src/main/jniLibs" -name "libxiaozhi_core.so" -printf "%p  %k KB\n"

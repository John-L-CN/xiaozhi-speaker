#!/usr/bin/env bash
# 交叉编译 Rust 核心到 4 个 Android ABI，产物直接落到 jniLibs。
set -euo pipefail
export PATH="$HOME/.cargo/bin:$PATH"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

if [ -z "${ANDROID_HOME:-}" ]; then
  for d in "$HOME/Android/Sdk" "$HOME/AppData/Local/Android/Sdk" "/home/AIcode/android-sdk"; do
    if [ -d "$d" ]; then export ANDROID_HOME="$d"; break; fi
  done
fi
if [ -z "${ANDROID_NDK_HOME:-}" ] && [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk" ]; then
  ANDROID_NDK_HOME="$(find "$ANDROID_HOME/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)"
  export ANDROID_NDK_HOME
fi
cd "$ROOT/rust/core"

if [ -z "${ANDROID_NDK_HOME:-}" ] || [ ! -d "$ANDROID_NDK_HOME" ]; then
  echo "找不到 NDK：请设置 ANDROID_NDK_HOME（当前=${ANDROID_NDK_HOME:-未设置}）" >&2
  exit 1
fi

cargo ndk \
  -t armeabi-v7a -t arm64-v8a -t x86 -t x86_64 \
  -o "$ROOT/android/app/src/main/jniLibs" \
  build --release

echo "--- 产物 ---"
find "$ROOT/android/app/src/main/jniLibs" -name "libtangbao_core.so" -printf "%p  %k KB\n"

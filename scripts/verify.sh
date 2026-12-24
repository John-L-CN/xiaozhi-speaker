#!/usr/bin/env bash
# 一键自检：Rust 单测 + 全 ABI 交叉编译 + Java 单测 + APK 构建 + R8/JNI 检查
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export PATH="$HOME/.cargo/bin:$PATH"
if [ -z "${ANDROID_HOME:-}" ]; then
  for d in "$HOME/Android/Sdk" "$HOME/AppData/Local/Android/Sdk" "/home/AIcode/android-sdk"; do
    if [ -d "$d" ]; then export ANDROID_HOME="$d"; break; fi
  done
fi
if [ -z "${JAVA_HOME:-}" ] && command -v java >/dev/null 2>&1; then
  export JAVA_HOME=$(dirname $(dirname $(readlink -f $(command -v java))))
fi
GRADLE_CMD="${GRADLE_CMD:-gradle}"
export PATH="$ANDROID_HOME/platform-tools:$PATH"
fail=0

echo "== 1/5 Rust 单元测试 =="
(cd "$ROOT/rust/core" && cargo test 2>&1 | tail -12) || fail=1

echo "== 2/5 Rust 交叉编译（32/64 位全 ABI）=="
bash "$ROOT/scripts/build-rust.sh" >/dev/null 2>&1 && echo "ok" || { echo "FAIL"; fail=1; }

echo "== 3/5 Gradle 单测与 APK 构建 =="
(cd "$ROOT/android" && "$GRADLE_CMD" --no-daemon :app:testDebugUnitTest :cookie-helper:testDebugUnitTest :app:assembleDebug :app:assembleRelease :cookie-helper:assembleDebug :cookie-helper:assembleRelease 2>&1 | tail -20) || fail=1

echo "== 4/5 多架构 Release APK 检查 =="
REL_DIR="$ROOT/android/app/build/outputs/apk/release"
for abi in armeabi-v7a arm64-v8a x86 x86_64 universal; do
  APK="$REL_DIR/app-${abi}-release.apk"
  if [ -f "$APK" ]; then
    so_cnt=$(unzip -l "$APK" | grep -c "lib/.*\.so$" || true)
    sz=$(ls -lh "$APK" | awk '{print $5}')
    echo "  $abi: ${sz} (.so x${so_cnt})"
  else
    echo "  缺失 APK: $APK"; fail=1
  fi
done

echo "== 5/5 R8 保留规则检查 =="
CHECK_APK="$REL_DIR/app-armeabi-v7a-release.apk"
if [ -f "$CHECK_APK" ]; then
  BUILD_TOOLS="$(find "$ANDROID_HOME/build-tools" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort -V | tail -1)"
  AAPT2="$(find "$BUILD_TOOLS" -maxdepth 1 -iname 'aapt2*' | head -1)"
  DEXDUMP="$(find "$BUILD_TOOLS" -maxdepth 1 -iname 'dexdump*' | head -1)"
  "$AAPT2" dump badging "$CHECK_APK" | head -3
  unzip -p "$CHECK_APK" classes.dex > /tmp/v.dex
  "$DEXDUMP" /tmp/v.dex > /tmp/v.dump 2>/dev/null || true
  if grep -q "Lcom/tangbao/speaker/core/CoreBridge;" /tmp/v.dump \
    && grep -q "Lcom/k2fsa/sherpa/onnx/KeywordSpotter;" /tmp/v.dump; then
    echo "JNI 与 KWS 类未被混淆: ok"
  else
    echo "R8 类检查失败"; fail=1
  fi
fi

echo
[ $fail -eq 0 ] && echo "全部通过 ✅" || echo "有失败项 ❌"
exit $fail

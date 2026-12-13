#!/usr/bin/env bash
# 一键自检：Rust 单测 + 端到端流水线 + APK 构建 + 产物检查
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export PATH="$HOME/.cargo/bin:$PATH"
export ANDROID_HOME=/home/AIcode/android-sdk
export JAVA_HOME=$(dirname $(dirname $(readlink -f $(which java))))
export PATH="$ANDROID_HOME/platform-tools:/home/AIcode/tools/gradle-8.9/bin:$PATH"
fail=0

echo "== 1/4 Rust 单元测试 =="
(cd "$ROOT/rust/core" && cargo test 2>&1 | tail -12) || fail=1

echo "== 2/4 Rust 交叉编译 =="
bash "$ROOT/scripts/build-rust.sh" >/dev/null 2>&1 && echo "ok" || { echo "FAIL"; fail=1; }

echo "== 3/4 APK 构建 =="
(cd "$ROOT/android" && gradle --no-daemon :app:assembleDebug :app:assembleRelease 2>&1 | grep -E "BUILD|error:") || fail=1

echo "== 4/4 APK 产物检查 =="
# 现在按 ABI 拆包了：取 arm64 那个做产物检查（arm 主力机型）
APK="$(ls -1 "$ROOT"/android/app/build/outputs/apk/release/app-arm64-v8a-release.apk \
  "$ROOT"/android/app/build/outputs/apk/release/app-*-release.apk 2>/dev/null | head -1)"
if [ -f "$APK" ]; then
  "$ANDROID_HOME/build-tools/34.0.0/aapt2" dump badging "$APK" | head -3
  unzip -l "$APK" | grep -c "lib/.*/libxiaozhi_core.so" | xargs -I{} echo "打包 .so 数量: {}"
  unzip -p "$APK" classes.dex > /tmp/v.dex
  "$ANDROID_HOME/build-tools/34.0.0/dexdump" /tmp/v.dex > /tmp/v.dump 2>/dev/null || true
  if grep -q "Lcom/xiaozhi/speaker/core/CoreBridge;" /tmp/v.dump; then
    echo "JNI 类未被混淆: ok"
  else
    echo "JNI 类检查失败"; fail=1
  fi
else
  echo "APK 不存在"; fail=1
fi

echo
[ $fail -eq 0 ] && echo "全部通过 ✅" || echo "有失败项 ❌"
exit $fail

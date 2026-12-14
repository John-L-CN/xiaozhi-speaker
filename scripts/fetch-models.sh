#!/usr/bin/env bash
# 拉取端侧唤醒词模型到 APK 资源目录（构建期一次，产物自带模型，装机后不用联网下载）。
#
#   models/kws/  sherpa-onnx KWS（唤醒词检测，3.3M zipformer，~5.5 MB）
#
# 幂等：目标文件已存在且大小正确就跳过；可用 --force 强制重下。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ASSETS="$ROOT/android/app/src/main/assets/models"
KWS_DIR="$ASSETS/kws"
TMP="${TMPDIR:-/tmp}/xz-models"
FORCE=0
[ "${1:-}" = "--force" ] && FORCE=1

# 代理：优先环境变量，其次本机 Xray
if [ -z "${https_proxy:-}" ] && [ -z "${HTTPS_PROXY:-}" ]; then
  if (command -v curl >/dev/null && curl -s -m 2 -x http://127.0.0.1:7890 -o /dev/null https://github.com 2>/dev/null); then
    export https_proxy=http://127.0.0.1:7890 http_proxy=http://127.0.0.1:7890
  fi
fi

mkdir -p "$KWS_DIR" "$TMP"

need() { # need <file> <bytes> ; 0 = 需要下载
  local f="$1" want="$2"
  [ "$FORCE" = "1" ] && return 0
  [ -f "$f" ] || return 0
  local got
  got=$(stat -c %s "$f" 2>/dev/null || echo 0)
  [ "$got" = "$want" ] && return 1 || return 0
}

dl() { # dl <url> <out>
  local url="$1" out="$2"
  echo "  下载 $(basename "$out") …"
  curl -fL --retry 3 --retry-delay 2 -m 900 -o "$out.part" "$url"
  mv "$out.part" "$out"
}

echo "== 端侧唤醒词模型 =="

# ---- KWS（唤醒词，免录制）----
KWS_ARCHIVE="sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01"
if need "$KWS_DIR/encoder.int8.onnx" 4777666 || need "$KWS_DIR/decoder.onnx" 675349 \
   || need "$KWS_DIR/joiner.int8.onnx" 65242 || need "$KWS_DIR/tokens.txt" 1627; then
  if [ ! -f "$TMP/$KWS_ARCHIVE.tar.bz2" ] || [ "$FORCE" = "1" ]; then
    dl "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/$KWS_ARCHIVE.tar.bz2" \
       "$TMP/$KWS_ARCHIVE.tar.bz2"
  fi
  rm -rf "$TMP/kws" && mkdir -p "$TMP/kws"
  tar -xjf "$TMP/$KWS_ARCHIVE.tar.bz2" -C "$TMP/kws" \
      "$KWS_ARCHIVE/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx" \
      "$KWS_ARCHIVE/decoder-epoch-12-avg-2-chunk-16-left-64.onnx" \
      "$KWS_ARCHIVE/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx" \
      "$KWS_ARCHIVE/tokens.txt"
  cp "$TMP/kws/$KWS_ARCHIVE/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx" "$KWS_DIR/encoder.int8.onnx"
  cp "$TMP/kws/$KWS_ARCHIVE/decoder-epoch-12-avg-2-chunk-16-left-64.onnx"      "$KWS_DIR/decoder.onnx"
  cp "$TMP/kws/$KWS_ARCHIVE/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx"  "$KWS_DIR/joiner.int8.onnx"
  cp "$TMP/kws/$KWS_ARCHIVE/tokens.txt"                                        "$KWS_DIR/tokens.txt"
else
  echo "  kws 已就绪"
fi

echo "--- 结果 ---"
du -sh "$KWS_DIR" 2>/dev/null || true
ls -l "$KWS_DIR"

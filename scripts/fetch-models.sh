#!/usr/bin/env bash
# 拉取端侧模型到 APK 资源目录（构建期一次，产物自带模型，装机后不用联网下载）。
#
#   models/kws/  sherpa-onnx KWS（唤醒词检测，3.3M zipformer，~5.5 MB）
#   models/asr/  sherpa-onnx 离线识别（zipformer-wenetspeech-small，~43 MB）
#
# 幂等：目标文件已存在且大小正确就跳过；可用 --force 强制重下。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ASSETS="$ROOT/android/app/src/main/assets/models"
KWS_DIR="$ASSETS/kws"
ASR_DIR="$ASSETS/asr"
TMP="${TMPDIR:-/tmp}/xz-models"
FORCE=0
[ "${1:-}" = "--force" ] && FORCE=1

# 代理：优先环境变量，其次本机 Xray
if [ -z "${https_proxy:-}" ] && [ -z "${HTTPS_PROXY:-}" ]; then
  if (command -v curl >/dev/null && curl -s -m 2 -x http://127.0.0.1:7890 -o /dev/null https://github.com 2>/dev/null); then
    export https_proxy=http://127.0.0.1:7890 http_proxy=http://127.0.0.1:7890
  fi
fi

mkdir -p "$KWS_DIR" "$ASR_DIR" "$TMP"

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

echo "== 端侧模型 =="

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

# ---- ASR（离线识别整句话）----
ASR_REPO="k2-fsa/icefall-asr-zipformer-wenetspeech-small"
if need "$ASR_DIR/encoder.int8.onnx" 27698322 || need "$ASR_DIR/decoder.onnx" 12408860 \
   || need "$ASR_DIR/joiner.int8.onnx" 2858478 || need "$ASR_DIR/tokens.txt" 48697; then
  get_asr() { # get_asr <remote-path> <local-name> <bytes>
    local remote="$1" name="$2" want="$3" url base
    if ! need "$ASR_DIR/$name" "$want"; then return 0; fi
    for base in "https://huggingface.co" "https://hf-mirror.com"; do
      url="$base/$ASR_REPO/resolve/main/$remote"
      if dl "$url" "$ASR_DIR/$name"; then
        local got; got=$(stat -c %s "$ASR_DIR/$name")
        [ "$got" = "$want" ] && return 0
        echo "  大小不符（$got != $want），换镜像重试"
        rm -f "$ASR_DIR/$name"
      fi
    done
    echo "下载失败：$name" >&2
    return 1
  }
  get_asr "exp/encoder-epoch-12-avg-2.int8.onnx"  encoder.int8.onnx 27698322
  get_asr "exp/decoder-epoch-12-avg-2.onnx"       decoder.onnx      12408860
  get_asr "exp/joiner-epoch-12-avg-2.int8.onnx"   joiner.int8.onnx  2858478
  get_asr "data/lang_char/tokens.txt"             tokens.txt        48697
else
  echo "  asr 已就绪"
fi

echo "--- 结果 ---"
du -sh "$KWS_DIR" "$ASR_DIR" 2>/dev/null || true
ls -l "$KWS_DIR" "$ASR_DIR"

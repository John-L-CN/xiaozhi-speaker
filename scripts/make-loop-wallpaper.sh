#!/usr/bin/env bash
# 把任意 >=5 秒视频的前 5 秒做成 10 秒无缝往返循环壁纸：
#   0-5s 正放 + 5-0s 倒放，去音轨，H.264/yuv420p，CRF 高保真编码，faststart。
# 用法：scripts/make-loop-wallpaper.sh INPUT [OUTPUT] [CRF，默认 18]
set -euo pipefail

if [ $# -lt 1 ]; then
  echo "用法: $0 INPUT [OUTPUT] [CRF]" >&2
  exit 2
fi
IN="$1"
OUT="${2:-${IN%.*}-loop10.mp4}"
CRF="${3:-18}"

if [ ! -f "$IN" ]; then
  echo "找不到输入视频: $IN" >&2
  exit 2
fi
if ! command -v ffmpeg >/dev/null 2>&1 || ! command -v ffprobe >/dev/null 2>&1; then
  echo "需要 ffmpeg / ffprobe" >&2
  exit 2
fi

dur=$(ffprobe -v error -show_entries format=duration -of default=nw=1:nk=1 "$IN" | head -1)
awk -v d="$dur" 'BEGIN { if (d + 0 < 5) exit 1 }' || {
  echo "输入视频时长不足 5 秒: ${dur}s" >&2
  exit 2
}

echo "[1/2] 处理: $IN (${dur}s) -> $OUT"
ffmpeg -hide_banner -loglevel warning -y -i "$IN" \
  -filter_complex "[0:v]trim=start=0:end=5,setpts=PTS-STARTPTS,split=2[fwd][rev];[rev]reverse,setpts=PTS-STARTPTS[revr];[fwd][revr]concat=n=2:v=1:a=0,format=yuv420p[v]" \
  -map "[v]" -an -sn -dn -map_metadata -1 -map_chapters -1 \
  -c:v libx264 -preset veryslow -crf "$CRF" -profile:v high -level 4.1 -pix_fmt yuv420p \
  -movflags +faststart -threads 0 "$OUT"

echo "[2/2] 校验结果"
ffprobe -v error -select_streams v:0 \
  -show_entries stream=codec_name,profile,width,height,pix_fmt,r_frame_rate:format=duration,size,bit_rate \
  -of default=nw=1 "$OUT"
ffprobe -v error -show_entries stream=codec_type -of csv=p=0 "$OUT" | grep -qx video || {
  echo "输出校验失败：没有视频流" >&2
  exit 1
}
if ffprobe -v error -show_entries stream=codec_type -of csv=p=0 "$OUT" | grep -qx audio; then
  echo "输出校验失败：仍包含音轨" >&2
  exit 1
fi
echo "完成: $OUT"

#!/usr/bin/env bash
# 把任意 >=5 秒视频的前 5 秒做成 10 秒无缝往返循环壁纸：
#   0-5s 正放 + 5-0s 倒放，去音轨，H.264 High / yuv420p，CRF 18 高保真，faststart。
# 默认输出 720p 档（最长 1280×720，保持不变；更大输入等比缩到 720p），
# 24/30fps 沿用输入帧率，不降帧；需要 1080p 可传 MAX_WIDTH=1920。
# 用法：scripts/make-loop-wallpaper.sh INPUT [OUTPUT] [CRF，默认 18] [MAX_WIDTH，默认 1280]
set -euo pipefail

if [ $# -lt 1 ]; then
  echo "用法: $0 INPUT [OUTPUT] [CRF] [MAX_WIDTH]" >&2
  exit 2
fi
IN="$1"
OUT="${2:-${IN%.*}-loop10.mp4}"
CRF="${3:-18}"
MAX_W="${4:-1280}"
MAX_H=$(( (MAX_W * 9 / 16) / 2 * 2 ))

awk -v c="$CRF" 'BEGIN { exit !(c + 0 > 0 && c + 0 <= 51) }' || {
  echo "CRF 需为 1..51: ${CRF}" >&2
  exit 2
}
awk -v w="$MAX_W" 'BEGIN { exit !(w + 0 >= 160 && w + 0 <= 1920) }' || {
  echo "MAX_WIDTH 需为 160..1920（High@4.1 上限）: ${MAX_W}" >&2
  exit 2
}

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
  -filter_complex "[0:v]scale=w='min(${MAX_W},iw)':h='min(${MAX_H},ih)':force_original_aspect_ratio=decrease:force_divisible_by=2:flags=lanczos,trim=start=0:end=5,setpts=PTS-STARTPTS,split=2[fwd][rev];[rev]reverse,setpts=PTS-STARTPTS[revr];[fwd][revr]concat=n=2:v=1:a=0,format=yuv420p[v]" \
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
codec=$(ffprobe -v error -select_streams v:0 -show_entries stream=codec_name -of default=nw=1:nk=1 "$OUT" | head -1)
pix=$(ffprobe -v error -select_streams v:0 -show_entries stream=pix_fmt -of default=nw=1:nk=1 "$OUT" | head -1)
if [ "$codec" != "h264" ] || [ "$pix" != "yuv420p" ]; then
  echo "输出校验失败：编码需为 h264/yuv420p，实际 ${codec}/${pix}" >&2
  exit 1
fi
out_w=$(ffprobe -v error -select_streams v:0 -show_entries stream=width -of default=nw=1:nk=1 "$OUT" | head -1)
out_h=$(ffprobe -v error -select_streams v:0 -show_entries stream=height -of default=nw=1:nk=1 "$OUT" | head -1)
if [ "$out_w" -gt "$MAX_W" ] || [ "$out_h" -gt "$MAX_H" ]; then
  echo "输出校验失败：尺寸 ${out_w}x${out_h} 超过上限 ${MAX_W}x${MAX_H}" >&2
  exit 1
fi
echo "完成: $OUT"

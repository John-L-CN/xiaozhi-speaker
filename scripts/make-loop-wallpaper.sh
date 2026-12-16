#!/usr/bin/env bash
# 把任意 >=5 秒视频的前 5 秒做成 10 秒无缝往返循环壁纸：
#   0-5s 正放 + 5-0s 倒放，去音轨，H.264 Constrained Baseline / yuv420p，faststart。
# 默认按「省电解码」输出（最长边 960x540、单参考帧、无 B 帧、无 CABAC）：
# 壁纸常驻在主页，播放音乐时还要同时解码音频，720p High 多参考帧的软件解码
# 在旧机上会把 CPU 吃满导致画面卡顿；540p Baseline 的解码量约为原来的一半，
# 画面本身有暗化遮罩覆盖，观感几乎一致。
# 用法：scripts/make-loop-wallpaper.sh INPUT [OUTPUT] [CRF，默认 23] [MAX_WIDTH，默认 960]
set -euo pipefail

if [ $# -lt 1 ]; then
  echo "用法: $0 INPUT [OUTPUT] [CRF] [MAX_WIDTH]" >&2
  exit 2
fi
IN="$1"
OUT="${2:-${IN%.*}-loop10.mp4}"
CRF="${3:-23}"
MAX_W="${4:-960}"
MAX_H=$(( (MAX_W * 9 / 16) / 2 * 2 ))

awk -v c="$CRF" 'BEGIN { exit !(c + 0 > 0 && c + 0 <= 51) }' || {
  echo "CRF 需为 1..51: ${CRF}" >&2
  exit 2
}
awk -v w="$MAX_W" 'BEGIN { exit !(w + 0 >= 160 && w + 0 <= 1280) }' || {
  echo "MAX_WIDTH 需为 160..1280（Baseline level 3.1 上限）: ${MAX_W}" >&2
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
  -c:v libx264 -preset veryslow -crf "$CRF" -profile:v baseline -level 3.1 \
  -x264-params "ref=1:bframes=0:weightp=0" -pix_fmt yuv420p \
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
profile=$(ffprobe -v error -select_streams v:0 -show_entries stream=profile -of default=nw=1:nk=1 "$OUT" | head -1)
case "$profile" in
  *Baseline*) ;;
  *)
    echo "输出校验失败：不是 Baseline（避免旧机回退到高负载解码）: ${profile}" >&2
    exit 1
    ;;
esac
out_w=$(ffprobe -v error -select_streams v:0 -show_entries stream=width -of default=nw=1:nk=1 "$OUT" | head -1)
out_h=$(ffprobe -v error -select_streams v:0 -show_entries stream=height -of default=nw=1:nk=1 "$OUT" | head -1)
if [ "$out_w" -gt "$MAX_W" ] || [ "$out_h" -gt "$MAX_H" ]; then
  echo "输出校验失败：尺寸 ${out_w}x${out_h} 超过上限 ${MAX_W}x${MAX_H}" >&2
  exit 1
fi
echo "完成: $OUT"

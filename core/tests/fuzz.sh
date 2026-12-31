#!/usr/bin/env bash
# Decode damaged files under address, undefined-behaviour and thread checkers. Usage: fuzz.sh [seeds]
set -euo pipefail
here=$(cd "$(dirname "$0")/.." && pwd); t=$(mktemp -d); trap 'rm -rf "$t"' EXIT
# Link exactly the parser used on-device; Rust's checked slices are exercised
# by its own malformed-input tests and the C++ sanitizer decoder matrix.
(cd "$here/.." && cargo build --release --locked --offline --manifest-path "$here/rust/Cargo.toml" --target-dir "$t/rust")
build() { g++ -DAIDX_NO_DAV1D -std=c++17 -g -O1 -fwrapv -Wno-psabi -Wno-tsan "$@" -I"$here/src" "$here"/src/*.cpp "$here/tests/aidx_cli.cpp" "$t/rust/release/libaidx_bitstream.a" -pthread; }
build -fsanitize=address,undefined -fno-sanitize-recover=undefined -o "$t/asan"
build -fsanitize=thread -o "$t/tsan"
clip() { ffmpeg -v error -y -f lavfi -i testsrc2=s=176x144:r=25:d=1.6 "${@:2}" "$t/$1"; }
clip a -vf noise=alls=8:allf=t -pix_fmt yuv420p -c:v libx264 -x264-params log=-1:bframes=3:ref=4:slices=2:keyint=15 -f h264
clip b -vf noise=alls=8:allf=t -pix_fmt yuv420p -c:v libx264 -x264-params log=-1:bframes=2:cabac=0:keyint=15:direct=temporal -f h264
clip d -vf noise=alls=8:allf=t -pix_fmt yuv420p -c:v libx264 -x264-params log=-1:bframes=3:ref=4:slices=2:keyint=15:interlaced=1:tff=1 -f h264
clip e -vf noise=alls=8:allf=t -pix_fmt yuv420p10le -c:v libx264 -x264-params log=-1:bframes=2:cabac=0:keyint=15:direct=temporal:interlaced=1:tff=1 -f h264
clip g -vf noise=alls=8:allf=t -pix_fmt yuv420p10le -c:v libx264 -x264-params log=-1:bframes=2:keyint=15:weightb=1 -f h264
python3 "$here/tests/fields.py" --write "$t/f" 3
clip c -pix_fmt yuvj422p -c:v mjpeg -f mjpeg
clip h -vf noise=alls=8:allf=t -pix_fmt yuv420p -c:v libx265 -x265-params log-level=none:bframes=3:keyint=15:amp=1:rect=1:slices=2 -f hevc
clip i -vf noise=alls=8:allf=t -pix_fmt yuv420p10le -c:v libx265 -x265-params log-level=none:bframes=2:keyint=15:tskip=1:weightb=1 -f hevc
clip v -vf noise=alls=8:allf=t -pix_fmt yuv420p -c:v libvpx-vp9 -deadline good -cpu-used 4 -b:v 300k -g 15 -f ivf
clip w -vf noise=alls=8:allf=t -pix_fmt yuv420p10le -c:v libvpx-vp9 -profile:v 2 -deadline good -cpu-used 4 -b:v 300k -g 15 -aq-mode 2 -f ivf
clip x -vf noise=alls=8:allf=t -pix_fmt yuv420p -c:v libaom-av1 -strict -2 -cpu-used 4 -crf 36 -g 15 -lag-in-frames 5 -aom-params enable-palette=1:tune-content=screen -f ivf
clip y -vf noise=alls=8:allf=t -pix_fmt yuv420p10le -c:v libaom-av1 -strict -2 -cpu-used 5 -crf 40 -g 15 -tiles 2x1 -aom-params film-grain-test=3:sb-size=64 -f ivf
n="-vf noise=alls=8:allf=t"
clip j $n -pix_fmt yuv422p10le -c:v libx264 -x264-params log=-1:bframes=2:keyint=15:interlaced=1 -f h264
clip k $n -pix_fmt yuv444p -c:v libx264 -x264-params log=-1:bframes=2:cabac=0:keyint=15 -f h264
clip l -pix_fmt yuv444p -c:v libx264 -qp 0 -x264-params log=-1:keyint=15 -f h264
clip m $n -pix_fmt yuv422p10le -c:v libx265 -x265-params log-level=none:bframes=2:keyint=15 -f hevc
clip o $n -pix_fmt yuv444p12le -c:v libx265 -x265-params log-level=none:bframes=2:keyint=15:tskip=1 -f hevc
clip z $n -pix_fmt yuv444p -c:v libaom-av1 -strict -2 -cpu-used 5 -crf 40 -g 15 -f ivf
clip p $n -pix_fmt yuv420p -c:v mpeg2video -flags +ilme+ildct -g 12 -bf 2 -q:v 4 -alternate_scan 1 -intra_vlc 1 -f mpeg2video
clip q $n -pix_fmt yuv420p -c:v mpeg1video -g 12 -bf 2 -q:v 5 -f mpeg1video
python3 "$here/tests/mpeg2.py" --write "$t/r" 5
clip s $n -pix_fmt yuv420p -c:v mpeg4 -flags +mv4+aic+qpel+ilme+ildct -g 12 -bf 2 -q:v 5 -ps 300 -f m4v
clip t $n -pix_fmt yuv420p -c:v mpeg4 -flags +mv4+aic -g 12 -q:v 5 -ps 300 -data_partitioning 1 -f m4v
clip u -vf rotate=0.02*n -pix_fmt yuv420p -c:v libxvid -g 12 -bf 2 -q:v 5 -gmc 1 -flags +mv4+qpel -mpeg_quant 1 -f m4v
fresh="h264:j h264:k h264:l hevc:m hevc:o av1:z mpeg2:p mpeg2:q mpeg2:r mpeg4:s mpeg4:t mpeg4:u"
for s in $(seq 1 "${1:-60}"); do
  for x in $fresh; do timeout 60 "$t/asan" "${x%:*}" "$t/${x#*:}" -t 2 -fuzz "$s" >"$t/log" 2>&1 || { echo "seed $s $x"; cat "$t/log"; exit 1; }; done
  for x in "h264 a" "h264 b" "h264 d" "h264 e" "h264 g" "h264 f" "mjpeg c" "hevc h" "hevc i" "vp9 v" "vp9 w" "av1 x" "av1 y"; do set -- $x; timeout 60 "$t/asan" "$1" "$t/$2" -t 2 -fuzz "$s" >"$t/log" 2>&1 || { echo "seed $s $x"; cat "$t/log"; exit 1; }; done
done
"$t/tsan" h264 "$t/a" -t 4
"$t/tsan" h264 "$t/a" -t 4 -vary 1
"$t/tsan" h264 "$t/b" -t 6
"$t/tsan" h264 "$t/b" -t 6 -vary 1
for s in 1 2 3 4 5 6; do "$t/tsan" h264 "$t/a" -t 6 -fuzz "$s"; "$t/tsan" h264 "$t/b" -t 6 -fuzz "$s"; done
for x in d e g f; do "$t/tsan" h264 "$t/$x" -t 6; for s in 1 2 3 4; do "$t/tsan" h264 "$t/$x" -t 6 -vary 1 -fuzz "$s"; done; done
for x in h i; do "$t/tsan" hevc "$t/$x" -t 6; for s in 1 2 3 4; do "$t/tsan" hevc "$t/$x" -t 6 -vary 1 -fuzz "$s"; done; done
for x in v w; do "$t/tsan" vp9 "$t/$x" -t 6; for s in 1 2 3; do "$t/tsan" vp9 "$t/$x" -t 6 -vary 1 -fuzz "$s"; done; done
for x in x y; do "$t/tsan" av1 "$t/$x" -t 6; for s in 1 2 3; do "$t/tsan" av1 "$t/$x" -t 6 -vary 1 -fuzz "$s"; done; done
for x in $fresh; do "$t/tsan" "${x%:*}" "$t/${x#*:}" -t 6; for s in 1 2; do "$t/tsan" "${x%:*}" "$t/${x#*:}" -t 6 -vary 1 -fuzz "$s"; done; done
echo "fuzz passed"

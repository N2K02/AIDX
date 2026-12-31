#!/usr/bin/env bash
# Installs ffmpeg. A mirror is sometimes so slow that this took 17 minutes; asking again helps.
set -u
for attempt in 1 2 3; do
  command -v ffmpeg >/dev/null && exit 0
  sudo timeout -k 10 60 apt-get update -qq
  sudo timeout -k 10 150 apt-get install -y -qq --no-install-recommends ffmpeg >/dev/null
  sudo dpkg --configure -a >/dev/null
done
command -v ffmpeg >/dev/null

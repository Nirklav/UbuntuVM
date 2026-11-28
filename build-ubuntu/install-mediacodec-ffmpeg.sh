#!/bin/sh
set -eu

prefix=${1:?Usage: install-mediacodec-ffmpeg.sh FFMPEG_PREFIX GUEST_ROOT}
root=${2:?Specify the guest filesystem root}
destination=$root/usr/lib/ubuntuvm-ffmpeg

test -r "$prefix/lib/libavcodec.so.60"
mkdir -p "$destination"
cp -a "$prefix"/lib/*.so.* "$destination/"
install -Dm644 "$prefix/share/doc/ubuntuvm-ffmpeg/COPYING.LGPLv2.1" \
    "$root/usr/share/doc/ubuntuvm-ffmpeg/COPYING.LGPLv2.1"

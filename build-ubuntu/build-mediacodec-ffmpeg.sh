#!/bin/sh
set -eu

script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
output=$(realpath -m "${1:?Usage: build-mediacodec-ffmpeg.sh OUTPUT_DIR}")
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"

version=6.1.5
curl -fsSL --retry 3 "https://ffmpeg.org/releases/ffmpeg-$version.tar.xz" -o source.tar.xz
printf '%s  source.tar.xz\n' 05fbe9db1f5452a3605bb1d9bf91da9d4bb08162891692e4f172b58c49109412 | sha256sum -c -
tar -xf source.tar.xz
cd "ffmpeg-$version"
patch -p1 < "$script_dir/mediacodec-ffmpeg.patch"
install -m644 "$script_dir/mediacodec-ffmpeg.inc.c" libavcodec/ubuntuvm_mediacodec.inc.c

set --
if [ "$(uname -m)" != aarch64 ]; then
    set -- --enable-cross-compile --arch=aarch64 --target-os=linux \
        --cross-prefix="${FFMPEG_CROSS_PREFIX:-aarch64-linux-gnu-}" \
        --cc="${CC:-${FFMPEG_CROSS_PREFIX:-aarch64-linux-gnu-}gcc}"
    if [ -n "${FFMPEG_SYSROOT:-}" ]; then
        target=$FFMPEG_SYSROOT/usr/aarch64-linux-gnu
        set -- "$@" --sysroot="$FFMPEG_SYSROOT" "--extra-cflags=-isystem $target/include" \
            "--extra-ldflags=-L$target/lib"
    fi
fi
./configure "$@" --prefix="$output" --enable-shared --disable-static \
    --disable-autodetect --disable-programs --disable-doc --disable-debug \
    --disable-avdevice --disable-avformat --disable-avfilter --disable-swscale --disable-postproc \
    --disable-encoders --disable-hwaccels --disable-muxers --disable-demuxers --disable-network
make -j"${JOBS:-8}" install-libs
if readelf --version-info "$output"/lib/*.so.* | grep -Eq 'Name: GLIBC_2\.(4[0-9]|[5-9][0-9])\b'; then
    echo 'Use Ubuntu 24.04 or set FFMPEG_SYSROOT to an Ubuntu 24.04 ARM64 cross sysroot.' >&2
    exit 1
fi
install -Dm644 COPYING.LGPLv2.1 "$output/share/doc/ubuntuvm-ffmpeg/COPYING.LGPLv2.1"

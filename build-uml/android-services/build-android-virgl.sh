#!/bin/sh
set -eu

script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
prefix=/opt/android-deps
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"

unpack() {
    curl -fsSL --retry 3 "$1" -o source.tar
    printf '%s  source.tar\n' "$2" | sha256sum -c -
    tar -xf source.tar
}

build() {
    source=$1
    shift
    meson setup "$source/build" "$source" --cross-file "$cross_file" \
        --prefix "$prefix" --libdir lib --buildtype release --default-library static \
        -Dprefer_static=true --wrap-mode=nodownload "$@"
    ninja -C "$source/build" -j "${JOBS:-8}" install
}

cross_file=${ANDROID_CROSS_FILE:-$script_dir/android-aarch64.ini}
unpack https://archive.ubuntu.com/ubuntu/pool/main/libe/libepoxy/libepoxy_1.5.10.orig.tar.gz \
    a7ced37f4102b745ac86d6a70a9da399cc139ff168ba6b8002b4d8d43c900c15
build libepoxy-1.5.10 -Dx11=false -Dglx=no -Degl=yes -Dtests=false

unpack https://archive.ubuntu.com/ubuntu/pool/main/v/virglrenderer/virglrenderer_1.3.0.orig.tar.bz2 \
    088040d130eaa0458a978fe7867fbfb1fcf1fdff52bf3b27a00658828bc4189f
# Mesa's Android platform logging/properties use private AOSP headers. Use its
# POSIX stderr/environment implementation in the app's NDK build.
sed -i '0,/^#if DETECT_OS_ANDROID$/s//#undef DETECT_OS_ANDROID\n#define DETECT_OS_ANDROID 0\n\n&/' \
    virglrenderer-1.3.0/src/mesa/util/os_misc.c
patch -d virglrenderer-1.3.0 -p1 < "$script_dir/virgl-adreno-blend.patch"
patch -d virglrenderer-1.3.0 -p1 < "$script_dir/virgl-scanout.patch"
# The UML graphics service supplies its own EGL contexts on Android.
build virglrenderer-1.3.0 -Dplatforms=[]

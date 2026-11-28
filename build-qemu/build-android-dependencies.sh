#!/bin/sh
set -eu

prefix=/opt/android-deps
work=$(mktemp -d)
cd "$work"

unpack() {
    curl -fsSL --retry 3 "$1" -o source.tar
    printf '%s  source.tar\n' "$2" | sha256sum -c -
    tar -xf source.tar
}

unpack https://archive.ubuntu.com/ubuntu/pool/main/p/pcre2/pcre2_10.49.orig.tar.gz \
    929f0b20e62879252a15886b06c89f1edef61a363cbd5826fb041080a5e557ae
unpack https://github.com/libffi/libffi/releases/download/v3.5.2/libffi-3.5.2.tar.gz \
    f3a3082a23b37c293a4fcd1053147b371f2ff91fa7ea1b2a52e335676bac82dc
unpack https://download.gnome.org/sources/glib/2.88/glib-2.88.4.tar.xz \
    25fd169f3b2f91fe2391ad297883ce0fcf30c69fc789ffd1c9672d1332b1c5a8
unpack https://www.cairographics.org/releases/pixman-0.46.4.tar.gz \
    d09c44ebc3bd5bee7021c79f922fe8fb2fb57f7320f55e97ff9914d2346a591c
mkdir -p glib-2.88.4/subprojects/packagecache
curl -fsSL --retry 3 https://codeload.github.com/frida/proxy-libintl/tar.gz/refs/tags/0.5 \
    -o glib-2.88.4/subprojects/packagecache/proxy-libintl-0.5.tar.gz

for source in pcre2-10.49 libffi-3.5.2; do
    (
        cd "$source"
        CC=aarch64-linux-android30-clang AR=llvm-ar RANLIB=llvm-ranlib CFLAGS='-O2 -fPIC' \
            ./configure --host=aarch64-linux-android --prefix="$prefix" \
                --libdir="$prefix/lib" --disable-shared --enable-static
        make -j"$(nproc)" install
    )
done

build_meson() {
    source=$1
    shift
    meson setup "$source/build" "$source" --cross-file /opt/android-aarch64.ini \
        --prefix "$prefix" --libdir lib --buildtype release --default-library static \
        -Dprefer_static=true --wrap-mode=nodownload "$@"
    ninja -C "$source/build" install
}

build_meson glib-2.88.4 -Dtests=false -Dintrospection=disabled -Dnls=disabled \
    -Dselinux=disabled -Dlibmount=disabled -Dsysprof=disabled -Dlibelf=disabled
build_meson pixman-0.46.4 -Dtests=disabled -Ddemos=disabled

git init -q slirp
git -C slirp fetch -q --depth 1 https://qemu.googlesource.com/libslirp \
    ce12dcddf710a71dc0de6450ec95edbadf8e9f66
git -C slirp checkout -q --detach FETCH_HEAD
test "$(git -C slirp rev-parse HEAD)" = ce12dcddf710a71dc0de6450ec95edbadf8e9f66
build_meson slirp

cd /opt
rm -rf "$work"

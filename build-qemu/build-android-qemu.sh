#!/bin/sh
set -eu

source=/opt/qemu-11.1.3
export PKG_CONFIG_LIBDIR=/opt/android-deps/lib/pkgconfig
export PKG_CONFIG=/opt/android-pkg-config
printf '#!/bin/sh\nexec pkg-config --static "$@"\n' > "$PKG_CONFIG"
chmod +x "$PKG_CONFIG"

patch -d "$source" -p1 < /opt/bionic-shm.patch

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
"$source/configure" \
    --cc=aarch64-linux-android30-clang --cxx=aarch64-linux-android30-clang++ \
    --cross-prefix="$(dirname "$(command -v llvm-ar)")/llvm-" \
    --target-list=aarch64-softmmu --without-default-features --enable-tcg \
    --enable-fdt=internal --enable-slirp --enable-pie --disable-tools --disable-docs \
    --disable-debug-info --disable-install-blobs --with-coroutine=sigaltstack
ninja -j 8 qemu-system-aarch64

output=/out/arm64-v8a
mkdir -p "$output"
llvm-strip --strip-unneeded qemu-system-aarch64 -o "$output/libqemu-system-aarch64.so"
aarch64-linux-android30-clang -O2 -Wall -Wextra -fPIE -pie /opt/launcher.c \
    -o "$output/libubuntuvm-launcher.so"
llvm-strip --strip-unneeded "$output/libubuntuvm-launcher.so"

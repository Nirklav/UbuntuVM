#!/bin/sh
set -eu

script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
source=${QEMU_SOURCE:-/opt/qemu-11.1.3}
artifact=${QEMU_OUTPUT:-/out}
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
export PKG_CONFIG_LIBDIR=/opt/android-deps/lib/pkgconfig
export PKG_CONFIG="$work/android-pkg-config"
printf '#!/bin/sh\nexec pkg-config --static "$@"\n' > "$PKG_CONFIG"
chmod +x "$PKG_CONFIG"

patch -d "$source" -p1 < "$script_dir/bionic-shm.patch"
patch -d "$source" -p1 < "$script_dir/vnc-refresh.patch"
patch -d "$source" -p1 < "$script_dir/uml-graphics.patch"
install -m644 "$script_dir/uml-virtio-gpu.inc.c" "$script_dir/uml-framebuffer.inc.c" \
    "$script_dir/uml-virgl.inc.c" "$script_dir/uml-display-protocol.h" \
    "$source/contrib/vhost-user-gpu/"

cd "$work"
"$source/configure" \
    --cc=aarch64-linux-android30-clang --cxx=aarch64-linux-android30-clang++ \
    --cross-prefix="$(dirname "$(command -v llvm-ar)")/llvm-" \
    --target-list=aarch64-softmmu --without-default-features --enable-tcg \
    --enable-fdt=internal --enable-slirp --enable-pixman --enable-vnc --enable-vhost-user \
    --enable-virglrenderer \
    --enable-pie --disable-tools --disable-docs \
    --disable-debug-info --disable-install-blobs --with-coroutine=sigaltstack
ninja -j 8 qemu-system-aarch64 uml-graphics

output=$artifact/arm64-v8a
mkdir -p "$output"
install -Dm644 "$source/pc-bios/keymaps/en-us" "$artifact/keymaps/en-us"
llvm-strip --strip-unneeded qemu-system-aarch64 -o "$output/libqemu-system-aarch64.so"
aarch64-linux-android30-clang -O2 -Wall -Wextra -fPIE -pie "$script_dir/launcher.c" \
    -o "$output/libubuntuvm-launcher.so"
llvm-strip --strip-unneeded "$output/libubuntuvm-launcher.so"

uml_output=$artifact/uml/arm64-v8a
mkdir -p "$uml_output"
llvm-strip --strip-unneeded uml-graphics -o "$uml_output/libuml-graphics.so"
aarch64-linux-android30-clang -O2 -Wall -Wextra -fPIE -pie $(pkg-config --cflags slirp) \
    "$script_dir/uml-network.c" $(pkg-config --static --libs slirp) -o "$uml_output/libuml-network.so"
llvm-strip --strip-unneeded "$uml_output/libuml-network.so"

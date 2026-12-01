#!/bin/sh
set -eu

script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
source=${QEMU_SOURCE:-/opt/qemu-11.1.3}
artifact=${UML_OUTPUT:-/out}
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
export PKG_CONFIG_LIBDIR=/opt/android-deps/lib/pkgconfig
export PKG_CONFIG="$work/android-pkg-config"
printf '#!/bin/sh\nexec pkg-config --static "$@"\n' > "$PKG_CONFIG"
chmod +x "$PKG_CONFIG"

patch -d "$source" -p1 < "$script_dir/bionic-shm.patch"
patch -d "$source" -p1 < "$script_dir/uml-graphics.patch"
install -m644 "$script_dir/uml-virtio-gpu.inc.c" "$script_dir/uml-framebuffer.inc.c" \
    "$script_dir/uml-virgl.inc.c" "$script_dir/uml-display-protocol.h" \
    "$script_dir/uml-window-probe.inc.c" \
    "$source/contrib/vhost-user-gpu/"

set --
if [ "${UBUNTUVM_WINDOW_PROBE:-}" = 1 ]; then
    set -- --extra-cflags=-DUBUNTUVM_WINDOW_PROBE
fi
cd "$work"
"$source/configure" \
    --cc=aarch64-linux-android30-clang --cxx=aarch64-linux-android30-clang++ \
    --cross-prefix="$(dirname "$(command -v llvm-ar)")/llvm-" \
    --without-default-features --disable-system --disable-user \
    --enable-pixman --enable-vhost-user --enable-virglrenderer \
    --enable-pie --disable-tools --disable-docs \
    --disable-debug-info --disable-install-blobs "$@"
ninja -j 8 uml-graphics

output=$artifact/arm64-v8a
mkdir -p "$output"
aarch64-linux-android30-clang -O2 -Wall -Wextra -fPIE -pie "$script_dir/launcher.c" \
    -o "$output/libubuntuvm-launcher.so"
llvm-strip --strip-unneeded "$output/libubuntuvm-launcher.so"

uml_output=$artifact/uml/arm64-v8a
mkdir -p "$uml_output"
llvm-strip --strip-unneeded uml-graphics -o "$uml_output/libuml-graphics.so"
aarch64-linux-android30-clang -O2 -Wall -Wextra -fPIE -pie $(pkg-config --cflags slirp) \
    "$script_dir/uml-network.c" $(pkg-config --static --libs slirp) -o "$uml_output/libuml-network.so"
llvm-strip --strip-unneeded "$uml_output/libuml-network.so"

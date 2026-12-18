#!/bin/bash
set -euo pipefail

: "${NDK:?Set NDK to the Linux Android NDK directory}"
project=$(cd "$(dirname "$0")/.." && pwd)
workspace=$(realpath -m "${1:?Usage: bash build-uml/build-probe.sh BUILD_DIR}")
mode=${2:-probe}
revision=32e5e10b81d8882bdaf77b71e4106a941840c750
repository=https://github.com/zalexdev/linux-um-arm64.git
tools=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
tree=$workspace/linux
object=$workspace/obj
shim=$workspace/toolchain
runtime=$project/build/uml-android
kconfig=("$project/build-uml/probe.config")
if [ "$mode" = desktop ]; then
    object=$workspace/obj-desktop
    runtime=$project/build/uml-desktop
    kconfig+=("$project/build-uml/desktop.config")
elif [ "$mode" != probe ]; then
    echo 'Choose probe or desktop.' >&2
    exit 2
fi

mkdir -p "$tree" "$object" "$shim" "$runtime/arm64-v8a"
if ! worktree=$(git -C "$tree" rev-parse --show-toplevel 2>/dev/null) ||
    ! test "$tree" -ef "$worktree" ||
    ! git -C "$tree" rev-parse --verify HEAD >/dev/null 2>&1; then
    git -C "$tree" init -q
    git -C "$tree" fetch --depth 1 "$repository" "$revision"
    git -C "$tree" checkout --detach FETCH_HEAD
fi
test "$(git -C "$tree" rev-parse HEAD)" = "$revision"
for patch in android-physmem.patch mconsole-poweroff.patch arm64-guest-instruction-pointer.patch \
        console-vt.patch mediacodec.patch vector-napi-budget.patch vblank-sync.patch; do
    source_patch="$project/build-uml/$patch"
    if git -C "$tree" apply --check "$source_patch"; then
        git -C "$tree" apply "$source_patch"
    else
        git -C "$tree" apply --reverse --check "$source_patch"
    fi
done
install -m644 "$project/build-uml/codec-kern.c" "$tree/arch/um/drivers/ubuntuvm_codec_kern.c"
install -m644 "$project/build-uml/codec-user.c" "$tree/arch/um/drivers/ubuntuvm_codec_user.c"
install -m644 "$project/build-uml/vsync-shm.h" "$tree/arch/um/drivers/ubuntuvm_vsync_shm.h"
install -m644 "$project/build-uml/vsync-kern.c" "$tree/arch/um/drivers/ubuntuvm_vsync_kern.c"
install -m644 "$project/build-uml/vsync-user.c" "$tree/arch/um/drivers/ubuntuvm_vsync_user.c"

cat > "$shim/clang" <<EOF
#!/bin/sh
exec "$tools/clang" "\$@" --target=aarch64-linux-android30
EOF
chmod +x "$shim/clang"
export PATH="$shim:$tools:$PATH"
export KBUILD_BUILD_TIMESTAMP='Thu Jan 1 00:00:00 UTC 1970'
export KBUILD_BUILD_USER=ubuntuvm KBUILD_BUILD_HOST=uml
kbuild=(make -C "$tree" O="$object" ARCH=um SUBARCH=arm64 LLVM=1
        "HOSTCC=$tools/clang" "HOSTCXX=$tools/clang++")
"${kbuild[@]}" defconfig
"$tree/scripts/kconfig/merge_config.sh" -m -O "$object" "$object/.config" "${kconfig[@]}"
"${kbuild[@]}" olddefconfig
required=(STATIC_LINK PAGE_SIZE_16KB BLK_DEV_INITRD)
if [ "$mode" = desktop ]; then
    required+=(UML_NET_VECTOR INET UNIX BLK_DEV_UBD EXT4_FS CGROUPS MCONSOLE SMP
               UML_DMA_EMULATION UML_IOMEM_EMULATION VIRTIO_UML DRM_VIRTIO_GPU DRM_VIRTIO_GPU_KMS VT)
fi
for option in "${required[@]}"; do
    grep -qx "CONFIG_$option=y" "$object/.config"
done
if grep -Eq '^CONFIG_(HOSTFS|MODULES)=[ym]$' "$object/.config" ||
        { [ "$mode" = probe ] && grep -Eq '^CONFIG_NET=[ym]$' "$object/.config"; }; then
    echo 'Found an unexpected host filesystem, module, or network option.' >&2
    exit 1
fi
"${kbuild[@]}" -j"${JOBS:-$(nproc)}" linux

kernel=$runtime/arm64-v8a/libuml-kernel.so
stub=$runtime/arm64-v8a/libuml-stub.so
"$tools/llvm-strip" --strip-unneeded "$object/linux" -o "$kernel"
"$tools/llvm-strip" --strip-unneeded "$object/arch/um/kernel/skas/stub_exe" -o "$stub"
# The stub uses a fixed virtual address. Its load offsets already match 16 KiB
# pages, so update the ELF alignment metadata without changing the layout.
python3 - "$stub" <<'PY'
import struct
import sys
from pathlib import Path

stub = Path(sys.argv[1])
data = bytearray(stub.read_bytes())
assert data[:6] == b"\x7fELF\x02\x01"
offset, = struct.unpack_from("<Q", data, 32)
size, count = struct.unpack_from("<HH", data, 54)
for header in range(offset, offset + size * count, size):
    kind, = struct.unpack_from("<I", data, header)
    if kind == 1:
        file_offset, address = struct.unpack_from("<QQ", data, header + 8)
        assert (address - file_offset) % 16384 == 0
        struct.pack_into("<Q", data, header + 48, 16384)
stub.write_bytes(data)
PY

compiler=$tools/aarch64-linux-android30-clang
if [ "$mode" = desktop ]; then
    "$compiler" -O2 -Wall -Wextra -fPIE -pie \
        "$project/build-uml/supervisor.c" -o "$runtime/arm64-v8a/libuml-supervisor.so"
    "$compiler" -O2 -Wall -Wextra -fPIC -shared \
        "$project/build-uml/framebuffer.c" -landroid -o "$runtime/arm64-v8a/libuml-framebuffer.so"
else
    ramfs=$(mktemp -d "$workspace/probe-initramfs.XXXXXX")
    trap 'rm -f "$ramfs/init"; rmdir "$ramfs"' EXIT
    "$compiler" -O2 -Wall -Wextra -static -Wl,-z,max-page-size=16384 \
        "$project/build-uml/probe-init.c" -o "$ramfs/init"
    "$tools/llvm-strip" --strip-unneeded "$ramfs/init"
    (
        cd "$ramfs"
        printf 'init\0' | cpio --null -o -H newc --quiet
    ) > "$runtime/probe.cpio"
    "$compiler" -O2 -Wall -Wextra -fPIE -pie \
        "$project/build-uml/android-services/launcher.c" -o "$runtime/arm64-v8a/libuml-launcher.so"
fi
cp "$object/.config" "$runtime/kernel.config"
printf '%s\n' "$revision" > "$runtime/kernel-revision.txt"

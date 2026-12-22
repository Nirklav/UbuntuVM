#!/bin/bash
set -euo pipefail

source=$(cd -- "$(dirname -- "$0")" && pwd)
output=$(realpath -m -- "${1:-$source/../build/ubuntu-runtime}")
seed=$(realpath -- "${2:-$output}")

if [ "$EUID" -ne 0 ]; then
    echo 'Run as root in the UbuntuVM-Build VM to mount the pristine guest image.' >&2
    exit 1
fi
mkdir -p "$output"
exec 9>"$output/.runtime.lock"
flock 9
for file in system.img.gz integration.cpio.gz kernel initrd; do
    test -s "$seed/$file"
done
if [ -e "$seed/runtime.sha256" ]; then
    (cd "$seed" && sh "$source/verify-runtime-manifest.sh" runtime.sha256)
fi

work=$(mktemp -d)
root=$work/guest
publish=
cleanup() {
    if [ -n "$publish" ]; then rm -rf -- "$publish"; fi
    if mountpoint -q "$root"; then umount "$root" || return; fi
    rm -rf -- "$work"
}
trap cleanup EXIT
mkdir "$root" "$work/previous" "$work/new"

echo 'Unpacking the pristine guest runtime.'
gzip -dc -- "$seed/system.img.gz" | dd of="$work/system.img" bs=1M iflag=fullblock conv=sparse status=none
gzip -dc -- "$seed/integration.cpio.gz" | (
    cd "$work/previous"
    cpio --quiet -idm
)
rm -- "$work/previous/update/ubuntuvm-guest-integration.deb"
mount -o loop,nosuid "$work/system.img" "$root"
if ! chroot "$root" /usr/bin/true; then
    echo 'Cannot run ARM64 guest programs. Enable QEMU ARM64 binfmt support in UbuntuVM-Build.' >&2
    exit 1
fi

echo 'Building the ARM64 window streamer and private FFmpeg for Ubuntu 24.04.'
sysroot=$work/sysroot
sh "$source/prepare-arm64-sysroot.sh" "$sysroot" libdrm-dev libx11-dev libxcomposite-dev \
    libxdamage-dev libxext-dev libxrender-dev libxtst-dev libxcb-dri3-dev libpipewire-0.3-dev
native=$work/native
CC=$sysroot/cc sh "$source/build-window-stream.sh" "$native/usr/local/libexec/ubuntuvm/window-stream" \
    "$sysroot/usr/include/libdrm"
CC=$sysroot/cc sh "$source/build-audio-bridge.sh" "$native/usr/local/libexec/ubuntuvm/audio-bridge" \
    "$sysroot/usr/include/pipewire-0.3" "$sysroot/usr/include/spa-0.2"
CC=$sysroot/cc sh "$source/build-mediacodec-ffmpeg.sh" "$work/ffmpeg"
sh "$source/install-mediacodec-ffmpeg.sh" "$work/ffmpeg" "$native"

echo 'Building the new guest integration package and boot archive.'
sh "$source/package-integration.sh" "$native" "$work/previous/update" "$work/previous/bin/busybox" "$work/new"
installer=$(mktemp -d "$root/tmp/ubuntuvm-integration.XXXXXXXX")
cp -- "$work/new/ubuntuvm-guest-integration.deb" "$installer/"
chroot "$root" /usr/bin/dpkg --force-confdef --force-confold -i \
    "${installer#"$root"}/ubuntuvm-guest-integration.deb"
rm -- "$installer/ubuntuvm-guest-integration.deb"
rmdir -- "$installer"
test -x "$root/sbin/resize2fs"
chroot "$root" /lib/ld-linux-aarch64.so.1 --list /usr/local/libexec/ubuntuvm/window-stream
chroot "$root" /lib/ld-linux-aarch64.so.1 --list /usr/local/libexec/ubuntuvm/audio-bridge
chroot "$root" /lib/ld-linux-aarch64.so.1 --library-path /usr/lib/ubuntuvm-ffmpeg \
    --list /usr/lib/ubuntuvm-ffmpeg/libavcodec.so.60
umount "$root"

echo 'Compressing the guest disk and publishing the runtime.'
gzip -n -1 < "$work/system.img" > "$work/new/system.img.gz"
publish=$(mktemp -d "$output/.runtime.XXXXXXXX")
cp -- "$work/new/system.img.gz" "$work/new/integration.cpio.gz" "$publish/"
if [ "$seed" != "$output" ]; then
    cp -- "$seed/kernel" "$seed/initrd" "$publish/"
    mv -f -- "$publish/kernel" "$publish/initrd" "$output/"
fi
(cd "$publish" && sha256sum system.img.gz integration.cpio.gz > runtime.sha256)
for file in system.img.gz integration.cpio.gz runtime.sha256; do
    mv -f -- "$publish/$file" "$output/$file"
done

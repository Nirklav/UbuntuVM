#!/bin/bash
set -euo pipefail

source=$(cd -- "$(dirname -- "$0")" && pwd)
output=$(realpath -m -- "${1:-$source/../build/ubuntu-runtime}")
seed=$(realpath -- "${2:-$output}")

if [ "$EUID" -ne 0 ]; then
    echo 'Run as root in the UbuntuVM-Build VM to mount the pristine guest image.' >&2
    exit 1
fi
for file in system.img.gz integration.cpio.gz kernel initrd; do
    test -s "$seed/$file"
done

work=$(mktemp -d)
root=$work/guest
cleanup() {
    if mountpoint -q "$root"; then umount "$root" || return; fi
    rm -rf -- "$work"
}
trap cleanup EXIT
mkdir "$root" "$work/previous" "$work/new"
mkdir -p "$output"

echo 'Unpacking the pristine guest runtime.'
gzip -dc -- "$seed/system.img.gz" | dd of="$work/system.img" bs=1M iflag=fullblock conv=sparse status=none
gzip -dc -- "$seed/integration.cpio.gz" | (
    cd "$work/previous"
    cpio --quiet -idm
)
rm -- "$work/previous/update/ubuntuvm-guest-integration.deb"
mount -o loop,nosuid "$work/system.img" "$root"

echo 'Building the new guest integration package and boot archive.'
sh "$source/package-integration.sh" "$root" "$work/previous/update" "$work/previous/bin/busybox" "$work/new"
installer=$(mktemp -d "$root/tmp/ubuntuvm-integration.XXXXXXXX")
cp -- "$work/new/ubuntuvm-guest-integration.deb" "$installer/"
chroot "$root" /usr/bin/dpkg --force-confdef --force-confold -i \
    "${installer#"$root"}/ubuntuvm-guest-integration.deb"
rm -- "$installer/ubuntuvm-guest-integration.deb"
rmdir -- "$installer"
test -x "$root/sbin/resize2fs"
umount "$root"

echo 'Compressing the guest disk and publishing the runtime.'
gzip -n -1 < "$work/system.img" > "$work/new/system.img.gz"
if [ "$seed" != "$output" ]; then cp -- "$seed/kernel" "$seed/initrd" "$output/"; fi
for file in system.img.gz integration.cpio.gz; do
    cp -- "$work/new/$file" "$output/$file.part"
done
for file in system.img.gz integration.cpio.gz; do
    mv -f -- "$output/$file.part" "$output/$file"
done

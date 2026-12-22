#!/bin/sh
set -eu

source=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
native=${1:?Usage: package-integration.sh NATIVE_FILES DEPENDENCY_DEBS STATIC_BUSYBOX OUTPUT_DIRECTORY}
dependencies=${2:?Specify the directory of offline dependency packages}
busybox=${3:?Specify the static ARM64 BusyBox executable}
output=${4:?Specify the output directory}
version=$(cat "$source/integration-version")
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

package=$work/package
mkdir -p "$package/DEBIAN" "$output"
cp -a "$source/files/." "$package/"
find "$package" -type d -name '__pycache__' -exec rm -rf {} +
find "$package" -type f -name '*.pyc' -delete
find "$package" -type d -exec chmod 0755 {} +
find "$package" -type f -exec chmod 0644 {} +
chmod 0755 "$package/usr/local/libexec/ubuntuvm/"*.sh "$package/usr/local/libexec/ubuntuvm/"*.py "$package/usr/local/bin/firefox"
for path in usr/lib/ubuntuvm-ffmpeg usr/share/doc/ubuntuvm-ffmpeg \
    usr/local/libexec/ubuntuvm/window-stream usr/local/libexec/ubuntuvm/input-only.so \
    usr/local/libexec/ubuntuvm/dri3-ring.so usr/local/libexec/ubuntuvm/audio-bridge; do
    mkdir -p "$package/$(dirname "$path")"
    cp -a "$native/$path" "$package/$path"
done
mkdir -p "$package/usr/lib/systemd/user/default.target.wants"
ln -s ../ubuntuvm-audio.service "$package/usr/lib/systemd/user/default.target.wants/ubuntuvm-audio.service"
mkdir -p "$package/usr/lib/systemd/system/multi-user.target.wants"
ln -s ../ubuntuvm-host-sync.service "$package/usr/lib/systemd/system/multi-user.target.wants/ubuntuvm-host-sync.service"
cat > "$package/DEBIAN/control" <<EOF
Package: ubuntuvm-guest-integration
Version: $version
Architecture: arm64
Maintainer: UbuntuVM
Depends: tigervncserver (>= 1.16.2), openbox, wmctrl, python3, python3-gi, gir1.2-gtk-3.0, x11-utils, xauth, dbus-x11, libxcomposite1, libxdamage1, libxrender1, libxtst6, libxcb-dri3-0, libgl1-mesa-dri, libegl-mesa0, pipewire, pipewire-pulse, wireplumber, libpipewire-0.3-0t64
Replaces: ubuntuvm-acceleration (<= 0.1)
Description: UbuntuVM guest integration
 Display, input, networking, application windows, file transfers, and Firefox acceleration.
EOF
find "$package/etc" -type f -printf '/etc/%P\n' | sort > "$package/DEBIAN/conffiles"
for maintscript in preinst postinst postrm; do
    install -m755 "$source/integration-maintscript.sh" "$package/DEBIAN/$maintscript"
done
dpkg-deb --root-owner-group --build "$package" "$output/ubuntuvm-guest-integration.deb"

ramfs=$work/ramfs
mkdir -p "$ramfs/bin" "$ramfs/dev" "$ramfs/proc" "$ramfs/sys" "$ramfs/root" "$ramfs/sbin" "$ramfs/update"
mkdir "$ramfs/update/sources.list.d"
: > "$ramfs/update/sources.list"
install -m755 "$busybox" "$ramfs/bin/busybox"
install -m755 "$source/integration-init.sh" "$ramfs/init"
ln -s /init "$ramfs/sbin/poweroff"
install -m644 "$source/integration-install.sh" "$ramfs/update/install.sh"
install -m644 "$source/integration-version" "$ramfs/update/version"
cp "$output/ubuntuvm-guest-integration.deb" "$ramfs/update/"
for deb in "$dependencies"/*.deb; do
    if [ -f "$deb" ]; then cp "$deb" "$ramfs/update/"; fi
done
(
    cd "$ramfs"
    find . -print0 | sort -z | cpio --null --reproducible --quiet --owner=0:0 -o -H newc > "$work/integration.cpio"
)
gzip -n -1 < "$work/integration.cpio" > "$output/integration.cpio.gz"

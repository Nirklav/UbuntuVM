#!/bin/sh
set -eu

source=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
guest=${1:?Usage: package-integration.sh GUEST_ROOT DEPENDENCY_DEBS STATIC_BUSYBOX OUTPUT_DIRECTORY}
dependencies=${2:?Specify the directory of offline dependency packages}
busybox=${3:?Specify the static ARM64 BusyBox executable}
output=${4:?Specify the output directory}
version=$(cat "$source/integration-version")
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

package=$work/package
mkdir -p "$package/DEBIAN" "$output"
cp -a "$source/files/." "$package/"
find "$package" -type d -exec chmod 0755 {} +
find "$package" -type f -exec chmod 0644 {} +
chmod 0755 "$package/usr/local/libexec/ubuntuvm/"*.sh "$package/usr/local/bin/firefox"
for path in usr/lib/ubuntuvm-ffmpeg usr/share/doc/ubuntuvm-ffmpeg usr/local/libexec/ubuntuvm/window-stream; do
    mkdir -p "$package/$(dirname "$path")"
    cp -a "$guest/$path" "$package/$path"
done
cat > "$package/DEBIAN/control" <<EOF
Package: ubuntuvm-guest-integration
Version: $version
Architecture: arm64
Maintainer: UbuntuVM
Depends: tigervncserver (>= 1.16.2), openbox, wmctrl, python3-gi, gir1.2-gtk-3.0, x11-utils, xauth, dbus-x11, libxcomposite1, libxdamage1, libxrender1, libxtst6, libxcb-dri3-0, libgl1-mesa-dri, libegl-mesa0
Replaces: ubuntuvm-acceleration (<= 0.1)
Description: UbuntuVM guest integration
 Display, input, networking, application windows, file transfers, and Firefox acceleration.
EOF
# Keep locally edited configuration. Service customizations can use systemd drop-ins.
find "$package/etc" -type f ! -path '*/systemd/system/*' -printf '/etc/%P\n' | sort > "$package/DEBIAN/conffiles"
cat > "$package/DEBIAN/postinst" <<'EOF'
#!/bin/sh
set -eu
if [ "$1" = configure ]; then
    if getent group render >/dev/null; then
        usermod --append --groups render ubuntu
    fi
    systemctl --root=/ enable ubuntuvm-network.service ubuntuvm-desktop.service ubuntuvm-app-windows.service
fi
EOF
chmod 0755 "$package/DEBIAN/postinst"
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

#!/bin/sh
set -eu

script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
prefix=${1:?Usage: package-acceleration.sh FFMPEG_PREFIX OUTPUT_DEB}
output=${2:?Specify the output .deb}
root=$(mktemp -d)
trap 'rm -rf "$root"' EXIT
chmod 0755 "$root"

sh "$script_dir/install-mediacodec-ffmpeg.sh" "$prefix" "$root"
install -Dm755 "$script_dir/files/usr/local/bin/firefox" "$root/usr/local/bin/firefox"
for file in etc/X11/xorg.conf.d/20-ubuntuvm.conf etc/firefox/policies/policies.json \
        usr/local/share/applications/firefox.desktop; do
    install -Dm644 "$script_dir/files/$file" "$root/$file"
done

mkdir "$root/DEBIAN"
cat > "$root/DEBIAN/control" <<'EOF'
Package: ubuntuvm-acceleration
Version: 0.1
Architecture: arm64
Maintainer: UbuntuVM
Depends: libgl1-mesa-dri, libegl-mesa0
Description: UbuntuVM Xorg and Firefox acceleration support
 Enables the Xorg modesetting driver to use VirGL and installs Firefox's
 private FFmpeg libraries for the Android MediaCodec bridge in UML.
EOF
cat > "$root/DEBIAN/conffiles" <<'EOF'
/etc/X11/xorg.conf.d/20-ubuntuvm.conf
/etc/firefox/policies/policies.json
EOF
cat > "$root/DEBIAN/postinst" <<'EOF'
#!/bin/sh
set -eu
if [ "$1" = configure ] && getent passwd ubuntu >/dev/null && getent group render >/dev/null; then
    usermod --append --groups render ubuntu
fi
EOF
chmod 0755 "$root/DEBIAN/postinst"
dpkg-deb --root-owner-group --build "$root" "$output"

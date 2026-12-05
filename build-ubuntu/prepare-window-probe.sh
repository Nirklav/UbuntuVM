#!/bin/sh
# Put the diagnostic program into a new copy of the prebuilt guest disk.
set -eu

repo=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
runtime=$repo/build/ubuntu-runtime
output=$runtime/window-probe
exec 9>"$runtime/.runtime.lock"
flock 9
work=$(mktemp -d)
publish=
cleanup() {
    if [ -n "$publish" ]; then rm -rf -- "$publish"; fi
    rm -rf -- "$work"
}
trap cleanup EXIT
cd "$work"

cp "$runtime/system.img.gz" "$runtime/integration.cpio.gz" .
cp "$runtime/runtime.sha256" base-runtime.sha256
sh "$repo/build-ubuntu/verify-runtime-manifest.sh" base-runtime.sha256
gzip -d system.img.gz

sysroot=$work/sysroot
sh "$repo/build-ubuntu/prepare-arm64-sysroot.sh" "$sysroot" libdrm-dev libxcb-dri3-dev libxcb-composite0-dev
"$sysroot/cc" -std=gnu17 -O2 -Wall -Wextra -Werror -I"$sysroot/usr/include/libdrm" \
    "$repo/build-ubuntu/probe-window.c" "$sysroot/usr/lib/aarch64-linux-gnu/libxcb-composite.a" \
    -lxcb-dri3 -lxcb -o ubuntuvm-probe-window

cat > ubuntuvm-window-probe.service <<'EOF'
[Unit]
Description=UbuntuVM independent GPU window probe
Requires=ubuntuvm-desktop.service
After=ubuntuvm-desktop.service

[Service]
User=ubuntu
Environment=DISPLAY=:0 XAUTHORITY=/run/ubuntuvm-display/Xauthority
ExecStart=/usr/local/bin/ubuntuvm-probe-window --covered
StandardOutput=journal+console
StandardError=journal+console
EOF

cat > debugfs.commands <<'EOF'
write ubuntuvm-probe-window /usr/local/bin/ubuntuvm-probe-window
write ubuntuvm-window-probe.service /etc/systemd/system/ubuntuvm-window-probe.service
symlink /etc/systemd/system/multi-user.target.wants/ubuntuvm-window-probe.service ../ubuntuvm-window-probe.service
EOF
debugfs -w -f debugfs.commands system.img
debugfs -R 'stat /usr/local/bin/ubuntuvm-probe-window' system.img | grep -q 'Mode:  0755'
debugfs -R 'stat /etc/systemd/system/multi-user.target.wants/ubuntuvm-window-probe.service' system.img |
    grep -q 'Fast link dest: "../ubuntuvm-window-probe.service"'

mkdir -p "$output"
publish=$(mktemp -d "$output/.runtime.XXXXXXXX")
gzip -n -1 < system.img > "$publish/system.img.gz"
{
    (cd "$publish" && sha256sum system.img.gz)
    sha256sum integration.cpio.gz base-runtime.sha256
} > "$publish/runtime.sha256"
mv -f "$publish/system.img.gz" "$output/system.img.gz"
mv -f "$publish/runtime.sha256" "$output/runtime.sha256"

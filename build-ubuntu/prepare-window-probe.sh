#!/bin/sh
# Put the diagnostic program into a new copy of the prebuilt guest disk.
set -eu

repo=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
runtime=$repo/build/ubuntu-runtime
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"

apt-get download libxcb1-dev libxcb-dri3-dev libxcb-xfixes0-dev \
    libxcb-shape0-dev libxcb-render0-dev libdrm-dev
composite=libxcb-composite0-dev_1.15-1ubuntu2_arm64.deb
curl -fsSL "https://ports.ubuntu.com/ubuntu-ports/pool/main/libx/libxcb/$composite" -o "$composite"
echo "be3fc60793899b7e3ca151e9c9cda7b8284a106ca2c13a61ec29541e1aebfc87  $composite" | sha256sum -c -
for package in ./*.deb; do dpkg-deb -x "$package" headers; done
gzip -dc "$runtime/system.img.gz" > system.img
mkdir libs
debugfs -R 'rdump /usr/lib/aarch64-linux-gnu libs' system.img
libraries=$work/libs/aarch64-linux-gnu
compiler=${CC:-aarch64-linux-gnu-gcc}
"$compiler" -std=gnu17 -O2 -Wall -Wextra -Werror -Iheaders/usr/include -Iheaders/usr/include/libdrm \
    "$repo/build-ubuntu/probe-window.c" -L"$libraries" -Wl,-rpath-link,"$libraries" \
    headers/usr/lib/aarch64-linux-gnu/libxcb-composite.a -l:libxcb-dri3.so.0 -l:libxcb.so.1 \
    -o ubuntuvm-probe-window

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

mkdir -p "$runtime/window-probe"
gzip -1 system.img
mv system.img.gz "$runtime/window-probe/system.img.gz"

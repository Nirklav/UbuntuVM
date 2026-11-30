#!/bin/sh
set -eu

version=1.16.2
package=tigervncserver_${version}-1ubuntu1_arm64.deb
sha256=d20c746bb7e0b2cca7c24229e9a6de2050674a550ea767ee6669f75f47e0a068
url=https://downloads.sourceforge.net/project/tigervnc/stable/$version/ubuntu-24.04LTS/arm64/$package
work=$(mktemp -d)
trap 'rm -f "$work/$package" "$work/$package.FAILED"; rmdir "$work"' EXIT
chmod 0755 "$work"

/usr/lib/apt/apt-helper download-file "$url" "$work/$package" "SHA256:$sha256"

# The upstream package provides Xtigervnc and therefore replaces the Ubuntu packages.
set -- "$work/$package"
for old_package in tigervnc-scraping-server tigervnc-standalone-server tigervnc-common; do
    if [ "$(dpkg-query -W -f='${db:Status-Status}' "$old_package" 2>/dev/null)" = installed ]; then
        set -- "$@" "$old_package-"
    fi
done
DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "$@"

# Existing disks keep their systemd unit. Keep its other arguments when updating it.
unit=/etc/systemd/system/ubuntuvm-input.service
if [ -f "$unit" ]; then
    command=$(sed -n 's|^ExecStart=/usr/bin/X0tigervnc |ExecStart=/usr/bin/x0tigervncserver -SendPrimary=0 -SetPrimary=0 |p' "$unit")
    if [ -n "$command" ]; then
        install -d -m 0755 "$unit.d"
        printf '[Service]\nExecStart=\n%s\n' "$command" > "$unit.d/20-tigervnc.conf"
    fi
fi

#!/bin/sh
set -eu
export PATH=/usr/sbin:/usr/bin:/sbin:/bin
export DEBIAN_FRONTEND=noninteractive
cd /run/ubuntuvm-update

# The integration targets the UbuntuVM Noble GNOME configuration.
. /etc/os-release
installed=$(dpkg-query -W -f='${Version} ${db:Status-Status}' ubuntuvm-guest-integration 2>/dev/null || :)
if [ "${ID:-}" != ubuntu ] || [ "${VERSION_ID:-}" != 24.04 ] ||
    [ "$(dpkg --print-architecture)" != arm64 ] || [ ! -x /usr/bin/gnome-session ] ||
    [ ! -f /usr/share/gnome-session/sessions/ubuntu.session ] ||
    { [ -z "$installed" ] && [ ! -f /usr/lib/systemd/system/ubuntuvm-desktop.service ] &&
        [ ! -f /etc/systemd/system/ubuntuvm-desktop.service ] &&
        [ ! -L /etc/systemd/system/ubuntuvm-desktop.service ]; } ||
    ! getent passwd ubuntu >/dev/null; then
    echo 'UbuntuVM integration unsupported'
    exit 0
fi

version=$(cat version)
if [ "${installed#* }" = installed ] && dpkg --compare-versions "${installed%% *}" ge "$version"; then
    printf 'UbuntuVM integration installed %s\n' "${installed%% *}"
    exit 0
fi
# Never replace a newer package, including an interrupted newer installation.
if [ -n "$installed" ] && dpkg --compare-versions "${installed%% *}" gt "$version"; then
    echo 'UbuntuVM integration failed'
    exit 0
fi

printf 'UbuntuVM integration applying %s\n' "$version"
for journal in /var/lib/dpkg/updates/[0-9]*; do
    if [ -f "$journal" ]; then
        # An interrupted dpkg transaction must clear its journal before APT can retry.
        dpkg --force-confdef --force-confold --configure -a || :
        break
    fi
done
set -- "$PWD/ubuntuvm-guest-integration.deb"
for deb in ./*.deb; do
    if [ "$deb" = ./ubuntuvm-guest-integration.deb ]; then continue; fi
    package=$(dpkg-deb -f "$deb" Package)
    if [ "$(dpkg-query -W -f='${db:Status-Status}' "$package" 2>/dev/null || :)" != installed ]; then
        set -- "$@" "$PWD/${deb#./}"
    fi
done

# Restrict the package transaction to the APK's local archives. Preserve
# conffiles and allow dpkg to resume a partially configured integration.
apt-get -y --no-remove --no-install-recommends --fix-broken \
    -o "Dir::Etc::sourcelist=$PWD/sources.list" -o "Dir::Etc::sourceparts=$PWD/sources.list.d" \
    -o Dpkg::Use-Pty=0 \
    -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold \
    install "$@"
installed=$(dpkg-query -W -f='${Version} ${db:Status-Status}' ubuntuvm-guest-integration)
[ "$installed" = "$version installed" ]
printf 'UbuntuVM integration installed %s\n' "$version"

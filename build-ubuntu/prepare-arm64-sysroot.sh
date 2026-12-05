#!/bin/sh
set -eu

sysroot=$(realpath -m "${1:?Usage: prepare-arm64-sysroot.sh SYSROOT [DEVELOPMENT_PACKAGES...]}")
shift
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
chmod 0755 "$work"
mkdir -p "$work/lists/partial" "$work/archives/partial" "$work/empty" "$sysroot"
: > "$work/status"
cat > "$work/sources.list" <<'EOF'
deb [signed-by=/usr/share/keyrings/ubuntu-archive-keyring.gpg] https://ports.ubuntu.com/ubuntu-ports noble main
deb [signed-by=/usr/share/keyrings/ubuntu-archive-keyring.gpg] https://ports.ubuntu.com/ubuntu-ports noble-updates main
deb [signed-by=/usr/share/keyrings/ubuntu-archive-keyring.gpg] https://ports.ubuntu.com/ubuntu-ports noble-security main
EOF
cat > "$work/apt.conf" <<EOF
APT::Architecture "arm64";
APT::Architectures { "arm64"; };
Acquire::Languages "none";
Dir::Etc::main "/dev/null";
Dir::Etc::Parts "$work/empty";
Dir::Etc::sourcelist "$work/sources.list";
Dir::Etc::sourceparts "$work/empty";
Dir::Etc::preferences "/dev/null";
Dir::Etc::preferencesparts "$work/empty";
Dir::State "$work";
Dir::State::status "$work/status";
Dir::Cache "$work";
EOF
export APT_CONFIG="$work/apt.conf"
apt-get -o APT::Update::Error-Mode=any update
apt-get install -y --download-only --no-install-recommends libc6-dev "$@"
for deb in "$work/archives/"*.deb; do
    dpkg-deb -x "$deb" "$sysroot"
done
# The target's libc linker script refers to both /lib and /usr/lib.
if [ ! -e "$sysroot/lib" ]; then ln -s usr/lib "$sysroot/lib"; fi

cat > "$sysroot/cc" <<'EOF'
#!/bin/sh
set -eu
sysroot=$(dirname -- "$0")
target_lib=$sysroot/usr/lib/aarch64-linux-gnu
exec aarch64-linux-gnu-gcc --sysroot="$sysroot" -B"$target_lib/" -L"$target_lib" \
    -Wl,-rpath-link,"$target_lib" -isystem "$sysroot/usr/include/aarch64-linux-gnu" \
    -isystem "$sysroot/usr/include" "$@"
EOF
chmod 0755 "$sysroot/cc"

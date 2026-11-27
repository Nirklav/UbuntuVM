# UbuntuVM

UbuntuVM is a standalone Android app that runs an Ubuntu desktop locally on the Galaxy Z Fold8, with Samsung DeX support as a project goal. It uses QEMU with TCG to run Ubuntu and TigerVNC to display the Xfce desktop.

An Android foreground service manages the virtual machine. The built-in desktop client connects to an RFB stream through a Unix socket in the app's private directory. QEMU forwards the connection to TigerVNC inside the guest. Ubuntu accesses the internet through QEMU user-mode networking and receives the current time and available IPv4 DNS servers from Android at boot. The RFB connection is the interface between the desktop client and the VM engine.

## Build

- Android SDK Platform 36.1, Build Tools 36.0.0, and JDK 17 or later.
- Docker with Linux ARM64 container support to build the guest image.

```powershell
docker build --platform linux/arm64 --target artifact --output type=local,dest=build/ubuntu-runtime build-ubuntu
docker build --platform linux/amd64 --target artifact --output type=local,dest=build/qemu-android -f build-qemu/Dockerfile.android build-qemu
.\gradlew.bat :app:assembleDebug :app:lintDebug -PwithVm=true
```

Install `app/build/outputs/apk/debug/app-debug.apk` on an ARM64 device running Android 11 or later and select **Start Ubuntu**. On first launch, the app extracts the disk image, boots Ubuntu, and opens Xfce. The Ubuntu disk is saved between sessions.

The translucent button on the right edge of the desktop opens the VM controls. Use this menu to reconnect to the desktop, minimize the app, or shut down Ubuntu. In full-screen mode, the menu can also show the Android system bars.

With a mouse or trackpad, the pointer uses Ubuntu's cursor shape over the desktop and the Android cursor over the VM controls.

The Android build pins QEMU 11.1.3, libslirp 4.9.7, and NDK r30. The `build-qemu/bionic-shm.patch` patch uses QEMU's existing `memfd` implementation for anonymous shared memory on Bionic. Android extracts QEMU and its native launcher at installation. To check the interface on an x86_64 emulator, build `:app:assembleDebug` with the default options.

## Install Firefox

New UbuntuVM disks include Mozilla's signed APT repository. In the Ubuntu terminal, run these commands to install Firefox and receive updates through APT.

```sh
sudo apt update
sudo apt install firefox
```

For a guest created by an earlier release that uses Ubuntu's default repositories, run this block in its terminal to add the Mozilla repository and select its Firefox package. The 1001 priority lets APT replace an Ubuntu transitional package with a higher version number.

```sh
(
    set -eu
    key_dir=$(mktemp -d)
    trap 'rm -f "$key_dir/key.asc"; rmdir "$key_dir"' EXIT
    /usr/lib/apt/apt-helper download-file \
        https://packages.mozilla.org/apt/repo-signing-key.gpg "$key_dir/key.asc" \
        SHA256:3ecc63922b7795eb23fdc449ff9396f9114cb3cf186d6f5b53ad4cc3ebfbb11f
    sudo install -D -m 0644 "$key_dir/key.asc" /etc/apt/keyrings/ubuntuvm-mozilla.asc

    sudo tee /etc/apt/sources.list.d/ubuntuvm-mozilla.sources >/dev/null <<'EOF'
Types: deb
URIs: https://packages.mozilla.org/apt
Suites: mozilla
Components: main
Signed-By: /etc/apt/keyrings/ubuntuvm-mozilla.asc
EOF

    sudo tee /etc/apt/preferences.d/ubuntuvm-firefox >/dev/null <<'EOF'
Package: firefox
Pin: origin packages.mozilla.org
Pin-Priority: 1001

Package: firefox
Pin: release o=Ubuntu
Pin-Priority: -1

Package: *
Pin: origin packages.mozilla.org
Pin-Priority: -1
EOF

    sudo apt update
    sudo apt install firefox
)
```

The guest uses the ARM64 Firefox DEB from Mozilla. [Mozilla installation guide](https://support.mozilla.org/en-US/kb/install-firefox-linux)

## Test the guest on a PC

```powershell
docker build -t ubuntuvm-host-qemu -f build-qemu/Dockerfile.host build-qemu
docker run --rm --network none --mount "type=bind,source=$($PWD.Path),target=/src,readonly" ubuntuvm-host-qemu python3 /src/build-qemu/smoke.py /src/build/ubuntu-runtime
```

The smoke test boots a temporary copy of the disk image, receives an Xfce frame and a separate cursor shape through a Unix socket, and shuts down the guest through QMP.

## Podroid code

A local reference copy of ExTV/Podroid v1.3.0 is kept in the Git-ignored `.reference/Podroid` directory. The RFB message encoding functions in `RfbMessages.java` are adapted from `VncClient.kt`. `RfbMessages.java` records their origin and license. The full license text is in `LICENSES/GPL-2.0.txt`. [Original Podroid source](https://github.com/ExTV/Podroid/blob/v1.3.0/app/src/main/java/com/excp/podroid/x11/VncClient.kt)

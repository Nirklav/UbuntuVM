# UbuntuVM

UbuntuVM is a standalone Android app that runs Ubuntu with the GNOME desktop locally on the Galaxy Z Fold8 using ARM64 User-Mode Linux (UML), with Samsung DeX support as a project goal.

An Android foreground service manages UML. On a disk built with virtio-gpu support, Xorg drives the virtual display and UML sends changed pixels through a shared framebuffer. TigerVNC forwards keyboard and pointer events to X11 and also sends frames on older disks. Ubuntu accesses the internet through libslirp and receives the current time and available IPv4 DNS servers from Android at boot.

## Build

- Android SDK Platform 36.1, Build Tools 36.0.0, and JDK 17 or later.
- Docker with Linux ARM64 container support to build the guest image.
- An x86_64 Linux build host with Android NDK r30, Git, Make, bc, Bison, Flex, Python 3, and the ELF and OpenSSL development libraries for the UML desktop kernel.

```powershell
docker build --platform linux/arm64 --target artifact --output type=local,dest=build/ubuntu-runtime build-ubuntu
docker build --platform linux/amd64 --target artifact --output type=local,dest=build/qemu-android -f build-uml/android-services/Dockerfile.android build-uml/android-services
```

Build the UML desktop runtime on the Linux host. Run the command from the repository root and use a work directory on the Linux filesystem.

```sh
NDK=/opt/android-ndk-r30 bash build-uml/build-probe.sh /tmp/ubuntuvm-uml-work desktop
```

Assemble the app and run lint from the repository root.

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug -PwithVm=true
```

`-PwithUml=true` is an alias for `-PwithVm=true`. To check the interface on an x86_64 emulator, build `:app:assembleDebug` without either flag.

Install `app/build/outputs/apk/debug/app-debug.apk` on an ARM64 device running Android 11 or later and select **Start Ubuntu**. On first launch, the app extracts the disk image, boots Ubuntu, and opens the Ubuntu GNOME session on Xorg. The Ubuntu disk is saved between sessions.

The app keeps its `dev.ubuntuvm.app` application ID and uses the existing disk at `files/vm/system.img`. If an earlier combined build created only `files/uml/system.img`, UbuntuVM moves that disk to `files/vm/system.img`. If both disks exist, UbuntuVM opens `files/vm/system.img` and leaves the other disk at `files/uml/system.img`.

The bundled GNOME session is available when UbuntuVM creates a disk from the new image. An existing disk boots the desktop installed on that disk.

The translucent button on the right edge of the desktop opens the UbuntuVM controls panel. Use **Session** to reconnect to the desktop, minimize the app, or shut down Ubuntu. In full-screen mode, this section can also show the Android system bars.

New UbuntuVM disks also let `ubuntu` shut down from the GNOME system menu without a password. For an existing UbuntuVM disk that prompts for a password, run this once in the Ubuntu terminal.

```sh
sudo tee /etc/polkit-1/rules.d/49-ubuntuvm-poweroff.rules >/dev/null <<'EOF'
polkit.addRule(function(action, subject) {
    if (subject.user === "ubuntu" && action.id === "org.freedesktop.login1.power-off") {
        return polkit.Result.YES;
    }
});
EOF
```

With a mouse or trackpad, the pointer uses Ubuntu's cursor shape over the desktop and the Android cursor over the VM controls.

The touchscreen works as a touchpad. Swipe with one finger to move the pointer relative to its current position. Tap to left-click, double-tap to double-click, or tap with two fingers to right-click. Swipe vertically with two fingers to scroll. To select text or drag an item, tap once, then touch again and move your finger while holding it down.

To type with the Android keyboard, select the text field in Ubuntu and choose **Show keyboard** in the VM controls. Choose **Hide keyboard** to restore the full desktop area.

Copy and paste plain text normally between Android, the Ubuntu desktop, and separate Ubuntu app windows. UbuntuVM syncs Unicode and multiline text automatically. If you copy in another Android app, the text becomes available in Ubuntu as soon as an UbuntuVM window receives focus, because Android restricts background clipboard reads.

New UbuntuVM disks include TigerVNC 1.16.2. To enable the clipboard on an existing Ubuntu 24.04 disk, copy [install-tigervnc.sh](build-ubuntu/install-tigervnc.sh) into Ubuntu and run these commands in the guest terminal. Then shut down Ubuntu and start it again.

```sh
sudo apt update
sudo sh install-tigervnc.sh
```

The Android UML services build uses the standalone `contrib/vhost-user-gpu` code from QEMU 11.1.3 for graphics and libslirp 4.9.7 for networking. It also pins Pixman 0.46.4, virglrenderer 1.3.0, and NDK r30. Android extracts the UML executables and launcher at installation.

## Open an Ubuntu app in its own window

Choose **Ubuntu apps** on the UbuntuVM start screen to start Ubuntu and open the app list. If Ubuntu is running, open the controls panel at the right edge and choose **Ubuntu apps**. Search for an app by name or desktop entry ID and tap it to start it in its own Android task. UbuntuVM requests a resizable window where Android supports it, including in DeX. If One UI opens the app full screen, open **Recents**, tap the icon above its card, and choose **Open in pop-up view**.

To pin an app icon, tap **+** next to an app in **Ubuntu apps** and confirm in your launcher. In launchers that offer shortcuts in the widget picker, you can also select **Ubuntu app shortcut** and choose an app. The launcher displays the app name and icon on the Home screen. Tap the icon to open the app in its own window. UbuntuVM starts Ubuntu automatically when needed or uses the current session and brings an existing app window forward.

UbuntuVM uses its own icon when the guest cannot supply an app icon. For an existing disk with app windows already enabled, update `app-windows.py` and install the GTK introspection package using the instructions below to get the Ubuntu app icons.

The guest service reads the desktop entries visible to the Ubuntu user through GIO. It includes entries with an `Exec` command so it can launch them in X11.

To resize a floating window in One UI, drag its outer edge. Drag the handle at the top to move it. UbuntuVM requests the new size from the guest. The X11 desktop and the application's size hints can limit its dimensions.

On a new guest disk with VirGL and Android hardware buffers, up to three apps can stream from the GNOME X11 desktop into separate Android windows at the same time. Each stream has its own buffer pool and shares the desktop's X11 session and clipboard. Dialogs and menus are composed within each application window's bounds. Older guest disks, apps opened while all hardware slots are occupied, and apps that cannot start a hardware stream use a separate X11 session with TigerVNC and Openbox. Reopen an app to try hardware streaming when a slot becomes free. Firefox uses a separate profile at `~/.mozilla/firefox/ubuntuvm-window`. Use **Quit Ubuntu app** from the window's controls or quit through the Linux app to give it a chance to save its work.

Updating the APK preserves the existing guest disk. Three hardware streams require the updated guest window broker and helper included in the new disk image.

New UbuntuVM disks include the window service. To enable it on your existing Ubuntu 24.04 disk, copy [app-windows.py](build-ubuntu/files/usr/local/libexec/ubuntuvm/app-windows.py) and [ubuntuvm-app-windows.service](build-ubuntu/files/etc/systemd/system/ubuntuvm-app-windows.service) into Ubuntu, and run the following from the directory where you saved them. Use the updated UbuntuVM APK and restart Ubuntu if you installed the service while running an earlier APK.

```sh
sudo apt update
sudo apt install --no-install-recommends openbox wmctrl python3-gi gir1.2-gtk-3.0 x11-utils xauth dbus-x11
sudo install -m 0644 app-windows.py /usr/local/libexec/ubuntuvm/app-windows.py
sudo install -m 0644 ubuntuvm-app-windows.service /etc/systemd/system/
sudo systemctl enable ubuntuvm-app-windows.service
sudo systemctl restart ubuntuvm-app-windows.service
```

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
docker build -t ubuntuvm-host-qemu -f build-ubuntu/Dockerfile.smoke build-ubuntu
docker run --rm --network none --mount "type=bind,source=$($PWD.Path),target=/src,readonly" ubuntuvm-host-qemu python3 /src/build-ubuntu/smoke.py /src/build/ubuntu-runtime
```

The smoke test boots a temporary copy of the disk image, checks GNOME frames and the cursor from QEMU's virtio-gpu display, opens and closes the calendar with mouse and keyboard input, and shuts down the guest through QMP. Use `--legacy` to exercise the TigerVNC desktop path or `--app-windows` to verify separate app displays, resize, and keyboard-driven close. On a Linux build host with Python 3 and `qemu-system-aarch64`, run the test directly with `python3 build-ubuntu/smoke.py build/ubuntu-runtime`.

## UML compatibility probe

The probe is a separate Android app, `dev.ubuntuvm.umlprobe`. It boots an ARM64 User-Mode Linux kernel with a temporary initramfs and reports whether the guest can fork, execute a child process, and shut down cleanly. The probe kernel uses 16 KiB pages with host filesystem access and networking disabled.

Build the runtime on x86_64 Linux with Android NDK r30, Git, Make, bc, Bison, Flex, cpio, Python 3, and the ELF and OpenSSL development libraries. Put the kernel work directory on a Linux filesystem.

```sh
NDK=/opt/android-ndk-r30 bash build-uml/build-probe.sh /tmp/ubuntuvm-uml-work
```

Build the Android app from the repository root.

```powershell
.\gradlew.bat :uml-probe:assembleDebug -PwithUmlProbe=true
```

Install `uml-probe/build/outputs/apk/debug/uml-probe-debug.apk` on an ARM64 Android device, open **UbuntuVM UML Probe**, and select **Run UML probe**. The app shows the result and the end of the kernel log.

The build checks out the pinned ARM64 UML source and applies the guest RAM patch in `build-uml/android-physmem.patch`, adapted from Podroid under GPL-2.0. [Pinned ARM64 UML kernel source](https://github.com/zalexdev/linux-um-arm64/tree/32e5e10b81d8882bdaf77b71e4106a941840c750)

## UML runtime

The UML supervisor starts the ARM64 kernel, attaches the guest Ethernet socket directly to libslirp, and connects the guest's virtio-gpu device to the graphics service over a private vhost-user socket. The graphics service uses virglrenderer with Android EGL and OpenGL ES when it can initialize a GLES 3 context. It advertises the 2D feature set if EGL initialization fails. On supported devices, VirGL blits changed regions into a pool of Android hardware buffers for SurfaceFlinger to display. The service uses a shared-memory framebuffer for 2D and when hardware buffer output is unavailable. Check Android logs for `UML VirGL scanout: using AHardwareBuffer` to see when the graphics service selects this path.

UbuntuVM starts the UML desktop with 4 GiB of guest RAM and four virtual CPUs. If UML falls back to ptrace, it runs with one CPU. The management console requests an orderly shutdown through the guest's `/sbin/poweroff`.

### Firefox graphics and video on UML

In Firefox `about:support`, check that **Compositing** shows `WebRender` and that the renderer contains `virgl`. Xorg uses Mesa to drive VirGL. Android logs the actual OpenGL ES renderer under `UML VirGL renderer`.

Firefox launched from the Ubuntu menu or as `firefox` in the terminal uses the guest's private FFmpeg 6.1.5 build on UML. It forwards eligible 8-bit H.264, VP8, VP9, and AV1 packets to Android over `/dev/dri/ubuntuvm-codec`. Android selects a hardware MediaCodec decoder and returns YUV420 frames. If no compatible session opens, FFmpeg uses its software decoder. Firefox can also select its own decoder for a stream. The guest policy defaults `media.ffvpx.enabled` to `false` so FFmpeg can handle VP8 and VP9. The browser's RDD sandbox stays enabled. Check Android `logcat -s UbuntuVM` for `UML MediaCodec` and a vendor codec name to confirm the video path. The bridge returns CPU-accessible frames, so Firefox's VA-API status does not identify it.

The Android app keeps an existing Ubuntu disk on update. For an existing virtio-gpu disk, install the guest package from within Ubuntu and restart the VM so Xorg picks up its new configuration. If `apt` prompts about `20-ubuntuvm.conf`, select the package version to enable Xorg acceleration.

```sh
sudo apt install ./ubuntuvm-acceleration_0.1_arm64.deb
```

To reproduce that package on Ubuntu 24.04, use an ARM64 build machine or the `aarch64-linux-gnu` cross-toolchain. On a newer x86-64 build host, set `FFMPEG_SYSROOT` to the extracted Ubuntu 24.04 `libc6-arm64-cross` and `libc6-dev-arm64-cross` packages. The FFmpeg build uses the upstream LGPL 2.1-or-later release and the local patches in `build-ubuntu`.

```sh
sh build-ubuntu/build-mediacodec-ffmpeg.sh /tmp/ubuntuvm-guest-ffmpeg
sh build-ubuntu/package-acceleration.sh /tmp/ubuntuvm-guest-ffmpeg build/ubuntuvm-acceleration_0.1_arm64.deb
```

### Firefox tab crashes fixed in ARM64 UML

Before applying the local kernel patch, Firefox 161 could open its main window under ARM64 UML but display **Tab crash reporter** when loading a page. The failure reproduced on Android with a fresh Firefox profile and a local HTML page, including in headless mode.

On Android, `strace` showed the Firefox content process receiving `SIGSYS` with `si_code=SYS_SECCOMP` during `openat`, then calling `exit_group(1)`. An independent seccomp test on the same device reported `si_call_addr=0x6004b1a0` and a saved guest program counter of `0x2732e4`. The kernel symbol map placed `0x6004b1a0` inside UML's `switch_threads`. ARM64 UML defines `KSTK_EIP` using the kernel's saved context-switch state. `force_sig_seccomp` uses that value for `si_call_addr`. Firefox's handler checks that the reported address matches the saved program counter and terminates the content process on a mismatch. [ARM64 UML register definitions](https://github.com/zalexdev/linux-um-arm64/blob/32e5e10b81d8882bdaf77b71e4106a941840c750/arch/arm64/um/asm/processor.h#L43), [Firefox SIGSYS handler](https://github.com/mozilla/gecko-dev/blob/master/security/sandbox/chromium/sandbox/linux/seccomp-bpf/trap.cc#L155-L185)

UbuntuVM applies a patch that reads the saved guest program counter from the task's user registers when reporting a seccomp trap. On Android with the patched kernel, the signal address matched the saved guest program counter. Firefox 161 captured a headless screenshot and ran JavaScript in two X11 tabs with the default sandbox settings. [UbuntuVM kernel patch](build-uml/arm64-guest-instruction-pointer.patch), [GPL-2.0 ARM64 UML port](https://github.com/zalexdev/linux-um-arm64)

## Podroid code

A local reference copy of ExTV/Podroid v1.3.0 is kept in the Git-ignored `.reference/Podroid` directory. The RFB message encoding functions in `RfbMessages.java` are adapted from `VncClient.kt`. `RfbMessages.java` records their origin and license. The full license text is in `LICENSES/GPL-2.0.txt`. [Original Podroid source](https://github.com/ExTV/Podroid/blob/v1.3.0/app/src/main/java/com/excp/podroid/x11/VncClient.kt)

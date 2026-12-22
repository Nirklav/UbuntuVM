# UbuntuVM

UbuntuVM is a standalone Android app that runs Ubuntu 24.04 with the GNOME desktop locally on ARM64 Android devices (built and tuned for the Galaxy Z Fold8 and Samsung DeX) using ARM64 User-Mode Linux (UML).

The app manages an ARM64 UML kernel (configurable RAM and vCPUs, defaulting to 4 GiB / 4 vCPUs), a standalone `vhost-user-gpu` + `virglrenderer` graphics service rendering into Android hardware buffers, `libslirp` networking with optional TCP port forwarding, bidirectional audio and microphone forwarding, and TigerVNC for X11 input and clipboard sync. See [ARCHITECTURE.md](ARCHITECTURE.md) and [BENCHMARKS.md](BENCHMARKS.md) for technical details.

## Screenshots

| Start screen | Ubuntu GNOME desktop |
| --- | --- |
| ![Start screen](docs/screenshots/start.png) | ![Ubuntu GNOME desktop](docs/screenshots/desktop.png) |

| Controls panel | Separate app windows |
| --- | --- |
| ![Controls panel](docs/screenshots/controls.png) | ![Apps list](docs/screenshots/apps.png) |

## Usage

- **Controls & session**: Tap the translucent tab on the right edge to open controls (toggle **Audio** and **Mic**, switch input modes, hide system bars, reboot, shut down, or force stop). On GNOME disks, `ubuntu` can also shut down from the GNOME system menu without a password.
- **VM settings**: Configure guest RAM (1–16 GiB), vCPU count, and TCP port forwarding from the start screen before booting Ubuntu.
- **Display profiles**: Set Ubuntu resolution and UI scale per screen (cover, unfolded, DeX / external display). At 1920 × 1200, the virtual display offers 60, 90, and 120 Hz (configurable in Ubuntu **Settings → Displays**).
- **Input & clipboard**: The touchscreen acts as a touchpad by default (one-finger move/tap, two-finger tap for right-click, two-finger vertical scroll, tap-and-hold-drag to drag), or switch to **Use direct touch** in controls. Toggle the Android keyboard at the bottom right and enable **Show extra keys** for `Esc`, `Tab`, `Ctrl`, and `Alt`. Plain text clipboard syncs automatically between Android and Ubuntu.
- **Separate app windows**: Open **Apps** from the start screen or controls to launch Linux apps in their own resizable Android windows (including DeX and One UI pop-up view), or tap **+** to pin a Home screen shortcut. Up to three apps stream with VirGL hardware acceleration; additional apps fall back to TigerVNC + Openbox.
- **File sharing**: Share files from Android apps to **UbuntuVM** to save them in `~/Downloads/Android`. To send files back to Android, open **Share files** in the controls panel.
- **Disk management**: When Ubuntu is shut down, open **Disk** on the start screen to expand the disk image, export a compressed `.img.gz` backup, or stage and restore a backup atomically on the next boot.
- **Updating an existing disk**: Shut down Ubuntu, install the new APK, and press **Start**. UbuntuVM automatically updates its bundled `ubuntuvm-guest-integration` package offline while keeping your home directory, installed apps, and local `/etc/systemd/system` overrides or drop-ins (`sudo systemctl edit <unit>`).
- **Firefox**: Mozilla's signed APT repository is preconfigured—install with `sudo apt update && sudo apt install firefox`. Hardware MediaCodec video decoding can be enabled per session with `UBUNTUVM_MEDIACODEC=1 firefox` (or via a systemd drop-in on `ubuntuvm-app-windows.service` for separate app windows).

## Build

### Prerequisites

- **Windows host**: Android SDK Platform 36.1, Build Tools 36.0.0, and JDK 17+.
- **WSL (`UbuntuVM-Build`, x86_64)**:
  - Guest runtime: `gcc-aarch64-linux-gnu`, QEMU user-mode with ARM64 `binfmt_misc`, `cpio`, `e2fsprogs`, `make`, `patch`, `curl`, `xz-utils`, `ubuntu-keyring`.
  - UML kernel & native services: Android NDK r30 (`/opt/android-ndk-r30`), Git, Make, `bc`, Bison, Flex, Python 3, `libelf-dev`, `libssl-dev`, and cross-built dependencies under `/opt/android-deps` (see `build-uml/android-services/build-android-dependencies.sh` and `build-android-virgl.sh`).

Open the build VM from PowerShell at the repository root:

```powershell
wsl -d UbuntuVM-Build -u root
```

### 1. Guest disk and boot archive (`build/ubuntu-runtime`)

```sh
test -e /proc/sys/fs/binfmt_misc/qemu-aarch64 || \
    cat /usr/lib/binfmt.d/qemu-aarch64.conf > /proc/sys/fs/binfmt_misc/register
bash build-ubuntu/rebuild-runtime.sh build/ubuntu-runtime /path/to/pristine-runtime
```

This builds `system.img.gz`, `integration.cpio.gz`, and `runtime.sha256` together (increment [build-ubuntu/integration-version](build-ubuntu/integration-version) when changing the guest integration package).

### 2. Android UML graphics & networking services (`build/qemu-android`)

Point `QEMU_SOURCE` to a clean QEMU 11.1.3 tree:

```sh
export PATH=/opt/android-ndk-r30/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH
QEMU_SOURCE=/path/to/qemu-11.1.3 UML_OUTPUT="$PWD/build/qemu-android" \
    sh build-uml/android-services/build-android-uml-services.sh
```

### 3. UML desktop kernel & supervisor (`build/uml-desktop`)

Use a work directory on the Linux filesystem:

```sh
NDK=/opt/android-ndk-r30 bash build-uml/build-probe.sh /tmp/ubuntuvm-uml-work desktop
```

### 4. Android APK (Windows)

Debug APK (`app/build/outputs/apk/debug/app-debug.apk`) and lint:

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug -PwithVm=true
```

Omit `-PwithVm=true` to build a UI-only APK for an x86_64 emulator.

Signed release APK (`app/build/outputs/apk/release/app-release.apk`):

```powershell
.\gradlew.bat :app:assembleRelease -PwithVm=true `
    "-Pandroid.injected.signing.store.file=$env:USERPROFILE\.android\debug.keystore" `
    "-Pandroid.injected.signing.store.password=android" `
    "-Pandroid.injected.signing.key.alias=androiddebugkey" `
    "-Pandroid.injected.signing.key.password=android"
```

Install the APK on an ARM64 device running Android 11+ and tap **Start**.

## Testing & UML probe

- **Guest smoke test** (inside `UbuntuVM-Build` with `qemu-system-aarch64`):
  ```sh
  python3 build-ubuntu/smoke.py build/ubuntu-runtime --files
  ```
  Optional flags: `--legacy`, `--app-windows`, `--display-profiles`.

- **UML compatibility probe** (`dev.ubuntuvm.umlprobe` — minimal standalone app that tests ARM64 UML boot/fork/shutdown on a device):
  ```sh
  NDK=/opt/android-ndk-r30 bash build-uml/build-probe.sh /tmp/ubuntuvm-uml-work
  ```
  ```powershell
  .\gradlew.bat :uml-probe:assembleDebug -PwithUmlProbe=true
  ```
  Outputs `build/uml-android` and `uml-probe/build/outputs/apk/debug/uml-probe-debug.apk`.

## License and third-party projects

UbuntuVM — standalone Android app running Ubuntu with the GNOME desktop via ARM64 User-Mode Linux.
Copyright (C) 2026 Anton Ohol

UbuntuVM is licensed under the GNU General Public License v3.0 or later. See [LICENSE](LICENSE).

Kernel patches and UML kernel drivers under `build-uml/` (`android-physmem.patch`, `codec-*.c`, `vsync-*.c`, `vsync-shm.h`) are licensed under GPL-2.0-only to match the Linux kernel. See [LICENSES/GPL-2.0.txt](LICENSES/GPL-2.0.txt). Individual source files with other compatible licenses (`GPL-2.0-or-later`, `LGPL-2.1-or-later`, `MIT`) record their SPDX identifier in their file header.

UbuntuVM builds on and bundles components from the following projects:

- [ARM64 User-Mode Linux (`zalexdev/linux-um-arm64`)](https://github.com/zalexdev/linux-um-arm64) — Linux kernel UML port (GPL-2.0-only).
- [Podroid (`ExTV/Podroid` v1.3.0)](https://github.com/ExTV/Podroid/tree/v1.3.0) — origin of the guest physical memory patch adapted in [build-uml/android-physmem.patch](build-uml/android-physmem.patch) (GPL-2.0-only).
- [QEMU](https://www.qemu.org/) (11.1.3, `contrib/vhost-user-gpu`) — standalone virtio-gpu graphics service (GPL-2.0-or-later).
- [virglrenderer](https://gitlab.freedesktop.org/virgl/virglrenderer) (1.3.0) — VirGL 3D rendering backend (MIT).
- [libepoxy](https://github.com/anholt/libepoxy) (1.5.10) — OpenGL/EGL function pointer management (MIT).
- [Pixman](https://www.pixman.org/) (0.46.4) — pixel manipulation library (MIT).
- [GLib](https://gitlab.gnome.org/GNOME/glib) (2.88.4), [proxy-libintl](https://github.com/frida/proxy-libintl) (0.5), [libffi](https://github.com/libffi/libffi) (3.5.2), and [PCRE2](https://github.com/PCRE2Project/pcre2) (10.49) — static dependencies of the Android UML services (LGPL-2.1-or-later / MIT / BSD-3-Clause).
- [libslirp](https://gitlab.freedesktop.org/slirp/libslirp) (4.9.7) — user-mode TCP/IP networking stack (BSD-3-Clause).
- [FFmpeg](https://ffmpeg.org/) (6.1.5, LGPL build) — private guest video decoding bridge (LGPL-2.1-or-later).
- [TigerVNC](https://tigervnc.org/) (1.16.2) — X11 input, clipboard, and legacy framebuffer server (GPL-2.0-or-later).
- [Ubuntu 24.04 LTS](https://ubuntu.com/) — guest root filesystem, GNOME desktop, Mesa, Xorg, and system packages (various open-source licenses).
- [AndroidX AppCompat](https://developer.android.com/jetpack/androidx/releases/appcompat) and [Material Components for Android](https://github.com/material-components/material-components-android) — Android UI libraries (Apache-2.0).

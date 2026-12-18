# UbuntuVM

UbuntuVM is a standalone Android app that runs Ubuntu with the GNOME desktop locally on the Galaxy Z Fold8 using ARM64 User-Mode Linux (UML), with Samsung DeX support as a project goal.

An Android foreground service manages UML. On a disk built with virtio-gpu support, Xorg drives the virtual display and UML sends changed pixels through a shared framebuffer. TigerVNC forwards keyboard and pointer events to X11 and also sends frames on older disks. Ubuntu accesses the internet through libslirp and receives the current time and available IPv4 DNS servers from Android at boot.

Guest integration 6 loads `input-only.so` in `ubuntuvm-input.service` to suppress TigerVNC's XDamage subscription. Without it, TigerVNC 1.16 reads changed screen regions even when the RFB client only needs input and clipboard events. Keep this library scoped to that service. When updating TigerVNC, check that dragging on the GNOME desktop no longer generates repeated full-screen `TRANSFER_FROM_HOST_3D` commands from Xorg. Initial capture when the screen size changes can still trigger readback.

Guest integration 7 loads `dri3-ring.so` in `org.gnome.Shell@x11.service` through a systemd user drop-in. It holds the `PresentIdleNotify` for the previous flipped pixmap until a third pixmap is presented, turning Mesa's DRI3 back-buffer selection from `A -> B -> A` into a three-buffer `A -> B -> C -> A` ring so Android SurfaceFlinger can release frames without extra preservation copies or `glClientWaitSync` stalls. Keep this library scoped to `org.gnome.Shell@x11.service`.

## Build

- Android SDK Platform 36.1, Build Tools 36.0.0, and JDK 17 or later.
- The dedicated x86_64 `UbuntuVM-Build` VM. The guest rebuild uses `gcc-aarch64-linux-gnu`, QEMU user-mode with ARM64 binfmt support, `cpio`, `e2fsprogs`, `make`, `patch`, `curl`, `xz-utils`, and `ubuntu-keyring`. The UML kernel build uses Android NDK r30, Git, Make, bc, Bison, Flex, Python 3, and the ELF and OpenSSL development libraries.

Open the build VM from PowerShell and change to the repository root.

```powershell
wsl -d UbuntuVM-Build -u root
```

Rebuild the guest disk and boot archive together from a pristine UbuntuVM Ubuntu 24.04 GNOME runtime. Keep the seed's `system.img.gz`, `integration.cpio.gz`, `kernel`, `initrd`, and `runtime.sha256` (when present) together. The script uses `build/ubuntu-runtime` as both seed and output by default. Pass a separate seed directory as the second argument to keep the previous artifacts for upgrade testing. The rebuild cross-compiles the checked-out window streamer and the patched FFmpeg release against signed Ubuntu 24.04 ARM64 packages in a temporary sysroot. It needs network access to the Ubuntu ports archive and ffmpeg.org.

```sh
test -e /proc/sys/fs/binfmt_misc/qemu-aarch64 || \
    cat /usr/lib/binfmt.d/qemu-aarch64.conf > /proc/sys/fs/binfmt_misc/register
bash build-ubuntu/rebuild-runtime.sh build/ubuntu-runtime /path/to/pristine-runtime
```

Build the Android graphics and networking services in the same VM. `QEMU_SOURCE` points to a clean QEMU 11.1.3 source tree because the build applies the local graphics patches. The VM keeps the cross-built dependencies under `/opt/android-deps`.

```sh
export PATH=/opt/android-ndk-r30/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH
QEMU_SOURCE=/path/to/qemu-11.1.3 UML_OUTPUT="$PWD/build/qemu-android" \
    sh build-uml/android-services/build-android-uml-services.sh
```

Build the UML desktop runtime from the repository root with a work directory on the VM's Linux filesystem.

```sh
NDK=/opt/android-ndk-r30 bash build-uml/build-probe.sh /tmp/ubuntuvm-uml-work desktop
```

Assemble the app and run lint from the repository root on Windows.

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug -PwithVm=true
```

`-PwithUml=true` is an alias for `-PwithVm=true`. To check the interface on an x86_64 emulator, build `:app:assembleDebug` without either flag.

For final use, build the release APK with the existing Android debug keystore. The signed file is `app/build/outputs/apk/release/app-release.apk`.

```powershell
.\gradlew.bat :app:assembleRelease -PwithVm=true `
    "-Pandroid.injected.signing.store.file=$env:USERPROFILE\.android\debug.keystore" `
    "-Pandroid.injected.signing.store.password=android" `
    "-Pandroid.injected.signing.key.alias=androiddebugkey" `
    "-Pandroid.injected.signing.key.password=android"
```

Install `app/build/outputs/apk/debug/app-debug.apk` on an ARM64 device running Android 11 or later and select **Start**. On first launch, the app extracts the disk image, boots Ubuntu, and opens the Ubuntu GNOME session on Xorg. The Ubuntu disk is saved between sessions.

The app keeps its `dev.ubuntuvm.app` application ID and uses the existing disk at `files/vm/system.img`. If an earlier combined build created only `files/uml/system.img`, UbuntuVM moves that disk to `files/vm/system.img`. If both disks exist, UbuntuVM opens `files/vm/system.img` and leaves the other disk at `files/uml/system.img`.

The Android UML services build uses the standalone `contrib/vhost-user-gpu` code from QEMU 11.1.3 for graphics and libslirp 4.9.7 for networking. It also pins Pixman 0.46.4, virglrenderer 1.3.0, and NDK r30. Android extracts the UML executables and launcher at installation.

## Update an existing Ubuntu disk

Shut down Ubuntu, install the new APK over your existing UbuntuVM installation, then choose **Start**. On UbuntuVM's Ubuntu 24.04 GNOME disks, the app installs the integration package bundled with the APK before starting the desktop. The guest keeps its disk, home directory, installed apps, and locally edited package configuration. The package updates the UbuntuVM display, input, networking, app-window, file transfer and Firefox integration together. It installs required bundled dependencies offline when missing. Ubuntu and application updates still use APT as usual.

UbuntuVM systemd defaults live under `/usr/lib/systemd/system`. An update moves recognized stock units out of `/etc/systemd/system` and keeps local full-unit overrides, masks, and drop-ins there. Full-unit overrides take precedence over the updated defaults. Use `sudo systemctl edit <unit>` to customize individual settings and receive future changes to the rest of the unit.

The controls panel shows **Guest integration** and its installed version. If startup fails, open **Startup log** on the error screen. The next start retries an incomplete integration update. Legacy Xfce disks keep their existing desktop and boot with their existing integration.

For VM builds, the guest build exports `integration.cpio.gz` beside `system.img.gz` in `build/ubuntu-runtime`. Gradle checks both staged assets against the checksum manifest produced by the same guest build. The boot archive carries the `ubuntuvm-guest-integration` Debian package, which is also installed in newly built guest images. Increment [integration-version](build-ubuntu/integration-version) when publishing a guest integration change.

The translucent button on the right edge of the desktop opens the UbuntuVM controls panel. Use **Session** to reconnect to the desktop, minimize the app, or shut down Ubuntu. In full-screen mode, this section can also show the Android system bars.

On supported GNOME disks, the `ubuntu` user can also shut down from the GNOME system menu without a password.

With a mouse or trackpad, the pointer uses Ubuntu's cursor shape over the desktop and the Android cursor over the VM controls.

In **Display profile**, set the Ubuntu resolution and interface scale offered by GNOME. UbuntuVM saves the settings for the current screen and restores them when you return to it. The cover screen, unfolded screen, and DeX or external display each have a profile. Choose **Guest default** to clear a saved profile.

At 1920 × 1200 the UML virtual monitor offers 60, 90 and 120 Hz. When switching to this resolution, the guest normally picks 120 Hz. You can change the refresh rate in Ubuntu **Settings → Displays**. The Android profile saves only resolution and scale.

The touchscreen works as a touchpad by default. Swipe with one finger to move the pointer relative to its current position. Tap to left-click, double-tap to double-click, or tap with two fingers to right-click. Swipe vertically with two fingers to scroll. To select text or drag an item, tap once, then touch again and move your finger while holding it down. Choose **Use direct touch** in the controls to click and drag at the point you touch.

The keyboard button at the bottom right toggles the Android keyboard. Choose **Show extra keys** in the controls for **Esc**, **Tab**, **Ctrl**, and **Alt**. Tap **Ctrl** or **Alt** again to release it. The input settings also apply in separate Ubuntu app windows.

Copy and paste plain text normally between Android, the Ubuntu desktop, and separate Ubuntu app windows. UbuntuVM syncs Unicode and multiline text automatically. If you copy in another Android app, the text becomes available in Ubuntu as soon as an UbuntuVM window receives focus, because Android restricts background clipboard reads.

## Share files between Android and Ubuntu

In an Android app, select one or more files, choose **Share**, then select **UbuntuVM**. Confirm the copy. UbuntuVM can start Ubuntu for you and saves the files in `~/Downloads/Android`. When a filename already exists, UbuntuVM adds a numeric suffix to the new copy.

To send a file to Android, open the UbuntuVM controls panel and choose **Share files**. Browse the Ubuntu home folder and tap a file to open the Android share sheet. File exchange uses the current integration on UbuntuVM Ubuntu 24.04 GNOME disks.

## Expand, export, or restore the Ubuntu disk

Shut down Ubuntu and open **Disk** on the start screen. The menu shows the disk's capacity. **Expand disk** increases that capacity and Ubuntu grows its filesystem during the next boot. The image uses additional Android storage as Ubuntu writes data.

**Export backup** saves the entire disk as a compressed `.img.gz` file to the Android location you choose. **Restore backup** checks and stages an UbuntuVM backup from the Android file picker. The next start boots the staged disk and commits the restore when Ubuntu reaches the desktop. If that boot fails or is interrupted, the following start uses the previous disk. Keep enough free space on Android for both images until the restore completes.

## Open an Ubuntu app in its own window

Choose **Apps** on the UbuntuVM start screen to start Ubuntu and open the app list. If Ubuntu is running, open the controls panel at the right edge and choose **Apps**. Search for an app by name or desktop entry ID and tap it to start it in its own Android task. UbuntuVM requests a resizable window where Android supports it, including in DeX. If One UI opens the app full screen, open **Recents**, tap the icon above its card, and choose **Open in pop-up view**.

To pin an app icon, tap **+** next to an app in **Apps** and confirm in your launcher. In launchers that offer shortcuts in the widget picker, you can also select **Ubuntu app shortcut** and choose an app. The launcher displays the app name and icon on the Home screen. Tap the icon to open the app in its own window. UbuntuVM starts Ubuntu automatically when needed or uses the current session and brings an existing app window forward.

UbuntuVM uses its own icon when the guest cannot supply an app icon.

The guest service reads the desktop entries visible to the Ubuntu user through GIO. It includes entries with an `Exec` command so it can launch them in X11.

To resize a floating window in One UI, drag its outer edge. Drag the handle at the top to move it. UbuntuVM requests the new size from the guest. The X11 desktop and the application's size hints can limit its dimensions.

With the current guest integration, VirGL, and Android hardware buffers, up to three apps can stream from the GNOME X11 desktop into separate Android windows at the same time. Each stream has its own buffer pool and shares the desktop's X11 session and clipboard. Dialogs and menus are composed within each application window's bounds. Apps opened while all hardware slots are occupied and apps that cannot start a hardware stream use a separate X11 session with TigerVNC and Openbox. Reopen an app to try hardware streaming when a slot becomes free. Firefox uses a separate profile at `~/.mozilla/firefox/ubuntuvm-window`. Use **Quit Ubuntu app** from the window's controls or quit through the Linux app to give it a chance to save its work.

## Install Firefox

The guest integration includes Mozilla's signed APT repository. In the Ubuntu terminal, run these commands to install Firefox and receive updates through APT.

```sh
sudo apt update
sudo apt install firefox
```

The guest uses the ARM64 Firefox DEB from Mozilla. [Mozilla installation guide](https://support.mozilla.org/en-US/kb/install-firefox-linux)

## Test the guest on a PC

Run this command from the repository root inside `UbuntuVM-Build` with Python 3 and `qemu-system-aarch64`.

```sh
python3 build-ubuntu/smoke.py build/ubuntu-runtime --files
```

The smoke test boots a temporary copy of the disk image, checks GNOME frames and the cursor from QEMU's virtio-gpu display, opens and closes the calendar with mouse and keyboard input, and shuts down the guest through QMP. `--files` also checks both directions of file exchange. Use `--legacy` to exercise the TigerVNC desktop path, `--app-windows` to verify separate app displays and resize, or `--display-profiles` to verify guest resolution and interface scale changes.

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

The UML supervisor starts the ARM64 kernel, attaches the guest Ethernet socket directly to libslirp, and connects the guest's virtio-gpu device to the graphics service over a private vhost-user socket. The graphics service uses virglrenderer with Android EGL and OpenGL ES when it can initialize a GLES 3 context. It advertises the 2D feature set if EGL initialization fails. For compatible desktop scanouts, VirGL renders directly into Android hardware buffers for SurfaceFlinger. The first direct frame logs `UML VirGL scanout: direct EGLImage`. Other scanouts and individual windows use a GPU copy into a separate hardware buffer. Rebuild the Android virglrenderer dependency with `build-uml/android-services/build-android-virgl.sh` before rebuilding the graphics service so it includes the scanout write guard. The service uses a shared-memory framebuffer for 2D and when hardware buffer output is unavailable. Check Android logs for `UML VirGL scanout: using AHardwareBuffer` to see when the graphics service selects this path.

During a mode change the graphics service can import two sets of three EGLImages while keeping at most three desktop frames outstanding. If the guest starts writing to a displayed texture, the service preserves its pixels in a replacement buffer before allowing the write. It can reuse an orphaned buffer once Android releases it. A direct submission can therefore involve a GPU copy. If replacement fails, the write guard can still detach the texture and use the copy path.

After a temporary detachment, the next guarded write tries to restore EGLImage storage from the private texture. Further attempts are limited to once per second per resource. Shader image bindings and implicit multisampling can bypass the write guard, so those resources stay on the copy path for the rest of their lifetime.

UbuntuVM starts the UML desktop with 4 GiB of guest RAM and four virtual CPUs. If UML falls back to ptrace, it runs with one CPU. The management console requests an orderly shutdown through the guest's `/sbin/poweroff`.

### Firefox graphics and video on UML

In Firefox `about:support`, check that **Compositing** shows `WebRender` and that the renderer contains `virgl`. Xorg uses Mesa to drive VirGL. Android logs the actual OpenGL ES renderer under `UML VirGL renderer`.

Firefox uses software video decoding by default on UML. To try Android MediaCodec from an Ubuntu terminal, quit Firefox and start it with `UBUNTUVM_MEDIACODEC=1 firefox`. When the codec device and bundled libraries are available, the launcher selects UbuntuVM's private FFmpeg 6.1.5 build. It forwards eligible 8-bit H.264, VP8, VP9, and AV1 packets to Android over `/dev/dri/ubuntuvm-codec`. Android selects a hardware MediaCodec decoder and returns YUV420 frames. If no compatible session opens, FFmpeg uses its software decoder. Firefox can also select its own decoder for a stream. The guest policy defaults `media.ffvpx.enabled` to `false` so FFmpeg can handle VP8 and VP9. The browser's RDD sandbox stays enabled. Check Android `logcat -s UbuntuVM` for `UML MediaCodec` and a vendor codec name to confirm that the bridge opened a decoder. [Firefox playback benchmarks](BENCHMARKS.md#firefox-playback)

For Firefox opened from UbuntuVM's separate app windows, run `sudo systemctl edit ubuntuvm-app-windows.service` inside Ubuntu and add this drop-in.

```ini
[Service]
Environment=UBUNTUVM_MEDIACODEC=1
```

Close any separate app windows, run `sudo systemctl restart ubuntuvm-app-windows.service`, and reopen Firefox from UbuntuVM. Remove the line from the drop-in and restart the service to restore the software default.

The guest integration package includes the Xorg configuration and the private FFmpeg build. The FFmpeg build uses the upstream LGPL 2.1-or-later release and the local patches in `build-ubuntu`.

### Firefox tab crashes fixed in ARM64 UML

Before applying the local kernel patch, Firefox 161 could open its main window under ARM64 UML but display **Tab crash reporter** when loading a page. The failure reproduced on Android with a fresh Firefox profile and a local HTML page, including in headless mode.

On Android, `strace` showed the Firefox content process receiving `SIGSYS` with `si_code=SYS_SECCOMP` during `openat`, then calling `exit_group(1)`. An independent seccomp test on the same device reported `si_call_addr=0x6004b1a0` and a saved guest program counter of `0x2732e4`. The kernel symbol map placed `0x6004b1a0` inside UML's `switch_threads`. ARM64 UML defines `KSTK_EIP` using the kernel's saved context-switch state. `force_sig_seccomp` uses that value for `si_call_addr`. Firefox's handler checks that the reported address matches the saved program counter and terminates the content process on a mismatch. [ARM64 UML register definitions](https://github.com/zalexdev/linux-um-arm64/blob/32e5e10b81d8882bdaf77b71e4106a941840c750/arch/arm64/um/asm/processor.h#L43), [Firefox SIGSYS handler](https://github.com/mozilla/gecko-dev/blob/master/security/sandbox/chromium/sandbox/linux/seccomp-bpf/trap.cc#L155-L185)

UbuntuVM applies a patch that reads the saved guest program counter from the task's user registers when reporting a seccomp trap. On Android with the patched kernel, the signal address matched the saved guest program counter. Firefox 161 captured a headless screenshot and ran JavaScript in two X11 tabs with the default sandbox settings. [UbuntuVM kernel patch](build-uml/arm64-guest-instruction-pointer.patch), [GPL-2.0 ARM64 UML port](https://github.com/zalexdev/linux-um-arm64)

## Podroid code

A local reference copy of ExTV/Podroid v1.3.0 is kept in the Git-ignored `.reference/Podroid` directory. The RFB message encoding functions in `RfbMessages.java` are adapted from `VncClient.kt`. `RfbMessages.java` records their origin and license. The full license text is in `LICENSES/GPL-2.0.txt`. [Original Podroid source](https://github.com/ExTV/Podroid/blob/v1.3.0/app/src/main/java/com/excp/podroid/x11/VncClient.kt)

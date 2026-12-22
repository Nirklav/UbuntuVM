# UbuntuVM Improvement Report

For daily use on the Galaxy Z Fold8 and in Samsung DeX, focus on the remaining reliability, recovery, and desktop UX items below. Revisit guest Vulkan when there is a specific application to support.

This report draws on the repository source, Galaxy SM-F971B benchmarks, and documentation from comparable projects.

## Fixes and reliability

### P1 — Recovery and diagnostics

- **Show app output on launch failure.** Display stdout/stderr when a separate app window fails to open so users can diagnose broken launchers or missing libraries.
- **Interactive recovery console and live logs.** Expose an emergency TTY/serial console and live log streaming (beyond the static startup log already shown in Controls) to recover from broken GNOME/Wayland upgrades.
- **Reclaim freed disk space (`fstrim` / punch-hole).** Support discard or offline hole-punching on `system.img` so deleting files inside Ubuntu frees storage on Android.

## Feature and UX improvements

### P1 — Desktop and DeX UX

- **Shared folders.** Mount a user-selected Android folder (via SAF) inside Ubuntu instead of relying only on manual copy-based file sharing.
- **Image clipboard sync.** Extend clipboard synchronization beyond plain text to support images and screenshots. [Clipboard sync](app/src/main/java/dev/ubuntuvm/app/ClipboardSync.java)
- **Touchpad tuning and per-app window settings.** Add pointer speed, scroll speed, and natural scrolling options, plus per-app scale and input mode overrides.
- **Disk factory reset and MediaCodec UI toggle.** Allow resetting the disk to the bundled image without reinstalling the APK, and expose `UBUNTUVM_MEDIACODEC` as a settings toggle.
- **Runtime status in Controls.** Show active graphics mode (VirGL direct/copy/2D), RAM/disk usage, active hardware app-window slots, and MediaCodec status without requiring `logcat`.

### P2 — Nice-to-have

- **Drag and drop** for file exchange between Android apps and Ubuntu windows in DeX and multi-window mode.
- **Android notifications and media controls** bridged from GNOME D-Bus (`org.freedesktop.Notifications` and MPRIS).
- **Local snapshots or multiple disk profiles** for quick rollback before risky package or config changes.
- **IPv6 in libslirp** and **battery/charging status passthrough** to GNOME.

## Performance

### Firefox video playback

Extend Firefox playback comparisons to other codecs and resolutions. Measure latency from the MediaCodec bridge through guest rendering to see where frames miss their presentation deadlines. Use the results to assess whether any workloads benefit from enabling MediaCodec by default. [Firefox playback results](BENCHMARKS.md#firefox-playback)

### Individual app windows

The desktop already renders through VirGL and Android EGL/GLES, then passes hardware buffers to SurfaceFlinger. The individual app path composites X11 window layers into a GPU pixmap, waits on `XSync` and `VIRTGPU_WAIT`, then copies the pixmap into an Android hardware buffer. The existing presentation result of about 15 ms at p95 measures only the interval from Android buffer readiness to presentation. [Display architecture](ARCHITECTURE.md#how-a-frame-reaches-the-android-screen) · [Window frame code](build-ubuntu/window-stream.c#L288) · [Performance benchmarks](BENCHMARKS.md#galaxy-sm-f971b)

Measure input-to-presentation latency, compositor time, wait time, and pixel copy area while scrolling and resizing with one and three visible app windows. Test whether using XDamage regions to limit compositing and copies improves those workloads. Include menus, dialogs, and resize transitions in the comparison because they change which regions need repainting.

## What to borrow from comparable projects

| Project | Idea for UbuntuVM |
| --- | --- |
| Podroid | Review its startup stage reporting for clearer boot progress. [Podroid](https://github.com/ExTV/Podroid#features) |
| DroidNative | Offer per-app scale and input settings and show the application's output when its window fails to open. Android notifications and media controls are candidates for a later release. [DroidNative](https://github.com/DroidNative/DroidNativeApp#using-droidnative) |
| MagicDesk | Consider drag and drop for file exchange. [MagicDesk](https://github.com/mekhontsev/magicdesk) |

## When to prototype Vulkan

Keep VirGL as the default for GNOME and the existing app-window workloads. The Firefox benchmark points to a frame transfer cost, and the window code gives us synchronization and copy costs to measure. Both can be investigated with the current graphics backend.

For a Linux application that requires Vulkan, investigate Mesa Venus over virtio-gpu. On the Fold, verify that the Android Vulkan driver can export the required memory, that the UML virtio-gpu transport can handle blob resources and guest mappings, and that the guest can present rendered images. DroidNative's Turnip stack runs under PRoot, so its results are a useful reference for Android driver behavior. UML still needs its own guest-to-host graphics path. The prototype succeeds when the chosen application uses the hardware Vulkan driver and presents frames reliably. Use `vulkaninfo` as an initial check. [Mesa Venus requirements](https://docs.mesa3d.org/drivers/venus.html#requirements) · [QEMU virtio-gpu](https://www.qemu.org/docs/master/system/devices/virtio/virtio-gpu.html) · [DroidNative stack](https://github.com/DroidNative/DroidNativeApp#what-makes-it-work)

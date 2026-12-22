# UbuntuVM Improvement Report

For daily use on the Galaxy Z Fold8 and in Samsung DeX, prioritize audio output. Revisit guest Vulkan when there is a specific application to support.

This report draws on the repository source, Galaxy SM-F971B benchmarks, and documentation from comparable projects.

## Everyday use

**Audio output.** Route guest playback through Android so Linux apps use the phone's volume controls and current output device, including Bluetooth headphones. Playback is a useful first milestone by itself. [Podroid desktop and audio](https://github.com/ExTV/Podroid#features)

## Fixes and reliability

### P0 — Daily-use stability

- **Dynamic DNS updates on network change.** DNS servers are currently passed only once at boot (`podroid.dns=`), so switching between Wi-Fi, mobile data, or a VPN can break guest name resolution until reboot. Watch `ConnectivityManager.NetworkCallback` and refresh guest DNS on the fly (or proxy DNS on the host). [Boot parameters](app/src/main/java/dev/ubuntuvm/app/GuestRuntime.java#L58)
- **Guest clock and timezone sync after Android sleep (Doze).** `systemd.clock-usec` is only set at startup; after long device sleep, the UML clock can drift and break TLS verification and `apt`. Resync guest time and timezone on resume.
- **AudioFocus and noisy-output handling.** Handle Android `AudioFocus` (duck/pause during calls or other media) and `ACTION_AUDIO_BECOMING_NOISY` (pause when Bluetooth headphones disconnect) in the audio bridge. [Audio bridge](app/src/main/java/dev/ubuntuvm/app/AudioBridge.java)
- **Force stop and reboot controls.** Add a **Reboot** action and a **Force stop** fallback in the controls panel so a hung guest does not require waiting through the full 140-second shutdown timeout. [Shutdown wait](app/src/main/java/dev/ubuntuvm/app/VmService.java#L49)

### P1 — Recovery and diagnostics

- **Show app output on launch failure.** Display stdout/stderr when a separate app window fails to open so users can diagnose broken launchers or missing libraries.
- **Interactive recovery console and live logs.** Expose an emergency TTY/serial console and allow viewing logs during normal operation (not only on startup failure) to recover from broken Xorg/GNOME upgrades.
- **Reclaim freed disk space (`fstrim` / punch-hole).** Support discard or offline hole-punching on `system.img` so deleting files inside Ubuntu frees storage on Android.

## Feature and UX improvements

### P0 — High impact, moderate effort

- **Configurable RAM and vCPU count.** Replace the hardcoded `mem=4096M` and `ncpus=4` values with user settings so high-RAM devices can allocate 6–8+ GiB for browsers and IDEs. [UML startup](app/src/main/java/dev/ubuntuvm/app/UmlEngine.java#L54)
- **User-configurable TCP port forwarding.** Extend `uml-network` beyond the internal Unix sockets (`5900`–`5902`) to forward guest TCP ports (such as SSH `:22` or local dev servers `:3000`/`:8080`) to Android `127.0.0.1`. [Socket routing](build-uml/android-services/uml-network.c#L194)
- **Expanded extra-keys bar.** Add arrow keys, `Super`, `Shift`, `Home`/`End`/`PgUp`/`PgDn`, and `F1`–`F12` alongside `Esc`, `Tab`, `Ctrl`, and `Alt`. [Desktop keyboard](app/src/main/java/dev/ubuntuvm/app/DesktopKeyboard.java#L41)
- **Foreground notification actions.** Add quick **Open** and **Shut down** actions directly in the `VmService` notification. [VM service](app/src/main/java/dev/ubuntuvm/app/VmService.java)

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
| Podroid | Review its audio bridge, startup stage reporting, and port forwarding. A first port-forwarding feature could let Android open a development server running in Ubuntu through `localhost`. [Podroid](https://github.com/ExTV/Podroid#features) |
| DroidNative | Offer per-app scale and input settings and show the application's output when its window fails to open. Android notifications and media controls are candidates for a later release. [DroidNative](https://github.com/DroidNative/DroidNativeApp#using-droidnative) |
| MagicDesk | Consider drag and drop for file exchange. [MagicDesk](https://github.com/mekhontsev/magicdesk) |

## When to prototype Vulkan

Keep VirGL as the default for GNOME and the existing app-window workloads. The Firefox benchmark points to a frame transfer cost, and the window code gives us synchronization and copy costs to measure. Both can be investigated with the current graphics backend.

For a Linux application that requires Vulkan, investigate Mesa Venus over virtio-gpu. On the Fold, verify that the Android Vulkan driver can export the required memory, that the UML virtio-gpu transport can handle blob resources and guest mappings, and that the guest can present rendered images. DroidNative's Turnip stack runs under PRoot, so its results are a useful reference for Android driver behavior. UML still needs its own guest-to-host graphics path. The prototype succeeds when the chosen application uses the hardware Vulkan driver and presents frames reliably. Use `vulkaninfo` as an initial check. [Mesa Venus requirements](https://docs.mesa3d.org/drivers/venus.html#requirements) · [QEMU virtio-gpu](https://www.qemu.org/docs/master/system/devices/virtio/virtio-gpu.html) · [DroidNative stack](https://github.com/DroidNative/DroidNativeApp#what-makes-it-work)

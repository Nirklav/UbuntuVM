# UbuntuVM Improvement Report

For daily use on the Galaxy Z Fold8 and in Samsung DeX, prioritize file exchange with Android and audio output. For performance, start with Firefox video playback and the latency of individual app windows. Revisit guest Vulkan when there is a specific application to support.

This report uses the repository source, existing Galaxy SM-F971B benchmarks, and the documentation of comparable projects. It includes no new measurements from the phone.

## Everyday use

1. **File exchange and disk management.** Add an Android share target that saves incoming files to `~/Downloads/Android` and a way to share guest files back to Android. Add disk expansion and image export and restore while Ubuntu is shut down. New guest disks currently have a logical size of 4 GiB. [Disk preparation](app/src/main/java/dev/ubuntuvm/app/GuestRuntime.java#L25)
2. **Audio output.** Route guest playback through Android so Linux apps use the phone's volume controls and current output device, including Bluetooth headphones. Playback is a useful first milestone by itself. [Podroid desktop and audio](https://github.com/ExTV/Podroid#features)

## Performance

### Firefox video playback

On the Galaxy SM-F971B, software FFmpeg decoded 480 frames of 1080p60 H.264 in 8.0 seconds. The current MediaCodec bridge took 15.5–17.9 seconds. Packing and transferring the decoded YUV420 frames back into Ubuntu took 35–41 ms per frame at p95. The measurement ended when the decoded frames reached guest memory. [Performance benchmarks](BENCHMARKS.md#galaxy-sm-f971b) · [MediaCodec output path](app/src/main/java/dev/ubuntuvm/app/MediaCodecBridge.java#L319)

Compare software decoding and MediaCodec during actual Firefox playback on the Fold at the same resolution and frame rate. Record dropped frames, CPU usage, and temperature over a sustained run. Use those results to choose a default per codec and resolution and to decide whether reducing the cost of transferring decoded frames is worth pursuing.

### Individual app windows

The desktop already renders through VirGL and Android EGL/GLES, then passes hardware buffers to SurfaceFlinger. The individual app path composites X11 window layers into a GPU pixmap, waits on `XSync` and `VIRTGPU_WAIT`, then copies the pixmap into an Android hardware buffer. The existing presentation result of about 15 ms at p95 measures only the interval from Android buffer readiness to presentation. [Display architecture](ARCHITECTURE.md#how-a-frame-reaches-the-android-screen) · [Window frame code](build-ubuntu/window-stream.c#L288) · [Performance benchmarks](BENCHMARKS.md#galaxy-sm-f971b)

Measure input-to-presentation latency, compositor time, wait time, and pixel copy area while scrolling and resizing with one and three visible app windows. Test whether using XDamage regions to limit compositing and copies improves those workloads. Include menus, dialogs, and resize transitions in the comparison because they change which regions need repainting.

## What to borrow from comparable projects

| Project | Idea for UbuntuVM |
| --- | --- |
| Podroid | Review its audio bridge, startup stage reporting, and port forwarding. A first port-forwarding feature could let Android open a development server running in Ubuntu through `localhost`. [Podroid](https://github.com/ExTV/Podroid#features) |
| DroidNative | Offer per-app scale and input settings and show the application's output when its window fails to open. Android notifications and media controls are candidates for a later release. [DroidNative](https://github.com/DroidNative/DroidNativeApp#using-droidnative) |
| MagicDesk | Use the Android share sheet for file exchange. Consider drag and drop after the basic transfer works. [MagicDesk](https://github.com/mekhontsev/magicdesk) |
| Android Linux Terminal | Use its disk resize screen as a reference for showing the current disk size and offering expansion. [Disk resize screen](https://android.googlesource.com/platform/packages/modules/Virtualization/+/refs/heads/main/android/TerminalApp/java/com/android/virtualization/terminal/SettingsDiskResizeActivity.kt) |

## When to prototype Vulkan

Keep VirGL as the default for GNOME and the existing app-window workloads. The Firefox benchmark points to a frame transfer cost, and the window code gives us synchronization and copy costs to measure. Both can be investigated with the current graphics backend.

For a Linux application that requires Vulkan, investigate Mesa Venus over virtio-gpu. On the Fold, verify that the Android Vulkan driver can export the required memory, that the UML virtio-gpu transport can handle blob resources and guest mappings, and that the guest can present rendered images. DroidNative's Turnip stack runs under PRoot, so its results are a useful reference for Android driver behavior. UML still needs its own guest-to-host graphics path. The prototype succeeds when the chosen application uses the hardware Vulkan driver and presents frames reliably. Use `vulkaninfo` as an initial check. [Mesa Venus requirements](https://docs.mesa3d.org/drivers/venus.html#requirements) · [QEMU virtio-gpu](https://www.qemu.org/docs/master/system/devices/virtio/virtio-gpu.html) · [DroidNative stack](https://github.com/DroidNative/DroidNativeApp#what-makes-it-work)

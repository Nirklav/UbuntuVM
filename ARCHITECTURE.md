# UbuntuVM Architecture and Display Optimization

The graphics backend defers GPU pixel readback while no client is connected to the desktop. Up to three individual Ubuntu apps can use `AHardwareBuffer` for display alongside the desktop. On this path, pixels stay on the GPU from Xorg to SurfaceFlinger.

## How Ubuntu Starts

`VmService` launches the native supervisor through `UmlEngine`. The supervisor manages the ARM64 User-Mode Linux kernel, the libslirp networking backend, and the graphics backend. ARM64 Ubuntu apps execute instructions on the phone's CPU. The UML kernel runs in Android userspace and handles their system calls. By default, the VM gets 4 GiB of RAM and 4 vCPUs with `seccomp=auto`. UML runs with one vCPU when it falls back to `ptrace`. The graphics process uses QEMU's `vhost-user-gpu` code. The guest image test on a PC uses full QEMU. [UML startup](app/src/main/java/dev/ubuntuvm/app/UmlEngine.java#L47) · [Supervisor](build-uml/supervisor.c#L135) · [Guest image test](README.md#test-the-guest-on-a-pc)

4 vCPUs remain the default based on the comparison with 2 vCPUs on the Galaxy. [Performance benchmarks](BENCHMARKS.md)

## How a Frame Reaches the Android Screen

```mermaid
flowchart TD
    A["GNOME desktop / Xorg"] --> B["Mesa → virtio-gpu → vhost-user"]
    B --> C["VirGL → Android EGL / GLES"]
    C -->|Full desktop scanout| D["EGLImage backed by AHardwareBuffer"]
    C -->|Windows and desktop fallback| B2["GPU copy to AHardwareBuffer"]
    B2 --> E
    D --> E["SurfaceControl"]
    C -->|Desktop fallback| F["glReadPixels → Pixman → memfd"]
    F --> G["ANativeWindow → TextureView"]
    G --> SF["SurfaceFlinger"]
    H["Individual Ubuntu app"] -->|Hardware display path| W["XComposite → XRender → DRI3"]
    W --> C
    H -->|Fallback| I["Xtigervnc + Openbox"]
    I --> J["RAW RFB → Python relay → libslirp"]
    J --> K["Pixel conversion in Java → Bitmap → Canvas"]
    K --> SF
    E --> SF
    SF --> Z["Screen"]
```

**Desktop.** VirGL can render directly into an Android hardware buffer through an EGLImage. For cropped or incompatible desktop resources, `glBlitFramebuffer` copies the changed region into a separate hardware buffer. The socket carries buffer descriptors and acquire fences. The app passes the buffer to `SurfaceControl`, and the release fence signals when the buffer can be reused. When VirGL falls back to shared memory, `glReadPixels` reads pixels back to the CPU, Pixman copies them to `memfd`, and Android copies the changed region into `ANativeWindow`. The virtio-gpu mode without 3D acceleration uses the same shared-memory path and requires no GPU readback. The desktop's RFB connection to Xorg handles input and the clipboard. Older guest disks with `Xtigervnc` also send desktop frames over RFB. [VirGL display path](build-uml/android-services/uml-virgl.inc.c) · [Shared memory](build-uml/android-services/uml-framebuffer.inc.c#L115) · [Android display path](build-uml/framebuffer.c#L238) · [RFB session](app/src/main/java/dev/ubuntuvm/app/RfbSession.java#L108) · [X server startup](build-ubuntu/files/usr/local/libexec/ubuntuvm/display.sh)

**Individual windows.** The new guest image supports up to three Xorg display streams through VirGL and `AHardwareBuffer`. If all hardware slots are in use, the app launches in a separate X11 session with `Xtigervnc` and Openbox. Older guest images and incompatible apps also use this mode. Its RFB stream reaches Android through a Python relay and libslirp. `RfbSession` converts raw pixels in Java, updates the `Bitmap`, and requests a redraw. Sending a full `1600 × 900` window at 60 frames per second would require **346 MB/s** of RAW payload. Actual traffic depends on the size of the changed regions. [Window broker](build-ubuntu/files/usr/local/libexec/ubuntuvm/app-windows.py) · [Socket routing](build-uml/android-services/uml-network.c#L194) · [RFB session](app/src/main/java/dev/ubuntuvm/app/RfbSession.java)

## Optimization Priorities

For standard APK installations, keep UML and the current `VirGL → AHardwareBuffer → SurfaceFlinger` path. AVF with a custom kernel is worth investigating on a managed device with the required permissions. [AVF permissions in AOSP](https://android.googlesource.com/platform/packages/modules/Virtualization/+/refs/heads/main/android/android.system.virtualmachine.res/AndroidManifest.xml)

### 1. Defer GPU Readback Until Desktop Frame Publication

While the desktop is disconnected, VirGL records whether the scanout has changed and skips desktop readback. Individual app windows continue to use their own hardware buffer pools. Reconnecting or switching to shared memory requests a full frame. For subsequent software frames, the backend combines the regions from `RESOURCE_FLUSH` commands into a bounding box and reads that area when the client is ready for a frame. Cursor-only updates skip readback. [Frame publication](build-uml/android-services/uml-framebuffer.inc.c#L129) · [`FLUSH` handling](build-uml/android-services/uml-virgl.inc.c)

### 2. Render Directly into Desktop Hardware Buffers

The Android graphics service imports up to three single-level, single-sample BGRX or RGBX 2D render targets with the VirGL scanout flag. For a full-size scanout at the origin, the service sends the original buffer and an acquire fence. Android reflects the image vertically when the resource orientation requires it. A release fence makes the buffer writable again.

The [renderer patch](build-uml/android-services/virgl-scanout.patch) checks destinations before draws, clears, transfers, copies and blits. If the guest writes before release, the service copies the old pixels once into private storage under the same texture name. This preserves partial updates and lets the compositor retain the original buffer until a replacement arrives. The resource then uses the GPU copy path for its remaining lifetime. The same safeguard applies if a disconnect loses the release fence. Shader image bindings and implicit multisampling also retire the direct resource. Workloads that continuously update a single front buffer may see little benefit. Device verification and performance measurements are pending.

### 3. Reuse the AHardwareBuffer Display Path for Individual Windows

On a Galaxy SM-F971B with an Adreno 840, the probe confirmed that the resource for an obscured `320 × 240` X11 window could pass through DRI3 and VirGL, be copied into an `AHardwareBuffer`, and be verified on the GPU. The probe verified two images from the same window resource using one-off, fixed-size copies. [Window resource probe](build-ubuntu/window-probe.md)

The window stream requests a frame in response to XDamage. XRender composites the window and any dialogs and menus visible within its bounds into a separate GPU pixmap. The helper exports the pixmap through DRI3, waits for rendering to finish, and sends the resource ID, width, and height. VirGL copies the frame into one of three `AHardwareBuffer` instances in the stream's pool. Android presents the buffer through `SurfaceControl`. The guest reuses the pixmap once the acquire fence signals. SurfaceFlinger returns a release fence so the hardware buffer can be reused. When a window is resized, the new resource gets a new generation of buffers in its stream. Pixels go through two GPU transfers, while libslirp carries control commands and metadata. Apps share X11 input. Before a press, the helper checks which window will receive the event and holds a lock from press to release. [X11 helper](build-ubuntu/window-stream.c) · [Display protocol](build-uml/android-services/uml-display-protocol.h) · [Android frame handling](app/src/main/java/dev/ubuntuvm/app/RfbSession.java)

Tests on the Galaxy SM-F971B verified hardware display for Nautilus, window resizing, and input in the path field. A GTK test window verified frame updates, keyboard and pointer input, a popup menu, a modal dialog, focus restoration, and closing the window from the Android menu. The GNOME overview captures input at startup, so the broker dismisses it through D-Bus when launching a GPU-backed window. [GNOME Shell 46 interface](https://github.com/GNOME/gnome-shell/blob/46.0/data/dbus-interfaces/org.gnome.Shell.xml)

In a test with two hardware streams on the same Galaxy, Files and Terminal ran simultaneously. Both windows resized, keyboard input switched between them, and the pointer opened a folder in Files. When Terminal closed, Settings took its slot. With the hardware slots occupied, Terminal displayed command output in a fallback TigerVNC session.

# UbuntuVM Graphics Optimization Roadmap

Baseline after guest integration 7 (`dri3-ring.so`, `A -> B -> C -> A` three-buffer rotation) on Galaxy SM-F971B at 1920 × 1200 @ 120 Hz (`BENCHMARKS.md`):
- Mean displayed FPS (selection drags): **84.48 FPS** (peak **106.48 FPS**)
- `A -> B -> A` transitions: **0** (`A -> B -> C -> A`: 99.2%)
- GNOME `glClientWaitSync` waits > 8.33 ms: **0**
- `GL wait` p50 / p95: **2.73 / 5.81 ms**
- `VirGL submit` p50 / p95: **0.13 / 3.10 ms**
- `Submit start -> callback` p50 / p95: **4.95 / 9.25 ms**
- Remaining scanout preservation copies (`PR`): **251** (across 4,310 submissions)

---

## 1. Mutter Wake-Up Phase & Virtual Vblank Synchronization (Implemented — Phase 1)

**Problem:**
In 99% of two-period frames (16.67 ms instead of 8.33 ms at 120 Hz), Mutter starts painting *after* the previous `Present UST` (`+3.74 ms`), leaving only ~4.1 ms before the next 8.33 ms vblank tick. Because the draw-to-callback pipeline takes ~4.95 ms (median), the frame misses the tick by ~1 ms and waits an extra 8.33 ms. When Mutter starts slightly earlier relative to vblank, single-period 120 Hz cadence holds (peak 106.5 FPS).

**Implemented (18 Dec 2026):**
- **Android desktop layer frame rate (`build-uml/framebuffer.c`, `SharedFramebufferView.java`, `SharedFramebuffer.java`, `RfbSession.java`):**
  - Calls `ASurfaceTransaction_setFrameRateWithChangeStrategy` (API 31+, fallback `ASurfaceTransaction_setFrameRate` on API 30) on `UbuntuVM desktop` matching the active Android display refresh rate (`ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_DEFAULT`, `ONLY_IF_SEAMLESS`).
  - Verified in `dumpsys SurfaceFlinger`: `UbuntuVM desktop` now reports `frameRate: 120.00 Hz` instead of `0.00 Hz`.
- **Virtual vblank ↔ Android `Choreographer` VSYNC phase sync (`build-uml/vsync-shm.h`, `vsync-user.c`, `vsync-kern.c`, `vblank-sync.patch`, `VsyncClock.java`, `UmlEngine.java`):**
  - Android publishes `Choreographer` `frameTimeNanos` (`CLOCK_MONOTONIC`) and display period every 500 ms (plus on display/surface changes) into a lock-free seqlock shared memory page (`vsync.shm`, passed via `uml_vsync_shm=`).
  - The UML kernel maps `vsync.shm` read-only and smoothly PLL-aligns `drm_vblank_timer_function` / `drm_crtc_vblank_start_timer` (`±interval/8` max step per tick, automatic fallback if stale > 10 s) with a `+4.0 ms` phase offset.

**Measurements (18 Dec 2026, SM-F971B 1920 × 1200 @ 120 Hz, `Files` window drag):**
- `MUTTER_DEBUG_TRIPLE_BUFFERING=always` was tested earlier and **rejected**: forcing two in-flight frames in Mutter alongside one buffer on SurfaceFlinger saturated the 3-buffer ring, dropping mean FPS from **76.7 → 57.8 FPS** and increasing p95 frame interval from **16.67 → 33.33 ms** (with 91.67 ms gaps).
- Phase-offset sweep (`-2.0`, `0.0`, `+1.0`, `+2.5`, `+4.0`, `+6.0 ms`) confirmed that the UML vblank timer tracks Android VSYNC tightly:
  - At `-2.0 ms` and `+1.0 ms`, `setBuffer` crosses the SurfaceFlinger VSYNC boundary (`p50_sf = 12.03 ms` / `p95_sf = 12.07 ms`).
  - At `+4.0 ms` and `+6.0 ms`, `setBuffer` stays cleanly inside the VSYNC window (`p50_sf = 7.69 ms`, `p95_sf = 7.92 ms`, **0** `double_in_same_vsync` overwrites vs up to ~10% previously).
- Direct hot A/B (`ON` vs `OFF` on the same session, `Files` window drag at `1920x1200@120`): both settled at **60.3 FPS** (`p50_dt = 16.67 ms`, `p95_dt = 25.00 ms`, `0` double-in-vsync) because under X11/GLX Mutter's `SYNC_DELAY_FALLBACK_FRACTION = 0.875` still leaves only ~7.29 ms before the next vblank, so any frame taking > 7.29 ms falls onto every second vblank regardless of VSYNC phase.

**Remaining opportunity in Item 1 / next priority:**
- Pushing sustained 120 Hz drag FPS from 60–84 FPS toward 100–120 FPS requires shortening the guest-to-scanout draw/submit path (Item 2: `VirGL submit` p95 tail & 4-buffer ring) or removing Mutter's X11 fallback sync delay (Item 5: Wayland / direct KMS).

---

## 2. `VirGL submit` Tail (p95 = 3.10 ms) & 4-Buffer Ring Investigation (Evaluated — Rejected on X11)

**Problem:**
Even with three-buffer rotation (`A -> B -> C -> A`), `VirGL submit` spikes from 0.13 ms (p50) to 3.10 ms (p95), `GL wait` p95 is 5.81 ms, and 251 GPU preservation copies remain across 4,310 submissions.

**Profiling findings (18 Dec 2026, `build/adb-diagnostics/dri-virgl*.log`, 8,278 GNOME draw submits):**
- **Without scanout rotation (`NO PR`, 7,183 submits):** `VirGL submit` is **0.129 ms (p50) / 0.227 ms (p95)** — the entire `VirGL submit` p95 tail is caused by `uml_virgl_rotate_image` (`AHardwareBuffer_allocate` + `glCopyImageSubData`), which takes **3.121 ms (p50) / 5.155 ms (p95)** (up to 8.37 ms).
- **Clean idle buffer (`NO PR + clean`, 3,916 submits):** `GL wait` is **2.437 / 3.209 ms** (p50 / p95).
- **Published buffer with pending release (`NO PR + PW`, 3,267 submits):** `eglWaitSyncKHR` raises `GL wait` to **4.149 / 7.946 ms** (p50 / p95).

**4-Buffer Ring Experiment (`SM-F971B`, 1920 × 1200 @ 120 Hz, 4 × 4 s desktop selection drags):**
- Host was expanded to `UML_DISPLAY_BUFFER_COUNT = 4` (`libuml-graphics.so` + `libuml-framebuffer.so`).
- In Mesa 25.2.8 (`src/gallium/frontends/dri/loader_dri3_helper.c`, `dri3_update_max_num_back()`), `max_num_back = 4` is **only** enabled when `draw->swap_interval == 0` (`vblank_mode=0`); with `swap_interval = 1`, Mesa caps `max_num_back = 3`.
- Tested an extended `dri3-ring` (holding 2 `PresentIdleNotify` events + `vblank_mode=0` + stripping `XCB_PRESENT_OPTION_ASYNC`) across four `target_msc` pacing variants:

| Variant | Direct submits | Rotations (`rot`) | Allocs (`alloc`) | Published writes (`pw`) | Guest `setBuffer` (FPS) | `double_in_vsync` | Displayed FPS | `p50 / p95 / p99 dt` (ms) | `n_gt18ms` |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | ---: |
| **Baseline A** (3-buf, `swap_interval=1`) | 1,400 | 247 (17.6%) | 247 (17.6%) | 395 (28.2%) | 1,341 (89.4) | 186 (13.9%) | **76.95** | 16.67 / 16.67 / 25.00 | 30 |
| **4-buf `v2`** (`vblank_mode=0`, no `target_msc` shift) | 1,200 | **0 (0.0%)** | **0 (0.0%)** | **67 (5.6%)** | 1,414 (94.3) | 300 (21.2%) | 74.22 | 16.67 / 16.67 / 25.00 | 37 |
| **4-buf `v4`** (`vblank_mode=0`, `target_msc += 1`) | 1,400 | **0 (0.0%)** | **0 (0.0%)** | **72 (5.1%)** | **1,449 (96.6)** | 301 (20.8%) | 76.49 | 16.67 / 16.67 / 25.00 | **18** |
| **4-buf `v3`** (`vblank_mode=0`, `target_msc += inflight`) | 800 | **0 (0.0%)** | **0 (0.0%)** | **4 (0.5%)** | 918 (61.2) | **14 (1.5%)** | 60.24 | 16.67 / 33.33 / 33.33 | 262 |
| **4-buf `v5`** (`vblank_mode=0`, monotonic `target_msc`) | 400 | **0 (0.0%)** | **0 (0.0%)** | **1 (0.3%)** | 480 (64.0) | **15 (3.1%)** | 57.97 | 16.67 / 33.33 / 33.33 | 144 |

**Conclusion:**
- The 4-buffer ring completely eliminated scanout preservation copies (`247 -> 0`), dynamic `AHardwareBuffer_allocate` calls (`247 -> 0`), and cut `n_gt18ms` frames by 40%, lifting guest frame production from **89.4 -> 96.6 FPS (+8.1%)**.
- However, on X11/GLX + Mesa 25.2.8, enabling 4 buffers requires `vblank_mode=0` (`swap_interval = 0`), which breaks Mesa's native `target_msc` pacing: without shifting `target_msc`, pairs of frames coalesce in the same Android VSYNC (`double_in_vsync: 186 -> 301`, negating the +8.1% throughput gain so displayed FPS stays at **76.49 vs 76.95 FPS**); with monotonic `target_msc` shifting, Mutter X11 stalls waiting on `PresentCompleteNotify` and drops to **58–60 FPS**.
- **Decision:** Keep the production 3-buffer ring (`dri3-ring.so` v7, `UML_DISPLAY_BUFFER_COUNT = 3`). Breaking past the ~77–85 FPS X11/Mutter ceiling toward 100–120 FPS requires moving off Xorg/DRI3/Present to **GNOME on Wayland (Item 5)** (or patching Mesa to allow `max_num_back = 4` at `swap_interval = 1`, which would not survive `apt upgrade`).

---

## 3. Separate Application Windows (`window-stream` / Openbox)

**Problem:**
The full desktop uses direct `EGLImage` / `AHardwareBuffer` scanout, whereas separate app windows (`window-stream` / Openbox) still transfer frames via RFB/CPU (~16 FPS, p95 `XSync` ~96–98 ms).

**Directions:**
- Move `window-stream` frame transport to shared memory / dirty-rect compression or direct `AHardwareBuffer` presentation for smooth DeX and multi-window usage.

---

## 4. Hardware Video Decoding (Firefox / MediaCodec Bridge)

**Problem:**
The MediaCodec bridge currently drops more frames than software decoding (1188–1319 vs 496–602 on 1080p60 H.264) because Android packs YUV420 planes on the CPU and copies them over a socket into guest RAM (15–16.6 ms/frame in Firefox, 35–41 ms in FFmpeg).

**Directions:**
- Replace socket YUV packing with shared memory (ashmem / virtio-shmem) or direct `Surface` / `EGLImage` handoff into `uml-graphics`.

---

## 5. GNOME on Wayland (Implemented — Guest Integration 10)

**Problem:**
The previous desktop path went through Xorg (`Mutter -> Xorg modesetting/DRI3/Present -> virtio-gpu KMS -> UML -> uml-graphics -> SurfaceFlinger`), adding an extra hop, hitting Mutter X11's `SYNC_DELAY_FALLBACK_FRACTION = 0.875` ceiling (~60–84 FPS), and limiting fractional scaling.

**Implemented (19 Dec 2026):**
- **UML kernel (`build-uml/desktop.config`):** enabled `CONFIG_INPUT_EVDEV=y`, `CONFIG_INPUT_MISC=y`, `CONFIG_INPUT_UINPUT=y` so the guest exposes `/dev/uinput` and `/dev/input/event*`.
- **Wayland input & clipboard bridge (`build-ubuntu/files/usr/local/libexec/ubuntuvm/wayland-input.py`):**
  - Speaks RFB 3.8 (`UbuntuVM-virtio-gpu-input`) on `/run/ubuntuvm-display/rfb` with zero Android protocol changes.
  - Injects absolute pointer (`ABS_X`/`ABS_Y` 0..65535), mouse buttons, and wheel events directly into `/dev/uinput` (tracking live pixel resolution via `org.gnome.Mutter.DisplayConfig` `MonitorsChanged`).
  - Injects keyboard keysyms (including full Unicode / Cyrillic from Android IME) via `org.gnome.Mutter.RemoteDesktop.Session.NotifyKeyboardKeysym` and synchronizes bidirectional Extended Clipboard via `EnableClipboard` / `SetSelection` / `SelectionRead` / `SelectionWrite`.
- **Guest integration v10 (`ubuntuvm-desktop.service`, `ubuntuvm-input.service`, `ubuntuvm-display.service`, `/etc/pam.d/ubuntuvm-desktop`, `desktop-pre.sh`, `desktop.sh`, `wait-desktop.sh`):**
  - Launches GNOME 46 on Wayland directly on `virtio-gpu` KMS (`TTYPath=/dev/tty7`, `XDG_SESSION_TYPE=wayland`) when `ubuntuvm.display=virtio-gpu` is active, keeping `Xwayland` (`DISPLAY=:0`) on demand for legacy X11 apps.
  - Preserves `Xtigervnc` X11 fallback (`ConditionKernelCommandLine=!ubuntuvm.display=virtio-gpu`) when running without `virtio-gpu`.

**Measurements (`SM-F971B`, 1920 × 1200 @ 120 Hz, `Files` window drag, 4 × 4 s):**
- **X11 baseline (DRI3 3-buffer ring + VSYNC sync):** **60.3 FPS**, `p50_dt = 16.67 ms`, `p95_dt = 25.00 ms`.
- **GNOME 46 Wayland (`virtio-gpu` KMS + VSYNC sync + `uinput`):**
  - Mean displayed FPS: **119.25 FPS** (peak **119.91 FPS**, **+97.8%**)
  - `p50 / p95 / p99 dt`: **8.33 / 8.33 / 8.33 ms** (1,774 of 1,786 frames at single-period 120 Hz)
  - Frames > 18 ms (`n_gt18ms`): **0** (worst interval `16.67 ms`)
  - `double_in_vsync`: **1 / 1,791** (0.06%), `p50_sf = 7.50 ms`
  - Note: desktop rubber-band selection via the `desktop-icons-ng` (DING) extension renders through CPU-Cairo on Wayland (~20 FPS), whereas Mutter compositor window drags and animations run at locked ~120 FPS.

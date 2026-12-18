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

## 2. `VirGL submit` Tail (p95 = 3.10 ms) & Remaining Preservation Copies

**Problem:**
Even with three-buffer rotation, `VirGL submit` spikes from 0.13 ms (p50) to 3.10 ms (p95), `GL wait` p95 is 5.81 ms, and 251 GPU preservation copies remain across 4,310 submissions.

**Directions:**
- Test a 4-buffer ring (`A -> B -> C -> D -> A`, holding up to 2 `PresentIdleNotify` events; Mesa supports `LOADER_DRI3_MAX_BACK = 4`) at the cost of +1 scanout buffer (~8.8 MiB at 1920 × 1200).
- Profile the top 5% slowest `VirGL submit` calls in `libuml-graphics.so` to separate preservation copies, GLib main-loop contention, and context switches.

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

## 5. GNOME on Wayland (Long-Term)

**Problem:**
The current desktop path goes through Xorg (`Mutter -> Xorg modesetting/DRI3/Present -> virtio-gpu KMS -> UML -> uml-graphics -> SurfaceFlinger`), adding an extra hop and limiting fractional scaling.

**Directions:**
- Run Mutter directly on `virtio-gpu` KMS under Wayland, replacing `x0tigervncserver` with a Wayland-compatible input/clipboard bridge (`virtio-input` / `uinput` + clipboard portal).

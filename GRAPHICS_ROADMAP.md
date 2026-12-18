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

## 1. Mutter Wake-Up Phase & Virtual Vblank Synchronization (In Progress)

**Problem:**
In 99% of two-period frames (16.67 ms instead of 8.33 ms at 120 Hz), Mutter starts painting *after* the previous `Present UST` (`+3.74 ms`), leaving only ~4.1 ms before the next 8.33 ms vblank tick. Because the draw-to-callback pipeline takes ~4.95 ms (median), the frame misses the tick by ~1 ms and waits an extra 8.33 ms. When Mutter starts slightly earlier relative to vblank, single-period 120 Hz cadence holds (peak 106.5 FPS).

**Findings so far (18 Dec 2026, SM-F971B 1920 × 1200 @ 120 Hz):**
- `MUTTER_DEBUG_TRIPLE_BUFFERING=always` was tested and **rejected**: forcing two in-flight frames in Mutter alongside one buffer on SurfaceFlinger saturated the 3-buffer ring, dropping mean FPS from **76.7 → 57.8 FPS** and increasing p95 frame interval from **16.67 → 33.33 ms** (with 91.67 ms gaps).
- Perfetto trace analysis (`setBuffer` vs `deliverInputEvent`) confirmed **phase beating** between the independent guest `virtio-gpu` 120 Hz vblank timer and Android's 120 Hz input/VSYNC clock:
  - Android `deliverInputEvent` arrives steadily every 8.33 ms with zero drops, yet `setBuffer` alternates between bursts of 6+ consecutive 8.33 ms frames (120 FPS) and bursts of 4–5 consecutive 16.67 ms frames (60 FPS).
  - Roughly **10% of submitted frames (99–107 per ~950–1,018 `setBuffer` calls)** arrive in pairs 0.02–0.03 ms apart inside the same Android VSYNC and are overwritten/dropped by SurfaceFlinger.

**Next steps:**
- Inspect `virtgpu_display.c` in the UML kernel tree (`/tmp/ubuntuvm-uml-work`) to see how the virtual vblank timer is driven.
- Align the guest `virtio-gpu` virtual vblank phase to Android's VSYNC (`Choreographer` → `uml-graphics` / UML kernel), and test `ASurfaceTransaction_setFrameRate` on the desktop layer (currently `0.00 Hz / Default`).

**Success criteria:**
- Higher share of single-period (8.33 ms) frames at 120 Hz, elimination of double-in-same-VSYNC overwrites, and higher mean displayed FPS on the SM-F971B 12-gesture A/B drag benchmark without increasing input latency or tearing.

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

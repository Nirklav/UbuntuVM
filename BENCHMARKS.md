# UbuntuVM Performance Benchmarks

## Galaxy SM-F971B

**4 vCPUs are a good default.** In the parallel CPU benchmark, increasing the count from 2 to 4 vCPUs reduced the median runtime from 1.83 to 0.71 s in GNOME and from 1.47 to 0.73 s in Openbox. At 120 Hz in GNOME, p95 latency from Android buffer readiness to presentation stayed around 15 ms at both vCPU counts.

With 4 vCPUs, the double-buffered test on a single Xorg server with VirGL produced about 55 window updates per second in GNOME and 16 in Openbox. The p95 wait for `XSync` was about 21 ms in GNOME and 96–98 ms in Openbox. The p95 latency from Android buffer readiness to presentation was about 14–15 ms in both sessions.

FFmpeg decoded 480 frames of 1080p60 H.264 in 8.0 s with software decoding and in 15.5–17.9 s with MediaCodec. Packing the YUV420 planes from MediaCodec and transferring them back to Ubuntu took 35–41 ms per frame at p95. Timing stopped once the decoded frames reached guest memory. [MediaCodecBridge](app/src/main/java/dev/ubuntuvm/app/MediaCodecBridge.java#L319) · [Frame reception in FFmpeg](build-ubuntu/mediacodec-ffmpeg.inc.c#L245)

Traces and summaries are in the local `build/adb-diagnostics/guest-display-bench` directory.

### UML virtual refresh rate and frame pacing

On 18 December 2026 the SM-F971B displayed **72.3 FPS at 120 Hz** during GNOME desktop selection drags at 1920 × 1200, up from 56.5 FPS at 60 Hz. At 90 Hz it displayed 71.4 FPS. The difference between the two higher rates was small relative to variation across gestures.

| Guest mode reported by Mutter | Mean displayed FPS | Android frame interval p95, ms | Mutter paint interval p95, ms | X Present interval p95, ms | Paint gaps over 30 ms |
| --- | ---: | ---: | ---: | ---: | ---: |
| 59.885 Hz | 56.5 | 33.33 / 33.33 | 36.40 / 36.15 | 16.70 / 16.70 | 120 / 124 |
| 89.999 Hz | 71.4 | 25.00 / 25.00 | 30.09 / 27.97 | 22.22 / 22.22 | 53 / 26 |
| 119.999 Hz | 72.3 | 16.67 / 25.00 | 25.81 / 25.25 | 16.67 / 16.67 | 0 / 0 |

The two passes ran in ascending and descending order. Each entry separated by a slash gives the two passes in that order. Each pass used three five-second drags per mode. Android FPS averages six gestures per mode, excluding the first 250 ms of each. Perfetto estimates presentation from the end of the SurfaceFlinger frame starting within 8 ms before the desktop layer's setBuffer, counting each presentation once. All 5,920 buffer submissions in the Android measurement windows used direct EGLImage scanout. No TRANSFER_FROM_HOST_3D commands completed in these windows.

A temporary GNOME Shell extension recorded Clutter stage before-update, before-paint, after-paint and after-update signals. These expose frame clock dispatch through stage activity. A separate XCB client subscribed to Present CompleteNotify on the compositor window. Guest measurements use monotonic timestamps and the Present UST, with the first 250 ms excluded from each sustained burst. Paint and completion counts matched in all 18 bursts. Pairing by order is an estimate. Guest and Android windows were measured independently because their clocks differed.

At 60 Hz, for gaps longer than 30 ms between paint starts, the median time from the previous paint start to its Present completion was 27.3 / 27.7 ms. The median time from completion to the next paint was 8.0 / 7.6 ms. Stage update duration was 1.9 / 2.9 ms and overlaps the first interval. Present includes GPU work and display scheduling. These measurements cannot isolate Xorg CPU time or the reason for each Mutter wakeup.

#### Why frames span two refresh periods

At 120 Hz the next virtual vblank arrives 8.33 ms after the previous Present UST. In the six full drag bursts, 865 intervals advanced the X11 media stream counter by one, 1,359 by two and five by three. All compositor Present completions reported Flip. The two-period cadence is already visible in the guest.

| Median relative to the previous Present UST, ms | One period | Two periods |
| --- | ---: | ---: |
| Mutter before-update | −9.98 | +3.74 |
| Mutter before-paint | −9.28 | +4.21 |
| VirGL receives the compositor draw | −8.13 | +4.65 |
| VirGL creates the draw fence | −7.85 | +5.16 |
| VirGL processes the fence callback | −2.86 | +9.38 |
| Backend sends the direct buffer | +1.52 | +9.79 |
| Xorg Present UST | +8.33 | +16.67 |

Mutter began painting ahead of the previous Present UST in 788 of 865 single-period intervals. In 1,344 of 1,359 two-period intervals it began later, leaving a median of 4.12 ms until the next tick. Paint to fence callback took 6.46 ms at the median in this group. Fence creation to callback was similar across groups at 5.28 and 5.38 ms. **The main difference was how early work started relative to vblank.** At 90 Hz the pattern repeated. In 463 of 464 two-period intervals painting started after the preceding Present UST.

In an estimated 1,169 two-period cases at 120 Hz the first tick fell between fence creation and callback. Another 98 had already reached that tick at fence creation. The callback preceded the tick in the remaining 92. The median callback-to-send delay for two-period frames was 0.20 ms. Only 234 of the 1,359 first ticks overlapped a VirGL submission from Xorg. The traces provide little evidence for a systematic extra period spent holding a ready frame in Xorg.

The guest uses [virtio-gpu atomic flush](https://github.com/zalexdev/linux-um-arm64/blob/32e5e10b81d8882bdaf77b71e4106a941840c750/drivers/gpu/drm/virtio/virtgpu_display.c#L145-L157) to arm the flip event for vblank when available. Present UST timestamps that refresh. The host send is a separate observation. [The renderer integration](build-uml/android-services/uml-virgl.inc.c#L718-L757) processes worker notifications on the GLib main loop. Callback latency includes GPU work, worker wakeup and event processing. The exported Android buffer fence covers a different point in the pipeline.

The local analysis (`python flip.py 120 120b` or `python flip.py 90 90b` in `build/adb-diagnostics`) pairs events in order within each burst. Each paint had one draw submission, two compositor fences and one direct send. The table uses the first fence. Guest-only comparisons use a shared clock. For host events, the minimum draw arrival minus before-paint per burst estimates the clock offset assuming negligible minimum transit time. These offsets spanned 0.11 ms at 120 Hz. They may bias host events early. Even excluding cases with either fence endpoint within 0.5 ms of the first tick, 935 intervals still straddled it.

#### Fence delivery and scheduling experiments

On 18 December 2026 a separate debug installation on the same phone recorded monotonic timestamps around the worker's blocking GL wait and on entry to the renderer's fence retirement callback. The probe used the first of each pair of GNOME submit fences. The wait includes driver and thread scheduling time. Its return bounds GPU completion from above. The measurements below are comparisons within this installation. The earlier release series used different instrumentation.

At 1920 × 1200 and 120 Hz, twelve four-second drags alternated between normal eventfd handling (A) and also checking the eventfd before each VirGL command while fences were pending (B). The sequence was ABBA BAAB ABBA. The first 250 ms of each drag were excluded. The six adjacent pairs split evenly on which mode displayed more FPS.

| Metric | Normal | Extra checks |
| --- | ---: | ---: |
| Displayed FPS, mean | 79.08 | 81.21 |
| Sampled draw fences | 1,798 | 1,919 |
| Blocking wait p50 / p95, ms | 2.68 / 8.98 | 2.67 / 8.34 |
| Wait return to callback p50 / p95, ms | 0.041 / 1.227 | 0.040 / 0.899 |
| Before fence creation to callback p50 / p95, ms | 5.07 / 10.14 | 4.82 / 11.33 |

Extra checks reduced the tail of notification latency but increased p95 for the full fence path. The default remains unchanged.

With normal fence handling, a temporary GNOME Shell extension tried two ways of requesting work after every stage update. Three five-second drags per condition gave 91.7 displayed FPS with `schedule_update()`, 85.4 with `queue_redraw()` and 92.6 with normal scheduling. Forced redraw also kept emitting frames between gestures. These short sequential trials show no reliable benefit from either intervention.

In the normal trial, 560 of 1,027 single-period frames and 22 of 340 double-period frames began painting before the preceding Present UST. Overlap is already possible. Using the same clock alignment method with the start of fence creation as the host marker, the first virtual vblank fell inside the worker wait in an estimated 269 of 340 double-period intervals. Only 21 fell between wait return and callback. This makes the wait and the time available before vblank higher priorities than callback dispatch. Exact attribution still needs the GPU signal timestamp, Mutter target and redraw request, X Present target MSC and DRM event arming.

Local files in `build/adb-diagnostics` include `probe-virgl.patch`, `probe-qemu.patch`, `f-pairs.*`, `pair.py`, `f-{schedule,redraw,normal}.*` and `fence-align.py`. The first exploratory trace (`f-base`) had a truncated first drag and was excluded from the FPS comparison.

Local captures in `build/adb-diagnostics` include `uvm-hz*-drag.pftrace`, `profile-hz*-drag.log`, the guest probe `hz.py` and `hz-analysis.py`. The diagnostic install used a separate disk. The release build excludes these probes.

#### Why glClientWaitSync sometimes spans a refresh

On the SM-F971B at 1920 × 1200 and 120 Hz, **all 113 GNOME draw waits over 8.33 ms in the control series involved an unsignaled Android release fence**. When Android still owns a published buffer, [the scanout code](build-uml/android-services/uml-virgl.inc.c#L323-L365) can queue `eglWaitSyncKHR` before writing to it again. The CPU can continue submitting commands. The GPU must wait for the buffer, so the later GL fence also completes late.

The diagnostic installation recorded GL worker wall time and thread CPU time. It duplicated the incoming Android release FD to read the kernel signal timestamp via `SYNC_IOC_FILE_INFO`. Twelve four-second selection drags used the order ABBA BAAB ABBA. A used normal release handling. B sent pending releases through the existing storage rotation and GPU preservation copy path. Both paths still honored ownership. This series omitted GL timer queries and extra producer fences. Fence statistics cover draw submissions in the first four seconds of each burst after excluding the first 250 ms. Perfetto FPS uses Android input windows with the same warmup exclusion.

| Metric | Normal | Rotate on pending release |
| --- | ---: | ---: |
| GNOME draw waits | 1,776 | 1,942 |
| Waits over 8.33 ms | 113 | 0 |
| GL wait p50 / p95, ms | 2.67 / 8.79 | 2.51 / 2.95 |
| VirGL submit p50 / p95, ms | 0.15 / 3.45 | 1.78 / 3.23 |
| Submit start to callback p50 / p95, ms | 5.97 / 9.75 | 5.04 / 7.32 |
| Rotation attempts | 319 | 1,082 |
| Mean displayed FPS | 77.58 | 79.77 |

For the 113 long waits the median time from wait entry to Android release was 6.06 ms. Release to wait return took another 3.10 ms. The worker consumed 0.028 ms of CPU time. Long waits clustered in two gestures (108 of 113). Each mode won three of the six adjacent FPS comparisons. One rotation gesture had a 141.67 ms display gap. The tail improvement in fence time is clearer than the change in displayed FPS.

**Separating execution, driver and wakeup time.** Separate forward and reverse runs combined GPU queries, a native fence immediately before the GL fence, release FD timestamps and Perfetto scheduler events. In the normal path all 58 waits over 8.33 ms involved a pending release. There were none in 1,223 draws with rotation. The subset with absolute GPU timestamps contained 11 long waits. Medians for that subset follow.

| Interval | ms |
| --- | ---: |
| Before GL fence creation to Android release | 5.718 |
| Android release to first GPU timestamp | 0.445 |
| First to last GPU timestamp around command decode | 2.834 |
| Last GPU timestamp to native fence signal | 0.194 |
| Native fence signal to end of GL wait | 0.027 |
| Time runnable but off CPU during the wait | 0.013 |

The last row overlaps other intervals. The native fence is a nearby marker, distinct from the GL sync object. The two intervals adjacent to GPU execution include queueing, synchronization and driver work. They cannot isolate proprietary driver internals. The GPU clock offset was bounded by bracketing GL timestamp reads with monotonic samples, using the midpoint of the intersection in each trace (width 0.23–0.27 ms). Individual cross-clock estimates therefore have about ±0.14 ms calibration uncertainty. Medians are independent.

The inner `GL_TIME_ELAPSED_EXT` query reported 1.79 ms for those commands. The wider GPU timestamp pair includes additional work around that query. Neither measures exclusively active shader time. Timestamp reads and extra fences affected timing, so the table above is for attribution only. With both GPU probes disabled in three initial runs, Perfetto measured runnable time of 0.012 ms p50 and 0.063 ms p95 across 1,004 GNOME draws. Wakeup scheduling contributed little to the long waits.

Local diagnostic files under `build/adb-diagnostics` include `gpuA` through `gpuE` logs and traces, `gpu-pairs.*`, `gpu-analysis.py`, `gpu2-analysis.py`, `gpu-pairs.py`, `gpu.cfg` and the two sets of GPU probe patches. The production renderer is unchanged. A follow-up could select rotation only when the expected wait exceeds the copy cost.

#### Skipping preservation copies on full clears

The Android scanout callback now distinguishes unconditional full color clears from writes that may need the old pixels. A full clear can rotate away from a pending release and bind replacement storage without copying. Ordinary draws retain the previous behavior because a draw can leave pixels untouched even with a full-size viewport.

On the SM-F971B a diagnostic 128 × 128 EGLImage test cleared replacement storage to green, rotated again with preservation and cleared a 64 × 64 rectangle to red. Readback confirmed red inside the rectangle and green outside, with no GL errors. This test exercised the storage callback directly. A separate WSL test checked the VirGL clear predicates.

At 1920 × 1200, three five-second GNOME selection drags produced 1,163 direct submissions, 654 writes to still-published images and 181 preservation copies. Calendar and overview interactions produced 132 direct submissions, 95 such writes and five copies. Every first write to a still-published image was a draw. **The clear optimization saved zero copies in these workloads.** The diagnostic logs are in `build/adb-diagnostics/overwrite-{boot,drag,shell}.log`.

#### A spare EGLImage for GNOME

On the SM-F971B at 1920 × 1200 and 120 Hz, GNOME used three scanout resources. The VirGL trace showed **A → B → A** reuse 775 times in 1,374 control submissions. Of 924 writes to still-published resources, 820 followed just one intervening submission within the same burst. All 924 came from the GNOME draw context. These observations describe the effective Mutter/Xorg swapchain at the VirGL boundary. They do not identify which guest component selected the next pixmap.

The experimental mode reserves one writable EGLImage outside the three Android presentation slots. It takes a released orphan before slot eviction or refills after sending a frame. A new RGBX buffer at this resolution costs about 8.8 MiB before alignment. When the previous release is pending and the spare is ready, an ordinary draw preserves pixels with a GPU copy. Already released images stay in place.

Two diagnostic runs each used twelve four-second selection drags in order ABC CBA BCA ACB. A used normal waits, B rotated on demand and C used a spare. The first implementation refilled only after sending. It issued 469 allocation requests over 709 rotations and averaged 76.19 FPS against 81.64 FPS for A. The following run also recovered released buffers before eviction. Counts and fence timings cover the whole capture. Perfetto FPS excludes the first 250 ms of each gesture.

| Metric | A · Normal | B · On demand | C · Spare |
| --- | ---: | ---: | ---: |
| Direct submissions | 1,374 | 1,359 | 1,335 |
| Rotations | 323 | 758 | 671 |
| New buffer requests | 274 | 442 | 172 |
| GNOME GL waits over 8.33 ms | 60 | 0 | 0 |
| GL wait p95, ms | 8.25 | 2.94 | 2.92 |
| VirGL submit p50, ms | 0.14 | 1.71 | 1.33 |
| Submit start to callback p50 / p95, ms | 6.58 / 9.46 | 4.90 / 8.30 | 4.69 / 7.31 |
| Mean displayed FPS | 82.76 | 81.66 | 75.41 |

The spare was ready for **667 of 671 rotations**. Each miss followed another rotation before the next frame was sent. All 4,068 submissions used direct output. Both rotation modes eliminated long GL waits in this sample. The spare reduced allocation requests, but displayed FPS fell in both runs. The measurements cover fence completion and presentation rate. They do not establish a touch latency improvement.

The spare defaults to off. Run `adb shell setprop debug.uvm.scanout_spare 1` before starting the VM to enable it. Set the value to `0` and restart the VM to return to normal handling. The diagnostic builds switched modes during capture. Local logs and Perfetto traces use the names `build/adb-diagnostics/spares.*` and `build/adb-diagnostics/rescued.*`.

#### Mesa DRI3 and Mutter back-buffer selection (`A → B → C → A`)

Inspecting Mesa 25.2.8 (`src/gallium/frontends/dri/loader_dri3_helper.c`) and Mutter 46.2 (`cogl/cogl/winsys/cogl-onscreen-glx.c`, `src/backends/meta-stage-impl.c`) explained the `A → B → A` pattern. Before painting a frame, Mutter queries `GLX_BACK_BUFFER_AGE_EXT`, which calls `loader_dri3_query_buffer_age()` and `dri3_find_back()`. Mesa explicitly prefers the idle back buffer with the highest `last_swap` (`buffer->last_swap > best_swap`) to minimize buffer age. Because Xorg emits `PresentIdleNotify` as soon as the guest virtual display flips to `B`, Mesa marks `A` idle and immediately reuses it even while Android SurfaceFlinger is still presenting `A`. Mesa 25.2.8 exposes no `drirc` or environment option to change this MRU ordering (`prefer_back_buffer_reuse` only applies to multi-GPU `DRI_PRIME` and only avoids `current_back_id`).

To test strict three-buffer rotation (`A → B → C → A`) without modifying system Mesa, a temporary `LD_PRELOAD` probe on `org.gnome.Shell@x11.service` intercepted `xcb_present_pixmap`, `xcb_poll_for_special_event`, `xcb_wait_for_special_event`, and `xcb_unregister_for_special_event`. In page-flip mode, it held at most one `PresentIdleNotify` for the two most recently presented pixmaps until a third pixmap was presented, and released it immediately if `xcb_wait_for_special_event` was entered so Mesa would never block.

Two 12-gesture runs on the SM-F971B at 1920 × 1200 and 120 Hz (24 four-second selection drags total, alternating `0 1 1 0 1 0 0 1 0 1 1 0` with normal Android scanout handling and `debug.uvm.gpu=0`) produced the following combined results (12 normal gestures vs 12 delayed-idle gestures). Perfetto FPS excludes the first 250 ms of each gesture.

| Metric | Normal MRU (`A → B → A`) | Delayed idle (`A → B → C → A`) |
| --- | ---: | ---: |
| Direct submissions | 3,969 | 4,310 |
| `A → B → A` transitions | 2,357 | 0 |
| `A → B → C → A` transitions | 471 | 4,274 |
| Forced unblocks (`xcb_wait_for_special_event`) | 0 | 0 |
| Writes to still-published resources | 2,498 | 1,865 |
| Scanout rotations (GPU preservation copies) | 845 | 251 |
| GNOME GL waits over 8.33 ms | 94 | 0 |
| GL wait p50 / p95, ms | 2.70 / 7.86 | 2.73 / 5.81 |
| VirGL submit p50 / p95, ms | 0.16 / 3.85 | 0.13 / 3.10 |
| Submit start to callback p50 / p95, ms | 6.36 / 9.34 | 4.95 / 9.25 |
| Mean displayed FPS (Run 1 / Run 2 / Combined) | 81.28 / 79.05 / 80.16 | 85.68 / 83.28 / 84.48 |
| Peak gesture FPS | 95.90 | 106.48 |

Both runs independently gained +4.2 to +4.4 FPS (+5.4%), cut scanout preservation copies by 70.3%, eliminated all 94 GL waits over 8.33 ms, and required zero forced unblocks and zero extra GPU memory. Local traces and logs are saved as `build/adb-diagnostics/dri-bench*.{pftrace,txt}`, `dri-virgl*.log`, and `dri-x11*.log`.

## Firefox playback

On the Galaxy SM-F971B with four guest vCPUs, software decoding dropped fewer frames in Firefox than the MediaCodec bridge on the same H.264 1080p60 clip. The two 24-second trials per mode ran in software, MediaCodec, MediaCodec, software order with muted audio. Android reported `c2.qti.avc.decoder` for both MediaCodec trials. [Big Buck Bunny test clip](https://github.com/chthomos/video-media-samples/blob/master/big-buck-bunny-1080p-60fps-30sec.mp4)

| Decoder | Dropped frames | p95 frame callback gap | Active guest CPU time |
| --- | --- | --- | --- |
| Software | 496/1427 and 602/1427 | 58.7–64.4 ms | 77.3–79.1 s |
| MediaCodec | 1319/1463 and 1188/1427 | 98.2–125.2 ms | 47.1–49.2 s |

Packing and socket writes in the Android bridge took 15.2–16.6 ms at p95 across the two MediaCodec trials. Both modes used the same updated APK and bundled FFmpeg build. Firefox now defaults to software decoding and can use the system FFmpeg on a regular launch. [MediaCodec opt-in](README.md#firefox-graphics-and-video-on-uml)

Firefox also played short VP9 1080p30, VP8 720p30, and AV1 320×240 clips. Android logged no vendor decoder for those streams with the bridge enabled, so these are playback checks only. [WebM test clips](https://loremfile.dev/webm/) · [Chromium AV1 test clip](https://chromium.googlesource.com/chromium/src/+/master/test/data/bear-av1.mp4)

Run the benchmark from an UbuntuVM desktop terminal with Firefox installed. Use a local video-only clip, ideally at least 60 seconds long. Use the same clip, screen, and refresh rate for both trials. Run H.264, VP9, and AV1 separately.

```sh
python3 benchmark-firefox.py /path/to/1080p60-h264.mp4 --seconds 60
```

The script starts a fresh profile for each trial, keeps the same private FFmpeg in both, and reports dropped frames, the p95 gap between displayed frames, and total active guest CPU seconds. To reverse the trial order, run `--mode mediacodec` and `--mode software` separately. Between trials, compare Android CPU usage and thermal readings on the Fold. Use `adb logcat -s UbuntuVM` to check for the vendor decoder during the MediaCodec trial. A run where Firefox selected another decoder or the bridge fell back to software does not count as a MediaCodec sample. The `UbuntuVM MediaCodec planes to guest` Perfetto section measures frame packing and socket writes.

## How to Measure Improvements

| Scenario | What to measure |
| --- | --- |
| Minimized desktop with animation still running | Number of `glReadPixels` calls while minimized, CPU usage of the graphics process, and whether the first frame displays correctly after restoring the desktop |
| Scrolling and resizing an individual window | Guest and Android CPU usage, volume of pixel data transferred, dropped frames, and input latency |
| Active desktop | p50 and p95 latency from `RESOURCE_FLUSH` to presentation, area copied on the GPU, buffer occupancy, and switches to fallback mode |

For the hardware display path, the present fence returned by `ASurfaceTransactionStats_getPresentFenceFd` on supported devices can be used to timestamp presentation. Compare configurations at the same resolution with the same workload. [Present fence in the Android NDK](https://developer.android.com/ndk/reference/group/native-activity#asurfacetransactionstats_getpresentfencefd)

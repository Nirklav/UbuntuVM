# UbuntuVM Performance Benchmarks

## Galaxy SM-F971B

**4 vCPUs are a good default.** In the parallel CPU benchmark, increasing the count from 2 to 4 vCPUs reduced the median runtime from 1.83 to 0.71 s in GNOME and from 1.47 to 0.73 s in Openbox. At 120 Hz in GNOME, p95 latency from Android buffer readiness to presentation stayed around 15 ms at both vCPU counts.

With 4 vCPUs, the double-buffered test on a single Xorg server with VirGL produced about 55 window updates per second in GNOME and 16 in Openbox. The p95 wait for `XSync` was about 21 ms in GNOME and 96–98 ms in Openbox. The p95 latency from Android buffer readiness to presentation was about 14–15 ms in both sessions.

FFmpeg decoded 480 frames of 1080p60 H.264 in 8.0 s with software decoding and in 15.5–17.9 s with MediaCodec. Packing the YUV420 planes from MediaCodec and transferring them back to Ubuntu took 35–41 ms per frame at p95. Timing stopped once the decoded frames reached guest memory. [MediaCodecBridge](app/src/main/java/dev/ubuntuvm/app/MediaCodecBridge.java#L319) · [Frame reception in FFmpeg](build-ubuntu/mediacodec-ffmpeg.inc.c#L245)

Traces and summaries are in the local `build/adb-diagnostics/guest-display-bench` directory.

## How to Measure Improvements

| Scenario | What to measure |
| --- | --- |
| Minimized desktop with animation still running | Number of `glReadPixels` calls while minimized, CPU usage of the graphics process, and whether the first frame displays correctly after restoring the desktop |
| Scrolling and resizing an individual window | Guest and Android CPU usage, volume of pixel data transferred, dropped frames, and input latency |
| Active desktop | p50 and p95 latency from `RESOURCE_FLUSH` to presentation, area copied on the GPU, buffer occupancy, and switches to fallback mode |

For the hardware display path, the present fence returned by `ASurfaceTransactionStats_getPresentFenceFd` on supported devices can be used to timestamp presentation. Compare configurations at the same resolution with the same workload. [Present fence in the Android NDK](https://developer.android.com/ndk/reference/group/native-activity#asurfacetransactionstats_getpresentfencefd)

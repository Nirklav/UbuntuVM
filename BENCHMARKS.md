# UbuntuVM Performance Benchmarks

## Galaxy SM-F971B

**4 vCPUs are a good default.** In the parallel CPU benchmark, increasing the count from 2 to 4 vCPUs reduced the median runtime from 1.83 to 0.71 s in GNOME and from 1.47 to 0.73 s in Openbox. At 120 Hz in GNOME, p95 latency from Android buffer readiness to presentation stayed around 15 ms at both vCPU counts.

With 4 vCPUs, the double-buffered test on a single Xorg server with VirGL produced about 55 window updates per second in GNOME and 16 in Openbox. The p95 wait for `XSync` was about 21 ms in GNOME and 96–98 ms in Openbox. The p95 latency from Android buffer readiness to presentation was about 14–15 ms in both sessions.

FFmpeg decoded 480 frames of 1080p60 H.264 in 8.0 s with software decoding and in 15.5–17.9 s with MediaCodec. Packing the YUV420 planes from MediaCodec and transferring them back to Ubuntu took 35–41 ms per frame at p95. Timing stopped once the decoded frames reached guest memory. [MediaCodecBridge](app/src/main/java/dev/ubuntuvm/app/MediaCodecBridge.java#L319) · [Frame reception in FFmpeg](build-ubuntu/mediacodec-ffmpeg.inc.c#L245)

Traces and summaries are in the local `build/adb-diagnostics/guest-display-bench` directory.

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

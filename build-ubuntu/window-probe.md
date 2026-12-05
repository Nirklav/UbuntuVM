# Independent X11 window GPU probe

The probe checks whether a redirected X11 window survives the DRI3 → virtio-gpu → VirGL → Android Hardware Buffer path. It uses the existing desktop image as the input for a scratch copy and packages it in a separate debug app with ID `dev.ubuntuvm.app.windowprobe`.

Build the probe graphics backend from the repository root. The other Android services and the UML kernel come from the regular VM build.

```powershell
docker build --platform linux/amd64 --build-arg UBUNTUVM_WINDOW_PROBE=1 --target artifact --output type=local,dest=build/qemu-android/window-probe -f build-uml/android-services/Dockerfile.android build-uml/android-services
```

On a Linux build host with the QEMU sources, Android NDK, and Android native dependencies from the standard services build, set `UBUNTUVM_WINDOW_PROBE=1`, `UML_OUTPUT` to the absolute path of `build/qemu-android/window-probe`, and `QEMU_SOURCE` to a fresh copy of the pinned QEMU tree when running `build-android-uml-services.sh`.

Prepare the scratch guest in `UbuntuVM-Build` after rebuilding the standard guest runtime. The script verifies the disk and boot archive against `build/ubuntu-runtime/runtime.sha256` and writes the scratch disk and its own checksum manifest to `build/ubuntu-runtime/window-probe`. Prepare the scratch guest again after updating the standard guest runtime.

```sh
sh build-ubuntu/prepare-window-probe.sh
```

Shut down Ubuntu in any running probe app before replacing it. After installing the probe APK, clear `dev.ubuntuvm.app.windowprobe` so **Start Ubuntu** extracts the guest image from the new APK. This deletes the probe app's saved data, including its scratch guest disk.

```powershell
.\gradlew.bat :app:assembleDebug -PwithVm=true -PwindowProbe=true
if ($LASTEXITCODE -ne 0) { throw 'Probe APK build failed' }

$apk = 'app/build/outputs/apk/debug/app-debug.apk'
$probeId = 'dev.ubuntuvm.app.windowprobe'
$apkId = apkanalyzer manifest application-id $apk
if ($LASTEXITCODE -ne 0 -or $apkId -ne $probeId) { throw "Expected application ID $probeId" }

adb install -r $apk
if ($LASTEXITCODE -ne 0) { throw 'Probe APK installation failed' }
adb shell pm clear $probeId
if ($LASTEXITCODE -ne 0) { throw 'Probe app data reset failed' }
adb shell am start -n "$probeId/dev.ubuntuvm.app.MainActivity"
```

Select **Start Ubuntu** in the probe app. Wait for the guest service to create a patterned window under a plain cover. The test pattern alternates about every 30 seconds on the same resource. Read its latest request parameters from the Android log and write them atomically in the probe app's private directory.

```powershell
$log = adb logcat -d -s UbuntuVM
$latest = $log | Select-String 'UML VirGL window probe guest: (\d+ \d+ \d+ \d+ \d+ \d+ [01])' | Select-Object -Last 1
$request = $latest.Matches[0].Groups[1].Value
adb shell "run-as dev.ubuntuvm.app.windowprobe sh -c 'echo $request > files/uml/window-probe.tmp && mv files/uml/window-probe.tmp files/uml/window-probe.request'"
adb logcat -d -s UbuntuVM | Select-String 'UML VirGL window probe'
```

Repeat for both patterns. A valid result has a `PASS` for each pattern with the same window resource ID and a distinct desktop scanout ID. The host uses a GLES framebuffer blit, waits for an Android native fence, and checks the AHB with a GLES shader. The result from the GPU is a Boolean query. The guest holds the named pixmap, DMA-BUF, and imported GEM handle during the test.

On December 1, 2026, both patterns passed on a Galaxy SM-F971B with Adreno 840. The 320×240 window used VirGL resource `259`, stride `1280`, and DRM modifier `0` for both patterns. The desktop used scanout resources `88` and `160`. A request for the wrong pattern failed the GPU comparison.

This test covers a fixed-size, covered Xorg window and a one-shot AHB copy. The [separate app windows](../README.md#open-an-ubuntu-app-in-its-own-window) use TigerVNC. Using this GPU path for them requires a frame stream with production fences, plus verification of resizing, dialogs, and input.

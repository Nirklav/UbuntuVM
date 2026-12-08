# Local builds

- Reuse the output paths in the README on each build. The app debug APK goes to `app/build/outputs/apk/debug/app-debug.apk`. Rebuilds replace that APK in place.
- For final use, build the release variant with `:app:assembleRelease` and sign it with the existing Android debug keystore. Save the signed APK at `app/build/outputs/apk/release/app-release.apk`.
- Keep native and guest build inputs in `build/qemu-android`, `build/ubuntu-runtime`, `build/uml-desktop`, and `build/uml-android` as appropriate. Reuse `/tmp/ubuntuvm-uml-work` on the Linux filesystem for UML kernel builds.
- Run Ubuntu guest image and UML builds in the dedicated `UbuntuVM-Build` WSL distro. Keep Docker out of these build workflows.
- Keep Gradle output in its default project directories. If verification needs a temporary output directory, move the final artifacts to their standard paths and remove the temporary build copies after verification.
- For long-running Gradle, WSL, and ADB commands, wait 30–60 seconds between status checks. Keep the process running across checks.

## Guest image updates

- Build `system.img.gz` and `integration.cpio.gz` together in `build/ubuntu-runtime` and package both outputs from that build in the APK.
- Ship changes that existing disks need through the guest integration package. Update [the package build](build-ubuntu/package-integration.sh) when its file list, dependencies, or installation steps need to change. Increment [integration-version](build-ubuntu/integration-version) when the Debian package changes. Keep the version for base-image or boot archive changes that leave the package contents and metadata the same.
- Before completing a guest image update, verify that a fresh disk boots to the desktop and that a copy of an earlier supported UbuntuVM Ubuntu 24.04 GNOME disk boots with the new archive. For a new package version, test the in-place upgrade offline, check that the updated services work, and verify that a user file and locally edited package configuration survive. Confirm that a second boot reports the expected installed version and skips reinstalling it. Record the test results and any verification blockers.

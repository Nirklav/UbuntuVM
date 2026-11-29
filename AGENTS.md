# Local builds

- Reuse the output paths in the README on each build. The app debug APK goes to `app/build/outputs/apk/debug/app-debug.apk`. Rebuilds replace that APK in place.
- Keep native and guest build inputs in `build/qemu-android`, `build/ubuntu-runtime`, `build/uml-desktop`, and `build/uml-android` as appropriate. Reuse `/tmp/ubuntuvm-uml-work` on the Linux filesystem for UML kernel builds.
- Keep Gradle output in its default project directories. If verification needs a temporary output directory, move the final artifacts to their standard paths and remove the temporary build copies after verification.

# SmoothZoom 17T (0.1 experimental source)
An original **camera-only** libxposed module targeted at the user-provided Xiaomi Camera 6.7.000480.0 (versionCode 670004800). The previous module's old hard-coded class names are not present under those names in this APK. This implementation does not redistribute or modify either input APK.

## Status
Static DEX analysis verifies the declared types/signatures below. No installation, Android device test, or Android build has been performed in this workspace. This is a source project, **not an APK**. The Android SDK/build tooling is absent locally. The GitHub Actions workflow is included as a convenient build route; it has not been executed here.

## Build
Open the extracted project in Android Studio with Android SDK 36 and JDK 17, or use Gradle 8.13: `gradle :app:assembleDebug`. Alternatively, put the project contents (including the hidden .github directory) at the root of a private GitHub repository and start the **Build experimental APK** workflow on the Actions tab. Download the resulting artifact and extract app-debug.apk. Signing is the default Android debug signing for a test installation; preserve a consistent key for later updates. Do not upload the proprietary stock camera or original mod APK.

## First test
1. Disable the previous Camera Zoom Mod in Vector. Do not modify working Zygisk Next or Magic Mount.
2. Install the compiled test APK, enable SmoothZoom 17T in Vector, scope **only** com.android.camera. No System Framework / system_server. Reopen the settings app.
3. The first run defaults to observation-only, because the actual route active on the phone is not yet known.
4. Force-stop and open Camera. Select video mode and zoom several times. In Vector logs, look for SmoothZoom17T, READY, VIDEO_ZOOM and OBSERVE. Capture those lines.
5. If VIDEO_ZOOM appears, enable Smooth video zoom in the settings app, start with 250–300 ms, force-stop Camera, reopen, and test while not recording first. If stable, test a short recording. If only OBSERVE appears, send those logs: the active implementation may bypass the current smoother.
6. If Camera crashes, disable this module in Vector and force-stop/reopen Camera. No reboot normally needed for camera-only changes. Avoid a full restart on temporary root.

## Target details
- Input: com.android.camera, 6.7.000480.0, versionCode 670004800
- SHA-256: c3d717ba43e1be4d13875f94ad286f5eaa526936f7840a43646ca39bbf2634fe
- classes3.dex: r9.e.F0(float,int): boolean logs onZoomingActionUpdate and calls stock device-alive checks, range clamp and stock ratio update; r9.e.k1(): float reads current zoom; r9.e.P0(): Range returns stock zoom range. s9.L extends r9.e and logs VideoZoomManager.
- classes8.dex: Fn.f.h(float,int): void, jn.h.b(float,int): void and Om.p.l(float,int,Cw.c): Object are observed, not modified, because they may be used by newer zoom features.
- The experimental hook runs only on the main camera process and only interpolates the confirmed video-manager method on the main thread, with 120–500 ms duration and rate-limited 33 ms frames. It fails open on unexpected types/ranges; logs diagnostics. No camera HAL override or system process hook. Physical lens changes are still controlled by stock Camera. The delayed F0 return semantics and active route require device testing before stable release.

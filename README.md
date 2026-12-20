# CamTrack

Android app (Kotlin, Jetpack Compose, Material 3, CameraX) that tracks handheld camera motion with pins and exports 2D tracks for Blender's Movie Clip Editor.

## Workflow

1. Open the app. Pick **Portrait** or **Landscape** (locked while recording).
2. Pins appear automatically (Shi-Tomasi corners, pyramidal Lucas-Kanade tracking). Tap the video to add a pin, tap a pin to remove it. Adjust **Max pins**.
3. Press the red button to record. Press again to stop.
   - Video: `Movies/CamTrack/CamTrack_<time>.mp4`
   - Tracks: `Download/CamTrack/CamTrack_<time>.json`
4. **Share** both files to your PC.
5. Blender: in the app open **About > Blender add-on > Download .zip** (saved to `Download/CamTrack/CamTrack_Blender_Addon.zip`), copy it to your PC and install it (Preferences > Add-ons > Install from Disk). Open the video in the Movie Clip Editor, then Sidebar > CamTrack > **Import CamTrack JSON**.
   Optional: set focal length / sensor width, enable **Solve camera**.

### Share options

Tap **Share** on a project:
- **Share to apps**: the usual Android share sheet (video + JSON).
- **Save to Downloads**: copies video + JSON to `Download/Exports/CamTrack/`.
- **Share over Wi-Fi**: starts a small web server on the phone (stops when you close the dialog). Open the shown address in a browser on the same Wi-Fi/hotspot to download files, or paste it into Blender: 3D Viewport (or Movie Clip Editor) > press N > CamTrack tab > **Phone address**, then **Fetch from phone (Wi-Fi)**. It downloads the newest recording and shows the import dialog. No video or clip is needed to import the camera: the 3D Viewport panel keys the camera (ARCore position+rotation, or gyro rotation) and sets the timeline range. The 2D tracks still need the video open in the Movie Clip Editor. The address contains a random token; only people who have it can download.

### 3D preview

Tap the cube icon on a project to see the camera path and frustum in 3D (ARCore pose files show position + rotation, gyro files show rotation only). Drag to orbit, pinch to zoom, double-tap to reset, use the slider to scrub.

Coordinates are normalized, so the JSON also fits a higher-quality copy of the same video with the same framing.
If markers lag the video, use **Frame offset**. If they drift over time, set **Clip FPS** (default: detected from the clip).
Markers are interpolated with a cubic curve, one per video frame, so the pins stay smooth even when the phone analysed fewer frames than the video has.

## Build

CI (`.github/workflows/build.yml`) builds a debug APK on every push; download it from the run's artifacts. Tags `v*` attach the APK to a release.

Local: Android Studio, or `gradle assembleDebug` (JDK 17, Gradle 8.13).

## Sensor fusion (v2 JSON)

The engine fuses the gyro/accelerometer orientation with the image: the gyro predicts each pin's motion (K·R·K⁻¹) to seed Lucas-Kanade, and keeps pins on track through blur. It is only trusted while it agrees with the measured image motion. Each frame's camera orientation and the lens data are saved in the JSON (`camera`, `rotation`: world<-camera quaternions w,x,y,z, upright image axes, world z-up) and the Blender add-on keys a camera from them. 
On devices with ARCore (Google Play Services for AR) the app uses it instead of CameraX: ARCore's visual-inertial odometry gives a full camera pose (position + rotation) every frame, the picture is rendered and recorded from the same frames, and the JSON is version 3 (`camera.hfov/vfov` in radians of the recorded frame, `pose.t` and `pose.p` = tx,ty,tz,qx,qy,qz,qw per frame, world y-up, origin = where the session started). The Blender add-on keys a camera with that pose, so there is nothing to solve. Without ARCore the app falls back to CameraX + gyro (version 2, rotation only).

## JSON format

```
{"format":"camtrack","version":1,"video":"x.mp4","orientation":"portrait",
 "aspect_w":9,"aspect_h":16,"fps":30.0,"duration":12.3,"frames":370,
 "tracks":[{"id":1,"t":[sec...],"x":[0..1...],"y":[0..1...]}]}
```
`x`,`y`: upright frame, origin top-left.

## Releases and in-app update

Every push to `main` builds the APK and publishes release `v1.0.<run number>` automatically (versionCode = run number).
The app checks the latest release on start and via **Check for updates**, downloads the APK and opens the system installer.

Updates only install over an older build when both are signed with the same key. Create one private key and add it as repo secrets:

```
keytool -genkeypair -alias camtrack -keyalg RSA -keysize 2048 -validity 36500 -keystore camtrack.jks
base64 -w0 camtrack.jks     # value for KEYSTORE_B64 (macOS: base64 -i camtrack.jks)
```
Secrets: `KEYSTORE_B64` (that base64) and `KEYSTORE_PASSWORD` (store and key password; use the same for both). Keep `camtrack.jks` private and never commit it. Without the secrets every CI build gets a random debug key and the installer rejects the update.
The app checks the downloaded APK's signature before opening the installer and explains the problem if it differs. After the first build signed with your key, uninstall the old build once, then install the new one.

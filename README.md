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

### Export platforms

Tapping **Share** first asks which app or platform the export is for:
- **Blender**: CamTrack JSON + video, for VFX. The add-on loads the `.mp4` beside the JSON, matches FPS and resolution, sets it as camera background and composites your render over it.
- **Viontri (web)**: a `.miframes` camera animation (position and rotation, 1 m = 16 Viontri units) (camera only, no video). Put the camera at the origin with no rotation (any name), select it and use **Apply Preset**. Do not import CamTrack's `.json` in Viontri (it is not a model; Viontri answers "Unrecognized JSON model format"). After export CamTrack shows the camera FOV and the video plane size to use. Needs a recording with camera motion (ARCore or gyro). Pose glitches (duplicate timestamps, position spikes) are removed and position is smoothed before converting.
- **Mine-imator**: a `.miframes` camera animation (absolute position, rotation and vertical FOV, 1 m = 16 units, z-up) (camera only, no video). Add a camera in Mine-imator, select it, move the marker to the start and drop the file on the window. Set the project size to the video's aspect ratio. Written from Mine-imator's own source (keyframe format and camera rotation order).
- **Prisma 3D**: a `.prisma` project with one camera and its animation clip (left-handed y-up, Z mirrored). Open it in Prisma 3D. Needs a recording with camera motion.

Viontri and Prisma files are written to `Download/Exports/CamTrack/` and then handed to the share sheet (or only saved, with **Save to Downloads**).

### Share options

Tap **Share** on a project:
- **Share to apps**: the usual Android share sheet (video + JSON).
- **Save to Downloads**: copies video + JSON to `Download/Exports/CamTrack/`.
- **Share over Wi-Fi**: starts a small web server on the phone (stops when you close the dialog). Open the shown address in a browser on the same Wi-Fi/hotspot to download files, or paste it into Blender: 3D Viewport (or Movie Clip Editor) > press N > CamTrack tab > **Phone address**, then **Fetch from phone (Wi-Fi)**. It downloads the newest recording and shows the import dialog. No video or clip is needed to import the camera: the 3D Viewport panel keys the camera (ARCore position+rotation, or gyro rotation) and sets the timeline range. The 2D tracks still need the video open in the Movie Clip Editor. The address contains a random token; only people who have it can download.

### Mocap (beta)

Home > **Mocap (Beta)** records body motion with on-device pose detection (MediaPipe Pose Landmarker, 33 landmarks).
1. Use even light (not too bright, not too dim), keep the whole body in view, 2 to 3 m from the phone.
2. Press **Record**, move, press **Stop and review**.
3. The review pass rejects glitches, rebuilds missed frames (monotone cubic interpolation), resamples to 30 fps and smooths with a zero-phase adaptive filter. Compare raw (orange) and reviewed (green), tune **Smoothing**, then **Re-run review**.
4. **Save .bvh + .json** writes to `Download/CamTrack/Mocap/`. The skeleton is a T-pose humanoid with Unity/VRM bone names (Hips, Spine, Chest, Neck, Head, arms, legs), centimeters, Y up, facing +Z, so the BVH retargets to any model (Blender, Maya, Unity, Unreal). The JSON holds the same rig as local quaternions.

Limits: single person, one camera. Hips translation is estimated from the image and is approximate; fingers, clavicles and twist are not captured. The model (~9 MB) is bundled by CI or downloaded on first use.

### 3D preview

Tap the cube icon on a project to see the camera path and frustum in 3D (ARCore pose files show position + rotation, gyro files show rotation only). Drag to orbit, pinch to zoom, double-tap to reset, use the slider to scrub.

Coordinates are normalized, so the JSON also fits a higher-quality copy of the same video with the same framing.
If markers lag the video, use **Frame offset**. If they drift over time, set **Clip FPS** (default: detected from the clip).
Markers are interpolated with a cubic curve, one per video frame, so the pins stay smooth even when the phone analysed fewer frames than the video has.

## 🇮🇩 Bahasa Indonesia

# CamTrack

Aplikasi Android (Kotlin, Jetpack Compose, Material 3, CameraX) untuk melacak pergerakan kamera genggam menggunakan pin dan mengekspor track 2D ke Blender Movie Clip Editor.

## Alur Penggunaan

1. Buka aplikasi. Pilih **Portrait (Potret)** atau **Landscape (Lanskap)**. Orientasi akan terkunci selama perekaman.
2. Pin akan muncul secara otomatis (menggunakan deteksi sudut Shi-Tomasi dan pelacakan pyramidal Lucas-Kanade).
   - Ketuk video untuk menambahkan pin.
   - Ketuk pin untuk menghapusnya.
   - Atur jumlah maksimal pin melalui **Max pins**.
3. Tekan tombol merah untuk mulai merekam. Tekan kembali untuk menghentikan perekaman.
   - Video: `Movies/CamTrack/CamTrack_<time>.mp4`
   - Track: `Download/CamTrack/CamTrack_<time>.json`
4. **Bagikan** kedua file tersebut ke PC.
5. Di Blender, buka aplikasi dan masuk ke **About > Blender add-on > Download .zip**. File add-on akan disimpan di:
   `Download/CamTrack/CamTrack_Blender_Addon.zip`

   Salin file tersebut ke PC, lalu instal melalui **Preferences > Add-ons > Install from Disk**.

   Buka video di **Movie Clip Editor**, kemudian buka Sidebar > CamTrack > **Import CamTrack JSON**.

   Opsional: atur focal length / sensor width dan aktifkan **Solve camera**.

## Platform Ekspor

Saat mengetuk **Share**, pilih dulu aplikasi atau platform tujuan:
- **Blender**: JSON CamTrack + video, diimpor dengan add-on CamTrack.
- **Viontri (web)**: animasi kamera `.miframes` (posisi dan rotasi, 1 m = 16 unit Viontri). Letakkan kamera di titik asal tanpa rotasi, beri nama `Camera`, pilih, lalu impor file.
- **Mine-imator**: animasi kamera `.miframes` (posisi absolut, rotasi, dan FOV vertikal, 1 m = 16 unit, sumbu Z ke atas) beserta videonya. Tambah kamera di Mine-imator, pilih, taruh marker di awal, lalu seret file ke jendela. Samakan ukuran proyek dengan rasio video.
- **Prisma 3D**: proyek `.prisma` berisi satu kamera beserta klip animasinya. Buka di Prisma 3D.

Viontri dan Prisma membutuhkan rekaman yang memiliki gerakan kamera (ARCore atau gyro).

## Opsi Berbagi

Ketuk **Share** pada sebuah proyek untuk melihat pilihan berikut:

- **Share to apps**: Membuka menu berbagi Android seperti biasa untuk membagikan video dan file JSON.
- **Save to Downloads**: Menyalin video dan file JSON ke `Download/Exports/CamTrack/`.
- **Share over Wi-Fi**: Menjalankan server web kecil di ponsel (server akan berhenti ketika dialog ditutup).

  Buka alamat yang ditampilkan melalui browser di perangkat yang terhubung ke jaringan Wi-Fi atau hotspot yang sama untuk mengunduh file.

  Alternatifnya, masukkan alamat tersebut ke Blender melalui:

  **3D Viewport (atau Movie Clip Editor) > tekan N > tab CamTrack > Phone address > Fetch from phone (Wi-Fi)**

  Blender akan mengunduh rekaman terbaru dan menampilkan dialog impor.

  Kamu tidak memerlukan video atau clip untuk mengimpor kamera. Panel di 3D Viewport akan membuat keyframe kamera berdasarkan:
  - Posisi dan rotasi ARCore, atau
  - Rotasi gyro saja.

  Panel ini juga akan mengatur rentang timeline secara otomatis.

  Namun, track 2D tetap memerlukan video yang sudah dibuka di Movie Clip Editor.

  Alamat tersebut berisi token acak, sehingga hanya orang yang memiliki alamat tersebut yang dapat mengunduh file.

## Pratinjau 3D

Ketuk ikon kubus pada sebuah proyek untuk melihat jalur pergerakan kamera dan frustum dalam tampilan 3D.

- File pose ARCore menampilkan posisi dan rotasi kamera.
- File gyro hanya menampilkan rotasi kamera.

Kontrol pratinjau:
- **Drag**: Memutar tampilan kamera (orbit).
- **Pinch**: Memperbesar atau memperkecil tampilan (zoom).
- **Double-tap**: Mengatur ulang tampilan.
- **Slider**: Menggeser posisi pemutaran (scrub).

## Catatan Teknis

Koordinat menggunakan sistem normalisasi, sehingga file JSON juga kompatibel dengan salinan video berkualitas lebih tinggi selama framing-nya tetap sama.

Jika marker tidak sinkron dengan video:
- Gunakan **Frame offset** untuk menyesuaikan posisi frame.

Jika marker mengalami pergeseran seiring waktu:
- Atur **Clip FPS**. Secara default, FPS akan dideteksi secara otomatis dari video.

Marker diinterpolasi menggunakan kurva kubik, satu marker untuk setiap frame video. Dengan demikian, pergerakan pin tetap halus meskipun ponsel hanya menganalisis sebagian frame dari keseluruhan video.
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

package com.kintil555.camtrack.track

import androidx.annotation.DrawableRes
import com.kintil555.camtrack.R

/** Apps and platforms a recording can be exported for. */
enum class ExportTarget(
    val label: String,
    @DrawableRes val icon: Int,
    val subtitle: String,
    val extension: String,
    val tip: String,
    val steps: List<String>,
) {
    BLENDER(
        "Blender",
        R.drawable.ic_platform_blender,
        "CamTrack JSON + video (Blender add-on)",
        "json",
        "Import the JSON with the CamTrack add-on in Blender.",
        listOf(
            "Install the add-on once: in CamTrack open About > Blender add-on > Download .zip, copy it to your PC, then in Blender go to Preferences > Add-ons > Install from Disk.",
            "Send the recording to your PC: tap Share to apps or Save to Downloads, or use Share over Wi-Fi.",
            "In Blender press N in the 3D Viewport (or Movie Clip Editor) and open the CamTrack tab.",
            "Tap Import CamTrack JSON and pick the file, or paste the phone address and tap Fetch from phone (Wi-Fi).",
            "For the 2D tracks, open the video in the Movie Clip Editor first.",
        ),
    ),
    VIONTRI(
        "Viontri (web)",
        R.drawable.ic_platform_viontri,
        "Camera animation (.miframes)",
        "miframes",
        "Import the .miframes file in Viontri, then right-click the camera > Apply Preset. " +
            "Select the camera first (it must be at the origin, any name). The video is shared with it for the 3D scene.",
        listOf(
            "In Viontri add a camera and set its position to 0, 0, 0 and its rotation to 0. Any name works. The animation is added on top of the camera's current position and rotation.",
            "In CamTrack tap Share to apps or Save to Downloads (saved to Download/Exports/CamTrack/). Move the .miframes file to the device where you use Viontri.",
            "In Viontri drag and drop the .miframes file onto the window, or open the Library and tap Import File from Device.",
            "Move the playhead to the frame where the animation should start (usually 0).",
            "Select the camera, then right-click (long-press on a touch screen) it in the Outliner and choose Apply Preset...",
            "Pick the file name in the list (it has a file-up icon). A Success message appears and keyframes are added to the camera, one per frame.",
            "Set the camera's field of view to the vertical FOV CamTrack shows after export (.miframes cannot carry it).",
            "For VFX: add a plane, apply the shared video as its video texture, and size/place it as CamTrack shows (width x height, units in front of the camera). Put your 3D objects around it, then press Play.",
        ),
    ),
    MINE_IMATOR(
        "Mine-imator",
        R.drawable.ic_platform_mineimator,
        "Camera animation (.miframes) + video",
        "miframes",
        "Drop the .miframes on Mine-imator with a camera selected. It sets position, rotation and FOV.",
        listOf(
            "In CamTrack tap Share to apps or Save to Downloads (saved to Download/Exports/CamTrack/). Move the .miframes file and the video to your PC.",
            "In Mine-imator set the project size to the video's aspect ratio (CamTrack shows it after export, e.g. 1920x1080 for 16:9).",
            "Add a camera (Add > Camera) and select it in the timeline. Positions are absolute, so its starting position does not matter.",
            "Move the timeline marker to the frame where the animation should start (usually 0).",
            "Drag and drop the .miframes file onto the Mine-imator window. One keyframe per video frame is added to the camera, with position, rotation and field of view.",
            "Set the project tempo to the video's frame rate (the file is rescaled if it differs). The camera starts where the recording started (ARCore origin) with the ground about 1.5 m below it, 1 m = 16 units.",
            "For VFX, build your scene around the camera, render with a transparent background and composite the render over the video in a video editor.",
        ),
    ),
    PRISMA(
        "Prisma 3D",
        R.drawable.ic_platform_prisma,
        "Project with camera + animation (.prisma)",
        "prisma",
        "Open the .prisma file in Prisma 3D. It holds one camera with the tracked animation clip.",
        listOf(
            "In CamTrack tap Share to apps or Save to Downloads (saved to Download/Exports/CamTrack/). Move the .prisma file to the device where you use Prisma 3D.",
            "Open the .prisma file in Prisma 3D (share it to the app, or open it from the project list).",
            "The project has one camera. Select it and play its animation clip named \"Animasi\".",
            "The camera is in a left-handed y-up scene (Z is mirrored from ARCore) with the field of view of the recording, in metres.",
            "This export was reverse-engineered from a sample project and has not been tested in every Prisma 3D version; if the camera looks flipped, tell me.",
        ),
    ),
}

/** Targets that need the recording's video next to the converted file (to build or composite the shot). */
val ExportTarget.sharesVideo: Boolean
    get() = this == ExportTarget.VIONTRI || this == ExportTarget.MINE_IMATOR

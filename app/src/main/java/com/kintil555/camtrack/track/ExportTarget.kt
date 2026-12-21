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
) {
    BLENDER(
        "Blender",
        R.drawable.ic_platform_blender,
        "CamTrack JSON + video (Blender add-on)",
        "json",
        "Import the JSON with the CamTrack add-on in Blender.",
    ),
    VIONTRI(
        "Viontri (web)",
        R.drawable.ic_platform_viontri,
        "Camera animation (.miframes)",
        "miframes",
        "In Viontri, put the camera at the origin with no rotation, select it and import the .miframes file. " +
            "The camera must be named \"${ViontriExporter.PART_NAME}\".",
    ),
    PRISMA(
        "Prisma 3D",
        R.drawable.ic_platform_prisma,
        "Project with camera + animation (.prisma)",
        "prisma",
        "Open the .prisma file in Prisma 3D. It holds one camera with the tracked animation clip.",
    ),
}

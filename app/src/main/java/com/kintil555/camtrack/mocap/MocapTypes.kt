package com.kintil555.camtrack.mocap

/** MediaPipe Pose landmark indices used by the solver. */
internal object LM {
    const val NOSE = 0
    const val L_EAR = 7
    const val R_EAR = 8
    const val L_SH = 11
    const val R_SH = 12
    const val L_EL = 13
    const val R_EL = 14
    const val L_WR = 15
    const val R_WR = 16
    const val L_PINKY = 17
    const val R_PINKY = 18
    const val L_INDEX = 19
    const val R_INDEX = 20
    const val L_HIP = 23
    const val R_HIP = 24
    const val L_KNEE = 25
    const val R_KNEE = 26
    const val L_ANK = 27
    const val R_ANK = 28
    const val L_TOE = 31
    const val R_TOE = 32
    const val COUNT = 33
}

/**
 * Universal humanoid skeleton written to BVH/JSON. Bone names follow the Unity Humanoid / VRM
 * convention so retargeting tools (Blender Rokoko/Auto-Rig/Animation Retargeting, Unity, Unreal IK
 * Retargeter, Mixamo-style maps) can auto-map them. Rest pose is a T-pose: +Y up, +Z forward, the
 * character's left side on +X, bones pointing along +/-X (arms) and -Y (legs).
 */
object SK {
    const val HIPS = 0
    const val SPINE = 1
    const val CHEST = 2
    const val NECK = 3
    const val HEAD = 4
    const val L_UARM = 5
    const val L_LARM = 6
    const val L_HAND = 7
    const val R_UARM = 8
    const val R_LARM = 9
    const val R_HAND = 10
    const val L_ULEG = 11
    const val L_LLEG = 12
    const val L_FOOT = 13
    const val R_ULEG = 14
    const val R_LLEG = 15
    const val R_FOOT = 16
    const val J = 17

    val NAMES = listOf(
        "Hips", "Spine", "Chest", "Neck", "Head",
        "LeftUpperArm", "LeftLowerArm", "LeftHand",
        "RightUpperArm", "RightLowerArm", "RightHand",
        "LeftUpperLeg", "LeftLowerLeg", "LeftFoot",
        "RightUpperLeg", "RightLowerLeg", "RightFoot",
    )
    val PARENT = intArrayOf(-1, 0, 1, 2, 3, 2, 5, 6, 2, 8, 9, 0, 11, 12, 0, 14, 15)

    /** Leaf points (BVH "End Site"): the joint each one hangs off. */
    val END_PARENT = intArrayOf(HEAD, L_HAND, R_HAND, L_FOOT, R_FOOT)
    val END_NAMES = listOf("HeadTop", "LeftHandEnd", "RightHandEnd", "LeftToes", "RightToes")
    const val E = 5

    /** Preview points: all joints followed by the end sites. */
    const val PV = J + E

    /** Bone segments between preview points, as flat (from, to) pairs. */
    val BONES: IntArray = run {
        val l = ArrayList<Int>()
        for (j in 1 until J) { l.add(PARENT[j]); l.add(j) }
        for (e in 0 until E) { l.add(END_PARENT[e]); l.add(J + e) }
        l.toIntArray()
    }
}

/** One detected pose, straight from MediaPipe. */
class RawFrame(
    val tMs: Long,
    /** 33 x (x, y, z) world landmarks in meters, hip-centered; x right, y down, z away from the camera. */
    val world: FloatArray,
    /** 33 visibility scores 0..1. */
    val vis: FloatArray,
    /** 33 x (x, y) image landmarks normalized 0..1 in the upright frame, origin top-left. */
    val img: FloatArray,
)

class RawTake(val frames: List<RawFrame>, /** upright frame width / height */ val aspect: Float)

class MocapSettings(
    /** Output frame rate. */
    val fps: Int = 30,
    /** 0 = keep detail, 1 = very smooth. */
    val smoothing: Float = 0.6f,
    /** Estimate hips translation from the image (monocular, approximate). */
    val rootMotion: Boolean = true,
    val minVisibility: Float = 0.5f,
)

class MocapStats(
    val durationSec: Float,
    val rawFrames: Int,
    val outFrames: Int,
    /** Share of landmark samples that were missing or rejected and rebuilt by interpolation (0..1). */
    val interpolated: Float,
    val meanConfidence: Float,
    /** Mean limb acceleration before / after the review pass (m/s^2). */
    val jitterBefore: Float,
    val jitterAfter: Float,
)

/** Finished, reviewed and smoothed capture: a retargetable animation on the [SK] skeleton. */
class MocapClip(
    val fps: Int,
    val frames: Int,
    /** J x 3 offsets from the parent joint in the rest pose, meters. */
    val restOffsets: DoubleArray,
    /** E x 3 end-site offsets, meters. */
    val endOffsets: DoubleArray,
    /** frames x 3 hips position, meters (Y up). */
    val rootPos: FloatArray,
    /** frames x J x 4 local rotations (w, x, y, z). */
    val rot: FloatArray,
    /** frames x J x 3 local Euler angles in degrees, order [Z, X, Y] (BVH channel order), unwrapped. */
    val euler: FloatArray,
    /** frames x PV x 3 reviewed skeleton, hips-centered, for the preview. */
    val previewSmooth: FloatArray,
    /** frames x PV x 3 raw skeleton, hips-centered, for the preview comparison. */
    val previewRaw: FloatArray,
    val stats: MocapStats,
)

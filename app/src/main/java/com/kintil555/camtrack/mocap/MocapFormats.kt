package com.kintil555.camtrack.mocap

import java.util.Locale

/** Text exporters for a [MocapClip]. Both formats carry the same [SK] humanoid skeleton. */
object MocapFormats {

    private fun f(v: Double) = String.format(Locale.US, "%.4f", v)
    private fun f(v: Float) = String.format(Locale.US, "%.4f", v)

    private fun children(j: Int): List<Int> = (0 until SK.J).filter { SK.PARENT[it] == j }

    /**
     * Standard BVH: centimeters, Y up, character faces +Z, left side on +X, T-pose rest, channels
     * Xposition Yposition Zposition Zrotation Xrotation Yrotation for the root and Zrotation Xrotation
     * Yrotation for every other joint. Open it in Blender (File > Import > Motion Capture), Maya,
     * MotionBuilder, Unity or Unreal and retarget to any rig.
     */
    fun toBvh(c: MocapClip): String {
        val sb = StringBuilder(c.frames * SK.J * 28 + 4096)
        sb.append("HIERARCHY\n")
        val order = ArrayList<Int>()

        fun joint(j: Int, depth: Int) {
            val pad = "  ".repeat(depth)
            val o = j * 3
            val kind = if (SK.PARENT[j] < 0) "ROOT" else "JOINT"
            sb.append(pad).append(kind).append(' ').append(SK.NAMES[j]).append('\n')
            sb.append(pad).append("{\n")
            val offX = if (SK.PARENT[j] < 0) 0.0 else c.restOffsets[o] * 100.0
            val offY = if (SK.PARENT[j] < 0) 0.0 else c.restOffsets[o + 1] * 100.0
            val offZ = if (SK.PARENT[j] < 0) 0.0 else c.restOffsets[o + 2] * 100.0
            sb.append(pad).append("  OFFSET ").append(f(offX)).append(' ').append(f(offY)).append(' ').append(f(offZ)).append('\n')
            if (SK.PARENT[j] < 0) {
                sb.append(pad).append("  CHANNELS 6 Xposition Yposition Zposition Zrotation Xrotation Yrotation\n")
            } else {
                sb.append(pad).append("  CHANNELS 3 Zrotation Xrotation Yrotation\n")
            }
            order.add(j)
            for (ch in children(j)) joint(ch, depth + 1)
            for (e in 0 until SK.E) {
                if (SK.END_PARENT[e] != j) continue
                sb.append(pad).append("  End Site\n")
                sb.append(pad).append("  {\n")
                sb.append(pad).append("    OFFSET ").append(f(c.endOffsets[e * 3] * 100.0)).append(' ')
                    .append(f(c.endOffsets[e * 3 + 1] * 100.0)).append(' ')
                    .append(f(c.endOffsets[e * 3 + 2] * 100.0)).append('\n')
                sb.append(pad).append("  }\n")
            }
            sb.append(pad).append("}\n")
        }
        joint(SK.HIPS, 0)

        sb.append("MOTION\n")
        sb.append("Frames: ").append(c.frames).append('\n')
        sb.append("Frame Time: ").append(String.format(Locale.US, "%.6f", 1.0 / c.fps)).append('\n')
        for (k in 0 until c.frames) {
            sb.append(f(c.rootPos[k * 3] * 100f)).append(' ')
                .append(f(c.rootPos[k * 3 + 1] * 100f)).append(' ')
                .append(f(c.rootPos[k * 3 + 2] * 100f))
            for (j in order) {
                val b = (k * SK.J + j) * 3
                sb.append(' ').append(f(c.euler[b])).append(' ').append(f(c.euler[b + 1])).append(' ').append(f(c.euler[b + 2]))
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    /** Engine-neutral JSON: rest skeleton plus per-frame hips position and local quaternions (w, x, y, z). */
    fun toJson(c: MocapClip): String {
        val sb = StringBuilder(c.frames * SK.J * 40 + 2048)
        sb.append("{\"format\":\"camtrack-mocap\",\"version\":1,\"beta\":true")
        sb.append(",\"fps\":").append(c.fps).append(",\"frames\":").append(c.frames)
        sb.append(",\"units\":\"meters\",\"up\":\"+Y\",\"forward\":\"+Z\",\"left\":\"+X\",\"rest\":\"t-pose\"")
        sb.append(",\"joints\":[")
        for (j in 0 until SK.J) {
            if (j > 0) sb.append(',')
            sb.append("{\"name\":\"").append(SK.NAMES[j]).append("\",\"parent\":").append(SK.PARENT[j])
            sb.append(",\"offset\":[").append(f(c.restOffsets[j * 3])).append(',').append(f(c.restOffsets[j * 3 + 1]))
                .append(',').append(f(c.restOffsets[j * 3 + 2])).append("]}")
        }
        sb.append("],\"endSites\":[")
        for (e in 0 until SK.E) {
            if (e > 0) sb.append(',')
            sb.append("{\"name\":\"").append(SK.END_NAMES[e]).append("\",\"parent\":").append(SK.END_PARENT[e])
            sb.append(",\"offset\":[").append(f(c.endOffsets[e * 3])).append(',').append(f(c.endOffsets[e * 3 + 1]))
                .append(',').append(f(c.endOffsets[e * 3 + 2])).append("]}")
        }
        sb.append("],\"root\":[")
        for (i in 0 until c.frames * 3) {
            if (i > 0) sb.append(',')
            sb.append(f(c.rootPos[i]))
        }
        sb.append("],\"rot\":[")
        for (i in 0 until c.frames * SK.J * 4) {
            if (i > 0) sb.append(',')
            sb.append(f(c.rot[i]))
        }
        sb.append("]}")
        return sb.toString()
    }
}

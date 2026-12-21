package com.kintil555.camtrack.mocap

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Offline review pass for a raw pose recording:
 *  1. gate low-confidence landmarks and reject velocity spikes,
 *  2. rebuild missing samples and resample to a uniform frame rate (monotone cubic / PCHIP, no overshoot),
 *  3. zero-phase adaptive smoothing (One-Euro filter run forward and backward, averaged),
 *  4. fit a fixed-bone-length humanoid and convert joint positions to local rotations (any model can use them),
 *  5. estimate hips translation from the image (optional).
 */
object MocapSolver {

    private const val NL = LM.COUNT
    private const val NCH = NL * 3 + 3 // landmark xyz + root (hipX, hipY, torsoImg)
    private const val NV = NL + 1 // landmark validity + root validity
    private const val MAX_SPEED = 15.0 // m/s, faster = detector glitch
    private const val MAX_GAP = 0.6 // s, longer gaps are held instead of bridged
    private val FOOT_NORM = sqrt(0.45 * 0.45 + 0.89 * 0.89) // length of the rest foot direction (0, -0.45, 0.89)
    private const val CAM_VFOV_RAD = 50.0 * PI / 180.0 // assumed phone camera vertical FOV (root depth only)

    fun solve(take: RawTake, s: MocapSettings = MocapSettings(), progress: (Float) -> Unit = {}): MocapClip? {
        val fr = take.frames
        val n = fr.size
        if (n < 15) return null
        val t0 = fr[0].tMs
        val ts = DoubleArray(n) { (fr[it].tMs - t0) / 1000.0 }
        val dur = ts[n - 1]
        if (dur < 0.4) return null
        val fps = s.fps.coerceIn(10, 60)
        val m = floor(dur * fps).toInt() + 1
        val aspect = take.aspect.toDouble()

        // ---- 1. channels + validity -------------------------------------------------------------
        val raw = Array(NCH) { DoubleArray(n) }
        val ok = Array(NV) { BooleanArray(n) }
        var confSum = 0.0
        var confN = 0
        for (i in 0 until n) {
            val f = fr[i]
            for (l in 0 until NL) {
                // MediaPipe (x right, y down, z away) -> Y-up, subject faces +Z, subject's left on +X.
                raw[l * 3][i] = f.world[l * 3].toDouble()
                raw[l * 3 + 1][i] = -f.world[l * 3 + 1].toDouble()
                raw[l * 3 + 2][i] = -f.world[l * 3 + 2].toDouble()
                ok[l][i] = f.vis[l] >= s.minVisibility
                confSum += f.vis[l]
                confN++
            }
            val hx = ((f.img[LM.L_HIP * 2] + f.img[LM.R_HIP * 2]) * 0.5 - 0.5) * aspect
            val hy = 0.5 - (f.img[LM.L_HIP * 2 + 1] + f.img[LM.R_HIP * 2 + 1]) * 0.5
            val sx = ((f.img[LM.L_SH * 2] + f.img[LM.R_SH * 2]) * 0.5 - 0.5) * aspect
            val sy = 0.5 - (f.img[LM.L_SH * 2 + 1] + f.img[LM.R_SH * 2 + 1]) * 0.5
            raw[NL * 3][i] = hx
            raw[NL * 3 + 1][i] = hy
            raw[NL * 3 + 2][i] = sqrt((sx - hx) * (sx - hx) + (sy - hy) * (sy - hy))
            ok[NL][i] = ok[LM.L_HIP][i] && ok[LM.R_HIP][i] && ok[LM.L_SH][i] && ok[LM.R_SH][i]
        }
        val coreOk = (0 until n).count { ok[NL][it] }
        if (coreOk < 10) return null

        // Velocity gate: drop a sample that jumps too fast from the last accepted one.
        var rejected = 0
        for (l in 0 until NL) {
            var last = -1
            for (i in 0 until n) {
                if (!ok[l][i]) continue
                if (last < 0) { last = i; continue }
                val dt = ts[i] - ts[last]
                val dx = raw[l * 3][i] - raw[l * 3][last]
                val dy = raw[l * 3 + 1][i] - raw[l * 3 + 1][last]
                val dz = raw[l * 3 + 2][i] - raw[l * 3 + 2][last]
                val v = sqrt(dx * dx + dy * dy + dz * dz) / maxOf(dt, 1e-3)
                if (v > MAX_SPEED && dt < 0.25) {
                    ok[l][i] = false
                    rejected++
                } else {
                    last = i
                }
            }
        }
        progress(0.15f)

        // ---- 2. rebuild + uniform resample (PCHIP) ---------------------------------------------
        val grid = DoubleArray(m) { it.toDouble() / fps }
        val res = Array(NCH) { DoubleArray(m) }
        var interpolatedSamples = 0
        var totalSamples = 0
        for (c in 0 until NCH) {
            val vi = if (c < NL * 3) c / 3 else NL
            val idx = (0 until n).filter { ok[vi][it] }
            if (idx.isEmpty()) {
                // Landmark never seen: keep it at the subject centre so nothing explodes.
                continue
            }
            val px = DoubleArray(idx.size) { ts[idx[it]] }
            val py = DoubleArray(idx.size) { raw[c][idx[it]] }
            val p = Pchip(px, py)
            for (k in 0 until m) res[c][k] = p.at(grid[k], MAX_GAP)
            if (c % 3 == 0 && c < NL * 3) {
                // Count how many output frames have no valid sample close by.
                var j = 0
                for (k in 0 until m) {
                    while (j + 1 < idx.size && px[j + 1] < grid[k]) j++
                    val near = minOf(abs(px[j] - grid[k]), if (j + 1 < idx.size) abs(px[j + 1] - grid[k]) else 1e9)
                    if (near > 0.75 / fps) interpolatedSamples++
                    totalSamples++
                }
            }
        }
        progress(0.35f)

        // ---- 3. zero-phase One-Euro smoothing ---------------------------------------------------
        val sm = Array(NCH) { DoubleArray(m) }
        val minCut = 4.0 + (1.0 - 4.0) * s.smoothing.coerceIn(0f, 1f)
        for (c in 0 until NCH) {
            val isLandmark = c < NL * 3
            val mc = if (isLandmark) minCut else if (c == NL * 3 + 2) 0.5 else 1.0
            val beta = if (isLandmark) 1.5 else 0.0
            sm[c] = zeroPhaseOneEuro(res[c], fps.toDouble(), mc, beta)
        }
        progress(0.55f)

        // ---- 4. fixed-length humanoid + rotations -----------------------------------------------
        val lmS = Array(m) { k -> Array(NL) { l -> V3(sm[l * 3][k], sm[l * 3 + 1][k], sm[l * 3 + 2][k]) } }
        val lmR = Array(m) { k -> Array(NL) { l -> V3(res[l * 3][k], res[l * 3 + 1][k], res[l * 3 + 2][k]) } }
        val rest = Rest.measure(lmS)

        val rot = FloatArray(m * SK.J * 4)
        val euler = FloatArray(m * SK.J * 3)
        val prevEuler = DoubleArray(SK.J * 3)
        val rootPos = FloatArray(m * 3)
        val pvSm = FloatArray(m * SK.PV * 3)
        val pvRaw = FloatArray(m * SK.PV * 3)

        // Root translation from image position and apparent torso size (pinhole model).
        val f = 0.5 / kotlin.math.tan(CAM_VFOV_RAD / 2.0)
        val rx = DoubleArray(m)
        val ry = DoubleArray(m)
        val rz = DoubleArray(m)
        for (k in 0 until m) {
            val torsoImg = maxOf(sm[NL * 3 + 2][k], 0.05)
            val d = f * rest.torso / torsoImg
            rx[k] = sm[NL * 3][k] * d / f
            ry[k] = sm[NL * 3 + 1][k] * d / f
            rz[k] = -d
        }
        val head = minOf(10, m)
        val x0 = median(rx.copyOfRange(0, head))
        val y0 = median(ry.copyOfRange(0, head))
        val z0 = median(rz.copyOfRange(0, head))

        val qLocal = arrayOfNulls<Q>(SK.J)
        for (k in 0 until m) {
            val pose = rest.solve(lmS[k])
            for (j in 0 until SK.J) qLocal[j] = pose[j]
            for (j in 0 until SK.J) {
                val q = pose[j]
                val b = (k * SK.J + j) * 4
                rot[b] = q.w.toFloat(); rot[b + 1] = q.x.toFloat(); rot[b + 2] = q.y.toFloat(); rot[b + 3] = q.z.toFloat()
                val e = q.eulerZXY()
                for (a in 0 until 3) {
                    var v = e[a]
                    if (k > 0) {
                        val pv = prevEuler[j * 3 + a]
                        while (v - pv > 180.0) v -= 360.0
                        while (v - pv < -180.0) v += 360.0
                    }
                    prevEuler[j * 3 + a] = v
                    euler[(k * SK.J + j) * 3 + a] = v.toFloat()
                }
            }
            if (s.rootMotion) {
                rootPos[k * 3] = (rx[k] - x0).toFloat()
                rootPos[k * 3 + 1] = (rest.hipHeight + (ry[k] - y0)).toFloat()
                rootPos[k * 3 + 2] = (rz[k] - z0).toFloat()
            } else {
                rootPos[k * 3 + 1] = rest.hipHeight.toFloat()
            }
            val fk = rest.fk(qLocal.requireNoNulls())
            val hips = V3.ZERO
            for (p in 0 until SK.PV) {
                val b = (k * SK.PV + p) * 3
                pvSm[b] = (fk[p].x - hips.x).toFloat(); pvSm[b + 1] = (fk[p].y - hips.y).toFloat(); pvSm[b + 2] = (fk[p].z - hips.z).toFloat()
            }
            val rawPts = rest.points(lmR[k])
            val c0 = rawPts[0]
            for (p in 0 until SK.PV) {
                val b = (k * SK.PV + p) * 3
                pvRaw[b] = (rawPts[p].x - c0.x).toFloat(); pvRaw[b + 1] = (rawPts[p].y - c0.y).toFloat(); pvRaw[b + 2] = (rawPts[p].z - c0.z).toFloat()
            }
            if (k % 32 == 0) progress(0.55f + 0.4f * k / m)
        }

        val stats = MocapStats(
            durationSec = dur.toFloat(),
            rawFrames = n,
            outFrames = m,
            interpolated = if (totalSamples > 0) interpolatedSamples.toFloat() / totalSamples else 0f,
            meanConfidence = (confSum / maxOf(confN, 1)).toFloat(),
            jitterBefore = limbJitter(lmR, fps).toFloat(),
            jitterAfter = limbJitter(lmS, fps).toFloat(),
        )
        progress(1f)
        return MocapClip(fps, m, rest.offsets(), rest.endOffsets(), rootPos, rot, euler, pvSm, pvRaw, stats)
    }

    /** Mean magnitude of wrist/ankle acceleration relative to the hips (m/s^2). */
    private fun limbJitter(lm: Array<Array<V3>>, fps: Int): Double {
        val ids = intArrayOf(LM.L_WR, LM.R_WR, LM.L_ANK, LM.R_ANK)
        var sum = 0.0
        var cnt = 0
        val dt2 = 1.0 / (fps.toDouble() * fps)
        for (k in 1 until lm.size - 1) {
            for (id in ids) {
                val c0 = V3.mid(lm[k - 1][LM.L_HIP], lm[k - 1][LM.R_HIP])
                val c1 = V3.mid(lm[k][LM.L_HIP], lm[k][LM.R_HIP])
                val c2 = V3.mid(lm[k + 1][LM.L_HIP], lm[k + 1][LM.R_HIP])
                val a = (lm[k + 1][id] - c2) - (lm[k][id] - c1) * 2.0 + (lm[k - 1][id] - c0)
                sum += a.len() / dt2
                cnt++
            }
        }
        return if (cnt == 0) 0.0 else sum / cnt
    }

    // ---- filters ---------------------------------------------------------------------------------

    private fun alpha(cutoff: Double, dt: Double): Double {
        val tau = 1.0 / (2.0 * PI * cutoff)
        return 1.0 / (1.0 + tau / dt)
    }

    private fun oneEuro(x: DoubleArray, fps: Double, minCut: Double, beta: Double, reverse: Boolean): DoubleArray {
        val out = DoubleArray(x.size)
        if (x.isEmpty()) return out
        val dt = 1.0 / fps
        val n = x.size
        val first = if (reverse) n - 1 else 0
        var xHat = x[first]
        var dxHat = 0.0
        out[first] = xHat
        var i = first
        for (step in 1 until n) {
            i += if (reverse) -1 else 1
            val dx = (x[i] - xHat) / dt
            dxHat += alpha(1.0, dt) * (dx - dxHat)
            val cutoff = minCut + beta * abs(dxHat)
            xHat += alpha(cutoff, dt) * (x[i] - xHat)
            out[i] = xHat
        }
        return out
    }

    /** Forward and backward One-Euro passes averaged: the lag of one cancels the lead of the other. */
    private fun zeroPhaseOneEuro(x: DoubleArray, fps: Double, minCut: Double, beta: Double): DoubleArray {
        val a = oneEuro(x, fps, minCut, beta, false)
        val b = oneEuro(x, fps, minCut, beta, true)
        return DoubleArray(x.size) { (a[it] + b[it]) * 0.5 }
    }

    /** Monotone piecewise cubic Hermite interpolation (Fritsch-Carlson). */
    private class Pchip(val x: DoubleArray, val y: DoubleArray) {
        private val d = DoubleArray(x.size)

        init {
            val n = x.size
            if (n >= 2) {
                val h = DoubleArray(n - 1) { x[it + 1] - x[it] }
                val del = DoubleArray(n - 1) { (y[it + 1] - y[it]) / h[it] }
                if (n == 2) {
                    d[0] = del[0]; d[1] = del[0]
                } else {
                    for (k in 1 until n - 1) {
                        d[k] = if (del[k - 1] * del[k] <= 0.0) {
                            0.0
                        } else {
                            val w1 = 2 * h[k] + h[k - 1]
                            val w2 = h[k] + 2 * h[k - 1]
                            (w1 + w2) / (w1 / del[k - 1] + w2 / del[k])
                        }
                    }
                    d[0] = endSlope(h[0], h[1], del[0], del[1])
                    d[n - 1] = endSlope(h[n - 2], h[n - 3], del[n - 2], del[n - 3])
                }
            }
        }

        private fun endSlope(h0: Double, h1: Double, d0: Double, d1: Double): Double {
            var s = ((2 * h0 + h1) * d0 - h0 * d1) / (h0 + h1)
            if (s * d0 <= 0.0) {
                s = 0.0
            } else if (d0 * d1 <= 0.0 && abs(s) > 3 * abs(d0)) {
                s = 3 * d0
            }
            return s
        }

        fun at(q: Double, maxGap: Double): Double {
            val n = x.size
            if (n == 1 || q <= x[0]) return y[0]
            if (q >= x[n - 1]) return y[n - 1]
            var lo = 0
            var hi = n - 1
            while (hi - lo > 1) {
                val mid = (lo + hi) ushr 1
                if (x[mid] <= q) lo = mid else hi = mid
            }
            val h = x[lo + 1] - x[lo]
            if (h > maxGap) return if (q - x[lo] < x[lo + 1] - q) y[lo] else y[lo + 1]
            val t = (q - x[lo]) / h
            val t2 = t * t
            val t3 = t2 * t
            return (2 * t3 - 3 * t2 + 1) * y[lo] + (t3 - 2 * t2 + t) * h * d[lo] +
                (-2 * t3 + 3 * t2) * y[lo + 1] + (t3 - t2) * h * d[lo + 1]
        }
    }

    // ---- skeleton fitting ------------------------------------------------------------------------

    /** Subject-sized T-pose skeleton with the math to pose it from landmarks. */
    private class Rest(
        val torso: Double,
        val hw: Double,
        val sw: Double,
        val ua: Double,
        val fa: Double,
        val hand: Double,
        val th: Double,
        val sh: Double,
        val foot: Double,
        val headLen: Double,
    ) {
        val hipHeight = th + sh + foot * 0.45

        fun offsets(): DoubleArray = doubleArrayOf(
            0.0, 0.0, 0.0, // Hips
            0.0, 0.35 * torso, 0.0, // Spine
            0.0, 0.35 * torso, 0.0, // Chest
            0.0, 0.3 * torso + 0.3 * headLen, 0.0, // Neck
            0.0, 0.45 * headLen, 0.0, // Head
            sw, 0.3 * torso, 0.0, // LeftUpperArm
            ua, 0.0, 0.0, // LeftLowerArm
            fa, 0.0, 0.0, // LeftHand
            -sw, 0.3 * torso, 0.0, // RightUpperArm
            -ua, 0.0, 0.0,
            -fa, 0.0, 0.0,
            hw, 0.0, 0.0, // LeftUpperLeg
            0.0, -th, 0.0,
            0.0, -sh, 0.0,
            -hw, 0.0, 0.0, // RightUpperLeg
            0.0, -th, 0.0,
            0.0, -sh, 0.0,
        )

        fun endOffsets(): DoubleArray = doubleArrayOf(
            0.0, 0.6 * headLen, 0.0, // HeadTop
            hand, 0.0, 0.0, // LeftHandEnd
            -hand, 0.0, 0.0, // RightHandEnd
            0.0, -0.45 / FOOT_NORM * foot, 0.89 / FOOT_NORM * foot, // LeftToes
            0.0, -0.45 / FOOT_NORM * foot, 0.89 / FOOT_NORM * foot, // RightToes
        )

        private val off: Array<V3> = offsets().let { o -> Array(SK.J) { V3(o[it * 3], o[it * 3 + 1], o[it * 3 + 2]) } }
        private val endOff: Array<V3> = endOffsets().let { o -> Array(SK.E) { V3(o[it * 3], o[it * 3 + 1], o[it * 3 + 2]) } }
        private val footRest = V3(0.0, -0.45, 0.89).norm()

        /** Local rotations (parent space) that pose the skeleton like the landmarks [p]. */
        fun solve(p: Array<V3>): Array<Q> {
            val hipC = V3.mid(p[LM.L_HIP], p[LM.R_HIP])
            val shC = V3.mid(p[LM.L_SH], p[LM.R_SH])
            val up = shC - hipC
            val earC = V3.mid(p[LM.L_EAR], p[LM.R_EAR])

            val g = arrayOfNulls<Q>(SK.J)
            val gHips = frame(p[LM.L_HIP] - p[LM.R_HIP], up)
            val gChest = frame(p[LM.L_SH] - p[LM.R_SH], up)
            g[SK.HIPS] = gHips
            g[SK.CHEST] = gChest
            g[SK.SPINE] = Q.slerp(gHips, gChest, 0.5)

            // Head: x from the ears, z from the nose.
            val hx = (p[LM.L_EAR] - p[LM.R_EAR]).norm(V3(1.0, 0.0, 0.0))
            val fwd0 = p[LM.NOSE] - earC
            val hz = (fwd0 - hx * (fwd0 dot hx)).norm(V3(0.0, 0.0, 1.0))
            val hy = hz cross hx
            val gHead = Q.fromBasis(hx, hy, hz)
            g[SK.HEAD] = gHead
            g[SK.NECK] = Q.slerp(gChest, gHead, 0.5)

            val lHandC = V3.mid(p[LM.L_PINKY], p[LM.L_INDEX])
            val rHandC = V3.mid(p[LM.R_PINKY], p[LM.R_INDEX])
            val px = V3(1.0, 0.0, 0.0)
            val nx = V3(-1.0, 0.0, 0.0)
            val dn = V3(0.0, -1.0, 0.0)
            g[SK.L_UARM] = swing(gChest, px, p[LM.L_EL] - p[LM.L_SH])
            g[SK.L_LARM] = swing(g[SK.L_UARM]!!, px, p[LM.L_WR] - p[LM.L_EL])
            g[SK.L_HAND] = swing(g[SK.L_LARM]!!, px, lHandC - p[LM.L_WR])
            g[SK.R_UARM] = swing(gChest, nx, p[LM.R_EL] - p[LM.R_SH])
            g[SK.R_LARM] = swing(g[SK.R_UARM]!!, nx, p[LM.R_WR] - p[LM.R_EL])
            g[SK.R_HAND] = swing(g[SK.R_LARM]!!, nx, rHandC - p[LM.R_WR])
            g[SK.L_ULEG] = swing(gHips, dn, p[LM.L_KNEE] - p[LM.L_HIP])
            g[SK.L_LLEG] = swing(g[SK.L_ULEG]!!, dn, p[LM.L_ANK] - p[LM.L_KNEE])
            g[SK.L_FOOT] = swing(g[SK.L_LLEG]!!, footRest, p[LM.L_TOE] - p[LM.L_ANK])
            g[SK.R_ULEG] = swing(gHips, dn, p[LM.R_KNEE] - p[LM.R_HIP])
            g[SK.R_LLEG] = swing(g[SK.R_ULEG]!!, dn, p[LM.R_ANK] - p[LM.R_KNEE])
            g[SK.R_FOOT] = swing(g[SK.R_LLEG]!!, footRest, p[LM.R_TOE] - p[LM.R_ANK])

            return Array(SK.J) { j ->
                val par = SK.PARENT[j]
                if (par < 0) g[j]!! else (g[par]!!.conj() * g[j]!!).normalized()
            }
        }

        /** Orthonormal body frame (columns x = left, y = up, z = forward) from a left-right axis and an up hint. */
        private fun frame(lr: V3, upHint: V3): Q {
            val x = lr.norm(V3(1.0, 0.0, 0.0))
            val y = (upHint - x * (upHint dot x)).norm(V3(0.0, 1.0, 0.0))
            val z = x cross y
            return Q.fromBasis(x, y, z)
        }

        /** Rotate so a bone that points along [restDir] in the parent's frame ends up pointing along [obs]. */
        private fun swing(gParent: Q, restDir: V3, obs: V3): Q {
            val exp = gParent.rotate(restDir)
            return (Q.arc(exp, obs.norm(exp)) * gParent).normalized()
        }

        /** Forward kinematics with the hips at the origin: joints then end sites. */
        fun fk(local: Array<Q>): Array<V3> {
            val g = arrayOfNulls<Q>(SK.J)
            val pos = arrayOfNulls<V3>(SK.J)
            for (j in 0 until SK.J) {
                val par = SK.PARENT[j]
                if (par < 0) {
                    g[j] = local[j]
                    pos[j] = V3.ZERO
                } else {
                    g[j] = (g[par]!! * local[j]).normalized()
                    pos[j] = pos[par]!! + g[par]!!.rotate(off[j])
                }
            }
            return Array(SK.PV) { i ->
                if (i < SK.J) pos[i]!! else {
                    val e = i - SK.J
                    val par = SK.END_PARENT[e]
                    pos[par]!! + g[par]!!.rotate(endOff[e])
                }
            }
        }

        /** The same preview points measured straight from the landmarks (no fitting). */
        fun points(p: Array<V3>): Array<V3> {
            val hipC = V3.mid(p[LM.L_HIP], p[LM.R_HIP])
            val shC = V3.mid(p[LM.L_SH], p[LM.R_SH])
            val earC = V3.mid(p[LM.L_EAR], p[LM.R_EAR])
            val neck = V3.lerp(shC, earC, 0.3)
            val head = V3.lerp(shC, earC, 0.75)
            val headTop = head + (head - neck).norm() * (0.6 * headLen)
            return arrayOf(
                hipC,
                V3.lerp(hipC, shC, 0.35),
                V3.lerp(hipC, shC, 0.7),
                neck,
                head,
                p[LM.L_SH], p[LM.L_EL], p[LM.L_WR],
                p[LM.R_SH], p[LM.R_EL], p[LM.R_WR],
                p[LM.L_HIP], p[LM.L_KNEE], p[LM.L_ANK],
                p[LM.R_HIP], p[LM.R_KNEE], p[LM.R_ANK],
                headTop,
                V3.mid(p[LM.L_PINKY], p[LM.L_INDEX]),
                V3.mid(p[LM.R_PINKY], p[LM.R_INDEX]),
                p[LM.L_TOE],
                p[LM.R_TOE],
            )
        }

        companion object {
            /** Bone lengths: median over all frames, left/right averaged so the rig is symmetric. */
            fun measure(lm: Array<Array<V3>>): Rest {
                fun med(f: (Array<V3>) -> Double): Double = median(DoubleArray(lm.size) { f(lm[it]) })
                fun avg(a: Double, b: Double) = (a + b) * 0.5
                val torso = med { V3.mid(it[LM.L_SH], it[LM.R_SH]).minus(V3.mid(it[LM.L_HIP], it[LM.R_HIP])).len() }
                val hw = med { (it[LM.L_HIP] - it[LM.R_HIP]).len() } * 0.5
                val sw = med { (it[LM.L_SH] - it[LM.R_SH]).len() } * 0.5
                val ua = avg(med { (it[LM.L_EL] - it[LM.L_SH]).len() }, med { (it[LM.R_EL] - it[LM.R_SH]).len() })
                val fa = avg(med { (it[LM.L_WR] - it[LM.L_EL]).len() }, med { (it[LM.R_WR] - it[LM.R_EL]).len() })
                val hand = avg(
                    med { (V3.mid(it[LM.L_PINKY], it[LM.L_INDEX]) - it[LM.L_WR]).len() },
                    med { (V3.mid(it[LM.R_PINKY], it[LM.R_INDEX]) - it[LM.R_WR]).len() },
                )
                val th = avg(med { (it[LM.L_KNEE] - it[LM.L_HIP]).len() }, med { (it[LM.R_KNEE] - it[LM.R_HIP]).len() })
                val sh = avg(med { (it[LM.L_ANK] - it[LM.L_KNEE]).len() }, med { (it[LM.R_ANK] - it[LM.R_KNEE]).len() })
                val foot = avg(med { (it[LM.L_TOE] - it[LM.L_ANK]).len() }, med { (it[LM.R_TOE] - it[LM.R_ANK]).len() })
                val headLen = med { V3.mid(it[LM.L_EAR], it[LM.R_EAR]).minus(V3.mid(it[LM.L_SH], it[LM.R_SH])).len() }
                // Keep lengths sane even if the take is mostly garbage.
                return Rest(
                    torso = clampD(torso, 0.2, 0.8),
                    hw = clampD(hw, 0.05, 0.25),
                    sw = clampD(sw, 0.1, 0.35),
                    ua = clampD(ua, 0.15, 0.45),
                    fa = clampD(fa, 0.15, 0.45),
                    hand = clampD(hand, 0.04, 0.2),
                    th = clampD(th, 0.25, 0.7),
                    sh = clampD(sh, 0.25, 0.7),
                    foot = clampD(foot, 0.08, 0.35),
                    headLen = clampD(headLen, 0.1, 0.4),
                )
            }
        }
    }
}

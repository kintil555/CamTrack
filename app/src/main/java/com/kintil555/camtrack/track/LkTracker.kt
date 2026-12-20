package com.kintil555.camtrack.track

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Grayscale image pyramid (float 0..255). Level 0 is full size and lightly pre-blurred
 * ([1 2 1] separable) so sensor noise does not pull the LK solution around.
 */
class Pyramid(private val levels: Int) {
    var w = 0
        private set
    var h = 0
        private set
    var lw = IntArray(0)
        private set
    var lh = IntArray(0)
        private set
    var img: Array<FloatArray> = emptyArray()
        private set

    private var tmp = FloatArray(0)
    private var row = ByteArray(0)
    private val hist = IntArray(256)

    /** Estimated sensor noise (std dev, gray levels) of the last frame, before blurring. */
    var sigma = 0f
        private set

    val levelCount: Int get() = levels

    fun ensure(width: Int, height: Int) {
        if (width == w && height == h && img.isNotEmpty()) return
        w = width
        h = height
        lw = IntArray(levels) { max(1, width shr it) }
        lh = IntArray(levels) { max(1, height shr it) }
        img = Array(levels) { FloatArray(lw[it] * lh[it]) }
        tmp = FloatArray(width * height)
        row = ByteArray(width)
    }

    /**
     * Robust noise level: median of a sparse Laplacian-like response (Immerkaer), so edges and
     * texture, which are rare, do not inflate it. Used to keep detection off pure noise.
     */
    private fun estimateNoise(raw: FloatArray) {
        hist.fill(0)
        var cnt = 0
        var y = 2
        while (y < h - 2) {
            var x = 2
            while (x < w - 2) {
                val p = y * w + x
                val r = raw[p - w - 1] - 2f * raw[p - w] + raw[p - w + 1] -
                    2f * raw[p - 1] + 4f * raw[p] - 2f * raw[p + 1] +
                    raw[p + w - 1] - 2f * raw[p + w] + raw[p + w + 1]
                hist[min(255, abs(r).toInt())]++
                cnt++
                x += 3
            }
            y += 3
        }
        var acc = 0
        var med = 0
        while (med < 255 && acc + hist[med] < cnt / 2) {
            acc += hist[med]
            med++
        }
        sigma = (med + 0.5f) / (0.6745f * 6f)
    }

    /** Fill level 0 from a YUV Y plane, blur it, then build the coarser levels. */
    fun fillFromY(src: ByteBuffer, rowStride: Int, pixelStride: Int) {
        val raw = tmp
        if (pixelStride == 1) {
            val b = src.duplicate()
            for (y in 0 until h) {
                b.position(y * rowStride)
                b.get(row, 0, w)
                val o = y * w
                for (x in 0 until w) raw[o + x] = (row[x].toInt() and 0xFF).toFloat()
            }
        } else {
            for (y in 0 until h) {
                val base = y * rowStride
                val o = y * w
                for (x in 0 until w) raw[o + x] = (src.get(base + x * pixelStride).toInt() and 0xFF).toFloat()
            }
        }
        estimateNoise(raw)
        // Horizontal [1 2 1]/4 in place on tmp, then vertical into level 0.
        for (y in 0 until h) {
            val o = y * w
            var l = raw[o]
            for (x in 0 until w) {
                val c = raw[o + x]
                val r = if (x + 1 < w) raw[o + x + 1] else c
                raw[o + x] = (l + 2f * c + r) * 0.25f
                l = c
            }
        }
        val d0 = img[0]
        for (y in 0 until h) {
            val y0 = if (y > 0) y - 1 else 0
            val y2 = if (y + 1 < h) y + 1 else h - 1
            val a = y0 * w
            val b = y * w
            val c = y2 * w
            for (x in 0 until w) d0[b + x] = (raw[a + x] + 2f * raw[b + x] + raw[c + x]) * 0.25f
        }
        for (l in 1 until levels) {
            val s = img[l - 1]
            val d = img[l]
            val sw = lw[l - 1]
            val sh = lh[l - 1]
            val dw = lw[l]
            val dh = lh[l]
            for (y in 0 until dh) {
                val y0 = min(2 * y, sh - 1)
                val y1 = min(2 * y + 1, sh - 1)
                for (x in 0 until dw) {
                    val x0 = min(2 * x, sw - 1)
                    val x1 = min(2 * x + 1, sw - 1)
                    d[y * dw + x] =
                        (s[y0 * sw + x0] + s[y0 * sw + x1] + s[y1 * sw + x0] + s[y1 * sw + x1]) * 0.25f
                }
            }
        }
    }
}

/**
 * Pyramidal inverse-compositional Lucas-Kanade tracker plus a Shi-Tomasi detector.
 * Patches are zero-mean, so auto-exposure / brightness changes do not bias the match.
 */
class LkTracker(
    private val win: Int = 7,
    private val maxIter: Int = 20,
    private val eps: Float = 0.03f,
) {
    private val side = 2 * win + 1
    private val n = side * side
    private val bs = side + 2
    private val big = FloatArray(bs * bs)
    private val tmpl = FloatArray(n)
    private val gx = FloatArray(n)
    private val gy = FloatArray(n)
    private val cp = FloatArray(n)
    private var hxx = 0f
    private var hxy = 0f
    private var hyy = 0f
    private var contrast = 1f
    private var minEig = 0f

    /** Result of the last successful [track] / [refine] call (level 0 pixel coordinates). */
    var rx = 0f
        private set
    var ry = 0f
        private set

    /** Mean abs zero-mean intensity error of the last successful call. */
    var resid = 0f
        private set

    /** [resid] relative to the template contrast: ~0.1-0.3 good, >0.6 unreliable. */
    var rel = 0f
        private set

    /**
     * Bilinear (2*half+1)^2 patch centered at (cx, cy). All taps share the same fractional
     * offset, so the four weights are computed once. False if any tap falls outside.
     */
    private fun patch(img: FloatArray, w: Int, h: Int, cx: Float, cy: Float, half: Int, out: FloatArray): Boolean {
        val xf = floor(cx)
        val yf = floor(cy)
        val s = 2 * half + 1
        val x0 = xf.toInt() - half
        val y0 = yf.toInt() - half
        if (x0 < 0 || y0 < 0 || x0 + s >= w || y0 + s >= h) return false
        val ax = cx - xf
        val ay = cy - yf
        val w00 = (1f - ax) * (1f - ay)
        val w10 = ax * (1f - ay)
        val w01 = (1f - ax) * ay
        val w11 = ax * ay
        var k = 0
        for (j in 0 until s) {
            var p = (y0 + j) * w + x0
            for (i in 0 until s) {
                out[k++] = img[p] * w00 + img[p + 1] * w10 + img[p + w] * w01 + img[p + w + 1] * w11
                p++
            }
        }
        return true
    }

    /** Fill [tmpl], [gx], [gy], Hessian, [contrast], [minEig] from [img] at (x, y). */
    private fun buildTemplate(img: FloatArray, w: Int, h: Int, x: Float, y: Float): Boolean {
        if (!patch(img, w, h, x, y, win + 1, big)) return false
        var mean = 0f
        for (j in 0 until side) {
            val r = (j + 1) * bs + 1
            for (i in 0 until side) mean += big[r + i]
        }
        mean /= n
        var a = 0f
        var b = 0f
        var c = 0f
        var ctr = 0f
        var k = 0
        for (j in 0 until side) {
            val r = (j + 1) * bs + 1
            for (i in 0 until side) {
                val p = r + i
                val dx = (big[p + 1] - big[p - 1]) * 0.5f
                val dy = (big[p + bs] - big[p - bs]) * 0.5f
                val t = big[p] - mean
                tmpl[k] = t
                gx[k] = dx
                gy[k] = dy
                a += dx * dx
                b += dx * dy
                c += dy * dy
                ctr += abs(t)
                k++
            }
        }
        hxx = a
        hxy = b
        hyy = c
        contrast = max(ctr / n, 4f)
        minEig = ((a + c) - sqrt((a - c) * (a - c) + 4f * b * b)) * 0.5f / n
        return true
    }

    /** Zero-mean mean-abs error of the current template against [ci] at (cx, cy); -1 if outside. */
    private fun errorAt(ci: FloatArray, w: Int, h: Int, cx: Float, cy: Float): Float {
        if (!patch(ci, w, h, cx, cy, win, cp)) return -1f
        var mc = 0f
        for (k in 0 until n) mc += cp[k]
        mc /= n
        var sum = 0f
        for (k in 0 until n) sum += abs(tmpl[k] - (cp[k] - mc))
        return sum / n
    }

    /** Track point (x, y) from [prev] to [cur]. Returns false if tracking failed. */
    fun track(prev: Pyramid, cur: Pyramid, x: Float, y: Float, gx0: Float = 0f, gy0: Float = 0f): Boolean {
        val top = (1 shl (prev.levelCount - 1)).toFloat()
        var vx = gx0 / top
        var vy = gy0 / top
        var lastRel = 0f
        var lastResid = 0f
        for (l in prev.levelCount - 1 downTo 0) {
            val s = (1 shl l).toFloat()
            val ux = x / s
            val uy = y / s
            val w = prev.lw[l]
            val h = prev.lh[l]
            val ci = cur.img[l]
            // Near the border a coarse level may not hold a full patch: skip it, finer levels recover.
            if (!buildTemplate(prev.img[l], w, h, ux, uy)) {
                if (l == 0) return false
                vx *= 2f
                vy *= 2f
                continue
            }
            if (l == 0 && minEig < MIN_EIG_TRACK) return false
            val det = hxx * hyy - hxy * hxy
            if (det > 1e-3f) {
                var it = 0
                while (it < maxIter) {
                    val cx = ux + vx
                    val cy = uy + vy
                    if (!patch(ci, w, h, cx, cy, win, cp)) {
                        if (l == 0) return false
                        break
                    }
                    var mc = 0f
                    for (k in 0 until n) mc += cp[k]
                    mc /= n
                    var bx = 0f
                    var by = 0f
                    for (k in 0 until n) {
                        val e = tmpl[k] - (cp[k] - mc)
                        bx += gx[k] * e
                        by += gy[k] * e
                    }
                    val dvx = (hyy * bx - hxy * by) / det
                    val dvy = (-hxy * bx + hxx * by) / det
                    if (dvx != dvx || dvy != dvy) return false
                    vx += dvx
                    vy += dvy
                    if (dvx * dvx + dvy * dvy < eps * eps) break
                    it++
                }
            }
            if (l == 0) {
                val e = errorAt(ci, w, h, ux + vx, uy + vy)
                if (e < 0f) return false
                lastResid = e
                lastRel = e / contrast
            } else {
                vx *= 2f
                vy *= 2f
            }
        }
        val nx = x + vx
        val ny = y + vy
        if (nx < 4f || ny < 4f || nx > prev.w - 5f || ny > prev.h - 5f) return false
        rx = nx
        ry = ny
        resid = lastResid
        rel = lastRel
        return true
    }

    /**
     * Track with a forward-backward consistency check. On success the new position
     * is in [rx], [ry].
     */
    fun trackChecked(
        prev: Pyramid,
        cur: Pyramid,
        x: Float,
        y: Float,
        gx: Float = 0f,
        gy: Float = 0f,
    ): Boolean {
        if (!track(prev, cur, x, y, gx, gy)) return false
        val nx = rx
        val ny = ry
        val fwdResid = resid
        val fwdRel = rel
        if (!track(cur, prev, nx, ny, x - nx, y - ny)) return false
        if (hypot(rx - x, ry - y) > FB_MAX_ERR) return false
        rx = nx
        ry = ny
        resid = fwdResid
        rel = fwdRel
        return true
    }

    /** Template patch + gradients captured once, used to cancel frame-to-frame drift. */
    class Anchor(
        val tmpl: FloatArray,
        val gx: FloatArray,
        val gy: FloatArray,
        val gxx: Float,
        val gxy: Float,
        val gyy: Float,
        val contrast: Float,
    )

    /** Capture an [Anchor] at (x, y) of level 0, or null when the patch is too flat to lock on. */
    fun makeAnchor(pyr: Pyramid, x: Float, y: Float): Anchor? {
        if (!buildTemplate(pyr.img[0], pyr.lw[0], pyr.lh[0], x, y)) return null
        val det = hxx * hyy - hxy * hxy
        if (det <= 1e-3f || minEig < MIN_EIG_TRACK) return null
        return Anchor(tmpl.copyOf(), gx.copyOf(), gy.copyOf(), hxx, hxy, hyy, contrast)
    }

    /**
     * Refine (x, y) on [cur] level 0 against the stored [a]. On success the result is in
     * [rx], [ry], with [resid] / [rel]. Fails if the shift is large or the patch no longer
     * matches, so the caller can fall back and re-anchor.
     */
    fun refine(a: Anchor, cur: Pyramid, x: Float, y: Float, maxShift: Float = REFINE_MAX_SHIFT): Boolean {
        val w = cur.lw[0]
        val h = cur.lh[0]
        val ci = cur.img[0]
        val det = a.gxx * a.gyy - a.gxy * a.gxy
        var vx = 0f
        var vy = 0f
        for (it in 0 until REFINE_ITER) {
            if (!patch(ci, w, h, x + vx, y + vy, win, cp)) return false
            var mc = 0f
            for (k in 0 until n) mc += cp[k]
            mc /= n
            var bx = 0f
            var by = 0f
            for (k in 0 until n) {
                val e = a.tmpl[k] - (cp[k] - mc)
                bx += a.gx[k] * e
                by += a.gy[k] * e
            }
            val dvx = (a.gyy * bx - a.gxy * by) / det
            val dvy = (-a.gxy * bx + a.gxx * by) / det
            if (dvx != dvx || dvy != dvy) return false
            vx += dvx
            vy += dvy
            if (hypot(vx, vy) > maxShift) return false
            if (dvx * dvx + dvy * dvy < eps * eps) break
        }
        if (!patch(ci, w, h, x + vx, y + vy, win, cp)) return false
        var mc = 0f
        for (k in 0 until n) mc += cp[k]
        mc /= n
        var sum = 0f
        for (k in 0 until n) sum += abs(a.tmpl[k] - (cp[k] - mc))
        resid = sum / n
        rel = resid / a.contrast
        rx = x + vx
        ry = y + vy
        return true
    }

    /**
     * Detect Shi-Tomasi corners on level 0, best one per grid cell, away from [existing]
     * points (flat x,y pairs). Returns flat x,y pairs, at most [maxNew] points.
     */
    fun detect(pyr: Pyramid, existing: FloatArray, existingCount: Int, maxNew: Int): FloatArray {
        if (maxNew <= 0) return FloatArray(0)
        val w = pyr.w
        val h = pyr.h
        val img = pyr.img[0]
        val margin = 12
        val step = 2
        val r = 2
        val cell = 40
        val cw = (w + cell - 1) / cell
        val ch = (h + cell - 1) / cell
        val bestScore = FloatArray(cw * ch)
        val bestX = IntArray(cw * ch)
        val bestY = IntArray(cw * ch)
        var maxScore = 0f

        var y = margin
        while (y < h - margin) {
            var x = margin
            while (x < w - margin) {
                var a = 0f
                var b = 0f
                var c = 0f
                for (j in -r..r) {
                    val row = (y + j) * w
                    for (i in -r..r) {
                        val p = row + x + i
                        val dx = (img[p + 1] - img[p - 1]) * 0.5f
                        val dy = (img[p + w] - img[p - w]) * 0.5f
                        a += dx * dx
                        b += dx * dy
                        c += dy * dy
                    }
                }
                val score = ((a + c) - sqrt((a - c) * (a - c) + 4f * b * b)) * 0.5f / 25f
                val ci = (y / cell) * cw + (x / cell)
                if (score > bestScore[ci]) {
                    bestScore[ci] = score
                    bestX[ci] = x
                    bestY[ci] = y
                }
                if (score > maxScore) maxScore = score
                x += step
            }
            y += step
        }

        // Blur gain on noise std is 0.375; keep corners well above the noise structure tensor.
        val noiseEig = (0.375f * pyr.sigma) * (0.375f * pyr.sigma)
        val thr = max(max(MIN_EIG_DETECT, 0.02f * maxScore), NOISE_K * noiseEig)
        val order = (0 until cw * ch).filter { bestScore[it] >= thr }.sortedByDescending { bestScore[it] }
        val out = ArrayList<Float>()
        val minDist2 = MIN_DIST * MIN_DIST
        for (ci in order) {
            if (out.size / 2 >= maxNew) break
            val px = bestX[ci].toFloat()
            val py = bestY[ci].toFloat()
            var ok = true
            for (i in 0 until existingCount) {
                val dx = existing[2 * i] - px
                val dy = existing[2 * i + 1] - py
                if (dx * dx + dy * dy < minDist2) {
                    ok = false
                    break
                }
            }
            if (ok) {
                var i = 0
                while (i < out.size) {
                    val dx = out[i] - px
                    val dy = out[i + 1] - py
                    if (dx * dx + dy * dy < minDist2) {
                        ok = false
                        break
                    }
                    i += 2
                }
            }
            if (ok) {
                out.add(px)
                out.add(py)
            }
        }
        return out.toFloatArray()
    }

    private companion object {
        const val MIN_EIG_TRACK = 1.5f
        const val MIN_EIG_DETECT = 10f
        const val MIN_DIST = 20f
        const val NOISE_K = 8f
        const val FB_MAX_ERR = 1.0f
        const val REFINE_ITER = 10
        const val REFINE_MAX_SHIFT = 2f
    }
}

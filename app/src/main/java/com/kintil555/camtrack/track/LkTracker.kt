package com.kintil555.camtrack.track

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Grayscale image pyramid (float 0..255). Level 0 is full size. */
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

    val levelCount: Int get() = levels

    fun ensure(width: Int, height: Int) {
        if (width == w && height == h && img.isNotEmpty()) return
        w = width
        h = height
        lw = IntArray(levels) { max(1, width shr it) }
        lh = IntArray(levels) { max(1, height shr it) }
        img = Array(levels) { FloatArray(lw[it] * lh[it]) }
    }

    /** Fill level 0 from a YUV Y plane, then build the coarser levels. */
    fun fillFromY(src: ByteBuffer, rowStride: Int, pixelStride: Int) {
        val d0 = img[0]
        for (y in 0 until h) {
            val base = y * rowStride
            val o = y * w
            for (x in 0 until w) {
                d0[o + x] = (src.get(base + x * pixelStride).toInt() and 0xFF).toFloat()
            }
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

/** Pyramidal Lucas-Kanade point tracker plus a Shi-Tomasi corner detector. */
class LkTracker(
    private val win: Int = 7,
    private val maxIter: Int = 20,
    private val eps: Float = 0.03f,
) {
    private val side = 2 * win + 1
    private val n = side * side
    private val tmpl = FloatArray(n)
    private val gx = FloatArray(n)
    private val gy = FloatArray(n)

    /** Result of the last successful [track] call (level 0 pixel coordinates). */
    var rx = 0f
        private set
    var ry = 0f
        private set

    /** Mean abs intensity error of the last successful track/refine call. */
    var resid = 0f
        private set

    private fun bil(img: FloatArray, w: Int, h: Int, x: Float, y: Float): Float {
        val xf = floor(x)
        val yf = floor(y)
        val ax = x - xf
        val ay = y - yf
        val x0 = xf.toInt().coerceIn(0, w - 1)
        val y0 = yf.toInt().coerceIn(0, h - 1)
        val x1 = (xf.toInt() + 1).coerceIn(0, w - 1)
        val y1 = (yf.toInt() + 1).coerceIn(0, h - 1)
        val a = img[y0 * w + x0]
        val b = img[y0 * w + x1]
        val c = img[y1 * w + x0]
        val d = img[y1 * w + x1]
        return (a + (b - a) * ax) * (1f - ay) + (c + (d - c) * ax) * ay
    }

    /** Track point (x, y) from [prev] to [cur]. Returns false if tracking failed. */
    fun track(prev: Pyramid, cur: Pyramid, x: Float, y: Float, gx0: Float = 0f, gy0: Float = 0f): Boolean {
        // Initial guess (level 0 px) is scaled down to the coarsest level.
        val top = (1 shl (prev.levelCount - 1)).toFloat()
        var vx = gx0 / top
        var vy = gy0 / top
        for (l in prev.levelCount - 1 downTo 0) {
            val s = (1 shl l).toFloat()
            val ux = x / s
            val uy = y / s
            val w = prev.lw[l]
            val h = prev.lh[l]
            val pi = prev.img[l]
            val ci = cur.img[l]

            var gxx = 0f
            var gxy = 0f
            var gyy = 0f
            var k = 0
            for (j in -win..win) {
                for (i in -win..win) {
                    val px = ux + i
                    val py = uy + j
                    val dx = (bil(pi, w, h, px + 1f, py) - bil(pi, w, h, px - 1f, py)) * 0.5f
                    val dy = (bil(pi, w, h, px, py + 1f) - bil(pi, w, h, px, py - 1f)) * 0.5f
                    tmpl[k] = bil(pi, w, h, px, py)
                    gx[k] = dx
                    gy[k] = dy
                    gxx += dx * dx
                    gxy += dx * dy
                    gyy += dy * dy
                    k++
                }
            }
            val det = gxx * gyy - gxy * gxy
            val minEig = ((gxx + gyy) - sqrt((gxx - gyy) * (gxx - gyy) + 4f * gxy * gxy)) * 0.5f / n
            if (l == 0 && minEig < MIN_EIG_TRACK) return false

            if (det > 1e-3f) {
                for (it in 0 until maxIter) {
                    val cx = ux + vx
                    val cy = uy + vy
                    if (cx < 0f || cy < 0f || cx > w - 1 || cy > h - 1) return false
                    var bx = 0f
                    var by = 0f
                    k = 0
                    for (j in -win..win) {
                        for (i in -win..win) {
                            val e = tmpl[k] - bil(ci, w, h, cx + i, cy + j)
                            bx += gx[k] * e
                            by += gy[k] * e
                            k++
                        }
                    }
                    val dvx = (gyy * bx - gxy * by) / det
                    val dvy = (-gxy * bx + gxx * by) / det
                    vx += dvx
                    vy += dvy
                    if (dvx * dvx + dvy * dvy < eps * eps) break
                }
            }
            if (l == 0) resid = meanAbsErr(ci, w, h, ux + vx, uy + vy)
            if (l > 0) {
                vx *= 2f
                vy *= 2f
            }
        }
        val nx = x + vx
        val ny = y + vy
        if (nx < 4f || ny < 4f || nx > prev.w - 5f || ny > prev.h - 5f) return false
        rx = nx
        ry = ny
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
        if (!track(cur, prev, nx, ny, x - nx, y - ny)) return false
        if (hypot(rx - x, ry - y) > FB_MAX_ERR) return false
        rx = nx
        ry = ny
        resid = fwdResid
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
    )

    /** Capture an [Anchor] at (x, y) of level 0, or null when the patch is too flat to lock on. */
    fun makeAnchor(pyr: Pyramid, x: Float, y: Float): Anchor? {
        val w = pyr.lw[0]
        val h = pyr.lh[0]
        if (x < win + 2f || y < win + 2f || x > w - win - 3f || y > h - win - 3f) return null
        val img = pyr.img[0]
        val t = FloatArray(n)
        val ax = FloatArray(n)
        val ay = FloatArray(n)
        var gxx = 0f
        var gxy = 0f
        var gyy = 0f
        var k = 0
        for (j in -win..win) {
            for (i in -win..win) {
                val px = x + i
                val py = y + j
                val dx = (bil(img, w, h, px + 1f, py) - bil(img, w, h, px - 1f, py)) * 0.5f
                val dy = (bil(img, w, h, px, py + 1f) - bil(img, w, h, px, py - 1f)) * 0.5f
                t[k] = bil(img, w, h, px, py)
                ax[k] = dx
                ay[k] = dy
                gxx += dx * dx
                gxy += dx * dy
                gyy += dy * dy
                k++
            }
        }
        val det = gxx * gyy - gxy * gxy
        val minEig = ((gxx + gyy) - sqrt((gxx - gyy) * (gxx - gyy) + 4f * gxy * gxy)) * 0.5f / n
        if (det <= 1e-3f || minEig < MIN_EIG_TRACK) return null
        return Anchor(t, ax, ay, gxx, gxy, gyy)
    }

    /**
     * Refine (x, y) on [cur] level 0 against the stored [a]. On success the result is in
     * [rx], [ry] and the mean abs error in [resid]. Fails if the shift is large or the
     * patch no longer matches, so the caller can fall back and re-anchor.
     */
    fun refine(a: Anchor, cur: Pyramid, x: Float, y: Float, maxShift: Float = REFINE_MAX_SHIFT): Boolean {
        val w = cur.lw[0]
        val h = cur.lh[0]
        val ci = cur.img[0]
        val det = a.gxx * a.gyy - a.gxy * a.gxy
        var vx = 0f
        var vy = 0f
        for (it in 0 until REFINE_ITER) {
            val cx = x + vx
            val cy = y + vy
            if (cx < win + 1f || cy < win + 1f || cx > w - win - 2f || cy > h - win - 2f) return false
            var bx = 0f
            var by = 0f
            var k = 0
            for (j in -win..win) {
                for (i in -win..win) {
                    val e = a.tmpl[k] - bil(ci, w, h, cx + i, cy + j)
                    bx += a.gx[k] * e
                    by += a.gy[k] * e
                    k++
                }
            }
            val dvx = (a.gyy * bx - a.gxy * by) / det
            val dvy = (-a.gxy * bx + a.gxx * by) / det
            vx += dvx
            vy += dvy
            if (hypot(vx, vy) > maxShift) return false
            if (dvx * dvx + dvy * dvy < eps * eps) break
        }
        var sum = 0f
        var k = 0
        for (j in -win..win) {
            for (i in -win..win) {
                sum += abs(a.tmpl[k] - bil(ci, w, h, x + vx + i, y + vy + j))
                k++
            }
        }
        resid = sum / n
        rx = x + vx
        ry = y + vy
        return true
    }

    private fun meanAbsErr(ci: FloatArray, w: Int, h: Int, cx: Float, cy: Float): Float {
        var sum = 0f
        var k = 0
        for (j in -win..win) {
            for (i in -win..win) {
                sum += abs(tmpl[k] - bil(ci, w, h, cx + i, cy + j))
                k++
            }
        }
        return sum / n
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

        val thr = max(MIN_EIG_DETECT, 0.02f * maxScore)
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
        const val MIN_EIG_TRACK = 2f
        const val MIN_EIG_DETECT = 15f
        const val MIN_DIST = 20f
        const val FB_MAX_ERR = 1.0f
        const val REFINE_ITER = 10
        const val REFINE_MAX_SHIFT = 2f
    }
}

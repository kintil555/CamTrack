package com.kintil555.camtrack.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.kintil555.camtrack.track.PreviewData
import com.kintil555.camtrack.track.Project
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private sealed interface Load {
    data object Busy : Load
    data object NoData : Load
    data class Fail(val msg: String) : Load
    data class Ok(val data: PreviewData) : Load
}

private const val DEFAULT_YAW = -0.7f
private const val DEFAULT_PITCH = 0.45f

/** Fullscreen orbit view of the recorded camera path and frustum. */
@Composable
fun Preview3DScreen(project: Project, onClose: () -> Unit) {
    val ctx = LocalContext.current
    BackHandler(onBack = onClose)

    val load by produceState<Load>(Load.Busy, project) {
        value = withContext(Dispatchers.IO) {
            runCatching { PreviewData.load(ctx, project.json) }.fold(
                onSuccess = { if (it == null) Load.NoData else Load.Ok(it) },
                onFailure = { Load.Fail(it.message ?: "Cannot read file") },
            )
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF0A1015), Color(0xFF17222C)))),
    ) {
        when (val l = load) {
            Load.Busy -> CircularProgressIndicator(Modifier.align(Alignment.Center))
            Load.NoData -> Notice("This recording has no camera pose.\nRecord again with a newer build to preview it in 3D.")
            is Load.Fail -> Notice("Cannot open preview:\n${l.msg}")
            is Load.Ok -> Scene(l.data, project.name)
        }
        Row(
            Modifier
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .align(Alignment.TopStart),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.85f)) {
                IconButton(onClick = onClose) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            }
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.85f),
                modifier = Modifier.padding(start = 8.dp),
            ) {
                Text(
                    project.name,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
        }
    }
}

@Composable
private fun Notice(text: String) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(
            text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

private fun fmt(sec: Float): String {
    val s = max(0f, sec)
    val m = (s / 60f).toInt()
    return "%02d:%04.1f".format(m, s - m * 60)
}

private fun niceStep(raw: Float): Float {
    val r = max(raw, 1e-4f)
    val e = 10f.pow(floor(log10(r)))
    val f = r / e
    return e * when {
        f < 1.5f -> 1f
        f < 3.5f -> 2f
        f < 7.5f -> 5f
        else -> 10f
    }
}

@Composable
private fun Scene(d: PreviewData, name: String) {
    val cs = MaterialTheme.colorScheme
    val accent = cs.primary
    val accent2 = cs.tertiary
    val grid = cs.onSurface

    var yaw by remember { mutableFloatStateOf(DEFAULT_YAW) }
    var pitch by remember { mutableFloatStateOf(DEFAULT_PITCH) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var playing by remember { mutableStateOf(true) }
    var speed by remember { mutableFloatStateOf(1f) }
    val t0 = d.t.first()
    val t1 = max(d.t.last(), t0 + 0.001f)
    var time by remember { mutableFloatStateOf(t0) }

    LaunchedEffect(playing, speed) {
        if (!playing) return@LaunchedEffect
        var last = 0L
        while (true) {
            androidx.compose.runtime.withFrameNanos { now ->
                if (last != 0L) {
                    time += (now - last) / 1e9f * speed
                    if (time > t1) time = t0
                }
                last = now
            }
        }
    }

    // Scene bounds (computed once).
    val bounds = remember(d) {
        var mnx = Float.MAX_VALUE; var mny = Float.MAX_VALUE; var mnz = Float.MAX_VALUE
        var mxx = -Float.MAX_VALUE; var mxy = -Float.MAX_VALUE; var mxz = -Float.MAX_VALUE
        for (i in 0 until d.n) {
            val x = d.pos[3 * i]; val y = d.pos[3 * i + 1]; val z = d.pos[3 * i + 2]
            mnx = min(mnx, x); mxx = max(mxx, x)
            mny = min(mny, y); mxy = max(mxy, y)
            mnz = min(mnz, z); mxz = max(mxz, z)
        }
        val cx = (mnx + mxx) / 2; val cy = (mny + mxy) / 2; val cz = (mnz + mxz) / 2
        var rad = 0f
        for (i in 0 until d.n) {
            val dx = d.pos[3 * i] - cx; val dy = d.pos[3 * i + 1] - cy; val dz = d.pos[3 * i + 2] - cz
            rad = max(rad, sqrt(dx * dx + dy * dy + dz * dz))
        }
        // Rotation-only files have no path: frame the origin with a fixed radius and a floor below it.
        floatArrayOf(cx, cy, cz, if (d.hasPosition) max(rad, 0.5f) else 1.2f, if (d.hasPosition) mny else -0.6f)
    }
    val length = remember(d) { d.pathLength() }

    Box(Modifier.fillMaxSize()) {
        Canvas(
            Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, z, _ ->
                        yaw += pan.x * 0.008f
                        pitch = (pitch + pan.y * 0.008f).coerceIn(-1.45f, 1.45f)
                        zoom = (zoom / z).coerceIn(0.25f, 5f)
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures(onDoubleTap = {
                        yaw = DEFAULT_YAW; pitch = DEFAULT_PITCH; zoom = 1f
                    })
                },
        ) {
            drawScene(d, bounds, time, yaw, pitch, zoom, accent, accent2, grid)
        }

        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip(if (d.hasPosition) "ARCore pose" else "Rotation only")
                Chip("${d.n} frames")
                if (d.hasPosition) Chip("path %.2f m".format(length))
                if (d.tracks > 0) Chip("${d.tracks} pins")
            }
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = cs.surfaceContainer.copy(alpha = 0.92f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        FilledIconButton(onClick = { playing = !playing }) {
                            Icon(
                                if (playing) PauseIcon else Icons.Filled.PlayArrow,
                                contentDescription = if (playing) "Pause" else "Play",
                            )
                        }
                        Slider(
                            value = time,
                            onValueChange = { time = it; playing = false },
                            valueRange = t0..t1,
                            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                        )
                        TextButton(onClick = {
                            speed = when (speed) { 0.5f -> 1f; 1f -> 2f; else -> 0.5f }
                        }) { Text(if (speed == 0.5f) "0.5x" else "${speed.toInt()}x") }
                        IconButton(onClick = { yaw = DEFAULT_YAW; pitch = DEFAULT_PITCH; zoom = 1f }) {
                            Icon(Icons.Filled.Refresh, contentDescription = "Reset view")
                        }
                    }
                    Text(
                        "${fmt(time - t0)} / ${fmt(t1 - t0)}   ·   drag: orbit   pinch: zoom   double-tap: reset",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(start = 12.dp, bottom = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun Chip(text: String) {
    Surface(
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.85f),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

/** Perspective orbit camera looking at (cx,cy,cz). */
private class Orbit(
    val w: Float,
    val h: Float,
    yaw: Float,
    pitch: Float,
    val dist: Float,
    val cx: Float,
    val cy: Float,
    val cz: Float,
) {
    private val cyaw = cos(yaw)
    private val syaw = sin(yaw)
    private val cp = cos(pitch)
    private val sp = sin(pitch)
    private val focal = min(w, h) * 1.15f

    fun p(x: Float, y: Float, z: Float): Offset? {
        val rx = x - cx; val ry = y - cy; val rz = z - cz
        val x1 = rx * cyaw + rz * syaw
        val z1 = -rx * syaw + rz * cyaw
        val y2 = ry * cp - z1 * sp
        val z2 = ry * sp + z1 * cp
        val dz = dist - z2
        if (dz < dist * 0.05f) return null
        val f = focal / dz
        return Offset(w / 2f + x1 * f, h * 0.45f - y2 * f)
    }
}

private fun DrawScope.line(o: Orbit, a: FloatArray, b: FloatArray, color: Color, width: Float, effect: PathEffect? = null) {
    val pa = o.p(a[0], a[1], a[2]) ?: return
    val pb = o.p(b[0], b[1], b[2]) ?: return
    drawLine(color, pa, pb, strokeWidth = width, cap = StrokeCap.Round, pathEffect = effect)
}

private fun DrawScope.drawScene(
    d: PreviewData,
    bounds: FloatArray,
    time: Float,
    yaw: Float,
    pitch: Float,
    zoom: Float,
    accent: Color,
    accent2: Color,
    gridColor: Color,
) {
    val rad = bounds[3]
    val floorY = bounds[4]
    val o = Orbit(size.width, size.height, yaw, pitch, rad * 3.4f * zoom, bounds[0], bounds[1], bounds[2])
    val px = 1.dp.toPx()

    // Floor grid.
    val step = niceStep(rad * 2f / 8f)
    val ext = ceil(rad * 1.6f / step) * step
    val gx = ceil((bounds[0] - ext) / step) * step
    val gz = ceil((bounds[2] - ext) / step) * step
    var k = 0
    while (k * step <= ext * 2f + 1e-3f) {
        val a = gx + k * step
        val b = gz + k * step
        val al = 0.16f
        line(o, floatArrayOf(a, floorY, bounds[2] - ext), floatArrayOf(a, floorY, bounds[2] + ext), gridColor.copy(alpha = al), px)
        line(o, floatArrayOf(bounds[0] - ext, floorY, b), floatArrayOf(bounds[0] + ext, floorY, b), gridColor.copy(alpha = al), px)
        k++
    }

    // World axes at the origin (x red, y green, z blue).
    val ax = step * 1.5f
    val org = floatArrayOf(0f, 0f, 0f)
    line(o, org, floatArrayOf(ax, 0f, 0f), Color(0xFFFF6B6B), 2f * px)
    line(o, org, floatArrayOf(0f, ax, 0f), Color(0xFF6BFF9A), 2f * px)
    line(o, org, floatArrayOf(0f, 0f, ax), Color(0xFF6BA8FF), 2f * px)

    val n = d.n
    val stride = max(1, n / 1500)

    // Locate the frame at the playhead.
    val i1 = run {
        var lo = 0
        var hi = n - 1
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (d.t[mid] < time) lo = mid + 1 else hi = mid
        }
        lo
    }
    val i0 = max(0, i1 - 1)
    val span = d.t[i1] - d.t[i0]
    val u = if (span > 1e-6f) ((time - d.t[i0]) / span).coerceIn(0f, 1f) else 0f
    fun lerp(arr: FloatArray, stride3: Int, idx: Int) =
        arr[stride3 * i0 + idx] + (arr[stride3 * i1 + idx] - arr[stride3 * i0 + idx]) * u

    val cp = floatArrayOf(lerp(d.pos, 3, 0), lerp(d.pos, 3, 1), lerp(d.pos, 3, 2))

    if (d.hasPosition) {
        // Ground shadow of the whole path.
        val shadow = Path()
        var first = true
        var si = 0
        while (si < n) {
            val s = o.p(d.pos[3 * si], floorY, d.pos[3 * si + 2])
            if (s != null) { if (first) shadow.moveTo(s.x, s.y) else shadow.lineTo(s.x, s.y); first = false }
            si += stride
        }
        drawPath(shadow, gridColor.copy(alpha = 0.22f), style = Stroke(2f * px, join = StrokeJoin.Round))

        // Path: travelled part bright, the rest dim.
        val head = o.p(cp[0], cp[1], cp[2])
        val past = Path()
        var started = false
        var i = 0
        while (i <= i0) {
            val s = o.p(d.pos[3 * i], d.pos[3 * i + 1], d.pos[3 * i + 2])
            if (s != null) { if (started) past.lineTo(s.x, s.y) else past.moveTo(s.x, s.y); started = true }
            i += stride
        }
        if (head != null) { if (started) past.lineTo(head.x, head.y) else past.moveTo(head.x, head.y) }
        val future = Path()
        started = false
        if (head != null) { future.moveTo(head.x, head.y); started = true }
        i = i1
        while (i < n) {
            val s = o.p(d.pos[3 * i], d.pos[3 * i + 1], d.pos[3 * i + 2])
            if (s != null) { if (started) future.lineTo(s.x, s.y) else future.moveTo(s.x, s.y); started = true }
            i = if (i == n - 1) n else min(i + stride, n - 1)
        }
        drawPath(future, accent.copy(alpha = 0.32f), style = Stroke(2.5f * px, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawPath(past, accent, style = Stroke(4f * px, cap = StrokeCap.Round, join = StrokeJoin.Round))

        // Start / end markers.
        o.p(d.pos[0], d.pos[1], d.pos[2])?.let { drawCircle(Color(0xFF6BFF9A), 6f * px, it) }
        o.p(d.pos[3 * n - 3], d.pos[3 * n - 2], d.pos[3 * n - 1])?.let { drawCircle(accent2, 6f * px, it) }

        // Height line from the camera to the floor.
        line(
            o, cp, floatArrayOf(cp[0], floorY, cp[2]), accent.copy(alpha = 0.5f), 1.5f * px,
            PathEffect.dashPathEffect(floatArrayOf(8f * px, 6f * px)),
        )
    }

    // Camera frustum at the playhead.
    val right = floatArrayOf(lerp(d.basis, 9, 0), lerp(d.basis, 9, 1), lerp(d.basis, 9, 2))
    val up = floatArrayOf(lerp(d.basis, 9, 3), lerp(d.basis, 9, 4), lerp(d.basis, 9, 5))
    val fwd = floatArrayOf(lerp(d.basis, 9, 6), lerp(d.basis, 9, 7), lerp(d.basis, 9, 8))
    val fl = sqrt(fwd[0] * fwd[0] + fwd[1] * fwd[1] + fwd[2] * fwd[2]).let { if (it < 1e-6f) 1f else it }
    for (a in 0..2) fwd[a] /= fl

    val depth = max(rad * 0.28f, 0.12f)
    val hw = depth * tan(d.hfov / 2f).coerceIn(0.1f, 3f)
    val hh = depth * tan(d.vfov / 2f).coerceIn(0.1f, 3f)
    val apex = cp
    fun corner(sx: Float, sy: Float) = floatArrayOf(
        cp[0] + fwd[0] * depth + right[0] * hw * sx + up[0] * hh * sy,
        cp[1] + fwd[1] * depth + right[1] * hw * sx + up[1] * hh * sy,
        cp[2] + fwd[2] * depth + right[2] * hw * sx + up[2] * hh * sy,
    )
    val c = arrayOf(corner(-1f, 1f), corner(1f, 1f), corner(1f, -1f), corner(-1f, -1f))
    val pts = c.map { o.p(it[0], it[1], it[2]) }
    val pa = o.p(apex[0], apex[1], apex[2])
    if (pa != null && pts.all { it != null }) {
        val face = Path().apply {
            moveTo(pts[0]!!.x, pts[0]!!.y)
            for (j in 1..3) lineTo(pts[j]!!.x, pts[j]!!.y)
            close()
        }
        drawPath(face, accent.copy(alpha = 0.16f))
        drawPath(face, accent2, style = Stroke(2f * px, join = StrokeJoin.Round))
        for (j in 0..3) drawLine(accent2, pa, pts[j]!!, strokeWidth = 2f * px, cap = StrokeCap.Round)
        // "Up" marker above the top edge so the roll is readable.
        val tip = o.p(
            cp[0] + fwd[0] * depth + up[0] * hh * 1.5f,
            cp[1] + fwd[1] * depth + up[1] * hh * 1.5f,
            cp[2] + fwd[2] * depth + up[2] * hh * 1.5f,
        )
        if (tip != null) {
            val m = Offset((pts[0]!!.x + pts[1]!!.x) / 2f, (pts[0]!!.y + pts[1]!!.y) / 2f)
            val e = Offset((pts[1]!!.x - pts[0]!!.x) * 0.14f, (pts[1]!!.y - pts[0]!!.y) * 0.14f)
            val tri = Path().apply {
                moveTo(tip.x, tip.y)
                lineTo(m.x - e.x, m.y - e.y)
                lineTo(m.x + e.x, m.y + e.y)
                close()
            }
            drawPath(tri, accent2)
        }
        drawCircle(Color.White, 4f * px, pa)
    }
}

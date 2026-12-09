package org.fips.node.ui

import android.provider.Settings
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A globe of mesh nodes behind the switch. On, it turns slowly and glows
 * cyan. Turning off dissolves it: the links fade first, then the nodes drift
 * apart and fade, each at its own moment. Turning on gathers it back. It only
 * animates while the globe shows, the screen is showing, and the system
 * allows animations, at most 30 fps.
 */
@Composable
fun MeshBackdrop(on: Boolean, modifier: Modifier = Modifier) {
    // 0 = whole globe, 1 = dissolved.
    val gone by animateFloatAsState(if (on) 0f else 1f, tween(if (on) 900 else 1600), label = "dissolve")
    var angle by remember { mutableFloatStateOf(0.6f) }
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val animationsOn = remember {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }
    val visible = gone < 1f

    LaunchedEffect(visible, animationsOn) {
        if (!visible || !animationsOn) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var last = 0L
            while (true) {
                val now = withFrameNanos { it }
                if (last != 0L && now - last < FRAME_NS) continue
                if (last != 0L) angle += (now - last) / 1e9f * TURN_PER_SECOND
                last = now
            }
        }
    }
    if (!visible) {
        Canvas(modifier) {}
        return
    }

    Canvas(modifier) {
        val r = size.minDimension * 0.42f
        val cx = size.width / 2
        val cy = size.height / 2
        val ca = cos(angle)
        val sa = sin(angle)
        // Each node leaves at its own moment: its fade runs over half the
        // dissolve, starting somewhere in the first half.
        val fade = FloatArray(POINTS.size) { i -> ((gone - STAGGER[i]) / 0.5f).coerceIn(0f, 1f) }
        // Turn about the vertical axis, then tilt toward the viewer. A fading
        // node drifts outward, off the globe's surface.
        val projected = POINTS.mapIndexed { i, (x, y, z) ->
            val out = 1f + 0.55f * fade[i] * fade[i]
            val x1 = (x * ca + z * sa) * out
            val z1 = (-x * sa + z * ca) * out
            val yo = y * out
            val y2 = yo * cos(TILT) - z1 * sin(TILT)
            val z2 = (yo * sin(TILT) + z1 * cos(TILT)).coerceIn(-1f, 1f)
            Offset(cx + x1 * r, cy + y2 * r) to z2
        }
        for ((a, b) in EDGES) {
            // A link goes before either of its nodes does.
            val keep = 1f - (maxOf(fade[a], fade[b]) * 1.8f).coerceAtMost(1f)
            if (keep <= 0f) continue
            val (pa, za) = projected[a]
            val (pb, zb) = projected[b]
            val depth = ((za + zb) / 2 + 1) / 2 // 0 back .. 1 front
            drawLine(
                Look.cyan.copy(alpha = (0.08f + 0.42f * depth) * keep),
                pa, pb, strokeWidth = 1.2f + depth,
            )
        }
        projected.forEachIndexed { i, (p, z) ->
            val keep = 1f - fade[i]
            if (keep <= 0f) return@forEachIndexed
            val depth = (z + 1) / 2
            val dot = (2.5f + 3.5f * depth) * (0.6f + 0.4f * keep)
            drawCircle(
                Brush.radialGradient(
                    listOf(Look.cyanBright.copy(alpha = 0.35f * depth * keep), Color.Transparent),
                    center = p, radius = dot * 4,
                ),
                radius = dot * 4, center = p,
            )
            drawCircle(Look.cyanBright.copy(alpha = (0.25f + 0.75f * depth) * keep), dot, p)
        }
    }
}

private const val FRAME_NS = 33_000_000L
private const val TURN_PER_SECOND = 0.18f
private const val TILT = 0.35f

/** Points spread evenly over a unit sphere (a Fibonacci lattice). */
private val POINTS: List<Triple<Float, Float, Float>> = run {
    val n = 26
    val golden = PI * (3 - sqrt(5.0))
    List(n) { i ->
        val y = 1 - 2 * (i + 0.5) / n
        val rad = sqrt(1 - y * y)
        val t = golden * i
        Triple((cos(t) * rad).toFloat(), y.toFloat(), (sin(t) * rad).toFloat())
    }
}

/** When each point starts to fade, in [0, 0.5] of the dissolve: fixed and
 *  scattered, so the globe comes apart unevenly but the same way each time. */
private val STAGGER: FloatArray = FloatArray(POINTS.size) { i ->
    ((i * 0.618034f) % 1f) * 0.5f
}

/** Each point linked to its three nearest neighbours. */
private val EDGES: List<Pair<Int, Int>> = run {
    fun d(a: Triple<Float, Float, Float>, b: Triple<Float, Float, Float>): Float {
        val dx = a.first - b.first
        val dy = a.second - b.second
        val dz = a.third - b.third
        return dx * dx + dy * dy + dz * dz
    }
    val set = HashSet<Pair<Int, Int>>()
    POINTS.forEachIndexed { i, p ->
        POINTS.indices.filter { it != i }.sortedBy { d(p, POINTS[it]) }.take(3).forEach { j ->
            set.add(if (i < j) i to j else j to i)
        }
    }
    set.toList()
}

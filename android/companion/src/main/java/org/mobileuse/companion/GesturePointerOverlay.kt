package org.mobileuse.companion

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import org.json.JSONObject

internal data class PointerPoint(val x: Float, val y: Float)
internal data class PointerPath(val points: List<PointerPoint>) {
    fun at(progress: Float): PointerPoint {
        val position = progress.coerceIn(0f, 1f) * points.lastIndex
        val index = position.toInt().coerceAtMost(points.lastIndex - 1)
        val fraction = position - index
        val start = points[index]
        val end = points[index + 1]
        return PointerPoint(start.x + (end.x - start.x) * fraction, start.y + (end.y - start.y) * fraction)
    }
}
internal data class PointerGesture(val type: String, val durationMs: Int, val paths: List<PointerPath>)

internal object GesturePointerSettings {
    private const val PREFS = "gesture_pointer"
    private const val ENABLED = "enabled"

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, enabled).apply()
    }
}

internal fun parsePointerGesture(value: JSONObject): PointerGesture? {
    val type = value.optString("gesture")
    if (type !in setOf("tap", "double_tap", "long_press", "swipe", "drag", "scroll", "fling", "pinch", "rotate", "two_finger_tap", "multi_touch")) {
        return null
    }
    val rawPaths = value.optJSONArray("paths") ?: return null
    if (rawPaths.length() !in 1..5) return null
    val rawWaypoints = value.optJSONArray("waypoints")
    val waypoints = if (rawWaypoints == null) emptyList() else {
        if (type != "drag" || rawPaths.length() != 1 || rawWaypoints.length() > 98) return null
        (0 until rawWaypoints.length()).map { index ->
            rawWaypoints.optJSONObject(index)?.toPointerPoint() ?: return null
        }
    }
    val paths = (0 until rawPaths.length()).map { index ->
        val raw = rawPaths.optJSONObject(index) ?: return null
        val start = raw.optJSONObject("start")?.toPointerPoint() ?: return null
        val end = raw.optJSONObject("end")?.toPointerPoint() ?: return null
        PointerPath(listOf(start) + waypoints + end)
    }
    val duration = value.optInt("duration_ms", 350).coerceIn(1, 2000)
    return PointerGesture(type, duration, paths)
}

private fun JSONObject.toPointerPoint(): PointerPoint? {
    val x = optDouble("x", Double.NaN)
    val y = optDouble("y", Double.NaN)
    if (!x.isFinite() || !y.isFinite() || x < 0.0 || x >= 1.0 || y < 0.0 || y >= 1.0) return null
    return PointerPoint(x.toFloat(), y.toFloat())
}

/** Draws an opt-in pointer in a full-screen, click-through Android overlay. */
internal class GesturePointerOverlay(context: Context) {
    private val appContext = context.applicationContext
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val view = PointerView(context)
    private var attached = false
    private var closed = false

    fun show(gesture: PointerGesture) {
        mainHandler.post {
            if (closed || !Settings.canDrawOverlays(appContext)) return@post
            ensureAttached()
            view.show(gesture)
        }
    }

    fun close() {
        mainHandler.post {
            closed = true
            view.clear()
            if (attached) runCatching { windowManager.removeViewImmediate(view) }
            attached = false
        }
    }

    private fun ensureAttached() {
        if (attached) return
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            alpha = 0.7f
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            setFitInsetsTypes(0)
            title = "mobile-use gesture pointer"
        }
        try {
            windowManager.addView(view, params)
            attached = true
        } catch (_: SecurityException) {
            // Permission may have been revoked in Settings while screen sharing was active.
        } catch (_: WindowManager.BadTokenException) {
            // Android can detach an overlay when the owning user or display changes.
        }
    }
}

private data class AnimatedPath(
    val path: PointerPath,
    val beganAt: Long,
    val durationMs: Long,
    val color: Int,
    val tap: Boolean,
)

private class PointerView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val colors = intArrayOf(0xFFB8F36B.toInt(), 0xFF77D8FF.toInt(), 0xFFFFC46B.toInt(), 0xFFC5A1FF.toInt(), 0xFFFF91AD.toInt())
    private val paths = mutableListOf<AnimatedPath>()
    private val ripples = mutableListOf<Pair<PointerPoint, Long>>()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val trail = Path()

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun show(gesture: PointerGesture) {
        val now = SystemClock.uptimeMillis()
        paths.clear()
        ripples.clear()
        gesture.paths.forEachIndexed { index, path ->
            paths += AnimatedPath(
                path,
                now, gesture.durationMs.toLong(), colors[index % colors.size],
                gesture.type in setOf("tap", "double_tap", "two_finger_tap"),
            )
        }
        invalidate()
    }

    fun clear() {
        paths.clear()
        ripples.clear()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val now = SystemClock.uptimeMillis()
        val remaining = mutableListOf<AnimatedPath>()
        paths.forEach { item ->
            val progress = ((now - item.beganAt).toFloat() / item.durationMs).coerceIn(0f, 1f)
            val position = item.path.at(progress)
            val x = position.x * width
            val y = position.y * height
            drawTrail(canvas, item, x, y, progress)
            drawCursor(canvas, x, y, item.color, progress)
            if (item.tap && progress >= 1f) {
                val startedAt = item.beganAt + item.durationMs
                if (ripples.none { it.first == position && it.second == startedAt }) {
                    ripples += position to startedAt
                }
            }
            if (now < item.beganAt + item.durationMs + if (item.tap) 420 else 180) remaining += item
        }
        paths.clear()
        paths.addAll(remaining)
        drawRipples(canvas, now)
        if (paths.isNotEmpty() || ripples.isNotEmpty()) postInvalidateOnAnimation()
    }

    private fun drawTrail(canvas: Canvas, item: AnimatedPath, x: Float, y: Float, progress: Float) {
        val points = item.path.points
        if (progress < 0.02f || points.size == 2 && points.first() == points.last()) return
        trail.reset()
        trail.moveTo(points[0].x * width, points[0].y * height)
        val passed = (progress * points.lastIndex).toInt()
        for (index in 1..passed) {
            trail.lineTo(points[index].x * width, points[index].y * height)
        }
        trail.lineTo(x, y)
        stroke.color = item.color
        stroke.alpha = 48
        stroke.strokeWidth = 3.5f * density
        canvas.drawPath(trail, stroke)
    }

    private fun drawCursor(canvas: Canvas, x: Float, y: Float, color: Int, progress: Float) {
        val radius = 13f * density
        fill.color = color
        fill.alpha = 42
        canvas.drawCircle(x, y, radius * (1.25f - progress * 0.12f), fill)
        fill.alpha = 235
        val arrow = Path().apply {
            moveTo(x, y)
            lineTo(x + 5.5f * density, y + 18f * density)
            lineTo(x + 9f * density, y + 11f * density)
            lineTo(x + 16f * density, y + 10f * density)
            close()
        }
        fill.color = color
        canvas.drawPath(arrow, fill)
        stroke.color = 0xFF17211A.toInt()
        stroke.alpha = 235
        stroke.strokeWidth = 1.8f * density
        canvas.drawPath(arrow, stroke)
        fill.color = 0xFFFFFFFF.toInt()
        fill.alpha = 235
        canvas.drawCircle(x, y, 2.2f * density, fill)
    }

    private fun drawRipples(canvas: Canvas, now: Long) {
        val keep = mutableListOf<Pair<PointerPoint, Long>>()
        ripples.forEach { (point, startedAt) ->
            val age = now - startedAt
            val rippleProgress = ((age - 150L).toFloat() / 420f).coerceIn(0f, 1f)
            if (age < 650L) {
                val alpha = ((1f - rippleProgress) * 220f).toInt()
                stroke.color = 0xFFB8F36B.toInt()
                stroke.alpha = alpha
                stroke.strokeWidth = 2f * density
                canvas.drawCircle(point.x * width, point.y * height, (8f + rippleProgress * 26f) * density, stroke)
                keep += point to startedAt
            }
        }
        ripples.clear()
        ripples.addAll(keep)
    }
}

package com.raaka.agent.automation

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.hypot

/** A point on screen in pixels. Pure value type so motion logic is JVM-testable. */
data class CursorPoint(val x: Float, val y: Float)

/**
 * Pure cursor motion + tap-decision logic (no Android types) so it can be unit tested on the JVM.
 *
 * The visible cursor is not decoration only: when Android rejects an accessibility
 * ACTION_CLICK (e.g. WhatsApp's search bar), Raaka falls back to a real dispatched
 * gesture at the element bounds, and the cursor shows the user exactly where that
 * gesture lands.
 */
object CursorMotion {
    /** Ease-in-out cubic; monotonic on [0,1], ease(0)=0, ease(1)=1. */
    fun easeInOut(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return if (c < 0.5f) 4f * c * c * c else 1f - ((-2f * c + 2f).let { it * it * it }) / 2f
    }

    fun interpolate(from: CursorPoint, to: CursorPoint, t: Float): CursorPoint {
        val e = easeInOut(t)
        return CursorPoint(from.x + (to.x - from.x) * e, from.y + (to.y - from.y) * e)
    }

    /** Eased path points from [from] to [to]; first == from, last == to, progress monotonic. */
    fun pathPoints(from: CursorPoint, to: CursorPoint, steps: Int): List<CursorPoint> {
        val n = steps.coerceAtLeast(1)
        return (0..n).map { i -> interpolate(from, to, i.toFloat() / n.toFloat()) }
    }

    /** Linear path (used while following a swipe/scroll gesture already in flight). */
    fun linearPathPoints(from: CursorPoint, to: CursorPoint, steps: Int): List<CursorPoint> {
        val n = steps.coerceAtLeast(1)
        return (0..n).map { i ->
            val t = i.toFloat() / n.toFloat()
            CursorPoint(from.x + (to.x - from.x) * t, from.y + (to.y - from.y) * t)
        }
    }

    fun clampToScreen(point: CursorPoint, widthPx: Int, heightPx: Int, marginPx: Float = 0f): CursorPoint {
        val maxX = (widthPx - marginPx).coerceAtLeast(marginPx)
        val maxY = (heightPx - marginPx).coerceAtLeast(marginPx)
        return CursorPoint(point.x.coerceIn(marginPx, maxX), point.y.coerceIn(marginPx, maxY))
    }

    /** Center of [bounds], clamped on-screen; null when bounds are empty/invalid. */
    fun boundsCenterClamped(bounds: UiBounds?, widthPx: Int, heightPx: Int): CursorPoint? {
        if (bounds == null || bounds.width <= 0 || bounds.height <= 0) return null
        return clampToScreen(
            CursorPoint(bounds.centerX.toFloat(), bounds.centerY.toFloat()),
            widthPx,
            heightPx,
        )
    }

    /** Animation time grows with distance but stays snappy so tasks do not crawl. */
    fun moveDurationMs(from: CursorPoint, to: CursorPoint): Long {
        val dist = hypot(to.x - from.x, to.y - from.y)
        return (160f + dist * 0.22f).toLong().coerceIn(180L, 480L)
    }

    /**
     * Gesture fallback is chosen exactly when the accessibility click was not
     * accepted and we have a valid on-screen target to tap for real.
     */
    fun shouldGestureFallback(clickAccepted: Boolean, hasValidBounds: Boolean): Boolean =
        !clickAccepted && hasValidBounds

    /** Editable fields (search boxes) get an explicit focus attempt; password fields never. */
    fun shouldAttemptFocus(editable: Boolean, isPassword: Boolean): Boolean = editable && !isPassword
}

/** How a tap_element actually landed, reported back to the backend in result data. */
enum class TapMethod(val wire: String) {
    ACCESSIBILITY_CLICK("accessibility_click"),
    GESTURE_FALLBACK("gesture_fallback"),
    FOCUS_AND_GESTURE("focus_and_gesture"),
    FAILED("failed"),
}

data class TapElementOutcome(
    val ok: Boolean,
    val method: TapMethod,
    val focusAttempted: Boolean = false,
)

/**
 * Visible mouse-style cursor drawn in an accessibility overlay window
 * (TYPE_ACCESSIBILITY_OVERLAY): no extra user permission, never touchable or
 * focusable, hidden from the accessibility tree, so it cannot block the user's
 * touches or pollute screen observations.
 *
 * All view work happens on the main thread; suspend functions are cancellable so
 * STOP/task-cancel stops the animation immediately.
 */
class CursorOverlay(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var cursorView: CursorView? = null
    private var animator: ValueAnimator? = null
    private var hideRunnable: Runnable? = null

    @Volatile
    var position: CursorPoint? = null
        private set

    private inner class CursorView(ctx: Context) : View(ctx) {
        var cursor: CursorPoint? = null
        var pulseRadius: Float = 0f
        var pulseAlpha: Int = 0

        private val density = resources.displayMetrics.density
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            setShadowLayer(4f * density, 1.5f * density, 2f * density, Color.argb(140, 0, 0, 0))
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 1.8f * density
            strokeJoin = Paint.Join.ROUND
        }
        private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0, 150, 255)
            style = Paint.Style.STROKE
            strokeWidth = 3f * density
        }

        override fun onDraw(canvas: Canvas) {
            val p = cursor ?: return
            if (pulseAlpha > 0 && pulseRadius > 0f) {
                pulsePaint.alpha = pulseAlpha
                canvas.drawCircle(p.x, p.y, pulseRadius, pulsePaint)
            }
            // Classic mouse arrow, tip at the exact target point.
            val s = density
            val arrow = Path().apply {
                moveTo(p.x, p.y)
                lineTo(p.x, p.y + 24f * s)
                lineTo(p.x + 6.5f * s, p.y + 18.5f * s)
                lineTo(p.x + 10f * s, p.y + 28f * s)
                lineTo(p.x + 13.5f * s, p.y + 26.5f * s)
                lineTo(p.x + 10f * s, p.y + 17f * s)
                lineTo(p.x + 17f * s, p.y + 17f * s)
                close()
            }
            canvas.drawPath(arrow, fillPaint)
            canvas.drawPath(arrow, strokePaint)
        }
    }

    /** Attach the overlay if needed. Main thread only. Returns false if the window was refused. */
    private fun ensureAttached(): Boolean {
        if (cursorView != null) return true
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false
        val view = CursorView(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            isClickable = false
            isFocusable = false
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START }
        return try {
            wm.addView(view, params)
            windowManager = wm
            cursorView = view
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Show the cursor and glide it to [target]. Cancellable (STOP cancels the glide). */
    suspend fun moveTo(target: CursorPoint, durationMs: Long? = null) {
        withContext(Dispatchers.Main) {
            cancelPendingHide()
            if (!ensureAttached()) return@withContext
            val view = cursorView ?: return@withContext
            view.alpha = 1f
            val from = position ?: CursorPoint(target.x, target.y)
            position = target
            view.cursor = from
            view.invalidate()
            val duration = durationMs ?: CursorMotion.moveDurationMs(from, target)
            if (duration <= 0L || from == target) {
                view.cursor = target
                view.invalidate()
                return@withContext
            }
            animateValue(duration) { t ->
                val p = CursorMotion.interpolate(from, target, t)
                view.cursor = p
                view.invalidate()
            }
            view.cursor = target
            view.invalidate()
        }
    }

    /** Follow a straight gesture path (swipe/scroll) over [durationMs]. Cancellable. */
    suspend fun followPath(from: CursorPoint, to: CursorPoint, durationMs: Long) {
        withContext(Dispatchers.Main) {
            cancelPendingHide()
            if (!ensureAttached()) return@withContext
            val view = cursorView ?: return@withContext
            view.alpha = 1f
            position = to
            animateValue(durationMs.coerceAtLeast(1L)) { t ->
                view.cursor = CursorPoint(
                    from.x + (to.x - from.x) * t,
                    from.y + (to.y - from.y) * t,
                )
                view.invalidate()
            }
            view.cursor = to
            view.invalidate()
        }
    }

    /** Click pulse ring at the current cursor position. Non-blocking. */
    fun pulse() {
        mainHandler.post {
            val view = cursorView ?: return@post
            if (!ensureAttached()) return@post
            val density = context.resources.displayMetrics.density
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 320L
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    view.pulseRadius = (6f + 26f * t) * density
                    view.pulseAlpha = ((1f - t) * 200f).toInt()
                    view.invalidate()
                }
                start()
            }
        }
    }

    /** Fade out after [delayMs] idle; any new move cancels the pending hide. */
    fun scheduleHide(delayMs: Long = 1_600L) {
        mainHandler.post {
            cancelPendingHide()
            val runnable = Runnable { fadeOut() }
            hideRunnable = runnable
            mainHandler.postDelayed(runnable, delayMs)
        }
    }

    /** Hide immediately (task end/cancel/service destroy). Safe from any thread. */
    fun hideNow() {
        mainHandler.post {
            cancelPendingHide()
            animator?.cancel()
            animator = null
            cursorView?.alpha = 0f
            cursorView?.cursor = null
            cursorView?.invalidate()
        }
    }

    /** Remove the overlay window entirely (service disconnect/destroy). */
    fun detach() {
        mainHandler.post {
            cancelPendingHide()
            animator?.cancel()
            animator = null
            val view = cursorView
            cursorView = null
            position = null
            if (view != null) {
                runCatching { windowManager?.removeView(view) }
            }
            windowManager = null
        }
    }

    private fun fadeOut() {
        val view = cursorView ?: return
        ValueAnimator.ofFloat(view.alpha, 0f).apply {
            duration = 260L
            addUpdateListener { anim ->
                view.alpha = anim.animatedValue as Float
                if (view.alpha <= 0.01f) {
                    view.cursor = null
                    view.invalidate()
                }
            }
            start()
        }
    }

    private fun cancelPendingHide() {
        hideRunnable?.let { mainHandler.removeCallbacks(it) }
        hideRunnable = null
    }

    /** Run a 0..1 animator on the main thread; coroutine cancellation cancels it. */
    private suspend fun animateValue(durationMs: Long, onFrame: (Float) -> Unit) {
        suspendCancellableCoroutine { cont ->
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durationMs
                // Easing lives in CursorMotion.interpolate; keep animator linear.
                interpolator = LinearInterpolator()
                addUpdateListener { onFrame(it.animatedValue as Float) }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        if (cont.isActive) cont.resume(Unit)
                    }

                    override fun onAnimationCancel(animation: android.animation.Animator) {
                        if (cont.isActive) cont.resume(Unit)
                    }
                })
            }
            animator?.cancel()
            animator = anim
            cont.invokeOnCancellation {
                mainHandler.post { anim.cancel() }
            }
            anim.start()
        }
        if (Thread.currentThread().isInterrupted) throw CancellationException("Cursor animation interrupted")
    }
}

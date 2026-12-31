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
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.hypot
import kotlin.math.roundToInt

/** A point on screen in pixels. Pure value type so motion logic is JVM-testable. */
data class CursorPoint(val x: Float, val y: Float)

/** Where the small cursor window sits and where the arrow tip is inside it. */
data class CursorWindowPlacement(
    val windowX: Int,
    val windowY: Int,
    val tipLocalX: Float,
    val tipLocalY: Float,
)

/** Node flags used by the pure tap-target selection logic. */
data class TapNodeFlags(
    val clickable: Boolean,
    val editable: Boolean,
    val enabled: Boolean,
    val isPassword: Boolean,
)

/**
 * Pure cursor motion + tap/typing decision logic (no Android types), JVM-testable.
 *
 * v0.4.1 lesson: a full-screen alpha-1.0 overlay likely trips Android 12+
 * anti-tapjacking (touches through overlay windows with opacity > 0.8 are
 * blocked), cancelling our own dispatchGesture. So the cursor lives in a
 * small window and is hidden for the exact moment of every gesture.
 */
object CursorMotion {
    /** Idle time before the cursor fades; long enough to stay visible through a task. */
    const val IDLE_HIDE_DELAY_MS = 6_000L

    fun easeInOut(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return if (c < 0.5f) 4f * c * c * c else 1f - ((-2f * c + 2f).let { it * it * it }) / 2f
    }

    fun interpolate(from: CursorPoint, to: CursorPoint, t: Float): CursorPoint {
        val e = easeInOut(t)
        return CursorPoint(from.x + (to.x - from.x) * e, from.y + (to.y - from.y) * e)
    }

    fun pathPoints(from: CursorPoint, to: CursorPoint, steps: Int): List<CursorPoint> {
        val n = steps.coerceAtLeast(1)
        return (0..n).map { i -> interpolate(from, to, i.toFloat() / n.toFloat()) }
    }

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

    fun boundsCenterClamped(bounds: UiBounds?, widthPx: Int, heightPx: Int): CursorPoint? {
        if (bounds == null || bounds.width <= 0 || bounds.height <= 0) return null
        return clampToScreen(
            CursorPoint(bounds.centerX.toFloat(), bounds.centerY.toFloat()),
            widthPx,
            heightPx,
        )
    }

    fun moveDurationMs(from: CursorPoint, to: CursorPoint): Long {
        val dist = hypot(to.x - from.x, to.y - from.y)
        return (160f + dist * 0.22f).toLong().coerceIn(180L, 480L)
    }

    fun shouldGestureFallback(clickAccepted: Boolean, hasValidBounds: Boolean): Boolean =
        !clickAccepted && hasValidBounds

    fun shouldAttemptFocus(editable: Boolean, isPassword: Boolean): Boolean = editable && !isPassword

    /**
     * Placement of the small cursor window for [target]: window is clamped on
     * screen, but the tip local offset is recomputed so the arrow tip still
     * lands exactly on the target even at screen edges.
     */
    fun windowPlacement(
        target: CursorPoint,
        screenWidthPx: Int,
        screenHeightPx: Int,
        windowSizePx: Int,
        tipOffsetX: Float,
        tipOffsetY: Float,
    ): CursorWindowPlacement {
        val maxX = (screenWidthPx - windowSizePx).coerceAtLeast(0)
        val maxY = (screenHeightPx - windowSizePx).coerceAtLeast(0)
        val wx = (target.x - tipOffsetX).roundToInt().coerceIn(0, maxX)
        val wy = (target.y - tipOffsetY).roundToInt().coerceIn(0, maxY)
        return CursorWindowPlacement(
            windowX = wx,
            windowY = wy,
            tipLocalX = target.x - wx,
            tipLocalY = target.y - wy,
        )
    }

    /**
     * Clickable-ancestor rule: given flags for [target, parent, grandparent, ...],
     * pick the first enabled, non-password clickable node. -1 when none (gesture
     * at the target bounds is then the fallback).
     */
    fun chooseClickableAncestor(chain: List<TapNodeFlags>): Int =
        chain.indexOfFirst { it.clickable && it.enabled && !it.isPassword }

    /** Typing may only ever go into an enabled, editable, non-password node. */
    fun canTypeInto(flags: TapNodeFlags): Boolean = flags.editable && flags.enabled && !flags.isPassword

    /**
     * Typing plan after a SET_TEXT attempt: success stops; failure retries once
     * on the freshly focused editable node; never clipboard/paste (would clobber
     * the user's clipboard).
     */
    fun typingNextStep(setTextAccepted: Boolean, alreadyRetried: Boolean): String = when {
        setTextAccepted -> "done"
        !alreadyRetried -> "refocus_and_set_text"
        else -> "failed"
    }
}

enum class TapMethod(val wire: String) {
    ACCESSIBILITY_CLICK("accessibility_click"),
    GESTURE_FALLBACK("gesture_fallback"),
    FOCUS_AND_GESTURE("focus_and_gesture"),
    FAILED("failed"),
}

/** Tap result + diagnostics surfaced to the backend in result data. */
data class TapElementOutcome(
    val ok: Boolean,
    val method: TapMethod,
    val focusAttempted: Boolean = false,
    val overlayAttached: Boolean = false,
    val gestureCompleted: Boolean? = null,
    val nodeClickable: Boolean = false,
    val nodeEditable: Boolean = false,
    val nodeFocused: Boolean = false,
    val boundsUsed: UiBounds? = null,
    val ancestorUsed: Boolean = false,
    val editableDescendantUsed: Boolean = false,
    val matchTier: String = "none",
    val targetFound: Boolean = false,
)

/** Gesture (tap_coordinates/swipe) result + diagnostics. */
data class GestureOutcome(
    val ok: Boolean,
    val overlayAttached: Boolean = false,
    val gestureCompleted: Boolean? = null,
)

/** Typing result + diagnostics. method: set_text / set_text_refocus / failed. */
data class TypeTextOutcome(
    val ok: Boolean,
    val method: String = "failed",
    val overlayAttached: Boolean = false,
    val nodeEditable: Boolean = false,
    val nodeFocused: Boolean = false,
    val boundsUsed: UiBounds? = null,
    val editableDescendantUsed: Boolean = false,
    val matchTier: String = "none",
    val targetFound: Boolean = false,
)

/**
 * Visible mouse-style cursor in a SMALL accessibility overlay window
 * (TYPE_ACCESSIBILITY_OVERLAY, ~96dp, positioned by LayoutParams x/y).
 * Never full-screen, never touchable/focusable, hidden from the a11y tree,
 * and hidden (window alpha 0) during every dispatched gesture so Android
 * anti-tapjacking cannot cancel the gesture.
 */
class CursorOverlay(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var cursorView: CursorView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var animator: ValueAnimator? = null
    private var hideRunnable: Runnable? = null

    @Volatile
    var position: CursorPoint? = null
        private set

    @Volatile
    var isAttached: Boolean = false
        private set

    private val density: Float get() = context.resources.displayMetrics.density
    private val windowSizePx: Int get() = (WINDOW_DP * density).roundToInt()
    private val tipOffsetX: Float get() = TIP_X_DP * density
    private val tipOffsetY: Float get() = TIP_Y_DP * density

    private inner class CursorView(ctx: Context) : View(ctx) {
        var tipLocal: CursorPoint? = null
        var pulseRadius: Float = 0f
        var pulseAlpha: Int = 0

        private val d = resources.displayMetrics.density
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0, 122, 255)
            style = Paint.Style.FILL
            setShadowLayer(4f * d, 1.5f * d, 2f * d, Color.argb(160, 0, 0, 0))
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * d
            strokeJoin = Paint.Join.ROUND
        }
        private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * d
            strokeJoin = Paint.Join.ROUND
        }
        private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0, 150, 255)
            style = Paint.Style.STROKE
            strokeWidth = 3.5f * d
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0, 200, 120)
            style = Paint.Style.FILL
        }
        private val dotStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2f * d
        }

        override fun onDraw(canvas: Canvas) {
            val p = tipLocal ?: return
            if (pulseAlpha > 0 && pulseRadius > 0f) {
                pulsePaint.alpha = pulseAlpha
                canvas.drawCircle(p.x, p.y, pulseRadius, pulsePaint)
            }
            // Status dot above the tip (agent-active indicator).
            val dotY = p.y - 22f * d
            if (dotY > 8f * d) {
                canvas.drawCircle(p.x, dotY, 7f * d, dotPaint)
                canvas.drawCircle(p.x, dotY, 7f * d, dotStroke)
            }
            // ~36dp mouse arrow, tip exactly at the target point.
            val s = d
            val arrow = Path().apply {
                moveTo(p.x, p.y)
                lineTo(p.x, p.y + 36f * s)
                lineTo(p.x + 9.5f * s, p.y + 27.5f * s)
                lineTo(p.x + 15f * s, p.y + 42f * s)
                lineTo(p.x + 20.5f * s, p.y + 39.5f * s)
                lineTo(p.x + 15f * s, p.y + 25f * s)
                lineTo(p.x + 25f * s, p.y + 25f * s)
                close()
            }
            canvas.drawPath(arrow, fillPaint)
            canvas.drawPath(arrow, strokePaint)
            canvas.drawPath(arrow, outlinePaint)
        }
    }

    /** Attach the small overlay window if needed. Main thread only. */
    private fun ensureAttached(): Boolean {
        if (cursorView != null) return true
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false
        val view = CursorView(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            isClickable = false
            isFocusable = false
        }
        val params = WindowManager.LayoutParams(
            windowSizePx,
            windowSizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            alpha = 1f
        }
        return try {
            wm.addView(view, params)
            windowManager = wm
            cursorView = view
            layoutParams = params
            isAttached = true
            true
        } catch (_: Throwable) {
            isAttached = false
            false
        }
    }

    private fun screenSize(): Pair<Int, Int> {
        val m = context.resources.displayMetrics
        return m.widthPixels to m.heightPixels
    }

    /** Move window so arrow tip is at [target]. Main thread only. */
    private fun placeAt(target: CursorPoint) {
        val view = cursorView ?: return
        val params = layoutParams ?: return
        val (sw, sh) = screenSize()
        val placement = CursorMotion.windowPlacement(target, sw, sh, windowSizePx, tipOffsetX, tipOffsetY)
        params.x = placement.windowX
        params.y = placement.windowY
        view.tipLocal = CursorPoint(placement.tipLocalX, placement.tipLocalY)
        runCatching { windowManager?.updateViewLayout(view, params) }
        view.invalidate()
    }

    /** Show cursor and glide window to [target]. Returns overlay-attached. Cancellable. */
    suspend fun moveTo(target: CursorPoint, durationMs: Long? = null): Boolean =
        withContext(Dispatchers.Main) {
            cancelPendingHide()
            if (!ensureAttached()) return@withContext false
            val view = cursorView ?: return@withContext false
            setWindowAlpha(1f)
            view.alpha = 1f
            val from = position ?: target
            position = target
            placeAt(from)
            val duration = durationMs ?: CursorMotion.moveDurationMs(from, target)
            if (duration > 0L && from != target) {
                animateValue(duration) { t -> placeAt(CursorMotion.interpolate(from, target, t)) }
            }
            placeAt(target)
            true
        }

    /** Glide along a path (kept for compatibility; gestures hide the window). */
    suspend fun followPath(from: CursorPoint, to: CursorPoint, durationMs: Long): Boolean =
        withContext(Dispatchers.Main) {
            cancelPendingHide()
            if (!ensureAttached()) return@withContext false
            setWindowAlpha(1f)
            cursorView?.alpha = 1f
            position = to
            animateValue(durationMs.coerceAtLeast(1L)) { t ->
                placeAt(
                    CursorPoint(
                        from.x + (to.x - from.x) * t,
                        from.y + (to.y - from.y) * t,
                    ),
                )
            }
            placeAt(to)
            true
        }

    fun pulse() {
        mainHandler.post {
            if (!ensureAttached()) return@post
            val view = cursorView ?: return@post
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 320L
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    val t = anim.animatedValue as Float
                    view.pulseRadius = (8f + 30f * t) * density
                    view.pulseAlpha = ((1f - t) * 220f).toInt()
                    view.invalidate()
                }
                start()
            }
        }
    }

    private fun setWindowAlpha(alpha: Float) {
        val view = cursorView ?: return
        val params = layoutParams ?: return
        params.alpha = alpha
        runCatching { windowManager?.updateViewLayout(view, params) }
    }

    /**
     * Run [block] (a dispatchGesture) with the cursor window fully transparent,
     * so the gesture is never under a visible overlay. Restores alpha after,
     * including on cancellation (STOP).
     */
    suspend fun <T> withHiddenForGesture(block: suspend () -> T): T {
        withContext(Dispatchers.Main) {
            cancelPendingHide()
            setWindowAlpha(0f)
            cursorView?.alpha = 0f
        }
        // Let the window manager apply the alpha before injecting the gesture.
        delay(60L)
        try {
            return block()
        } finally {
            withContext(Dispatchers.Main) {
                setWindowAlpha(1f)
                cursorView?.alpha = 1f
                position?.let { placeAt(it) }
            }
        }
    }

    fun scheduleHide(delayMs: Long = CursorMotion.IDLE_HIDE_DELAY_MS) {
        mainHandler.post {
            cancelPendingHide()
            val runnable = Runnable { fadeOut() }
            hideRunnable = runnable
            mainHandler.postDelayed(runnable, delayMs)
        }
    }

    fun hideNow() {
        mainHandler.post {
            cancelPendingHide()
            animator?.cancel()
            animator = null
            setWindowAlpha(0f)
            cursorView?.alpha = 0f
            cursorView?.tipLocal = null
            cursorView?.invalidate()
        }
    }

    fun detach() {
        mainHandler.post {
            cancelPendingHide()
            animator?.cancel()
            animator = null
            val view = cursorView
            cursorView = null
            layoutParams = null
            position = null
            isAttached = false
            if (view != null) runCatching { windowManager?.removeView(view) }
            windowManager = null
        }
    }

    private fun fadeOut() {
        val view = cursorView ?: return
        ValueAnimator.ofFloat(view.alpha, 0f).apply {
            duration = 300L
            addUpdateListener { anim ->
                val a = anim.animatedValue as Float
                view.alpha = a
                setWindowAlpha(a)
                if (a <= 0.01f) {
                    view.tipLocal = null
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

    private suspend fun animateValue(durationMs: Long, onFrame: (Float) -> Unit) {
        suspendCancellableCoroutine { cont ->
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durationMs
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
            cont.invokeOnCancellation { mainHandler.post { anim.cancel() } }
            anim.start()
        }
        if (Thread.currentThread().isInterrupted) throw CancellationException("Cursor animation interrupted")
    }

    companion object {
        const val WINDOW_DP = 96f
        const val TIP_X_DP = 48f
        const val TIP_Y_DP = 40f
    }
}

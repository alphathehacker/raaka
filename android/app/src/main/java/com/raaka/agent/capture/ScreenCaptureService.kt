package com.raaka.agent.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import com.raaka.agent.MainActivity
import com.raaka.agent.automation.ScreenCaptureContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

data class ScreenshotCaptureResult(
    val ok: Boolean,
    val base64Png: String? = null,
    val widthPx: Int = 0,
    val heightPx: Int = 0,
    val sha256: String? = null,
    val byteSize: Int = 0,
    val isLikelySecureOrBlank: Boolean = false,
    val errorCode: String? = null,
    val errorMessage: String? = null,
)

/**
 * Compliant foreground service hosting an on-demand MediaProjection session.
 *
 * - Never records continuously or captures in the background without user consent.
 * - Shows a persistent visible notification with a Stop Capture button.
 * - Releases VirtualDisplay, Surface/ImageReader, Image, and Bitmap resources strictly.
 */
class ScreenCaptureService : Service() {

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private val captureMutex = Mutex()

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            MediaProjectionHolder.clearProjection("Screen capture stopped by system or user.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureNotificationChannel()
        captureThread = HandlerThread("raaka-screen-capture").also {
            it.start()
            captureHandler = Handler(it.looper)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            MediaProjectionHolder.clearProjection("Screen capture stopped by user.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (!MediaProjectionHolder.hasActiveSession()) {
            val consent = MediaProjectionHolder.consumeConsent()
            if (consent == null) {
                MediaProjectionHolder.markDenied("No valid screen capture consent available.")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = manager.getMediaProjection(consent.first, consent.second)
            if (projection == null) {
                MediaProjectionHolder.markDenied("System declined to create MediaProjection session.")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            projection.registerCallback(projectionCallback, captureHandler)
            MediaProjectionHolder.attachProjection(projection)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        runCatching { MediaProjectionHolder.activeProjection?.unregisterCallback(projectionCallback) }
        MediaProjectionHolder.clearProjection("Screen capture service destroyed.")
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    suspend fun captureSingleFrame(timeoutMs: Long = 4_000L): ScreenshotCaptureResult =
        captureMutex.withLock {
            val projection = MediaProjectionHolder.activeProjection
                ?: return@withLock ScreenshotCaptureResult(
                    ok = false,
                    errorCode = "PERMISSION_REQUIRED",
                    errorMessage = "Screen capture permission is not active. Grant it in Permissions & Privacy.",
                )
            val handler = captureHandler
                ?: return@withLock ScreenshotCaptureResult(
                    ok = false,
                    errorCode = "INTERNAL_ERROR",
                    errorMessage = "Capture handler unavailable.",
                )

            val (width, height, density) = getDisplayMetrics()
            withContext(Dispatchers.Default) {
                val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
                var virtualDisplay: VirtualDisplay? = null
                try {
                    virtualDisplay = projection.createVirtualDisplay(
                        "raaka-on-demand-capture",
                        width,
                        height,
                        density,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        imageReader.surface,
                        null,
                        handler,
                    )

                    val frameBytes = withTimeoutOrNull(timeoutMs) {
                        suspendCancellableCoroutine<Pair<ByteArray, Boolean>?> { cont ->
                            imageReader.setOnImageAvailableListener({ reader ->
                                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                                reader.setOnImageAvailableListener(null, null)
                                var bitmap: Bitmap? = null
                                var cropped: Bitmap? = null
                                try {
                                    val plane = image.planes[0]
                                    val buffer = plane.buffer
                                    val pixelStride = plane.pixelStride
                                    val rowStride = plane.rowStride
                                    val rowPadding = rowStride - pixelStride * width
                                    bitmap = Bitmap.createBitmap(
                                        width + rowPadding / pixelStride,
                                        height,
                                        Bitmap.Config.ARGB_8888,
                                    )
                                    bitmap.copyPixelsFromBuffer(buffer)
                                    cropped = Bitmap.createBitmap(bitmap, 0, 0, width, height)
                                    val blank = isMostlyBlack(cropped)
                                    val out = ByteArrayOutputStream()
                                    cropped.compress(Bitmap.CompressFormat.PNG, 90, out)
                                    if (cont.isActive) cont.resume(out.toByteArray() to blank)
                                } catch (_: Throwable) {
                                    if (cont.isActive) cont.resume(null)
                                } finally {
                                    cropped?.recycle()
                                    bitmap?.recycle()
                                    image.close()
                                }
                            }, handler)
                        }
                    }

                    if (frameBytes == null) {
                        return@withContext ScreenshotCaptureResult(
                            ok = false,
                            errorCode = "ACTION_TIMEOUT",
                            errorMessage = "Timed out waiting for a screen frame.",
                        )
                    }

                    val (pngBytes, likelyBlank) = frameBytes
                    if (likelyBlank) {
                        return@withContext ScreenshotCaptureResult(
                            ok = false,
                            widthPx = width,
                            heightPx = height,
                            isLikelySecureOrBlank = true,
                            errorCode = "SECURE_SCREEN",
                            errorMessage = "Captured frame appears completely blank/black (likely FLAG_SECURE protected screen).",
                        )
                    }
                    val sha256 = MessageDigest.getInstance("SHA-256")
                        .digest(pngBytes)
                        .joinToString("") { "%02x".format(it) }
                    ScreenshotCaptureResult(
                        ok = true,
                        base64Png = Base64.encodeToString(pngBytes, Base64.NO_WRAP),
                        widthPx = width,
                        heightPx = height,
                        sha256 = sha256,
                        byteSize = pngBytes.size,
                        isLikelySecureOrBlank = false,
                    )
                } finally {
                    imageReader.setOnImageAvailableListener(null, null)
                    runCatching { virtualDisplay?.release() }
                    runCatching { imageReader.close() }
                }
            }
        }

    private fun isMostlyBlack(bitmap: Bitmap): Boolean {
        val stepX = (bitmap.width / 16).coerceAtLeast(1)
        val stepY = (bitmap.height / 16).coerceAtLeast(1)
        var nonBlack = 0
        var total = 0
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                if (r > 6 || g > 6 || b > 6) nonBlack++
                total++
                x += stepX
            }
            y += stepY
        }
        return total > 0 && nonBlack == 0
    }

    @Suppress("DEPRECATION")
    private fun getDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val density = resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            Triple(bounds.width(), bounds.height(), density)
        } else {
            val metrics = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(metrics)
            Triple(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Raaka Screen Capture",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Shown while user-approved on-demand screen capture is active."
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Raaka screen capture ready")
            .setContentText("Captures single frames on demand only. Tap Stop to revoke.")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    null,
                    "Stop",
                    stopIntent,
                ).build(),
            )
            .build()
    }

    companion object {
        const val CHANNEL_ID = "raaka_screen_capture"
        const val NOTIFICATION_ID = 2001
        const val ACTION_START = "com.raaka.agent.action.START_CAPTURE"
        const val ACTION_STOP = "com.raaka.agent.action.STOP_CAPTURE"

        @Volatile
        var instance: ScreenCaptureService? = null
            private set

        fun start(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, ScreenCaptureService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}

/**
 * Contract adapter bridging [ScreenCaptureService] into [ScreenCaptureContract].
 */
class AndroidScreenCaptureAdapter : ScreenCaptureContract {
    override fun hasSessionConsent(): Boolean = MediaProjectionHolder.hasActiveSession()

    override suspend fun capturePngBase64(): String? {
        val result = captureDetailed()
        return if (result.ok) result.base64Png else null
    }

    suspend fun captureDetailed(): ScreenshotCaptureResult {
        val svc = ScreenCaptureService.instance
            ?: return ScreenshotCaptureResult(
                ok = false,
                errorCode = "PERMISSION_REQUIRED",
                errorMessage = "Screen capture service is not running. Grant permission first.",
            )
        return svc.captureSingleFrame()
    }

    override fun release() {
        MediaProjectionHolder.clearProjection("Screen capture released.")
    }
}

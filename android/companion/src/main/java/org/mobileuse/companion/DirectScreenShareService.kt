package org.mobileuse.companion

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
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

internal object DirectScreenRuntime {
    val pendingRequest = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val active = kotlinx.coroutines.flow.MutableStateFlow(false)
    private val lock = Any()
    private var pendingCreatedAt = 0L

    fun request(context: Context): String = synchronized(lock) {
        check(!active.value) { "Direct screen sharing is already active." }
        check(pendingRequest.value == null) { "A screen-sharing approval is already waiting on the phone." }
        val id = "screen_${java.util.UUID.randomUUID()}"
        pendingCreatedAt = System.currentTimeMillis()
        pendingRequest.value = id
        DirectEventBus.publish("screen_share.requested", JSONObject().put("request_id", id))
        notifyOwner(context, id)
        Handler(Looper.getMainLooper()).postDelayed({
            synchronized(lock) {
                if (pendingRequest.value == id && System.currentTimeMillis() - pendingCreatedAt >= REQUEST_TTL_MS) {
                    pendingRequest.value = null
                    pendingCreatedAt = 0L
                    cancelApprovalNotification()
                    DirectEventBus.publish("screen_share.denied", JSONObject().put("request_id", id).put("reason", "expired"))
                }
            }
        }, REQUEST_TTL_MS)
        id
    }

    fun deny(requestId: String) = synchronized(lock) {
        if (pendingRequest.value != requestId) return
        pendingRequest.value = null
        pendingCreatedAt = 0L
        cancelApprovalNotification()
        DirectEventBus.publish("screen_share.denied", JSONObject().put("request_id", requestId))
    }

    fun approve(requestId: String): Boolean = synchronized(lock) {
        if (pendingRequest.value != requestId) return false
        pendingRequest.value = null
        pendingCreatedAt = 0L
        cancelApprovalNotification()
        true
    }

    fun started(requestId: String) = synchronized(lock) {
        pendingRequest.value = null
        pendingCreatedAt = 0L
        active.value = true
        DirectEventBus.publish("screen_share.started", JSONObject().put("request_id", requestId))
    }

    fun stopped() = synchronized(lock) {
        val wasActive = active.value
        active.value = false
        if (wasActive) DirectEventBus.publish("screen_share.stopped")
    }

    fun stop(context: Context) {
        val request = pendingRequest.value
        if (request != null) deny(request)
        context.stopService(Intent(context, DirectScreenShareService::class.java))
    }

    private var getSystemNotificationsHolder: NotificationManager? = null

    private fun notifyOwner(context: Context, requestId: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        getSystemNotificationsHolder = manager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(
                SCREEN_APPROVAL_CHANNEL,
                "Remote screen approvals",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Prompts the phone owner to approve a remote screen-sharing request."
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            })
        }
        val open = PendingIntent.getActivity(
            context,
            206,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(context, SCREEN_APPROVAL_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Remote screen-share request")
            .setContentText("Open mobile-use to review and approve screen capture.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_EVENT)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
        runCatching { manager.notify(206, notification) }
    }

    private fun cancelApprovalNotification() {
        runCatching { getSystemNotificationsHolder?.cancel(206) }
    }

    private const val SCREEN_APPROVAL_CHANNEL = "direct-screen-approval"
    private const val REQUEST_TTL_MS = 10 * 60_000L
}

internal object DirectScreenFrameBus {
    private val frames = kotlinx.coroutines.flow.MutableSharedFlow<ByteArray>(
        replay = 1,
        extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    val subscriberCount get() = frames.subscriptionCount
    suspend fun collect(collector: suspend (ByteArray) -> Unit) {
        frames.collect(collector)
    }
    fun publish(frame: ByteArray) { frames.tryEmit(frame) }
}

internal class DirectScreenShareService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val encoder = Executors.newSingleThreadExecutor()
    private val encoding = AtomicBoolean(false)
    private lateinit var captureThread: HandlerThread
    private lateinit var captureHandler: Handler
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var requestId = ""
    private var lastFrameAt = 0L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        captureThread = HandlerThread("mobile-use-direct-screen").also { it.start() }
        captureHandler = Handler(captureThread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY
        startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        requestId = intent?.getStringExtra(EXTRA_REQUEST_ID).orEmpty()
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val grant = intent?.getParcelableExtra(EXTRA_PERMISSION, Intent::class.java)
        if (requestId.isBlank() || resultCode == 0 || grant == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            projection = manager.getMediaProjection(resultCode, grant)
                ?: throw IllegalStateException("Android did not provide screen capture permission.")
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            }, captureHandler)
            val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            val metrics = resources.displayMetrics
            reader = ImageReader.newInstance(bounds.width(), bounds.height(), PixelFormat.RGBA_8888, 3).also { imageReader ->
                imageReader.setOnImageAvailableListener(::onImageAvailable, captureHandler)
            }
            display = projection?.createVirtualDisplay(
                "mobile-use-direct-screen",
                bounds.width(),
                bounds.height(),
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader?.surface,
                null,
                captureHandler,
            ) ?: throw IllegalStateException("Android could not create the screen capture display.")
            DirectScreenRuntime.started(requestId)
            scope.launch {
                DirectScreenFrameBus.subscriberCount.collect { count ->
                    if (count > 0) return@collect
                    delay(NO_VIEWER_STOP_MS)
                    if (isActive && DirectScreenFrameBus.subscriberCount.value == 0) stopSelf()
                }
            }
        } catch (_: Exception) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun onImageAvailable(source: ImageReader) {
        val image = runCatching { source.acquireLatestImage() }.getOrNull() ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - lastFrameAt < FRAME_INTERVAL_MS || DirectScreenFrameBus.subscriberCount.value == 0 || !encoding.compareAndSet(false, true)) {
            image.close()
            return
        }
        lastFrameAt = now
        encoder.execute {
            try { encode(image)?.let { frame -> DirectScreenFrameBus.publish(frame) } }
            finally {
                image.close()
                encoding.set(false)
            }
        }
    }

    private fun encode(image: Image): ByteArray? {
        if (image.width !in 1..MAX_DIMENSION || image.height !in 1..MAX_DIMENSION) return null
        val plane = image.planes.firstOrNull() ?: return null
        val pixelStride = plane.pixelStride
        if (pixelStride <= 0) return null
        val rowPadding = (plane.rowStride - pixelStride * image.width).coerceAtLeast(0)
        val paddedWidth = image.width + rowPadding / pixelStride
        val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        var cropped: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            padded.copyPixelsFromBuffer(plane.buffer)
            cropped = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
            val scale = minOf(1f, MAX_FRAME_WIDTH.toFloat() / cropped.width, MAX_FRAME_HEIGHT.toFloat() / cropped.height)
            val source = if (scale < 1f) {
                scaled = Bitmap.createScaledBitmap(cropped, (cropped.width * scale).toInt(), (cropped.height * scale).toInt(), true)
                scaled!!
            } else cropped
            return ByteArrayOutputStream().use { output ->
                if (!source.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)) null else output.toByteArray()
            }
        } finally {
            if (scaled !== cropped) scaled?.recycle()
            if (cropped !== padded) cropped?.recycle()
            padded.recycle()
        }
    }

    override fun onDestroy() {
        DirectScreenRuntime.stopped()
        projection?.stop()
        display?.release()
        display = null
        reader?.setOnImageAvailableListener(null, null)
        reader?.close()
        reader = null
        encoder.shutdownNow()
        captureThread.quitSafely()
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(): Notification {
        val stop = PendingIntent.getService(
            this,
            NOTIFICATION_ID,
            Intent(this, DirectScreenShareService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("mobile-use screen sharing")
            .setContentText("The approved screen is available to authenticated API clients.")
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop sharing", stop).build())
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Direct screen sharing", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shows while an approved screen is being shared with remote API clients."
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                },
            )
        }
    }

    companion object {
        private const val CHANNEL_ID = "direct-screen-sharing"
        private const val NOTIFICATION_ID = 207
        private const val ACTION_STOP = "org.mobileuse.companion.DIRECT_SCREEN_STOP"
        private const val EXTRA_REQUEST_ID = "direct.screen.request"
        private const val EXTRA_RESULT_CODE = "direct.screen.result"
        private const val EXTRA_PERMISSION = "direct.screen.permission"
        private const val MAX_DIMENSION = 4096
        private const val MAX_FRAME_WIDTH = 1280
        private const val MAX_FRAME_HEIGHT = 2400
        private const val FRAME_INTERVAL_MS = 200L
        private const val NO_VIEWER_STOP_MS = 60_000L
        private const val JPEG_QUALITY = 58

        fun start(context: Context, requestId: String, resultCode: Int, permission: Intent) {
            check(DirectScreenRuntime.approve(requestId)) { "This screen-sharing request is no longer pending." }
            ContextCompat.startForegroundService(
                context,
                Intent(context, DirectScreenShareService::class.java)
                    .putExtra(EXTRA_REQUEST_ID, requestId)
                    .putExtra(EXTRA_RESULT_CODE, resultCode)
                    .putExtra(EXTRA_PERMISSION, permission),
            )
        }

        fun stop(context: Context) {
            DirectScreenRuntime.stop(context)
        }
    }
}

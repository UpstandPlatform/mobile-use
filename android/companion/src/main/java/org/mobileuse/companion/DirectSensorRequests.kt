package org.mobileuse.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

internal data class DirectSensorRequest(
    val id: String,
    val type: String,
    val seconds: Int,
    val createdAt: Long,
)

internal fun DirectSensorRequest.jsonStatus(): JSONObject = JSONObject()
    .put("request_id", id)
    .put("type", type)
    .put("state", "pending_owner_approval")
    .put("seconds", seconds)

internal data class DirectSensorStatus(
    val id: String,
    val type: String,
    val state: String,
    val seconds: Int,
    val error: String? = null,
) {
    fun json(): JSONObject = JSONObject()
        .put("request_id", id)
        .put("type", type)
        .put("state", state)
        .put("seconds", seconds)
        .put("error", error)
}

internal data class DirectSensorResult(val bytes: ByteArray, val contentType: String)

internal object DirectSensorRuntime {
    val pending = MutableStateFlow<DirectSensorRequest?>(null)
    private data class Outcome(val status: DirectSensorStatus, val result: DirectSensorResult?, val expiresAt: Long)
    private val outcomes = LinkedHashMap<String, Outcome>()
    private val lock = Any()
    private var notificationManager: NotificationManager? = null

    fun request(context: Context, type: String, seconds: Int = 5): DirectSensorRequest = synchronized(lock) {
        require(type in setOf(TYPE_CAMERA_PHOTO, TYPE_MICROPHONE_CLIP)) { "Choose camera_photo or microphone_clip." }
        val duration = if (type == TYPE_MICROPHONE_CLIP) seconds.also {
            require(it in 1..15) { "Microphone clips must be between 1 and 15 seconds." }
        } else 0
        expirePending()
        check(pending.value == null) { "Another sensor request is waiting for owner approval." }
        pruneExpired()
        val request = DirectSensorRequest("direct_sensor_${UUID.randomUUID()}", type, duration, System.currentTimeMillis())
        pending.value = request
        DirectEventBus.publish("sensor.requested", JSONObject()
            .put("request_id", request.id).put("sensor", type).put("seconds", duration))
        notifyOwner(context, request)
        request
    }

    fun status(id: String): DirectSensorStatus? = synchronized(lock) {
        expirePending()
        pruneExpired()
        if (pending.value?.id == id) return@synchronized pending.value?.let { DirectSensorStatus(it.id, it.type, "pending_owner_approval", it.seconds) }
        outcomes[id]?.status
    }

    fun result(id: String): DirectSensorResult? = synchronized(lock) {
        expirePending()
        pruneExpired()
        outcomes[id]?.takeIf { it.status.state == "ready" }?.result
    }

    fun complete(request: DirectSensorRequest, bytes: ByteArray, contentType: String) = synchronized(lock) {
        expirePending()
        if (pending.value?.id != request.id) return@synchronized
        require(bytes.isNotEmpty() && bytes.size <= MAX_RESULT_BYTES) { "The captured media exceeds the API limit." }
        pending.value = null
        notificationManager?.cancel(NOTIFICATION_ID)
        putOutcome(request.id, Outcome(
            DirectSensorStatus(request.id, request.type, "ready", request.seconds),
            DirectSensorResult(bytes.copyOf(), contentType),
            System.currentTimeMillis() + RESULT_TTL_MS,
        ))
        DirectEventBus.publish("sensor.completed", JSONObject()
            .put("request_id", request.id).put("sensor", request.type).put("bytes", bytes.size))
    }

    fun deny(requestId: String, reason: String = "The phone owner denied this sensor request.") = synchronized(lock) {
        val request = pending.value?.takeIf { it.id == requestId } ?: return@synchronized
        pending.value = null
        notificationManager?.cancel(NOTIFICATION_ID)
        putOutcome(requestId, Outcome(
            DirectSensorStatus(requestId, request.type, "denied", request.seconds, reason.take(256)),
            null,
            System.currentTimeMillis() + RESULT_TTL_MS,
        ))
        DirectEventBus.publish("sensor.denied", JSONObject().put("request_id", requestId).put("sensor", request.type))
    }

    fun delete(requestId: String): Boolean = synchronized(lock) {
        if (pending.value?.id == requestId) {
            deny(requestId, "The request was cancelled.")
            return@synchronized true
        }
        outcomes.remove(requestId) != null
    }

    private fun putOutcome(id: String, outcome: Outcome) {
        outcomes[id] = outcome
        while (outcomes.size > MAX_RESULTS) outcomes.remove(outcomes.keys.first())
    }

    private fun pruneExpired() {
        val now = System.currentTimeMillis()
        outcomes.entries.removeAll { it.value.expiresAt <= now }
    }

    private fun expirePending() {
        val request = pending.value ?: return
        if (System.currentTimeMillis() - request.createdAt <= REQUEST_TTL_MS) return
        pending.value = null
        notificationManager?.cancel(NOTIFICATION_ID)
        putOutcome(request.id, Outcome(
            DirectSensorStatus(request.id, request.type, "denied", request.seconds, "The phone owner did not respond before the request expired."),
            null,
            System.currentTimeMillis() + RESULT_TTL_MS,
        ))
        DirectEventBus.publish("sensor.denied", JSONObject().put("request_id", request.id).put("sensor", request.type).put("reason", "expired"))
    }

    private fun notifyOwner(context: Context, request: DirectSensorRequest) {
        val manager = context.getSystemService(NotificationManager::class.java)
        notificationManager = manager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(
                CHANNEL_ID,
                "Remote sensor approvals",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Prompts the phone owner to approve a remote camera or microphone capture."
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            })
        }
        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val label = if (request.type == TYPE_CAMERA_PHOTO) "camera photo" else "${request.seconds}-second microphone clip"
        runCatching {
            manager.notify(NOTIFICATION_ID, Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Remote $label request")
                .setContentText("Open mobile-use to review and approve this capture.")
                .setContentIntent(open)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_EVENT)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .build())
        }
    }

    const val TYPE_CAMERA_PHOTO = "camera_photo"
    const val TYPE_MICROPHONE_CLIP = "microphone_clip"
    private const val CHANNEL_ID = "direct-sensor-approval"
    private const val NOTIFICATION_ID = 208
    private const val RESULT_TTL_MS = 5 * 60_000L
    private const val REQUEST_TTL_MS = 10 * 60_000L
    private const val MAX_RESULT_BYTES = 8 * 1024 * 1024
    private const val MAX_RESULTS = 8
}

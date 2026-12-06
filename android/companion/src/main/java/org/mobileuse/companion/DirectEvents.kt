package org.mobileuse.companion

import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

internal data class DirectEvent(
    val id: String,
    val type: String,
    val createdAt: Long,
    val data: JSONObject,
) {
    fun json(): JSONObject = JSONObject()
        .put("id", id)
        .put("type", type)
        .put("created_at", createdAt)
        .put("data", JSONObject(data.toString()))
}

internal object DirectEventBus {
    private val flow = MutableSharedFlow<DirectEvent>(extraBufferCapacity = 128)

    fun publish(type: String, data: JSONObject = JSONObject()) {
        create(type, data)?.let(::emit)
    }

    fun create(type: String, data: JSONObject = JSONObject()): DirectEvent? {
        if (type !in DirectAccessStore.ALLOWED_EVENTS) return null
        return DirectEvent("evt_${UUID.randomUUID()}", type, System.currentTimeMillis(), JSONObject(data.toString()))
    }

    fun emit(event: DirectEvent) {
        flow.tryEmit(event)
    }

    suspend fun subscribe(collector: suspend (DirectEvent) -> Unit) {
        flow.collect(collector)
    }
}

internal class WebhookDelivery(context: android.content.Context) : AutoCloseable {
    private val store = DirectAccessStore(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .dns(PublicAddressDns)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private var collector: Job? = null
    private val deliveryJobs = ConcurrentHashMap<String, Job>()
    private val networkSlots = Semaphore(4)

    fun start() {
        if (collector?.isActive == true) return
        collector = scope.launch {
            store.pendingWebhookDeliveries().forEach(::scheduleDelivery)
            DirectEventBus.subscribe { event ->
                enqueue(event)
            }
        }
    }

    fun enqueue(event: DirectEvent) {
        val matching = store.webhooks().filter { hook ->
            hook.enabled && ("*" in hook.events || event.type in hook.events)
        }
        matching.forEach { hook ->
            store.enqueueWebhookDelivery(hook.id, event.id, event.json().toString())?.let(::scheduleDelivery)
        }
    }

    override fun close() {
        scope.cancel()
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }

    private fun scheduleDelivery(delivery: PendingWebhookDelivery) {
        if (deliveryJobs.containsKey(delivery.id)) return
        val job = scope.launch(start = CoroutineStart.LAZY) { deliverWithRetry(delivery) }
        val previous = deliveryJobs.putIfAbsent(delivery.id, job)
        if (previous != null) {
            job.cancel()
            return
        }
        job.invokeOnCompletion { deliveryJobs.remove(delivery.id, job) }
        job.start()
    }

    private suspend fun deliverWithRetry(initial: PendingWebhookDelivery) {
        var pending = initial
        while (pending.attempts < MAX_ATTEMPTS) {
            val waitMs = pending.nextAttemptAt - System.currentTimeMillis()
            if (waitMs > 0) delay(waitMs)
            val hook = store.webhooks().firstOrNull { it.id == pending.webhookId }
            if (hook == null || !hook.enabled) {
                store.removeWebhookDelivery(pending.id)
                return
            }
            try {
                networkSlots.withPermit { withContext(Dispatchers.IO) { deliver(hook, pending) } }
                store.removeWebhookDelivery(pending.id)
                return
            } catch (_: Exception) {
                val attempts = pending.attempts + 1
                if (attempts >= MAX_ATTEMPTS) {
                    store.removeWebhookDelivery(pending.id)
                    return
                }
                val nextAttemptAt = System.currentTimeMillis() + minOf(1000L shl (attempts - 1), MAX_RETRY_DELAY_MS)
                store.updateWebhookDelivery(pending.id, attempts, nextAttemptAt)
                pending = pending.copy(attempts = attempts, nextAttemptAt = nextAttemptAt)
            }
        }
        store.removeWebhookDelivery(pending.id)
    }

    private fun deliver(hook: DirectWebhook, pending: PendingWebhookDelivery) {
        val body = pending.payload.toByteArray(Charsets.UTF_8)
        val event = JSONObject(pending.payload)
        val timestamp = event.optLong("created_at").toString()
        val signature = hmacSha256(hook.secret, "$timestamp.".toByteArray(Charsets.UTF_8) + body)
        val request = Request.Builder()
            .url(hook.url)
            .header("Content-Type", "application/json")
            .header("User-Agent", "mobile-use-companion/1")
            .header("X-Mobile-Use-Event", event.optString("type"))
            .header("X-Mobile-Use-Event-Id", pending.eventId)
            .header("X-Mobile-Use-Timestamp", timestamp)
            .header("X-Mobile-Use-Signature", "sha256=$signature")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Webhook returned HTTP ${response.code}.")
        }
    }

    private fun hmacSha256(secret: String, message: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message).joinToString("") { byte -> "%02x".format(byte) }
    }

    companion object {
        private const val MAX_ATTEMPTS = 5
        private const val MAX_RETRY_DELAY_MS = 16_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

private object PublicAddressDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = Dns.SYSTEM.lookup(hostname)
        if (addresses.isEmpty() || addresses.any { !it.isPublicInternetAddress() }) {
            throw IOException("Webhook destination resolves to a non-public address.")
        }
        return addresses
    }
}

private fun InetAddress.isPublicInternetAddress(): Boolean {
    if (isAnyLocalAddress || isLoopbackAddress || isLinkLocalAddress || isSiteLocalAddress || isMulticastAddress) return false
    val bytes = address.map { it.toInt() and 0xff }
    return when (this) {
        is Inet4Address -> {
            val a = bytes[0]
            val b = bytes[1]
            val c = bytes[2]
            when {
                a == 0 || a == 10 || a == 127 || a >= 224 -> false
                a == 100 && b in 64..127 -> false
                a == 169 && b == 254 -> false
                a == 172 && b in 16..31 -> false
                a == 192 && (b == 168 || b == 0 || b == 2) -> false
                a == 198 && (b in 18..19 || b == 51 && c == 100) -> false
                a == 203 && b == 0 && c == 113 -> false
                else -> true
            }
        }
        is Inet6Address -> {
            val first = bytes[0]
            val second = bytes[1]
            first and 0xfe != 0xfc && !(first == 0xfe && second and 0xc0 == 0x80) && first != 0xff
        }
        else -> false
    }
}

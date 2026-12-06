package org.mobileuse.companion

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

internal data class DirectAccessSnapshot(
    val enabled: Boolean,
    val hasTunnelToken: Boolean,
    val keyId: String?,
    val keyCreatedAt: Long?,
    val webhookCount: Int,
)

internal data class DirectWebhook(
    val id: String,
    val url: String,
    val events: Set<String>,
    val secret: String,
    val enabled: Boolean,
    val createdAt: Long,
)

internal data class PendingWebhookDelivery(
    val id: String,
    val webhookId: String,
    val eventId: String,
    val payload: String,
    val attempts: Int,
    val nextAttemptAt: Long,
)

internal class DirectAccessStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val random = SecureRandom()

    fun snapshot(): DirectAccessSnapshot = synchronized(LOCK) {
        val value = read()
        DirectAccessSnapshot(
            enabled = value.optBoolean("enabled"),
            hasTunnelToken = value.optString("tunnelToken").isNotEmpty(),
            keyId = value.optString("keyId").takeIf(String::isNotEmpty),
            keyCreatedAt = value.optLong("keyCreatedAt").takeIf { it > 0 },
            webhookCount = value.optJSONArray("webhooks")?.length() ?: 0,
        )
    }

    fun setEnabled(enabled: Boolean) = synchronized(LOCK) {
        val value = read()
        require(!enabled || value.optString("keyHash").isNotEmpty()) { "Create an API key before enabling remote access." }
        value.put("enabled", enabled)
        write(value)
    }

    fun setTunnelToken(token: String) = synchronized(LOCK) {
        val trimmed = token.trim()
        require(trimmed.length <= MAX_TUNNEL_TOKEN_LENGTH) { "The tunnel token is too long." }
        require(trimmed.isEmpty() || trimmed.matches(Regex("[A-Za-z0-9._=+/-]{20,}"))) { "Paste the complete Cloudflare named tunnel token." }
        val value = read().put("tunnelToken", trimmed)
        write(value)
    }

    fun tunnelToken(): String? = synchronized(LOCK) { read().optString("tunnelToken").takeIf(String::isNotEmpty) }

    fun rotateApiKey(): String = synchronized(LOCK) {
        val value = read()
        val secret = "mua_live_${randomToken(32)}"
        val salt = ByteArray(16).also(random::nextBytes)
        value.put("keyId", "key_${UUID.randomUUID()}")
            .put("keySalt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .put("keyHash", Base64.encodeToString(hashToken(secret, salt), Base64.NO_WRAP))
            .put("keyCreatedAt", System.currentTimeMillis())
        write(value)
        secret
    }

    fun revokeApiKey() = synchronized(LOCK) {
        val value = read()
        value.remove("keyId")
        value.remove("keySalt")
        value.remove("keyHash")
        value.remove("keyCreatedAt")
        value.put("enabled", false)
        write(value)
    }

    fun authenticate(authorization: String?): String? = synchronized(LOCK) {
        val bearer = authorization?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
            ?.substringAfter(' ')
            ?.trim()
            ?: return@synchronized null
        if (bearer.length !in 40..128 || !bearer.startsWith("mua_live_")) return@synchronized null
        val value = read()
        val keyId = value.optString("keyId").takeIf(String::isNotEmpty) ?: return@synchronized null
        val salt = runCatching { Base64.decode(value.getString("keySalt"), Base64.NO_WRAP) }.getOrNull() ?: return@synchronized null
        val expected = runCatching { Base64.decode(value.getString("keyHash"), Base64.NO_WRAP) }.getOrNull() ?: return@synchronized null
        val actual = hashToken(bearer, salt)
        keyId.takeIf { MessageDigest.isEqual(expected, actual) }
    }

    fun createWebhook(url: String, events: Set<String>): DirectWebhook = synchronized(LOCK) {
        val target = validateWebhookUrl(url)
        require(events.isNotEmpty() && events.size <= MAX_WEBHOOK_EVENTS) { "Choose between 1 and $MAX_WEBHOOK_EVENTS event types." }
        require(events.all { it == "*" || it in ALLOWED_EVENTS }) { "One or more webhook event types are unsupported." }
        val hook = DirectWebhook(
            id = "wh_${UUID.randomUUID()}",
            url = target,
            events = events.toSet(),
            secret = "whsec_${randomToken(32)}",
            enabled = true,
            createdAt = System.currentTimeMillis(),
        )
        val value = read()
        val hooks = value.optJSONArray("webhooks") ?: JSONArray()
        require(hooks.length() < MAX_WEBHOOKS) { "The maximum number of webhooks has been reached." }
        hooks.put(hook.toJson())
        value.put("webhooks", hooks)
        write(value)
        hook
    }

    fun webhooks(): List<DirectWebhook> = synchronized(LOCK) {
        val items = read().optJSONArray("webhooks") ?: return@synchronized emptyList()
        (0 until items.length()).mapNotNull { index ->
            runCatching { items.getJSONObject(index).toWebhook() }.getOrNull()
        }
    }

    fun deleteWebhook(id: String): Boolean = synchronized(LOCK) {
        val value = read()
        val hooks = value.optJSONArray("webhooks") ?: return@synchronized false
        val kept = JSONArray()
        var removed = false
        for (index in 0 until hooks.length()) {
            val item = hooks.optJSONObject(index) ?: continue
            if (item.optString("id") == id) removed = true else kept.put(item)
        }
        if (removed) {
            val pending = value.optJSONArray("pendingDeliveries") ?: JSONArray()
            val remaining = JSONArray()
            for (index in 0 until pending.length()) {
                val delivery = pending.optJSONObject(index) ?: continue
                if (delivery.optString("webhookId") != id) remaining.put(delivery)
            }
            value.put("webhooks", kept).put("pendingDeliveries", remaining)
            write(value)
        }
        removed
    }

    fun enqueueWebhookDelivery(webhookId: String, eventId: String, payload: String): PendingWebhookDelivery? = synchronized(LOCK) {
        val value = read()
        val queue = value.optJSONArray("pendingDeliveries") ?: JSONArray()
        val id = "$webhookId:$eventId"
        for (index in 0 until queue.length()) {
            val item = queue.optJSONObject(index) ?: continue
            if (item.optString("id") == id) return@synchronized item.toPendingDelivery()
        }
        val delivery = PendingWebhookDelivery(id, webhookId, eventId, payload, attempts = 0, nextAttemptAt = System.currentTimeMillis())
        queue.put(delivery.toJson())
        while (queue.length() > MAX_PENDING_DELIVERIES) queue.remove(0)
        value.put("pendingDeliveries", queue)
        write(value)
        delivery
    }

    fun pendingWebhookDeliveries(): List<PendingWebhookDelivery> = synchronized(LOCK) {
        val queue = read().optJSONArray("pendingDeliveries") ?: return@synchronized emptyList()
        (0 until queue.length()).mapNotNull { index -> runCatching { queue.getJSONObject(index).toPendingDelivery() }.getOrNull() }
    }

    fun updateWebhookDelivery(id: String, attempts: Int, nextAttemptAt: Long) = synchronized(LOCK) {
        val value = read()
        val queue = value.optJSONArray("pendingDeliveries") ?: return@synchronized
        for (index in 0 until queue.length()) {
            val item = queue.optJSONObject(index) ?: continue
            if (item.optString("id") == id) {
                item.put("attempts", attempts).put("nextAttemptAt", nextAttemptAt)
                write(value)
                return@synchronized
            }
        }
    }

    fun removeWebhookDelivery(id: String) = synchronized(LOCK) {
        val value = read()
        val queue = value.optJSONArray("pendingDeliveries") ?: return@synchronized
        val remaining = JSONArray()
        var removed = false
        for (index in 0 until queue.length()) {
            val item = queue.optJSONObject(index) ?: continue
            if (item.optString("id") == id) removed = true else remaining.put(item)
        }
        if (removed) write(value.put("pendingDeliveries", remaining))
    }

    private fun read(): JSONObject {
        val encoded = preferences.getString(DATA, null) ?: return JSONObject()
        val blob = Base64.decode(encoded, Base64.NO_WRAP)
        require(blob.size > IV_LENGTH) { "Remote access settings are corrupt. Revoke and configure them again." }
        val iv = blob.copyOfRange(0, IV_LENGTH)
        val ciphertext = blob.copyOfRange(IV_LENGTH, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
        return JSONObject(cipher.doFinal(ciphertext).toString(Charsets.UTF_8))
    }

    private fun write(value: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(value.toString().toByteArray(Charsets.UTF_8))
        val blob = cipher.iv + encrypted
        check(preferences.edit().putString(DATA, Base64.encodeToString(blob, Base64.NO_WRAP)).commit()) {
            "Remote access settings could not be saved."
        }
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private fun hashToken(token: String, salt: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(salt + token.toByteArray(Charsets.UTF_8))

    private fun randomToken(bytes: Int): String {
        val value = ByteArray(bytes).also(random::nextBytes)
        return Base64.encodeToString(value, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun validateWebhookUrl(value: String): String {
        require(value.length <= MAX_WEBHOOK_URL_LENGTH) { "The webhook URL is too long." }
        val uri = runCatching { java.net.URI(value.trim()) }.getOrNull()
            ?: throw IllegalArgumentException("Enter a valid HTTPS webhook URL.")
        val host = uri.host?.lowercase()?.trimEnd('.')
        require(uri.scheme.equals("https", ignoreCase = true) && host != null && uri.userInfo == null) {
            "Webhook destinations must use HTTPS and cannot contain embedded credentials."
        }
        require(uri.port == -1 || uri.port == 443) { "Webhook destinations must use the standard HTTPS port." }
        require(!host.endsWith(".localhost") && host != "localhost" && !host.endsWith(".local")) {
            "Local network webhook destinations are not allowed."
        }
        require(!host.contains(':') && !host.matches(Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}"))) {
            "Use a DNS hostname for the webhook destination."
        }
        return uri.toASCIIString()
    }

    companion object {
        private const val PREFERENCES = "direct_access_secure"
        private const val DATA = "encrypted_configuration"
        private const val KEY_ALIAS = "mobile-use-direct-access"
        private const val AAD = "mobile-use-direct-access-v1"
        private const val IV_LENGTH = 12
        private const val MAX_TUNNEL_TOKEN_LENGTH = 4096
        private const val MAX_WEBHOOK_URL_LENGTH = 2048
        private const val MAX_WEBHOOKS = 32
        private const val MAX_WEBHOOK_EVENTS = 16
        private const val MAX_PENDING_DELIVERIES = 500
        private val LOCK = Any()
        val ALLOWED_EVENTS = setOf(
            "remote_access.started", "remote_access.stopped", "command.completed", "command.failed", "device.ui_event",
            "screen_share.requested", "screen_share.started", "screen_share.denied", "screen_share.stopped",
            "sensor.requested", "sensor.completed", "sensor.denied",
        )
    }
}

private fun DirectWebhook.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("url", url)
    .put("events", JSONArray(events.toList()))
    .put("secret", secret)
    .put("enabled", enabled)
    .put("createdAt", createdAt)

private fun PendingWebhookDelivery.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("webhookId", webhookId)
    .put("eventId", eventId)
    .put("payload", payload)
    .put("attempts", attempts)
    .put("nextAttemptAt", nextAttemptAt)

private fun JSONObject.toPendingDelivery(): PendingWebhookDelivery = PendingWebhookDelivery(
    id = getString("id"),
    webhookId = getString("webhookId"),
    eventId = getString("eventId"),
    payload = getString("payload"),
    attempts = optInt("attempts"),
    nextAttemptAt = optLong("nextAttemptAt"),
)

private fun JSONObject.toWebhook(): DirectWebhook = DirectWebhook(
    id = getString("id"),
    url = getString("url"),
    events = getJSONArray("events").let { array -> (0 until array.length()).map { array.getString(it) }.toSet() },
    secret = getString("secret"),
    enabled = optBoolean("enabled", true),
    createdAt = optLong("createdAt"),
)

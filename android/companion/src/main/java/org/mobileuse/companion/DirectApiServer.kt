package org.mobileuse.companion

import android.content.Context
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.send
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore as CoroutineSemaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal class DirectApiServer(context: Context) : AutoCloseable {
    private val applicationContext = context.applicationContext
    private val store = DirectAccessStore(applicationContext)
    private var engine: EmbeddedServer<*, *>? = null

    fun start() {
        check(engine == null) { "The direct API server is already running." }
        engine = embeddedServer(CIO, host = LOOPBACK, port = PORT) {
            install(WebSockets)
            directApi(applicationContext, store)
        }.start(wait = false)
    }

    override fun close() {
        engine?.stop(gracePeriodMillis = 1000, timeoutMillis = 3000)
        engine = null
    }

    companion object {
        const val LOOPBACK = "127.0.0.1"
        const val PORT = 8787
    }
}

private fun Application.directApi(context: Context, store: DirectAccessStore) {
    val limiter = DirectRequestLimiter()
    val operationGate = CoroutineSemaphore(4)
    routing {
        get("/v1/status") {
            if (call.authorize(store, limiter) == null) return@get
            val state = store.snapshot()
            call.respondJson(JSONObject()
                .put("status", "ready")
                .put("api_version", "v1")
                .put("key_id", state.keyId)
                .put("capabilities", JSONArray(PhoneControlCapabilities.current(context).toList()))
                .put("accessibility_enabled", DeviceAccessibilityService.isConnected())
                .put("screen_share", JSONObject()
                    .put("active", DirectScreenRuntime.active.value)
                    .put("pending_request_id", DirectScreenRuntime.pendingRequest.value))
                .put("sensor_request_pending", DirectSensorRuntime.pending.value != null)
                .put("webhook_events", JSONArray(DirectAccessStore.ALLOWED_EVENTS.toList())))
        }

        get("/v1/openapi.json") {
            if (call.authorize(store, limiter) == null) return@get
            call.respondJson(openApiDocument())
        }

        get("/v1/apps") {
            if (call.authorize(store, limiter) == null) return@get
            call.executeOperation(context, JSONObject().put("kind", "apps_list"), operationGate)
        }

        get("/v1/ui") {
            if (call.authorize(store, limiter) == null) return@get
            call.executeOperation(context, JSONObject().put("kind", "observe"), operationGate)
        }

        post("/v1/commands") {
            if (call.authorize(store, limiter) == null) return@post
            val request = call.readJsonBody() ?: return@post
            val operation = request.optJSONObject("operation")
            if (operation == null) {
                call.respondError(HttpStatusCode.BadRequest, "invalid_request", "The request must include an operation object.")
                return@post
            }
            call.executeOperation(context, operation, operationGate)
        }

        get("/v1/screen-share") {
            if (call.authorize(store, limiter) == null) return@get
            call.respondJson(JSONObject()
                .put("active", DirectScreenRuntime.active.value)
                .put("pending_request_id", DirectScreenRuntime.pendingRequest.value))
        }

        post("/v1/screen-share") {
            if (call.authorize(store, limiter) == null) return@post
            try {
                val id = DirectScreenRuntime.request(context)
                call.respondJson(JSONObject().put("state", "pending_owner_approval").put("request_id", id), HttpStatusCode.Accepted)
            } catch (error: IllegalStateException) {
                call.respondError(HttpStatusCode.Conflict, "screen_share_unavailable", error.message ?: "Screen sharing is unavailable.")
            }
        }

        delete("/v1/screen-share") {
            if (call.authorize(store, limiter) == null) return@delete
            DirectScreenShareService.stop(context)
            call.respondJson(JSONObject().put("stopping", true))
        }

        webSocket("/v1/screen") {
            if (!call.authorizeWebSocket(store, limiter)) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Authentication required"))
                return@webSocket
            }
            if (!DirectScreenRuntime.active.value) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Screen sharing needs approval on the phone"))
                return@webSocket
            }
            if (!DirectWebsocketCapacity.acquireScreen()) {
                close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Screen viewer limit reached"))
                return@webSocket
            }
            try { DirectScreenFrameBus.collect { frame -> send(Frame.Binary(true, frame)) } }
            finally { DirectWebsocketCapacity.releaseScreen() }
        }

        post("/v1/sensors/camera-photo") {
            if (call.authorize(store, limiter) == null) return@post
            try {
                val request = DirectSensorRuntime.request(context, DirectSensorRuntime.TYPE_CAMERA_PHOTO)
                call.respondJson(request.jsonStatus(), HttpStatusCode.Accepted)
            } catch (error: IllegalArgumentException) {
                call.respondError(HttpStatusCode.BadRequest, "invalid_sensor_request", error.message ?: "The camera request is invalid.")
            } catch (error: IllegalStateException) {
                call.respondError(HttpStatusCode.Conflict, "sensor_unavailable", error.message ?: "A sensor request is already pending.")
            }
        }

        post("/v1/sensors/microphone-clip") {
            if (call.authorize(store, limiter) == null) return@post
            val requestBody = call.readJsonBody() ?: return@post
            val seconds = requestBody.optInt("seconds", 5)
            try {
                val request = DirectSensorRuntime.request(context, DirectSensorRuntime.TYPE_MICROPHONE_CLIP, seconds)
                call.respondJson(request.jsonStatus(), HttpStatusCode.Accepted)
            } catch (error: IllegalArgumentException) {
                call.respondError(HttpStatusCode.BadRequest, "invalid_sensor_request", error.message ?: "The microphone request is invalid.")
            } catch (error: IllegalStateException) {
                call.respondError(HttpStatusCode.Conflict, "sensor_unavailable", error.message ?: "A sensor request is already pending.")
            }
        }

        get("/v1/sensors/{id}") {
            if (call.authorize(store, limiter) == null) return@get
            val id = call.parameters["id"].orEmpty()
            val status = DirectSensorRuntime.status(id)
            if (status == null) call.respondError(HttpStatusCode.NotFound, "not_found", "No sensor request with that ID exists or its result expired.")
            else call.respondJson(status.json())
        }

        get("/v1/sensors/{id}/result") {
            if (call.authorize(store, limiter) == null) return@get
            val id = call.parameters["id"].orEmpty()
            val status = DirectSensorRuntime.status(id)
            val result = DirectSensorRuntime.result(id)
            when {
                result != null -> call.respondBytes(result.bytes, io.ktor.http.ContentType.parse(result.contentType))
                status == null -> call.respondError(HttpStatusCode.NotFound, "not_found", "No sensor result with that ID exists or its result expired.")
                status.state == "denied" -> call.respondError(HttpStatusCode.Conflict, "sensor_denied", status.error ?: "The phone owner denied this request.")
                else -> call.respondError(HttpStatusCode.Conflict, "sensor_pending", "The phone owner has not completed this request.")
            }
        }

        delete("/v1/sensors/{id}") {
            if (call.authorize(store, limiter) == null) return@delete
            val id = call.parameters["id"].orEmpty()
            if (DirectSensorRuntime.delete(id)) call.respondJson(JSONObject().put("deleted", true).put("request_id", id))
            else call.respondError(HttpStatusCode.NotFound, "not_found", "No sensor request with that ID exists.")
        }

        get("/v1/webhooks") {
            if (call.authorize(store, limiter) == null) return@get
            val hooks = JSONArray()
            store.webhooks().forEach { hooks.put(it.publicJson()) }
            call.respondJson(JSONObject().put("webhooks", hooks))
        }

        post("/v1/webhooks") {
            if (call.authorize(store, limiter) == null) return@post
            val request = call.readJsonBody() ?: return@post
            val eventArray = request.optJSONArray("events")
            if (eventArray == null) {
                call.respondError(HttpStatusCode.BadRequest, "invalid_request", "The request must include an events array.")
                return@post
            }
            try {
                val events = (0 until eventArray.length()).map { eventArray.getString(it) }.toSet()
                val hook = store.createWebhook(request.optString("url"), events)
                call.respondJson(hook.publicJson().put("secret", hook.secret), HttpStatusCode.Created)
            } catch (error: IllegalArgumentException) {
                call.respondError(HttpStatusCode.BadRequest, "invalid_webhook", error.message ?: "The webhook could not be created.")
            }
        }

        delete("/v1/webhooks/{id}") {
            if (call.authorize(store, limiter) == null) return@delete
            val id = call.parameters["id"].orEmpty()
            if (!store.deleteWebhook(id)) {
                call.respondError(HttpStatusCode.NotFound, "not_found", "No webhook with that ID exists.")
            } else {
                call.respondJson(JSONObject().put("deleted", true).put("id", id))
            }
        }

        webSocket("/v1/events") {
            if (!call.authorizeWebSocket(store, limiter)) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Authentication required"))
                return@webSocket
            }
            if (!DirectWebsocketCapacity.acquireEvents()) {
                close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Event listener limit reached"))
                return@webSocket
            }
            try { DirectEventBus.subscribe { event -> send(Frame.Text(event.json().toString())) } }
            finally { DirectWebsocketCapacity.releaseEvents() }
        }
    }
}

private suspend fun ApplicationCall.authorize(store: DirectAccessStore, limiter: DirectRequestLimiter): String? {
    val keyId = store.authenticate(request.headers[HttpHeaders.Authorization])
    val remote = request.local.remoteHost.take(128)
    if (!limiter.allow(keyId ?: "unauthenticated:$remote", authenticated = keyId != null)) {
        respondError(HttpStatusCode.TooManyRequests, "rate_limited", "Request rate exceeded. Retry shortly.")
        return null
    }
    if (keyId == null) {
        response.header(HttpHeaders.WWWAuthenticate, "Bearer")
        respondError(HttpStatusCode.Unauthorized, "unauthorized", "A valid API key is required.")
        return null
    }
    return keyId
}

private fun ApplicationCall.authorizeWebSocket(store: DirectAccessStore, limiter: DirectRequestLimiter): Boolean {
    val keyId = store.authenticate(request.headers[HttpHeaders.Authorization])
    val remote = request.local.remoteHost.take(128)
    return limiter.allow(keyId ?: "unauthenticated:$remote", authenticated = keyId != null) && keyId != null
}

private suspend fun ApplicationCall.executeOperation(
    context: Context,
    operation: JSONObject,
    operationGate: CoroutineSemaphore,
) {
    val kind = operation.optString("kind")
    if (kind !in ALLOWED_OPERATIONS) {
        respondError(HttpStatusCode.BadRequest, "unsupported_operation", "This operation is not exposed by the direct companion API.")
        return
    }
    val id = operation.optString("id").ifBlank { "direct-${System.currentTimeMillis()}" }
    if (id.length > 128) {
        respondError(HttpStatusCode.BadRequest, "invalid_request", "Operation IDs must be 128 characters or fewer.")
        return
    }
    operation.put("id", id)
    val result = operationGate.withPermit {
        withContext(Dispatchers.Default) {
            PhoneControl.execute(context, JSONObject().put("operation", operation))
        }
    }
    val succeeded = result.optString("state") == "succeeded"
    val error = result.optJSONObject("error")
    DirectEventBus.publish(
        if (succeeded) "command.completed" else "command.failed",
        JSONObject().put("operation_id", id).put("operation", kind)
            .put("state", result.optString("state"))
            .put("error_code", error?.optString("code")),
    )
    val status = if (succeeded) HttpStatusCode.OK else HttpStatusCode.fromValue(
        error?.optInt("status", 409)?.takeIf { it in 400..599 } ?: 409,
    )
    respondJson(result, status)
}

private suspend fun ApplicationCall.readJsonBody(): JSONObject? {
    val length = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (length == null) {
        respondError(HttpStatusCode.LengthRequired, "content_length_required", "Send a Content-Length header for JSON requests.")
        return null
    }
    if (length !in 1..MAX_REQUEST_BYTES.toLong()) {
        respondError(HttpStatusCode.PayloadTooLarge, "request_too_large", "JSON request bodies are limited to $MAX_REQUEST_BYTES bytes.")
        return null
    }
    val contentType = request.headers[HttpHeaders.ContentType].orEmpty()
    if (!contentType.substringBefore(';').equals("application/json", ignoreCase = true)) {
        respondError(HttpStatusCode.UnsupportedMediaType, "content_type_required", "Use Content-Type: application/json.")
        return null
    }
    return try {
        val output = ByteArrayOutputStream(length.toInt())
        val buffer = ByteArray(4096)
        val channel = receiveChannel()
        while (true) {
            val count = channel.readAvailable(buffer, 0, buffer.size)
            if (count < 0) break
            if (count == 0) continue
            if (output.size() + count > MAX_REQUEST_BYTES) throw IOException("Request body is too large.")
            output.write(buffer, 0, count)
        }
        JSONObject(output.toByteArray().toString(Charsets.UTF_8))
    } catch (_: Exception) {
        respondError(HttpStatusCode.BadRequest, "invalid_json", "The request body must be a valid JSON object.")
        null
    }
}

private suspend fun ApplicationCall.respondJson(json: JSONObject, status: HttpStatusCode = HttpStatusCode.OK) {
    respondText(json.toString(), ContentType.Application.Json, status)
}

private suspend fun ApplicationCall.respondError(status: HttpStatusCode, code: String, message: String) {
    respondJson(JSONObject().put("error", JSONObject().put("code", code).put("message", message)), status)
}

private fun DirectWebhook.publicJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("url", url)
    .put("events", JSONArray(events.toList()))
    .put("enabled", enabled)
    .put("created_at", createdAt)

private fun openApiDocument(): JSONObject = JSONObject()
    .put("openapi", "3.1.0")
    .put("info", JSONObject().put("title", "mobile-use Direct Companion API").put("version", "1.0.0"))
    .put("servers", JSONArray().put(JSONObject().put("url", "https://<your-tunnel-hostname>")))
    .put("components", JSONObject().put("securitySchemes", JSONObject().put("BearerAuth", JSONObject()
        .put("type", "http").put("scheme", "bearer").put("bearerFormat", "mua_live_…"))))
    .put("security", JSONArray().put(JSONObject().put("BearerAuth", JSONArray())))
    .put("paths", JSONObject()
        .put("/v1/status", JSONObject().put("get", endpoint("Read phone and API capabilities")))
        .put("/v1/apps", JSONObject().put("get", endpoint("List launchable installed apps")))
        .put("/v1/ui", JSONObject().put("get", endpoint("Observe the accessible foreground UI")))
        .put("/v1/commands", JSONObject().put("post", endpoint("Execute a supported companion operation")))
        .put("/v1/screen-share", JSONObject()
            .put("get", endpoint("Read screen-sharing state"))
            .put("post", endpoint("Request phone-owner approval for screen sharing"))
            .put("delete", endpoint("Stop screen sharing")))
        .put("/v1/screen", JSONObject().put("get", endpoint("Receive JPEG screen frames over an authenticated WebSocket")))
        .put("/v1/sensors/camera-photo", JSONObject().put("post", endpoint("Request an owner-approved camera photo")))
        .put("/v1/sensors/microphone-clip", JSONObject().put("post", endpoint("Request an owner-approved microphone clip")))
        .put("/v1/sensors/{id}", JSONObject().put("get", endpoint("Read sensor request state")).put("delete", endpoint("Cancel or delete a sensor request")))
        .put("/v1/sensors/{id}/result", JSONObject().put("get", endpoint("Download an approved sensor result")))
        .put("/v1/events", JSONObject().put("get", endpoint("Subscribe to live events over WebSocket")))
        .put("/v1/webhooks", JSONObject().put("get", endpoint("List webhooks")).put("post", endpoint("Register a signed webhook")))
        .put("/v1/webhooks/{id}", JSONObject().put("delete", endpoint("Delete a webhook"))))

private fun endpoint(summary: String) = JSONObject()
    .put("summary", summary)
    .put("security", JSONArray().put(JSONObject().put("BearerAuth", JSONArray())))

private class DirectRequestLimiter {
    private data class Window(val startedAt: AtomicLong, val requests: AtomicLong)
    private val windows = ConcurrentHashMap<String, Window>()

    fun allow(identity: String, authenticated: Boolean): Boolean {
        val now = System.currentTimeMillis()
        if (windows.size > MAX_IDENTITIES) {
            windows.entries.removeIf { now - it.value.startedAt.get() > WINDOW_MS * 2 }
        }
        val window = windows.computeIfAbsent(identity) { Window(AtomicLong(now), AtomicLong()) }
        synchronized(window) {
            if (now - window.startedAt.get() >= WINDOW_MS) {
                window.startedAt.set(now)
                window.requests.set(0)
            }
            val maximum = if (authenticated) AUTHENTICATED_LIMIT else UNAUTHENTICATED_LIMIT
            return window.requests.incrementAndGet() <= maximum
        }
    }

    companion object {
        private const val WINDOW_MS = 60_000L
        private const val AUTHENTICATED_LIMIT = 180L
        private const val UNAUTHENTICATED_LIMIT = 30L
        private const val MAX_IDENTITIES = 2048
    }
}

private val ALLOWED_OPERATIONS = setOf(
    "apps_list", "app_launch", "app_terminate", "observe", "act", "browser_contexts", "browser_observe", "browser_act", "app_install", "app_reset",
)
private const val MAX_REQUEST_BYTES = 64 * 1024

private object DirectWebsocketCapacity {
    private val eventSlots = Semaphore(16)
    private val screenSlots = Semaphore(3)
    fun acquireEvents() = eventSlots.tryAcquire()
    fun releaseEvents() = eventSlots.release()
    fun acquireScreen() = screenSlots.tryAcquire()
    fun releaseScreen() = screenSlots.release()
}

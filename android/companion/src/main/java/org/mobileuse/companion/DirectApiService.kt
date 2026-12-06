package org.mobileuse.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.system.Os
import android.system.OsConstants
import androidx.core.content.ContextCompat
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

internal object DirectApiRuntime {
    val state = MutableStateFlow("off")
    val detail = MutableStateFlow<String?>(null)
}

internal class DirectApiService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: DirectApiServer? = null
    private var webhookDelivery: WebhookDelivery? = null
    private var tunnel: CloudflareTunnelProcess? = null
    private var tunnelJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            runCatching { DirectAccessStore(this).setEnabled(false) }
            val stopped = DirectEventBus.create("remote_access.stopped")
            if (stopped != null) {
                webhookDelivery?.enqueue(stopped)
                DirectEventBus.emit(stopped)
            }
            scope.launch {
                delay(250)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        try {
            startForeground(
                NOTIFICATION_ID,
                notification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
            val store = DirectAccessStore(this)
            DirectApiRuntime.detail.value = null
            if (!store.snapshot().enabled) {
                stopSelf()
                return START_NOT_STICKY
            }
            if (server == null) {
                DirectApiServer(applicationContext).also { it.start(); server = it }
                webhookDelivery = WebhookDelivery(applicationContext).also { it.start() }
                DirectEventBus.publish("remote_access.started", JSONObject().put("transport", "cloudflare_tunnel"))
            }
            if (intent?.action == ACTION_REFRESH_TUNNEL || tunnel == null) refreshTunnel(store)
            DirectApiRuntime.state.value = if (store.snapshot().hasTunnelToken) "starting" else "local_api_ready"
        } catch (error: Exception) {
            DirectApiRuntime.state.value = "error"
            DirectApiRuntime.detail.value = error.message ?: "The phone API service could not start."
            runCatching { DirectAccessStore(this).setEnabled(false) }
            stopSelf(startId)
        }
        return START_STICKY
    }

    private fun refreshTunnel(store: DirectAccessStore) {
        val previous = tunnel
        tunnel = null
        tunnelJob?.cancel()
        tunnelJob = scope.launch {
            previous?.close()
            val token = store.tunnelToken()
            if (token == null) {
                DirectApiRuntime.state.value = "local_api_ready"
                DirectApiRuntime.detail.value = null
                return@launch
            }
            DirectApiRuntime.state.value = "starting"
            val next = CloudflareTunnelProcess(applicationContext)
            tunnel = next
            try {
                withContext(Dispatchers.IO) { next.start(token) }
                check(next.isAlive()) { "The Cloudflare Tunnel process exited during startup." }
                DirectApiRuntime.state.value = "online"
                while (isActive && next.isAlive()) delay(TUNNEL_HEALTH_INTERVAL_MS)
                if (isActive) throw IllegalStateException("The Cloudflare Tunnel process exited.")
            } catch (error: Exception) {
                next.close()
                if (tunnel === next) tunnel = null
                DirectApiRuntime.state.value = "tunnel_error"
                DirectApiRuntime.detail.value = error.message ?: "Cloudflare Tunnel could not start."
            }
        }
    }

    override fun onDestroy() {
        tunnelJob?.cancel()
        val oldTunnel = tunnel
        if (oldTunnel != null) Thread({ oldTunnel.close() }, "cloudflared-stop").apply { isDaemon = true; start() }
        tunnel = null
        webhookDelivery?.close()
        webhookDelivery = null
        val oldServer = server
        if (oldServer != null) Thread({ oldServer.close() }, "direct-api-stop").apply { isDaemon = true; start() }
        server = null
        DirectApiRuntime.state.value = "off"
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(): Notification {
        val stop = PendingIntent.getService(
            this,
            NOTIFICATION_ID,
            Intent(this, DirectApiService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("mobile-use remote API")
            .setContentText("Authenticated Internet access to this phone is enabled.")
            .setContentIntent(PendingIntent.getActivity(
                this,
                NOTIFICATION_ID,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ))
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Turn off", stop).build())
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Remote companion API", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shows when authenticated remote access to this phone is available."
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                },
            )
        }
    }

    companion object {
        private const val CHANNEL_ID = "direct-companion-api"
        private const val NOTIFICATION_ID = 205
        private const val ACTION_STOP = "org.mobileuse.companion.DIRECT_API_STOP"
        private const val ACTION_REFRESH_TUNNEL = "org.mobileuse.companion.DIRECT_API_REFRESH_TUNNEL"
        private const val TUNNEL_HEALTH_INTERVAL_MS = 5000L

        fun setEnabled(context: Context, enabled: Boolean) {
            val store = DirectAccessStore(context)
            store.setEnabled(enabled)
            if (enabled) {
                try {
                    ContextCompat.startForegroundService(context, Intent(context, DirectApiService::class.java))
                } catch (error: Exception) {
                    store.setEnabled(false)
                    throw error
                }
            } else {
                context.startService(Intent(context, DirectApiService::class.java).setAction(ACTION_STOP))
            }
        }

        fun refreshTunnel(context: Context) {
            if (DirectAccessStore(context).snapshot().enabled) {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, DirectApiService::class.java).setAction(ACTION_REFRESH_TUNNEL),
                )
            }
        }

        fun resumeIfEnabled(context: Context) {
            val store = DirectAccessStore(context)
            if (!store.snapshot().enabled || DirectApiRuntime.state.value != "off") return
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, DirectApiService::class.java))
            }.onFailure {
                runCatching { store.setEnabled(false) }
            }
        }
    }
}

private class CloudflareTunnelProcess(private val context: Context) : AutoCloseable {
    @Volatile private var process: Process? = null
    private val tokenFile = File(context.noBackupFilesDir, "direct-access/tunnel-token")

    @Synchronized
    fun start(token: String) {
        check(process == null) { "Cloudflare Tunnel is already running." }
        val executable = bundledBinary()
        tokenFile.parentFile?.mkdirs()
        tokenFile.writeText(token, Charsets.UTF_8)
        Os.chmod(tokenFile.absolutePath, OsConstants.S_IRUSR or OsConstants.S_IWUSR)
        try {
            val child = ProcessBuilder(
                executable.absolutePath,
                "--no-autoupdate",
                "tunnel",
                "run",
                "--token-file",
                tokenFile.absolutePath,
            ).redirectErrorStream(true).start()
            process = child
            Thread({ child.inputStream.bufferedReader().useLines { lines -> lines.forEach { /* Drain process logs. */ } } }, "cloudflared-log-drain")
                .apply { isDaemon = true; start() }
            Thread.sleep(1500)
            tokenFile.delete()
            check(child.isAlive) { "Cloudflare Tunnel exited during startup." }
        } catch (error: Exception) {
            tokenFile.delete()
            throw error
        }
    }

    @Synchronized
    fun isAlive(): Boolean = process?.isAlive == true

    @Synchronized
    override fun close() {
        process?.let { child ->
            child.destroy()
            runCatching { if (!child.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) child.destroyForcibly() }
        }
        process = null
        tokenFile.delete()
    }

    private fun bundledBinary(): File {
        val abi = Build.SUPPORTED_ABIS.firstOrNull { it == "arm64-v8a" }
            ?: throw IllegalStateException("Cloudflare Tunnel is currently packaged for 64-bit ARM Android phones.")
        val destination = File(context.noBackupFilesDir, "direct-access/cloudflared-2026.11.2-$abi")
        if (destination.exists() && destination.canExecute()) return destination
        if (destination.exists()) check(destination.delete()) { "An old Cloudflare Tunnel executable could not be replaced." }
        destination.parentFile?.mkdirs()
        val temporary = File(destination.parentFile, "cloudflared.tmp")
        context.assets.open("cloudflared/$abi/cloudflared").use { input ->
            temporary.outputStream().use { output -> input.copyTo(output) }
        }
        Os.chmod(temporary.absolutePath, OsConstants.S_IRUSR or OsConstants.S_IWUSR or OsConstants.S_IXUSR)
        check(temporary.canExecute()) { "The Cloudflare Tunnel executable could not be enabled in private app storage." }
        check(temporary.renameTo(destination)) { "Cloudflare Tunnel could not be installed in private app storage." }
        return destination
    }
}

package com.solomonprime.edge.s6

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.ConnectionSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.TlsVersion
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Lightweight API-24+ foreground telemetry service for SolomonPrime edge nodes
 * (Galaxy S6 SM-G920T API 24 & ASUS ZenFone 5Z API 29).
 * Pins TLS 1.2 on API 24, loads custom local CA, keeps opt-in media disabled by default,
 * and publishes compact hardware sensor snapshots on a bounded interval.
 */
class S6EdgeTelemetryAgent : Service() {
    data class SyncStatus(
        val serviceRunning: Boolean = false,
        val syncCount: Int = 0,
        val lastSyncUtc: String = "NEVER",
        val lastResult: String = "STANDBY",
    )

    companion object {
        private const val CHANNEL_ID = "solomonprime_edge_telemetry"
        private const val NOTIFICATION_ID = 2401
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        @Volatile
        var currentStatus: SyncStatus = SyncStatus()
            private set

        @Volatile
        var sharedCollector: HardwareSensorsCollector? = null
            private set

        @Volatile
        var currentVoiceState: String = "IDLE"

        fun buildApi24TlsClient(): OkHttpClient {
            val tls12Spec = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
                .tlsVersions(TlsVersion.TLS_1_2)
                .build()
            return OkHttpClient.Builder()
                .connectionSpecs(listOf(tls12Spec))
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
        }

        fun startService(context: Context) {
            val intent = Intent(context, S6EdgeTelemetryAgent::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            context.stopService(Intent(context, S6EdgeTelemetryAgent::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var collector: HardwareSensorsCollector? = null
    private var irController: S6IrBlasterController? = null
    private var loopJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        collector = HardwareSensorsCollector(this).also {
            it.start()
            sharedCollector = it
        }
        irController = S6IrBlasterController(this)
        startForegroundNotification()
        currentStatus = currentStatus.copy(serviceRunning = true, lastResult = "ACTIVE")
        startPublishLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        loopJob?.cancel()
        scope.cancel()
        collector?.stop()
        sharedCollector = null
        currentStatus = currentStatus.copy(serviceRunning = false, lastResult = "STOPPED")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SolomonPrime Edge Telemetry",
                NotificationManager.IMPORTANCE_LOW,
            )
            mgr.createNotificationChannel(channel)
        }
        val launchIntent = Intent(this, MainActivity::class.java)
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getActivity(this, 0, launchIntent, piFlags)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notif = builder
            .setContentTitle("SolomonPrime Edge Node")
            .setContentText("Background sensor telemetry active (v0.2.0)")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notif)
    }

    private fun startPublishLoop() {
        loopJob?.cancel()
        loopJob = scope.launch {
            while (isActive) {
                val cfg = EdgeEnrollmentConfig.load(this@S6EdgeTelemetryAgent)
                val intervalMs = cfg.telemetryIntervalSec.coerceIn(10, 300) * 1000L
                publishOnce(cfg)
                delay(intervalMs)
            }
        }
    }

    private fun publishOnce(cfg: EdgeEnrollmentConfig) {
        val c = collector ?: return
        val utc = formatUtcNow()
        val endpoint = cfg.telemetryEndpoint
        if (endpoint.isBlank()) {
            currentStatus = currentStatus.copy(
                serviceRunning = true,
                lastSyncUtc = utc,
                lastResult = "LOCAL_ONLY (NO ENDPOINT)",
            )
            return
        }
        val allowLoopback = EdgeTlsTransport.isLoopbackUrl(endpoint)
        if (!endpoint.startsWith("https://") && !allowLoopback) {
            currentStatus = currentStatus.copy(
                serviceRunning = true,
                lastSyncUtc = utc,
                lastResult = "BLOCKED_CLEARTEXT_NON_LOOPBACK",
            )
            return
        }
        try {
            val client = EdgeTlsTransport.buildClient(
                caPemFile = cfg.caCertFile,
                allowLoopbackCleartext = allowLoopback,
                readTimeoutSec = 15L,
            )
            val payload = c.toTelemetryPayloadJson(
                nodeId = cfg.deviceId,
                voiceState = currentVoiceState,
                hasIrEmitter = irController?.hasVerifiedIrEmitter() == true,
            )
            val reqBuilder = Request.Builder()
                .url(endpoint)
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .header("X-Solomon-Device-Id", cfg.deviceId)
                .header("X-Solomon-Cert-SHA256", cfg.certFingerprintSha256)
            if (cfg.apiToken.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${cfg.apiToken}")
            }
            client.newCall(reqBuilder.build()).execute().use { resp ->
                currentStatus = currentStatus.copy(
                    serviceRunning = true,
                    syncCount = if (resp.isSuccessful) currentStatus.syncCount + 1 else currentStatus.syncCount,
                    lastSyncUtc = utc,
                    lastResult = if (resp.isSuccessful) "HTTP ${resp.code} OK" else "HTTP ${resp.code}",
                )
            }
        } catch (e: Exception) {
            currentStatus = currentStatus.copy(
                serviceRunning = true,
                lastSyncUtc = utc,
                lastResult = "ERR: ${e.javaClass.simpleName}",
            )
        }
    }

    private fun formatUtcNow(): String {
        val sdf = SimpleDateFormat("HH:mm:ss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }
}

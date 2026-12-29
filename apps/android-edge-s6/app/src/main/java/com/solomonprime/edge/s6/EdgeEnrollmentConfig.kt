package com.solomonprime.edge.s6

import android.content.Context
import android.os.Environment
import org.json.JSONObject
import java.io.File

/**
 * Parameterized runtime enrollment & endpoint configuration loaded strictly from local
 * device storage (app-private external files dir or fallback SolomonPrime dir).
 * Zero hostnames, LAN IPs, serials, or bearer tokens are ever hardcoded in source.
 */
data class EdgeEnrollmentConfig(
    val deviceId: String,
    val mode: String,
    val state: String,
    val scope: String,
    val role: String,
    val certFingerprintSha256: String,
    val tlsMaxVersion: String,
    val controllerBaseUrl: String,
    val chatEndpoint: String,
    val telemetryEndpoint: String,
    val hudUrl: String,
    val apiToken: String,
    val chatModel: String,
    val telemetryIntervalSec: Int,
    val batteryTempAlertC: Double,
    val caCertFile: File?,
    val configFile: File?,
    val loadError: String? = null,
) {
    val isActive: Boolean get() = state.equals("active", ignoreCase = true)
    val shortFingerprint: String
        get() = if (certFingerprintSha256.length >= 16) {
            "${certFingerprintSha256.substring(0, 16)}..."
        } else {
            certFingerprintSha256.ifBlank { "UNBOUND" }
        }

    companion object {
        fun resolveStateDir(context: Context): File {
            val candidates = listOfNotNull(
                context.getExternalFilesDir(null),
                File(Environment.getExternalStorageDirectory(), "SolomonPrime"),
            )
            return candidates.firstOrNull { File(it, "enrollment.json").isFile }
                ?: candidates.first()
        }

        fun load(context: Context): EdgeEnrollmentConfig {
            val dir = resolveStateDir(context)
            val enrollFile = File(dir, "enrollment.json")
            val caFile = File(dir, "solomonprime-ca.pem").takeIf { it.isFile }
            if (!enrollFile.isFile) {
                return EdgeEnrollmentConfig(
                    deviceId = "unregistered-edge",
                    mode = "none",
                    state = "not_staged",
                    scope = "",
                    role = "edge_sensor",
                    certFingerprintSha256 = "",
                    tlsMaxVersion = "TLSv1.2",
                    controllerBaseUrl = "",
                    chatEndpoint = "",
                    telemetryEndpoint = "",
                    hudUrl = "",
                    apiToken = "",
                    chatModel = "solomonprime",
                    telemetryIntervalSec = 30,
                    batteryTempAlertC = 40.0,
                    caCertFile = caFile,
                    configFile = null,
                    loadError = "NOT_STAGED",
                )
            }
            return try {
                val obj = JSONObject(enrollFile.readText())
                val baseUrl = obj.optString("controller_base_url", "").trim().trimEnd('/')
                val chatEp = obj.optString("chat_endpoint", "").trim().ifBlank {
                    if (baseUrl.isNotBlank()) "$baseUrl/v1/chat/completions" else ""
                }
                val teleEp = obj.optString("telemetry_endpoint", "").trim().ifBlank {
                    if (baseUrl.isNotBlank()) "$baseUrl/v1/edge/telemetry" else ""
                }
                val hud = obj.optString("hud_url", "").trim()
                val interval = obj.optInt("telemetry_interval_sec", 30).coerceIn(10, 300)
                val tempAlert = obj.optDouble("battery_temp_alert_c", 40.0).coerceIn(30.0, 55.0)
                EdgeEnrollmentConfig(
                    deviceId = obj.optString("device_id", "unknown-edge").trim(),
                    mode = obj.optString("mode", "unknown").trim(),
                    state = obj.optString("state", "unknown").trim(),
                    scope = obj.optString("scope", "").trim(),
                    role = obj.optString("role", "edge_sensor").trim(),
                    certFingerprintSha256 = obj.optString("cert_fingerprint_sha256", "").trim().lowercase(),
                    tlsMaxVersion = obj.optString("tls_max_version", "TLSv1.2").trim(),
                    controllerBaseUrl = baseUrl,
                    chatEndpoint = chatEp,
                    telemetryEndpoint = teleEp,
                    hudUrl = hud,
                    apiToken = obj.optString("api_token", "").trim(),
                    chatModel = obj.optString("chat_model", "solomonprime").trim().ifBlank { "solomonprime" },
                    telemetryIntervalSec = interval,
                    batteryTempAlertC = tempAlert,
                    caCertFile = caFile,
                    configFile = enrollFile,
                    loadError = null,
                )
            } catch (e: Exception) {
                EdgeEnrollmentConfig(
                    deviceId = "read-error",
                    mode = "unknown",
                    state = "read_error",
                    scope = "",
                    role = "edge_sensor",
                    certFingerprintSha256 = "",
                    tlsMaxVersion = "TLSv1.2",
                    controllerBaseUrl = "",
                    chatEndpoint = "",
                    telemetryEndpoint = "",
                    hudUrl = "",
                    apiToken = "",
                    chatModel = "solomonprime",
                    telemetryIntervalSec = 30,
                    batteryTempAlertC = 40.0,
                    caCertFile = caFile,
                    configFile = enrollFile,
                    loadError = "READ_ERROR (${e.javaClass.simpleName})",
                )
            }
        }
    }
}

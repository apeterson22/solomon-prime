package com.solomonprime.android.node

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import com.solomonprime.android.BuildConfig
import com.solomonprime.android.InstallResultReceiver
import com.solomonprime.android.edge.RemoteEndpointValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

private val OTA_SHA256_RE = Regex("^[0-9a-f]{64}$")

data class MobileOtaFlavorEntry(
  val flavor: String,
  val filename: String,
  val versionName: String,
  val versionCode: Int,
  val gitSha: String,
  val sha256: String,
  val sizeBytes: Long,
  val publishedAtS: Double?,
  val releaseNotes: String,
  val downloadPath: String,
)

data class MobileOtaCheckResult(
  val ok: Boolean,
  val currentFlavor: String,
  val currentVersionCode: Int,
  val currentVersionName: String,
  val remoteEntry: MobileOtaFlavorEntry? = null,
  val updateAvailable: Boolean = false,
  val statusMessage: String,
)

/**
 * Wireless Over-The-Air (OTA) APK updater connecting Android phones & barn tablets
 * directly to SolomonPrime controller (`/api/v1/mobile/ota/manifest` + `/download/{flavor}`).
 *
 * Security & Integrity Guarantees:
 * - Validates endpoint with RemoteEndpointValidator (HTTPS required in release builds;
 *   RFC1918 private LAN HTTP permitted strictly in debug builds).
 * - Authenticates with enrolled mobile Bearer token (`chat` scope).
 * - Verifies 64-char SHA-256 digest AND `PK` APK ZIP header before staging PackageInstaller.
 */
object ControllerOtaUpdater {
  private val json = Json { ignoreUnknownKeys = true }
  private val httpClient =
    OkHttpClient.Builder()
      .connectTimeout(12, TimeUnit.SECONDS)
      .readTimeout(180, TimeUnit.SECONDS)
      .build()

  fun activeFlavorName(isRootedEdgeProfile: Boolean = BuildConfig.ROOTED_EDGE_PROFILE): String =
    if (isRootedEdgeProfile) "rootedEdge" else "standardRemote"

  /** Pure-JVM parser + version comparator for `/api/v1/mobile/ota/manifest`. */
  fun parseManifestForFlavor(
    rawJson: String,
    flavor: String,
    installedVersionCode: Int,
    installedVersionName: String,
    lastInstalledSha256: String = "",
  ): MobileOtaCheckResult {
    val root =
      runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
        ?: return MobileOtaCheckResult(
          ok = false,
          currentFlavor = flavor,
          currentVersionCode = installedVersionCode,
          currentVersionName = installedVersionName,
          statusMessage = "Invalid OTA manifest JSON.",
        )
    val flavors = root["flavors"] as? JsonObject
    val obj = flavors?.get(flavor) as? JsonObject
      ?: return MobileOtaCheckResult(
        ok = true,
        currentFlavor = flavor,
        currentVersionCode = installedVersionCode,
        currentVersionName = installedVersionName,
        remoteEntry = null,
        updateAvailable = false,
        statusMessage = "No OTA package published yet for profile '$flavor'.",
      )

    val sha = obj["sha256"]?.jsonPrimitive?.content?.trim()?.lowercase(Locale.US).orEmpty()
    if (!OTA_SHA256_RE.matches(sha)) {
      return MobileOtaCheckResult(
        ok = false,
        currentFlavor = flavor,
        currentVersionCode = installedVersionCode,
        currentVersionName = installedVersionName,
        statusMessage = "Rejected OTA manifest: invalid 64-char SHA-256 digest.",
      )
    }

    val remoteCode = obj["version_code"]?.jsonPrimitive?.intOrNull ?: 0
    val remoteVer = obj["version_name"]?.jsonPrimitive?.content?.trim().orEmpty().ifEmpty { "0.0.0" }
    val entry =
      MobileOtaFlavorEntry(
        flavor = flavor,
        filename = obj["filename"]?.jsonPrimitive?.content ?: "solomonprime-$flavor.apk",
        versionName = remoteVer,
        versionCode = remoteCode,
        gitSha = obj["git_sha"]?.jsonPrimitive?.content.orEmpty(),
        sha256 = sha,
        sizeBytes = obj["size_bytes"]?.jsonPrimitive?.longOrNull ?: 0L,
        publishedAtS = obj["published_at_s"]?.jsonPrimitive?.doubleOrNull,
        releaseNotes = obj["release_notes"]?.jsonPrimitive?.content.orEmpty(),
        downloadPath = obj["download_path"]?.jsonPrimitive?.content ?: "/api/v1/mobile/ota/download/$flavor",
      )

    val newerVersion = remoteCode > installedVersionCode
    val newerBuildSameCode =
      remoteCode == installedVersionCode &&
        lastInstalledSha256.isNotBlank() &&
        !lastInstalledSha256.equals(sha, ignoreCase = true)
    val updateReady = newerVersion || newerBuildSameCode
    val msg =
      if (updateReady) {
        "OTA UPDATE READY: v$remoteVer (#$remoteCode ${entry.gitSha.take(7)}) · ${String.format(Locale.US, "%.1f MB", entry.sizeBytes / 1048576.0)}"
      } else {
        "UP TO DATE: v$installedVersionName (#$installedVersionCode) matches controller ($flavor · ${sha.take(8)})"
      }

    return MobileOtaCheckResult(
      ok = true,
      currentFlavor = flavor,
      currentVersionCode = installedVersionCode,
      currentVersionName = installedVersionName,
      remoteEntry = entry,
      updateAvailable = updateReady,
      statusMessage = msg,
    )
  }

  fun validateControllerOtaBaseUrl(
    rawBaseUrl: String?,
    allowLoopbackCleartext: Boolean = BuildConfig.ALLOW_LOOPBACK_CLEARTEXT,
  ): String? {
    val clean = rawBaseUrl?.trim().orEmpty()
    if (clean.isEmpty()) return null
    val res = RemoteEndpointValidator.validate(clean, allowLoopbackCleartext = allowLoopbackCleartext)
    return if (res.valid) res.normalizedUrl else null
  }

  suspend fun checkForUpdate(
    controllerBaseUrl: String?,
    bearerToken: String?,
    lastInstalledSha256: String = "",
  ): MobileOtaCheckResult =
    withContext(Dispatchers.IO) {
      val flavor = activeFlavorName()
      val base = validateControllerOtaBaseUrl(controllerBaseUrl)
        ?: return@withContext MobileOtaCheckResult(
          ok = false,
          currentFlavor = flavor,
          currentVersionCode = BuildConfig.VERSION_CODE,
          currentVersionName = BuildConfig.VERSION_NAME,
          statusMessage = "Controller URL not configured or blocked by TLS policy.",
        )

      val reqBuilder = Request.Builder().url("$base/api/v1/mobile/ota/manifest").get()
      val tok = bearerToken?.trim().orEmpty()
      if (tok.isNotEmpty()) reqBuilder.header("Authorization", "Bearer $tok")

      runCatching {
        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
          val body = resp.body?.string().orEmpty()
          if (!resp.isSuccessful) {
            return@use MobileOtaCheckResult(
              ok = false,
              currentFlavor = flavor,
              currentVersionCode = BuildConfig.VERSION_CODE,
              currentVersionName = BuildConfig.VERSION_NAME,
              statusMessage = "OTA check HTTP ${resp.code}",
            )
          }
          parseManifestForFlavor(
            rawJson = body,
            flavor = flavor,
            installedVersionCode = BuildConfig.VERSION_CODE,
            installedVersionName = BuildConfig.VERSION_NAME,
            lastInstalledSha256 = lastInstalledSha256,
          )
        }
      }.getOrElse { t ->
        MobileOtaCheckResult(
          ok = false,
          currentFlavor = flavor,
          currentVersionCode = BuildConfig.VERSION_CODE,
          currentVersionName = BuildConfig.VERSION_NAME,
          statusMessage = "OTA check failed: ${t.javaClass.simpleName}",
        )
      }
    }

  /**
   * Downloads the verified flavor APK over Wi-Fi LAN or Tailscale HTTPS, validates SHA-256 +
   * ZIP `PK` magic bytes, and commits an Android PackageInstaller session.
   */
  suspend fun downloadVerifyAndInstall(
    context: Context,
    controllerBaseUrl: String?,
    bearerToken: String?,
    entry: MobileOtaFlavorEntry,
    onProgress: (String) -> Unit = {},
  ): Result<String> =
    withContext(Dispatchers.IO) {
      runCatching {
        val base = validateControllerOtaBaseUrl(controllerBaseUrl)
          ?: throw IllegalArgumentException("Controller URL invalid or rejected by security policy.")
        if (!OTA_SHA256_RE.matches(entry.sha256)) {
          throw IllegalArgumentException("Invalid expected SHA-256 digest.")
        }
        val path = if (entry.downloadPath.startsWith("/")) entry.downloadPath else "/api/v1/mobile/ota/download/${entry.flavor}"
        val reqBuilder = Request.Builder().url("$base$path").get()
        val tok = bearerToken?.trim().orEmpty()
        if (tok.isNotEmpty()) reqBuilder.header("Authorization", "Bearer $tok")

        val cacheDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val apkFile = File(cacheDir, "solomonprime-ota-${entry.flavor}.apk")
        if (apkFile.exists()) apkFile.delete()

        onProgress("CONNECTING TO SOLOMONPRIME OTA...")
        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
          if (!resp.isSuccessful) {
            throw IllegalStateException("OTA download failed with HTTP ${resp.code}")
          }
          val body = resp.body ?: throw IllegalStateException("Empty OTA response body")
          val total = body.contentLength()
          var downloaded = 0L
          var lastReportMs = 0L
          body.byteStream().use { input ->
            apkFile.outputStream().use { output ->
              val buf = ByteArray(16 * 1024)
              while (true) {
                val n = input.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
                downloaded += n
                val now = System.currentTimeMillis()
                if (now - lastReportMs >= 350L) {
                  lastReportMs = now
                  val mb = String.format(Locale.US, "%.1f", downloaded / 1048576.0)
                  if (total > 0) {
                    val pct = ((downloaded * 100) / total).toInt()
                    onProgress("DOWNLOADING OTA: $mb MB ($pct%)")
                  } else {
                    onProgress("DOWNLOADING OTA: $mb MB")
                  }
                }
              }
            }
          }
        }

        onProgress("VERIFYING SHA-256 (${entry.sha256.take(10)}...)")
        val actualSha = sha256Hex(apkFile)
        if (!actualSha.equals(entry.sha256, ignoreCase = true)) {
          apkFile.delete()
          throw SecurityException("SHA-256 mismatch! Expected ${entry.sha256.take(12)}, got ${actualSha.take(12)}")
        }
        val magic = apkFile.inputStream().use { it.read() to it.read() }
        if (magic.first != 0x50 || magic.second != 0x4B) {
          apkFile.delete()
          throw SecurityException("Downloaded payload is not a valid APK archive.")
        }

        onProgress("STAGING ANDROID PACKAGE INSTALLER...")
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setSize(apkFile.length())
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
          session.openWrite("solomonprime-ota.apk", 0, apkFile.length()).use { out ->
            apkFile.inputStream().use { inp -> inp.copyTo(out) }
            session.fsync(out)
          }
          val cbIntent = Intent(context, InstallResultReceiver::class.java)
          val mutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
          val pi = PendingIntent.getBroadcast(
            context,
            sessionId,
            cbIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag,
          )
          session.commit(pi.intentSender)
        }
        "OTA VERIFIED & STAGED (v${entry.versionName} · SHA-256 OK) — CONFIRM ANDROID INSTALL PROMPT"
      }
    }
}

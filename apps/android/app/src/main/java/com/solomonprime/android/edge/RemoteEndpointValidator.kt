package com.solomonprime.android.edge

import java.net.URI

/**
 * Validates runtime pairing / remote controller URLs (entered via AegisQR or manual onboarding).
 * - Primary remote path: Tailscale Serve HTTPS (https://<magicdns>.ts.net).
 * - Secondary LAN path: HTTPS with local custom CA mTLS (TLS 1.2 compatible on API 24).
 * - Strictly rejects arbitrary insecure cleartext http:// URLs in release mode!
 */
data class EndpointValidationResult(
  val valid: Boolean,
  val normalizedUrl: String? = null,
  val transportKind: String = "invalid",
  val errorReason: String? = null,
)

object RemoteEndpointValidator {
  fun validate(
    rawUrl: String,
    allowLoopbackCleartext: Boolean = false,
  ): EndpointValidationResult {
    val trimmed = rawUrl.trim().trimEnd('/')
    if (trimmed.isEmpty()) {
      return EndpointValidationResult(valid = false, errorReason = "Endpoint URL is required.")
    }
    val uri =
      try {
        URI(trimmed)
      } catch (_: Exception) {
        return EndpointValidationResult(valid = false, errorReason = "Malformed endpoint URL.")
      }

    val scheme = uri.scheme?.lowercase().orEmpty()
    val host = uri.host?.lowercase().orEmpty()
    if (host.isEmpty()) {
      return EndpointValidationResult(valid = false, errorReason = "Endpoint URL must include a valid host.")
    }

    if (scheme == "https") {
      val kind =
        when {
          host.endsWith(".ts.net") -> "tailscale_serve_https"
          else -> "lan_or_custom_https_mtls"
        }
      return EndpointValidationResult(valid = true, normalizedUrl = trimmed, transportKind = kind)
    }

    if (scheme == "http") {
      val isLoopback = host == "127.0.0.1" || host == "localhost"
      if (allowLoopbackCleartext && isLoopback) {
        return EndpointValidationResult(
          valid = true,
          normalizedUrl = trimmed,
          transportKind = "debug_loopback_adb_reverse",
        )
      }
      if (allowLoopbackCleartext && isPrivateLanHost(host)) {
        return EndpointValidationResult(
          valid = true,
          normalizedUrl = trimmed,
          transportKind = "debug_private_lan_http",
        )
      }
      return EndpointValidationResult(
        valid = false,
        errorReason = "Cleartext HTTP is rejected in release mode. Use Tailscale Serve HTTPS (https://<host>.ts.net) or LAN HTTPS/mTLS.",
      )
    }

    return EndpointValidationResult(
      valid = false,
      errorReason = "Unsupported URI scheme '$scheme'. Only https:// is permitted.",
    )
  }

  /**
   * Matches RFC1918 private LAN IPv4 addresses or local homelab domains (.home.arpa / .local).
   * Strictly gated behind debug-mode cleartext opt-in; never permits public cleartext HTTP.
   */
  fun isPrivateLanHost(host: String): Boolean {
    val h = host.trim().lowercase()
    if (h.endsWith(".home.arpa") || h.endsWith(".local")) return true
    val parts = h.split('.')
    if (parts.size != 4) return false
    val octets = parts.map { it.toIntOrNull() ?: return false }
    if (octets.any { it !in 0..255 }) return false
    return octets[0] == 10 ||
      (octets[0] == 192 && octets[1] == 168) ||
      (octets[0] == 172 && octets[1] in 16..31)
  }

  /**
   * Returns true when host/port/tls targets a SolomonPrime HTTP/REST controller
   * (Tailscale Serve HTTPS :443, LAN mTLS :8443, or FastAPI controller :8765) rather
   * than a legacy WebSocket gateway (:18789). Prevents spurious WebSocket / 403 upgrades.
   */
  fun isLikelyHttpRestController(host: String, port: Int, tls: Boolean): Boolean {
    if (host.trim().isEmpty()) return false
    if (port == 18789) return false
    return port == 8765 || (tls && (port == 443 || port == 8443))
  }

  fun buildControllerBaseUrl(host: String, port: Int, tls: Boolean): String {
    val cleanHost = host.trim()
    val scheme = if (tls) "https" else "http"
    val portSuffix = if ((tls && port == 443) || (!tls && port == 80)) "" else ":$port"
    return "$scheme://$cleanHost$portSuffix"
  }
}

package com.solomonprime.android.edge

import com.topjohnwu.superuser.Shell

/**
 * Strictly allowlisted root capability bridge powered by topjohnwu/libsu.
 *
 * Security invariants:
 * - EDGE_ROOT_FEATURES_ENABLED defaults to FALSE (fail-closed).
 * - Requires explicit Admin Approval ID AND a non-empty operator review note before any action.
 * - NEVER accepts arbitrary shell or `su` strings from chat, LLM tools, or external payloads.
 * - Wireless ADB (tcp:5555) is never enabled by this controller.
 */
enum class AllowlistedRootAction(
  val command: String,
  val description: String,
  val mutating: Boolean,
) {
  BATTERY_ACC_STATUS(
    command = "command -v acc >/dev/null 2>&1 && acc -i || cat /sys/class/power_supply/battery/store_mode 2>/dev/null || echo UNAVAILABLE",
    description = "Read VR-25/acc or Samsung store_mode battery charge-limit status",
    mutating = false,
  ),
  BATTERY_ACC_SELF_TEST(
    command = "command -v acc >/dev/null 2>&1 && acc -t || echo ACC_NOT_INSTALLED",
    description = "Run VR-25/acc charging switch self-test (acc -t)",
    mutating = false,
  ),
  BATTERY_STORE_MODE_ENABLE(
    command = "test -w /sys/class/power_supply/battery/store_mode && echo 1 > /sys/class/power_supply/battery/store_mode && cat /sys/class/power_supply/battery/store_mode",
    description = "Enable Samsung store_mode 40-80% charge cap fallback",
    mutating = true,
  ),
  BATTERY_STORE_MODE_DISABLE(
    command = "test -w /sys/class/power_supply/battery/store_mode && echo 0 > /sys/class/power_supply/battery/store_mode && cat /sys/class/power_supply/battery/store_mode",
    description = "Restore normal charging on Samsung store_mode node",
    mutating = true,
  ),
  WIFI_THROTTLE_STATUS(
    command = "settings get global wifi_scan_throttle_enabled",
    description = "Inspect Android 10+ Wi-Fi scan throttling setting",
    mutating = false,
  ),
  WIFI_THROTTLE_DISABLE(
    command = "settings put global wifi_scan_throttle_enabled 0 && settings get global wifi_scan_throttle_enabled",
    description = "Disable Android 10+ Wi-Fi scan throttling for Tricorder survey",
    mutating = true,
  ),
  WIFI_THROTTLE_RESTORE(
    command = "settings put global wifi_scan_throttle_enabled 1 && settings get global wifi_scan_throttle_enabled",
    description = "Re-enable Android 10+ Wi-Fi scan throttling default",
    mutating = true,
  ),
  LOCAL_CA_STATUS(
    command = "ls -1 /apex/com.android.conscrypt/cacerts /system/etc/security/cacerts 2>/dev/null | wc -l",
    description = "Read-only system CA store presence check (never commits certs)",
    mutating = false,
  ),
}

data class RootExecutionResult(
  val ok: Boolean,
  val action: AllowlistedRootAction,
  val outputLines: List<String> = emptyList(),
  val errorMessage: String? = null,
)

class RootedEdgeController(
  val rootedProfileEnabled: Boolean = false,
  val backendRootFeaturesEnabled: Boolean = false, // EDGE_ROOT_FEATURES_ENABLED=false default
  private val commandRunner: (String) -> Pair<Boolean, List<String>> = ::defaultLibsuRunner,
) {
  /** Rejects ANY raw arbitrary shell/su string immediately (fail-closed). */
  fun rejectArbitraryCommand(rawCommand: String): Nothing {
    throw SecurityException(
      "ARBITRARY_ROOT_SHELL_FORBIDDEN: Raw shell/su strings are strictly prohibited; use AllowlistedRootAction only (rejected ${rawCommand.length} chars).",
    )
  }

  fun executeAllowlisted(
    action: AllowlistedRootAction,
    adminApprovalId: String,
    reviewNote: String,
  ): RootExecutionResult {
    if (!rootedProfileEnabled) {
      return RootExecutionResult(
        ok = false,
        action = action,
        errorMessage = "ROOTED_PROFILE_DISABLED: Standard/Remote flavor does not run root actions.",
      )
    }
    if (!backendRootFeaturesEnabled) {
      return RootExecutionResult(
        ok = false,
        action = action,
        errorMessage = "EDGE_ROOT_FEATURES_DISABLED: EDGE_ROOT_FEATURES_ENABLED is false by default.",
      )
    }
    if (adminApprovalId.isBlank()) {
      return RootExecutionResult(
        ok = false,
        action = action,
        errorMessage = "ADMIN_APPROVAL_REQUIRED: Explicit Admin Approval ID is required.",
      )
    }
    if (reviewNote.isBlank()) {
      return RootExecutionResult(
        ok = false,
        action = action,
        errorMessage = "REVIEW_NOTE_REQUIRED: A non-empty operator review note is required.",
      )
    }
    return try {
      val (success, lines) = commandRunner(action.command)
      RootExecutionResult(
        ok = success,
        action = action,
        outputLines = lines.take(24),
        errorMessage = if (success) null else "ROOT_COMMAND_FAILED (device unrooted or denied)",
      )
    } catch (t: Throwable) {
      RootExecutionResult(
        ok = false,
        action = action,
        errorMessage = "ROOT_EXEC_EXCEPTION: ${t.javaClass.simpleName}",
      )
    }
  }

  companion object {
    const val BATTERY_TEMP_ALERT_C = 40.0

    fun isBatteryOverTemp(tempC: Double): Boolean = tempC >= BATTERY_TEMP_ALERT_C

    private fun defaultLibsuRunner(command: String): Pair<Boolean, List<String>> {
      val result = Shell.cmd(command).exec()
      return Pair(result.isSuccess, result.out)
    }
  }
}

package com.solomonprime.android.node

import com.solomonprime.android.protocol.SolomonPrimeCanvasA2UICommand
import com.solomonprime.android.protocol.SolomonPrimeCanvasCommand
import com.solomonprime.android.protocol.SolomonPrimeCameraCommand
import com.solomonprime.android.protocol.SolomonPrimeDeviceCommand
import com.solomonprime.android.protocol.SolomonPrimeLocationCommand
import com.solomonprime.android.protocol.SolomonPrimeNotificationsCommand
import com.solomonprime.android.protocol.SolomonPrimeScreenCommand
import com.solomonprime.android.protocol.SolomonPrimeSmsCommand

enum class InvokeCommandAvailability {
  Always,
  CameraEnabled,
  LocationEnabled,
  SmsAvailable,
  DebugBuild,
}

data class InvokeCommandSpec(
  val name: String,
  val requiresForeground: Boolean = false,
  val availability: InvokeCommandAvailability = InvokeCommandAvailability.Always,
)

object InvokeCommandRegistry {
  val all: List<InvokeCommandSpec> =
    listOf(
      InvokeCommandSpec(
        name = SolomonPrimeCanvasCommand.Present.rawValue,
        requiresForeground = true,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeCanvasCommand.Hide.rawValue,
        requiresForeground = true,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeCanvasCommand.Navigate.rawValue,
        requiresForeground = true,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeCanvasCommand.Eval.rawValue,
        requiresForeground = true,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeCanvasCommand.Snapshot.rawValue,
        requiresForeground = true,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeCanvasA2UICommand.Push.rawValue,
        requiresForeground = true,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeCanvasA2UICommand.PushJSONL.rawValue,
        requiresForeground = true,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeCanvasA2UICommand.Reset.rawValue,
        requiresForeground = true,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeScreenCommand.Record.rawValue,
        requiresForeground = true,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeCameraCommand.List.rawValue,
        requiresForeground = true,
        availability = InvokeCommandAvailability.CameraEnabled,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeCameraCommand.Snap.rawValue,
        requiresForeground = true,
        availability = InvokeCommandAvailability.CameraEnabled,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeCameraCommand.Clip.rawValue,
        requiresForeground = true,
        availability = InvokeCommandAvailability.CameraEnabled,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeLocationCommand.Get.rawValue,
        availability = InvokeCommandAvailability.LocationEnabled,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeDeviceCommand.Status.rawValue,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeDeviceCommand.Info.rawValue,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeDeviceCommand.Permissions.rawValue,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeDeviceCommand.Health.rawValue,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeNotificationsCommand.List.rawValue,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeNotificationsCommand.Actions.rawValue,
      ),
      InvokeCommandSpec(
        name = SolomonPrimeSmsCommand.Send.rawValue,
        availability = InvokeCommandAvailability.SmsAvailable,
      ),
      InvokeCommandSpec(
        name = "debug.logs",
        availability = InvokeCommandAvailability.DebugBuild,
      ),
      InvokeCommandSpec(
        name = "debug.ed25519",
        availability = InvokeCommandAvailability.DebugBuild,
      ),
      InvokeCommandSpec(name = "app.update"),
    )

  private val byNameInternal: Map<String, InvokeCommandSpec> = all.associateBy { it.name }

  fun find(command: String): InvokeCommandSpec? = byNameInternal[command]

  fun advertisedCommands(
    cameraEnabled: Boolean,
    locationEnabled: Boolean,
    smsAvailable: Boolean,
    debugBuild: Boolean,
  ): List<String> {
    return all
      .filter { spec ->
        when (spec.availability) {
          InvokeCommandAvailability.Always -> true
          InvokeCommandAvailability.CameraEnabled -> cameraEnabled
          InvokeCommandAvailability.LocationEnabled -> locationEnabled
          InvokeCommandAvailability.SmsAvailable -> smsAvailable
          InvokeCommandAvailability.DebugBuild -> debugBuild
        }
      }
      .map { it.name }
  }
}

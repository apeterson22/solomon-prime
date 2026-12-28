package com.solomonprime.android.node

import com.solomonprime.android.protocol.SolomonPrimeCameraCommand
import com.solomonprime.android.protocol.SolomonPrimeDeviceCommand
import com.solomonprime.android.protocol.SolomonPrimeLocationCommand
import com.solomonprime.android.protocol.SolomonPrimeNotificationsCommand
import com.solomonprime.android.protocol.SolomonPrimeSmsCommand
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InvokeCommandRegistryTest {
  @Test
  fun advertisedCommands_respectsFeatureAvailability() {
    val commands =
      InvokeCommandRegistry.advertisedCommands(
        cameraEnabled = false,
        locationEnabled = false,
        smsAvailable = false,
        debugBuild = false,
      )

    assertFalse(commands.contains(SolomonPrimeCameraCommand.Snap.rawValue))
    assertFalse(commands.contains(SolomonPrimeCameraCommand.Clip.rawValue))
    assertFalse(commands.contains(SolomonPrimeCameraCommand.List.rawValue))
    assertFalse(commands.contains(SolomonPrimeLocationCommand.Get.rawValue))
    assertTrue(commands.contains(SolomonPrimeDeviceCommand.Status.rawValue))
    assertTrue(commands.contains(SolomonPrimeDeviceCommand.Info.rawValue))
    assertTrue(commands.contains(SolomonPrimeDeviceCommand.Permissions.rawValue))
    assertTrue(commands.contains(SolomonPrimeDeviceCommand.Health.rawValue))
    assertTrue(commands.contains(SolomonPrimeNotificationsCommand.List.rawValue))
    assertTrue(commands.contains(SolomonPrimeNotificationsCommand.Actions.rawValue))
    assertFalse(commands.contains(SolomonPrimeSmsCommand.Send.rawValue))
    assertFalse(commands.contains("debug.logs"))
    assertFalse(commands.contains("debug.ed25519"))
    assertTrue(commands.contains("app.update"))
  }

  @Test
  fun advertisedCommands_includesFeatureCommandsWhenEnabled() {
    val commands =
      InvokeCommandRegistry.advertisedCommands(
        cameraEnabled = true,
        locationEnabled = true,
        smsAvailable = true,
        debugBuild = true,
      )

    assertTrue(commands.contains(SolomonPrimeCameraCommand.Snap.rawValue))
    assertTrue(commands.contains(SolomonPrimeCameraCommand.Clip.rawValue))
    assertTrue(commands.contains(SolomonPrimeCameraCommand.List.rawValue))
    assertTrue(commands.contains(SolomonPrimeLocationCommand.Get.rawValue))
    assertTrue(commands.contains(SolomonPrimeDeviceCommand.Status.rawValue))
    assertTrue(commands.contains(SolomonPrimeDeviceCommand.Info.rawValue))
    assertTrue(commands.contains(SolomonPrimeDeviceCommand.Permissions.rawValue))
    assertTrue(commands.contains(SolomonPrimeDeviceCommand.Health.rawValue))
    assertTrue(commands.contains(SolomonPrimeNotificationsCommand.List.rawValue))
    assertTrue(commands.contains(SolomonPrimeNotificationsCommand.Actions.rawValue))
    assertTrue(commands.contains(SolomonPrimeSmsCommand.Send.rawValue))
    assertTrue(commands.contains("debug.logs"))
    assertTrue(commands.contains("debug.ed25519"))
    assertTrue(commands.contains("app.update"))
  }
}

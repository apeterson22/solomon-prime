package com.solomonprime.android.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class SolomonPrimeProtocolConstantsTest {
  @Test
  fun canvasCommandsUseStableStrings() {
    assertEquals("canvas.present", SolomonPrimeCanvasCommand.Present.rawValue)
    assertEquals("canvas.hide", SolomonPrimeCanvasCommand.Hide.rawValue)
    assertEquals("canvas.navigate", SolomonPrimeCanvasCommand.Navigate.rawValue)
    assertEquals("canvas.eval", SolomonPrimeCanvasCommand.Eval.rawValue)
    assertEquals("canvas.snapshot", SolomonPrimeCanvasCommand.Snapshot.rawValue)
  }

  @Test
  fun a2uiCommandsUseStableStrings() {
    assertEquals("canvas.a2ui.push", SolomonPrimeCanvasA2UICommand.Push.rawValue)
    assertEquals("canvas.a2ui.pushJSONL", SolomonPrimeCanvasA2UICommand.PushJSONL.rawValue)
    assertEquals("canvas.a2ui.reset", SolomonPrimeCanvasA2UICommand.Reset.rawValue)
  }

  @Test
  fun capabilitiesUseStableStrings() {
    assertEquals("canvas", SolomonPrimeCapability.Canvas.rawValue)
    assertEquals("camera", SolomonPrimeCapability.Camera.rawValue)
    assertEquals("screen", SolomonPrimeCapability.Screen.rawValue)
    assertEquals("voiceWake", SolomonPrimeCapability.VoiceWake.rawValue)
    assertEquals("location", SolomonPrimeCapability.Location.rawValue)
    assertEquals("sms", SolomonPrimeCapability.Sms.rawValue)
    assertEquals("device", SolomonPrimeCapability.Device.rawValue)
  }

  @Test
  fun cameraCommandsUseStableStrings() {
    assertEquals("camera.list", SolomonPrimeCameraCommand.List.rawValue)
    assertEquals("camera.snap", SolomonPrimeCameraCommand.Snap.rawValue)
    assertEquals("camera.clip", SolomonPrimeCameraCommand.Clip.rawValue)
  }

  @Test
  fun screenCommandsUseStableStrings() {
    assertEquals("screen.record", SolomonPrimeScreenCommand.Record.rawValue)
  }

  @Test
  fun notificationsCommandsUseStableStrings() {
    assertEquals("notifications.list", SolomonPrimeNotificationsCommand.List.rawValue)
    assertEquals("notifications.actions", SolomonPrimeNotificationsCommand.Actions.rawValue)
  }

  @Test
  fun deviceCommandsUseStableStrings() {
    assertEquals("device.status", SolomonPrimeDeviceCommand.Status.rawValue)
    assertEquals("device.info", SolomonPrimeDeviceCommand.Info.rawValue)
    assertEquals("device.permissions", SolomonPrimeDeviceCommand.Permissions.rawValue)
    assertEquals("device.health", SolomonPrimeDeviceCommand.Health.rawValue)
  }
}

package com.solomonprime.android.tricorder

import android.app.Application
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowSensorManager
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.RobolectricTestRunner
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TricorderSensorConsentTest {
  @Test
  @Suppress("DEPRECATION")
  fun pressureBaselineRequiresOptInAndFreshReadingAndClearsOnStop() {
    val context = RuntimeEnvironment.getApplication()
    val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    val shadow = shadowOf(manager)
    val sensor = ShadowSensor.newInstance(Sensor.TYPE_PRESSURE)
    shadow.addSensor(sensor)
    val controller = TricorderSensorController(context)
    controller.start()
    assertFalse(controller.calibrateRelativeAltitude())
    assertTrue(controller.setSensorReadingsEnabled(true))
    assertFalse(controller.calibrateRelativeAltitude())

    val event = ShadowSensorManager.createSensorEvent(1, Sensor.TYPE_PRESSURE)
    event.sensor = sensor
    event.values[0] = 1000f
    controller.onSensorChanged(event)
    assertTrue(controller.calibrateRelativeAltitude())
    assertEquals(0f, controller.telemetry.value.relativeAltitudeMeters!!, 0.001f)
    event.values[0] = 999f
    controller.onSensorChanged(event)
    assertTrue(controller.telemetry.value.relativeAltitudeMeters!! > 0f)
    ShadowSystemClock.advanceBy(Duration.ofSeconds(6))
    assertFalse(controller.calibrateRelativeAltitude())
    controller.stop()
    assertNull(controller.telemetry.value.relativeAltitudeMeters)
  }

  @Test
  fun sensorsStartOnlyAfterOptInAndStopWithController() {
    val context = RuntimeEnvironment.getApplication()
    val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    val shadow = shadowOf(manager)
    shadow.addSensor(ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER))
    val controller = TricorderSensorController(context)

    controller.start()
    assertFalse(shadow.hasListener(controller))
    assertFalse(controller.telemetry.value.sensorReadingsEnabled)

    assertTrue(controller.setSensorReadingsEnabled(true))
    assertTrue(shadow.hasListener(controller))
    assertTrue(controller.telemetry.value.sensorReadingsEnabled)

    controller.stop()
    assertFalse(shadow.hasListener(controller))
    assertFalse(controller.telemetry.value.sensorReadingsEnabled)
    assertFalse(controller.setSensorReadingsEnabled(true))
  }

  @Test
  fun unavailableSensorRegistrationRemainsDisabled() {
    val context = RuntimeEnvironment.getApplication()
    val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    val shadow = shadowOf(manager)
    shadow.addSensor(ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER))
    shadow.setForceListenersToFail(true)
    val controller = TricorderSensorController(context)
    controller.start()

    assertFalse(controller.setSensorReadingsEnabled(true))
    assertFalse(shadow.hasListener(controller))
    assertFalse(controller.telemetry.value.sensorReadingsEnabled)
    controller.stop()
  }
}

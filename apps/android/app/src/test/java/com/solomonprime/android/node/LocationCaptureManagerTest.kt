package com.solomonprime.android.node

import android.Manifest
import android.content.Context
import android.location.Location
import android.location.LocationManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class LocationCaptureManagerTest {
  @Test
  @Config(sdk = [24, 28, 34])
  fun cachedLocationFormatsUtcOnSupportedAndroidVersions() = runTest {
    Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
    try {
      val context = RuntimeEnvironment.getApplication()
      shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
      val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
      shadowOf(manager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
      val location = Location(LocationManager.GPS_PROVIDER).apply {
        latitude = 12.0
        longitude = 34.0
        accuracy = 4f
        time = 1_700_000_000_000
      }
      shadowOf(manager).simulateLocation(location)
      val payload = LocationCaptureManager(context).getLocation(
        listOf(LocationManager.GPS_PROVIDER), null, 1000, true,
      )
      val json = Json.parseToJsonElement(payload.payloadJson).jsonObject
      assertEquals("2023-11-14T22:13:20Z", json.getValue("timestamp").jsonPrimitive.content)
      assertEquals("12.0", json.getValue("lat").jsonPrimitive.content)
    } finally {
      Dispatchers.resetMain()
    }
  }
}

package com.solomonprime.android.node

import com.solomonprime.android.gateway.DeviceIdentityStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class DebugHandlerTest {
  @Test
  @Config(sdk = [24, 25])
  fun logCaptureOnOldAndroidReportsUnavailable() {
    val context = RuntimeEnvironment.getApplication()
    val result = DebugHandler(context, DeviceIdentityStore(context)).handleLogs()
    assertFalse(result.ok)
    assertEquals("UNAVAILABLE", result.error?.code)
  }
}

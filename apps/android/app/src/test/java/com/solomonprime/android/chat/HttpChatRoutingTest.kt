@file:Suppress("DEPRECATION")

package com.solomonprime.android.chat

import com.solomonprime.android.gateway.DeviceAuthTokenStore
import com.solomonprime.android.gateway.DeviceIdentityStore
import com.solomonprime.android.gateway.GatewaySession
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HttpChatRoutingTest {
  @Test
  fun httpChatUsesLocalOnlyModelAndScopedBearer() {
    val server = MockWebServer()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    try {
      server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"OK"}}]}"""))
      server.start()
      val auth = object : DeviceAuthTokenStore {
        override fun loadToken(deviceId: String, role: String): String? = null
        override fun saveToken(deviceId: String, role: String, token: String) = Unit
      }
      val session = GatewaySession(
        scope = scope,
        identityStore = DeviceIdentityStore(RuntimeEnvironment.getApplication()),
        deviceAuthStore = auth,
        onConnected = { _, _, _ -> },
        onDisconnected = {},
        onEvent = { _, _ -> },
      )
      val controller = ChatController(
        scope = scope,
        session = session,
        json = Json,
        supportsChatSubscribe = false,
        httpControllerBaseUrlProvider = { server.url("/").toString().trimEnd('/') },
        httpBearerTokenProvider = { "test-scoped-token" },
      )
      controller.onHttpControllerHealthChanged(true)
      controller.sendMessage("Hello", "off", emptyList())
      val request = server.takeRequest(15, TimeUnit.SECONDS)
      assertNotNull(request)
      assertEquals("Bearer test-scoped-token", request!!.getHeader("Authorization"))
      val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
      assertEquals("solomonprime-local", body["model"]?.jsonPrimitive?.content)
    } finally {
      scope.cancel()
      server.shutdown()
    }
  }
}

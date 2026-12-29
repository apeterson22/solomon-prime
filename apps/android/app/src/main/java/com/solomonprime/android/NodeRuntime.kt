package com.solomonprime.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.solomonprime.android.chat.ChatController
import com.solomonprime.android.chat.ChatMessage
import com.solomonprime.android.chat.ChatPendingToolCall
import com.solomonprime.android.chat.ChatSessionEntry
import com.solomonprime.android.chat.OutgoingAttachment
import com.solomonprime.android.edge.RemoteEndpointValidator
import com.solomonprime.android.gateway.DeviceAuthStore
import com.solomonprime.android.gateway.DeviceIdentityStore
import com.solomonprime.android.gateway.GatewayDiscovery
import com.solomonprime.android.gateway.GatewayEndpoint
import com.solomonprime.android.gateway.GatewaySession
import com.solomonprime.android.gateway.probeGatewayTlsFingerprint
import com.solomonprime.android.node.*
import com.solomonprime.android.protocol.SolomonPrimeCanvasA2UIAction
import com.solomonprime.android.tricorder.BluetoothPeerMesh
import com.solomonprime.android.tricorder.DeviceKnowledgeBrainStore
import com.solomonprime.android.tricorder.WireframeStructureStore
import com.solomonprime.android.tricorder.ManualReferenceStore
import com.solomonprime.android.voice.MicCaptureManager
import com.solomonprime.android.voice.VoiceWakeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class NodeRuntime(context: Context) {
  private val appContext = context.applicationContext
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  val prefs = SecurePrefs(appContext)
  val manualReferences =
    ManualReferenceStore(
      read = { prefs.getString("tricorder.manualReferences") },
      write = { prefs.commitString("tricorder.manualReferences", it) },
    )
  val deviceKnowledgeBrain =
    DeviceKnowledgeBrainStore(
      read = { prefs.getString("tricorder.deviceKnowledgeBrain") },
      write = { prefs.commitString("tricorder.deviceKnowledgeBrain", it) },
    )
  val wireframeStore =
    WireframeStructureStore(
      read = { prefs.getString("tricorder.wireframeWalls") },
      write = { prefs.commitString("tricorder.wireframeWalls", it) },
    )
  val peerMesh = BluetoothPeerMesh(appContext)
  private val deviceAuthStore = DeviceAuthStore(prefs)
  val canvas = CanvasController()
  val camera = CameraCaptureManager(appContext)
  val location = LocationCaptureManager(appContext)
  val screenRecorder = ScreenRecordManager(appContext)
  val sms = SmsManager(appContext)
  val ai = AiHandler(appContext)
  private val json = Json { ignoreUnknownKeys = true }

  private val externalAudioCaptureActive = MutableStateFlow(false)

  private val voiceWake: VoiceWakeManager by lazy {
    VoiceWakeManager(
      context = appContext,
      scope = scope,
      onCommand = { command ->
        nodeSession.sendNodeEvent(
          event = "agent.request",
          payloadJson =
            buildJsonObject {
              put("message", JsonPrimitive(command))
              put("sessionKey", JsonPrimitive(resolveMainSessionKey()))
              put("thinking", JsonPrimitive(resolveRouteThinking(chatThinkingLevel.value)))
              put("deliver", JsonPrimitive(false))
            }.toString(),
        )
      },
    )
  }

  val voiceWakeIsListening: StateFlow<Boolean>
    get() = voiceWake.isListening

  val voiceWakeStatusText: StateFlow<String>
    get() = voiceWake.statusText

  val voiceWakeMicPowerDb: StateFlow<Float>
    get() = voiceWake.micPowerDb

  val talkStatusText: StateFlow<String>
    get() = micCapture.statusText

  val talkIsListening: StateFlow<Boolean>
    get() = micCapture.isListening

  val talkIsSpeaking: StateFlow<Boolean>
    get() = micCapture.isSending

  val micEnabled: StateFlow<Boolean>
    get() = micCapture.micEnabled

  val micIsListening: StateFlow<Boolean>
    get() = micCapture.isListening

  val micStatusText: StateFlow<String>
    get() = micCapture.statusText

  val micLiveTranscript: StateFlow<String?>
    get() = micCapture.liveTranscript

  val micQueuedMessages: StateFlow<List<String>>
    get() = micCapture.queuedMessages

  val micConversation: StateFlow<List<com.solomonprime.android.voice.VoiceConversationEntry>>
    get() = micCapture.conversation

  val micInputLevel: StateFlow<Float>
    get() = micCapture.inputLevel

  val micIsSending: StateFlow<Boolean>
    get() = micCapture.isSending

  val onboardingCompleted: StateFlow<Boolean>
    get() = prefs.onboardingCompleted

  val isNodeConnected: StateFlow<Boolean>
    get() = _isConnected.asStateFlow()

  private val _canvasCurrentUrl = MutableStateFlow<String?>(null)
  val canvasCurrentUrl: StateFlow<String?> = _canvasCurrentUrl.asStateFlow()

  private val _canvasA2uiHydrated = MutableStateFlow(true)
  val canvasA2uiHydrated: StateFlow<Boolean> = _canvasA2uiHydrated.asStateFlow()

  private val _canvasRehydratePending = MutableStateFlow(false)
  val canvasRehydratePending: StateFlow<Boolean> = _canvasRehydratePending.asStateFlow()

  private val _canvasRehydrateErrorText = MutableStateFlow<String?>(null)
  val canvasRehydrateErrorText: StateFlow<String?> = _canvasRehydrateErrorText.asStateFlow()

  fun setMicEnabled(enabled: Boolean) {
    micCapture.setMicEnabled(enabled)
  }

  fun setGatewayPassword(password: String) {
    prefs.setGatewayPassword(password)
  }

  fun setOnboardingCompleted(completed: Boolean) {
    prefs.setOnboardingCompleted(completed)
  }

  fun requestCanvasRehydrate(source: String = "manual") {
    _canvasRehydratePending.value = false
    _canvasRehydrateErrorText.value = null
    if (source.isNotBlank()) {
      _canvasA2uiHydrated.value = true
    }
  }

  private val _devicePairingStatusText = MutableStateFlow("Not paired")
  val devicePairingStatusText: StateFlow<String> = _devicePairingStatusText.asStateFlow()

  private val _operatorConnectionStatusText = MutableStateFlow("Offline")
  val operatorConnectionStatusText: StateFlow<String> = _operatorConnectionStatusText.asStateFlow()

  private val _nodeConnectionStatusText = MutableStateFlow("Offline")
  val nodeConnectionStatusText: StateFlow<String> = _nodeConnectionStatusText.asStateFlow()

  private val _browserAuthStatusText = MutableStateFlow("Unknown")
  val browserAuthStatusText: StateFlow<String> = _browserAuthStatusText.asStateFlow()

  private val discovery = GatewayDiscovery(appContext, scope = scope)
  val gateways: StateFlow<List<GatewayEndpoint>> = discovery.gateways
  val discoveryStatusText: StateFlow<String> = discovery.statusText

  private val identityStore = DeviceIdentityStore(appContext)
  private var connectedEndpoint: GatewayEndpoint? = null

  private val cameraHandler: CameraHandler = CameraHandler(
    appContext = appContext,
    camera = camera,
    externalAudioCaptureActive = externalAudioCaptureActive,
    showCameraHud = ::showCameraHud,
    triggerCameraFlash = ::triggerCameraFlash,
    invokeErrorFromThrowable = { invokeErrorFromThrowable(it) },
  )

  private val deviceHandler: DeviceHandler = DeviceHandler(appContext = appContext)
  private val notificationsHandler: NotificationsHandler = NotificationsHandler(appContext = appContext)

  private val debugHandler: DebugHandler = DebugHandler(
    appContext = appContext,
    identityStore = identityStore,
  )

  private val appUpdateHandler: AppUpdateHandler = AppUpdateHandler(
    appContext = appContext,
    connectedEndpoint = { connectedEndpoint },
  )

  private val locationHandler: LocationHandler = LocationHandler(
    appContext = appContext,
    location = location,
    json = json,
    isForeground = { _isForeground.value },
    locationMode = { locationMode.value },
    locationPreciseEnabled = { locationPreciseEnabled.value },
  )

  private val screenHandler: ScreenHandler = ScreenHandler(
    screenRecorder = screenRecorder,
    setScreenRecordActive = { _screenRecordActive.value = it },
    invokeErrorFromThrowable = { invokeErrorFromThrowable(it) },
  )

  private val smsHandlerImpl: SmsHandler = SmsHandler(
    sms = sms,
  )

  private val a2uiHandler: A2UIHandler = A2UIHandler(
    canvas = canvas,
    json = json,
    getNodeCanvasHostUrl = { nodeSession.currentCanvasHostUrl() },
    getOperatorCanvasHostUrl = { operatorSession.currentCanvasHostUrl() },
  )

  private val connectionManager: ConnectionManager = ConnectionManager(
    prefs = prefs,
    cameraEnabled = { cameraEnabled.value },
    locationMode = { locationMode.value },
    voiceWakeMode = { voiceWakeMode.value },
    smsAvailable = { sms.canSendSms() },
    hasRecordAudioPermission = { hasRecordAudioPermission() },
    manualTls = { manualTls.value },
  )

  private val invokeDispatcher: InvokeDispatcher = InvokeDispatcher(
    canvas = canvas,
    cameraHandler = cameraHandler,
    locationHandler = locationHandler,
    deviceHandler = deviceHandler,
    notificationsHandler = notificationsHandler,
    screenHandler = screenHandler,
    smsHandler = smsHandlerImpl,
    aiHandler = ai,
    a2uiHandler = a2uiHandler,
    debugHandler = debugHandler,
    appUpdateHandler = appUpdateHandler,
    isForeground = { _isForeground.value },
    cameraEnabled = { cameraEnabled.value },
    locationEnabled = { locationMode.value != LocationMode.Off },
    smsAvailable = { sms.canSendSms() },
    debugBuild = { BuildConfig.DEBUG },
    refreshNodeCanvasCapability = { false },
    onCanvasA2uiPush = { _canvasA2uiHydrated.value = true },
    onCanvasA2uiReset = { _canvasA2uiHydrated.value = false },
  )

  private lateinit var gatewayEventHandler: GatewayEventHandler

  data class GatewayTrustPrompt(
    val endpoint: GatewayEndpoint,
    val fingerprintSha256: String,
  )

  private val _isConnected = MutableStateFlow(false)
  val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

  private val _statusText = MutableStateFlow("Offline")
  val statusText: StateFlow<String> = _statusText.asStateFlow()

  private val _pendingGatewayTrust = MutableStateFlow<GatewayTrustPrompt?>(null)
  val pendingGatewayTrust: StateFlow<GatewayTrustPrompt?> = _pendingGatewayTrust.asStateFlow()

  private val _mainSessionKey = MutableStateFlow("main")
  val mainSessionKey: StateFlow<String> = _mainSessionKey.asStateFlow()

  private val cameraHudSeq = AtomicLong(0)
  private val _cameraHud = MutableStateFlow<CameraHudState?>(null)
  val cameraHud: StateFlow<CameraHudState?> = _cameraHud.asStateFlow()

  private val _cameraFlashToken = MutableStateFlow(0L)
  val cameraFlashToken: StateFlow<Long> = _cameraFlashToken.asStateFlow()

  private val _screenRecordActive = MutableStateFlow(false)
  val screenRecordActive: StateFlow<Boolean> = _screenRecordActive.asStateFlow()

  private val _serverName = MutableStateFlow<String?>(null)
  val serverName: StateFlow<String?> = _serverName.asStateFlow()

  private val _remoteAddress = MutableStateFlow<String?>(null)
  val remoteAddress: StateFlow<String?> = _remoteAddress.asStateFlow()

  private val _seamColorArgb = MutableStateFlow(DEFAULT_SEAM_COLOR_ARGB)
  val seamColorArgb: StateFlow<Long> = _seamColorArgb.asStateFlow()

  private val _isForeground = MutableStateFlow(true)
  val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()

  private var lastAutoA2uiUrl: String? = null
  private var httpControllerConnected = false
  private var httpControllerStatusText: String = "Offline"
  private var operatorConnected = false
  private var nodeConnected = false
  private var operatorStatusText: String = "Offline"
  private var nodeStatusText: String = "Offline"

  private val _controllerProbeStatus = MutableStateFlow("NOT VERIFIED")
  val controllerProbeStatus: StateFlow<String> = _controllerProbeStatus.asStateFlow()

  private val _controllerProbeOk = MutableStateFlow(false)
  val controllerProbeOk: StateFlow<Boolean> = _controllerProbeOk.asStateFlow()

  private val _controllerProbing = MutableStateFlow(false)
  val controllerProbing: StateFlow<Boolean> = _controllerProbing.asStateFlow()

  private val controllerHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .connectTimeout(6, TimeUnit.SECONDS)
      .readTimeout(6, TimeUnit.SECONDS)
      .build()
  }

  private val operatorSession =
    GatewaySession(
      scope = scope,
      identityStore = identityStore,
      deviceAuthStore = deviceAuthStore,
      onConnected = { name, remote, mainSessionKey ->
        operatorConnected = true
        operatorStatusText = "Connected"
        _serverName.value = name
        _remoteAddress.value = remote
        _seamColorArgb.value = DEFAULT_SEAM_COLOR_ARGB
        applyMainSessionKey(mainSessionKey)
        updateStatus()
        scope.launch { refreshBrandingFromGateway() }
        scope.launch { gatewayEventHandler.refreshWakeWordsFromGateway() }
      },
      onDisconnected = { message ->
        operatorConnected = false
        if (httpControllerConnected) {
          updateStatus()
          return@GatewaySession
        }
        operatorStatusText = message
        _serverName.value = null
        _remoteAddress.value = null
        _seamColorArgb.value = DEFAULT_SEAM_COLOR_ARGB
        if (!isCanonicalMainSessionKey(_mainSessionKey.value)) {
          _mainSessionKey.value = "main"
        }
        micCapture.onGatewayConnectionChanged(false)
        chat.onDisconnected(message)
        updateStatus()
      },
      onEvent = { event, payloadJson ->
        handleGatewayEvent(event, payloadJson)
      },
    )

  private val nodeSession =
    GatewaySession(
      scope = scope,
      identityStore = identityStore,
      deviceAuthStore = deviceAuthStore,
      onConnected = { _, _, _ ->
        nodeConnected = true
        nodeStatusText = "Connected"
        updateStatus()
        maybeNavigateToA2uiOnConnect()
      },
      onDisconnected = { message ->
        nodeConnected = false
        if (httpControllerConnected) {
          updateStatus()
          return@GatewaySession
        }
        nodeStatusText = message
        updateStatus()
        showLocalCanvasOnDisconnect()
      },
      onEvent = { _, _ -> },
      onInvoke = { req ->
        invokeDispatcher.handleInvoke(req.command, req.paramsJson)
      },
      onTlsFingerprint = { stableId, fingerprint ->
        prefs.saveGatewayTlsFingerprint(stableId, fingerprint)
      },
    )

  private val chat: ChatController =
    ChatController(
      scope = scope,
      session = operatorSession,
      json = json,
      supportsChatSubscribe = false,
      httpControllerBaseUrlProvider = { if (httpControllerConnected) _remoteAddress.value else null },
      httpBearerTokenProvider = { prefs.loadGatewayToken() },
    )

  private val micCapture: MicCaptureManager by lazy {
    MicCaptureManager(
      context = appContext,
      scope = scope,
      sendToGateway = { message ->
        val idempotencyKey = java.util.UUID.randomUUID().toString()
        val params =
          buildJsonObject {
            put("sessionKey", JsonPrimitive(resolveMainSessionKey()))
            put("message", JsonPrimitive(message))
            put("thinking", JsonPrimitive(chatThinkingLevel.value))
            put("timeoutMs", JsonPrimitive(30_000))
            put("idempotencyKey", JsonPrimitive(idempotencyKey))
          }
        val response = operatorSession.request("chat.send", params.toString())
        parseChatSendRunId(response) ?: idempotencyKey
      },
      sendViaHttpController = { message ->
        if (httpControllerConnected) chat.sendDirectHttpVoiceTurn(message) else null
      },
    )
  }

  private fun applyMainSessionKey(candidate: String?) {
    val trimmed = normalizeMainKey(candidate) ?: return
    if (isCanonicalMainSessionKey(_mainSessionKey.value)) return
    if (_mainSessionKey.value == trimmed) return
    _mainSessionKey.value = trimmed
    // micCapture does not need the main session key set directly
    chat.applyMainSessionKey(trimmed)
  }

  private fun updateStatus() {
    _isConnected.value = httpControllerConnected || operatorConnected
    _statusText.value =
      when {
        httpControllerConnected -> httpControllerStatusText
        operatorConnected -> "Connected"
        !operatorConnected && nodeConnected -> "Connected (operator offline)"
        operatorStatusText.isNotBlank() && operatorStatusText != "Offline" -> operatorStatusText
        else -> nodeStatusText
      }
    refreshConnectionFacetStatus()
  }

  private fun resolveMainSessionKey(): String {
    val trimmed = _mainSessionKey.value.trim()
    return if (trimmed.isEmpty()) "main" else trimmed
  }

  private fun resolveRouteThinking(defaultValue: String): String {
    // Routing mode is currently UI-only; keep chat behavior on the existing default policy.
    return defaultValue
  }

  private fun isLikelyPairingOrAuthIssue(message: String): Boolean {
    val lower = message.lowercase()
    return lower.contains("pair") || lower.contains("auth") || lower.contains("approval")
  }

  private fun refreshConnectionFacetStatus() {
    _operatorConnectionStatusText.value =
      when {
        httpControllerConnected -> httpControllerStatusText
        operatorConnected -> "Connected"
        else -> operatorStatusText
      }
    _nodeConnectionStatusText.value =
      when {
        httpControllerConnected -> "HTTPS Controller Linked"
        nodeConnected -> "Connected"
        else -> nodeStatusText
      }

    val identity = identityStore.loadOrCreate()
    val opToken = deviceAuthStore.loadToken(identity.deviceId, "operator")
    val nodeToken = deviceAuthStore.loadToken(identity.deviceId, "node")
    val paired = !opToken.isNullOrBlank() || !nodeToken.isNullOrBlank()
    _devicePairingStatusText.value = if (paired || httpControllerConnected) "Paired" else "Not paired"

    _browserAuthStatusText.value =
      when {
        httpControllerConnected || operatorConnected -> "Authorized"
        isLikelyPairingOrAuthIssue(operatorStatusText) -> "Session pairing needed"
        else -> "Waiting"
      }
  }

  private fun maybeNavigateToA2uiOnConnect() {
    val a2uiUrl = a2uiHandler.resolveA2uiHostUrl() ?: return
    val current = canvas.currentUrl()?.trim().orEmpty()
    if (current.isEmpty() || current == lastAutoA2uiUrl) {
      lastAutoA2uiUrl = a2uiUrl
      canvas.navigate(a2uiUrl)
    }
  }

  private fun showLocalCanvasOnDisconnect() {
    lastAutoA2uiUrl = null
    canvas.navigate("")
  }

  val instanceId: StateFlow<String> = prefs.instanceId
  val displayName: StateFlow<String> = prefs.displayName
  val cameraEnabled: StateFlow<Boolean> = prefs.cameraEnabled
  val locationMode: StateFlow<LocationMode> = prefs.locationMode
  val locationPreciseEnabled: StateFlow<Boolean> = prefs.locationPreciseEnabled
  val preventSleep: StateFlow<Boolean> = prefs.preventSleep
  val wakeWords: StateFlow<List<String>> = prefs.wakeWords
  val voiceWakeMode: StateFlow<VoiceWakeMode> = prefs.voiceWakeMode
  val talkEnabled: StateFlow<Boolean> = prefs.talkEnabled
  val talkVoiceOutputEnabled: StateFlow<Boolean> = prefs.talkVoiceOutputEnabled
  val modelRouteMode: StateFlow<ModelRouteMode> = prefs.modelRouteMode
  val manualEnabled: StateFlow<Boolean> = prefs.manualEnabled
  val manualHost: StateFlow<String> = prefs.manualHost
  val manualPort: StateFlow<Int> = prefs.manualPort
  val manualTls: StateFlow<Boolean> = prefs.manualTls
  val gatewayToken: StateFlow<String> = prefs.gatewayToken
  fun setGatewayToken(value: String) = prefs.setGatewayToken(value)
  val lastDiscoveredStableId: StateFlow<String> = prefs.lastDiscoveredStableId
  val canvasDebugStatusEnabled: StateFlow<Boolean> = prefs.canvasDebugStatusEnabled

  private var didAutoConnect = false

  val chatSessionKey: StateFlow<String> = chat.sessionKey
  val chatSessionId: StateFlow<String?> = chat.sessionId
  val chatMessages: StateFlow<List<ChatMessage>> = chat.messages
  val chatError: StateFlow<String?> = chat.errorText
  val chatHealthOk: StateFlow<Boolean> = chat.healthOk
  val chatThinkingLevel: StateFlow<String> = chat.thinkingLevel
  val chatStreamingAssistantText: StateFlow<String?> = chat.streamingAssistantText
  val chatPendingToolCalls: StateFlow<List<ChatPendingToolCall>> = chat.pendingToolCalls
  val chatSessions: StateFlow<List<ChatSessionEntry>> = chat.sessions
  val pendingRunCount: StateFlow<Int> = chat.pendingRunCount

  init {
    gatewayEventHandler = GatewayEventHandler(
      scope = scope,
      prefs = prefs,
      json = json,
      operatorSession = operatorSession,
      isConnected = { _isConnected.value },
    )
    refreshConnectionFacetStatus()

    scope.launch {
      combine(
        voiceWakeMode,
        isForeground,
        externalAudioCaptureActive,
        wakeWords,
      ) { mode, foreground, externalAudio, words ->
        Quad(mode, foreground, externalAudio, words)
      }.distinctUntilChanged()
        .collect { (mode, foreground, externalAudio, words) ->
          voiceWake.setTriggerWords(words)

          val shouldListen =
            when (mode) {
              VoiceWakeMode.Off -> false
              VoiceWakeMode.Foreground -> foreground
              VoiceWakeMode.Always -> true
            } && !externalAudio

          if (!shouldListen) {
            voiceWake.stop(statusText = if (mode == VoiceWakeMode.Off) "Off" else "Paused")
            return@collect
          }

          if (!hasRecordAudioPermission()) {
            voiceWake.stop(statusText = "Microphone permission required")
            return@collect
          }

          voiceWake.start()
        }
    }

    scope.launch {
      talkEnabled.collect { enabled ->
        micCapture.setMicEnabled(enabled)
        externalAudioCaptureActive.value = enabled
      }
    }

    scope.launch(Dispatchers.IO) {
      // Auto-load locally staged runtime controller endpoint (strictly outside Git) and verify HTTPS health
      val cfgFile = File(appContext.getExternalFilesDir(null), "controller-endpoint.json")
      if (cfgFile.isFile) {
        try {
          val obj = JSONObject(cfgFile.readText())
          val stagedHost = obj.optString("host", "").trim()
          val stagedPort = obj.optInt("port", 443)
          val stagedTls = obj.optBoolean("tls", true)
          if (stagedHost.isNotBlank() && stagedPort in 1..65535) {
            prefs.setManualEnabled(true)
            prefs.setManualHost(stagedHost)
            prefs.setManualPort(stagedPort)
            prefs.setManualTls(stagedTls)
            didAutoConnect = true
            probeAndConnectHttpController(stagedHost, stagedPort, stagedTls)
          }
        } catch (_: Throwable) {
        }
      }
    }

    scope.launch(Dispatchers.Default) {
      gateways.collect { list ->
        if (list.isNotEmpty()) {
          // Security: don't let an unauthenticated discovery feed continuously steer autoconnect.
          // UX parity with iOS: only set once when unset.
          if (lastDiscoveredStableId.value.trim().isEmpty()) {
            prefs.setLastDiscoveredStableId(list.first().stableId)
          }
        }

        if (didAutoConnect) return@collect
        if (_isConnected.value || httpControllerConnected) return@collect

        if (manualEnabled.value) {
          val host = manualHost.value.trim()
          val port = manualPort.value
          if (host.isNotEmpty() && port in 1..65535) {
            if (RemoteEndpointValidator.isLikelyHttpRestController(host, port, manualTls.value)) {
              didAutoConnect = true
              probeAndConnectHttpController(host, port, manualTls.value)
              return@collect
            }
            // Security: autoconnect only to previously trusted gateways (stored TLS pin).
            if (!manualTls.value) return@collect
            val stableId = GatewayEndpoint.manual(host = host, port = port).stableId
            val storedFingerprint = prefs.loadGatewayTlsFingerprint(stableId)?.trim().orEmpty()
            if (storedFingerprint.isEmpty()) return@collect

            didAutoConnect = true
            connect(GatewayEndpoint.manual(host = host, port = port))
          }
          return@collect
        }

        val targetStableId = lastDiscoveredStableId.value.trim()
        if (targetStableId.isEmpty()) return@collect
        val target = list.firstOrNull { it.stableId == targetStableId } ?: return@collect

        // Security: autoconnect only to previously trusted gateways (stored TLS pin).
        val storedFingerprint = prefs.loadGatewayTlsFingerprint(target.stableId)?.trim().orEmpty()
        if (storedFingerprint.isEmpty()) return@collect

        didAutoConnect = true
        connect(target)
      }
    }

    scope.launch {
      combine(
        canvasDebugStatusEnabled,
        statusText,
        serverName,
        remoteAddress,
      ) { debugEnabled, status, server, remote ->
        Quad(debugEnabled, status, server, remote)
      }.distinctUntilChanged()
        .collect { (debugEnabled, status, server, remote) ->
          canvas.setDebugStatusEnabled(debugEnabled)
          if (!debugEnabled) return@collect
          canvas.setDebugStatus(status, server ?: remote)
        }
    }
  }

  fun setForeground(value: Boolean) {
    _isForeground.value = value
  }

  fun setDisplayName(value: String) {
    prefs.setDisplayName(value)
  }

  fun setCameraEnabled(value: Boolean) {
    prefs.setCameraEnabled(value)
  }

  fun setLocationMode(mode: LocationMode) {
    prefs.setLocationMode(mode)
  }

  fun setLocationPreciseEnabled(value: Boolean) {
    prefs.setLocationPreciseEnabled(value)
  }

  fun setPreventSleep(value: Boolean) {
    prefs.setPreventSleep(value)
  }

  fun setManualEnabled(value: Boolean) {
    prefs.setManualEnabled(value)
  }

  fun setManualHost(value: String) {
    prefs.setManualHost(value)
  }

  fun setManualPort(value: Int) {
    prefs.setManualPort(value)
  }

  fun setManualTls(value: Boolean) {
    prefs.setManualTls(value)
  }

  fun setCanvasDebugStatusEnabled(value: Boolean) {
    prefs.setCanvasDebugStatusEnabled(value)
  }

  fun setWakeWords(words: List<String>) {
    prefs.setWakeWords(words)
    gatewayEventHandler.scheduleWakeWordsSyncIfNeeded()
  }

  fun resetWakeWordsDefaults() {
    setWakeWords(SecurePrefs.defaultWakeWords)
  }

  fun setVoiceWakeMode(mode: VoiceWakeMode) {
    prefs.setVoiceWakeMode(mode)
  }

  fun setTalkEnabled(value: Boolean) {
    prefs.setTalkEnabled(value)
  }

  fun setTalkVoiceOutputEnabled(value: Boolean) {
    prefs.setTalkVoiceOutputEnabled(value)
  }

  fun setModelRouteMode(mode: ModelRouteMode) {
    prefs.setModelRouteMode(mode)
    scope.launch {
      runCatching {
        operatorSession.sendNodeEvent(
          event = "model.route.changed",
          payloadJson = buildJsonObject { put("mode", JsonPrimitive(mode.rawValue)) }.toString(),
        )
      }
    }
  }

  fun refreshGatewayConnection() {
    val endpoint = connectedEndpoint ?: return
    val token = prefs.loadGatewayToken()
    val password = prefs.loadGatewayPassword()
    val tls = connectionManager.resolveTlsParams(endpoint)
    operatorSession.connect(endpoint, token, password, connectionManager.buildOperatorConnectOptions(), tls)
    nodeSession.connect(endpoint, token, password, connectionManager.buildNodeConnectOptions(), tls)
    operatorSession.reconnect()
    nodeSession.reconnect()
  }

  fun connect(endpoint: GatewayEndpoint) {
    if (manualEnabled.value && !endpoint.stableId.startsWith("manual|")) {
      _statusText.value = "Manual gateway mode active"
      return
    }

    val tls = connectionManager.resolveTlsParams(endpoint)
    if (tls?.required == true && tls.expectedFingerprint.isNullOrBlank()) {
      // First-time TLS: capture fingerprint, ask user to verify out-of-band, then store and connect.
      _statusText.value = "Verify gateway TLS fingerprint…"
      scope.launch {
        val fp = probeGatewayTlsFingerprint(endpoint.host, endpoint.port) ?: run {
          _statusText.value = "Failed: can't read TLS fingerprint"
          return@launch
        }
        _pendingGatewayTrust.value = GatewayTrustPrompt(endpoint = endpoint, fingerprintSha256 = fp)
      }
      return
    }

    connectedEndpoint = endpoint
    operatorStatusText = "Connecting…"
    nodeStatusText = "Connecting…"
    updateStatus()
    val token = prefs.loadGatewayToken()
    val password = prefs.loadGatewayPassword()
    operatorSession.connect(endpoint, token, password, connectionManager.buildOperatorConnectOptions(), tls)
    nodeSession.connect(endpoint, token, password, connectionManager.buildNodeConnectOptions(), tls)
  }

  fun acceptGatewayTrustPrompt() {
    val prompt = _pendingGatewayTrust.value ?: return
    _pendingGatewayTrust.value = null
    prefs.saveGatewayTlsFingerprint(prompt.endpoint.stableId, prompt.fingerprintSha256)
    connect(prompt.endpoint)
  }

  fun declineGatewayTrustPrompt() {
    _pendingGatewayTrust.value = null
    _statusText.value = "Offline"
  }

  private fun hasRecordAudioPermission(): Boolean {
    return (
      ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
      )
  }

  fun probeAndConnectHttpController(host: String, port: Int, tls: Boolean) {
    val cleanHost = host.trim()
    val baseUrl = RemoteEndpointValidator.buildControllerBaseUrl(cleanHost, port, tls)
    val check = RemoteEndpointValidator.validate(baseUrl, allowLoopbackCleartext = BuildConfig.ALLOW_LOOPBACK_CLEARTEXT)
    if (!check.valid || check.normalizedUrl.isNullOrBlank()) {
      httpControllerConnected = false
      _controllerProbeOk.value = false
      _controllerProbing.value = false
      val err = "BLOCKED: ${check.errorReason}"
      _controllerProbeStatus.value = err
      httpControllerStatusText = err
      operatorStatusText = err
      updateStatus()
      return
    }

    // Stop any legacy WebSocket / upgrade loop so FastAPI REST controllers never return 403
    connectedEndpoint = null
    _pendingGatewayTrust.value = null
    operatorSession.disconnect()
    nodeSession.disconnect()

    _controllerProbing.value = true
    _controllerProbeStatus.value = "PROBING ${check.transportKind.uppercase()}..."
    if (!httpControllerConnected) {
      operatorStatusText = "Connecting…"
      updateStatus()
    }

    scope.launch(Dispatchers.IO) {
      val result =
        try {
          val req = Request.Builder().url("${check.normalizedUrl}/health").get().build()
          controllerHttpClient.newCall(req).execute().use { resp ->
            val body = resp.body.string()
            if (!resp.isSuccessful) {
              Triple(false, "HTTP ${resp.code} (${resp.message})", "")
            } else {
              val obj = JSONObject(body)
              val status = obj.optString("status", "unknown")
              val role = obj.optString("role", "controller")
              val release = obj.optString("release", "")
              val msg = "ONLINE // HTTP 200 | role=$role | $release"
              Triple(status == "ok", msg, release.ifBlank { role })
            }
          }
        } catch (t: Throwable) {
          Triple(false, "UNREACHABLE: ${t.javaClass.simpleName}", "")
        }

      _controllerProbing.value = false
      _controllerProbeOk.value = result.first
      _controllerProbeStatus.value = result.second
      if (result.first) {
        httpControllerConnected = true
        httpControllerStatusText = "Controller Online"
        operatorStatusText = "Controller Online"
        nodeStatusText = "HTTPS Controller Linked"
        _serverName.value = result.third.ifBlank { "controller" }
        _remoteAddress.value = check.normalizedUrl
        chat.onHttpControllerHealthChanged(true)
        micCapture.onGatewayConnectionChanged(true)
      } else {
        httpControllerConnected = false
        httpControllerStatusText = result.second
        operatorStatusText = result.second
        chat.onHttpControllerHealthChanged(false)
        micCapture.onGatewayConnectionChanged(operatorConnected)
      }
      updateStatus()
    }
  }

  fun connectManual() {
    val host = manualHost.value.trim()
    val port = manualPort.value
    if (host.isEmpty() || port <= 0 || port > 65535) {
      _statusText.value = "Failed: invalid manual host/port"
      return
    }
    if (RemoteEndpointValidator.isLikelyHttpRestController(host, port, manualTls.value)) {
      probeAndConnectHttpController(host, port, manualTls.value)
      return
    }
    httpControllerConnected = false
    connect(GatewayEndpoint.manual(host = host, port = port))
  }

  fun disconnect() {
    httpControllerConnected = false
    httpControllerStatusText = "Offline"
    operatorConnected = false
    nodeConnected = false
    operatorStatusText = "Offline"
    nodeStatusText = "Offline"
    _controllerProbeOk.value = false
    _controllerProbing.value = false
    _controllerProbeStatus.value = "DISCONNECTED"
    _serverName.value = null
    _remoteAddress.value = null
    connectedEndpoint = null
    _pendingGatewayTrust.value = null
    chat.onHttpControllerHealthChanged(false)
    micCapture.onGatewayConnectionChanged(false)
    operatorSession.disconnect()
    nodeSession.disconnect()
    updateStatus()
  }

  fun handleCanvasA2UIActionFromWebView(payloadJson: String) {
    scope.launch {
      val trimmed = payloadJson.trim()
      if (trimmed.isEmpty()) return@launch

      val root =
        try {
          json.parseToJsonElement(trimmed).asObjectOrNull() ?: return@launch
        } catch (_: Throwable) {
          return@launch
        }

      val userActionObj = (root["userAction"] as? JsonObject) ?: root
      val actionId = (userActionObj["id"] as? JsonPrimitive)?.content?.trim().orEmpty().ifEmpty {
        java.util.UUID.randomUUID().toString()
      }
      val name = SolomonPrimeCanvasA2UIAction.extractActionName(userActionObj) ?: return@launch

      val surfaceId =
        (userActionObj["surfaceId"] as? JsonPrimitive)?.content?.trim().orEmpty().ifEmpty { "main" }
      val sourceComponentId =
        (userActionObj["sourceComponentId"] as? JsonPrimitive)?.content?.trim().orEmpty().ifEmpty { "-" }
      val contextJson = (userActionObj["context"] as? JsonObject)?.toString()

      val sessionKey = resolveMainSessionKey()
      val message =
        SolomonPrimeCanvasA2UIAction.formatAgentMessage(
          actionName = name,
          sessionKey = sessionKey,
          surfaceId = surfaceId,
          sourceComponentId = sourceComponentId,
          host = displayName.value,
          instanceId = instanceId.value.lowercase(),
          contextJson = contextJson,
        )

      val connected = nodeConnected
      var error: String? = null
      if (connected) {
        try {
          nodeSession.sendNodeEvent(
            event = "agent.request",
            payloadJson =
              buildJsonObject {
                put("message", JsonPrimitive(message))
                put("sessionKey", JsonPrimitive(sessionKey))
                put("thinking", JsonPrimitive("low"))
                put("deliver", JsonPrimitive(false))
                put("key", JsonPrimitive(actionId))
              }.toString(),
          )
        } catch (e: Throwable) {
          error = e.message ?: "send failed"
        }
      } else {
        error = "gateway not connected"
      }

      try {
        canvas.eval(
          SolomonPrimeCanvasA2UIAction.jsDispatchA2UIActionStatus(
            actionId = actionId,
            ok = connected && error == null,
            error = error,
          ),
        )
      } catch (_: Throwable) {
        // ignore
      }
    }
  }

  fun loadChat(sessionKey: String) {
    val key = sessionKey.trim().ifEmpty { resolveMainSessionKey() }
    chat.load(key)
  }

  fun refreshChat() {
    chat.refresh()
  }

  fun refreshChatSessions(limit: Int? = null) {
    chat.refreshSessions(limit = limit)
  }

  fun setChatThinkingLevel(level: String) {
    chat.setThinkingLevel(level)
  }

  fun switchChatSession(sessionKey: String) {
    chat.switchSession(sessionKey)
  }

  fun abortChat() {
    chat.abort()
  }

  fun sendChat(message: String, thinking: String, attachments: List<OutgoingAttachment>) {
    chat.sendMessage(message = message, thinkingLevel = thinking, attachments = attachments)
  }

  private fun handleGatewayEvent(event: String, payloadJson: String?) {
    if (event == "voicewake.changed") {
      gatewayEventHandler.handleVoiceWakeChangedEvent(payloadJson)
      return
    }

    micCapture.handleGatewayEvent(event, payloadJson)
    chat.handleGatewayEvent(event, payloadJson)
  }

  private suspend fun refreshBrandingFromGateway() {
    if (!_isConnected.value) return
    try {
      val res = operatorSession.request("config.get", "{}")
      val root = json.parseToJsonElement(res).asObjectOrNull()
      val config = root?.get("config").asObjectOrNull()
      val ui = config?.get("ui").asObjectOrNull()
      val raw = ui?.get("seamColor").asStringOrNull()?.trim()
      val sessionCfg = config?.get("session").asObjectOrNull()
      val mainKey = normalizeMainKey(sessionCfg?.get("mainKey").asStringOrNull())
      applyMainSessionKey(mainKey)

      val parsed = parseHexColorArgb(raw)
      _seamColorArgb.value = parsed ?: DEFAULT_SEAM_COLOR_ARGB
    } catch (_: Throwable) {
      // ignore
    }
  }

  private fun triggerCameraFlash() {
    // Token is used as a pulse trigger; value doesn't matter as long as it changes.
    _cameraFlashToken.value = SystemClock.elapsedRealtimeNanos()
  }

  private fun showCameraHud(message: String, kind: CameraHudKind, autoHideMs: Long? = null) {
    val token = cameraHudSeq.incrementAndGet()
    _cameraHud.value = CameraHudState(token = token, kind = kind, message = message)

    if (autoHideMs != null && autoHideMs > 0) {
      scope.launch {
        delay(autoHideMs)
        if (_cameraHud.value?.token == token) _cameraHud.value = null
      }
    }
  }
  
  private fun parseChatSendRunId(payloadJson: String): String? {
    if (payloadJson.isBlank()) return null
    return try {
      val root = json.parseToJsonElement(payloadJson).asObjectOrNull()
      root?.get("runId").asStringOrNull()
    } catch (_: Throwable) {
      null
    }
  }

}

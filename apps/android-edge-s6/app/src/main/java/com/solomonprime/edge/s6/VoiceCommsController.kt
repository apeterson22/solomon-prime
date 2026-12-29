package com.solomonprime.edge.s6

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * Two-way voice communications controller for SolomonPrime Android Edge Nodes:
 * - Push-to-Talk Speech-to-Text via Android SpeechRecognizer (with partial transcripts)
 * - Authenticated chat turn dispatch to parameterized chat_endpoint (/v1/chat/completions)
 * - Spoken reply playback via Android TextToSpeech tuned to a calm, deep cadence
 * - Immediate barge-in cancellation (stops TTS playback, cancels active HTTP call, resets state)
 */
class VoiceCommsController(
    private val context: Context,
    private val onStateChanged: (VoiceState, String) -> Unit,
    private val onTranscriptUpdate: (userText: String, replyText: String) -> Unit,
) {
    enum class VoiceState {
        IDLE,
        LISTENING,
        THINKING,
        SPEAKING,
        BARGE_IN,
        ERROR,
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady: Boolean = false
    @Volatile var ttsMuted: Boolean = false
    @Volatile var state: VoiceState = VoiceState.IDLE
        private set

    private var activeCall: Call? = null
    private var activeJob: Job? = null
    private var lastUserText: String = ""
    private var lastReplyText: String = ""

    fun initialize() {
        tts = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val res = tts?.setLanguage(Locale.US)
                tts?.setPitch(0.88f)
                tts?.setSpeechRate(1.02f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        setState(VoiceState.SPEAKING, "Speaking reply")
                    }

                    override fun onDone(utteranceId: String?) {
                        setState(VoiceState.IDLE, "Ready")
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        setState(VoiceState.IDLE, "TTS finished")
                    }
                })
                ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
            }
        }
    }

    fun isSpeechRecognitionAvailable(): Boolean =
        SpeechRecognizer.isRecognitionAvailable(context)

    fun startPushToTalk(
        cfg: EdgeEnrollmentConfig,
        sensorSummary: String,
        beforeMicOpen: (() -> Unit)? = null,
    ) {
        mainHandler.post {
            // Barge-in if currently speaking or waiting
            if (state == VoiceState.SPEAKING || state == VoiceState.THINKING) {
                bargeIn()
            }
            if (!isSpeechRecognitionAvailable()) {
                setState(VoiceState.ERROR, "Speech service unavailable — use text box below")
                return@post
            }
            beforeMicOpen?.invoke()
            playChime(ToneGenerator.TONE_PROP_BEEP)
            ensureRecognizer(cfg, sensorSummary)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.US.toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            }
            try {
                setState(VoiceState.LISTENING, "Listening...")
                speechRecognizer?.startListening(intent)
            } catch (e: Exception) {
                setState(VoiceState.ERROR, "Mic start failed: ${e.javaClass.simpleName}")
            }
        }
    }

    fun stopListening() {
        mainHandler.post {
            try {
                speechRecognizer?.stopListening()
            } catch (_: Exception) {
            }
        }
    }

    /** Immediate operator barge-in: stops TTS, cancels in-flight speech/HTTP request, resets state. */
    fun bargeIn() {
        activeCall?.cancel()
        activeCall = null
        activeJob?.cancel()
        activeJob = null
        mainHandler.post {
            try {
                speechRecognizer?.cancel()
            } catch (_: Exception) {
            }
            try {
                tts?.stop()
            } catch (_: Exception) {
            }
            setState(VoiceState.BARGE_IN, "Interrupted by operator")
            mainHandler.postDelayed({
                if (state == VoiceState.BARGE_IN) {
                    setState(VoiceState.IDLE, "Ready")
                }
            }, 600L)
        }
    }

    fun sendUtterance(
        utterance: String,
        cfg: EdgeEnrollmentConfig,
        sensorSummary: String,
    ) {
        val clean = utterance.trim()
        if (clean.isEmpty()) return
        lastUserText = clean
        emitTranscript(clean, "Routing to SolomonPrime...")
        setState(VoiceState.THINKING, "Awaiting SolomonPrime...")

        activeJob?.cancel()
        activeJob = scope.launch {
            val endpoint = cfg.chatEndpoint
            if (endpoint.isBlank()) {
                val msg = "No chat_endpoint configured in local enrollment.json."
                withContext(Dispatchers.Main) {
                    lastReplyText = msg
                    emitTranscript(clean, msg)
                    setState(VoiceState.ERROR, "Endpoint unconfigured")
                    speakReply(msg)
                }
                return@launch
            }
            val allowLoopback = EdgeTlsTransport.isLoopbackUrl(endpoint)
            if (!endpoint.startsWith("https://") && !allowLoopback) {
                val msg = "Blocked non-HTTPS remote chat endpoint."
                withContext(Dispatchers.Main) {
                    lastReplyText = msg
                    emitTranscript(clean, msg)
                    setState(VoiceState.ERROR, msg)
                }
                return@launch
            }

            try {
                val client = EdgeTlsTransport.buildClient(
                    caPemFile = cfg.caCertFile,
                    allowLoopbackCleartext = allowLoopback,
                    readTimeoutSec = 45L,
                )
                val systemPrompt = buildString {
                    append("You are SolomonPrime speaking over a mobile edge node voice channel. ")
                    append("Reply concisely in 1-3 clear spoken sentences with no markdown formatting. ")
                    if (sensorSummary.isNotBlank()) {
                        append("Edge node telemetry: ")
                        append(sensorSummary)
                    }
                }
                val messages = JSONArray()
                    .put(JSONObject().put("role", "system").put("content", systemPrompt))
                    .put(JSONObject().put("role", "user").put("content", clean))
                val bodyJson = JSONObject()
                    .put("model", cfg.chatModel)
                    .put("messages", messages)
                    .put("stream", false)

                val turnId = "edge-voice-${UUID.randomUUID().toString().substring(0, 12)}"
                val reqBuilder = Request.Builder()
                    .url(endpoint)
                    .post(bodyJson.toString().toRequestBody(jsonMedia))
                    .header("X-Solomon-Turn-Id", turnId)
                    .header("X-Solomon-Device-Id", cfg.deviceId)
                    .header("X-Solomon-Cert-SHA256", cfg.certFingerprintSha256)
                if (cfg.apiToken.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${cfg.apiToken}")
                }

                val call = client.newCall(reqBuilder.build())
                activeCall = call
                call.execute().use { resp ->
                    val rawBody = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val errMsg = "Controller returned HTTP ${resp.code}."
                        withContext(Dispatchers.Main) {
                            lastReplyText = errMsg
                            emitTranscript(clean, errMsg)
                            setState(VoiceState.ERROR, errMsg)
                        }
                        return@launch
                    }
                    val reply = extractAssistantReply(rawBody)
                    withContext(Dispatchers.Main) {
                        lastReplyText = reply
                        emitTranscript(clean, reply)
                        playChime(ToneGenerator.TONE_PROP_ACK)
                        speakReply(reply)
                    }
                }
            } catch (e: Exception) {
                if (state == VoiceState.BARGE_IN) return@launch
                val errMsg = "Voice link error: ${e.javaClass.simpleName}"
                withContext(Dispatchers.Main) {
                    lastReplyText = errMsg
                    emitTranscript(clean, errMsg)
                    setState(VoiceState.ERROR, errMsg)
                }
            } finally {
                activeCall = null
            }
        }
    }

    fun speakReply(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || ttsMuted) {
            setState(VoiceState.IDLE, if (ttsMuted) "Reply ready (TTS muted)" else "Ready")
            return
        }
        if (!ttsReady || tts == null) {
            setState(VoiceState.IDLE, "Reply ready (TTS unavailable)")
            return
        }
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
        }
        tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, params, "sp-utt-${System.currentTimeMillis()}")
    }

    private fun ensureRecognizer(cfg: EdgeEnrollmentConfig, sensorSummary: String) {
        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context)
        }
        speechRecognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                setState(VoiceState.LISTENING, "Speak now...")
            }

            override fun onBeginningOfSpeech() {
                setState(VoiceState.LISTENING, "Capturing voice...")
            }

            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() {
                setState(VoiceState.THINKING, "Transcribing...")
            }

            override fun onError(error: Int) {
                val label = when (error) {
                    SpeechRecognizer.ERROR_AUDIO -> "Audio capture error"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Grant RECORD_AUDIO permission"
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech network error"
                    SpeechRecognizer.ERROR_NO_MATCH -> "No speech detected"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Listening timed out"
                    else -> "STT error ($error)"
                }
                setState(VoiceState.ERROR, label)
            }

            override fun onResults(results: Bundle?) {
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val spoken = matches?.firstOrNull()?.trim().orEmpty()
                if (spoken.isEmpty()) {
                    setState(VoiceState.IDLE, "No speech captured")
                } else {
                    sendUtterance(spoken, cfg, sensorSummary)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (partial.isNotEmpty()) {
                    emitTranscript(partial, lastReplyText)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
    }

    private fun extractAssistantReply(rawBody: String): String {
        return try {
            val obj = JSONObject(rawBody)
            val choices = obj.optJSONArray("choices")
            if (choices != null && choices.length() > 0) {
                val msg = choices.optJSONObject(0)?.optJSONObject("message")
                val content = msg?.optString("content", "")?.trim().orEmpty()
                if (content.isNotEmpty()) return content
            }
            obj.optString("reply", "")
                .ifBlank { obj.optString("response", "") }
                .ifBlank { obj.optString("content", "") }
                .ifBlank { "SolomonPrime acknowledged your request." }
        } catch (_: Exception) {
            rawBody.trim().take(280).ifBlank { "Empty response from controller." }
        }
    }

    private fun playChime(tone: Int) {
        if (ttsMuted) return
        try {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 65)
            tg.startTone(tone, 90)
            mainHandler.postDelayed({ tg.release() }, 160L)
        } catch (_: Exception) {
        }
    }

    private fun setState(newState: VoiceState, detail: String) {
        state = newState
        S6EdgeTelemetryAgent.currentVoiceState = newState.name
        mainHandler.post { onStateChanged(newState, detail) }
    }

    private fun emitTranscript(userText: String, replyText: String) {
        mainHandler.post { onTranscriptUpdate(userText, replyText) }
    }

    fun destroy() {
        bargeIn()
        scope.cancel()
        mainHandler.post {
            try {
                speechRecognizer?.destroy()
            } catch (_: Exception) {
            }
            speechRecognizer = null
            try {
                tts?.shutdown()
            } catch (_: Exception) {
            }
            tts = null
        }
    }
}

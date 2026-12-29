package com.solomonprime.android

enum class VoiceWakeMode(val rawValue: String) {
  Off("off"),
  Foreground("foreground"),
  Always("always"),
  ;

  companion object {
    fun fromRawValue(raw: String?): VoiceWakeMode {
      // Strictly opt-in: default OFF so SpeechRecognizer never auto-loops the mic on launch.
      return entries.firstOrNull { it.rawValue == raw?.trim()?.lowercase() } ?: Off
    }
  }
}

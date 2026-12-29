package com.solomonprime.android.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ChatControllerHttpModeTest {
  @Test
  fun parsesStandardOpenAiChoiceContent() {
    val raw = """{"choices":[{"message":{"role":"assistant","content":"Controller healthy."}}]}"""
    assertEquals("Controller healthy.", ChatController.parseOpenAiCompletionReply(raw))
  }

  @Test
  fun parsesMultipartContentArray() {
    val raw = """{"choices":[{"message":{"content":[{"type":"text","text":"Line one"},{"type":"text","text":"Line two"}]}}]}"""
    assertEquals("Line one\nLine two", ChatController.parseOpenAiCompletionReply(raw))
  }

  @Test
  fun fallsBackToReasoningContentWhenContentBlank() {
    val raw = """{"choices":[{"message":{"content":"","reasoning_content":"Local check complete."}}]}"""
    assertEquals("Local check complete.", ChatController.parseOpenAiCompletionReply(raw))
  }

  @Test
  fun reconstructsAccidentalSseStreamChunks() {
    val raw =
      """
      data: {"choices":[{"delta":{"content":"Hello "}}]}
      data: {"choices":[{"delta":{"content":"SolomonPrime"}}]}
      data: [DONE]
      """.trimIndent()
    assertEquals("Hello SolomonPrime", ChatController.parseOpenAiCompletionReply(raw))
  }

  @Test
  fun surfacesExplicitErrorPayloadAsException() {
    val raw = """{"error":{"message":"Model context budget exceeded"}}"""
    val err =
      assertThrows(IllegalStateException::class.java) {
        ChatController.parseOpenAiCompletionReply(raw)
      }
    assertEquals("Model context budget exceeded", err.message)
  }
}

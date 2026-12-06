package com.orchestrator.app.data.chat

import com.orchestrator.app.data.mock.Provider
import com.orchestrator.app.ui.chats.MdBlock
import com.orchestrator.app.ui.chats.linkAt
import com.orchestrator.app.ui.chats.parseMarkdown
import com.orchestrator.app.ui.chats.shortTime
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatTextTest {
  @Test
  fun everyServerCodeHasItsOwnWording() {
    val codes =
      listOf(
        "key_missing", "key_rejected", "out_of_credit", "rate_limited", "model_unavailable", "chat_too_long",
        "request_rejected", "provider_unavailable", "network_error", "provider_error", "blocked", "time_limit",
        "interrupted", "reply_in_progress", "too_many_replies", "chat_not_found", "message_not_found",
        "message_id_in_use", "too_fast",
      )
    val fallback = ChatError.forCode("something_new").message
    codes.forEach { code -> assertFalse(code, ChatError.forCode(code, "Claude").message == fallback) }
    assertTrue(ChatError.forCode("key_rejected", "Claude").message.startsWith("Claude"))
    assertFalse(ChatError.forCode("chat_too_long").canRetry)
  }

  @Test
  fun notesExplainHowAReplyEnded() {
    val reply = ChatMessage("r", "u", Role.ASSISTANT, "x", Provider.CLAUDE, null, ReplyStatus.COMPLETE)
    assertNull(replyNote(reply, "Claude"))
    assertEquals("Stopped", replyNote(reply.copy(status = ReplyStatus.STOPPED), "Claude"))
    assertTrue(replyNote(reply.copy(errorCode = "cut_short"), "Claude")!!.startsWith("Cut short"))
    assertTrue(replyNote(reply.copy(status = ReplyStatus.FAILED, errorCode = "blocked"), "Claude")!!.contains("blocked"))
  }

  @Test
  fun sseEventsAreSplitByBlankLines() {
    val parser = SseParser()
    val lines = listOf(": comment", "event: text", "data: {\"a\":1}", "", "data: x", "data: y", "")
    val events = lines.mapNotNull { parser.feed(it) }
    assertEquals(listOf(SseEvent("text", "{\"a\":1}"), SseEvent("message", "x\ny")), events)
  }

  @Test
  fun markdownBlocks() {
    val blocks =
      parseMarkdown(
        """
        # Title
        Some *text*
        continues

        - one
          - two
        3. three
        > quoted
        ```kotlin
        val x = 1
        ```
        ---
        """.trimIndent()
      )
    assertEquals(
      listOf(
        MdBlock.Heading(1, "Title"),
        MdBlock.Paragraph("Some *text*\ncontinues"),
        MdBlock.ListItem("•", "one", 0),
        MdBlock.ListItem("•", "two", 1),
        MdBlock.ListItem("3.", "three", 0),
        MdBlock.Quote("quoted"),
        MdBlock.Code("kotlin", "val x = 1"),
        MdBlock.Rule,
      ),
      blocks,
    )
  }

  @Test
  fun anUnfinishedCodeBlockShowsAsCodeWhileStreaming() {
    assertEquals(listOf(MdBlock.Code("", "print(1)")), parseMarkdown("```\nprint(1)"))
  }

  @Test
  fun onlyWebLinksBecomeLinks() {
    assertEquals(Triple("site", "https://example.com", 27), linkAt("[site](https://example.com) after", 0))
    assertNull(linkAt("[run](javascript:alert(1))", 0))
    assertNull(linkAt("[file](file:///etc/passwd)", 0))
  }

  @Test
  fun listTimesAreShortToday() {
    val utc = TimeZone.getTimeZone("UTC")
    val now = Date(1_795_000_000_000) // 2026-11-18
    assertEquals("09:46", shortTime("2026-11-18T09:46:40.123Z", now, Locale.UK, utc))
    assertEquals("17 Nov", shortTime("2026-11-17T09:46:40Z", now, Locale.UK, utc))
    assertEquals("17 Nov 2025", shortTime("2025-11-17T09:46:40Z", now, Locale.UK, utc))
    assertEquals("", shortTime("garbage", now, Locale.UK, utc))
  }
}

package com.orchestrator.app.data.chat

import com.orchestrator.app.data.account.ApiJson
import java.io.IOException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_TOO_MANY = 429

/** One server-sent event: its name and the JSON in its data lines. */
internal data class SseEvent(val name: String, val data: String)

/** Reads server-sent events line by line, as the spec describes. Comments and IDs are ignored. */
internal class SseParser {
  private var name = "message"
  private val data = StringBuilder()

  /** Returns an event when [line] ends one. */
  fun feed(line: String): SseEvent? {
    if (line.isEmpty()) {
      if (data.isEmpty()) return null
      val event = SseEvent(name, data.removeSuffix("\n").toString())
      name = "message"
      data.clear()
      return event
    }
    if (line.startsWith(":")) return null
    val field = line.substringBefore(':')
    val value = line.substringAfter(':', "").removePrefix(" ")
    when (field) {
      "event" -> name = value
      "data" -> data.append(value).append('\n')
    }
    return null
  }
}

/**
 * Sends a message, regenerate or edit request, or follows a reply again, and turns the streamed
 * reply into [ReplyEvent]s.
 *
 * Cancelling the flow only closes the connection. The server goes on writing the reply, so
 * stopping it is a separate request.
 */
internal class ReplyStreamer(private val client: OkHttpClient, private val root: HttpUrl) {
  /** POSTs [jsonBody], or GETs when it's null. */
  fun stream(path: String, jsonBody: String?): Flow<ReplyEvent> = callbackFlow {
    val builder = Request.Builder().url(root.resolve(path)!!).header("Accept", "text/event-stream")
    val request =
      if (jsonBody == null) builder.get().build()
      else builder.post(jsonBody.toRequestBody("application/json".toMediaType())).build()
    val call = client.newCall(request)
    call.enqueue(
      object : Callback {
        override fun onFailure(call: Call, e: IOException) {
          trySendBlocking(ReplyEvent.ConnectionLost(null))
          close()
        }

        override fun onResponse(call: Call, response: Response) {
          response.use {
            if (!response.isSuccessful) {
              trySendBlocking(ReplyEvent.Refused(null, refusalCode(response)))
              close()
              return
            }
            var replyId: String? = null
            var lastSeq = 0
            var ended = false
            try {
              val source = response.body!!.source()
              val parser = SseParser()
              while (!ended) {
                val line = source.readUtf8Line() ?: break
                val event = parser.feed(line) ?: continue
                seqOf(event)?.let { lastSeq = it }
                val parsed = toReplyEvent(event) ?: continue
                if (parsed is ReplyEvent.Started) replyId = parsed.reply.id
                ended = parsed is ReplyEvent.Finished || parsed is ReplyEvent.Refused
                trySendBlocking(parsed)
              }
            } catch (_: IOException) {
              // Handled below: the stream ended without a last event.
            } catch (_: SerializationException) {
              ended = false
            } catch (_: IllegalArgumentException) {
              ended = false
            }
            if (!ended) trySendBlocking(ReplyEvent.ConnectionLost(replyId, lastSeq))
            close()
          }
        }
      }
    )
    awaitClose { call.cancel() }
  }

  private fun refusalCode(response: Response): String {
    if (response.code == HTTP_UNAUTHORIZED) return ChatError.SESSION_ENDED
    val detail =
      try {
        response.body?.string()?.let { ApiJson.parseToJsonElement(it).jsonObject["detail"] }
      } catch (_: IllegalArgumentException) {
        null
      } catch (_: IOException) {
        null
      }
    val code = ((detail as? JsonObject)?.get("code") as? JsonPrimitive)?.contentOrNull
    return code ?: if (response.code == HTTP_TOO_MANY) "too_fast" else "server_error"
  }
}

/** The event's number, counting from 1 for each reply, when the server gave one. */
internal fun seqOf(event: SseEvent): Int? =
  (ApiJson.parseToJsonElement(event.data).jsonObject["seq"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

internal fun toReplyEvent(event: SseEvent): ReplyEvent? {
  val data = ApiJson.parseToJsonElement(event.data).jsonObject
  val replyId = (data["reply_id"] as? JsonPrimitive)?.contentOrNull
  fun message(field: String): ChatMessage? =
    (data[field] as? JsonObject)?.let { ApiJson.decodeFromJsonElement(MessageResponse.serializer(), it).toMessage() }
  return when (event.name) {
    "start" -> ReplyEvent.Started(message("user_message"), message("reply") ?: return null)
    "text" -> ReplyEvent.Text(replyId.orEmpty(), data["text"]?.jsonPrimitive?.contentOrNull.orEmpty())
    "done" -> ReplyEvent.Finished(message("reply") ?: return null)
    "error" -> {
      val reply = message("reply")
      if (reply != null) {
        ReplyEvent.Finished(reply)
      } else {
        ReplyEvent.Refused(replyId, (data["code"] as? JsonPrimitive)?.contentOrNull ?: "server_error")
      }
    }
    else -> null
  }
}

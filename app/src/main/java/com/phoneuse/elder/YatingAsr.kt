package com.phoneuse.elder

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Cloud fallback: Yating (TAIWAN AI Labs) streaming ASR, pipeline `asr-zh-tw-std` (Mandarin with Taiwanese mixed in).
 * Protocol: POST /v1/token (key header) -> one-time token -> wss://asr.api.yating.tw/ws/v1/?token=...,
 * send 16 kHz mono PCM16 in 2000-byte binary frames, then an empty frame; collect `asr_final` sentences.
 * Only used as a backup when the on-device result looks unreliable. SOS detection never depends on it.
 */
object YatingAsr {
    private const val TAG = "YatingAsr"
    private const val PIPELINE = "asr-zh-tw-std"
    private const val TOKEN_URL = "https://asr.api.yating.tw/v1/token"
    private const val WS_URL = "wss://asr.api.yating.tw/ws/v1/"
    private const val CHUNK_BYTES = 2000

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /** Returns recognized text, or null on any failure (no network, bad key, timeout). */
    suspend fun transcribe(
        apiKey: String,
        samples: FloatArray,
        pipeline: String = PIPELINE,
    ): String? = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext null
        try {
            val token = fetchToken(apiKey.trim(), pipeline.ifBlank { PIPELINE }) ?: return@withContext null
            val pcm = toPcm16(samples)
            val seconds = samples.size / 16_000.0
            withTimeoutOrNull(((seconds / 3.0) + 12.0).times(1000).toLong()) { stream(token, pcm) }
        } catch (e: Throwable) {
            Log.w(TAG, "Yating ASR failed: ${e.message}")
            null
        }
    }

    private fun fetchToken(key: String, pipeline: String): String? {
        val body = JSONObject().put("pipeline", pipeline).toString()
            .toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url(TOKEN_URL).addHeader("key", key).post(body).build()
        client.newCall(req).execute().use { resp: Response ->
            if (resp.code != 201 && !resp.isSuccessful) {
                Log.w(TAG, "token http ${resp.code}")
                return null
            }
            return JSONObject(resp.body.string()).optString("auth_token").ifBlank { null }
        }
    }

    internal fun toPcm16(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = (samples[i].coerceIn(-1f, 1f) * 32767f).toInt()
            out[2 * i] = (v and 0xFF).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** Parses one server JSON message. Returns Pair(finalSentenceOrNull, finished). */
    internal fun parseMessage(json: String): Pair<String?, Boolean> {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null to false
        if (o.optString("status") == "error") return null to true
        val pipe = o.optJSONObject("pipe") ?: return null to false
        val fin = if (pipe.optBoolean("asr_final", false)) pipe.optString("asr_sentence").ifBlank { null } else null
        val done = pipe.optBoolean("asr_eof", false)
        return fin to done
    }

    private suspend fun stream(token: String, pcm: ByteArray): String? =
        suspendCancellableCoroutine { cont ->
            val sentences = mutableListOf<String>()
            var finished = false
            fun finish(ws: WebSocket?) {
                if (finished) return
                finished = true
                runCatching { ws?.close(1000, null) }
                if (cont.isActive) cont.resume(sentences.joinToString("").ifBlank { null })
            }
            val ws = client.newWebSocket(
                Request.Builder().url("$WS_URL?token=$token").build(),
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val msg = runCatching { JSONObject(text) }.getOrNull()
                        if (msg?.optString("status") == "ok") {
                            Thread {
                                try {
                                    var off = 0
                                    while (off < pcm.size) {
                                        val end = minOf(off + CHUNK_BYTES, pcm.size)
                                        webSocket.send(pcm.copyOfRange(off, end).toByteString())
                                        off = end
                                        Thread.sleep(8) // ~8x realtime
                                    }
                                    webSocket.send(ByteArray(0).toByteString())
                                } catch (_: Throwable) { }
                            }.start()
                            return
                        }
                        val (fin, done) = parseMessage(text)
                        if (fin != null) sentences += fin
                        if (done) finish(webSocket)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = finish(webSocket)
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        Log.w(TAG, "ws failure: ${t.message}")
                        finish(webSocket)
                    }
                },
            )
            cont.invokeOnCancellation { runCatching { ws.cancel() } }
        }
}

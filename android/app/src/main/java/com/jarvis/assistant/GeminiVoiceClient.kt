package com.jarvis.assistant

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GeminiVoiceClient {

    companion object {
        private const val STREAM_URL =
            "https://4rnk558awb.execute-api.ap-southeast-2.amazonaws.com/prod/stream"
    }

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    fun sendMessage(
        accessToken: String,
        message: String,
        onChunk: (String) -> Unit,
        onComplete: () -> Unit,
        onError: (String) -> Unit
    ) {
        val json = JSONObject().put("message", message).toString()

        val request = Request.Builder()
            .url(STREAM_URL)
            .addHeader("Authorization", "Bearer $accessToken")
            .addHeader("Content-Type", "application/json")
            .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        client.newCall(request).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                onError("Network error: ${e.message}")
            }

            override fun onResponse(
                call: okhttp3.Call,
                response: okhttp3.Response
            ) {
                response.use {
                    if (!it.isSuccessful) {
                        onError("Gemini HTTP error: ${it.code}")
                        return
                    }

                    val source = it.body?.source()
                    if (source == null) {
                        onError("Gemini returned an empty response")
                        return
                    }

                    try {
                        val buffer = okio.Buffer()
                        while (source.read(buffer, 2048) != -1L) {
                            val chunk = buffer.readUtf8()
                            if (chunk.isNotEmpty()) onChunk(chunk)
                        }
                        onComplete()
                    } catch (e: Exception) {
                        onError("Gemini streaming error: ${e.message}")
                    }
                }
            }
        })
    }
}

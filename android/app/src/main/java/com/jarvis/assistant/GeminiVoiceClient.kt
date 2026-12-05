package com.jarvis.assistant

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

class GeminiVoiceClient {

    companion object {
        private const val STREAM_URL =
            "https://4rnk558awb.execute-api.ap-southeast-2.amazonaws.com/prod/stream"
    }

    private val client = OkHttpClient()

    fun sendMessage(
        accessToken: String,
        message: String,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val json = JSONObject()
            .put("message", message)
            .toString()

        val request = Request.Builder()
            .url(STREAM_URL)
            .addHeader("Authorization", "Bearer $accessToken")
            .addHeader("Content-Type", "application/json")
            .post(
                json.toRequestBody(
                    "application/json; charset=utf-8".toMediaType()
                )
            )
            .build()

        client.newCall(request).enqueue(object : okhttp3.Callback {
            override fun onFailure(
                call: okhttp3.Call,
                e: java.io.IOException
            ) {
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

                    val answer = it.body?.string()?.trim().orEmpty()

                    if (answer.isBlank()) {
                        onError("Gemini returned an empty response")
                    } else {
                        onSuccess(answer)
                    }
                }
            }
        })
    }
}

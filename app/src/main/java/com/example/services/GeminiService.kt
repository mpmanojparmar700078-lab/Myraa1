package com.example.services

import android.util.Log
import com.example.BuildConfig
import com.example.models.ApiKeyStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class GeminiService(private val getCustomApiKey: () -> String) {

    companion object {
        private const val TAG = "MYRA_GEMINI"
        private const val MAX_5XX_RETRIES = 2
        private const val MAX_429_RETRIES = 2
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    fun getApiKeyStatus(): ApiKeyStatus {
        return try {
            val customKey = getCustomApiKey().trim()
            val buildKey = try { BuildConfig.GEMINI_API_KEY.trim() } catch (e: Throwable) { "" }
            when {
                customKey.isNotBlank() && customKey != "null" -> ApiKeyStatus.CONFIGURED
                buildKey.isNotBlank() && buildKey != "null" -> ApiKeyStatus.CONFIGURED
                else -> ApiKeyStatus.NOT_CONFIGURED
            }
        } catch (e: Exception) {
            ApiKeyStatus.UNKNOWN
        }
    }

    fun isConfigured(): Boolean = getApiKeyStatus() == ApiKeyStatus.CONFIGURED

    suspend fun generateResponse(prompt: String, conversationContext: String = ""): String = withContext(Dispatchers.IO) {
        val apiKey = getCustomApiKey().trim().ifBlank { BuildConfig.GEMINI_API_KEY.trim() }

        if (apiKey.isBlank()) {
            return@withContext "Gemini API key कॉन्फ़िगर नहीं है। कृपया सामान्य बातचीत और AI उत्तर के लिए सेटिंग्स में जाकर अपनी Gemini API Key दर्ज करें।"
        }

        val modelsToTry = GeminiConfig.FALLBACK_MODELS
        var lastErrorDetails: GeminiErrorDetails? = null

        for (model in modelsToTry) {
            currentCoroutineContext().ensureActive()

            Log.d(TAG, "Model = $model")
            Log.d(TAG, "Request started")

            var attempt429 = 0
            var attempt5xx = 0

            while (true) {
                currentCoroutineContext().ensureActive()

                try {
                    val url = GeminiConfig.getGenerateContentUrl(model, apiKey)

                    val systemInstruction = "You are Myra, a helpful, friendly, and fast AI Assistant for Android. You speak Hindi, Hinglish, and English naturally based on user input. Keep responses concise, direct, helpful, and formatted for mobile screens."

                    val requestJson = JSONObject().apply {
                        val contents = JSONArray().apply {
                            put(JSONObject().apply {
                                put("role", "user")
                                put("parts", JSONArray().apply {
                                    val combinedPrompt = if (conversationContext.isNotBlank()) {
                                        "Context: $conversationContext\nUser request: $prompt"
                                    } else {
                                        prompt
                                    }
                                    put(JSONObject().apply { put("text", combinedPrompt) })
                                })
                            })
                        }
                        put("contents", contents)

                        put("systemInstruction", JSONObject().apply {
                            put("parts", JSONArray().apply {
                                put(JSONObject().apply { put("text", systemInstruction) })
                            })
                        })
                    }

                    val body = requestJson.toString().toRequestBody(jsonMediaType)
                    val request = Request.Builder()
                        .url(url)
                        .post(body)
                        .build()

                    val response = client.newCall(request).execute()
                    val code = response.code
                    val responseBody = response.body?.string() ?: ""

                    if (response.isSuccessful) {
                        Log.d(TAG, "Response = $code")
                        val responseJson = JSONObject(responseBody)
                        val candidates = responseJson.optJSONArray("candidates")
                        if (candidates != null && candidates.length() > 0) {
                            val firstCandidate = candidates.getJSONObject(0)
                            val content = firstCandidate.optJSONObject("content")
                            val parts = content?.optJSONArray("parts")
                            if (parts != null && parts.length() > 0) {
                                val text = parts.getJSONObject(0).optString("text", "").trim()
                                if (text.isNotEmpty()) return@withContext text
                            }
                        }
                        // If empty candidates, break and try next or fallback
                        break
                    } else {
                        val errorDetails = parseErrorResponse(code, responseBody)
                        lastErrorDetails = errorDetails
                        Log.d(TAG, "HTTP $code Reason = ${errorDetails.type}")

                        when (errorDetails.type) {
                            GeminiErrorType.MODEL_NOT_FOUND -> {
                                // 404: Do not endlessly retry this model, break to try next fallback model
                                break
                            }
                            GeminiErrorType.INVALID_API_KEY -> {
                                // 400/401/403: Bad credentials, do not retry
                                return@withContext "Gemini API त्रुटि ($code - INVALID_API_KEY): ${errorDetails.userFriendlyMessage}\n\nकृपया Google AI Studio (aistudio.google.com) से अपनी सही Gemini API Key चेक करें।"
                            }
                            GeminiErrorType.RATE_LIMITED -> {
                                if (attempt429 < MAX_429_RETRIES) {
                                    attempt429++
                                    val jitter = Random.nextLong(200, 600)
                                    val backoffMs = (1000L * attempt429) + jitter
                                    Log.d(TAG, "Rate limited (429). Retrying attempt $attempt429 in ${backoffMs}ms...")
                                    delay(backoffMs)
                                    continue
                                } else {
                                    break
                                }
                            }
                            GeminiErrorType.SERVER_ERROR -> {
                                if (attempt5xx < MAX_5XX_RETRIES) {
                                    attempt5xx++
                                    val backoffMs = 1000L * (1L shl (attempt5xx - 1)) + Random.nextLong(200, 700)
                                    Log.d(TAG, "Server error ($code). Retrying attempt $attempt5xx in ${backoffMs}ms...")
                                    delay(backoffMs)
                                    continue
                                } else {
                                    break
                                }
                            }
                            else -> {
                                break
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    Log.d(TAG, "Request cancelled by user or lifecycle.")
                    throw e
                } catch (e: IOException) {
                    lastErrorDetails = GeminiErrorDetails(
                        type = GeminiErrorType.NETWORK_ERROR,
                        httpCode = null,
                        rawMessage = e.localizedMessage ?: "Network error",
                        userFriendlyMessage = "इंटरनेट कनेक्शन जांचें।"
                    )
                    Log.d(TAG, "Network error: ${e.localizedMessage}")
                    break
                } catch (e: Exception) {
                    lastErrorDetails = GeminiErrorDetails(
                        type = GeminiErrorType.UNKNOWN_ERROR,
                        httpCode = null,
                        rawMessage = e.localizedMessage ?: "Unknown error",
                        userFriendlyMessage = e.localizedMessage ?: "त्रुटि"
                    )
                    Log.d(TAG, "Unexpected error: ${e.localizedMessage}")
                    break
                }
            }
        }

        if (lastErrorDetails != null) {
            return@withContext "Gemini कनेक्ट करने में समस्या (${lastErrorDetails.type}): ${lastErrorDetails.userFriendlyMessage}"
        }

        return@withContext "माफ़ कीजिए, AI मॉडल से कोई उत्तर प्राप्त नहीं हुआ। कृपया पुनः प्रयास करें।"
    }

    suspend fun validateApiKey(testKey: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val trimmed = testKey.trim()
        if (trimmed.isBlank()) {
            return@withContext Pair(false, "API Key खाली है। कृपया Google AI Studio से अपनी key डालें।")
        }

        var lastError: GeminiErrorDetails? = null
        var lastModel = GeminiConfig.DEFAULT_MODEL

        // A temporary 503 on the primary model must not mark a usable key as invalid.
        for (model in GeminiConfig.FALLBACK_MODELS.distinct()) {
            lastModel = model
            var attempt5xx = 0
            var attempt429 = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                try {
                    val url = GeminiConfig.getGenerateContentUrl(model, trimmed)
                    val requestJson = JSONObject().apply {
                        put("contents", JSONArray().put(JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().put(JSONObject().put("text", "Reply with OK")))
                        }))
                    }
                    val request = Request.Builder().url(url)
                        .post(requestJson.toString().toRequestBody(jsonMediaType)).build()
                    val result = client.newCall(request).execute().use { response ->
                        Pair(response.code, response.body?.string() ?: "")
                    }
                    val (code, responseBody) = result
                    if (code in 200..299) {
                        val json = JSONObject(responseBody)
                        val candidates = json.optJSONArray("candidates")
                        val parts = candidates?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
                        val reply = parts?.optJSONObject(0)?.optString("text", "").orEmpty()
                        if (reply.isNotBlank()) {
                            return@withContext Pair(true, "API Key valid hai aur Gemini se connect ho gayi. Model: $model")
                        }
                        lastError = GeminiErrorDetails(GeminiErrorType.UNKNOWN_ERROR, code, responseBody, "Google API ka response khaali tha.")
                        break
                    }

                    val details = parseErrorResponse(code, responseBody)
                    lastError = details
                    Log.w(TAG, "Validation failed for $model: HTTP $code (${details.type})")
                    when (details.type) {
                        GeminiErrorType.INVALID_API_KEY -> {
                            return@withContext Pair(false, "API Key invalid hai ($code). Google AI Studio se key dobara check karein.")
                        }
                        GeminiErrorType.SERVER_ERROR -> {
                            if (attempt5xx < MAX_5XX_RETRIES) {
                                attempt5xx++
                                delay(1000L * (1L shl (attempt5xx - 1)) + Random.nextLong(200, 700))
                                continue
                            }
                        }
                        GeminiErrorType.RATE_LIMITED -> {
                            if (attempt429 < MAX_429_RETRIES) {
                                attempt429++
                                delay(1000L * attempt429 + Random.nextLong(200, 700))
                                continue
                            }
                        }
                        GeminiErrorType.MODEL_NOT_FOUND, GeminiErrorType.NETWORK_ERROR, GeminiErrorType.UNKNOWN_ERROR -> Unit
                    }
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    lastError = GeminiErrorDetails(GeminiErrorType.NETWORK_ERROR, null, e.localizedMessage ?: "Network error", "Internet connection check karein.")
                    break
                } catch (e: Exception) {
                    lastError = GeminiErrorDetails(GeminiErrorType.UNKNOWN_ERROR, null, e.localizedMessage ?: "Unknown error", e.localizedMessage ?: "Unknown API error")
                    break
                }
            }
        }

        val message = when (lastError?.type) {
            GeminiErrorType.SERVER_ERROR -> "Google server abhi busy/unavailable hai (503/5xx). API Key ko invalid nahi maana gaya; kuch der baad phir test karein. Last model: $lastModel."
            GeminiErrorType.RATE_LIMITED -> "Gemini quota/rate limit hit hui (429). Thodi der baad retry karein. Last model: $lastModel."
            GeminiErrorType.NETWORK_ERROR -> "Network error: internet connection check karein."
            GeminiErrorType.MODEL_NOT_FOUND -> "Configured Gemini models available nahi mile. App model configuration update karni hogi."
            else -> "Gemini connection test complete nahi hua. ${lastError?.userFriendlyMessage ?: "Please retry."}"
        }
        Pair(false, message)
    }

    private fun parseErrorResponse(code: Int, responseBody: String): GeminiErrorDetails {
        var rawMessage = ""
        try {
            val json = JSONObject(responseBody)
            val errObj = json.optJSONObject("error")
            if (errObj != null) {
                rawMessage = errObj.optString("message", "")
            }
        } catch (e: Exception) {
            rawMessage = responseBody.take(100)
        }

        val type = when {
            code == 404 -> GeminiErrorType.MODEL_NOT_FOUND
            code == 429 -> GeminiErrorType.RATE_LIMITED
            code in 500..599 -> GeminiErrorType.SERVER_ERROR
            code == 400 || code == 401 || code == 403 -> {
                val lower = rawMessage.lowercase()
                if (lower.contains("api_key") || lower.contains("api key") || lower.contains("permission") || lower.contains("unauthenticated") || lower.contains("credential") || lower.contains("not valid")) {
                    GeminiErrorType.INVALID_API_KEY
                } else if (lower.contains("quota") || lower.contains("rate")) {
                    GeminiErrorType.RATE_LIMITED
                } else {
                    GeminiErrorType.INVALID_API_KEY
                }
            }
            else -> GeminiErrorType.UNKNOWN_ERROR
        }

        val userFriendly = if (rawMessage.isNotBlank()) rawMessage else "HTTP $code"
        return GeminiErrorDetails(type, code, rawMessage, userFriendly)
    }
}

package com.example.services

import android.util.Log
import com.example.BuildConfig
import com.example.brain.PrivacyFilter
import com.example.models.ApiKeyStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random

data class GeminiGenerationResult(
    val text: String,
    val isSuccess: Boolean,
    val errorType: GeminiErrorType? = null,
    val modelUsed: String? = null
)

class GeminiService(private val getCustomApiKey: () -> String) {

    companion object {
        private const val TAG = "MYRA_GEMINI"
        private const val MAX_5XX_RETRIES = 2
        private const val MAX_429_RETRIES = 2
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    @Volatile
    private var lastKeyRejected: Boolean = false

    fun resetKeyValidationState() {
        lastKeyRejected = false
    }

    fun getApiKeyStatus(): ApiKeyStatus {
        return try {
            val customKey = getCustomApiKey().trim()
            val buildKey = try { BuildConfig.GEMINI_API_KEY.trim() } catch (e: Throwable) { "" }
            val hasKey = (customKey.isNotBlank() && customKey != "null") ||
                (buildKey.isNotBlank() && buildKey != "null")
            when {
                !hasKey -> ApiKeyStatus.NOT_CONFIGURED
                lastKeyRejected -> ApiKeyStatus.INVALID
                else -> ApiKeyStatus.CONFIGURED
            }
        } catch (e: Exception) {
            ApiKeyStatus.UNKNOWN
        }
    }

    fun isConfigured(): Boolean {
        val status = getApiKeyStatus()
        return status == ApiKeyStatus.CONFIGURED || status == ApiKeyStatus.INVALID
    }

    suspend fun generateResponse(prompt: String, conversationContext: String = ""): String {
        return generateResponseDetailed(prompt, conversationContext).text
    }

    suspend fun generateResponseDetailed(
        prompt: String,
        conversationContext: String = ""
    ): GeminiGenerationResult = withContext(Dispatchers.IO) {
        val apiKey = getCustomApiKey().trim().ifBlank {
            try { BuildConfig.GEMINI_API_KEY.trim() } catch (e: Throwable) { "" }
        }

        if (apiKey.isBlank() || apiKey == "null") {
            return@withContext GeminiGenerationResult(
                text = "Gemini API key कॉन्फ़िगर नहीं है। कृपया सामान्य बातचीत और AI उत्तर के लिए सेटिंग्स में जाकर अपनी Gemini API Key दर्ज करें।",
                isSuccess = false,
                errorType = GeminiErrorType.INVALID_API_KEY
            )
        }

        val safeContext = PrivacyFilter.redactSensitive(conversationContext)
        val modelsToTry = GeminiConfig.FALLBACK_MODELS
        var lastErrorDetails: GeminiErrorDetails? = null

        for (model in modelsToTry) {
            currentCoroutineContext().ensureActive()

            Log.d(TAG, "Model = $model | Request started")

            var attempt429 = 0
            var attempt5xx = 0

            while (true) {
                currentCoroutineContext().ensureActive()

                try {
                    val url = GeminiConfig.getGenerateContentUrl(model, apiKey)
                    val systemInstruction = "You are Myra, a helpful, friendly, and fast AI Assistant for Android. You speak Hindi, Hinglish, and English naturally based on user input. Keep responses concise, direct, helpful, and formatted for mobile screens. Never fabricate device actions you did not execute."

                    val requestJson = JSONObject().apply {
                        val contents = JSONArray().apply {
                            put(JSONObject().apply {
                                put("role", "user")
                                put("parts", JSONArray().apply {
                                    val combinedPrompt = if (safeContext.isNotBlank()) {
                                        "Context:\n$safeContext\n\nUser request: $prompt"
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

                    val (code, responseBody) = executeCancellable(request)

                    if (code in 200..299) {
                        lastKeyRejected = false
                        Log.d(TAG, "Model = $model | HTTP $code")
                        val extracted = extractTextFromResponse(responseBody)
                        if (extracted.isNotEmpty()) {
                            return@withContext GeminiGenerationResult(
                                text = extracted,
                                isSuccess = true,
                                modelUsed = model
                            )
                        }
                        lastErrorDetails = GeminiErrorDetails(
                            type = GeminiErrorType.UNKNOWN_ERROR,
                            httpCode = code,
                            rawMessage = "Empty candidates returned",
                            userFriendlyMessage = "मॉडल से खाली उत्तर प्राप्त हुआ।"
                        )
                        break
                    } else {
                        val errorDetails = parseErrorResponse(code, responseBody)
                        lastErrorDetails = errorDetails
                        Log.d(TAG, "Model = $model | HTTP $code | Reason = ${errorDetails.type}")

                        when (errorDetails.type) {
                            GeminiErrorType.MODEL_NOT_FOUND -> {
                                break
                            }
                            GeminiErrorType.INVALID_API_KEY -> {
                                lastKeyRejected = true
                                return@withContext GeminiGenerationResult(
                                    text = "Gemini API त्रुटि ($code - INVALID_API_KEY): ${errorDetails.userFriendlyMessage}\n\nकृपया Google AI Studio (aistudio.google.com) से अपनी सही Gemini API Key चेक करें।",
                                    isSuccess = false,
                                    errorType = GeminiErrorType.INVALID_API_KEY,
                                    modelUsed = model
                                )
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
                                    val backoffMs = 1200L * attempt5xx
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
                        rawMessage = PrivacyFilter.redactSensitive(e.localizedMessage ?: "Network error"),
                        userFriendlyMessage = "इंटरनेट कनेक्शन जांचें।"
                    )
                    Log.d(TAG, "Network error: ${lastErrorDetails.rawMessage}")
                    break
                } catch (e: Exception) {
                    val safeMsg = PrivacyFilter.redactSensitive(e.localizedMessage ?: "Unknown error")
                    lastErrorDetails = GeminiErrorDetails(
                        type = GeminiErrorType.UNKNOWN_ERROR,
                        httpCode = null,
                        rawMessage = safeMsg,
                        userFriendlyMessage = safeMsg
                    )
                    Log.d(TAG, "Unexpected error: $safeMsg")
                    break
                }
            }
        }

        if (lastErrorDetails != null) {
            return@withContext GeminiGenerationResult(
                text = "Gemini कनेक्ट करने में समस्या (${lastErrorDetails.type}): ${lastErrorDetails.userFriendlyMessage}",
                isSuccess = false,
                errorType = lastErrorDetails.type
            )
        }

        return@withContext GeminiGenerationResult(
            text = "माफ़ कीजिए, AI मॉडल से कोई उत्तर प्राप्त नहीं हुआ। कृपया पुनः प्रयास करें।",
            isSuccess = false,
            errorType = GeminiErrorType.UNKNOWN_ERROR
        )
    }

    suspend fun validateApiKey(testKey: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val trimmed = testKey.trim()
        if (trimmed.isBlank()) {
            return@withContext Pair(false, "API Key खाली है। कृपया Google AI Studio से अपनी key डालें।")
        }

        var lastError: GeminiErrorDetails? = null
        var lastModelTried = GeminiConfig.DEFAULT_MODEL

        // Retry transient errors per model, then move to the next configured fallback.
        // A temporary 429/5xx response must never be treated as an invalid API key.
        for (testModel in GeminiConfig.FALLBACK_MODELS.distinct()) {
            currentCoroutineContext().ensureActive()
            lastModelTried = testModel
            var attempt429 = 0
            var attempt5xx = 0

            while (true) {
                currentCoroutineContext().ensureActive()
                Log.d(TAG, "Model = $testModel | Request started (Validation)")

                try {
                    val url = GeminiConfig.getGenerateContentUrl(testModel, trimmed)
                    val requestJson = JSONObject().apply {
                        put("contents", JSONArray().put(JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().put(JSONObject().put("text", "Reply with OK")))
                        }))
                    }
                    val request = Request.Builder()
                        .url(url)
                        .post(requestJson.toString().toRequestBody(jsonMediaType))
                        .build()

                    val (code, responseBody) = executeCancellable(request)
                    if (code in 200..299) {
                        lastKeyRejected = false
                        Log.d(TAG, "Response = $code (Validation Success on $testModel)")
                        return@withContext Pair(
                            true,
                            "API Key मान्य (Valid) है और सक्रिय रूप से कनेक्ट हो गई! (Model: $testModel)"
                        )
                    }

                    val errorDetails = parseErrorResponse(code, responseBody)
                    lastError = errorDetails
                    Log.w(TAG, "Validation failed for $testModel: HTTP $code (${errorDetails.type})")

                    when (errorDetails.type) {
                        GeminiErrorType.MODEL_NOT_FOUND,
                        GeminiErrorType.UNKNOWN_ERROR -> break

                        GeminiErrorType.INVALID_API_KEY -> {
                            lastKeyRejected = true
                            return@withContext Pair(
                                false,
                                "अमान्य API Key ($code - INVALID_API_KEY): ${errorDetails.userFriendlyMessage}"
                            )
                        }

                        GeminiErrorType.RATE_LIMITED -> {
                            if (attempt429 < MAX_429_RETRIES) {
                                attempt429++
                                val backoffMs = 1000L * attempt429 + Random.nextLong(200, 600)
                                Log.d(TAG, "Validation rate limited; retry $attempt429 in ${backoffMs}ms")
                                delay(backoffMs)
                                continue
                            }
                            break
                        }

                        GeminiErrorType.SERVER_ERROR -> {
                            if (attempt5xx < MAX_5XX_RETRIES) {
                                attempt5xx++
                                val backoffMs = 1000L * (1L shl (attempt5xx - 1)) + Random.nextLong(200, 600)
                                Log.d(TAG, "Validation server error; retry $attempt5xx in ${backoffMs}ms")
                                delay(backoffMs)
                                continue
                            }
                            break
                        }

                        GeminiErrorType.NETWORK_ERROR -> {
                            return@withContext Pair(false, "नेटवर्क त्रुटि (NETWORK_ERROR): कनेक्शन जांचें।")
                        }
                    }
                } catch (e: CancellationException) {
                    Log.d(TAG, "Validation request cancelled.")
                    throw e
                } catch (e: IOException) {
                    val safeMsg = PrivacyFilter.redactSensitive(e.localizedMessage ?: "Network error")
                    Log.w(TAG, "Network error during validation: $safeMsg")
                    return@withContext Pair(false, "नेटवर्क त्रुटि (NETWORK_ERROR): इंटरनेट कनेक्शन चेक करें।")
                } catch (e: Exception) {
                    val safeMsg = PrivacyFilter.redactSensitive(e.localizedMessage ?: "Validation error")
                    Log.w(TAG, "Validation failed: $safeMsg")
                    return@withContext Pair(false, "कनेक्शन त्रुटि: $safeMsg")
                }
            }
        }

        val error = lastError
        when (error?.type) {
            GeminiErrorType.MODEL_NOT_FOUND ->
                Pair(false, "Configured Gemini models उपलब्ध नहीं मिले। आखिरी मॉडल: $lastModelTried.")
            GeminiErrorType.RATE_LIMITED ->
                Pair(false, "Gemini rate limit/quota अभी उपलब्ध नहीं है (429)। API Key को invalid नहीं माना गया; बाद में retry करें।")
            GeminiErrorType.SERVER_ERROR ->
                Pair(false, "Google server अस्थायी रूप से अनुपलब्ध है (5xx)। API Key को invalid नहीं माना गया; बाद में retry करें।")
            GeminiErrorType.NETWORK_ERROR ->
                Pair(false, "नेटवर्क त्रुटि (NETWORK_ERROR): कनेक्शन जांचें।")
            GeminiErrorType.INVALID_API_KEY ->
                Pair(false, "अमान्य API Key: ${error.userFriendlyMessage}")
            else ->
                Pair(false, "Gemini validation पूरी नहीं हुई: ${error?.userFriendlyMessage ?: "कोई उपयोगी response नहीं मिला"}")
        }
    }

    private suspend fun executeCancellable(request: Request): Pair<Int, String> =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isCancelled) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        val bodyString = try {
                            res.body?.string() ?: ""
                        } catch (e: IOException) {
                            if (!continuation.isCancelled) {
                                continuation.resumeWithException(e)
                            }
                            return
                        }
                        if (!continuation.isCancelled) {
                            continuation.resume(Pair(res.code, bodyString))
                        }
                    }
                }
            })
        }

    internal fun extractTextFromResponse(responseBody: String): String {
        return try {
            val responseJson = JSONObject(responseBody)
            val candidates = responseJson.optJSONArray("candidates") ?: return ""
            if (candidates.length() == 0) return ""
            val content = candidates.getJSONObject(0).optJSONObject("content") ?: return ""
            val parts = content.optJSONArray("parts") ?: return ""
            val extractedParts = ArrayList<Pair<String, Boolean>>(parts.length())
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                extractedParts.add(
                    Pair(part.optString("text", ""), part.optBoolean("thought", false))
                )
            }
            joinResponseParts(extractedParts)
        } catch (e: Exception) {
            ""
        }
    }

    internal fun joinResponseParts(parts: List<Pair<String, Boolean>>): String {
        val sb = StringBuilder()
        for ((text, isThought) in parts) {
            if (isThought || text.isEmpty()) continue
            if (sb.isNotEmpty()) sb.append("\n")
            sb.append(text)
        }
        return sb.toString().trim()
    }

    internal fun parseErrorResponse(code: Int, responseBody: String): GeminiErrorDetails {
        var rawMessage = ""
        try {
            val json = JSONObject(responseBody)
            val errObj = json.optJSONObject("error")
            if (errObj != null) {
                rawMessage = errObj.optString("message", "")
            }
        } catch (e: Exception) {
            rawMessage = responseBody.take(160)
        }
        val redactedMessage = PrivacyFilter.redactSensitive(rawMessage)

        val type = when {
            code == 404 -> GeminiErrorType.MODEL_NOT_FOUND
            code == 429 -> GeminiErrorType.RATE_LIMITED
            code in 500..599 -> GeminiErrorType.SERVER_ERROR
            code == 401 || code == 403 -> GeminiErrorType.INVALID_API_KEY
            code == 400 -> {
                val lower = redactedMessage.lowercase()
                if (lower.contains("api_key") || lower.contains("api key") ||
                    lower.contains("permission") || lower.contains("unauthenticated") ||
                    lower.contains("credential") || lower.contains("not valid") ||
                    lower.contains("invalid key")
                ) {
                    GeminiErrorType.INVALID_API_KEY
                } else if (lower.contains("quota") || lower.contains("rate")) {
                    GeminiErrorType.RATE_LIMITED
                } else {
                    GeminiErrorType.UNKNOWN_ERROR
                }
            }
            else -> GeminiErrorType.UNKNOWN_ERROR
        }

        val userFriendly = if (redactedMessage.isNotBlank()) redactedMessage else "HTTP $code"
        return GeminiErrorDetails(type, code, redactedMessage, userFriendly)
    }
}

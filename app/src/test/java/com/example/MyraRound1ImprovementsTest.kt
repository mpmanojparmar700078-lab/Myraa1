package com.example

import com.example.brain.ConversationContext
import com.example.brain.PrivacyFilter
import com.example.brain.TopicManager
import com.example.models.ApiKeyStatus
import com.example.models.ConversationMessage
import com.example.models.IntentType
import com.example.models.MessageRole
import com.example.models.ParsedIntent
import com.example.models.RequestState
import com.example.models.TopicRecord
import com.example.models.TopicStatus
import com.example.services.GeminiErrorType
import com.example.services.GeminiService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MyraRound1ImprovementsTest {

    @Test
    fun testPrivacyFilter_RedactsUrlKeysAndBearerTokens() {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.6-flash:generateContent?key=AIzaSySecret1234567890abcdef"
        assertTrue(PrivacyFilter.isSensitive(url))
        val redactedUrl = PrivacyFilter.redactSensitive(url)
        assertFalse("Raw key must not remain in URL: $redactedUrl", redactedUrl.contains("AIzaSySecret"))
        assertTrue("Redacted marker expected: $redactedUrl", redactedUrl.contains("key=[REDACTED]"))

        val authHeader = "Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.abc123.def456"
        assertTrue(PrivacyFilter.isSensitive(authHeader))
        val redactedHeader = PrivacyFilter.redactSensitive(authHeader)
        assertFalse("Bearer token must not remain: $redactedHeader", redactedHeader.contains("eyJhbGci"))
        assertTrue("Bearer marker expected: $redactedHeader", redactedHeader.contains("Bearer [REDACTED]"))
    }

    @Test
    fun testGeminiService_ErrorClassification_Distinguishes400BadRequestFromInvalidKey() {
        val service = GeminiService { "test-key" }

        val badReq = service.parseErrorResponse(
            400,
            """{"error":{"message":"Invalid JSON payload received. Unknown name 'foo'."}}"""
        )
        assertEquals(GeminiErrorType.UNKNOWN_ERROR, badReq.type)

        val badKey400 = service.parseErrorResponse(
            400,
            """{"error":{"message":"API key not valid. Please pass a valid API key."}}"""
        )
        assertEquals(GeminiErrorType.INVALID_API_KEY, badKey400.type)

        val unauth401 = service.parseErrorResponse(401, """{"error":{"message":"Unauthorized"}}""")
        assertEquals(GeminiErrorType.INVALID_API_KEY, unauth401.type)

        val forbidden403 = service.parseErrorResponse(403, """{"error":{"message":"Permission denied"}}""")
        assertEquals(GeminiErrorType.INVALID_API_KEY, forbidden403.type)

        val notFound404 = service.parseErrorResponse(404, """{"error":{"message":"Model not found"}}""")
        assertEquals(GeminiErrorType.MODEL_NOT_FOUND, notFound404.type)

        val rate429 = service.parseErrorResponse(429, """{"error":{"message":"Quota exceeded"}}""")
        assertEquals(GeminiErrorType.RATE_LIMITED, rate429.type)

        val server503 = service.parseErrorResponse(503, """{"error":{"message":"Service unavailable"}}""")
        assertEquals(GeminiErrorType.SERVER_ERROR, server503.type)
    }

    @Test
    fun testGeminiService_ErrorRedactsLeakedKeyInMessage() {
        val service = GeminiService { "test-key" }
        val details = service.parseErrorResponse(
            403,
            """{"error":{"message":"Denied for https://example.com?key=AIzaSyLeakyKey1234567890"}}"""
        )
        assertFalse("Leaked key must be redacted", details.userFriendlyMessage.contains("AIzaSyLeakyKey"))
        assertFalse("Raw message must also be redacted", details.rawMessage.contains("AIzaSyLeakyKey"))
    }

    @Test
    fun testGeminiService_ExtractsMultiPartAndSkipsThoughtParts() {
        val service = GeminiService { "test-key" }
        val text = service.joinResponseParts(
            listOf(
                Pair("internal reasoning...", true),
                Pair("Hello from Myra!", false),
                Pair("", false),
                Pair("How can I help?", false)
            )
        )
        assertFalse("Thought part must be ignored", text.contains("internal reasoning"))
        assertEquals("Hello from Myra!\nHow can I help?", text)
    }

    @Test
    fun testGeminiService_ApiKeyStatusNotConfiguredAndReset() {
        var key = ""
        val service = GeminiService { key }
        assertEquals(ApiKeyStatus.NOT_CONFIGURED, service.getApiKeyStatus())
        assertFalse(service.isConfigured())

        key = "valid_looking_key_value"
        assertEquals(ApiKeyStatus.CONFIGURED, service.getApiKeyStatus())
        assertTrue(service.isConfigured())

        service.resetKeyValidationState()
        assertEquals(ApiKeyStatus.CONFIGURED, service.getApiKeyStatus())
    }

    @Test
    fun testConversationContext_HydrationRestoresMessagesAndTopicsAcrossRestart() {
        val persistedTopics = listOf(
            TopicRecord(
                topicId = TopicManager.TOPIC_YOUTUBE,
                topicLabel = "YouTube वीडियो प्लेबैक (YouTube Playback)",
                createdAt = 1000L,
                lastActiveAt = 2000L,
                topicStatus = TopicStatus.PAUSED
            ),
            TopicRecord(
                topicId = TopicManager.TOPIC_MYRA_DEV,
                topicLabel = "Myra विकास और सोर्स कोड (Myra Development)",
                createdAt = 3000L,
                lastActiveAt = 4000L,
                topicStatus = TopicStatus.ACTIVE
            )
        )
        val persistedMessages = listOf(
            ConversationMessage(
                messageId = "m1",
                timestamp = 1500L,
                role = MessageRole.USER,
                rawText = "youtube par desi gamer ka video play kro",
                normalizedText = "youtube par desi gamer ka video play kro",
                intent = IntentType.SEARCH_AND_PLAY,
                topicId = TopicManager.TOPIC_YOUTUBE
            ),
            ConversationMessage(
                messageId = "m2",
                timestamp = 1800L,
                role = MessageRole.ASSISTANT,
                rawText = "YouTube खोला जा रहा है।",
                normalizedText = "youtube खोला जा रहा है",
                intent = IntentType.SEARCH_AND_PLAY,
                topicId = TopicManager.TOPIC_YOUTUBE
            ),
            ConversationMessage(
                messageId = "m3",
                timestamp = 3500L,
                role = MessageRole.USER,
                rawText = "myra ke source code ke baare mein batao",
                normalizedText = "myra ke source code ke baare mein batao",
                intent = IntentType.QUESTION,
                topicId = TopicManager.TOPIC_MYRA_DEV
            )
        )

        val freshContext = ConversationContext()
        freshContext.hydrateFromPersistedHistory(persistedMessages, persistedTopics)

        assertEquals(TopicManager.TOPIC_MYRA_DEV, freshContext.topicManager.getActiveTopicId())
        assertEquals(TopicManager.TOPIC_YOUTUBE, freshContext.topicManager.getPreviousTopic()?.topicId)
        assertEquals("myra ke source code ke baare mein batao", freshContext.lastUserMessage)
        assertEquals("YouTube खोला जा रहा है।", freshContext.lastAssistantMessage)

        val recallUser = freshContext.formatPreviousUserMessageResponse()
        assertTrue("Expected recalled YouTube message: $recallUser", recallUser.contains("youtube par desi gamer"))

        val recallTopic = freshContext.formatPreviousTopicResponse()
        assertTrue("Expected recalled YouTube topic: $recallTopic", recallTopic.contains("YouTube"))
    }

    @Test
    fun testConversationContext_UpdateLastUserMessageMetadata_NoDuplicates() {
        val context = ConversationContext()
        context.recordUserMessage("youtube par desi gamer ka video play kro")
        assertEquals(1, context.conversationHistory.size)

        context.updateLastUserMessageMetadata(
            message = "youtube par desi gamer ka video play kro",
            intent = IntentType.SEARCH_AND_PLAY,
            topicId = TopicManager.TOPIC_YOUTUBE
        )

        assertEquals("Must not duplicate user message on metadata update", 1, context.conversationHistory.size)
        val msg = context.conversationHistory.first()
        assertEquals(IntentType.SEARCH_AND_PLAY, msg.intent)
        assertEquals(TopicManager.TOPIC_YOUTUBE, msg.topicId)
    }

    @Test
    fun testTopicLinkedRequestAssociation_WorksForTopicStatusLookup() {
        val context = ConversationContext()
        val cmd = "youtube par desi gamer ka video play kro"
        context.recordUserMessage(cmd)
        val topicId = context.topicManager.getActiveTopicId()
        assertEquals(TopicManager.TOPIC_YOUTUBE, topicId)

        context.recordNewRequest(
            requestId = 99L,
            rawCommand = cmd,
            normalizedCommand = cmd,
            intent = ParsedIntent(type = IntentType.SEARCH_AND_PLAY, app = "YouTube", query = "desi gamer"),
            targetApp = "YouTube",
            query = "desi gamer",
            plannedActions = listOf("OPEN_YOUTUBE", "SEARCH_QUERY"),
            topicId = topicId
        )
        context.updateRequestState(99L, RequestState.PARTIAL_SUCCESS)

        // Switch topic to something else
        context.recordUserMessage("myra ke source code ke baare mein batao")
        assertEquals(TopicManager.TOPIC_MYRA_DEV, context.topicManager.getActiveTopicId())

        // Earlier YouTube request MUST still be retrievable by topicId!
        val found = context.recentRequestContext.findRequestByTopic(TopicManager.TOPIC_YOUTUBE)
        assertNotNull("Expected YouTube request to remain linked to TOPIC_YOUTUBE", found)
        assertEquals(99L, found?.requestId)
        assertEquals(RequestState.PARTIAL_SUCCESS, found?.currentState)
    }
}

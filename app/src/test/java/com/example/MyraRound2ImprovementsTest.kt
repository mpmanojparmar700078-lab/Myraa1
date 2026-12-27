package com.example

import com.example.brain.ConversationContext
import com.example.brain.MyraCore
import com.example.brain.MyraResponseEngine
import com.example.brain.RecentRequestContext
import com.example.brain.TopicManager
import com.example.models.ActionResult
import com.example.models.ApiKeyStatus
import com.example.models.DetailedExecutionResult
import com.example.models.ExecutionStatus
import com.example.models.IntentType
import com.example.models.MessageCategory
import com.example.models.ParsedCommand
import com.example.models.ParsedIntent
import com.example.models.RequestResult
import com.example.models.RequestState
import com.example.models.TopicRecord
import com.example.models.TopicStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MyraRound2ImprovementsTest {

    @Test
    fun testComputeExecutionStatus_TruthfulPartialSuccessAndCancelled() {
        val unverifiedPartial = ActionResult(success = false, partial = true, isVerified = false, message = "partial")
        assertEquals(
            ExecutionStatus.PARTIAL_SUCCESS,
            MyraCore.computeExecutionStatus(RequestState.PARTIAL_SUCCESS, unverifiedPartial)
        )

        val searchStarted = ActionResult(success = true, partial = true, isVerified = false, message = "started")
        assertEquals(
            ExecutionStatus.PARTIAL_SUCCESS,
            MyraCore.computeExecutionStatus(RequestState.ACTION_STARTED, searchStarted)
        )

        val cancelled = ActionResult(success = false, isVerified = false, message = "cancelled")
        assertEquals(
            ExecutionStatus.CANCELLED,
            MyraCore.computeExecutionStatus(RequestState.CANCELLED, cancelled)
        )

        val verified = ActionResult(success = true, isVerified = true, message = "ok")
        assertEquals(
            ExecutionStatus.SUCCESS,
            MyraCore.computeExecutionStatus(RequestState.SUCCESS, verified)
        )

        val failed = ActionResult(success = false, isVerified = false, message = "failed")
        assertEquals(
            ExecutionStatus.FAILED,
            MyraCore.computeExecutionStatus(RequestState.FAILED, failed)
        )
    }

    @Test
    fun testConversationContext_MarkFailedAndMisinterpreted_BoundExecutionHistory() {
        val ctx = ConversationContext()
        val intent = ParsedIntent(type = IntentType.OPEN_APP, app = "Chrome")
        ctx.recordNewRequest(
            requestId = 1L,
            rawCommand = "chrome kholo",
            normalizedCommand = "chrome kholo",
            intent = intent,
            targetApp = "chrome",
            query = null,
            plannedActions = listOf("OPEN_APP")
        )

        repeat(20) {
            ctx.markLastRequestFailed("failure #$it")
            ctx.markLastRequestMisinterpreted("correction #$it")
        }

        assertTrue("executionHistory must stay bounded to 30", ctx.executionHistory.size <= 30)
        assertEquals(ExecutionStatus.FAILED, ctx.lastFailure?.finalStatus)
        assertTrue(ctx.lastFailure?.wasMisinterpreted == true)
    }

    @Test
    fun testRecentRequestContext_ClearHistoryAlsoClearsStructuredHistory() {
        val recent = RecentRequestContext()
        recent.recordStructuredRequest(
            requestId = 42L,
            rawUserMessage = "open chrome",
            normalizedMessage = "open chrome",
            parsedCommand = ParsedCommand(
                rawText = "open chrome",
                normalizedText = "open chrome",
                intent = IntentType.OPEN_APP,
                targetApp = "Chrome"
            )
        )
        assertTrue(recent.formatLastExecutionReport().contains("Chrome"))

        recent.clearHistory()
        assertFalse(recent.formatLastExecutionReport().contains("Chrome"))
        assertTrue(recent.formatLastExecutionReport().contains("कोई एक्शन निष्पादित नहीं"))
    }

    @Test
    fun testRecentRequestContext_FailureExplanationTargetsActualFailedRequest() {
        val recent = RecentRequestContext()
        val intent1 = ParsedIntent(type = IntentType.OPEN_APP, app = "YouTube")
        recent.recordNewRequest(1L, "youtube kholo", "youtube kholo", intent1, "youtube", null)
        recent.updateRequestState(
            1L,
            RequestState.FAILED,
            RequestResult(1L, RequestState.FAILED, "Failed", failureReason = "Accessibility inactive")
        )

        val intent2 = ParsedIntent(type = IntentType.OPEN_APP, app = "Settings")
        recent.recordNewRequest(2L, "settings kholo", "settings kholo", intent2, "settings", null)
        recent.updateRequestState(
            2L,
            RequestState.SUCCESS,
            RequestResult(2L, RequestState.SUCCESS, "Opened", isVerified = true)
        )

        val explanation = recent.formatLastFailureExplanation()
        assertTrue("Should explain the actual failed request", explanation.contains("Accessibility inactive"))
    }

    @Test
    fun testResponseEngine_NonYouTubePartialSuccessDoesNotClaimYouTube() {
        val engine = MyraResponseEngine()
        val result = DetailedExecutionResult(
            requestId = 99L,
            userCommand = "chrome me google kholo",
            intent = ParsedIntent(type = IntentType.OPEN_PAGE, app = "Chrome", query = "google.com"),
            target = "Chrome",
            currentState = RequestState.PARTIAL_SUCCESS,
            finalStatus = ExecutionStatus.PARTIAL_SUCCESS,
            verificationStatus = false,
            summary = "Chrome खोलने का अनुरोध भेजा गया, लेकिन सत्यापन अधूरा रहा।"
        )

        val response = engine.generateActionResultResponse(result, requestId = 99L)
        assertFalse("Must not mention YouTube for Chrome partial success", response.text.contains("YouTube"))
        assertTrue(response.text.contains("Chrome"))
    }

    @Test
    fun testResponseEngine_DistinguishesInvalidFromMissingApiKey() {
        val invalidEngine = MyraResponseEngine(apiKeyStatusProvider = { ApiKeyStatus.INVALID })
        val missingEngine = MyraResponseEngine(apiKeyStatusProvider = { ApiKeyStatus.NOT_CONFIGURED })
        val ctx = ConversationContext()

        val invalidResp = invalidEngine.generateResponse(
            category = MessageCategory.GREETING,
            intent = ParsedIntent(type = IntentType.GREETING),
            context = ctx
        )
        val missingResp = missingEngine.generateResponse(
            category = MessageCategory.GREETING,
            intent = ParsedIntent(type = IntentType.GREETING),
            context = ctx
        )

        assertTrue(invalidResp.text.contains("invalid", ignoreCase = true) || invalidResp.text.contains("अमान्य"))
        assertTrue(missingResp.text.contains("कॉन्फ़िगर नहीं"))
    }

    @Test
    fun testTopicManager_RestoreTopicsPreservesActiveAndGeneral() {
        val manager = TopicManager()
        val ytTopic = TopicRecord(
            topicId = TopicManager.TOPIC_YOUTUBE,
            topicLabel = "YouTube वीडियो प्लेबैक",
            lastActiveAt = 2000L,
            topicStatus = TopicStatus.ACTIVE
        )
        manager.restoreTopics(listOf(ytTopic))

        assertEquals(TopicManager.TOPIC_YOUTUBE, manager.getActiveTopicId())
        assertTrue(manager.getTopic(TopicManager.TOPIC_GENERAL) != null)
    }
}

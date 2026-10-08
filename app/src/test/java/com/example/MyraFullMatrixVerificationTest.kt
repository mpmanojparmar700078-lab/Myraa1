package com.example

import com.example.accessibility.YouTubeResultAnalyzer
import com.example.brain.CommandEncoder
import com.example.brain.ConversationContext
import com.example.brain.IntentClassifier
import com.example.brain.MyraResponseEngine
import com.example.brain.RecentRequestContext
import com.example.brain.TextNormalizer
import com.example.models.ApiKeyStatus
import com.example.models.ContextReferenceType
import com.example.models.ExecutionStatus
import com.example.models.IntentType
import com.example.models.MessageCategory
import com.example.models.ParsedIntent
import com.example.models.RequestResult
import com.example.models.RequestState
import com.example.models.ScreenNodeInfo
import com.example.services.LocalCommandParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MyraFullMatrixVerificationTest {

    private val parser = LocalCommandParser()
    private val responseEngine = MyraResponseEngine(apiKeyStatusProvider = { ApiKeyStatus.NOT_CONFIGURED })
    private val youTubeAnalyzer = YouTubeResultAnalyzer()
    private val genericCapabilityText = "मैं आपकी डिवाइस पर ऐप्स खोलने, सर्च करने और टास्क ऑटोमेट करने में मदद कर सकती हूँ"

    // ------------------------------------------------------------------------
    // Scenario 1: YouTube Search & Play Query Extraction
    // "youtube par desi gamer ka video play kro"
    // ------------------------------------------------------------------------
    @Test
    fun testScenario01_YouTubeSearchAndPlayQueryExtraction() {
        val raw = "youtube par desi gamer ka video play kro"
        val parsed = parser.parse(raw)

        assertTrue(parsed.handled)
        assertNotNull(parsed.intent)
        assertEquals(IntentType.SEARCH_AND_PLAY, parsed.intent?.type)
        assertEquals("youtube", parsed.intent?.app?.lowercase())
        assertEquals("desi gamer", parsed.intent?.query?.trim()?.lowercase())

        val norm = TextNormalizer.normalize(raw)
        val classification = IntentClassifier.classify(norm, raw)
        val encoded = CommandEncoder.encode(raw, norm, classification)
        assertEquals("YouTube", encoded.targetApp)
        assertEquals("desi gamer", encoded.query)
    }

    // ------------------------------------------------------------------------
    // Scenario 2: Execution Truth - Planned/Starting Not Equal Success
    // ------------------------------------------------------------------------
    @Test
    fun testScenario02_ExecutionTruth_PlannedNotSuccess() {
        val recentContext = RecentRequestContext()
        val raw = "youtube par desi gamer ka video play kro"
        val norm = TextNormalizer.normalize(raw)
        val encoded = CommandEncoder.encode(raw, norm, IntentClassifier.classify(norm, raw))

        val record = recentContext.recordStructuredRequest(101L, raw, norm, encoded)
        // Must start in PLANNED, never falsely reported as SUCCESS
        assertEquals(ExecutionStatus.PLANNED, record.executionStatus)
        assertFalse(record.verificationResult)

        // When partial (e.g. accessibility disabled or playback not yet verified)
        recentContext.updateStructuredExecutionStatus(101L, ExecutionStatus.PARTIAL_SUCCESS, isVerified = false, finalResult = "Accessibility service inactive")
        val currentRecord = recentContext.getLastStructuredRecord()
        assertNotNull(currentRecord)
        assertEquals(ExecutionStatus.PARTIAL_SUCCESS, currentRecord?.executionStatus)
        assertFalse(currentRecord?.verificationResult == true)

        val report = recentContext.formatLastExecutionReport()
        assertFalse("Must not claim full success", report.contains("काम पूरा और सत्यापित हुआ"))
        assertTrue("Must mention partial or verification incomplete", report.contains("सत्यापन") || report.contains("अधूरा") || report.contains("सफल नहीं"))
    }

    // ------------------------------------------------------------------------
    // Scenario 3: YouTube Playback Verification via YouTubeResultAnalyzer
    // ------------------------------------------------------------------------
    @Test
    fun testScenario03_YouTubePlaybackVerification() {
        // Nodes without pause button -> playback not started
        val nodesBrowsing = listOf(
            ScreenNodeInfo(text = "Desi Gamer", contentDescription = "Desi Gamer video thumbnail", isClickable = true)
        )
        assertFalse(youTubeAnalyzer.verifyPlaybackStarted(nodesBrowsing))

        // Nodes with active pause button -> playback started
        val nodesPlaying = listOf(
            ScreenNodeInfo(text = "Pause", contentDescription = "Pause video", resourceId = "com.google.android.youtube:id/pause_button", isClickable = true)
        )
        assertTrue(youTubeAnalyzer.verifyPlaybackStarted(nodesPlaying))
    }

    // ------------------------------------------------------------------------
    // Scenario 4: "tumne kya kiya" -> Reports last execution
    // ------------------------------------------------------------------------
    @Test
    fun testScenario04_TumneKyaKiya() {
        val raw = "tumne kya kiya"
        val parsed = parser.parse(raw)
        assertTrue(parsed.handled)
        assertEquals(IntentType.REPORT_LAST_EXECUTION, parsed.intent?.type)
        assertEquals(MessageCategory.EXECUTION_STATUS, parsed.category)

        val recentContext = RecentRequestContext()
        val cmd = "youtube par desi gamer ka video play kro"
        recentContext.recordNewRequest(
            requestId = 1L,
            rawCommand = cmd,
            normalizedCommand = TextNormalizer.normalize(cmd),
            intent = ParsedIntent(type = IntentType.SEARCH_AND_PLAY, app = "YouTube", query = "desi gamer"),
            targetApp = "YouTube",
            query = "desi gamer"
        )
        recentContext.updateRequestState(
            requestId = 1L,
            state = RequestState.SUCCESS,
            result = RequestResult(requestId = 1L, state = RequestState.SUCCESS, summary = "YouTube playback verified", isVerified = true)
        )

        val report = recentContext.formatLastExecutionReport()
        assertTrue("Must report YouTube execution: $report", report.contains("YouTube", ignoreCase = true))
    }

    // ------------------------------------------------------------------------
    // Scenario 5: "mene kya bola" / "mene kya bola tha" -> Recall message
    // ------------------------------------------------------------------------
    @Test
    fun testScenario05_MeneKyaBola() {
        val context = ConversationContext()
        context.recordUserMessage("hii")
        context.recordAssistantResponse("नमस्ते! मैं यहाँ हूँ।", intent = IntentType.GREETING)
        context.recordUserMessage("tum kon ho")
        context.recordAssistantResponse("मैं Myra हूँ।", intent = IntentType.IDENTITY_QUESTION)

        val raw = "mene kya bola"
        val parsed = parser.parse(raw)
        assertTrue(parsed.handled)
        assertTrue(parsed.intent?.type == IntentType.RECALL_RECENT_REQUESTS || parsed.intent?.type == IntentType.RECALL_REQUEST)

        context.recordUserMessage(raw)
        val recallReply = context.formatPreviousUserMessageResponse()
        assertTrue("Must recall 'tum kon ho': $recallReply", recallReply.contains("tum kon ho"))
        assertFalse("Must not say no command", recallReply.contains("कोई कमांड रिकॉर्ड नहीं"))
    }

    // ------------------------------------------------------------------------
    // Scenario 6: "mene kya pucha" -> Recall previous question
    // ------------------------------------------------------------------------
    @Test
    fun testScenario06_MeneKyaPucha() {
        val context = ConversationContext()
        context.recordUserMessage("api key lgi ya nhi")
        context.recordAssistantResponse("नहीं, API key configured नहीं है।", intent = IntentType.API_KEY_STATUS_QUERY)

        val raw = "mene kya pucha"
        val parsed = parser.parse(raw)
        assertTrue(parsed.handled)
        assertEquals(IntentType.CONTEXT_QUERY, parsed.intent?.type)

        context.recordUserMessage(raw)
        val puchaReply = context.formatPreviousUserQuestionResponse()
        assertTrue("Must recall 'api key lgi ya nhi': $puchaReply", puchaReply.contains("api key lgi ya nhi"))
    }

    // ------------------------------------------------------------------------
    // Scenario 7: "maine tumse kya karne ko bola" -> Recall command
    // ------------------------------------------------------------------------
    @Test
    fun testScenario07_MaineTumseKyaKarneKoBola() {
        val raw = "maine tumse kya karne ko bola"
        val parsed = parser.parse(raw)
        assertTrue(parsed.handled)
        assertTrue(parsed.intent?.type == IntentType.RECALL_RECENT_REQUESTS || parsed.intent?.type == IntentType.RECALL_REQUEST)

        val norm = TextNormalizer.normalize(raw)
        val classification = IntentClassifier.classify(norm, raw)
        assertEquals(IntentType.RECALL_REQUEST, classification.intent)

        val recentContext = RecentRequestContext()
        val cmd = "youtube par desi gamer ka video play kro"
        recentContext.recordNewRequest(1L, cmd, TextNormalizer.normalize(cmd), ParsedIntent(type = IntentType.SEARCH_AND_PLAY), "YouTube", "desi gamer")
        val recallMsg = recentContext.formatRecallMessage()
        assertTrue(recallMsg.contains(cmd))
    }

    // ------------------------------------------------------------------------
    // Scenario 8: "meri last request kya thi" -> Recall last request
    // ------------------------------------------------------------------------
    @Test
    fun testScenario08_MeriLastRequestKyaThi() {
        val raw = "meri last request kya thi"
        val parsed = parser.parse(raw)
        assertTrue(parsed.handled)
        assertTrue(parsed.intent?.type == IntentType.RECALL_RECENT_REQUESTS || parsed.intent?.type == IntentType.RECALL_REQUEST)

        val norm = TextNormalizer.normalize(raw)
        val classification = IntentClassifier.classify(norm, raw)
        assertEquals(IntentType.RECALL_REQUEST, classification.intent)
    }

    // ------------------------------------------------------------------------
    // Scenario 9: Failure Feedback ("nahi hua", "ye nahi hua", "kaam nahi kiya", "video play nahi hua", "tumse nahi hua")
    // ------------------------------------------------------------------------
    @Test
    fun testScenario09_FailureFeedbackVariants() {
        val failureInputs = listOf(
            "nahi hua", "nhi hua", "ye nahi hua", "kaam nahi kiya",
            "video play nahi hua", "tumse nahi hua", "kuch nahi hua"
        )
        for (input in failureInputs) {
            val parsed = parser.parse(input)
            assertTrue("Failed for: $input", parsed.handled)
            assertEquals("Wrong category for: $input", MessageCategory.FAILURE_FEEDBACK, parsed.category)

            val norm = TextNormalizer.normalize(input)
            val classification = IntentClassifier.classify(norm, input)
            assertEquals("Wrong intent for: $input", IntentType.FAILURE_FEEDBACK, classification.intent)
        }
    }

    // ------------------------------------------------------------------------
    // Scenario 10: "kyu nahi hua" / "usme kya problem aayi" -> Explain Failure
    // ------------------------------------------------------------------------
    @Test
    fun testScenario10_ExplainFailureVariants() {
        val explainInputs = listOf(
            "kyu nahi hua", "kyun nahi hua", "usme kya problem aayi",
            "kya dikkat aayi", "problem kya thi"
        )
        for (input in explainInputs) {
            val parsed = parser.parse(input)
            assertTrue("Failed for: $input", parsed.handled)
            assertEquals("Wrong intent for: $input", IntentType.EXPLAIN_LAST_FAILURE, parsed.intent?.type)

            val norm = TextNormalizer.normalize(input)
            val classification = IntentClassifier.classify(norm, input)
            assertEquals("Wrong classification for: $input", IntentType.EXPLAIN_LAST_FAILURE, classification.intent)
        }
    }

    // ------------------------------------------------------------------------
    // Scenario 11: Retry Request ("dobara karo", "phir se karo", "retry karo", "ek baar aur try karo", "wahi dobara karo")
    // ------------------------------------------------------------------------
    @Test
    fun testScenario11_RetryRequestVariants() {
        val retryInputs = listOf(
            "dobara karo", "phir se karo", "retry karo", "ek baar aur try karo", "wahi dobara karo"
        )
        for (input in retryInputs) {
            val parsed = parser.parse(input)
            assertTrue("Failed for: $input", parsed.handled)
            assertEquals("Wrong intent for: $input", IntentType.RETRY_LAST_REQUEST, parsed.intent?.type)

            val norm = TextNormalizer.normalize(input)
            val classification = IntentClassifier.classify(norm, input)
            assertEquals("Wrong classification for: $input", IntentType.RETRY_REQUEST, classification.intent)
        }
    }

    // ------------------------------------------------------------------------
    // Scenario 12: Cancellation ("cancel karo", "rok do", "stop")
    // ------------------------------------------------------------------------
    @Test
    fun testScenario12_CancelRequestVariants() {
        val cancelInputs = listOf("cancel karo", "rok do", "stop", "ruk jao", "rehne do")
        for (input in cancelInputs) {
            val parsed = parser.parse(input)
            assertTrue("Failed for: $input", parsed.handled)
            assertEquals("Wrong intent for: $input", IntentType.CANCEL_REQUEST, parsed.intent?.type)

            val norm = TextNormalizer.normalize(input)
            val classification = IntentClassifier.classify(norm, input)
            assertEquals("Wrong classification for: $input", IntentType.CANCEL_REQUEST, classification.intent)
        }
    }

    // ------------------------------------------------------------------------
    // Scenario 13: Meta-instruction ("me chahta hu vo sare steps youtube par ho or vo tum khud kro")
    // ------------------------------------------------------------------------
    @Test
    fun testScenario13_MetaInstruction() {
        val raw = "me chahta hu vo sare steps youtube par ho or vo tum khud kro"
        val parsed = parser.parse(raw)
        assertTrue(parsed.handled)
        assertEquals(IntentType.META_INSTRUCTION, parsed.intent?.type)
        assertEquals(MessageCategory.META_INSTRUCTION, parsed.category)

        val norm = TextNormalizer.normalize(raw)
        val classification = IntentClassifier.classify(norm, raw)
        val cmd = CommandEncoder.encode(raw, norm, classification)
        assertEquals(IntentType.EXECUTION_PREFERENCE, cmd.intent)
        assertNull("Must never extract search query from meta instruction", cmd.query)
    }

    // ------------------------------------------------------------------------
    // Scenario 14: Numbered item reference ("1 wale me tumne kya kiya")
    // ------------------------------------------------------------------------
    @Test
    fun testScenario14_NumberedItemReference() {
        val raw = "1 wale me tumne kya kiya"
        val parsed = parser.parse(raw)
        assertTrue(parsed.handled)
        assertEquals(IntentType.REPORT_LAST_EXECUTION, parsed.intent?.type)
        assertEquals(1, parsed.intent?.targetIndex)

        val norm = TextNormalizer.normalize(raw)
        val classification = IntentClassifier.classify(norm, raw)
        val cmd = CommandEncoder.encode(raw, norm, classification)
        assertEquals(ContextReferenceType.REQUEST_INDEX, cmd.contextReference?.type)
        assertEquals(1, cmd.contextReference?.index)
    }

    // ------------------------------------------------------------------------
    // Scenario 15: Multiple actions in one command
    // "youtube par desi gamer ka video play kro aur chrome me free fire craftland kholo"
    // ------------------------------------------------------------------------
    @Test
    fun testScenario15_MultipleActionsInOneCommand() {
        val raw = "youtube par desi gamer ka video play kro aur chrome me free fire craftland kholo"
        val norm = TextNormalizer.normalize(raw)
        val classification = IntentClassifier.classify(norm, raw)
        val cmd = CommandEncoder.encode(raw, norm, classification)

        assertEquals(IntentType.ACTION_CHAIN, cmd.intent)
        assertEquals(2, cmd.subCommands.size)

        val sub1 = cmd.subCommands[0]
        assertEquals(IntentType.SEARCH_AND_PLAY, sub1.intent)
        assertEquals("YouTube", sub1.targetApp)
        assertEquals("desi gamer", sub1.query)

        val sub2 = cmd.subCommands[1]
        assertEquals("Chrome", sub2.targetApp)
    }

    // ------------------------------------------------------------------------
    // Scenario 16: Multiple actions execution status reporting
    // ------------------------------------------------------------------------
    @Test
    fun testScenario16_MultipleActionsStatusReporting() {
        val recentContext = RecentRequestContext()
        val cmd = "youtube par desi gamer ka video play kro aur chrome me free fire craftland kholo"
        val norm = TextNormalizer.normalize(cmd)
        val t1 = com.example.brain.RecordedTask(
            taskId = "task_1",
            rawCommand = "youtube par desi gamer ka video play kro",
            intent = ParsedIntent(type = IntentType.SEARCH_AND_PLAY),
            targetApp = "YouTube",
            query = "desi gamer",
            plannedActions = listOf("SEARCH_AND_PLAY"),
            state = RequestState.SUCCESS
        )
        val t2 = com.example.brain.RecordedTask(
            taskId = "task_2",
            rawCommand = "chrome me free fire craftland kholo",
            intent = ParsedIntent(type = IntentType.SEARCH),
            targetApp = "Chrome",
            query = "free fire craftland",
            plannedActions = listOf("OPEN_PAGE"),
            state = RequestState.SUCCESS
        )
        val req = recentContext.recordNewRequest(
            requestId = 200L,
            rawCommand = cmd,
            normalizedCommand = norm,
            intent = ParsedIntent(type = IntentType.MULTI_ACTION),
            targetApp = "Multiple",
            query = null,
            tasks = listOf(t1, t2)
        )

        val report = recentContext.formatLastExecutionReport()
        assertTrue("Must mention 2 tasks: $report", report.contains("2 काम थे") || report.contains("1.") && report.contains("2."))
    }

    // ------------------------------------------------------------------------
    // Scenario 17: "api key lgi ya nhi" -> API_KEY_STATUS_QUERY
    // ------------------------------------------------------------------------
    @Test
    fun testScenario17_ApiKeyStatusQuery() {
        val raw = "api key lgi ya nhi"
        val parsed = parser.parse(raw)
        assertTrue(parsed.handled)
        assertEquals(IntentType.API_KEY_STATUS_QUERY, parsed.intent?.type)

        val replyNotConfigured = responseEngine.generateApiKeyStatusResponse(ApiKeyStatus.NOT_CONFIGURED)
        assertTrue(replyNotConfigured.contains("नहीं") && replyNotConfigured.contains("API key"))
        assertFalse(replyNotConfigured.contains(genericCapabilityText))

        val replyConfigured = responseEngine.generateApiKeyStatusResponse(ApiKeyStatus.CONFIGURED)
        assertTrue(replyConfigured.contains("हाँ") && replyConfigured.contains("API key"))
    }

    // ------------------------------------------------------------------------
    // Scenario 18: "kyo" / "kyu" -> WHY_QUERY
    // ------------------------------------------------------------------------
    @Test
    fun testScenario18_WhyQuery() {
        val raw = "kyo"
        val parsed = parser.parse(raw)
        assertTrue(parsed.handled)
        assertEquals(IntentType.WHY_QUERY, parsed.intent?.type)

        val context = ConversationContext()
        context.recordUserMessage("api key lgi ya nhi")
        context.recordAssistantResponse("नहीं, API key configured नहीं है।", intent = IntentType.API_KEY_STATUS_QUERY)
        context.recordUserMessage(raw)

        val whyReply = responseEngine.generateWhyResponse(context, RecentRequestContext())
        assertTrue("Must explain why: $whyReply", whyReply.contains("क्योंकि") || whyReply.contains("API key"))
        assertFalse(whyReply.contains(genericCapabilityText))
    }

    // ------------------------------------------------------------------------
    // Scenario 19: "me kya bol rha hu or tum kya bol rhe ho" -> META_CONVERSATION
    // ------------------------------------------------------------------------
    @Test
    fun testScenario19_MetaConversation() {
        val raw = "me kya bol rha hu or tum kya bol rhe ho"
        val parsed = parser.parse(raw)
        assertTrue(parsed.handled)
        assertEquals(IntentType.META_CONVERSATION, parsed.intent?.type)

        val context = ConversationContext()
        context.recordUserMessage("api key lgi ya nhi")
        context.recordAssistantResponse("नहीं, API key configured नहीं है।", intent = IntentType.API_KEY_STATUS_QUERY)
        context.recordUserMessage(raw)

        val metaReply = responseEngine.generateMetaConversationResponse(context)
        assertFalse("Must never output generic capability slop", metaReply.contains(genericCapabilityText))
        assertTrue(metaReply.contains("बातचीत") || metaReply.contains("सवाल") || metaReply.contains("जवाब"))
    }

    // ------------------------------------------------------------------------
    // Scenario 20: "tum kon ho" -> IDENTITY_QUESTION
    // ------------------------------------------------------------------------
    @Test
    fun testScenario20_IdentityQuestion() {
        val raw = "tum kon ho"
        val parsed = parser.parse(raw)
        assertTrue(parsed.handled)
        assertEquals(IntentType.IDENTITY_QUESTION, parsed.intent?.type)

        val reply = responseEngine.generateIdentityResponse(300L)
        assertTrue(reply.text.contains("Myra"))
    }

    // ------------------------------------------------------------------------
    // Scenario 21: "hello" / "hii" -> GREETING
    // ------------------------------------------------------------------------
    @Test
    fun testScenario21_Greeting() {
        val raw = "hii"
        val parsed = parser.parse(raw)
        assertTrue(parsed.handled)
        assertEquals(IntentType.GREETING, parsed.intent?.type)

        // When API key is not configured, responseEngine honestly informs user without fabricating Gemini answer
        val replyNotConfigured = responseEngine.generateResponse(
            category = MessageCategory.GREETING,
            intent = ParsedIntent(type = IntentType.GREETING, category = MessageCategory.GREETING),
            context = ConversationContext(),
            requestId = 400L
        )
        assertTrue(replyNotConfigured.text.contains("API key") || replyNotConfigured.text.contains("Gemini"))

        // When API key is configured, greeting greets user warmly
        val configuredEngine = MyraResponseEngine(apiKeyStatusProvider = { ApiKeyStatus.CONFIGURED })
        val replyConfigured = configuredEngine.generateResponse(
            category = MessageCategory.GREETING,
            intent = ParsedIntent(type = IntentType.GREETING, category = MessageCategory.GREETING),
            context = ConversationContext(),
            requestId = 401L
        )
        assertTrue(replyConfigured.text.contains("नमस्ते") || replyConfigured.text.contains("Myra"))
    }

    // ------------------------------------------------------------------------
    // Scenario 22: "AI kya hota hai?" -> QUESTION / GENERAL_CONVERSATION
    // ------------------------------------------------------------------------
    @Test
    fun testScenario22_AIKyaHotaHai_ConversationalQuestion() {
        val raw = "AI kya hota hai?"
        val norm = TextNormalizer.normalize(raw)
        val classification = IntentClassifier.classify(norm, raw)
        assertTrue(
            classification.intent == IntentType.QUESTION ||
            classification.intent == IntentType.GENERAL_CONVERSATION ||
            classification.intent == IntentType.GENERAL_CHAT
        )
    }

    // ------------------------------------------------------------------------
    // Scenario 23: "tum kya kar sakti ho" -> QUESTION
    // ------------------------------------------------------------------------
    @Test
    fun testScenario23_TumKyaKarSaktiHo() {
        val raw = "tum kya kar sakti ho"
        val parsed = parser.parse(raw)
        assertTrue(parsed.handled)
        assertEquals(IntentType.QUESTION, parsed.intent?.type)
    }

    // ------------------------------------------------------------------------
    // Scenario 24: "maine ye nahi bola" / "maine search karne ko nahi bola tha" -> CORRECTION
    // ------------------------------------------------------------------------
    @Test
    fun testScenario24_Correction() {
        val raw1 = "maine ye nahi bola"
        val parsed1 = parser.parse(raw1)
        assertTrue(parsed1.handled)
        assertEquals(MessageCategory.CORRECTION, parsed1.category)

        val raw2 = "maine search karne ko nahi bola tha"
        val parsed2 = parser.parse(raw2)
        assertTrue(parsed2.handled)
        assertEquals(MessageCategory.CORRECTION, parsed2.category)
    }

    // ------------------------------------------------------------------------
    // Scenario 25: "tumhe kya yaad hai" -> MEMORY_QUERY
    // ------------------------------------------------------------------------
    @Test
    fun testScenario25_MemoryQuery() {
        val raw = "tumhe kya yaad hai"
        val parsed = parser.parse(raw)
        assertTrue(parsed.handled)
        assertEquals(IntentType.MEMORY_QUERY, parsed.intent?.type)
    }
}

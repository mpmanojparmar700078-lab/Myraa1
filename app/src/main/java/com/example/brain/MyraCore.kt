package com.example.brain

import android.content.Context
import android.util.Log
import com.example.accessibility.ScreenControlEngine
import com.example.accessibility.YouTubeResultAnalyzer
import com.example.data.MemoryRepository
import com.example.models.ActionResult
import com.example.models.ActionStep
import com.example.models.DecisionSource
import com.example.models.DetailedExecutionResult
import com.example.models.DiagnosticLog
import com.example.models.ExecutionDecision
import com.example.models.ExecutionStatus
import com.example.models.InstalledAppInfo
import com.example.models.IntentType
import com.example.models.MessageCategory
import com.example.models.ParsedIntent
import com.example.models.RequestResult
import com.example.models.RequestState
import com.example.platform.android.AppLauncher
import com.example.services.GeminiService
import com.example.services.LocalCommandParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class ExecutionResult(
    val replyText: String,
    val intent: ParsedIntent,
    val actionResult: ActionResult,
    val decisionSource: DecisionSource,
    val confidence: Float,
    val wasCancelled: Boolean = false,
    val overallStatus: RequestState = RequestState.SUCCESS,
    val verificationStatus: Boolean = false,
    val steps: List<com.example.models.ExecutionStep> = emptyList()
)

class MyraCore(
    private val context: Context,
    private val memoryRepository: MemoryRepository,
    private val appLauncher: AppLauncher,
    private val localCommandParser: LocalCommandParser,
    private val geminiService: GeminiService,
    private val screenControlEngine: ScreenControlEngine = ScreenControlEngine(),
    private val youTubeResultAnalyzer: YouTubeResultAnalyzer = YouTubeResultAnalyzer()
) {

    companion object {
        private const val TAG = "MyraCore"
        private const val MAX_LOOP_RETRIES = 3

        internal fun computeExecutionStatus(finalState: RequestState, result: ActionResult): ExecutionStatus {
            return when (finalState) {
                RequestState.SUCCESS, RequestState.REQUEST_SUCCEEDED, RequestState.ACTION_SUCCEEDED ->
                    if (result.isVerified || (result.success && !result.partial)) ExecutionStatus.SUCCESS else ExecutionStatus.PARTIAL_SUCCESS
                RequestState.PARTIAL_SUCCESS, RequestState.ACTION_STARTED -> ExecutionStatus.PARTIAL_SUCCESS
                RequestState.CANCELLED -> ExecutionStatus.CANCELLED
                RequestState.FAILED, RequestState.STEP_FAILED, RequestState.REQUEST_FAILED -> ExecutionStatus.FAILED
                else -> if (result.success && result.isVerified) {
                    ExecutionStatus.SUCCESS
                } else if (result.partial || result.success) {
                    ExecutionStatus.PARTIAL_SUCCESS
                } else {
                    ExecutionStatus.FAILED
                }
            }
        }
    }

    private val confidenceEngine = ConfidenceEngine()
    private val learningEngine = LearningEngine(memoryRepository, confidenceEngine)

    val resultReporter = ResultReporter()
    val responseEngine = MyraResponseEngine(resultReporter, apiKeyStatusProvider = { geminiService.getApiKeyStatus() })
    val conversationContext = ConversationContext()
    val recentRequestContext: RecentRequestContext get() = conversationContext.recentRequestContext

    private val currentRequestId = AtomicLong(0L)
    private val activeJob = AtomicReference<Job?>(null)

    // Anti-loop tracking: command -> consecutive failure count
    private val commandFailureTracker = ConcurrentHashMap<String, Int>()

    private val _diagnosticLogs = MutableStateFlow<List<DiagnosticLog>>(emptyList())
    val diagnosticLogs: StateFlow<List<DiagnosticLog>> = _diagnosticLogs.asStateFlow()

    fun logDiagnostic(tag: String, message: String) {
        Log.d(TAG, "[$tag] $message")
        val newLog = DiagnosticLog(tag = tag, message = message)
        val current = _diagnosticLogs.value.takeLast(40).toMutableList()
        current.add(newLog)
        _diagnosticLogs.value = current
    }

    fun setActiveJob(job: Job) {
        activeJob.getAndSet(job)?.cancel()
    }

    fun cancelActiveRequest() {
        activeJob.getAndSet(null)?.cancel()
        logDiagnostic("MYRA_CORE", "Active request cancelled by user.")
    }

    fun clearRuntimeState() {
        cancelActiveRequest()
        commandFailureTracker.clear()
        conversationContext.clear()
        logDiagnostic("MYRA_CORE", "Conversation context and runtime state cleared.")
    }

    suspend fun executeUserQuery(
        rawQuery: String,
        installedApps: List<InstalledAppInfo>,
        recentConversationContext: String
    ): ExecutionResult {
        val requestId = currentRequestId.incrementAndGet()
        logDiagnostic("MYRA_CORE", "Request #$requestId received: \"$rawQuery\"")

        val normalized = localCommandParser.normalizeText(rawQuery)

        // 0. Record user message to conversation history BEFORE anything else
        conversationContext.recordUserMessage(rawQuery, normalized)

        // 1. Anti-loop protection
        val previousFailures = commandFailureTracker[normalized] ?: 0
        if (previousFailures >= MAX_LOOP_RETRIES) {
            logDiagnostic("ANTI_LOOP", "Detected repeated failure ($previousFailures times) for command: '$normalized'. Halting loop.")
            val errorMsg = "मैंने यह एक्शन कई बार आज़माया लेकिन पूरा नहीं हो सका। कृपया स्क्रीन या परमिशन चेक करें।"
            conversationContext.recordAssistantResponse(errorMsg, intent = IntentType.UNKNOWN, relatedRequestId = requestId)
            return ExecutionResult(
                replyText = errorMsg,
                intent = ParsedIntent(type = IntentType.UNKNOWN),
                actionResult = ActionResult(success = false, message = errorMsg, error = "Anti-loop limit exceeded"),
                decisionSource = DecisionSource.LOCAL_PARSER,
                confidence = 0.0f
            )
        }

        try {
            // 2. Decide Execution Strategy
            val decision = planDecision(rawQuery, normalized, installedApps)
            logDiagnostic("DECISION", "Selected source: ${decision.source} (confidence: ${String.format("%.2f", decision.confidence)}) - ${decision.explanation}")

            // Update user message with classified intent and resolved topic (no duplicate record)
            val resolvedTopicId = conversationContext.topicManager.getActiveTopicId()
            conversationContext.updateLastUserMessageMetadata(rawQuery, decision.intent.type, resolvedTopicId)

            // 3. Local Context Questions & Direct Non-Action Intents
            when (decision.intent.type) {
                IntentType.API_KEY_STATUS_QUERY -> {
                    val status = geminiService.getApiKeyStatus()
                    val reply = responseEngine.generateApiKeyStatusResponse(status)
                    conversationContext.recordAssistantResponse(reply, intent = IntentType.API_KEY_STATUS_QUERY, relatedRequestId = requestId)
                    logDiagnostic("API_KEY_STATUS", "Reporting status: $reply")
                    return ExecutionResult(
                        replyText = reply,
                        intent = decision.intent,
                        actionResult = ActionResult(success = true, isVerified = true, message = reply),
                        decisionSource = DecisionSource.LOCAL_PARSER,
                        confidence = 1.0f
                    )
                }
                IntentType.CONTEXT_QUERY -> {
                    val reply = if (decision.intent.executionPreference == "assistant_response") {
                        conversationContext.formatPreviousAssistantMessageResponse()
                    } else {
                        conversationContext.formatPreviousUserQuestionResponse()
                    }
                    conversationContext.recordAssistantResponse(reply, intent = IntentType.CONTEXT_QUERY, relatedRequestId = requestId)
                    logDiagnostic("CONTEXT_QUERY", "Answering context query: $reply")
                    return ExecutionResult(
                        replyText = reply,
                        intent = decision.intent,
                        actionResult = ActionResult(success = true, isVerified = true, message = reply),
                        decisionSource = DecisionSource.LOCAL_PARSER,
                        confidence = 1.0f
                    )
                }
                IntentType.ASSISTANT_RECALL_QUERY -> {
                    val reply = conversationContext.formatPreviousAssistantMessageResponse()
                    conversationContext.recordAssistantResponse(reply, intent = IntentType.ASSISTANT_RECALL_QUERY, relatedRequestId = requestId)
                    logDiagnostic("ASSISTANT_RECALL", "Answering assistant recall query: $reply")
                    return ExecutionResult(
                        replyText = reply,
                        intent = decision.intent,
                        actionResult = ActionResult(success = true, isVerified = true, message = reply),
                        decisionSource = DecisionSource.LOCAL_PARSER,
                        confidence = 1.0f
                    )
                }
                IntentType.WHY_QUERY -> {
                    val reply = responseEngine.generateWhyResponse(conversationContext, recentRequestContext)
                    conversationContext.recordAssistantResponse(reply, intent = IntentType.WHY_QUERY, relatedRequestId = requestId)
                    logDiagnostic("WHY_QUERY", "Answering why query: $reply")
                    return ExecutionResult(
                        replyText = reply,
                        intent = decision.intent,
                        actionResult = ActionResult(success = true, isVerified = true, message = reply),
                        decisionSource = DecisionSource.LOCAL_PARSER,
                        confidence = 1.0f
                    )
                }
                IntentType.META_CONVERSATION -> {
                    val reply = responseEngine.generateMetaConversationResponse(conversationContext)
                    conversationContext.recordAssistantResponse(reply, intent = IntentType.META_CONVERSATION, relatedRequestId = requestId)
                    logDiagnostic("META_CONVERSATION", "Answering meta conversation: $reply")
                    return ExecutionResult(
                        replyText = reply,
                        intent = decision.intent,
                        actionResult = ActionResult(success = true, isVerified = true, message = reply),
                        decisionSource = DecisionSource.LOCAL_PARSER,
                        confidence = 1.0f
                    )
                }
                IntentType.RECALL_REQUEST, IntentType.RECALL_RECENT_REQUESTS, IntentType.RECALL_RECENT_REQUEST -> {
                    val isCommandSpecific = normalized.contains("karne ko") || normalized.contains("to do") || normalized.contains("command") || normalized.contains("request")
                    val recallReply = if (isCommandSpecific) {
                        val cmdRecall = recentRequestContext.formatRecallMessage()
                        if (cmdRecall.contains("कोई कमांड रिकॉर्ड नहीं") && conversationContext.hasUserMessages()) {
                            conversationContext.formatPreviousUserMessageResponse()
                        } else {
                            cmdRecall
                        }
                    } else {
                        conversationContext.formatPreviousUserMessageResponse()
                    }
                    conversationContext.recordAssistantResponse(recallReply, intent = decision.intent.type, relatedRequestId = requestId)
                    logDiagnostic("CONTEXT_QUERY", "Answering recall query: $recallReply")
                    return ExecutionResult(
                        replyText = recallReply,
                        intent = decision.intent,
                        actionResult = ActionResult(success = true, isVerified = true, message = recallReply),
                        decisionSource = DecisionSource.LOCAL_PARSER,
                        confidence = 1.0f
                    )
                }
                IntentType.TOPIC_QUERY -> {
                    val topicReply = if (normalized.contains("kis topic par baat kar rahe the") || normalized.contains("pehle wala topic kya tha") || normalized.contains("pichla topic")) {
                        conversationContext.formatPreviousTopicResponse()
                    } else if (normalized.contains("hum myra me kya kar rahe the") || normalized.contains("hum myra mein kya kar rahe the") || normalized.contains("myra me kya kar rahe the")) {
                        val devTopic = conversationContext.topicManager.getTopic(TopicManager.TOPIC_MYRA_DEV)
                        val devReq = recentRequestContext.findRequestByTopic(TopicManager.TOPIC_MYRA_DEV)
                        if (devReq != null) {
                            "हम Myra के विकास और सोर्स कोड पर चर्चा कर रहे थे। पिछला एक्शन था: \"${devReq.rawUserCommand}\"।"
                        } else if (devTopic != null) {
                            "हम Myra के विकास और आर्किटेक्चर/सोर्स कोड पर चर्चा कर रहे थे।"
                        } else {
                            "हम Myra Android AI Assistant के आर्किटेक्चर और फीचर्स पर काम कर रहे थे।"
                        }
                    } else {
                        conversationContext.formatPreviousTopicResponse()
                    }
                    conversationContext.recordAssistantResponse(topicReply, intent = decision.intent.type, relatedRequestId = requestId)
                    logDiagnostic("TOPIC_QUERY", "Answering topic query: $topicReply")
                    return ExecutionResult(
                        replyText = topicReply,
                        intent = decision.intent,
                        actionResult = ActionResult(success = true, isVerified = true, message = topicReply),
                        decisionSource = DecisionSource.LOCAL_PARSER,
                        confidence = 1.0f
                    )
                }
                IntentType.EXECUTION_STATUS_QUERY, IntentType.REPORT_LAST_EXECUTION -> {
                    val reportReply = if (decision.intent.targetIndex != null) {
                        recentRequestContext.formatExecutionReportForIndex(decision.intent.targetIndex)
                    } else if (normalized.contains("video") || normalized.contains("youtube") || normalized.contains("yt") || normalized.contains("वीडियो")) {
                        // Return to older topic or check specific target app request (e.g., "pehle wale video ka kya hua?")
                        val videoReq = recentRequestContext.findRequestByApp("youtube") ?: recentRequestContext.findRequestByTopic(TopicManager.TOPIC_YOUTUBE)
                        if (videoReq != null) {
                            recentRequestContext.formatReportForRequest(videoReq)
                        } else {
                            recentRequestContext.formatLastExecutionReport()
                        }
                    } else if (normalized.contains("craftland") || normalized.contains("free fire")) {
                        val ffReq = recentRequestContext.findRequestByTopic(TopicManager.TOPIC_FREE_FIRE)
                        if (ffReq != null) {
                            recentRequestContext.formatReportForRequest(ffReq)
                        } else {
                            recentRequestContext.formatLastExecutionReport()
                        }
                    } else if (normalized.contains("chrome") || normalized.contains("browser") || normalized.contains("website")) {
                        val chromeReq = recentRequestContext.findRequestByApp("chrome") ?: recentRequestContext.findRequestByTopic(TopicManager.TOPIC_BROWSER)
                        if (chromeReq != null) {
                            recentRequestContext.formatReportForRequest(chromeReq)
                        } else {
                            recentRequestContext.formatLastExecutionReport()
                        }
                    } else {
                        recentRequestContext.formatLastExecutionReport()
                    }
                    conversationContext.recordAssistantResponse(reportReply, intent = decision.intent.type, relatedRequestId = requestId)
                    logDiagnostic("CONTEXT_QUERY", "Answering status report: $reportReply")
                    return ExecutionResult(
                        replyText = reportReply,
                        intent = decision.intent,
                        actionResult = ActionResult(success = true, isVerified = true, message = reportReply),
                        decisionSource = DecisionSource.LOCAL_PARSER,
                        confidence = 1.0f
                    )
                }
                IntentType.EXPLAIN_LAST_FAILURE -> {
                    val explainReply = recentRequestContext.formatLastFailureExplanation()
                    conversationContext.recordAssistantResponse(explainReply, intent = decision.intent.type, relatedRequestId = requestId)
                    logDiagnostic("CONTEXT_QUERY", "Answering failure explanation: $explainReply")
                    return ExecutionResult(
                        replyText = explainReply,
                        intent = decision.intent,
                        actionResult = ActionResult(success = true, isVerified = true, message = explainReply),
                        decisionSource = DecisionSource.LOCAL_PARSER,
                        confidence = 1.0f
                    )
                }
                IntentType.RETRY_LAST_REQUEST -> {
                    val lastReq = recentRequestContext.getLastRequest()
                    if (lastReq != null) {
                        commandFailureTracker.remove(lastReq.normalizedCommand)
                        logDiagnostic("RETRY", "Retrying last command: \"${lastReq.rawUserCommand}\"")
                        return executeUserQuery(lastReq.rawUserCommand, installedApps, recentConversationContext)
                    } else {
                        val noCmdMsg = "दोहराने के लिए कोई पिछला एक्शन नहीं मिला।"
                        conversationContext.recordAssistantResponse(noCmdMsg, intent = decision.intent.type, relatedRequestId = requestId)
                        return ExecutionResult(
                            replyText = noCmdMsg,
                            intent = decision.intent,
                            actionResult = ActionResult(success = false, message = noCmdMsg),
                            decisionSource = DecisionSource.LOCAL_PARSER,
                            confidence = 1.0f
                        )
                    }
                }
                IntentType.REPORT_FAILURE -> {
                    val lastReq = recentRequestContext.getLastRequest()
                    conversationContext.markLastRequestFailed(rawQuery)
                    if (lastReq != null) {
                        learningEngine.recordCorrection(
                            userQuery = lastReq.rawUserCommand,
                            normalizedQuery = lastReq.normalizedCommand,
                            wrongIntentType = lastReq.intent.type.name,
                            userCorrection = "User reported failure: $rawQuery"
                        )
                    }
                    val feedbackReply = resultReporter.formatFailureFeedbackResponse(lastReq?.rawUserCommand)
                    conversationContext.recordAssistantResponse(feedbackReply, intent = decision.intent.type, relatedRequestId = requestId)
                    return ExecutionResult(
                        replyText = feedbackReply,
                        intent = decision.intent,
                        actionResult = ActionResult(success = true, isVerified = true, message = feedbackReply),
                        decisionSource = DecisionSource.LOCAL_PARSER,
                        confidence = 1.0f
                    )
                }
                IntentType.CORRECT_PREVIOUS_RESULT -> {
                    val lastReq = recentRequestContext.getLastRequest()
                    val correctionText = decision.intent.userCorrection ?: rawQuery
                    conversationContext.markLastRequestMisinterpreted(correctionText)
                    if (lastReq != null) {
                        learningEngine.recordCorrection(
                            userQuery = lastReq.rawUserCommand,
                            normalizedQuery = lastReq.normalizedCommand,
                            wrongIntentType = lastReq.intent.type.name,
                            userCorrection = correctionText
                        )
                    }
                    val corrReply = resultReporter.formatCorrectionResponse(correctionText)
                    conversationContext.recordAssistantResponse(corrReply, intent = decision.intent.type, relatedRequestId = requestId)
                    return ExecutionResult(
                        replyText = corrReply,
                        intent = decision.intent,
                        actionResult = ActionResult(success = true, isVerified = true, message = corrReply),
                        decisionSource = DecisionSource.LOCAL_PARSER,
                        confidence = 1.0f
                    )
                }
                IntentType.META_INSTRUCTION -> {
                    val prefKey = decision.intent.executionPreference ?: "PERFORM_STEPS_AUTOMATICALLY"
                    memoryRepository.setAssistantPreference(prefKey, "true")
                    val metaReply = resultReporter.formatMetaInstructionResponse(decision.intent.metaInstruction)
                    conversationContext.recordAssistantResponse(metaReply, intent = decision.intent.type, relatedRequestId = requestId)
                    conversationContext.recordNewRequest(
                        requestId = requestId,
                        rawCommand = rawQuery,
                        normalizedCommand = normalized,
                        intent = decision.intent,
                        targetApp = null,
                        query = null,
                        plannedActions = listOf("SET_EXECUTION_PREFERENCE"),
                        metaInstruction = decision.intent.metaInstruction,
                        topicId = resolvedTopicId
                    )
                    recentRequestContext.updateRequestState(
                        requestId = requestId,
                        state = RequestState.SUCCESS,
                        result = RequestResult(
                            requestId = requestId,
                            state = RequestState.SUCCESS,
                            summary = metaReply,
                            isVerified = true
                        )
                    )
                    return ExecutionResult(
                        replyText = metaReply,
                        intent = decision.intent,
                        actionResult = ActionResult(success = true, isVerified = true, message = metaReply),
                        decisionSource = DecisionSource.LOCAL_PARSER,
                        confidence = 1.0f
                    )
                }
                IntentType.CHALLENGE_REQUEST -> {
                    return executeChallengeWorkflow(requestId, rawQuery, normalized, decision.intent)
                }
                IntentType.CONFIRMATION, IntentType.DENIAL, IntentType.MEMORY_QUERY -> {
                    val cat = when (decision.intent.type) {
                        IntentType.CONFIRMATION -> MessageCategory.CONFIRMATION
                        IntentType.DENIAL -> MessageCategory.DENIAL
                        else -> MessageCategory.MEMORY_QUERY
                    }
                    val generated = responseEngine.generateResponse(
                        category = cat,
                        intent = decision.intent,
                        context = conversationContext,
                        requestId = requestId
                    )
                    logDiagnostic("CONVERSATION", "Direct response for category $cat: ${generated.text}")
                    conversationContext.recordAssistantResponse(generated.text, intent = decision.intent.type, relatedRequestId = requestId)
                    return ExecutionResult(
                        replyText = generated.text,
                        intent = decision.intent,
                        actionResult = ActionResult(success = true, isVerified = true, message = generated.text),
                        decisionSource = DecisionSource.LOCAL_PARSER,
                        confidence = 1.0f
                    )
                }
                IntentType.GREETING, IntentType.IDENTITY_QUESTION, IntentType.GENERAL_CONVERSATION, IntentType.GENERAL_CHAT, IntentType.QUESTION -> {
                    val cat = decision.intent.category.takeIf { it != MessageCategory.UNKNOWN } ?: when (decision.intent.type) {
                        IntentType.GREETING -> MessageCategory.GREETING
                        IntentType.IDENTITY_QUESTION -> MessageCategory.IDENTITY_QUESTION
                        IntentType.GENERAL_CONVERSATION -> MessageCategory.GENERAL_CONVERSATION
                        else -> MessageCategory.QUESTION
                    }
                    val isConfigured = geminiService.isConfigured()
                    val (replyText, decSource, aiSuccess, aiError) = if (isConfigured) {
                        val boundedContext = conversationContext.buildBoundedContext(rawQuery).ifBlank { recentConversationContext }
                        logDiagnostic("GEMINI_CHAT", "Routing conversational query '$rawQuery' to Gemini API...")
                        val aiResult = geminiService.generateResponseDetailed(rawQuery, boundedContext)
                        if (aiResult.isSuccess) {
                            logDiagnostic("GEMINI_CHAT", "Gemini succeeded via model=${aiResult.modelUsed}")
                        } else {
                            logDiagnostic("GEMINI_CHAT", "Gemini failed: ${aiResult.errorType}")
                        }
                        Quad(aiResult.text, DecisionSource.GEMINI, aiResult.isSuccess, aiResult.errorType?.name)
                    } else {
                        logDiagnostic("API_KEY_CHECK", "API key not configured for conversational intent ${decision.intent.type}.")
                        val generated = responseEngine.generateResponse(
                            category = cat,
                            intent = decision.intent,
                            context = conversationContext,
                            requestId = requestId
                        )
                        Quad(generated.text, DecisionSource.LOCAL_PARSER, false, "API_KEY_NOT_CONFIGURED")
                    }
                    conversationContext.recordAssistantResponse(replyText, intent = decision.intent.type, relatedRequestId = requestId)
                    return ExecutionResult(
                        replyText = replyText,
                        intent = decision.intent,
                        actionResult = ActionResult(
                            success = aiSuccess,
                            isVerified = aiSuccess,
                            message = replyText,
                            error = aiError
                        ),
                        decisionSource = decSource,
                        confidence = if (aiSuccess) 1.0f else 0.5f,
                        overallStatus = if (aiSuccess) RequestState.SUCCESS else RequestState.FAILED,
                        verificationStatus = aiSuccess
                    )
                }
                else -> { /* Proceed to normal execution */ }
            }

            // Record this request in RecentRequestContext
            val plannedActions = when (decision.intent.type) {
                IntentType.SEARCH_AND_PLAY -> listOf("OPEN_YOUTUBE", "SEARCH_QUERY", "SELECT_VIDEO", "VERIFY_PLAYBACK")
                IntentType.YOUTUBE_SEARCH -> listOf("OPEN_YOUTUBE", "SEARCH_QUERY")
                IntentType.OPEN_PAGE -> listOf("OPEN_BROWSER", "LOAD_URL")
                IntentType.MULTI_ACTION -> listOf("EXECUTE_SUBTASK_1", "EXECUTE_SUBTASK_2")
                else -> listOf("EXECUTE_ACTION")
            }

            val recordedTasks = if (decision.intent.type == IntentType.MULTI_ACTION) {
                val subIntents = decision.intent.subIntents.ifEmpty { decision.intent.actions }
                subIntents.mapIndexed { idx, sub ->
                    RecordedTask(
                        taskId = "task_${idx + 1}",
                        rawCommand = sub.query ?: sub.app ?: rawQuery,
                        intent = sub,
                        targetApp = sub.app,
                        query = sub.query,
                        plannedActions = if (sub.type == IntentType.SEARCH_AND_PLAY) listOf("OPEN_YOUTUBE", "SEARCH_QUERY", "SELECT_VIDEO", "VERIFY_PLAYBACK") else listOf("EXECUTE_ACTION")
                    )
                }
            } else {
                listOf(
                    RecordedTask(
                        taskId = "task_1",
                        rawCommand = rawQuery,
                        intent = decision.intent,
                        targetApp = decision.intent.app,
                        query = decision.intent.query,
                        plannedActions = plannedActions
                    )
                )
            }

            conversationContext.recordNewRequest(
                requestId = requestId,
                rawCommand = rawQuery,
                normalizedCommand = normalized,
                intent = decision.intent,
                targetApp = decision.intent.app,
                query = decision.intent.query,
                plannedActions = plannedActions,
                tasks = recordedTasks,
                topicId = resolvedTopicId
            )
            recentRequestContext.updateRequestState(requestId, RequestState.PLANNING)

            // 4. Execute according to decision
            recentRequestContext.updateRequestState(requestId, RequestState.EXECUTING)

            val result = if (confidenceEngine.isConfidentForLocalExecution(decision.confidence) || decision.source != DecisionSource.GEMINI_FALLBACK) {
                // Execute Locally! (NO GEMINI CALL)
                logDiagnostic("LOCAL_PLANNER", "Executing LOCALLY with no Gemini call needed.")
                executeIntentLocally(decision.intent, rawQuery, installedApps, recordedTasks)
            } else {
                // Gemini Fallback
                if (!memoryRepository.isGeminiFallbackEnabled()) {
                    logDiagnostic("GEMINI_FALLBACK", "Gemini fallback is disabled in settings.")
                    ActionResult(
                        success = false,
                        message = "ऑफ़लाइन मोड: मैं स्थानीय रूप से इस कमांड को विश्वास के साथ पूरा नहीं कर सकी। कृपया कमांड स्पष्ट करें या सेटिंग्स में जांचें।"
                    )
                } else {
                    logDiagnostic("GEMINI_FALLBACK", "Calling Gemini API fallback for reasoning...")
                    val boundedContext = conversationContext.buildBoundedContext(rawQuery).ifBlank { recentConversationContext }
                    val aiResult = geminiService.generateResponseDetailed(rawQuery, boundedContext)
                    logDiagnostic("GEMINI_FALLBACK", "Gemini returned (success=${aiResult.isSuccess}, model=${aiResult.modelUsed}): \"${aiResult.text.take(50)}...\"")
                    ActionResult(
                        success = aiResult.isSuccess,
                        isVerified = aiResult.isSuccess,
                        message = aiResult.text,
                        error = aiResult.errorType?.name
                    )
                }
            }

            // 5. Update anti-loop counters
            if (result.success && (result.isVerified || !result.partial)) {
                commandFailureTracker.remove(normalized)
            } else {
                commandFailureTracker[normalized] = previousFailures + 1
            }

            // 6. Verification & Final Request State Calculation
            val isSearchOnly = decision.intent.type == IntentType.YOUTUBE_SEARCH || decision.intent.type == IntentType.WEB_SEARCH
            val finalState = when {
                result.success && result.isVerified -> RequestState.SUCCESS
                result.partial -> RequestState.PARTIAL_SUCCESS
                decision.intent.type == IntentType.SEARCH_AND_PLAY && !result.isVerified -> RequestState.PARTIAL_SUCCESS
                result.success && isSearchOnly -> RequestState.ACTION_STARTED
                result.success -> RequestState.SUCCESS
                else -> RequestState.FAILED
            }

            val finalReply = result.message.ifBlank { decision.intent.responseText ?: "एक्शन पूरा किया गया।" }
            val reqResult = RequestResult(
                requestId = requestId,
                state = finalState,
                summary = finalReply,
                actionResults = result.stepResults,
                isVerified = result.isVerified,
                steps = result.executionSteps,
                isSearchOnlyStarted = isSearchOnly && result.success,
                failureReason = result.error ?: if (finalState == RequestState.PARTIAL_SUCCESS) "सत्यापन अधूरा रहा" else null
            )
            recentRequestContext.updateRequestState(
                requestId = requestId,
                state = finalState,
                result = reqResult,
                isSearchOnlyStarted = isSearchOnly && result.success
            )
            conversationContext.recordAssistantResponse(finalReply, intent = decision.intent.type, relatedRequestId = requestId)
            conversationContext.recordExecutionResult(
                DetailedExecutionResult(
                    requestId = requestId,
                    userCommand = rawQuery,
                    intent = decision.intent,
                    target = decision.intent.app ?: decision.intent.target ?: decision.intent.query,
                    currentState = finalState,
                    verificationStatus = result.isVerified,
                    finalStatus = computeExecutionStatus(finalState, result),
                    summary = finalReply,
                    failureReason = result.error
                )
            )

            logDiagnostic("VERIFIER", "Result state=$finalState, verified=${result.isVerified}: \"${finalReply.take(40)}\"")

            // 7. Learning Loop
            learningEngine.processCompletedRequest(
                userQuery = rawQuery,
                normalizedQuery = normalized,
                decision = decision,
                actionResult = result,
                screenSnapshot = screenControlEngine.getCurrentSnapshot(),
                isCancelled = false
            )

            return ExecutionResult(
                replyText = finalReply,
                intent = decision.intent,
                actionResult = result,
                decisionSource = decision.source,
                confidence = decision.confidence,
                overallStatus = finalState,
                verificationStatus = result.isVerified,
                steps = result.executionSteps
            )

        } catch (e: CancellationException) {
            logDiagnostic("MYRA_CORE", "Request #$requestId was cancelled during execution.")
            recentRequestContext.updateRequestState(requestId, RequestState.CANCELLED)
            conversationContext.recordExecutionResult(
                DetailedExecutionResult(
                    requestId = requestId,
                    userCommand = rawQuery,
                    intent = conversationContext.currentRequest?.takeIf { it.requestId == requestId }?.intent
                        ?: ParsedIntent(type = IntentType.UNKNOWN),
                    currentState = RequestState.CANCELLED,
                    verificationStatus = false,
                    finalStatus = ExecutionStatus.CANCELLED,
                    summary = "कमांड रद्द कर दी गई थी।",
                    failureReason = "Cancelled by user or lifecycle"
                )
            )
            throw e
        } catch (e: Exception) {
            val safeError = PrivacyFilter.redactSensitive(e.message ?: "Unknown error")
            logDiagnostic("MYRA_CORE", "Execution error in request #$requestId: $safeError")
            val errorMsg = "माफ़ कीजिए, एक्शन पूरा करने में त्रुटि आई: $safeError"
            val errResult = ActionResult(success = false, isVerified = false, message = errorMsg, error = safeError)
            recentRequestContext.updateRequestState(
                requestId,
                RequestState.FAILED,
                RequestResult(requestId = requestId, state = RequestState.FAILED, summary = errorMsg, failureReason = safeError)
            )
            conversationContext.recordAssistantResponse(errorMsg, intent = IntentType.UNKNOWN, relatedRequestId = requestId)
            conversationContext.recordExecutionResult(
                DetailedExecutionResult(
                    requestId = requestId,
                    userCommand = rawQuery,
                    intent = ParsedIntent(type = IntentType.UNKNOWN),
                    currentState = RequestState.FAILED,
                    verificationStatus = false,
                    finalStatus = ExecutionStatus.FAILED,
                    summary = errorMsg,
                    failureReason = safeError
                )
            )
            return ExecutionResult(
                replyText = errorMsg,
                intent = ParsedIntent(type = IntentType.UNKNOWN),
                actionResult = errResult,
                decisionSource = DecisionSource.LOCAL_PARSER,
                confidence = 0.0f,
                overallStatus = RequestState.FAILED,
                verificationStatus = false
            )
        }
    }

    private suspend fun planDecision(
        rawQuery: String,
        normalized: String,
        installedApps: List<InstalledAppInfo>
    ): ExecutionDecision {
        // Step 2a: Deterministic Local Parser
        val localResult = localCommandParser.parse(rawQuery)
        if (localResult.handled && localResult.intent != null) {
            return ExecutionDecision(
                source = DecisionSource.LOCAL_PARSER,
                intent = localResult.intent,
                confidence = localResult.intent.confidence,
                explanation = "Matched local deterministic rule: ${localResult.intent.type}"
            )
        }

        // Step 2b: Local Learned Skills (ignore empty/trivial patterns to prevent false hijacking)
        val learnedSkills = memoryRepository.getEnabledSkills()
        for (skill in learnedSkills) {
            if (!skill.isEnabled) continue
            val patterns = skill.triggerPatternsJson
                .replace("[", "")
                .replace("]", "")
                .replace("\"", "")
                .split(",")
                .map { it.trim().lowercase() }
                .filter { it.length >= 2 }
            if (patterns.isEmpty()) continue
            if (patterns.any { normalized == it || normalized.contains(it) }) {
                val conf = confidenceEngine.calculateSkillConfidence(skill)
                return ExecutionDecision(
                    source = DecisionSource.LEARNED_SKILL,
                    intent = ParsedIntent(
                        type = IntentType.EXECUTE_SKILL,
                        target = skill.requiredApp,
                        skillName = skill.skillName,
                        confidence = conf
                    ),
                    confidence = conf,
                    explanation = "Matched learned skill: '${skill.skillName}' (confidence: ${String.format("%.2f", conf)})",
                    matchedSkillId = skill.id
                )
            }
        }

        // Step 2c: Past Direct Experience
        val exactExp = memoryRepository.findExactExperience(normalized)
        if (exactExp != null) {
            val conf = confidenceEngine.calculateExperienceConfidence(exactExp)
            if (conf >= ConfidenceEngine.THRESHOLD_LOCAL_EXECUTION) {
                val parsedType = try {
                    IntentType.valueOf(exactExp.intentType)
                } catch (e: Exception) {
                    IntentType.GENERAL_CHAT
                }
                return ExecutionDecision(
                    source = DecisionSource.EXPERIENCE_MEMORY,
                    intent = ParsedIntent(
                        type = parsedType,
                        app = exactExp.targetApp,
                        target = exactExp.targetPackage,
                        confidence = conf
                    ),
                    confidence = conf,
                    explanation = "Reusing past successful experience (used ${exactExp.successCount} times)",
                    matchedExperienceId = exactExp.id
                )
            }
        }

        // Step 2d: Fallback to Gemini
        logDiagnostic("MYRA_CORE", "Local confidence insufficient for autonomous execution.")
        return ExecutionDecision(
            source = DecisionSource.GEMINI_FALLBACK,
            intent = ParsedIntent(type = IntentType.GENERAL_CHAT, confidence = 0.50f),
            confidence = 0.50f,
            explanation = "Uncertain local understanding; delegating to Gemini AI"
        )
    }

    private suspend fun executeIntentLocally(
        intent: ParsedIntent,
        rawQuery: String,
        installedApps: List<InstalledAppInfo>,
        tasks: List<RecordedTask> = emptyList()
    ): ActionResult {
        return when (intent.type) {
            IntentType.SEARCH_AND_PLAY, IntentType.YOUTUBE_SEARCH_AND_PLAY -> {
                val task = tasks.firstOrNull()
                executeYouTubeSearchAndPlay(intent, rawQuery, task)
            }

            IntentType.OPEN_PAGE -> {
                val task = tasks.firstOrNull()
                executeOpenPage(intent, rawQuery, task)
            }

            IntentType.MULTI_ACTION -> {
                executeMultiAction(intent, rawQuery, installedApps, tasks)
            }

            IntentType.OPEN_APP -> {
                val targetApp = intent.app?.lowercase() ?: ""
                when {
                    intent.target != null -> appLauncher.launchAppByPackage(intent.target)
                    targetApp.contains("camera") -> appLauncher.launchCamera()
                    targetApp.contains("dialer") || targetApp.contains("phone") -> appLauncher.launchDialer()
                    targetApp.contains("youtube") -> appLauncher.launchAppByPackage(AppLauncher.PKG_YOUTUBE)
                    targetApp.contains("chrome") -> appLauncher.launchAppByPackage(AppLauncher.PKG_CHROME)
                    targetApp.contains("map") -> appLauncher.launchAppByPackage(AppLauncher.PKG_MAPS)
                    else -> {
                        val match = installedApps.firstOrNull {
                            it.appName.lowercase().contains(targetApp) || targetApp.contains(it.appName.lowercase())
                        }
                        if (match != null) {
                            appLauncher.launchAppByPackage(match.packageName)
                        } else {
                            val appLabel = intent.app?.ifBlank { rawQuery } ?: rawQuery
                            ActionResult(
                                success = false,
                                isVerified = false,
                                message = "'$appLabel' ऐप इस डिवाइस पर नहीं मिला। कृपया ऐप का नाम जांचें।",
                                error = "App not found: $appLabel"
                            )
                        }
                    }
                }
            }

            IntentType.OPEN_SETTINGS -> appLauncher.launchSettings()

            IntentType.WEB_SEARCH -> {
                val q = intent.query ?: rawQuery
                appLauncher.performWebSearch(q)
            }

            IntentType.YOUTUBE_SEARCH -> {
                val q = intent.query ?: rawQuery
                val res = appLauncher.searchYouTube(q)
                ActionResult(
                    success = res.success,
                    isVerified = false,
                    partial = res.success,
                    message = if (res.success) "YouTube पर '$q' खोजा जा रहा है..." else "YouTube खोजने में विफल: ${res.message}",
                    error = res.error
                )
            }

            IntentType.OPEN_URL -> {
                val url = intent.target ?: rawQuery
                appLauncher.openUrl(url)
            }

            IntentType.GO_BACK -> {
                val step = screenControlEngine.executeStep(ActionStep(stepId = 1, actionType = "BACK"))
                ActionResult(
                    success = step.success,
                    isVerified = step.success,
                    message = if (step.success) "पीछे जाया गया।" else "पीछे नहीं जा पाई: ${step.error ?: "एक्सेसिबिलिटी अनुमति जांचें।"}",
                    error = step.error
                )
            }

            IntentType.GO_HOME -> {
                val step = screenControlEngine.executeStep(ActionStep(stepId = 1, actionType = "HOME"))
                ActionResult(
                    success = step.success,
                    isVerified = step.success,
                    message = if (step.success) "होम स्क्रीन पर जाया गया।" else "होम स्क्रीन पर नहीं जा पाई: ${step.error ?: "एक्सेसिबिलिटी अनुमति जांचें।"}",
                    error = step.error
                )
            }

            IntentType.SCROLL_DOWN -> {
                val step = screenControlEngine.executeStep(ActionStep(stepId = 1, actionType = "SCROLL_DOWN"))
                ActionResult(
                    success = step.success,
                    isVerified = step.success,
                    message = if (step.success) "नीचे स्क्रॉल किया गया।" else "नीचे स्क्रॉल नहीं हो सका: ${step.error ?: "एक्सेसिबिलिटी अनुमति जांचें।"}",
                    error = step.error
                )
            }

            IntentType.SCROLL_UP -> {
                val step = screenControlEngine.executeStep(ActionStep(stepId = 1, actionType = "SCROLL_UP"))
                ActionResult(
                    success = step.success,
                    isVerified = step.success,
                    message = if (step.success) "ऊपर स्क्रॉल किया गया।" else "ऊपर स्क्रॉल नहीं हो सका: ${step.error ?: "एक्सेसिबिलिटी अनुमति जांचें।"}",
                    error = step.error
                )
            }

            IntentType.PLAY -> {
                val step = screenControlEngine.executeStep(ActionStep(stepId = 1, actionType = "CLICK", target = "play"))
                ActionResult(
                    success = step.success,
                    isVerified = step.success,
                    message = if (step.success) "प्ले बटन दबाया गया।" else "प्ले बटन नहीं मिला या क्लिक नहीं हो सका: ${step.error ?: "एक्सेसिबिलिटी अनुमति जांचें।"}",
                    error = step.error
                )
            }

            IntentType.PAUSE -> {
                val step = screenControlEngine.executeStep(ActionStep(stepId = 1, actionType = "CLICK", target = "pause"))
                ActionResult(
                    success = step.success,
                    isVerified = step.success,
                    message = if (step.success) "पॉज़ बटन दबाया गया।" else "पॉज़ बटन नहीं मिला या क्लिक नहीं हो सका: ${step.error ?: "एक्सेसिबिलिटी अनुमति जांचें।"}",
                    error = step.error
                )
            }

            IntentType.READ_SCREEN -> {
                if (!screenControlEngine.isAccessibilityActive) {
                    ActionResult(
                        success = false,
                        isVerified = false,
                        message = "स्क्रीन पढ़ने के लिए एक्सेसिबिलिटी सेवा (Accessibility Service) चालू करना आवश्यक है।",
                        error = "Accessibility service inactive"
                    )
                } else {
                    val snapshot = screenControlEngine.getCurrentSnapshot()
                    val visibleTexts = snapshot.visibleNodes.mapNotNull { it.text ?: it.contentDescription }.distinct().take(10)
                    if (visibleTexts.isNotEmpty()) {
                        ActionResult(
                            success = true,
                            isVerified = true,
                            message = "स्क्रीन पर दिखाई दे रहा है: " + visibleTexts.joinToString(", ")
                        )
                    } else {
                        ActionResult(
                            success = false,
                            isVerified = false,
                            message = "स्क्रीन पर कोई टेक्स्ट नहीं मिला।",
                            error = "No readable screen nodes found"
                        )
                    }
                }
            }

            IntentType.EXECUTE_SKILL -> {
                if (intent.target != null) {
                    val res = appLauncher.launchAppByPackage(intent.target)
                    ActionResult(
                        success = res.success,
                        isVerified = false,
                        partial = res.success,
                        message = if (res.success) "स्किल '${intent.skillName}' शुरू किया गया।" else "स्किल '${intent.skillName}' विफल रहा: ${res.message}",
                        error = res.error
                    )
                } else {
                    ActionResult(
                        success = false,
                        isVerified = false,
                        message = "स्किल '${intent.skillName}' के लिए कोई लक्ष्य ऐप कॉन्फ़िगर नहीं है।",
                        error = "Missing target app for skill"
                    )
                }
            }

            IntentType.CANCEL_REQUEST -> {
                cancelActiveRequest()
                ActionResult(success = true, isVerified = true, message = "कमांड रद्द की गई।")
            }

            IntentType.CLEAR_CHAT -> {
                ActionResult(success = true, isVerified = true, message = "चैट साफ़ की गई।")
            }

            else -> {
                val reply = intent.responseText ?: "कमांड पूरी की गई।"
                ActionResult(success = true, isVerified = true, message = reply)
            }
        }
    }

    private suspend fun executeYouTubeSearchAndPlay(
        intent: ParsedIntent,
        rawQuery: String,
        task: RecordedTask?
    ): ActionResult {
        val query = intent.query ?: rawQuery
        logDiagnostic("SEARCH_AND_PLAY", "Starting YouTube Search & Play workflow for: '$query'")

        // Step 1: Launch Search in YouTube
        val launchResult = appLauncher.searchYouTube(query)
        if (!launchResult.success) {
            task?.failedActions?.add("OPEN_YOUTUBE")
            task?.state = RequestState.FAILED
            return ActionResult(
                success = false,
                isVerified = false,
                partial = false,
                message = "YouTube खोलने में समस्या आई: ${launchResult.message}",
                error = launchResult.error
            )
        }
        task?.completedActions?.add("OPEN_YOUTUBE")

        // If accessibility service is not active, we cannot perform screen click or verification
        if (!screenControlEngine.isAccessibilityActive) {
            logDiagnostic("SEARCH_AND_PLAY", "Accessibility service not active - cannot verify playback")
            task?.state = RequestState.PARTIAL_SUCCESS
            return ActionResult(
                success = false,
                partial = true,
                isVerified = false,
                message = "मैंने YouTube पर '$query' खोजने की कोशिश की, लेकिन एक्सेसिबिलिटी अनुमति बंद होने के कारण playback verify नहीं हो पाया।"
            )
        }

        // Step 2: Wait for YouTube foreground
        task?.state = RequestState.WAITING_FOR_SCREEN
        val isForeground = screenControlEngine.waitForPackage("youtube", timeoutMs = 3000L)
        if (!isForeground) {
            task?.failedActions?.add("VERIFY_YOUTUBE_FOREGROUND")
            task?.state = RequestState.PARTIAL_SUCCESS
            return ActionResult(
                success = false,
                partial = true,
                isVerified = false,
                message = "YouTube खोलने का प्रयास किया गया, लेकिन ऐप के फोरग्राउंड में आने की पुष्टि नहीं हो सकी।"
            )
        }
        task?.completedActions?.add("VERIFY_YOUTUBE_FOREGROUND")

        // Step 3: Adaptively wait for search results to populate (faster than fixed sleep)
        screenControlEngine.waitForCondition(timeoutMs = 3500L, intervalMs = 300L) { snap ->
            youTubeResultAnalyzer.findBestMatchingVideo(snap.visibleNodes, query) != null ||
                youTubeResultAnalyzer.findFirstVideoItem(snap.visibleNodes) != null
        }
        val snapshotAfterSearch = screenControlEngine.getCurrentSnapshot()

        // Step 4: Semantic matching for video selection
        val matchedVideo = youTubeResultAnalyzer.findBestMatchingVideo(snapshotAfterSearch.visibleNodes, query)
            ?: youTubeResultAnalyzer.findFirstVideoItem(snapshotAfterSearch.visibleNodes)

        if (matchedVideo != null) {
            task?.completedActions?.add("READ_RESULTS")
            val targetName = matchedVideo.contentDescription ?: matchedVideo.text ?: query
            val clicked = if (matchedVideo.contentDescription != null) {
                screenControlEngine.clickElementByTarget(matchedVideo.contentDescription!!)
            } else if (matchedVideo.text != null) {
                screenControlEngine.clickElementByTarget(matchedVideo.text!!)
            } else {
                false
            }

            if (clicked) {
                task?.completedActions?.add("SELECT_VIDEO")
            } else {
                task?.failedActions?.add("SELECT_VIDEO")
            }
        } else {
            task?.failedActions?.add("READ_RESULTS")
        }

        // Step 5: Verification of Playback State
        task?.state = RequestState.VERIFYING
        delay(2000L)
        val playbackSnapshot = screenControlEngine.getCurrentSnapshot()
        val playbackStarted = youTubeResultAnalyzer.verifyPlaybackStarted(playbackSnapshot.visibleNodes)
        val isPlayerVisible = youTubeResultAnalyzer.isPlayerScreenVisible(playbackSnapshot.visibleNodes)

        return if (playbackStarted) {
            task?.completedActions?.add("VERIFY_PLAYBACK")
            task?.state = RequestState.SUCCESS
            logDiagnostic("SEARCH_AND_PLAY", "Playback VERIFIED successfully for '$query'")
            ActionResult(
                success = true,
                isVerified = true,
                partial = false,
                message = "YouTube पर '$query' का वीडियो चालू हो गया है।"
            )
        } else if (isPlayerVisible) {
            // Player is visible, try clicking play button if available
            val playBtn = youTubeResultAnalyzer.findPlayButton(playbackSnapshot.visibleNodes)
            if (playBtn != null && playBtn.contentDescription != null) {
                screenControlEngine.clickElementByTarget(playBtn.contentDescription!!)
                delay(1000L)
                val recheck = screenControlEngine.getCurrentSnapshot()
                if (youTubeResultAnalyzer.verifyPlaybackStarted(recheck.visibleNodes)) {
                    task?.completedActions?.add("VERIFY_PLAYBACK")
                    task?.state = RequestState.SUCCESS
                    return ActionResult(
                        success = true,
                        isVerified = true,
                        partial = false,
                        message = "YouTube पर '$query' का वीडियो चालू हो गया है।"
                    )
                }
            }
            task?.completedActions?.add("VERIFY_PLAYER")
            task?.failedActions?.add("VERIFY_PLAYBACK")
            task?.state = RequestState.PARTIAL_SUCCESS
            ActionResult(
                success = false,
                partial = true,
                isVerified = false,
                message = "मैंने YouTube पर '$query' वीडियो खोला है, लेकिन playback verify नहीं कर पाया।"
            )
        } else {
            task?.failedActions?.add("VERIFY_PLAYBACK")
            task?.state = RequestState.PARTIAL_SUCCESS
            ActionResult(
                success = false,
                partial = true,
                isVerified = false,
                message = "मैंने YouTube पर '$query' खोजने की कोशिश की, लेकिन वीडियो playback verify नहीं हो पाया।"
            )
        }
    }

    private suspend fun executeOpenPage(
        intent: ParsedIntent,
        rawQuery: String,
        task: RecordedTask?
    ): ActionResult {
        val target = intent.target ?: intent.query ?: rawQuery
        val cleanUrl = if (target.startsWith("http://") || target.startsWith("https://")) {
            target
        } else {
            "https://www.google.com/search?q=${android.net.Uri.encode(target)}"
        }

        val launchResult = appLauncher.openUrl(cleanUrl)
        if (!launchResult.success) {
            task?.failedActions?.add("LOAD_URL")
            task?.state = RequestState.FAILED
            return ActionResult(
                success = false,
                isVerified = false,
                message = "Chrome खोलने में समस्या आई: ${launchResult.message}"
            )
        }
        task?.completedActions?.add("LOAD_URL")

        val isChromeForeground = if (screenControlEngine.isAccessibilityActive) {
            screenControlEngine.waitForPackage("chrome", timeoutMs = 2000L)
        } else {
            false
        }

        if (isChromeForeground) {
            task?.completedActions?.add("VERIFY_BROWSER_FOREGROUND")
            task?.state = RequestState.SUCCESS
        } else {
            task?.state = RequestState.PARTIAL_SUCCESS
        }

        return ActionResult(
            success = true,
            isVerified = isChromeForeground,
            partial = !isChromeForeground,
            message = if (isChromeForeground) {
                "Chrome में '$target' खोला गया।"
            } else {
                "Chrome में '$target' खोलने का अनुरोध भेजा गया, लेकिन ब्राउज़र फोरग्राउंड में होने की पुष्टि नहीं हो पाई।"
            }
        )
    }

    private suspend fun executeMultiAction(
        intent: ParsedIntent,
        rawQuery: String,
        installedApps: List<InstalledAppInfo>,
        tasks: List<RecordedTask>
    ): ActionResult {
        val subIntents = intent.subIntents.ifEmpty { intent.actions }
        val stepResults = mutableListOf<ActionResult>()

        for (i in subIntents.indices) {
            val sub = subIntents[i]
            val subTask = tasks.getOrNull(i)
            val stepResult = executeIntentLocally(sub, sub.query ?: rawQuery, installedApps, listOfNotNull(subTask))
            stepResults.add(stepResult)
            delay(1000L)
        }

        val allSuccess = stepResults.all { it.success && it.isVerified }
        val anyPartial = stepResults.any { it.partial || !it.isVerified }
        val combinedMessage = stepResults.joinToString("\n") { it.message }

        return ActionResult(
            success = allSuccess,
            isVerified = allSuccess,
            partial = anyPartial,
            message = combinedMessage,
            stepResults = stepResults
        )
    }

    private suspend fun executeChallengeWorkflow(
        requestId: Long,
        rawQuery: String,
        normalized: String,
        intent: ParsedIntent
    ): ExecutionResult {
        logDiagnostic("CHALLENGE", "Executing autonomous multi-step challenge workflow (6+ steps)...")
        val steps = mutableListOf<com.example.models.ExecutionStep>()

        // Step 1: Open Chrome and verify that Chrome actually reaches the foreground.
        steps.add(com.example.models.ExecutionStep(stepId = 1, action = "OPEN_APP", target = "Chrome"))
        val launchAppRes = appLauncher.launchAppByPackage(AppLauncher.PKG_CHROME)
        val chromeForegroundAfterLaunch = launchAppRes.success &&
            screenControlEngine.waitForPackage(AppLauncher.PKG_CHROME, timeoutMs = 3000L)
        steps[0] = steps[0].copy(
            status = if (chromeForegroundAfterLaunch) RequestState.ACTION_SUCCEEDED else RequestState.STEP_FAILED,
            completedAt = System.currentTimeMillis(),
            verification = chromeForegroundAfterLaunch
        )

        // Step 2: Open the safe URL and verify the browser is still in the foreground.
        steps.add(com.example.models.ExecutionStep(stepId = 2, action = "OPEN_URL", target = "https://www.google.com"))
        val openUrlRes = appLauncher.openUrl("https://www.google.com")
        val pageOpenedInChrome = openUrlRes.success &&
            screenControlEngine.waitForPackage(AppLauncher.PKG_CHROME, timeoutMs = 4000L)
        steps[1] = steps[1].copy(
            status = if (pageOpenedInChrome) RequestState.ACTION_SUCCEEDED else RequestState.STEP_FAILED,
            completedAt = System.currentTimeMillis(),
            verification = pageOpenedInChrome
        )

        // Step 3: Read Screen
        steps.add(com.example.models.ExecutionStep(stepId = 3, action = "READ_SCREEN"))
        val snapshot = screenControlEngine.getCurrentSnapshot()
        val readSuccess = screenControlEngine.isAccessibilityActive && snapshot.visibleNodes.isNotEmpty()
        steps[2] = steps[2].copy(
            status = if (readSuccess) RequestState.ACTION_SUCCEEDED else RequestState.STEP_FAILED,
            completedAt = System.currentTimeMillis(),
            verification = readSuccess
        )

        // Step 4: Scroll Down
        steps.add(com.example.models.ExecutionStep(stepId = 4, action = "SCROLL_DOWN"))
        val scrollDownRes = screenControlEngine.executeStep(ActionStep(stepId = 4, actionType = "SCROLL_DOWN"))
        delay(800L)
        steps[3] = steps[3].copy(
            status = if (scrollDownRes.success) RequestState.ACTION_SUCCEEDED else RequestState.STEP_FAILED,
            completedAt = System.currentTimeMillis(),
            verification = scrollDownRes.success
        )

        // Step 5: Scroll Up
        steps.add(com.example.models.ExecutionStep(stepId = 5, action = "SCROLL_UP"))
        val scrollUpRes = screenControlEngine.executeStep(ActionStep(stepId = 5, actionType = "SCROLL_UP"))
        delay(800L)
        steps[4] = steps[4].copy(
            status = if (scrollUpRes.success) RequestState.ACTION_SUCCEEDED else RequestState.STEP_FAILED,
            completedAt = System.currentTimeMillis(),
            verification = scrollUpRes.success
        )

        // Step 6: Go Back
        steps.add(com.example.models.ExecutionStep(stepId = 6, action = "GO_BACK"))
        val backRes = screenControlEngine.executeStep(ActionStep(stepId = 6, actionType = "BACK"))
        delay(600L)
        steps[5] = steps[5].copy(
            status = if (backRes.success) RequestState.ACTION_SUCCEEDED else RequestState.STEP_FAILED,
            completedAt = System.currentTimeMillis(),
            verification = backRes.success
        )

        val challengeReply = resultReporter.formatChallengeResult(steps)
        val allVerified = steps.all { it.verification }
        val anyVerified = steps.any { it.verification }
        val overallState = when {
            allVerified -> RequestState.SUCCESS
            anyVerified -> RequestState.PARTIAL_SUCCESS
            else -> RequestState.FAILED
        }

        val recordedTask = RecordedTask(
            taskId = "challenge_1",
            rawCommand = rawQuery,
            intent = intent,
            targetApp = "Chrome",
            query = "https://www.google.com",
            plannedActions = steps.map { it.action },
            completedActions = steps.filter { it.verification }.map { it.action }.toMutableList(),
            failedActions = steps.filterNot { it.verification }.map { it.action }.toMutableList(),
            state = overallState
        )

        conversationContext.recordNewRequest(
            requestId = requestId,
            rawCommand = rawQuery,
            normalizedCommand = normalized,
            intent = intent,
            targetApp = "Chrome",
            query = "https://www.google.com",
            plannedActions = steps.map { it.action },
            tasks = listOf(recordedTask),
            topicId = conversationContext.topicManager.getActiveTopicId()
        )
        recentRequestContext.updateRequestState(
            requestId = requestId,
            state = overallState,
            result = RequestResult(
                requestId = requestId,
                state = overallState,
                summary = challengeReply,
                isVerified = allVerified,
                steps = steps
            )
        )
        conversationContext.recordAssistantResponse(challengeReply, intent = intent.type, relatedRequestId = requestId)
        val challengeActionResult = ActionResult(
            success = allVerified,
            partial = anyVerified && !allVerified,
            isVerified = allVerified,
            message = challengeReply,
            executionSteps = steps
        )
        conversationContext.recordExecutionResult(
            DetailedExecutionResult(
                requestId = requestId,
                userCommand = rawQuery,
                intent = intent,
                target = "Chrome",
                currentState = overallState,
                verificationStatus = allVerified,
                finalStatus = computeExecutionStatus(overallState, challengeActionResult),
                summary = challengeReply,
                failureReason = if (!allVerified) steps.filterNot { it.verification }.joinToString(", ") { it.action } else null
            )
        )

        return ExecutionResult(
            replyText = challengeReply,
            intent = intent,
            actionResult = challengeActionResult,
            decisionSource = DecisionSource.LOCAL_PARSER,
            confidence = 1.0f,
            overallStatus = overallState,
            verificationStatus = allVerified,
            steps = steps
        )
    }

    private data class Quad<A, B, C, D>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D
    )
}

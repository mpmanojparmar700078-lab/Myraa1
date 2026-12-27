package com.example.viewmodels

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.brain.MyraCore
import com.example.data.ExperienceEntity
import com.example.data.LearnedSkillEntity
import com.example.data.MemoryRepository
import com.example.data.MessageEntity
import com.example.data.MyraDatabase
import com.example.models.ApiKeyValidationState
import com.example.models.AssistantState
import com.example.models.DiagnosticLog
import com.example.models.InstalledAppInfo
import com.example.models.IntentType
import com.example.platform.android.AppLauncher
import com.example.services.GeminiService
import com.example.services.LocalCommandParser
import com.example.services.MyraAssistantForegroundService
import com.example.voice.SpeechLanguage
import com.example.voice.SpeechState
import com.example.voice.SpeechToTextManager
import com.example.voice.TextToSpeechManager
import com.example.voice.TtsState
import com.example.brain.PrivacyFilter
import com.example.brain.TextNormalizer
import com.example.models.ConversationMessage
import com.example.models.MessageRole
import com.example.models.TopicRecord
import com.example.models.TopicStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

class AssistantViewModel(application: Application) : AndroidViewModel(application) {

    private val db = MyraDatabase.getDatabase(application)
    val memoryRepository = MemoryRepository(
        messageDao = db.messageDao(),
        preferenceDao = db.preferenceDao(),
        interactionHistoryDao = db.interactionHistoryDao(),
        experienceDao = db.experienceDao(),
        learnedSkillDao = db.learnedSkillDao(),
        failedStrategyDao = db.failedStrategyDao(),
        learnedFactDao = db.learnedFactDao(),
        topicDao = db.topicDao(),
        context = application
    )

    private val appLauncher = AppLauncher(application)
    private val localCommandParser = LocalCommandParser()
    private val geminiService = GeminiService { memoryRepository.getCustomApiKey() }

    val myraCore = MyraCore(
        context = application,
        memoryRepository = memoryRepository,
        appLauncher = appLauncher,
        localCommandParser = localCommandParser,
        geminiService = geminiService
    )

    private val ttsManager = TextToSpeechManager(application)
    private var sttManager: SpeechToTextManager? = null

    val messages: StateFlow<List<MessageEntity>> = memoryRepository.messages
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _chatHistoryResults = MutableStateFlow<List<MessageEntity>>(emptyList())
    val chatHistoryResults: StateFlow<List<MessageEntity>> = _chatHistoryResults.asStateFlow()

    private val _chatHistoryCount = MutableStateFlow(0)
    val chatHistoryCount: StateFlow<Int> = _chatHistoryCount.asStateFlow()

    val learnedSkills: StateFlow<List<LearnedSkillEntity>> = memoryRepository.learnedSkills
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val experiences: StateFlow<List<ExperienceEntity>> = memoryRepository.experiences
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val skillCount: StateFlow<Int> = memoryRepository.skillCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val experienceCount: StateFlow<Int> = memoryRepository.experienceCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val diagnosticLogs: StateFlow<List<DiagnosticLog>> = myraCore.diagnosticLogs

    private val _assistantState = MutableStateFlow(AssistantState.IDLE)
    val assistantState: StateFlow<AssistantState> = _assistantState.asStateFlow()

    private val _inputText = MutableStateFlow("")
    val inputText: StateFlow<String> = _inputText.asStateFlow()

    private val _speechState = MutableStateFlow(SpeechState.IDLE)
    val speechState: StateFlow<SpeechState> = _speechState.asStateFlow()

    val ttsState: StateFlow<TtsState> = ttsManager.ttsState

    private val _speechLanguage = MutableStateFlow(SpeechLanguage.fromCode(memoryRepository.getVoiceLanguage()))
    val speechLanguage: StateFlow<SpeechLanguage> = _speechLanguage.asStateFlow()

    private val _isVoiceOutputEnabled = MutableStateFlow(memoryRepository.isVoiceOutputEnabled())
    val isVoiceOutputEnabled: StateFlow<Boolean> = _isVoiceOutputEnabled.asStateFlow()

    private val _customApiKey = MutableStateFlow(memoryRepository.getCustomApiKey())
    val customApiKey: StateFlow<String> = _customApiKey.asStateFlow()

    private val _apiKeyValidationState = MutableStateFlow<ApiKeyValidationState>(ApiKeyValidationState.Idle)
    val apiKeyValidationState: StateFlow<ApiKeyValidationState> = _apiKeyValidationState.asStateFlow()

    private val _isForegroundServiceActive = MutableStateFlow(memoryRepository.isForegroundServiceEnabled())
    val isForegroundServiceActive: StateFlow<Boolean> = _isForegroundServiceActive.asStateFlow()

    private val _isAutoLearningEnabled = MutableStateFlow(memoryRepository.isAutoLearningEnabled())
    val isAutoLearningEnabled: StateFlow<Boolean> = _isAutoLearningEnabled.asStateFlow()

    private val _isGeminiFallbackEnabled = MutableStateFlow(memoryRepository.isGeminiFallbackEnabled())
    val isGeminiFallbackEnabled: StateFlow<Boolean> = _isGeminiFallbackEnabled.asStateFlow()

    private val _installedApps = MutableStateFlow<List<InstalledAppInfo>>(emptyList())
    val installedApps: StateFlow<List<InstalledAppInfo>> = _installedApps.asStateFlow()

    private val _sttErrorMessage = MutableStateFlow<String?>(null)
    val sttErrorMessage: StateFlow<String?> = _sttErrorMessage.asStateFlow()

    private val historyHydrated = AtomicBoolean(false)
    private var hydrationJob: Job? = null
    private var apiKeyValidationJob: Job? = null

    init {
        sttManager = SpeechToTextManager(application) { transcript, isFinal ->
            _inputText.value = transcript
            if (isFinal && transcript.isNotBlank()) {
                processUserQuery(transcript)
            }
        }
        viewModelScope.launch {
            sttManager?.speechState?.collect {
                _speechState.value = it
            }
        }
        viewModelScope.launch {
            sttManager?.errorMessage?.collect {
                _sttErrorMessage.value = it
            }
        }
        hydrationJob = viewModelScope.launch {
            hydrateConversationMemory()
        }
        loadInstalledApps()
        if (memoryRepository.isForegroundServiceEnabled()) {
            MyraAssistantForegroundService.start(application)
        }
    }

    private suspend fun hydrateConversationMemory() {
        if (historyHydrated.get()) return
        try {
            val (persistedMsgs, persistedTopics) = withContext(Dispatchers.IO) {
                val msgs = memoryRepository.getRecentMessages(50).reversed()
                val topics = memoryRepository.getRecentTopics(30)
                Pair(msgs, topics)
            }

            val domainTopics = persistedTopics.map { entity ->
                TopicRecord(
                    topicId = entity.topicId,
                    topicLabel = entity.topicLabel,
                    createdAt = entity.createdAt,
                    lastActiveAt = entity.lastActiveAt,
                    topicStatus = try {
                        TopicStatus.valueOf(entity.topicStatus)
                    } catch (e: Exception) {
                        TopicStatus.PAUSED
                    },
                    summary = entity.summary
                )
            }

            val domainMessages = persistedMsgs.map { entity ->
                val role = when {
                    entity.role.equals("ASSISTANT", ignoreCase = true) || !entity.isUser -> MessageRole.ASSISTANT
                    entity.role.equals("SYSTEM", ignoreCase = true) -> MessageRole.SYSTEM
                    else -> MessageRole.USER
                }
                val intentType = entity.actionType?.let {
                    try { IntentType.valueOf(it) } catch (e: Exception) { IntentType.UNKNOWN }
                } ?: IntentType.UNKNOWN

                val source = entity.responseSource?.let {
                    try { com.example.models.ResponseSource.valueOf(it) } catch (e: Exception) { null }
                }

                ConversationMessage(
                    messageId = entity.messageId.ifBlank { "legacy_${entity.id}" },
                    conversationId = entity.conversationId,
                    timestamp = entity.timestamp,
                    role = role,
                    rawText = entity.text,
                    normalizedText = entity.normalizedText ?: TextNormalizer.normalize(entity.text),
                    intent = intentType,
                    topicId = entity.topicId,
                    responseSource = source,
                    relatedRequestId = entity.relatedRequestId
                )
            }

            if (historyHydrated.compareAndSet(false, true)) {
                myraCore.conversationContext.hydrateFromPersistedHistory(domainMessages, domainTopics)
                myraCore.logDiagnostic(
                    "MEMORY_HYDRATE",
                    "Restored ${domainMessages.size} message(s) and ${domainTopics.size} topic(s) from persistent DB."
                )
            }
        } catch (e: Exception) {
            myraCore.logDiagnostic("MEMORY_HYDRATE", "Failed to hydrate conversation history: ${e.localizedMessage}")
        }
    }

    private suspend fun persistTopicsSnapshot() {
        try {
            val allTopics = myraCore.conversationContext.topicManager.getAllTopics()
            for (topic in allTopics) {
                memoryRepository.upsertTopic(
                    topicId = topic.topicId,
                    topicLabel = topic.topicLabel,
                    status = topic.topicStatus.name,
                    createdAt = topic.createdAt,
                    lastActiveAt = topic.lastActiveAt
                )
            }
        } catch (e: Exception) {
            myraCore.logDiagnostic("TOPIC_SYNC", "Topic persistence failed: ${e.localizedMessage}")
        }
    }

    /**
     * Loads one page of the full local chat archive (newest first).
     * The live conversation remains separately bounded for efficient reasoning.
     */
    fun loadChatHistoryPage(offset: Int = 0, limit: Int = 50) {
        viewModelScope.launch {
            val page = withContext(Dispatchers.IO) {
                memoryRepository.getChatHistoryPage(limit, offset)
            }
            _chatHistoryResults.value = page
            _chatHistoryCount.value = withContext(Dispatchers.IO) {
                memoryRepository.getChatHistoryCount()
            }
        }
    }

    /**
     * Searches the on-device archive only. Blank queries clear search results.
     */
    fun searchChatHistory(query: String, limit: Int = 50) {
        viewModelScope.launch {
            val results = withContext(Dispatchers.IO) {
                memoryRepository.searchChatHistory(query, limit)
            }
            _chatHistoryResults.value = results
            _chatHistoryCount.value = withContext(Dispatchers.IO) {
                memoryRepository.getChatHistoryCount()
            }
        }
    }

    fun clearChatHistorySearch() {
        _chatHistoryResults.value = emptyList()
    }

    fun onInputTextChanged(text: String) {
        _inputText.value = text
    }

    fun sendMessage() {
        val text = _inputText.value.trim()
        if (text.isNotBlank()) {
            _inputText.value = ""
            processUserQuery(text)
        }
    }

    fun cancelCurrentTask() {
        _assistantState.value = AssistantState.CANCELLING
        myraCore.cancelActiveRequest()
        stopSpeaking()
        stopListening()
        _assistantState.value = AssistantState.CANCELLED
        viewModelScope.launch {
            kotlinx.coroutines.delay(1000)
            _assistantState.value = AssistantState.IDLE
        }
    }

    private fun processUserQuery(query: String) {
        val job = viewModelScope.launch {
            _assistantState.value = AssistantState.PROCESSING
            hydrationJob?.join()
            val normalized = TextNormalizer.normalize(query)
            val savedUserMsgId = memoryRepository.saveUserMessage(
                text = query,
                normalizedText = normalized
            )

            try {
                val recentContext = messages.value.takeLast(4).joinToString("\n") {
                    val safeText = PrivacyFilter.redactSensitive(it.text)
                    "${if (it.isUser) "User" else "Myra"}: $safeText"
                }

                _assistantState.value = AssistantState.EXECUTING_ACTION
                val result = myraCore.executeUserQuery(
                    rawQuery = query,
                    installedApps = _installedApps.value,
                    recentConversationContext = recentContext
                )

                if (result.intent.type == IntentType.CLEAR_CHAT) {
                    clearChatHistory()
                    _assistantState.value = AssistantState.IDLE
                    return@launch
                }

                val activeTopic = myraCore.conversationContext.topicManager.getActiveTopic()
                val lastReqId = myraCore.recentRequestContext.getLastRequest()?.requestId
                memoryRepository.updateMessageMetadata(
                    id = savedUserMsgId,
                    actionType = result.intent.type.name,
                    normalizedText = normalized,
                    topicId = activeTopic.topicId,
                    topicLabel = activeTopic.topicLabel,
                    relatedRequestId = lastReqId
                )
                persistTopicsSnapshot()

                _assistantState.value = AssistantState.IDLE
                memoryRepository.saveAssistantResponse(
                    text = result.replyText,
                    intent = result.intent,
                    result = result.actionResult,
                    executionSource = result.decisionSource.name,
                    confidence = result.confidence,
                    topicId = activeTopic.topicId,
                    topicLabel = activeTopic.topicLabel,
                    relatedRequestId = lastReqId
                )

                if (_isVoiceOutputEnabled.value) {
                    speak(result.replyText)
                }

            } catch (e: CancellationException) {
                _assistantState.value = AssistantState.CANCELLED
            } catch (e: Exception) {
                val safeErr = PrivacyFilter.redactSensitive(e.localizedMessage ?: "Unknown error")
                _assistantState.value = AssistantState.ERROR
                memoryRepository.saveAssistantResponse(
                    text = "त्रुटि: $safeErr",
                    executionSource = "ERROR"
                )
            }
        }
        myraCore.setActiveJob(job)
    }

    fun startListening() {
        ttsManager.stop()
        sttManager?.startListening(_speechLanguage.value)
    }

    fun stopListening() {
        sttManager?.stopListening()
    }

    fun onSpeechResult(transcript: String) {
        val trimmed = transcript.trim()
        if (trimmed.isNotBlank()) {
            _inputText.value = trimmed
            processUserQuery(trimmed)
        }
    }

    fun getSpeechIntent(): android.content.Intent {
        return sttManager?.createSpeechRecognizerIntent(_speechLanguage.value)
            ?: android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
    }

    fun clearSttError() {
        sttManager?.clearError()
    }

    fun speak(text: String) {
        ttsManager.speak(
            text = text,
            speechRate = memoryRepository.getTtsSpeechRate(),
            pitch = memoryRepository.getTtsPitch()
        )
    }

    fun stopSpeaking() {
        ttsManager.stop()
    }

    fun clearChatHistory() {
        viewModelScope.launch {
            memoryRepository.clearHistory()
            memoryRepository.clearTopics()
            myraCore.clearRuntimeState()
        }
    }

    fun loadInstalledApps() {
        viewModelScope.launch {
            val apps = withContext(Dispatchers.IO) {
                appLauncher.getInstalledApps()
            }
            _installedApps.value = apps
        }
    }

    fun launchApp(packageName: String) {
        viewModelScope.launch {
            appLauncher.launchAppByPackage(packageName)
        }
    }

    fun setSpeechLanguage(language: SpeechLanguage) {
        _speechLanguage.value = language
        memoryRepository.setVoiceLanguage(language.code)
    }

    fun setVoiceOutputEnabled(enabled: Boolean) {
        _isVoiceOutputEnabled.value = enabled
        memoryRepository.setVoiceOutputEnabled(enabled)
        if (!enabled) {
            ttsManager.stop()
        }
    }

    fun setCustomApiKey(key: String) {
        val trimmed = key.trim()
        _customApiKey.value = trimmed
        memoryRepository.setCustomApiKey(trimmed)
        geminiService.resetKeyValidationState()
    }

    fun validateAndSaveApiKey(key: String) {
        val trimmed = key.trim()
        apiKeyValidationJob?.cancel()
        if (trimmed.isBlank()) {
            setCustomApiKey("")
            _apiKeyValidationState.value = ApiKeyValidationState.Success("API Key हटा दी गई (Cleared)")
            return
        }

        apiKeyValidationJob = viewModelScope.launch {
            _apiKeyValidationState.value = ApiKeyValidationState.Validating
            val (isValid, message) = geminiService.validateApiKey(trimmed)
            if (isValid) {
                setCustomApiKey(trimmed)
                _apiKeyValidationState.value = ApiKeyValidationState.Success(message)
            } else {
                _apiKeyValidationState.value = ApiKeyValidationState.Error(message)
            }
        }
    }

    fun resetApiKeyValidationState() {
        _apiKeyValidationState.value = ApiKeyValidationState.Idle
    }

    fun setForegroundServiceEnabled(enabled: Boolean) {
        _isForegroundServiceActive.value = enabled
        memoryRepository.setForegroundServiceEnabled(enabled)
        val app = getApplication<Application>()
        if (enabled) {
            MyraAssistantForegroundService.start(app)
        } else {
            MyraAssistantForegroundService.stop(app)
        }
    }

    fun setAutoLearningEnabled(enabled: Boolean) {
        _isAutoLearningEnabled.value = enabled
        memoryRepository.setAutoLearningEnabled(enabled)
    }

    fun setGeminiFallbackEnabled(enabled: Boolean) {
        _isGeminiFallbackEnabled.value = enabled
        memoryRepository.setGeminiFallbackEnabled(enabled)
    }

    fun deleteSkill(id: Long) {
        viewModelScope.launch {
            memoryRepository.deleteSkill(id)
        }
    }

    fun deleteExperience(id: Long) {
        viewModelScope.launch {
            memoryRepository.deleteExperience(id)
        }
    }

    fun resetLearnedBrain() {
        viewModelScope.launch {
            memoryRepository.resetAllLearnedKnowledge()
            myraCore.logDiagnostic("MYRA_CORE", "All learned knowledge, skills, and experiences reset by user.")
        }
    }

    fun setTtsSpeechRate(rate: Float) {
        memoryRepository.setTtsSpeechRate(rate)
    }

    fun setTtsPitch(pitch: Float) {
        memoryRepository.setTtsPitch(pitch)
    }

    fun onAppForegrounded() {
        loadInstalledApps()
    }

    fun onAppBackgrounded() {
        stopListening()
    }

    override fun onCleared() {
        super.onCleared()
        ttsManager.release()
        sttManager?.stopListening()
        myraCore.cancelActiveRequest()
    }
}

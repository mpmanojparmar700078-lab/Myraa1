package com.example.brain

import com.example.models.TopicRecord
import com.example.models.TopicStatus
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * TopicManager manages dialogue topics, ensuring:
 * - Each topic has a unique topicId and human-readable label.
 * - Changing topics preserves all previous topic history and execution context.
 * - Returning to an older topic reactivates it without losing history.
 * - Messages and requests are associated with their relevant topic.
 */
class TopicManager {

    companion object {
        const val TOPIC_GENERAL = "topic_general"
        const val TOPIC_YOUTUBE = "topic_youtube"
        const val TOPIC_BROWSER = "topic_browser"
        const val TOPIC_FREE_FIRE = "topic_free_fire"
        const val TOPIC_MYRA_DEV = "topic_myra_dev"
        const val TOPIC_API_KEY = "topic_api_key"
        const val TOPIC_DEVICE_SETTINGS = "topic_device_settings"
    }

    private val topics = ConcurrentHashMap<String, TopicRecord>()
    private val topicHistory = ConcurrentLinkedDeque<String>() // Order of topic activations
    private var activeTopicId: String? = null

    init {
        // Initialize default general conversation topic
        val defaultTopic = TopicRecord(
            topicId = TOPIC_GENERAL,
            topicLabel = "सामान्य बातचीत (General Conversation)",
            topicStatus = TopicStatus.ACTIVE
        )
        topics[TOPIC_GENERAL] = defaultTopic
        topicHistory.add(TOPIC_GENERAL)
        activeTopicId = TOPIC_GENERAL
    }

    @Synchronized
    fun getActiveTopic(): TopicRecord {
        val curId = activeTopicId ?: TOPIC_GENERAL
        return topics[curId] ?: TopicRecord(
            topicId = curId,
            topicLabel = "सामान्य बातचीत",
            topicStatus = TopicStatus.ACTIVE
        ).also { topics[curId] = it }
    }

    @Synchronized
    fun getActiveTopicId(): String = activeTopicId ?: TOPIC_GENERAL

    /**
     * Determines whether the given query starts a new topic, continues the active topic,
     * or reactivates an older topic.
     */
    @Synchronized
    fun resolveTopicForQuery(normalizedText: String, rawText: String): TopicRecord {
        val detected = detectTopic(normalizedText, rawText)
        val current = getActiveTopic()

        if (detected == null) {
            // Continues active topic
            current.lastActiveAt = System.currentTimeMillis()
            return current
        }

        if (detected.topicId == current.topicId) {
            current.lastActiveAt = System.currentTimeMillis()
            return current
        }

        // Switching or returning to an existing/new topic
        val existing = topics[detected.topicId]
        val targetTopic = if (existing != null) {
            existing.topicStatus = TopicStatus.ACTIVE
            existing.lastActiveAt = System.currentTimeMillis()
            existing
        } else {
            val newTopic = TopicRecord(
                topicId = detected.topicId,
                topicLabel = detected.topicLabel,
                topicStatus = TopicStatus.ACTIVE
            )
            topics[detected.topicId] = newTopic
            newTopic
        }

        // Pause previous active topic (do NOT delete or mark completed)
        if (current.topicId != targetTopic.topicId) {
            current.topicStatus = TopicStatus.PAUSED
        }

        activeTopicId = targetTopic.topicId
        topicHistory.remove(targetTopic.topicId)
        topicHistory.addLast(targetTopic.topicId)
        return targetTopic
    }

    /**
     * Detects semantic topic from keywords or domain terms.
     */
    fun detectTopic(normalizedText: String, rawText: String): TopicCandidate? {
        val lower = normalizedText.lowercase()

        // 1. Myra development and Android source code
        if (lower.contains("source code") || lower.contains("code ke baare mein") ||
            lower.contains("myra ke source") || lower.contains("myra code") ||
            lower.contains("development") || lower.contains("android code") ||
            lower.contains("myra development") || lower.contains("architecture") ||
            lower.contains("source-code") || lower.contains("कोड")
        ) {
            return TopicCandidate(TOPIC_MYRA_DEV, "Myra विकास और सोर्स कोड (Myra Development)")
        }

        // 2. Free Fire Craftland / Free Fire specific discussion
        if (lower.contains("craftland") || lower.contains("free fire craftland") ||
            (lower.contains("free fire") && (lower.contains("website") || lower.contains("game") || lower.contains("code") || lower.contains("craft")))
        ) {
            return TopicCandidate(TOPIC_FREE_FIRE, "Free Fire Craftland")
        }

        // 3. YouTube video playback / YouTube search
        if (lower.contains("youtube") || lower.contains("yt") || lower.contains("यूट्यूब") ||
            lower.contains("video play") || lower.contains("latest video") || lower.contains("video chalao")
        ) {
            return TopicCandidate(TOPIC_YOUTUBE, "YouTube वीडियो प्लेबैक (YouTube Playback)")
        }

        // 4. Chrome / Web browsing
        if (lower.contains("chrome") || lower.contains("browser") || lower.contains("क्रोम") ||
            lower.contains("website kholo") || lower.contains("web search") || lower.contains("google search")
        ) {
            return TopicCandidate(TOPIC_BROWSER, "वेब ब्राउज़िंग (Web Browsing)")
        }

        // 5. Gemini API configuration
        if (lower.contains("api key") || lower.contains("gemini key") || lower.contains("apikey") ||
            lower.contains("gemini api")
        ) {
            return TopicCandidate(TOPIC_API_KEY, "Gemini API कॉन्फ़िगरेशन (API Key)")
        }

        // 6. Device Settings
        if (lower.contains("settings") || lower.contains("सेटिंग्स") || lower.contains("setting kholo")) {
            return TopicCandidate(TOPIC_DEVICE_SETTINGS, "डिवाइस सेटिंग्स (Device Settings)")
        }

        return null
    }

    /**
     * Associates a message ID with a topic.
     */
    @Synchronized
    fun associateMessage(topicId: String, messageId: String) {
        val topic = topics[topicId] ?: return
        if (!topic.relatedMessageIds.contains(messageId)) {
            topic.relatedMessageIds.add(messageId)
        }
    }

    /**
     * Associates a request ID with a topic.
     */
    @Synchronized
    fun associateRequest(topicId: String, requestId: Long) {
        val topic = topics[topicId] ?: return
        if (!topic.relatedRequestIds.contains(requestId)) {
            topic.relatedRequestIds.add(requestId)
        }
    }

    @Synchronized
    fun getTopic(topicId: String): TopicRecord? = topics[topicId]

    @Synchronized
    fun getAllTopics(): List<TopicRecord> {
        return topics.values.sortedByDescending { it.lastActiveAt }
    }

    @Synchronized
    fun getPreviousTopic(): TopicRecord? {
        val list = topicHistory.toList()
        return if (list.size >= 2) {
            val prevId = list[list.size - 2]
            topics[prevId]
        } else {
            null
        }
    }

    @Synchronized
    fun formatPreviousTopicResponse(): String {
        val prev = getPreviousTopic()
        return if (prev != null) {
            "हम पहले \"${prev.topicLabel}\" विषय पर बात कर रहे थे।"
        } else {
            val active = getActiveTopic()
            "हम वर्तमान में \"${active.topicLabel}\" विषय पर बात कर रहे हैं।"
        }
    }

    @Synchronized
    fun formatAllTopicsSummary(): String {
        val all = getAllTopics()
        if (all.isEmpty()) return "बातचीत में कोई विषय दर्ज नहीं है।"
        val sb = StringBuilder("बातचीत के विषय:\n")
        all.forEachIndexed { idx, t ->
            val statusStr = if (t.topicId == activeTopicId) " [सक्रिय]" else ""
            sb.append("${idx + 1}. ${t.topicLabel}$statusStr\n")
        }
        return sb.toString().trimEnd()
    }

    @Synchronized
    fun restoreTopics(persistedTopics: List<TopicRecord>) {
        if (persistedTopics.isEmpty()) return
        topics.clear()
        topicHistory.clear()

        val ordered = persistedTopics.sortedBy { it.lastActiveAt }
        for (record in ordered) {
            topics[record.topicId] = record
            topicHistory.remove(record.topicId)
            topicHistory.addLast(record.topicId)
        }

        if (!topics.containsKey(TOPIC_GENERAL)) {
            val defaultTopic = TopicRecord(
                topicId = TOPIC_GENERAL,
                topicLabel = "सामान्य बातचीत (General Conversation)",
                topicStatus = TopicStatus.PAUSED
            )
            topics[TOPIC_GENERAL] = defaultTopic
            topicHistory.addFirst(TOPIC_GENERAL)
        }

        val active = ordered.lastOrNull { it.topicStatus == TopicStatus.ACTIVE }
            ?: ordered.last()
        activeTopicId = active.topicId
    }

    @Synchronized
    fun clear() {
        topics.clear()
        topicHistory.clear()
        val defaultTopic = TopicRecord(
            topicId = TOPIC_GENERAL,
            topicLabel = "सामान्य बातचीत (General Conversation)",
            topicStatus = TopicStatus.ACTIVE
        )
        topics[TOPIC_GENERAL] = defaultTopic
        topicHistory.add(TOPIC_GENERAL)
        activeTopicId = TOPIC_GENERAL
    }
}

data class TopicCandidate(
    val topicId: String,
    val topicLabel: String
)

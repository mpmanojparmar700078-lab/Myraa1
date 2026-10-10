package com.example

import com.example.brain.ConversationContext
import com.example.brain.IntentClassifier
import com.example.brain.MyraResponseEngine
import com.example.brain.RecentRequestContext
import com.example.brain.TextNormalizer
import com.example.brain.TopicManager
import com.example.data.MessageEntity
import com.example.models.ApiKeyStatus
import com.example.models.ExecutionStatus
import com.example.models.IntentType
import com.example.models.MessageCategory
import com.example.models.MessageRole
import com.example.models.ParsedIntent
import com.example.models.RequestResult
import com.example.models.RequestState
import com.example.models.ResponseSource
import com.example.services.LocalCommandParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MyraTopicAndMemoryTest {

    private val parser = LocalCommandParser()
    private val responseEngine = MyraResponseEngine(apiKeyStatusProvider = { ApiKeyStatus.NOT_CONFIGURED })

    @Test
    fun testUniversalMessageEntityPersistenceFields() {
        val entity = MessageEntity(
            text = "youtube par desi gamer ka video play kro",
            isUser = true,
            timestamp = 1728470000000L,
            messageId = "msg_12345",
            conversationId = "conv_default",
            role = "USER",
            normalizedText = "youtube par desi gamer ka video play kro",
            actionType = "SEARCH_AND_PLAY",
            topicId = TopicManager.TOPIC_YOUTUBE,
            topicLabel = "YouTube Playback",
            parentMessageId = null,
            relatedRequestId = 101L,
            responseSource = "LOCAL_SYSTEM"
        )

        assertEquals("msg_12345", entity.messageId)
        assertEquals("USER", entity.role)
        assertTrue(entity.isUser)
        assertEquals(TopicManager.TOPIC_YOUTUBE, entity.topicId)
        assertEquals(101L, entity.relatedRequestId)
        assertEquals("LOCAL_SYSTEM", entity.responseSource)
    }

    @Test
    fun testTopicSwitchingPreservesHistoryAndDoesNotEraseContext() {
        val context = ConversationContext()

        // 1. Discuss YouTube topic
        context.recordUserMessage("youtube par video chalao")
        val activeTopic1 = context.topicManager.getActiveTopic()
        assertEquals(TopicManager.TOPIC_YOUTUBE, activeTopic1.topicId)
        context.recordAssistantResponse("यूट्यूब खोला जा रहा है।", intent = IntentType.SEARCH_AND_PLAY)

        // 2. Switch topic to Myra Development
        context.recordUserMessage("myra ke source code ke baare mein batao")
        val activeTopic2 = context.topicManager.getActiveTopic()
        assertEquals(TopicManager.TOPIC_MYRA_DEV, activeTopic2.topicId)
        context.recordAssistantResponse("मायरा का सोर्स कोड मॉड्यूलर आर्किटेक्चर पर आधारित है।", intent = IntentType.QUESTION)

        // 3. Verify previous topic is YouTube
        val prevTopic = context.topicManager.getPreviousTopic()
        assertNotNull(prevTopic)
        assertEquals(TopicManager.TOPIC_YOUTUBE, prevTopic?.topicId)

        // 4. Query topic recall: "pehle wala topic kya tha"
        val topicQuery = "pehle wala topic kya tha"
        val classification = IntentClassifier.classify(TextNormalizer.normalize(topicQuery), topicQuery)
        assertEquals(IntentType.TOPIC_QUERY, classification.intent)

        val topicResponse = context.formatPreviousTopicResponse()
        assertTrue("Must recall YouTube topic: $topicResponse", topicResponse.contains("YouTube") || topicResponse.contains("यूट्यूब"))

        // 5. Verify entire conversation history is intact (both topics are preserved)
        assertEquals(2, context.conversationHistory.filter { it.role == MessageRole.USER }.size)
        assertEquals(2, context.conversationHistory.filter { it.role == MessageRole.ASSISTANT }.size)
    }

    @Test
    fun testReactivatingOlderTopicPreservesHistory() {
        val context = ConversationContext()

        // Topic 1: API Key
        context.recordUserMessage("gemini api key lagao")
        assertEquals(TopicManager.TOPIC_API_KEY, context.topicManager.getActiveTopicId())

        // Topic 2: Free Fire
        context.recordUserMessage("free fire craftland code")
        assertEquals(TopicManager.TOPIC_FREE_FIRE, context.topicManager.getActiveTopicId())

        // Reactivate Topic 1: API Key
        context.recordUserMessage("api key lgi ya nhi")
        assertEquals(TopicManager.TOPIC_API_KEY, context.topicManager.getActiveTopicId())

        // Previous topic should now be Free Fire
        assertEquals(TopicManager.TOPIC_FREE_FIRE, context.topicManager.getPreviousTopic()?.topicId)
        val allTopics = context.topicManager.getAllTopics()
        assertTrue("Must contain both topics", allTopics.any { it.topicId == TopicManager.TOPIC_API_KEY })
        assertTrue("Must contain both topics", allTopics.any { it.topicId == TopicManager.TOPIC_FREE_FIRE })
    }

    @Test
    fun testRecallDistinctionUserQuestionVsUserCommand() {
        val context = ConversationContext()

        // Turn 1: User asks a question
        val question = "AI kya hota hai?"
        context.recordUserMessage(question)
        context.recordAssistantResponse("AI यानी Artificial Intelligence मशीनों की सोचने की क्षमता है।", intent = IntentType.QUESTION)

        // Query: "mene kya pucha"
        val recallQuestion = "mene kya pucha"
        val classified = IntentClassifier.classify(TextNormalizer.normalize(recallQuestion), recallQuestion)
        assertEquals(IntentType.CONTEXT_QUERY, classified.intent)

        context.recordUserMessage(recallQuestion)
        val replyQuestion = context.formatPreviousUserQuestionResponse()
        assertTrue("Must recall the exact question: $replyQuestion", replyQuestion.contains("AI kya hota hai?"))

        // Turn 2: User gives a command
        val command = "youtube par techno gamerz search karo"
        context.recordUserMessage(command)
        context.recentRequestContext.recordNewRequest(
            requestId = 201L,
            rawCommand = command,
            normalizedCommand = TextNormalizer.normalize(command),
            intent = ParsedIntent(type = IntentType.SEARCH, app = "YouTube", query = "techno gamerz"),
            targetApp = "YouTube",
            query = "techno gamerz"
        )
        context.recordAssistantResponse("YouTube पर Techno Gamerz सर्च किया गया।", intent = IntentType.SEARCH)

        // Query: "meri last request kya thi"
        val reqQuery = "meri last request kya thi"
        context.recordUserMessage(reqQuery)
        val replyReq = context.formatRecallMessage()
        assertTrue("Must recall command request: $replyReq", replyReq.contains("techno gamerz") || replyReq.contains("youtube"))
    }
}

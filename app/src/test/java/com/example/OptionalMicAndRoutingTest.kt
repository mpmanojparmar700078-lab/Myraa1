package com.example

import com.example.models.IntentType
import com.example.services.LocalCommandParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OptionalMicAndRoutingTest {
    private val parser = LocalCommandParser()

    @Test
    fun acknowledgementBeforeYoutubeSearchIsNotUsedAsQuery() {
        val result = parser.parse("ha or youtube search kro")
        assertTrue(result.handled)
        assertEquals(IntentType.OPEN_APP, result.intent?.type)
        assertEquals("youtube", result.intent?.app)
    }

    @Test
    fun chromeBrowserOpenIsAnAppLaunchNotAWebSearch() {
        val result = parser.parse("chrome browser kholo")
        assertTrue(result.handled)
        assertEquals(IntentType.OPEN_APP, result.intent?.type)
        assertEquals("chrome", result.intent?.app)
    }
}

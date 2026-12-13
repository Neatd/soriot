package com.soriot.api

import com.soriot.agent.LlmClient
import com.soriot.agent.LlmRoutes
import com.soriot.agent.VisionClient
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

/**
 * Starts the context with the real AI beans (no @Primary fakes), as production does.
 * Guards against wiring mistakes that fakes would hide, e.g. one provider class implementing
 * both LlmClient and VisionClient and turning into two candidates for the same injection point.
 * No network calls are made: clients are only constructed.
 */
@SpringBootTest(properties = [
    "spring.datasource.url=jdbc:h2:mem:soriot-wiring;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "soriot.gemini.api-key=test-key",
    "soriot.gemini.light-model=test-light",
    "soriot.openai.api-key=test-key",
    "soriot.openai.model=test-model",
])
class ContextWiringTest {
    @Autowired lateinit var routes: LlmRoutes
    @Autowired lateinit var vision: VisionClient
    @Autowired lateinit var llm: LlmClient

    @Test
    fun `production AI beans wire without ambiguity`() {
        assertNotNull(routes.light)
        assertFalse(vision is LlmClient)
        assertFalse(llm is VisionClient)
    }
}

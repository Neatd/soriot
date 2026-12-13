package com.soriot.infra

import com.fasterxml.jackson.databind.ObjectMapper
import com.soriot.agent.CircuitBreakerLlmClient
import com.soriot.agent.FailoverLlmClient
import com.soriot.agent.LlmClient
import com.soriot.agent.LlmRoutes
import com.soriot.agent.ProductSearch
import com.soriot.agent.VisionClient
import com.soriot.agent.WeatherProvider
import com.soriot.config.SoriotProperties
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Wires the agent's ports to real providers. Tests register @Primary fakes instead.
 *
 * Chat model chain:  Gemini (primary → GEMINI_FALLBACK_MODEL)  →  OpenAI-compatible provider (if configured)
 * Light route:       GEMINI_LIGHT_MODEL  →  the chain above (if configured)
 * Photo tagging stays on Gemini (vision).
 */
@Configuration
class AiConfig {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Exposed only as VisionClient (delegation), so it never competes with the chat LlmClient bean. */
    @Bean
    fun visionClient(props: SoriotProperties, mapper: ObjectMapper): VisionClient =
        object : VisionClient by GeminiClient(props.gemini, mapper) {}

    @Bean
    fun llmClient(props: SoriotProperties, mapper: ObjectMapper): LlmClient {
        // Exposed only as LlmClient: GeminiClient also implements VisionClient and must not become a second vision bean.
        val gemini: LlmClient = object : LlmClient by GeminiClient(props.gemini, mapper) {}
        val chain = if (!props.openai.enabled) gemini else FailoverLlmClient(gemini, OpenAiCompatibleClient(props.openai, mapper),
            onFailover = { log.warn("llm_failover from={} to={} reason={}", props.gemini.model, props.openai.model, it.message) })
        // After every provider has failed, answer from the rule engine immediately for 2 minutes instead of waiting on retries.
        return CircuitBreakerLlmClient(chain, openMs = 120_000)
    }

    @Bean
    fun llmRoutes(llm: LlmClient, props: SoriotProperties, mapper: ObjectMapper): LlmRoutes {
        val lightModel = props.gemini.lightModel
        if (lightModel.isBlank() || props.gemini.apiKey.isBlank()) return LlmRoutes(llm)
        val light: LlmClient = object : LlmClient by GeminiClient(props.gemini.copy(model = lightModel, fallbackModel = ""), mapper) {}
        return LlmRoutes(standard = llm, light = FailoverLlmClient(light, llm, cooldownMs = 120_000))
    }

    @Bean
    fun weatherProvider(): WeatherProvider = OpenMeteoClient()

    @Bean
    @ConditionalOnExpression("'\${soriot.serpapi-key:}' != ''")
    fun productSearch(props: SoriotProperties): ProductSearch = SerpApiShopping(props.serpapiKey)
}

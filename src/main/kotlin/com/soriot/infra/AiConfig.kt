package com.soriot.infra

import com.fasterxml.jackson.databind.ObjectMapper
import com.soriot.agent.ProductSearch
import com.soriot.agent.WeatherProvider
import com.soriot.config.SoriotProperties
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** Wires the agent's ports to real providers. Tests register @Primary fakes instead. */
@Configuration
class AiConfig {
    @Bean
    fun geminiClient(props: SoriotProperties, mapper: ObjectMapper) = GeminiClient(props.gemini, mapper)

    @Bean
    fun weatherProvider(): WeatherProvider = OpenMeteoClient()

    @Bean
    @ConditionalOnExpression("'\${soriot.serpapi-key:}' != ''")
    fun productSearch(props: SoriotProperties): ProductSearch = SerpApiShopping(props.serpapiKey)
}

package com.soriot.agent

import com.soriot.domain.GarmentDraft
import com.soriot.domain.WeatherInfo

/*
 * Ports between the agent and the outside world. The agent only sees these interfaces;
 * Spring adapters (Gemini, Open-Meteo, SerpAPI) implement them, tests replace them with fakes.
 */

enum class Role { USER, ASSISTANT, TOOL }

data class ToolSpec(val name: String, val description: String, val parameters: Map<String, Any?>)

data class ToolCall(val name: String, val args: Map<String, Any?>, val id: String? = null)

data class ToolResult(val name: String, val content: Map<String, Any?>, val id: String? = null)

data class Message(
    val role: Role,
    val text: String = "",
    val toolCalls: List<ToolCall> = emptyList(),
    val toolResults: List<ToolResult> = emptyList(),
    /** Provider-native content (e.g. Gemini parts with thought signatures), replayed untouched. */
    val raw: Any? = null,
)

data class Usage(val inputTokens: Int = 0, val outputTokens: Int = 0, val totalTokens: Int = 0) {
    operator fun plus(o: Usage) = Usage(inputTokens + o.inputTokens, outputTokens + o.outputTokens, totalTokens + o.totalTokens)
}

data class LlmTurn(
    val text: String,
    val toolCalls: List<ToolCall>,
    val raw: Any? = null,
    val usage: Usage = Usage(),
    /** Model that actually answered (differs from the primary when the fallback kicked in). */
    val model: String = "",
)

/** External provider failed (LLM, weather, shopping). Shown to users as a clear message, HTTP 503. */
class ProviderUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class LocationNotFoundException(message: String) : RuntimeException(message)

interface LlmClient {
    val model: String
    fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): LlmTurn
}

interface VisionClient {
    fun tagGarment(image: ByteArray): GarmentDraft
    fun describe(image: ByteArray): String
}

interface WeatherProvider {
    fun forecast(city: String, daysAhead: Int): WeatherInfo
}

data class Product(
    val title: String,
    val merchant: String,
    val price: Double?,
    val priceText: String,
    val link: String,
    val image: String? = null,
    val id: String = "",
    val query: String = "",
)

interface ProductSearch {
    fun search(query: String, maxPrice: Int?, limit: Int): List<Product>
}

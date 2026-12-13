package com.soriot.infra

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.soriot.agent.LlmClient
import com.soriot.agent.LlmTurn
import com.soriot.agent.Message
import com.soriot.agent.ProviderUnavailableException
import com.soriot.agent.Role
import com.soriot.agent.ToolCall
import com.soriot.agent.ToolSpec
import com.soriot.agent.Usage
import com.soriot.config.SoriotProperties
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.client.body
import java.net.http.HttpClient
import java.time.Duration

/**
 * Second LLM provider for failover, over the widely supported Chat Completions format
 * (`POST {baseUrl}/chat/completions` with function tools). One adapter covers OpenAI and the many
 * providers and local servers that expose the same API; only the base URL, key and model change.
 *
 * Unlike Gemini there is no provider-native content to replay: messages are rebuilt from text and
 * tool calls, so a conversation that started on Gemini can continue here mid-turn.
 */
class OpenAiCompatibleClient(private val props: SoriotProperties.OpenAi, private val mapper: ObjectMapper) : LlmClient {
    private val log = LoggerFactory.getLogger(javaClass)
    override val model: String = props.model

    private val http: RestClient = RestClient.builder()
        .baseUrl(props.baseUrl.trimEnd('/'))
        .requestFactory(JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build())
            .apply { setReadTimeout(props.timeout) })
        .build()

    override fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): LlmTurn {
        val body = mapOf(
            "model" to props.model,
            "messages" to toMessages(system, messages),
            "tools" to tools.map { mapOf("type" to "function", "function" to mapOf(
                "name" to it.name, "description" to it.description, "parameters" to it.parameters)) },
            "tool_choice" to "auto",
        )
        val response = post(body)
        val message = response.path("choices").path(0).path("message")
        val text = message.path("content").takeIf { it.isTextual }?.asText().orEmpty()
        val calls = message.path("tool_calls").map { tc ->
            val fn = tc.path("function")
            val args: Map<String, Any?> = runCatching { mapper.readValue<Map<String, Any?>>(fn.path("arguments").asText("{}")) }
                .getOrDefault(emptyMap())
            ToolCall(fn.path("name").asText(), args, tc.path("id").takeIf { it.isTextual }?.asText())
        }
        if (text.isBlank() && calls.isEmpty()) {
            throw ProviderUnavailableException("AI가 빈 응답을 반환했습니다(사유: ${response.path("choices").path(0).path("finish_reason").asText("unknown")}).")
        }
        val u = response.path("usage")
        return LlmTurn(text, calls, raw = null,
            usage = Usage(u.path("prompt_tokens").asInt(), u.path("completion_tokens").asInt(), u.path("total_tokens").asInt()),
            model = response.path("model").asText(props.model))
    }

    /** Tool results must reference the id of the call they answer; ids are assigned by position when a provider gave none. */
    private fun toMessages(system: String, messages: List<Message>): List<Map<String, Any?>> {
        val out = mutableListOf<Map<String, Any?>>(mapOf("role" to "system", "content" to system))
        var pendingIds = emptyList<String>()
        messages.forEachIndexed { index, m ->
            when (m.role) {
                Role.USER -> out += mapOf("role" to "user", "content" to m.text)
                Role.ASSISTANT -> {
                    pendingIds = m.toolCalls.mapIndexed { i, c -> c.id ?: "call_${index}_$i" }
                    out += buildMap<String, Any?> {
                        put("role", "assistant")
                        put("content", m.text.ifBlank { null })
                        if (m.toolCalls.isNotEmpty()) put("tool_calls", m.toolCalls.mapIndexed { i, c ->
                            mapOf("id" to pendingIds[i], "type" to "function",
                                "function" to mapOf("name" to c.name, "arguments" to mapper.writeValueAsString(c.args)))
                        })
                    }
                }
                Role.TOOL -> m.toolResults.forEachIndexed { i, r ->
                    out += mapOf("role" to "tool", "tool_call_id" to (pendingIds.getOrNull(i) ?: r.id ?: "call_${index}_$i"),
                        "content" to mapper.writeValueAsString(r.content))
                }
            }
        }
        return out
    }

    private fun post(body: Any): JsonNode {
        if (props.apiKey.isBlank() || props.model.isBlank()) throw ProviderUnavailableException("보조 AI가 설정되지 않았습니다.")
        var lastStatus: Int? = null
        var lastError: Exception? = null
        for (attempt in 0..RETRIES) {
            try {
                return http.post().uri("/chat/completions")
                    .header("Authorization", "Bearer ${props.apiKey}")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body<JsonNode>() ?: throw ProviderUnavailableException("AI 응답이 비어 있습니다.")
            } catch (e: RestClientResponseException) {
                lastStatus = e.statusCode.value()
                lastError = e
                log.warn("openai_compat_error model={} status={} attempt={} body={}", props.model, lastStatus, attempt, e.responseBodyAsString.take(300))
                if (lastStatus in setOf(400, 401, 403, 404)) break
            } catch (e: ResourceAccessException) {
                lastError = e
                log.warn("openai_compat_io_error model={} attempt={} message={}", props.model, attempt, e.message)
            }
            if (attempt < RETRIES) Thread.sleep(if (lastStatus == 429) 3000L * (attempt + 1) else 1000L * (attempt + 1))
        }
        val message = when (lastStatus) {
            401, 403 -> "보조 AI의 API 키가 올바르지 않습니다."
            404 -> "보조 AI 모델 '${props.model}'을 찾을 수 없습니다."
            429 -> "AI 사용 한도를 초과했습니다. 잠시 후 다시 시도해 주세요."
            else -> "AI 응답을 받지 못했습니다. 잠시 후 다시 시도해 주세요."
        }
        throw ProviderUnavailableException(message, lastError)
    }

    private companion object {
        const val RETRIES = 1
    }
}

package com.soriot.application

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.soriot.agent.AgentContext
import com.soriot.agent.AgentResult
import com.soriot.agent.LlmClient
import com.soriot.agent.PastTurn
import com.soriot.agent.ProductSearch
import com.soriot.agent.StylistAgent
import com.soriot.agent.VisionClient
import com.soriot.agent.WeatherProvider
import com.soriot.config.SoriotProperties
import com.soriot.domain.Budget
import com.soriot.domain.GarmentDraft
import com.soriot.persistence.ConversationEntity
import com.soriot.persistence.ConversationRepository
import com.soriot.persistence.MessageEntity
import com.soriot.persistence.MessageRepository
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Service
import java.time.Duration
import java.util.UUID

/**
 * Use case: one chat turn with the stylist agent.
 * Loads closet + history, runs the agent (no DB transaction is held during the slow LLM calls),
 * persists the turn with its full trace, and records metrics for operations.
 */
@Service
class StylistService(
    private val closet: ClosetService,
    private val images: ImageService,
    private val limiter: UsageLimiter,
    private val profiles: ProfileService,
    private val conversations: ConversationRepository,
    private val messages: MessageRepository,
    private val llm: LlmClient,
    private val vision: VisionClient,
    private val weather: WeatherProvider,
    private val shopping: ObjectProvider<ProductSearch>,
    private val mapper: ObjectMapper,
    private val meters: MeterRegistry,
    props: SoriotProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val agent = StylistAgent(llm, maxSteps = props.agent.maxSteps)

    fun listConversations(userId: String) = conversations.findByUserIdOrderByCreatedAtDesc(userId)
        .map { mapOf("id" to it.id, "title" to it.title, "createdAt" to it.createdAt) }

    fun createConversation(userId: String): String =
        conversations.save(ConversationEntity(UUID.randomUUID().toString(), userId, "새 대화")).id

    /** Stored turns for the UI: user turns as {role, reply}, assistant turns as the full AgentResult + role. */
    fun history(userId: String, conversationId: String): List<Map<String, Any?>> {
        requireConversation(userId, conversationId)
        return messages.findByConversationIdOrderByIdAsc(conversationId).map { m ->
            val body: Map<String, Any?> = mapper.readValue(m.body)
            body + ("role" to m.role)
        }
    }

    fun chat(userId: String, conversationId: String, message: String): AgentResult {
        val conversation = requireConversation(userId, conversationId)
        limiter.consume(userId)
        val past = messages.findByConversationIdOrderByIdAsc(conversationId).map { m ->
            if (m.role == "user") PastTurn(true, mapper.readValue<Map<String, Any?>>(m.body)["reply"].toString())
            else mapper.readValue<AgentResult>(m.body).let { PastTurn(false, it.reply, it.outfits) }
        }
        val ctx = AgentContext(
            ownerId = userId,
            closet = closet.list(userId).associateBy { it.id },
            weather = weather, shopping = shopping.ifAvailable, vision = vision,
            imageLoader = { id -> images.load(userId, id) },
            userBudget = Budget.explicitCeiling(message),
            preferences = profiles.preferences(userId),
        )
        val result = agent.run(message, past, ctx)
        record(conversation, message, result)
        observe(result)
        return result
    }

    fun autotag(userId: String, imageId: String): GarmentDraft {
        val image = images.load(userId, imageId) ?: throw NotFoundException("사진을 찾을 수 없습니다.")
        limiter.consume(userId)
        return meters.timer("soriot.vision.autotag").recordCallable { vision.tagGarment(image) }!!
    }

    private fun requireConversation(userId: String, id: String) =
        conversations.findByIdAndUserId(id, userId) ?: throw NotFoundException("대화를 찾을 수 없습니다.")

    private fun record(conversation: ConversationEntity, message: String, result: AgentResult) {
        if (conversation.title == "새 대화") {
            conversation.title = message.take(30)
            conversations.save(conversation)
        }
        messages.save(MessageEntity(conversation.id, "user", mapper.writeValueAsString(mapOf("reply" to message))))
        messages.save(MessageEntity(conversation.id, "assistant", mapper.writeValueAsString(result)))
    }

    /** Operational signals: latency, token usage, tool usage, guardrail repairs (visible via /actuator/metrics). */
    private fun observe(result: AgentResult) {
        val m = result.metrics
        meters.timer("soriot.agent.latency").record(Duration.ofMillis((m["latency_ms"] as Number).toLong()))
        meters.counter("soriot.agent.tokens").increment((m["total_tokens"] as Number).toDouble())
        meters.counter("soriot.agent.guardrail.repairs").increment((m["guardrail_repairs"] as Number).toDouble())
        result.trace.filter { it["type"] == "tool" }.forEach {
            meters.counter("soriot.agent.tool.calls", "tool", it["name"].toString(), "ok", it["ok"].toString()).increment()
        }
        meters.counter("soriot.agent.quality.reviews").increment((m["quality_reviews"] as Number).toDouble())
        log.info("agent_turn latency_ms={} llm_calls={} tool_calls={} repairs={} reviews={} tokens={} outfits={} products={} prompt={}",
            m["latency_ms"], m["llm_calls"], m["tool_calls"], m["guardrail_repairs"], m["quality_reviews"], m["total_tokens"],
            result.outfits.size, result.products.size, m["prompt_version"])
    }
}

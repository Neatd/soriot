package com.soriot.agent

import com.soriot.domain.Colors
import com.soriot.domain.Garment
import com.soriot.domain.ItemResolver
import com.soriot.domain.Styling
import com.soriot.domain.WeatherInfo

data class OutfitView(
    val title: String,
    val itemIds: List<String>,
    val items: List<Garment>,
    val reason: String,
    val score: Int,
    val warnings: List<String>,
)

data class AgentResult(
    val reply: String,
    val outfits: List<OutfitView> = emptyList(),
    val products: List<Product> = emptyList(),
    val weather: WeatherInfo? = null,
    val trace: List<Map<String, Any?>> = emptyList(),
    val metrics: Map<String, Any?> = emptyMap(),
)

/** A previous turn, used to rebuild short conversation memory ("그 셔츠" must still resolve). */
data class PastTurn(val fromUser: Boolean, val text: String, val outfits: List<OutfitView> = emptyList())

/**
 * The agent loop: think → call tools → observe → … → final_answer → guardrail.
 *
 * The model can *propose* anything, but only outfits that pass [Styling.validateOutfit] against the
 * user's real closet, and products a tool actually returned, reach the user. If the final answer
 * fails the guardrail, the problems go back as a tool result and the model gets a bounded number
 * of repair attempts (self-correction).
 *
 * Two gates:
 *  - hard: things that must never reach the user (invented IDs, impossible outfits, fake products) → up to [maxRepairs]
 *  - quality (soft): things a good stylist would fix (weather mismatch, color clash, ignoring the item the user
 *    asked about, avoided colors, disliked or duplicate outfits) → one review round; the model may keep its
 *    choice if it explains why.
 */
class StylistAgent(
    private val llm: LlmClient,
    private val maxSteps: Int = 8,
    private val maxRepairs: Int = 2,
    private val maxQualityReviews: Int = 1,
    private val clock: () -> Long = System::nanoTime,
) {
    data class Verdict(
        val problems: List<String>,
        val quality: List<String>,
        val outfits: List<OutfitView>,
        val products: List<Product>,
    ) {
        val accepted get() = problems.isEmpty()
    }

    fun run(message: String, history: List<PastTurn>, ctx: AgentContext): AgentResult {
        val started = clock()
        ctx.referenced = ItemResolver.resolve(message, ctx.closet.values)
        val system = Prompts.system(ctx.closet, ctx.userBudget, ctx.preferences, ctx.referenced)
        val messages = historyMessages(history).toMutableList().apply { add(Message(Role.USER, message)) }
        val trace = mutableListOf<Map<String, Any?>>()
        var usage = Usage()
        var toolCalls = 0
        var repairs = 0
        var reviews = 0
        var rejected = 0
        var result: AgentResult? = null

        loop@ for (step in 1..maxSteps) {
            val t0 = clock()
            val turn = llm.complete(system, messages, Tools.specs())
            usage += turn.usage
            trace += mapOf("step" to step, "type" to "llm", "ms" to ms(t0), "tokens" to turn.usage.totalTokens, "model" to turn.model,
                "thought" to turn.text.take(300), "calls" to turn.toolCalls.map { it.name })
            messages += Message(Role.ASSISTANT, turn.text, turn.toolCalls, raw = turn.raw)

            if (turn.toolCalls.isEmpty()) { // answered in plain text instead of final_answer
                result = AgentResult(reply = turn.text.trim())
                break
            }
            val results = mutableListOf<ToolResult>()
            for (call in turn.toolCalls) {
                if (call.name == Tools.FINAL_ANSWER) {
                    val verdict = checkFinalAnswer(call.args, ctx)
                    val reviewQuality = verdict.accepted && verdict.quality.isNotEmpty() && reviews < maxQualityReviews
                    trace += mapOf("step" to step, "type" to "guardrail", "accepted" to (verdict.accepted && !reviewQuality),
                        "problems" to verdict.problems, "quality" to verdict.quality)
                    if (reviewQuality) {
                        reviews++
                        results += ToolResult(call.name, mapOf("accepted" to false, "quality_review" to verdict.quality,
                            "instruction" to "스타일리스트 품질 점검 의견입니다. 고칠 수 있으면 고쳐서, 의도한 선택이면 reply에 이유를 적어 final_answer를 다시 호출하세요."), call.id)
                        continue
                    }
                    if (verdict.accepted || repairs >= maxRepairs) {
                        var reply = call.args["reply"]?.toString()?.trim().orEmpty()
                        if (!verdict.accepted) reply += "\n\n(검증을 통과하지 못한 제안 일부는 제외했어요.)"
                        result = AgentResult(reply, verdict.outfits, verdict.products)
                        break@loop
                    }
                    repairs++
                    rejected += verdict.problems.size
                    results += ToolResult(call.name, mapOf("accepted" to false, "problems" to verdict.problems,
                        "instruction" to "문제를 고친 뒤 final_answer를 다시 호출하세요."), call.id)
                    continue
                }
                toolCalls++
                val t1 = clock()
                val output = Tools.execute(call.name, ctx, call.args)
                trace += mapOf("step" to step, "type" to "tool", "name" to call.name, "args" to call.args,
                    "ok" to !output.containsKey("error"), "ms" to ms(t1), "result" to MiniJson.preview(output))
                results += ToolResult(call.name, output, call.id)
            }
            messages += Message(Role.TOOL, toolResults = results)
        }

        val final = result ?: AgentResult("요청을 처리하는 데 단계가 너무 많이 필요했어요. 조금 더 구체적으로 다시 말씀해 주세요.")
        return final.copy(
            weather = ctx.weatherInfo,
            trace = trace,
            metrics = mapOf(
                "latency_ms" to ms(started), "llm_calls" to trace.count { it["type"] == "llm" },
                "tool_calls" to toolCalls, "guardrail_repairs" to repairs, "quality_reviews" to reviews, "guardrail_rejected_items" to rejected,
                "model" to ((trace.lastOrNull { it["type"] == "llm" }?.get("model") as? String)?.ifBlank { null } ?: llm.model), "prompt_version" to Prompts.VERSION,
                "input_tokens" to usage.inputTokens, "output_tokens" to usage.outputTokens, "total_tokens" to usage.totalTokens,
            ),
        )
    }

    /**
     * Guardrail. Hard problems: invented IDs, impossible outfits, fake or over-budget products, empty reply.
     * Quality notes: weather mismatch, color clash, ignored referenced item, avoided color, disliked/duplicate outfit.
     */
    fun checkFinalAnswer(args: Map<String, Any?>, ctx: AgentContext): Verdict {
        val problems = mutableListOf<String>()
        val quality = mutableListOf<String>()
        val outfits = mutableListOf<OutfitView>()
        val products = mutableListOf<Product>()
        val prefs = ctx.preferences
        (args["outfits"] as? List<*>).orEmpty().forEachIndexed { i, raw ->
            val outfit = raw as? Map<*, *> ?: return@forEachIndexed
            val ids = (outfit["item_ids"] as? List<*>).orEmpty().mapNotNull { it?.toString() }
            val check = Styling.validateOutfit(ids, ctx.closet, temperature = ctx.temperature)
            val label = "코디 ${i + 1}"
            if (!check.valid) {
                problems += "$label: ${check.errors.joinToString("; ")}"
                return@forEachIndexed
            }
            val items = check.itemIds.map { ctx.closet.getValue(it) }
            if (ctx.weatherInfo != null) {
                check.warnings.filter { w -> listOf("아우터가 필요", "덥게", "맞지 않는 옷").any { it in w } }
                    .forEach { quality += "$label: 날씨와 맞지 않음 ($it)" }
            }
            val harmony = Colors.harmony(items.map { it.colors }, items.map { it.pattern })
            if (harmony.score < 50) quality += "$label: 색 조합이 부딪힘 (${harmony.problems.joinToString(", ")})"
            items.filter { g -> g.colors.any { Colors.family(it) in prefs.avoidFamilies } }
                .forEach { quality += "$label: 사용자가 피하는 색의 옷 포함 (${it.title})" }
            if (prefs.dislikedOutfits.any { it.toSet() == check.itemIds.toSet() }) quality += "$label: 사용자가 별로라고 한 조합"
            if (outfits.any { it.itemIds.toSet() == check.itemIds.toSet() }) quality += "$label: 앞의 코디와 똑같음"
            outfits += OutfitView(
                title = outfit["title"]?.toString()?.takeIf { it.isNotBlank() } ?: label,
                itemIds = check.itemIds, items = items,
                reason = outfit["reason"]?.toString().orEmpty(), score = check.score, warnings = check.warnings,
            )
        }
        val referencedIds = ctx.referenced.map { it.item.id }.toSet()
        if (outfits.isNotEmpty() && referencedIds.isNotEmpty() && outfits.none { o -> o.itemIds.any { it in referencedIds } }) {
            quality += "사용자가 언급한 옷(${ctx.referenced.joinToString(", ") { it.item.title }})이 어떤 코디에도 없음"
        }
        (args["product_ids"] as? List<*>).orEmpty().mapNotNull { it?.toString() }.forEach { pid ->
            val product = ctx.products[pid]
            val budget = ctx.userBudget
            when {
                product == null -> problems += "상품 ID '$pid'는 search_products 결과에 없음"
                budget != null && product.price != null && product.price > budget ->
                    problems += "상품 '$pid'가 예산 %,d원을 초과".format(budget)
                else -> products += product
            }
        }
        if (args["reply"]?.toString().isNullOrBlank()) problems += "reply가 비어 있음"
        return Verdict(problems, quality, outfits, products)
    }

    private fun ms(since: Long) = (clock() - since) / 1_000_000

    companion object {
        const val HISTORY_TURNS = 6

        fun historyMessages(history: List<PastTurn>): List<Message> = history.takeLast(HISTORY_TURNS * 2).map { turn ->
            if (turn.fromUser) return@map Message(Role.USER, turn.text)
            val summary = turn.outfits.joinToString("\n") { o ->
                "- ${o.title}: " + o.items.joinToString(", ") { "${it.title}(${it.id})" }
            }
            Message(Role.ASSISTANT, if (summary.isEmpty()) turn.text.ifBlank { "(응답)" } else "${turn.text}\n[이전에 제안한 코디]\n$summary")
        }
    }
}

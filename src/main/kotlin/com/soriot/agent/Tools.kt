package com.soriot.agent

import com.soriot.domain.Category
import com.soriot.domain.Garment
import com.soriot.domain.ItemResolver
import com.soriot.domain.Preferences
import com.soriot.domain.RecommendRequest
import com.soriot.domain.Season
import com.soriot.domain.Styling
import com.soriot.domain.WeatherInfo

/**
 * Per-request state shared by the tools. Handlers never trust the model: IDs are checked against
 * the user's closet, budgets are clamped to what the user explicitly said, results are plain JSON.
 */
class AgentContext(
    val ownerId: String,
    val closet: Map<String, Garment>,
    val weather: WeatherProvider? = null,
    val shopping: ProductSearch? = null,
    val vision: VisionClient? = null,
    val imageLoader: ((String) -> ByteArray?)? = null,
    /** Explicit ceiling parsed from the user's own words (see Budget). */
    val userBudget: Int? = null,
    /** Profile + feedback-learned preferences (personalization). */
    val preferences: Preferences = Preferences(),
) {
    /** Closet items the current message refers to (filled by the agent with ItemResolver). */
    var referenced: List<ItemResolver.Match> = emptyList()
    val products = linkedMapOf<String, Product>()
    var weatherInfo: WeatherInfo? = null
    var productSearches = 0
    val temperature: Double? get() = weatherInfo?.feelsLikeAvg
}

/** Typed, forgiving access to model-provided arguments (numbers may arrive as Int, Long or Double). */
class Args(private val raw: Map<String, Any?>) {
    fun str(key: String): String? = raw[key]?.toString()?.takeIf { it.isNotBlank() }
    fun int(key: String): Int? = when (val v = raw[key]) {
        null -> null
        is Number -> v.toInt()
        else -> v.toString().toIntOrNull() ?: throw IllegalArgumentException("'$key'는 정수여야 합니다: $v")
    }
    fun double(key: String): Double? = when (val v = raw[key]) {
        null -> null
        is Number -> v.toDouble()
        else -> v.toString().toDoubleOrNull()
    }
    fun strList(key: String): List<String> = (raw[key] as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList()
    fun season(key: String): Season? = str(key)?.let { s -> Season.entries.firstOrNull { it.name == s.uppercase() } }
    fun category(key: String): Category? = str(key)?.let { c -> Category.entries.firstOrNull { it.name == c.uppercase() } }
}

class Tool(val spec: ToolSpec, val handler: (AgentContext, Args) -> Map<String, Any?>)

object Tools {
    const val FINAL_ANSWER = "final_answer"
    const val MAX_PRODUCT_SEARCHES = 3

    // ------------------------------------------------------------------------- JSON schema helpers
    private fun obj(properties: Map<String, Any?>, required: List<String> = emptyList()): Map<String, Any?> =
        buildMap {
            put("type", "object")
            put("properties", properties)
            if (required.isNotEmpty()) put("required", required)
        }

    private fun str(description: String? = null) = buildMap<String, Any?> {
        put("type", "string"); if (description != null) put("description", description)
    }

    private fun int(description: String? = null) = buildMap<String, Any?> {
        put("type", "integer"); if (description != null) put("description", description)
    }

    private val ids = mapOf("type" to "array", "items" to mapOf("type" to "string"))
    private val seasonSchema = mapOf("type" to "string", "enum" to Season.entries.map { it.name },
        "description" to "계절 (간절기는 SPRING/AUTUMN)")

    // ------------------------------------------------------------------------- handlers
    private fun searchCloset(ctx: AgentContext, a: Args): Map<String, Any?> {
        var items = ctx.closet.values.toList()
        a.category("category")?.let { c -> items = items.filter { it.category == c } }
        a.season("season")?.let { s -> items = items.filter { it.seasons.isEmpty() || s in it.seasons } }
        a.str("color")?.let { c -> items = items.filter { g -> g.colors.any { it.contains(c) || c.contains(it) } } }
        a.int("min_formality")?.let { m -> items = items.filter { (it.formality ?: 3) >= m } }
        a.int("max_formality")?.let { m -> items = items.filter { (it.formality ?: 3) <= m } }
        a.str("keyword")?.let { keyword ->
            val words = keyword.split(" ").filter { it.isNotBlank() }
            fun hits(g: Garment): Int {
                val text = (listOf(g.title, g.subcategory, g.description) + g.tags + g.colors).joinToString(" ")
                return words.count { text.contains(it) }
            }
            items = items.filter { hits(it) > 0 }.sortedByDescending(::hits)
        }
        val limit = a.int("limit") ?: 40
        return mapOf("count" to items.size, "items" to items.take(limit).map { it.brief() })
    }

    private fun getWeather(ctx: AgentContext, a: Args): Map<String, Any?> {
        val provider = ctx.weather ?: return mapOf("error" to "날씨 도구를 사용할 수 없습니다. 사용자에게 기온을 물어보세요.")
        return try {
            val info = provider.forecast(a.str("city") ?: "서울", (a.int("days_ahead") ?: 0).coerceIn(0, 6))
            ctx.weatherInfo = info
            info.toMap()
        } catch (e: LocationNotFoundException) {
            mapOf("error" to e.message)
        }
    }

    private fun recommend(ctx: AgentContext, a: Args): Map<String, Any?> {
        val temperature = a.double("temperature") ?: ctx.temperature
        val result = Styling.recommendOutfits(ctx.closet.values.toList(), RecommendRequest(
            season = a.season("season"), temperature = temperature,
            occasionTags = a.strList("occasion_tags"), targetFormality = a.int("target_formality"),
            anchorId = a.str("anchor_id"), excludeIds = a.strList("exclude_ids"),
            count = (a.int("count") ?: 5).coerceIn(1, 5),
        ), ctx.preferences)
        return mapOf(
            "candidates" to result.outfits.map { o ->
                mapOf("item_ids" to o.itemIds, "titles" to o.items.map { it.title }, "score" to o.score,
                    "why" to o.reason, "warnings" to o.warnings)
            },
            "notice" to result.notice, "season_used" to result.season?.name, "temperature_used" to temperature,
        )
    }

    private fun validate(ctx: AgentContext, a: Args): Map<String, Any?> =
        Styling.validateOutfit(a.strList("item_ids"), ctx.closet, a.season("season"),
            a.double("temperature") ?: ctx.temperature).toMap()

    private fun findPairings(ctx: AgentContext, a: Args): Map<String, Any?> {
        val report = Styling.pairings(ctx.closet.values.toList(), a.str("item_id") ?: "")
            ?: return mapOf("error" to "옷장에서 찾을 수 없는 ID입니다.")
        return mapOf(
            "item" to report.item.brief(),
            "best_partners" to report.bestPartners.mapKeys { it.key.name }
                .mapValues { (_, list) -> list.map { mapOf("id" to it.id, "title" to it.title, "score" to it.score) } },
            "outfits" to report.outfits.map { mapOf("item_ids" to it.itemIds, "score" to it.score) },
        )
    }

    private fun gaps(ctx: AgentContext, a: Args): Map<String, Any?> {
        val report = Styling.closetGaps(ctx.closet.values.toList(), (a.int("top_k") ?: 3).coerceIn(1, 5))
        return mapOf(
            "current_outfits" to report.currentOutfits,
            "suggestions" to report.suggestions.map {
                mapOf("title" to it.title, "category" to it.category.name, "new_outfits" to it.newOutfits,
                    "search_query" to it.searchQuery, "tags" to it.tags)
            },
            "method" to report.method,
        )
    }

    private fun searchProducts(ctx: AgentContext, a: Args): Map<String, Any?> {
        val shopping = ctx.shopping
            ?: return mapOf("error" to "상품 검색 키(SERPAPI_KEY)가 설정되지 않아 검색할 수 없습니다. 검색어만 제안하세요.")
        if (ctx.productSearches >= MAX_PRODUCT_SEARCHES) {
            return mapOf("error" to "상품 검색은 한 번의 요청에 ${MAX_PRODUCT_SEARCHES}회까지입니다. 지금까지의 결과로 답하세요.")
        }
        val raw = a.str("query") ?: return mapOf("error" to "query가 필요합니다.")
        // Deterministic personalization: shopping results differ a lot by gender, so add it when the model forgot.
        val gender = ctx.preferences.profile.gender
        val query = if (gender.isNotBlank() && !raw.contains(gender)) "$gender $raw" else raw
        ctx.productSearches++
        val maxPrice = listOfNotNull(a.int("max_price"), ctx.userBudget).minOrNull()
        val found = try {
            shopping.search(query, maxPrice, (a.int("limit") ?: 4).coerceIn(1, 5))
        } catch (e: ProviderUnavailableException) {
            return mapOf("error" to e.message)
        }
        val listed = found.map { p ->
            val stored = p.copy(id = "p${ctx.products.size + 1}", query = query)
            ctx.products[stored.id] = stored
            mapOf("id" to stored.id, "title" to stored.title, "merchant" to stored.merchant,
                "price" to stored.price, "price_text" to stored.priceText)
        }
        return mapOf("query" to query, "max_price_applied" to maxPrice, "products" to listed)
    }

    private fun describeGarment(ctx: AgentContext, a: Args): Map<String, Any?> {
        val item = ctx.closet[a.str("item_id") ?: ""] ?: return mapOf("error" to "옷장에 없는 ID입니다.")
        val info = item.brief().toMutableMap()
        val image = item.imageId?.let { id -> ctx.imageLoader?.invoke(id) }
        if (image != null && ctx.vision != null) {
            info["visual_description"] = ctx.vision.describe(image)
        } else {
            info["note"] = "사진이 없어 등록 정보만 있습니다."
        }
        return info
    }

    // ------------------------------------------------------------------------- registry
    val all: List<Tool> = listOf(
        Tool(ToolSpec("search_closet", "사용자 옷장에서 옷을 찾는다. 필터 없이 호출하면 전체 목록(요약)을 돌려준다.", obj(mapOf(
            "category" to mapOf("type" to "string", "enum" to Category.entries.map { it.name }),
            "season" to seasonSchema,
            "color" to str("한국어 색상. 예: 블랙, 네이비"),
            "keyword" to str("제목·태그·설명 검색어. 예: '셔츠 출근'"),
            "min_formality" to int("1(운동복)~5(정장)"),
            "max_formality" to int(),
            "limit" to int(),
        ))), ::searchCloset),
        Tool(ToolSpec("get_weather", "실제 일기예보(최고/최저기온, 강수확률, 레이어링 조언)를 조회한다. " +
            "날씨·오늘·내일·주말 등 날짜가 언급되면 사용한다.", obj(mapOf(
            "city" to str("도시 이름. 언급이 없으면 '서울'"),
            "days_ahead" to int("0=오늘, 1=내일 … 최대 6"),
        ))), ::getWeather),
        Tool(ToolSpec("recommend_outfit_candidates",
            "옷장에서 규칙 검증(구성·색 조화·계절·기온·격식)을 통과한 코디 후보를 점수순으로 생성한다. " +
                "코디 요청이면 먼저 호출하고, 결과 중 상황에 가장 맞는 것을 골라 설명한다.", obj(mapOf(
            "season" to seasonSchema,
            "temperature" to mapOf("type" to "number", "description" to "체감 평균기온(°C). get_weather 결과가 있으면 자동 적용"),
            "occasion_tags" to mapOf("type" to "array", "items" to mapOf("type" to "string"),
                "description" to "예: ['출근'], ['데이트'], ['하객']"),
            "target_formality" to int("원하는 격식 1~5. 출근 3~4, 하객 4~5, 운동 1"),
            "anchor_id" to str("반드시 포함할 옷 ID"),
            "exclude_ids" to ids,
            "count" to int(),
        ))), ::recommend),
        Tool(ToolSpec("validate_outfit", "직접 조합한 코디가 규칙을 통과하는지 검사한다 (없는 ID, 구성, 색 조화, 계절, 기온).", obj(mapOf(
            "item_ids" to ids, "season" to seasonSchema, "temperature" to mapOf("type" to "number"),
        ), listOf("item_ids"))), ::validate),
        Tool(ToolSpec("find_pairings", "특정 옷 하나와 가장 잘 어울리는 보유 아이템과 완성 코디를 찾는다.",
            obj(mapOf("item_id" to str()), listOf("item_id"))), ::findPairings),
        Tool(ToolSpec("analyze_closet_gaps", "어떤 기본 아이템을 사면 새 코디가 가장 많이 생기는지 옷장을 분석한다. " +
            "'뭘 사면 좋을까' 같은 구매 상담에 사용한다.", obj(mapOf("top_k" to int()))), ::gaps),
        Tool(ToolSpec("search_products", "온라인 쇼핑 상품을 검색한다. 사용자가 말한 예산은 자동으로 강제 적용된다.", obj(mapOf(
            "query" to str("구체적인 한국어 검색어. 색상·종류·성별 포함"),
            "max_price" to int("원 단위 상한"),
            "limit" to int(),
        ), listOf("query"))), ::searchProducts),
        Tool(ToolSpec("describe_garment", "옷장 속 옷 하나의 정보를 자세히 본다. 사진이 있으면 비전 모델로 외형을 설명한다.",
            obj(mapOf("item_id" to str()), listOf("item_id"))), ::describeGarment),
        Tool(ToolSpec(FINAL_ANSWER, "사용자에게 최종 답변을 보낸다. 모든 대화는 반드시 이 도구로 끝낸다. " +
            "코디를 제안하면 outfits에 옷장 ID를 정확히 넣고, 상품을 보여주려면 search_products가 준 id를 넣는다.", obj(mapOf(
            "reply" to str("사용자에게 보여줄 한국어 답변 (3~6문장, 근거 포함)"),
            "outfits" to mapOf("type" to "array", "items" to obj(mapOf(
                "title" to str("코디 이름. 예: '깔끔한 출근룩'"),
                "item_ids" to ids,
                "reason" to str("색·격식·날씨 근거 한두 문장"),
            ), listOf("item_ids", "reason"))),
            "product_ids" to ids,
        ), listOf("reply"))), { _, _ -> emptyMap() }), // handled by the guardrail in AgentLoop
    )

    private val registry = all.associateBy { it.spec.name }

    fun specs(): List<ToolSpec> = all.map { it.spec }

    /** Runs a tool. Bad arguments and provider failures become error results the model can recover from. */
    fun execute(name: String, ctx: AgentContext, args: Map<String, Any?>): Map<String, Any?> {
        val tool = registry[name] ?: return mapOf("error" to "알 수 없는 도구: $name")
        return try {
            tool.handler(ctx, Args(args))
        } catch (e: ProviderUnavailableException) {
            mapOf("error" to e.message)
        } catch (e: Exception) {
            mapOf("error" to "도구 실행 실패: ${e::class.simpleName}: ${e.message}")
        }
    }
}

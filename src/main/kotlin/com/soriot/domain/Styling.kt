package com.soriot.domain

/**
 * Deterministic styling engine. Pure functions only, so they are cheap to test and to benchmark.
 *  1. [validateOutfit]   the guardrail every LLM-proposed outfit must pass
 *  2. [recommendOutfits] candidate generation + scoring (agent tool, and the no-LLM fallback)
 *  3. [closetGaps] / [pairings]  "what should I buy next" / "what goes with this"
 */
object Styling {
    const val MIN_GOOD_SCORE = 60

    data class Validation(
        val itemIds: List<String>,
        val valid: Boolean,
        val score: Int,
        val errors: List<String> = emptyList(),
        val warnings: List<String> = emptyList(),
        val positives: List<String> = emptyList(),
    ) {
        fun toMap(): Map<String, Any?> = mapOf(
            "item_ids" to itemIds, "valid" to valid, "score" to score,
            "errors" to errors, "warnings" to warnings, "positives" to positives,
        )
    }

    data class OutfitSuggestion(
        val itemIds: List<String>,
        val items: List<Garment>,
        val score: Int,
        val reason: String,
        val warnings: List<String>,
    )

    data class RecommendResult(
        val outfits: List<OutfitSuggestion>,
        val notice: String,
        val season: Season?,
        val ranking: String = "rules-v2",
    )

    fun seasonForTemperature(temp: Double): Season = when {
        temp >= 23 -> Season.SUMMER
        temp >= 12 -> Season.SPRING // 봄·가을 간절기는 같은 레이어링 규칙을 쓴다
        else -> Season.WINTER
    }

    private fun seasonOk(item: Garment, season: Season): Boolean {
        if (item.seasons.isEmpty() || season in item.seasons) return true // unknown is not a violation
        val transitional = setOf(Season.SPRING, Season.AUTUMN)
        return season in transitional && item.seasons.any { it in transitional } // 봄/가을 호환
    }

    fun validateOutfit(
        itemIds: List<String>,
        closet: Map<String, Garment>,
        season: Season? = null,
        temperature: Double? = null,
    ): Validation {
        val ids = itemIds.distinct()
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val unknown = ids.filter { it !in closet }
        if (unknown.isNotEmpty()) errors += "옷장에 없는 ID: ${unknown.joinToString(", ")}"
        if (ids.size != itemIds.size) warnings += "같은 옷이 중복으로 들어 있어 한 번만 사용"
        val items = ids.mapNotNull { closet[it] }
        val count = Category.entries.associateWith { c -> items.count { it.category == c } }

        if (count[Category.DRESS] == 0 && !(count[Category.TOP]!! >= 1 && count[Category.BOTTOM]!! >= 1)) {
            errors += "상의+하의 또는 원피스가 필요함"
        }
        if (count[Category.DRESS]!! > 0 && count[Category.BOTTOM]!! > 0) errors += "원피스와 하의를 함께 입을 수 없음"
        for ((category, limit) in listOf(
            Category.BOTTOM to 1, Category.DRESS to 1, Category.SHOES to 1,
            Category.OUTER to 1, Category.BAG to 1, Category.TOP to 2,
        )) {
            if (count[category]!! > limit) errors += "${category.ko}는 최대 ${limit}개"
        }

        val harmony = Colors.harmony(items.map { it.colors }, items.map { it.pattern })
        var score = harmony.score
        warnings += harmony.problems
        val positives = harmony.positives.toMutableList()

        val effectiveSeason = season ?: temperature?.let(::seasonForTemperature)
        if (effectiveSeason != null) {
            val off = items.filterNot { seasonOk(it, effectiveSeason) }.map { it.title }
            if (off.isNotEmpty()) {
                score -= 15 * off.size
                warnings += "${effectiveSeason.ko}에 맞지 않는 옷: ${off.joinToString(", ")}"
            }
        }
        if (temperature != null) {
            if (temperature < 12 && count[Category.OUTER] == 0) {
                score -= 10
                warnings += "${"%.0f".format(temperature)}°C에는 아우터가 필요함"
            }
            if (temperature >= 24 && count[Category.OUTER]!! > 0) {
                score -= 10
                warnings += "${"%.0f".format(temperature)}°C에는 아우터가 덥게 느껴질 수 있음"
            }
        }
        val levels = items.mapNotNull { it.formality }
        if (levels.size >= 2 && levels.max() - levels.min() >= 3) {
            score -= 15
            warnings += "격식 차이가 큰 옷이 섞여 있음 (예: 트레이닝복 + 정장)"
        } else if (levels.size >= 2 && levels.max() - levels.min() <= 1) {
            score += 3
            positives += "격식 수준이 고르게 맞음"
        }
        if (items.isNotEmpty() && count[Category.SHOES] == 0) warnings += "신발이 정해지지 않음"

        val valid = errors.isEmpty()
        return Validation(ids, valid, if (valid) score.coerceIn(0, 100) else 0, errors, warnings, positives)
    }

    private fun occasionBonus(items: List<Garment>, request: RecommendRequest): Double {
        var bonus = 0.0
        if (request.occasionTags.isNotEmpty()) {
            val wanted = request.occasionTags.map { it.trim() }.toSet()
            bonus += 6.0 * items.sumOf { item -> item.tags.count { it in wanted } }
        }
        val target = request.targetFormality
        val levels = items.mapNotNull { it.formality }
        if (target != null && levels.isNotEmpty()) bonus -= 6.0 * kotlin.math.abs(levels.average() - target)
        return bonus
    }

    private fun bounded(items: List<Garment>, category: Category, limit: Int) =
        items.filter { it.category == category }.take(limit).toMutableList()

    /** Generate → validate → score → diversify. Every returned outfit passed [validateOutfit]. */
    fun recommendOutfits(items: List<Garment>, request: RecommendRequest, preferences: Preferences = Preferences()): RecommendResult {
        val closet = items.associateBy { it.id }
        val season = request.season ?: request.temperature?.let(::seasonForTemperature)
        val anchor = request.anchorId?.let { closet[it] }
        if (request.anchorId != null && anchor == null) {
            return RecommendResult(emptyList(), "기준 의류를 옷장에서 찾을 수 없습니다.", season)
        }
        var pool = items.filter { it.id !in request.excludeIds }
        if (season != null) pool = pool.filter { seasonOk(it, season) || it.id == request.anchorId }
        if (anchor != null && anchor !in pool) pool = pool + anchor

        val tops = bounded(pool, Category.TOP, 30)
        val bottoms = bounded(pool, Category.BOTTOM, 30)
        val dresses = bounded(pool, Category.DRESS, 30)
        val shoes = bounded(pool, Category.SHOES, 10)
        val outers = bounded(pool, Category.OUTER, 10)
        if (anchor != null) {
            val group = mapOf(Category.TOP to tops, Category.BOTTOM to bottoms, Category.DRESS to dresses,
                Category.SHOES to shoes, Category.OUTER to outers)[anchor.category]
            if (group != null && anchor !in group) group += anchor
        }

        val bases = tops.flatMap { t -> bottoms.map { b -> listOf(t, b) } } + dresses.map { listOf(it) }
        val needOuter = request.temperature != null && request.temperature < 17
        data class Scored(val total: Double, val combo: List<Garment>, val check: Validation, val notes: List<String> = emptyList())

        val scored = bases.mapNotNull { base ->
            val extras: List<List<Garment>> = if (shoes.isEmpty()) listOf(emptyList()) else shoes.map { listOf(it) }
            val combos = extras.flatMap { extra ->
                val combo = base + extra
                when {
                    needOuter && outers.isNotEmpty() -> outers.map { combo + it }
                    anchor?.category == Category.OUTER -> listOf(combo, combo + anchor)
                    else -> listOf(combo)
                }
            }
            combos.asSequence()
                .filter { anchor == null || anchor in it }
                .map { combo -> combo to validateOutfit(combo.map { it.id }, closet, season, request.temperature) }
                .filter { (_, check) -> check.valid }
                .map { (combo, check) ->
                    val (delta, notes) = preferences.adjust(combo)
                    Scored(check.score + occasionBonus(combo, request) + delta, combo, check, notes)
                }
                .maxByOrNull { it.total }
        }.sortedWith(compareBy<Scored> { -it.total }.thenBy { s -> s.combo.joinToString(",") { it.id } })

        // Diversity: a top/bottom/dress may appear at most twice across the results.
        val chosen = mutableListOf<Scored>()
        val usage = mutableMapOf<String, Int>()
        val reusable = setOf(Category.SHOES, Category.BAG, Category.OUTER)
        // Colors the user said to avoid are excluded outright (unless the user anchored on such an item).
        val avoid = preferences.avoidFamilies
        fun avoided(combo: List<Garment>) = combo.any { g -> g != anchor && g.colors.any { Colors.family(it) in avoid } }
        for (s in scored) {
            if (avoid.isNotEmpty() && avoided(s.combo)) continue
            if (s.combo.any { it != anchor && it.category !in reusable && (usage[it.id] ?: 0) >= 2 }) continue
            chosen += s
            s.combo.forEach { usage[it.id] = (usage[it.id] ?: 0) + 1 }
            if (chosen.size >= request.count) break
        }
        val outfits = chosen.map { s ->
            OutfitSuggestion(
                itemIds = s.combo.map { it.id }, items = s.combo, score = s.check.score,
                reason = (s.check.positives + s.notes.filter { "좋아요" in it }).joinToString(", ").ifBlank { "구성 규칙을 통과한 조합" },
                warnings = s.check.warnings + s.notes.filterNot { "좋아요" in it },
            )
        }
        return RecommendResult(outfits, if (outfits.isEmpty()) "조건에 맞는 상의·하의 또는 원피스 조합이 부족합니다." else "", season)
    }

    // ------------------------------------------------------------------------------------- gaps

    data class GapCandidate(
        val title: String, val category: Category, val colors: List<String>,
        val formality: Int, val tags: List<String>, val searchQuery: String,
    )

    data class GapSuggestion(
        val title: String, val category: Category, val newOutfits: Int, val searchQuery: String, val tags: List<String>,
    )

    data class GapReport(val currentOutfits: Int, val suggestions: List<GapSuggestion>, val method: String)

    val GAP_CANDIDATES = listOf(
        GapCandidate("화이트 옥스포드 셔츠", Category.TOP, listOf("화이트"), 3, listOf("출근", "미니멀"), "화이트 옥스포드 셔츠"),
        GapCandidate("블랙 무지 티셔츠", Category.TOP, listOf("블랙"), 2, listOf("데일리"), "블랙 무지 반팔 티셔츠"),
        GapCandidate("그레이 크루넥 니트", Category.TOP, listOf("그레이"), 3, listOf("출근", "데일리"), "그레이 크루넥 니트"),
        GapCandidate("네이비 카디건", Category.OUTER, listOf("네이비"), 3, listOf("출근"), "네이비 카디건"),
        GapCandidate("베이지 치노 팬츠", Category.BOTTOM, listOf("베이지"), 3, listOf("출근", "데이트"), "베이지 치노 팬츠"),
        GapCandidate("블랙 슬랙스", Category.BOTTOM, listOf("블랙"), 4, listOf("출근", "하객"), "블랙 와이드 슬랙스"),
        GapCandidate("인디고 데님 팬츠", Category.BOTTOM, listOf("데님"), 2, listOf("데일리"), "인디고 스트레이트 데님 팬츠"),
        GapCandidate("화이트 스니커즈", Category.SHOES, listOf("화이트"), 2, listOf("데일리"), "화이트 레더 스니커즈"),
        GapCandidate("블랙 로퍼", Category.SHOES, listOf("블랙"), 4, listOf("출근", "하객"), "블랙 페니 로퍼"),
        GapCandidate("베이지 트렌치코트", Category.OUTER, listOf("베이지"), 4, listOf("출근"), "베이지 트렌치코트"),
        GapCandidate("블랙 미디 원피스", Category.DRESS, listOf("블랙"), 4, listOf("하객", "데이트"), "블랙 미디 원피스"),
    )

    /** Complete outfit = (top+bottom or dress) + shoes, valid, score ≥ [MIN_GOOD_SCORE]. */
    fun completeOutfits(items: List<Garment>): Int {
        val closet = items.associateBy { it.id }
        val shoes = bounded(items, Category.SHOES, 8)
        if (shoes.isEmpty()) return 0
        val tops = bounded(items, Category.TOP, 25)
        val bottoms = bounded(items, Category.BOTTOM, 25)
        val bases = tops.flatMap { t -> bottoms.map { b -> listOf(t.id, b.id) } } +
            bounded(items, Category.DRESS, 25).map { listOf(it.id) }
        return bases.sumOf { base ->
            shoes.count { s ->
                val check = validateOutfit(base + s.id, closet)
                check.valid && check.score >= MIN_GOOD_SCORE
            }
        }
    }

    /** Simulate adding each basic item and count how many new complete outfits it unlocks. */
    fun closetGaps(items: List<Garment>, topK: Int = 3): GapReport {
        val baseline = completeOutfits(items)
        val owned = items.map { it.category to it.colors.firstOrNull()?.let(Colors::family) }.toSet()
        val suggestions = GAP_CANDIDATES
            .filter { (it.category to Colors.family(it.colors.first())) !in owned }
            .map { c ->
                val virtual = Garment("virtual:${c.title}", c.title, c.category, colors = c.colors,
                    formality = c.formality, tags = c.tags)
                GapSuggestion(c.title, c.category, completeOutfits(items + virtual) - baseline, c.searchQuery, c.tags)
            }
            .filter { it.newOutfits > 0 }
            .sortedByDescending { it.newOutfits }
            .take(topK)
        return GapReport(baseline, suggestions,
            "각 후보를 옷장에 가상으로 추가했을 때 늘어나는 '검증 통과 + 점수 60 이상' 완성 코디 수")
    }

    data class Partner(val id: String, val title: String, val score: Int)
    data class PairingReport(val item: Garment, val bestPartners: Map<Category, List<Partner>>, val outfits: List<OutfitSuggestion>)

    /** For one garment: which owned items pair best with it, plus complete outfits that include it. */
    fun pairings(items: List<Garment>, itemId: String, topK: Int = 3): PairingReport? {
        val anchor = items.firstOrNull { it.id == itemId } ?: return null
        val partners = items
            .filter { it.id != itemId && it.category != anchor.category }
            .map { other ->
                var score = Colors.harmony(listOf(anchor.colors, other.colors), listOf(anchor.pattern, other.pattern)).score
                val a = anchor.formality
                val b = other.formality
                if (a != null && b != null && kotlin.math.abs(a - b) >= 3) score -= 15
                other to score
            }
            .groupBy { it.first.category }
            .mapValues { (_, list) ->
                list.sortedWith(compareBy<Pair<Garment, Int>> { -it.second }.thenBy { it.first.id })
                    .take(topK).map { Partner(it.first.id, it.first.title, it.second) }
            }
        val outfits = recommendOutfits(items, RecommendRequest(anchorId = itemId, count = 3)).outfits
        return PairingReport(anchor, partners, outfits)
    }
}

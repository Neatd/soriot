package com.soriot.domain

/**
 * Baseline v1, kept on purpose: the first MVP's recommender (category Cartesian product sorted by
 * tag overlap, then ID). It ignores color, formality and weather, which makes it the reference
 * point the offline benchmark and the LLM-as-judge evaluation compare against.
 */
object Baseline {
    fun recommend(items: List<Garment>, request: RecommendRequest): List<List<String>> {
        val pool = request.season?.let { s -> items.filter { it.seasons.isEmpty() || s in it.seasons } } ?: items
        val tops = pool.filter { it.category == Category.TOP }
        val bottoms = pool.filter { it.category == Category.BOTTOM }
        val shoe = pool.firstOrNull { it.category == Category.SHOES }
        val wanted = request.occasionTags.toSet()
        val combos = tops.flatMap { t -> bottoms.map { b -> listOf(t, b) } } +
            pool.filter { it.category == Category.DRESS }.map { listOf(it) }
        return combos
            .map { combo -> if (shoe != null) combo + shoe else combo }
            .sortedWith(compareBy<List<Garment>> { combo -> -combo.sumOf { g -> g.tags.count { it in wanted } } }
                .thenBy { combo -> combo.joinToString(",") { it.id } })
            .take(request.count)
            .map { combo -> combo.map { it.id } }
    }
}

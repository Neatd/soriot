package com.soriot.domain

/** What the user told us about themselves (profile screen). */
data class UserProfile(
    /** "여성" / "남성" / "" (무관): used to make shopping queries precise. */
    val gender: String = "",
    val styleKeywords: List<String> = emptyList(),
    val avoidColors: List<String> = emptyList(),
    val notes: String = "",
) {
    val isEmpty get() = gender.isBlank() && styleKeywords.isEmpty() && avoidColors.isEmpty() && notes.isBlank()
}

/** One like (+1) / dislike (-1) on an outfit the user was shown. */
data class OutfitFeedback(val itemIds: List<String>, val rating: Int)

/**
 * Everything the recommender and the prompt need to personalize: the profile plus what the user's
 * feedback taught us. Pure data, computed per request, so it stays explainable and testable.
 */
data class Preferences(
    val profile: UserProfile = UserProfile(),
    /** item id → affinity learned from feedback (positive = liked in outfits, negative = disliked). */
    val itemAffinity: Map<String, Int> = emptyMap(),
    val likedOutfits: List<List<String>> = emptyList(),
    val dislikedOutfits: List<List<String>> = emptyList(),
) {
    val avoidFamilies: Set<String> get() = profile.avoidColors.map(Colors::family).filter { it != "unknown" }.toSet()

    /** Score adjustment for one candidate outfit, plus human-readable reasons. */
    fun adjust(items: List<Garment>): Pair<Double, List<String>> {
        var delta = 0.0
        val notes = mutableListOf<String>()
        val avoided = items.filter { g -> g.colors.any { Colors.family(it) in avoidFamilies } }
        if (avoided.isNotEmpty()) {
            delta -= 25.0 * avoided.size
            notes += "피하고 싶다고 한 색: ${avoided.joinToString(", ") { it.title }}"
        }
        val affinity = items.sumOf { itemAffinity[it.id] ?: 0 }
        if (affinity != 0) delta += 4.0 * affinity.coerceIn(-5, 5)
        val ids = items.map { it.id }.toSet()
        if (dislikedOutfits.any { it.toSet() == ids }) {
            delta -= 40.0
            notes += "전에 별로라고 한 조합"
        } else if (likedOutfits.any { ids.containsAll(it) }) {
            notes += "전에 좋아요한 조합"
        }
        return delta to notes
    }

    companion object {
        fun from(profile: UserProfile, feedback: List<OutfitFeedback>): Preferences {
            val affinity = mutableMapOf<String, Int>()
            feedback.forEach { f -> f.itemIds.forEach { affinity[it] = (affinity[it] ?: 0) + f.rating.coerceIn(-1, 1) } }
            return Preferences(
                profile = profile,
                itemAffinity = affinity.filterValues { it != 0 },
                likedOutfits = feedback.filter { it.rating > 0 }.map { it.itemIds }.takeLast(10),
                dislikedOutfits = feedback.filter { it.rating < 0 }.map { it.itemIds }.takeLast(10),
            )
        }
    }
}

/**
 * Links what the user typed ("레드 스커트", "그 화이트 셔츠") to concrete closet items, so the agent
 * gets explicit IDs instead of guessing. Simple and transparent: token overlap with a color/kind boost.
 */
object ItemResolver {
    data class Match(val item: Garment, val score: Double)

    private val STOP = setOf("내", "제", "그", "이", "저", "옷", "거", "것", "좀", "랑", "하고", "이랑", "와", "과")

    private fun tokens(text: String): List<String> =
        text.lowercase().split(Regex("[^0-9a-z가-힣]+")).map { it.trim() }.filter { it.length >= 2 && it !in STOP }

    /** Korean particles glue to nouns ("스커트를"): match by prefix in either direction. */
    private fun hit(word: String, token: String) = word.startsWith(token) || token.startsWith(word)

    fun resolve(message: String, closet: Collection<Garment>, max: Int = 3): List<Match> {
        val words = tokens(message)
        if (words.isEmpty()) return emptyList()
        return closet.mapNotNull { g ->
            val titleTokens = tokens(g.title + " " + g.subcategory)
            val matched = titleTokens.filter { t -> words.any { w -> hit(w, t) } }.toSet()
            if (matched.isEmpty()) return@mapNotNull null
            val colorHit = g.colors.any { c -> words.any { w -> Colors.family(w) != "unknown" && Colors.family(w) == Colors.family(c) } }
            val kindHit = g.subcategory.isNotBlank() && words.any { hit(it, g.subcategory.lowercase()) }
            val score = matched.size.toDouble() / titleTokens.size.coerceAtLeast(1) + (if (colorHit) 0.3 else 0.0) + (if (kindHit) 0.3 else 0.0)
            // A lone color word ("블랙") is too ambiguous; require a kind/name token as well.
            if (matched.size == 1 && !kindHit && Colors.family(matched.first()) != "unknown") null else Match(g, score)
        }.filter { it.score >= 0.5 }.sortedByDescending { it.score }.take(max)
    }
}

package com.soriot.domain

/**
 * Framework-free domain model. Nothing here knows about Spring, JPA or HTTP,
 * so the styling engine and the agent can be unit-tested in milliseconds.
 */
enum class Category(val ko: String) {
    TOP("상의"), BOTTOM("하의"), OUTER("아우터"), DRESS("원피스"),
    SHOES("신발"), BAG("가방"), ACC("액세서리"), OTHER("기타"),
}

enum class Season(val ko: String) { SPRING("봄"), SUMMER("여름"), AUTUMN("가을"), WINTER("겨울") }

data class Garment(
    val id: String,
    val title: String,
    val category: Category,
    val subcategory: String = "",
    val brand: String = "",
    val colors: List<String> = emptyList(),
    val pattern: String = "",
    val seasons: List<Season> = emptyList(),
    /** 1 = 운동복·홈웨어, 3 = 깔끔한 캐주얼/출근, 5 = 정장·하객 */
    val formality: Int? = null,
    val tags: List<String> = emptyList(),
    val description: String = "",
    val imageId: String? = null,
) {
    /** Display color for UIs without a photo (serialized to JSON, ignored when read back). */
    val swatch: String get() = Colors.swatch(colors)

    /** Compact view handed to the LLM: small prompts, explicit IDs, unknown fields omitted. */
    fun brief(): Map<String, Any?> = buildMap {
        put("id", id)
        put("title", title)
        put("category", category.name)
        if (subcategory.isNotBlank()) put("subcategory", subcategory)
        if (colors.isNotEmpty()) put("colors", colors)
        if (pattern.isNotBlank()) put("pattern", pattern)
        if (seasons.isNotEmpty()) put("seasons", seasons.map { it.name })
        if (formality != null) put("formality", formality)
        if (tags.isNotEmpty()) put("tags", tags)
        if (imageId != null) put("has_photo", true)
    }
}

/** Attributes proposed by the vision model. The user reviews them before anything is saved. */
data class GarmentDraft(
    val title: String,
    val category: Category,
    val subcategory: String = "",
    val colors: List<String> = emptyList(),
    val pattern: String = "무지",
    val seasons: List<Season> = emptyList(),
    val formality: Int = 3,
    val tags: List<String> = emptyList(),
    val description: String = "",
    val confidence: Double = 0.5,
)

data class RecommendRequest(
    val season: Season? = null,
    val temperature: Double? = null,
    val occasionTags: List<String> = emptyList(),
    val targetFormality: Int? = null,
    val anchorId: String? = null,
    val count: Int = 3,
    val excludeIds: List<String> = emptyList(),
)

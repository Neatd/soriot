package com.soriot.domain

/**
 * Color normalization and a small, explainable harmony heuristic.
 * Not a learned model on purpose: the agent can cite the reason ("포인트 컬러가 3개라 산만해 보일 수 있어요")
 * and the offline benchmark can measure it.
 */
object Colors {
    // Order matters: specific keywords first (네이비 before 블루, 형광 before 그린).
    private val KEYWORDS: List<Pair<String, List<String>>> = listOf(
        "neon" to listOf("형광", "네온", "neon"),
        "navy" to listOf("네이비", "남색", "navy", "곤색"),
        "denim" to listOf("데님", "청", "인디고", "denim", "jean"),
        "black" to listOf("블랙", "검정", "검은", "black", "차콜", "charcoal"),
        "white" to listOf("화이트", "흰", "하양", "white", "오프화이트"),
        "cream" to listOf("아이보리", "크림", "ivory", "cream", "에크루"),
        "gray" to listOf("그레이", "회색", "gray", "grey", "멜란지"),
        "beige" to listOf("베이지", "beige", "샌드", "오트밀", "카멜", "camel", "탄"),
        "khaki" to listOf("카키", "khaki", "올리브", "olive"),
        "brown" to listOf("브라운", "갈색", "brown", "모카", "초콜릿"),
        "mint" to listOf("민트", "mint"),
        "pink" to listOf("핑크", "분홍", "pink", "로즈"),
        "red" to listOf("레드", "빨강", "빨간", "red", "버건디", "와인"),
        "orange" to listOf("오렌지", "주황", "orange"),
        "yellow" to listOf("옐로", "노랑", "노란", "yellow", "머스타드"),
        "green" to listOf("그린", "초록", "녹색", "green"),
        "blue" to listOf("블루", "파랑", "파란", "하늘", "스카이", "blue"),
        "purple" to listOf("퍼플", "보라", "purple", "라벤더", "lavender"),
    )

    val NEUTRALS = setOf("black", "white", "cream", "gray", "beige", "navy", "denim", "khaki", "brown")
    private val CLASH_PAIRS = setOf(
        setOf("red", "green"), setOf("orange", "purple"), setOf("red", "pink"),
        setOf("orange", "pink"), setOf("yellow", "purple"),
    )
    private val GOOD_PAIRS = setOf(
        setOf("blue", "pink"), setOf("mint", "pink"), setOf("blue", "yellow"),
        setOf("green", "pink"), setOf("blue", "orange"),
    )
    private val KO = mapOf(
        "neon" to "형광", "navy" to "네이비", "denim" to "데님", "black" to "블랙", "white" to "화이트",
        "cream" to "아이보리", "gray" to "그레이", "beige" to "베이지", "khaki" to "카키", "brown" to "브라운",
        "mint" to "민트", "pink" to "핑크", "red" to "레드", "orange" to "오렌지", "yellow" to "옐로",
        "green" to "그린", "blue" to "블루", "purple" to "퍼플",
    )
    private val SWATCH = mapOf(
        "neon" to "#c6ff00", "navy" to "#1f2a44", "denim" to "#4a6fa5", "black" to "#1b1b1b", "white" to "#f5f5f2",
        "cream" to "#efe6d2", "gray" to "#9a9a9a", "beige" to "#d6c3a3", "khaki" to "#7d7a52", "brown" to "#7b5539",
        "mint" to "#9fe2c8", "pink" to "#f3a6bf", "red" to "#c0392b", "orange" to "#e67e22", "yellow" to "#f1c40f",
        "green" to "#2e8b57", "blue" to "#3d7fd9", "purple" to "#8e5bb5", "unknown" to "#cfcfcf",
    )

    fun family(color: String): String {
        val text = color.trim().lowercase()
        return KEYWORDS.firstOrNull { (_, words) -> words.any { text.contains(it) } }?.first ?: "unknown"
    }

    fun ko(family: String): String = KO[family] ?: family

    fun swatch(colors: List<String>): String = SWATCH[colors.firstOrNull()?.let(::family) ?: "unknown"]!!

    data class Harmony(val score: Int, val problems: List<String>, val positives: List<String>)

    fun harmony(colorsPerItem: List<List<String>>, patterns: List<String> = emptyList()): Harmony {
        val known = colorsPerItem.flatMap { it.take(2) }.map(::family).filter { it != "unknown" }
        val accents = known.filter { it !in NEUTRALS }.toSet()
        val problems = mutableListOf<String>()
        val positives = mutableListOf<String>()

        var score = when {
            known.isEmpty() -> 70
            accents.isEmpty() -> { positives += "뉴트럴 컬러 위주라 안정적인 조합"; 90 }
            accents == setOf("neon") -> { problems += "형광색은 존재감이 강해 일상 코디에서는 부담스러울 수 있음"; 60 }
            accents.size == 1 -> { positives += "포인트 컬러(${ko(accents.first())}) 하나로 정돈된 조합"; 92 }
            accents.size == 2 && accents in CLASH_PAIRS -> {
                problems += "${accents.joinToString("·") { ko(it) }} 조합은 서로 부딪혀 보이기 쉬움"; 35
            }
            accents.size == 2 && accents in GOOD_PAIRS -> { positives += "대비되는 두 포인트 컬러가 경쾌한 조합"; 80 }
            accents.size == 2 -> { problems += "포인트 컬러가 2개라 시선이 분산될 수 있음"; 62 }
            else -> { problems += "포인트 컬러가 ${accents.size}개라 산만해 보일 수 있음"; 35 }
        }
        if ("neon" in accents && accents.size > 1) {
            score = minOf(score, 30)
            problems += "형광색은 다른 포인트 컬러와 함께 쓰기 어려움"
        }
        if (known.toSet().size == 1 && known.size >= 2) {
            score = minOf(100, score + 4)
            positives += "톤온톤으로 통일감 있음"
        }
        val busy = patterns.filter { it.isNotBlank() && it.trim() !in setOf("무지", "솔리드", "solid") }
        if (busy.size >= 2) {
            score -= 15
            problems += "패턴 아이템이 2개 이상이라 복잡해 보일 수 있음"
        }
        return Harmony(score.coerceIn(0, 100), problems, positives)
    }
}

package com.soriot.bench

import com.soriot.domain.Baseline
import com.soriot.domain.Category
import com.soriot.domain.Colors
import com.soriot.domain.Garment
import com.soriot.domain.RecommendRequest
import com.soriot.domain.Season
import com.soriot.domain.Season.AUTUMN
import com.soriot.domain.Season.SPRING
import com.soriot.domain.Season.SUMMER
import com.soriot.domain.Season.WINTER
import com.soriot.domain.Styling
import java.io.File
import kotlin.random.Random

/**
 * Offline benchmark: baseline-v1 vs rules-v2 on 200 synthetic closets × 4 scenarios. No API calls.
 * Run with `./gradlew benchmark` (writes evaluation/results/offline_benchmark.json).
 *
 * Caveat (also in the README): rules-v2 is optimized with the same heuristics measured here,
 * so its win is expected. The point is to prove the constraints are *actually enforced*
 * and to quantify what the first MVP missed. Taste is measured by the live LLM-as-judge eval.
 */
object OfflineBenchmark {
    private val ALL = listOf(SPRING, SUMMER, AUTUMN, WINTER)
    private val MID = listOf(SPRING, AUTUMN)
    private val WARM = listOf(SPRING, SUMMER)
    private val COLD = listOf(AUTUMN, WINTER)

    private data class Spec(val title: String, val colors: List<String>, val seasons: List<Season>, val formality: Int)

    private val POOL: Map<Category, List<Spec>> = mapOf(
        Category.TOP to listOf(
            Spec("화이트 셔츠", listOf("화이트"), MID + SUMMER, 3), Spec("블랙 티셔츠", listOf("블랙"), WARM, 2),
            Spec("네이비 니트", listOf("네이비"), COLD, 3), Spec("그레이 후드", listOf("그레이"), MID + WINTER, 1),
            Spec("레드 니트", listOf("레드"), COLD, 3), Spec("옐로 반팔", listOf("옐로"), listOf(SUMMER), 2),
            Spec("형광 트레이닝 상의", listOf("형광 그린"), ALL, 1), Spec("핑크 블라우스", listOf("핑크"), WARM, 3),
            Spec("스트라이프 셔츠", listOf("블루", "화이트"), WARM, 3), Spec("퍼플 맨투맨", listOf("퍼플"), MID, 2),
            Spec("베이지 린넨 셔츠", listOf("베이지"), listOf(SUMMER), 3), Spec("그린 체크 셔츠", listOf("그린"), MID, 2),
        ),
        Category.BOTTOM to listOf(
            Spec("베이지 슬랙스", listOf("베이지"), MID, 4), Spec("블랙 슬랙스", listOf("블랙"), ALL, 4),
            Spec("연청 데님", listOf("연청"), ALL, 2), Spec("그린 카고 팬츠", listOf("그린"), MID, 1),
            Spec("레드 체크 스커트", listOf("레드"), COLD, 3), Spec("오렌지 반바지", listOf("오렌지"), listOf(SUMMER), 1),
            Spec("그레이 트레이닝 팬츠", listOf("그레이"), ALL, 1), Spec("화이트 린넨 팬츠", listOf("화이트"), listOf(SUMMER), 3),
        ),
        Category.DRESS to listOf(Spec("블랙 원피스", listOf("블랙"), MID + SUMMER, 4), Spec("플라워 원피스", listOf("핑크"), WARM, 3)),
        Category.SHOES to listOf(
            Spec("화이트 스니커즈", listOf("화이트"), ALL, 2), Spec("블랙 로퍼", listOf("블랙"), ALL, 4),
            Spec("레드 스니커즈", listOf("레드"), ALL, 2), Spec("브라운 부츠", listOf("브라운"), COLD, 3),
        ),
        Category.OUTER to listOf(
            Spec("카멜 코트", listOf("카멜"), COLD, 4), Spec("블랙 패딩", listOf("블랙"), listOf(WINTER), 2),
            Spec("데님 재킷", listOf("데님"), MID, 2), Spec("퍼플 바람막이", listOf("퍼플"), MID, 1),
        ),
    )
    private val PATTERNS = mapOf("스트라이프 셔츠" to "스트라이프", "그린 체크 셔츠" to "체크", "레드 체크 스커트" to "체크", "플라워 원피스" to "플라워")
    private val SIZES = mapOf(Category.TOP to 4..7, Category.BOTTOM to 3..5, Category.DRESS to 0..2, Category.SHOES to 1..3, Category.OUTER to 1..3)
    val SCENARIOS = linkedMapOf(
        "no-constraint" to RecommendRequest(count = 3),
        "cold-2C" to RecommendRequest(temperature = 2.0, count = 3),
        "hot-29C" to RecommendRequest(temperature = 29.0, count = 3),
        "office" to RecommendRequest(occasionTags = listOf("출근"), targetFormality = 4, count = 3),
    )

    fun syntheticCloset(seed: Int): List<Garment> {
        val rng = Random(seed)
        return SIZES.flatMap { (category, range) ->
            POOL.getValue(category).shuffled(rng).take(range.random(rng)).map { s ->
                Garment("$category-${s.title}", s.title, category, colors = s.colors, seasons = s.seasons,
                    formality = s.formality, tags = if (s.formality >= 3) listOf("출근") else listOf("데일리"),
                    pattern = PATTERNS[s.title] ?: "무지")
            }
        }.shuffled(rng)
    }

    data class Row(val valid: Boolean, val clash: Boolean, val harmony: Int, val weatherViolation: Boolean?, val formalityGap: Boolean)

    private fun measure(ids: List<String>, closet: Map<String, Garment>, request: RecommendRequest): Row {
        val check = Styling.validateOutfit(ids, closet, temperature = request.temperature)
        val items = ids.mapNotNull { closet[it] }
        val harmony = Colors.harmony(items.map { it.colors }, items.map { it.pattern }).score
        val levels = items.mapNotNull { it.formality }
        val weatherBad = check.warnings.any { w -> listOf("아우터가 필요", "덥게", "맞지 않는 옷").any { it in w } }
        return Row(check.valid, harmony < 50, harmony, if (request.temperature != null) weatherBad else null,
            levels.size >= 2 && levels.max() - levels.min() >= 3)
    }

    fun run(closets: Int = 200): Map<String, Map<String, Any>> {
        val methods: Map<String, (List<Garment>, RecommendRequest) -> List<List<String>>> = linkedMapOf(
            "baseline-v1" to { items, req -> Baseline.recommend(items, req) },
            "rules-v2" to { items, req -> Styling.recommendOutfits(items, req).outfits.map { it.itemIds } },
        )
        return methods.mapValues { (_, method) ->
            val rows = mutableListOf<Row>()
            var slots = 0
            var unique = 0
            var empty = 0
            repeat(closets) { seed ->
                val items = syntheticCloset(seed)
                val closet = items.associateBy { it.id }
                SCENARIOS.values.forEach { req ->
                    val outfits = method(items, req)
                    if (outfits.isEmpty()) empty++
                    val used = outfits.flatten()
                    slots += used.size
                    unique += used.toSet().size
                    outfits.forEach { rows += measure(it, closet, req) }
                }
            }
            val weatherRows = rows.mapNotNull { it.weatherViolation }
            fun rate(n: Int, d: Int) = if (d == 0) 0.0 else Math.round(n * 1000.0 / d) / 1000.0
            linkedMapOf(
                "outfits" to rows.size,
                "structural_valid_rate" to rate(rows.count { it.valid }, rows.size),
                "color_clash_rate" to rate(rows.count { it.clash }, rows.size),
                "weather_violation_rate" to rate(weatherRows.count { it }, weatherRows.size),
                "formality_gap_rate" to rate(rows.count { it.formalityGap }, rows.size),
                "avg_harmony" to Math.round(rows.map { it.harmony }.average() * 10) / 10.0,
                "item_diversity" to rate(unique, slots),
                "empty_result_rate" to rate(empty, closets * SCENARIOS.size),
            )
        }
    }

    fun markdown(report: Map<String, Map<String, Any>>): String {
        val names = report.keys.toList()
        val metrics = report.values.first().keys.filter { it != "outfits" }
        return (listOf("| 지표 | ${names.joinToString(" | ")} |", "|---|" + "---|".repeat(names.size)) +
            metrics.map { m -> "| $m | ${names.joinToString(" | ") { report.getValue(it).getValue(m).toString() }} |" })
            .joinToString("\n")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val report = run()
        println("## Offline benchmark (200 synthetic closets × 4 scenarios)\n" + markdown(report))
        val out = File(args.firstOrNull() ?: "evaluation/results/offline_benchmark.json")
        out.parentFile?.mkdirs()
        out.writeText(com.soriot.agent.MiniJson.write(mapOf("closets" to 200, "scenarios" to SCENARIOS.keys.toList(), "methods" to report)))
        println("saved → ${out.path}")
    }
}

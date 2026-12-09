package com.soriot.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StylingTest {
    private fun g(id: String, category: Category, vararg colors: String, seasons: List<Season> = emptyList(), formality: Int? = null) =
        Garment(id, id, category, colors = colors.toList(), seasons = seasons, formality = formality)

    private val demo = DemoCloset.withIds()
    private val demoMap = demo.associateBy { it.id }

    @Test
    fun `color families normalize Korean names`() {
        assertEquals("navy", Colors.family("네이비"))
        assertEquals("denim", Colors.family("연청"))
        assertEquals("neon", Colors.family("형광 그린"))
        assertEquals("beige", Colors.family("카멜"))
        assertEquals("unknown", Colors.family("무지개"))
    }

    @Test
    fun `harmony rewards neutrals and flags clashes`() {
        assertTrue(Colors.harmony(listOf(listOf("블랙"), listOf("화이트"), listOf("베이지"))).score >= 85)
        val clash = Colors.harmony(listOf(listOf("레드"), listOf("그린")))
        assertTrue(clash.score < 50 && clash.problems.isNotEmpty())
        assertTrue(Colors.harmony(listOf(listOf("레드"), listOf("옐로"), listOf("퍼플"))).score < 50)
        assertTrue(Colors.harmony(listOf(listOf("형광 그린"), listOf("레드"))).score <= 30)
    }

    @Test
    fun `validator rejects hallucinated ids and impossible structures`() {
        val closet = listOf(g("t", Category.TOP), g("b", Category.BOTTOM), g("d", Category.DRESS), g("s", Category.SHOES))
            .associateBy { it.id }
        assertFalse(Styling.validateOutfit(listOf("t", "ghost"), closet).valid)
        assertTrue(Styling.validateOutfit(listOf("ghost"), closet).errors.first().contains("옷장에 없는 ID"))
        assertFalse(Styling.validateOutfit(listOf("t", "s"), closet).valid)      // no bottom
        assertFalse(Styling.validateOutfit(listOf("d", "b"), closet).valid)      // dress + bottom
        assertTrue(Styling.validateOutfit(listOf("t", "b", "s"), closet).valid)
        assertTrue(Styling.validateOutfit(listOf("d", "s"), closet).valid)
    }

    @Test
    fun `validator warns about weather and formality`() {
        val closet = listOf(
            g("t", Category.TOP, "블랙", seasons = listOf(Season.SUMMER), formality = 1),
            g("b", Category.BOTTOM, "블랙", formality = 5), g("o", Category.OUTER, "블랙"),
        ).associateBy { it.id }
        val cold = Styling.validateOutfit(listOf("t", "b"), closet, temperature = 2.0)
        assertTrue(cold.warnings.any { "아우터" in it })
        assertTrue(cold.warnings.any { "겨울" in it })
        assertTrue(cold.warnings.any { "격식" in it })
        val hot = Styling.validateOutfit(listOf("t", "b", "o"), closet, temperature = 30.0)
        assertTrue(hot.warnings.any { "덥게" in it })
    }

    @Test
    fun `recommender only returns valid outfits`() {
        for (request in listOf(RecommendRequest(), RecommendRequest(temperature = 1.0), RecommendRequest(temperature = 28.0),
            RecommendRequest(occasionTags = listOf("출근"), targetFormality = 4, count = 5))) {
            val outfits = Styling.recommendOutfits(demo, request).outfits
            assertTrue(outfits.isNotEmpty())
            outfits.forEach { assertTrue(Styling.validateOutfit(it.itemIds, demoMap).valid) }
        }
    }

    @Test
    fun `cold weather adds an outer and anchors are respected`() {
        Styling.recommendOutfits(demo, RecommendRequest(temperature = 0.0)).outfits.forEach { o ->
            assertTrue(o.items.any { it.category == Category.OUTER })
        }
        val skirt = demo.first { "스커트" in it.title }
        Styling.recommendOutfits(demo, RecommendRequest(anchorId = skirt.id)).outfits.forEach { assertTrue(skirt.id in it.itemIds) }
        assertTrue(Styling.recommendOutfits(demo, RecommendRequest(anchorId = "ghost")).outfits.isEmpty())
    }

    @Test
    fun `rules v2 avoids the clash that baseline v1 ranks first`() {
        val closet = listOf(g("a-neon", Category.TOP, "형광 그린"), g("navy", Category.TOP, "네이비"),
            g("a-red", Category.BOTTOM, "레드"), g("beige", Category.BOTTOM, "베이지"), g("shoe", Category.SHOES, "화이트"))
        assertTrue(Baseline.recommend(closet, RecommendRequest()).first().containsAll(listOf("a-neon", "a-red")))
        assertFalse("a-neon" in Styling.recommendOutfits(closet, RecommendRequest()).outfits.first().itemIds)
    }

    @Test
    fun `gap analysis and pairings`() {
        val gaps = Styling.closetGaps(demo)
        assertTrue(gaps.suggestions.isNotEmpty() && gaps.suggestions.all { it.newOutfits > 0 })
        val noShoes = Styling.closetGaps(listOf(g("t", Category.TOP, "화이트"), g("b", Category.BOTTOM, "블랙")))
        assertEquals(0, noShoes.currentOutfits)
        assertEquals(Category.SHOES, noShoes.suggestions.first().category)
        val report = Styling.pairings(demo, demo.first().id)!!
        assertTrue(Category.BOTTOM in report.bestPartners && report.outfits.isNotEmpty())
        assertNull(Styling.pairings(demo, "ghost"))
    }

    @Test
    fun `explicit budget parsing`() {
        assertEquals(50_000, Budget.explicitCeiling("5만원 이하 검정 운동화"))
        assertEquals(48_999, Budget.explicitCeiling("49,000원 미만"))
        assertEquals(25_000, Budget.explicitCeiling("2.5만 원 이내"))
        assertNull(Budget.explicitCeiling("5만원대 운동화"))
    }

    @Test
    fun `weather advice`() {
        val info = WeatherRules.build("서울", "2026-12-10", 3.0, -6.0, 70, 71)
        assertEquals("눈", info.summary)
        assertEquals(-1.5, info.feelsLikeAvg)
        assertTrue("패딩" in info.advice && "비 소식" in info.advice)
        assertTrue("반팔" in WeatherRules.layeringAdvice(30.0, 24.0, 0))
    }
}

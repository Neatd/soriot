package com.soriot.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PersonalizationTest {
    private val demo = DemoCloset.withIds()
    private fun id(title: String) = demo.first { it.title == title }.id

    @Test
    fun `resolver links what the user typed to closet items`() {
        val skirt = ItemResolver.resolve("레드 체크 스커트를 입고 싶은데 어떻게 코디하지?", demo)
        assertEquals("레드 체크 플리츠 스커트", skirt.first().item.title)
        val shirt = ItemResolver.resolve("화이트 옥스포드 셔츠랑 잘 어울리는 조합", demo)
        assertEquals("화이트 옥스포드 셔츠", shirt.first().item.title)
        assertTrue(ItemResolver.resolve("톤온톤 코디가 뭐야?", demo).isEmpty())
        assertTrue(ItemResolver.resolve("내 버건디 가죽 재킷이랑 어울리는 바지", demo).isEmpty()) // not in closet
        assertTrue(ItemResolver.resolve("블랙으로 입고 싶어", demo).isEmpty())                 // a color alone is ambiguous
    }

    @Test
    fun `feedback becomes item affinity and liked or disliked outfits`() {
        val prefs = Preferences.from(UserProfile(), listOf(
            OutfitFeedback(listOf("a", "b"), 1), OutfitFeedback(listOf("a", "c"), 1), OutfitFeedback(listOf("c", "d"), -1),
        ))
        assertEquals(2, prefs.itemAffinity["a"])
        assertFalse("c" in prefs.itemAffinity) // +1 and -1 cancel out
        assertEquals(listOf(listOf("c", "d")), prefs.dislikedOutfits)
    }

    @Test
    fun `recommender avoids colors the user dislikes`() {
        val anyRed = { r: Styling.RecommendResult -> r.outfits.any { o -> o.items.any { g -> g.colors.any { Colors.family(it) == "red" } } } }
        val request = RecommendRequest(season = Season.WINTER, count = 5)
        assertTrue(anyRed(Styling.recommendOutfits(demo, request)))
        val prefs = Preferences(profile = UserProfile(avoidColors = listOf("빨강")))
        assertFalse(anyRed(Styling.recommendOutfits(demo, request, prefs)))
    }

    @Test
    fun `a disliked outfit is never ranked first again`() {
        val first = Styling.recommendOutfits(demo, RecommendRequest()).outfits.first().itemIds
        val prefs = Preferences.from(UserProfile(), listOf(OutfitFeedback(first, -1)))
        assertFalse(Styling.recommendOutfits(demo, RecommendRequest(), prefs).outfits.first().itemIds == first)
    }

    @Test
    fun `liked items get a boost`() {
        val slacks = id("베이지 와이드 슬랙스")
        val prefs = Preferences(itemAffinity = mapOf(slacks to 5))
        val top = Styling.recommendOutfits(demo, RecommendRequest(season = Season.AUTUMN), prefs).outfits.first()
        assertTrue(slacks in top.itemIds)
    }
}

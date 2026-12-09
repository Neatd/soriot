package com.soriot.domain

import com.soriot.domain.Category.*
import com.soriot.domain.Season.*

/** A realistic 14-piece sample wardrobe: the demo works in 10 seconds and evaluation has a fixture. */
object DemoCloset {
    private val ALL = listOf(SPRING, SUMMER, AUTUMN, WINTER)
    private val MID = listOf(SPRING, AUTUMN)

    /** Garments without IDs; the persistence layer assigns them. */
    val items: List<Garment> = listOf(
        g("화이트 옥스포드 셔츠", TOP, "셔츠", listOf("화이트"), MID + SUMMER, 3, listOf("출근", "미니멀", "데이트")),
        g("네이비 울 니트", TOP, "니트", listOf("네이비"), listOf(AUTUMN, WINTER), 3, listOf("출근", "데일리")),
        g("그레이 후드 티셔츠", TOP, "후드", listOf("그레이"), MID + WINTER, 1, listOf("데일리", "캐주얼")),
        g("블랙 반팔 티셔츠", TOP, "티셔츠", listOf("블랙"), listOf(SUMMER, SPRING), 2, listOf("데일리", "미니멀")),
        g("네온 그린 트레이닝 상의", TOP, "트레이닝", listOf("형광 그린"), ALL, 1, listOf("운동")),
        g("베이지 와이드 슬랙스", BOTTOM, "슬랙스", listOf("베이지"), MID, 4, listOf("출근", "데이트")),
        g("연청 와이드 데님", BOTTOM, "데님", listOf("연청"), ALL, 2, listOf("데일리", "캐주얼")),
        g("레드 체크 플리츠 스커트", BOTTOM, "스커트", listOf("레드", "블랙"), listOf(AUTUMN, WINTER), 3,
            listOf("데이트", "포인트"), pattern = "체크"),
        g("블랙 미디 원피스", DRESS, "원피스", listOf("블랙"), MID + SUMMER, 4, listOf("하객", "데이트")),
        g("카멜 울 코트", OUTER, "코트", listOf("카멜"), listOf(AUTUMN, WINTER), 4, listOf("출근", "데이트")),
        g("블랙 숏 패딩", OUTER, "패딩", listOf("블랙"), listOf(WINTER), 2, listOf("데일리")),
        g("화이트 레더 스니커즈", SHOES, "스니커즈", listOf("화이트"), ALL, 2, listOf("데일리", "캐주얼")),
        g("브라운 더비 슈즈", SHOES, "구두", listOf("브라운"), MID + WINTER, 4, listOf("출근", "하객")),
        g("블랙 크로스백", BAG, "가방", listOf("블랙"), ALL, 3, listOf("데일리")),
    )

    private fun g(
        title: String, category: Category, sub: String, colors: List<String>, seasons: List<Season>,
        formality: Int, tags: List<String>, pattern: String = "무지",
    ) = Garment(id = "", title = title, category = category, subcategory = sub, colors = colors, pattern = pattern,
        seasons = seasons, formality = formality, tags = tags)

    /** Same closet with stable IDs (item-00 …), used by tests and the offline benchmark. */
    fun withIds(): List<Garment> = items.mapIndexed { i, g -> g.copy(id = "item-%02d".format(i)) }
}

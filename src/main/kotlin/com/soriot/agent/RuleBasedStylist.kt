package com.soriot.agent

import com.soriot.domain.ItemResolver
import com.soriot.domain.RecommendRequest
import com.soriot.domain.Styling
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId

/**
 * Degraded mode: answers a chat turn without any LLM, using the same deterministic engine the tools use.
 * Runs when the AI quota is used up or the provider is down, so the stylist keeps working instead of
 * returning an error. It reads city, day, occasion and a named closet item straight from the message.
 */
object RuleBasedStylist {
    const val MODE = "rules-fallback"

    enum class Cause(val lead: String) {
        QUOTA("오늘 AI 질문 횟수를 모두 써서, 규칙 엔진으로 바로 골라 드릴게요."),
        PROVIDER("AI 연결이 잠시 원활하지 않아, 규칙 엔진으로 바로 골라 드릴게요."),
    }

    private val CITIES = listOf("서울", "부산", "인천", "대구", "대전", "광주", "울산", "세종", "수원", "성남", "고양", "용인",
        "제주", "서귀포", "강릉", "속초", "춘천", "전주", "경주", "여수", "포항", "창원", "청주", "천안", "안동", "목포")

    /** occasion tag → (words that signal it, target formality 1~5). Tags match the closet's own tags. */
    private val OCCASIONS = linkedMapOf(
        "하객" to (listOf("하객", "결혼식", "예식", "돌잔치") to 4),
        "출근" to (listOf("출근", "회사", "오피스", "미팅", "회의", "면접", "발표") to 3),
        "데이트" to (listOf("데이트", "소개팅") to 3),
        "운동" to (listOf("운동", "헬스", "러닝", "등산", "요가") to 1),
        "여행" to (listOf("여행", "캠핑", "나들이") to 2),
        "데일리" to (listOf("데일리", "평소", "학교", "동네", "카페", "약속") to 2),
    )

    fun answer(message: String, ctx: AgentContext, cause: Cause, today: LocalDate = LocalDate.now(ZoneId.of("Asia/Seoul"))): AgentResult {
        val started = System.nanoTime()
        val city = CITIES.firstOrNull { it in message } ?: "서울"
        val days = daysAhead(message, today)
        val weather = ctx.weather?.let { provider ->
            runCatching { provider.forecast(city, days) }.getOrNull()?.also { ctx.weatherInfo = it }
        }
        val dayWord = when (days) { 0 -> "오늘"; 1 -> "내일"; 2 -> "모레"; else -> "그날" }
        val weatherLine = weather?.let {
            "$dayWord ${it.city}${josa(it.city, "은", "는")} ${it.summary}, ${Math.round(it.tempMin)}~${Math.round(it.tempMax)}°C예요(${it.advice.substringBefore(" · ")})."
        }.orEmpty()

        val wantsToBuy = BUY.any { it in message }
        // "블랙 슬랙스 사고 싶어" names something to buy, not something already owned: don't anchor on a look-alike.
        val anchor = if (wantsToBuy) null else ItemResolver.resolve(message, ctx.closet.values, max = 1).firstOrNull()?.item
        val occasion = OCCASIONS.entries.firstOrNull { (_, v) -> v.first.any { it in message } }
        val styling = anchor != null || occasion != null || ModelRouter.hasStylingCue(message)

        val reply: String
        var outfits = emptyList<OutfitView>()
        when {
            !styling -> reply = listOf(
                "지금은 옷 고르는 일만 도와드릴 수 있어요.", weatherLine, "오늘 어디 가세요? 일정을 알려 주시면 옷장에서 골라 드릴게요.",
            ).filter { it.isNotBlank() }.joinToString(" ")
            ctx.closet.isEmpty() -> reply = listOf(cause.lead, weatherLine,
                "옷장이 비어 있어요. 옷을 등록하거나 샘플 옷장을 불러오면 바로 추천해 드릴게요.").filter { it.isNotBlank() }.joinToString(" ")
            else -> {
                val result = Styling.recommendOutfits(ctx.closet.values.toList(), RecommendRequest(
                    temperature = weather?.feelsLikeAvg,
                    occasionTags = listOfNotNull(occasion?.key),
                    targetFormality = occasion?.value?.second,
                    anchorId = anchor?.id,
                    count = 2,
                ), ctx.preferences)
                outfits = result.outfits.mapIndexed { i, o ->
                    OutfitView(title = "코디 ${i + 1}", itemIds = o.itemIds, items = o.items, reason = o.reason, score = o.score, warnings = o.warnings)
                }
                val basis = listOfNotNull(occasion?.key?.let { "$it 상황" }, weather?.let { "기온" }).joinToString("과 ")
                val summary = when {
                    outfits.isEmpty() -> result.notice.ifBlank { "조건에 맞는 조합을 찾지 못했어요. 옷을 조금 더 등록해 보세요." }
                    anchor != null -> "${anchor.title}${josa(anchor.title, "을", "를")} 넣어 ${if (basis.isBlank()) "" else "${basis}에 맞춘 "}조합 ${outfits.size}개를 골랐어요."
                    else -> "${if (basis.isBlank()) "점수가 높은" else "${basis}에 맞춘"} 조합 ${outfits.size}개를 골랐어요."
                }
                val shopping = if (wantsToBuy) "상품 검색은 AI가 다시 연결되면 도와드릴게요. 그동안 지금 옷장으로 입을 수 있는 조합을 먼저 보여 드려요." else ""
                reply = listOf(cause.lead, weatherLine, shopping, summary).filter { it.isNotBlank() }.joinToString(" ")
            }
        }
        val ms = (System.nanoTime() - started) / 1_000_000
        return AgentResult(
            reply = reply, outfits = outfits, weather = weather,
            trace = listOf(mapOf("step" to 1, "type" to "fallback", "cause" to cause.name, "city" to city, "days_ahead" to days,
                "occasion" to occasion?.key, "anchor" to anchor?.id)),
            metrics = mapOf(
                "latency_ms" to ms, "llm_calls" to 0, "tool_calls" to 0, "guardrail_repairs" to 0, "quality_reviews" to 0,
                "guardrail_rejected_items" to 0, "model" to "rules", "prompt_version" to MODE, "mode" to MODE,
                "input_tokens" to 0, "output_tokens" to 0, "total_tokens" to 0,
            ),
        )
    }

    /** Korean particle choice by final consonant: 서울은 / 대구는, 니트를 / 셔츠를. */
    fun josa(word: String, withFinal: String, withoutFinal: String): String {
        val last = word.trimEnd().lastOrNull() ?: return withoutFinal
        if (last !in '\uAC00'..'\uD7A3') return withoutFinal
        return if ((last.code - 0xAC00) % 28 != 0) withFinal else withoutFinal
    }

    private val BUY = listOf("사려", "살까", "사고 싶", "사야", "구매", "쇼핑")

    fun daysAhead(message: String, today: LocalDate): Int = when {
        "모레" in message -> 2
        "내일" in message -> 1
        "주말" in message -> {
            val untilSaturday = (DayOfWeek.SATURDAY.value - today.dayOfWeek.value + 7) % 7
            if (today.dayOfWeek == DayOfWeek.SUNDAY) 0 else untilSaturday
        }
        else -> 0
    }
}

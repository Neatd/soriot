package com.soriot.agent

import com.soriot.domain.Category
import com.soriot.domain.DemoCloset
import com.soriot.domain.OutfitFeedback
import com.soriot.domain.Preferences
import com.soriot.domain.UserProfile
import com.soriot.support.FakeShopping
import com.soriot.support.FakeWeather
import com.soriot.support.ScriptedLlm
import com.soriot.support.call
import com.soriot.support.lastToolOutput
import com.soriot.support.turn
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Agent loop behaviour with a scripted LLM: tool routing, guardrail self-correction, budget, limits. */
class StylistAgentTest {
    private val closet = DemoCloset.withIds().associateBy { it.id }
    private fun ctx(shopping: ProductSearch? = FakeShopping(), budget: Int? = null) =
        AgentContext("u", closet, weather = FakeWeather(), shopping = shopping, userBudget = budget)

    @Test
    fun `weather aware outfit flow`() {
        val llm = ScriptedLlm(
            turn(call("get_weather", "city" to "서울", "days_ahead" to 1)),
            turn(call("recommend_outfit_candidates", "occasion_tags" to listOf("출근"))),
            { m ->
                @Suppress("UNCHECKED_CAST")
                val best = (lastToolOutput(m, "recommend_outfit_candidates")["candidates"] as List<Map<String, Any?>>).first()
                call("final_answer", "reply" to "내일 서울은 춥네요.",
                    "outfits" to listOf(mapOf("title" to "따뜻한 출근룩", "item_ids" to best["item_ids"], "reason" to "뉴트럴 톤")))
            },
        )
        val result = StylistAgent(llm).run("내일 출근룩 추천해줘", emptyList(), ctx())
        assertEquals("서울", result.weather?.city)
        assertEquals("따뜻한 출근룩", result.outfits.single().title)
        // the forecast temperature flowed into candidate generation → a cold-weather outer is included
        assertTrue(result.outfits.single().items.any { it.category == Category.OUTER })
        assertEquals(listOf("get_weather", "recommend_outfit_candidates"),
            result.trace.filter { it["type"] == "tool" }.map { it["name"] })
        assertEquals(3, result.metrics["llm_calls"])
        assertEquals(360, result.metrics["total_tokens"])
    }

    @Test
    fun `guardrail rejects a hallucinated id and the model repairs it`() {
        val llm = ScriptedLlm(
            turn(call("final_answer", "reply" to "이 조합 어때요?",
                "outfits" to listOf(mapOf("item_ids" to listOf("item-00", "black-jeans-999"), "reason" to "x")))),
            { m ->
                @Suppress("UNCHECKED_CAST")
                val problems = lastToolOutput(m, "final_answer")["problems"] as List<String>
                assertTrue(problems.first().contains("옷장에 없는 ID"))
                call("final_answer", "reply" to "수정했어요.",
                    "outfits" to listOf(mapOf("item_ids" to listOf("item-00", "item-05", "item-12"), "reason" to "출근")))
            },
        )
        val result = StylistAgent(llm).run("코디해줘", emptyList(), ctx())
        assertEquals(listOf("item-00", "item-05", "item-12"), result.outfits.single().itemIds)
        assertEquals(1, result.metrics["guardrail_repairs"])
        assertEquals(listOf(false, true), result.trace.filter { it["type"] == "guardrail" }.map { it["accepted"] })
    }

    @Test
    fun `invalid outfits are dropped after max repairs`() {
        val bad = call("final_answer", "reply" to "원피스에 바지!",
            "outfits" to listOf(mapOf("item_ids" to listOf("item-08", "item-05"), "reason" to "x")))
        val result = StylistAgent(ScriptedLlm(turn(bad), turn(bad), turn(bad)), maxRepairs = 2).run("코디", emptyList(), ctx())
        assertTrue(result.outfits.isEmpty())
        assertTrue("제외" in result.reply)
    }

    @Test
    fun `user budget is enforced even if the model ignores it`() {
        val shopping = FakeShopping()
        val llm = ScriptedLlm(
            turn(call("search_products", "query" to "블랙 로퍼", "max_price" to 300_000)),
            { m ->
                @Suppress("UNCHECKED_CAST")
                val products = lastToolOutput(m, "search_products")["products"] as List<Map<String, Any?>>
                call("final_answer", "reply" to "예산 안의 로퍼예요.", "product_ids" to products.map { it["id"] })
            },
        )
        val result = StylistAgent(llm).run("10만원 이하 블랙 로퍼 찾아줘", emptyList(), ctx(shopping, budget = 100_000))
        assertEquals(listOf("블랙 로퍼" to 100_000), shopping.queries)
        assertEquals(listOf("A 로퍼", "B 로퍼"), result.products.map { it.title })
        assertTrue("100,000원" in llm.systems.first())
    }

    @Test
    fun `invented product id is rejected`() {
        val llm = ScriptedLlm(turn(call("final_answer", "reply" to "이 상품!", "product_ids" to listOf("p99"))),
            turn(call("final_answer", "reply" to "검색 후 다시 안내할게요.")))
        val result = StylistAgent(llm).run("신발 추천", emptyList(), ctx())
        assertTrue(result.products.isEmpty())
        assertEquals(1, result.metrics["guardrail_repairs"])
    }

    @Test
    fun `tool errors are returned to the model instead of crashing`() {
        val llm = ScriptedLlm(
            turn(LlmTurn("", listOf(ToolCall("no_such_tool", emptyMap()), ToolCall("recommend_outfit_candidates", mapOf("count" to "many"))))),
            { m ->
                assertTrue(lastToolOutput(m, "no_such_tool").containsKey("error"))
                assertTrue(lastToolOutput(m, "recommend_outfit_candidates")["error"].toString().contains("도구 실행 실패"))
                call("final_answer", "reply" to "ok")
            },
        )
        assertEquals("ok", StylistAgent(llm).run("?", emptyList(), ctx()).reply)
    }

    @Test
    fun `shopping unavailable and per-request search limit`() {
        val echo: (List<Message>) -> LlmTurn = { m -> call("final_answer", "reply" to lastToolOutput(m, "search_products").toString()) }
        val noKey = StylistAgent(ScriptedLlm(turn(call("search_products", "query" to "코트")), echo)).run("코트", emptyList(), ctx(shopping = null))
        assertTrue("SERPAPI_KEY" in noKey.reply)
        val searches = (0 until 4).map { turn(call("search_products", "query" to "q$it")) }.toTypedArray()
        val limited = StylistAgent(ScriptedLlm(*searches, echo)).run("많이 검색", emptyList(), ctx())
        assertTrue("3회까지" in limited.reply)
    }

    @Test
    fun `plain text answers and the step limit`() {
        val plain = StylistAgent(ScriptedLlm(turn(LlmTurn("톤온톤은 같은 색 계열 조합이에요.", emptyList())))).run("톤온톤?", emptyList(), ctx())
        assertTrue(plain.reply.startsWith("톤온톤"))
        val looping = ScriptedLlm(*(0 until 10).map { turn(call("search_closet")) }.toTypedArray())
        val result = StylistAgent(looping, maxSteps = 3).run("?", emptyList(), ctx())
        assertTrue("단계가 너무" in result.reply)
        assertEquals(3, result.metrics["tool_calls"])
    }

    @Test
    fun `history keeps previous outfit ids`() {
        val past = listOf(PastTurn(true, "셔츠로 코디해줘"),
            PastTurn(false, "이렇게 입어보세요", listOf(OutfitView("출근", listOf("item-00"), listOf(closet.getValue("item-00")), "", 90, emptyList()))))
        val messages = StylistAgent.historyMessages(past)
        assertEquals(Role.USER, messages[0].role)
        assertTrue("item-00" in messages[1].text)
    }
}

/** v2: quality gate, referenced items, personalization, prompt context. */
class QualityGateTest {
    private val closet = DemoCloset.withIds().associateBy { it.id }
    private fun id(title: String) = closet.values.first { it.title == title }.id

    @Test
    fun `weather mismatch gets one quality review then the fix is accepted`() {
        val noOuter = listOf(id("네이비 울 니트"), id("베이지 와이드 슬랙스"), id("브라운 더비 슈즈"))
        val withCoat = noOuter + id("카멜 울 코트")
        val llm = ScriptedLlm(
            turn(call("get_weather", "city" to "서울")),
            turn(call("final_answer", "reply" to "니트 코디예요.", "outfits" to listOf(mapOf("item_ids" to noOuter, "reason" to "x")))),
            { m ->
                @Suppress("UNCHECKED_CAST")
                val review = lastToolOutput(m, "final_answer")["quality_review"] as List<String>
                assertTrue(review.any { "아우터" in it })
                call("final_answer", "reply" to "코트를 더했어요.", "outfits" to listOf(mapOf("item_ids" to withCoat, "reason" to "보온")))
            },
        )
        val ctx = AgentContext("u", closet, weather = FakeWeather(max = 4.0, min = -3.0))
        val result = StylistAgent(llm).run("오늘 뭐 입지?", emptyList(), ctx)
        assertEquals(withCoat, result.outfits.single().itemIds)
        assertEquals(1, result.metrics["quality_reviews"])
        assertEquals(0, result.metrics["guardrail_repairs"])
    }

    @Test
    fun `the model may keep its choice after the review if it explains`() {
        val neonRed = listOf(id("네온 그린 트레이닝 상의"), id("레드 체크 플리츠 스커트"), id("화이트 레더 스니커즈"))
        val answer = call("final_answer", "reply" to "과감한 조합을 원하셔서 그대로 둘게요.",
            "outfits" to listOf(mapOf("item_ids" to neonRed, "reason" to "요청대로")))
        val result = StylistAgent(ScriptedLlm(turn(answer), turn(answer))).run("튀게 입고 싶어", emptyList(), AgentContext("u", closet))
        assertEquals(neonRed, result.outfits.single().itemIds) // accepted on the second submission
        assertEquals(1, result.metrics["quality_reviews"])
    }

    @Test
    fun `ignoring the item the user asked about triggers a review`() {
        val skirt = id("레드 체크 플리츠 스커트")
        val withoutSkirt = listOf(id("화이트 옥스포드 셔츠"), id("베이지 와이드 슬랙스"))
        val llm = ScriptedLlm(
            turn(call("final_answer", "reply" to "이렇게 입어 보세요.", "outfits" to listOf(mapOf("item_ids" to withoutSkirt, "reason" to "x")))),
            { m ->
                @Suppress("UNCHECKED_CAST")
                val review = lastToolOutput(m, "final_answer")["quality_review"] as List<String>
                assertTrue(review.single().contains("레드 체크 플리츠 스커트"))
                call("final_answer", "reply" to "스커트로 바꿨어요.",
                    "outfits" to listOf(mapOf("item_ids" to listOf(id("네이비 울 니트"), skirt), "reason" to "네이비와 레드 체크")))
            },
        )
        val result = StylistAgent(llm).run("레드 체크 스커트 어떻게 입지?", emptyList(), AgentContext("u", closet))
        assertTrue(skirt in result.outfits.single().itemIds)
        assertTrue(llm.systems.first().contains("$skirt (레드 체크 플리츠 스커트)")) // resolved ID is given to the model
    }

    @Test
    fun `prompt carries closet index, season, profile and feedback`() {
        val shirt = id("화이트 옥스포드 셔츠")
        val prefs = Preferences.from(UserProfile(gender = "여성", avoidColors = listOf("레드")),
            listOf(OutfitFeedback(listOf(shirt, id("베이지 와이드 슬랙스")), 1)))
        val prompt = Prompts.system(closet, 50_000, prefs, today = java.time.LocalDate.of(2026, 12, 10))
        assertTrue(prompt.contains("$shirt | 화이트 옥스포드 셔츠 | 상의/셔츠 | 화이트"))
        assertTrue(prompt.contains("계절: 겨울"))
        assertTrue(prompt.contains("피하는 색: 레드"))
        assertTrue(prompt.contains("좋아요한 코디: 화이트 옥스포드 셔츠 + 베이지 와이드 슬랙스"))
        assertTrue(prompt.contains("50,000원"))
    }

    @Test
    fun `profile gender is added to shopping queries`() {
        val shopping = FakeShopping()
        val ctx = AgentContext("u", closet, shopping = shopping, preferences = Preferences(UserProfile(gender = "남성")))
        StylistAgent(ScriptedLlm(turn(call("search_products", "query" to "블랙 로퍼")), turn(call("final_answer", "reply" to "ok"))))
            .run("로퍼 찾아줘", emptyList(), ctx)
        assertEquals("남성 블랙 로퍼", shopping.queries.single().first)
    }

    @Test
    fun `avoided colors in a proposed outfit are flagged`() {
        val ctx = AgentContext("u", closet, preferences = Preferences(UserProfile(avoidColors = listOf("레드"))))
        val verdict = StylistAgent(ScriptedLlm()).checkFinalAnswer(mapOf("reply" to "x",
            "outfits" to listOf(mapOf("item_ids" to listOf(id("네이비 울 니트"), id("레드 체크 플리츠 스커트"))))), ctx)
        assertTrue(verdict.accepted && verdict.quality.any { "피하는 색" in it })
    }
}

package com.soriot.agent

import com.soriot.domain.Category
import com.soriot.domain.DemoCloset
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

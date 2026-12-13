package com.soriot.agent

import com.soriot.domain.DemoCloset
import com.soriot.support.FakeWeather
import com.soriot.support.ScriptedLlm
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate

class RoutingTest {
    private val closet = DemoCloset.withIds().associateBy { it.id }
    private fun ctx(weather: WeatherProvider? = FakeWeather()) = AgentContext(ownerId = "u", closet = closet, weather = weather)

    @Test
    fun `small talk goes to the light model, styling tasks to the standard model`() {
        assertEquals(ModelTier.LIGHT, ModelRouter.route("안녕하세요 감사합니다", emptyList(), 0))
        assertEquals(ModelTier.LIGHT, ModelRouter.route("로또 번호 알려줘", emptyList(), 0))
        assertEquals(ModelTier.STANDARD, ModelRouter.route("내일 출근할 때 뭐 입을까?", emptyList(), 0))
        assertEquals(ModelTier.STANDARD, ModelRouter.route("이거랑 어울리는 거", emptyList(), 0))
        assertEquals(ModelTier.STANDARD, ModelRouter.route("그거", emptyList(), referencedItems = 1))
    }

    @Test
    fun `a short follow-up right after outfits stays on the standard model`() {
        val outfit = OutfitView("코디 1", listOf("item-00"), listOf(closet.getValue("item-00")), "", 90, emptyList())
        val history = listOf(PastTurn(true, "코디해줘"), PastTurn(false, "골랐어요", listOf(outfit)))
        assertEquals(ModelTier.STANDARD, ModelRouter.route("다른 거는?", history, 0))
    }

    @Test
    fun `routes fall back to the standard client when no light model is configured`() {
        val standard = ScriptedLlm()
        assertTrue(LlmRoutes(standard).forTier(ModelTier.LIGHT) === standard)
    }

    @Test
    fun `failover switches provider and keeps using it during the cooldown`() {
        var now = 0L
        var primaryCalls = 0
        val primary = object : LlmClient {
            override val model = "primary"
            override fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): LlmTurn {
                primaryCalls++
                throw ProviderUnavailableException("AI 사용 한도를 초과했습니다.")
            }
        }
        val secondary = ScriptedLlm()
        val client = FailoverLlmClient(primary, secondary, cooldownMs = 1000, clock = { now })
        client.complete("s", emptyList(), emptyList())
        client.complete("s", emptyList(), emptyList())
        assertEquals(1, primaryCalls)       // circuit open: second call skips the dead provider
        assertEquals(2, secondary.seen.size)
        now = 1001
        client.complete("s", emptyList(), emptyList())
        assertEquals(2, primaryCalls)       // cooldown over: primary is tried again
    }

    @Test
    fun `circuit breaker fails fast after a provider failure, then retries after the window`() {
        var now = 0L
        var calls = 0
        val flaky = object : LlmClient {
            override val model = "flaky"
            override fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): LlmTurn {
                calls++
                throw ProviderUnavailableException("AI 사용 한도를 초과했습니다.")
            }
        }
        val breaker = CircuitBreakerLlmClient(flaky, openMs = 1000, clock = { now })
        repeat(3) { runCatching { breaker.complete("s", emptyList(), emptyList()) } }
        assertEquals(1, calls) // later calls fail immediately without touching the provider
        assertTrue(breaker.isOpen)
        val error = runCatching { breaker.complete("s", emptyList(), emptyList()) }.exceptionOrNull()
        assertEquals("AI 사용 한도를 초과했습니다.", error?.message)
        now = 1001
        runCatching { breaker.complete("s", emptyList(), emptyList()) }
        assertEquals(2, calls)
    }

    @Test
    fun `failover reports the secondary's failure`() {
        val failing = object : LlmClient {
            override val model = "x"
            override fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): LlmTurn =
                throw ProviderUnavailableException("down")
        }
        val error = runCatching { FailoverLlmClient(failing, failing).complete("s", emptyList(), emptyList()) }.exceptionOrNull()
        assertTrue(error is ProviderUnavailableException)
    }

    @Test
    fun `rule engine answers a styling request with valid outfits from the closet`() {
        val c = ctx()
        val result = RuleBasedStylist.answer("내일 부산 출근룩 골라줘", c, RuleBasedStylist.Cause.QUOTA)
        assertTrue(result.outfits.isNotEmpty())
        result.outfits.forEach { o -> assertTrue(o.itemIds.all { it in closet }) }
        assertTrue("출근" in result.reply && "부산" in result.reply)
        assertEquals(RuleBasedStylist.MODE, result.metrics["mode"])
        assertEquals("부산", c.weatherInfo?.city)
    }

    @Test
    fun `rule engine keeps a garment named in the message`() {
        val skirt = closet.values.first { "스커트" in it.title }
        val result = RuleBasedStylist.answer("레드 체크 스커트로 코디해줘", ctx(), RuleBasedStylist.Cause.PROVIDER)
        assertTrue(result.outfits.all { skirt.id in it.itemIds })
    }

    @Test
    fun `rule engine steers off-topic messages back to plans without outfits`() {
        val result = RuleBasedStylist.answer("로또 번호 알려줘", ctx(), RuleBasedStylist.Cause.QUOTA)
        assertTrue(result.outfits.isEmpty())
        assertTrue(result.reply.trim().endsWith("드릴게요.") && "어디 가세요?" in result.reply)
    }

    @Test
    fun `rule engine still answers when the weather service is down`() {
        val broken = object : WeatherProvider {
            override fun forecast(city: String, daysAhead: Int) = throw ProviderUnavailableException("날씨 실패")
        }
        val result = RuleBasedStylist.answer("데이트 코디", ctx(broken), RuleBasedStylist.Cause.PROVIDER)
        assertTrue(result.outfits.isNotEmpty())
        assertEquals(null, result.weather)
    }

    @Test
    fun `day words and particles`() {
        val saturday = LocalDate.of(2026, 12, 12)
        assertEquals(1, RuleBasedStylist.daysAhead("내일 뭐 입지", saturday))
        assertEquals(0, RuleBasedStylist.daysAhead("이번 주말", saturday))
        assertEquals(5, RuleBasedStylist.daysAhead("이번 주말", LocalDate.of(2026, 12, 7)))
        assertEquals("은", RuleBasedStylist.josa("서울", "은", "는"))
        assertEquals("는", RuleBasedStylist.josa("대구", "은", "는"))
        assertFalse(RuleBasedStylist.josa("Tokyo", "은", "는") == "은")
    }
}

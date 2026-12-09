package com.soriot.support

import com.soriot.agent.LlmClient
import com.soriot.agent.LlmTurn
import com.soriot.agent.Message
import com.soriot.agent.Product
import com.soriot.agent.ProductSearch
import com.soriot.agent.ToolCall
import com.soriot.agent.ToolSpec
import com.soriot.agent.Usage
import com.soriot.agent.VisionClient
import com.soriot.agent.WeatherProvider
import com.soriot.domain.Category
import com.soriot.domain.GarmentDraft
import com.soriot.domain.Season
import com.soriot.domain.WeatherInfo
import com.soriot.domain.WeatherRules

/** Deterministic stand-ins so tests never hit the network or spend API money. */
fun call(name: String, vararg args: Pair<String, Any?>) =
    LlmTurn("", listOf(ToolCall(name, mapOf(*args), "call-$name")), usage = Usage(100, 20, 120))

fun lastToolOutput(messages: List<Message>, name: String): Map<String, Any?> =
    messages.asReversed().flatMap { it.toolResults }.firstOrNull { it.name == name }?.content
        ?: error("no result for $name")

/** Replays a script of turns; a step may depend on the conversation so far. */
class ScriptedLlm(vararg steps: (List<Message>) -> LlmTurn) : LlmClient {
    override val model = "scripted"
    private val queue = ArrayDeque(steps.toList())
    val seen = mutableListOf<List<Message>>()
    val systems = mutableListOf<String>()

    override fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): LlmTurn {
        seen += messages.toList()
        systems += system
        val step = queue.removeFirstOrNull() ?: return LlmTurn("기본 응답", emptyList())
        return step(messages)
    }

    fun enqueue(vararg steps: (List<Message>) -> LlmTurn) = queue.addAll(steps)
}

fun turn(t: LlmTurn): (List<Message>) -> LlmTurn = { t }

class FakeWeather(private val max: Double = 6.0, private val min: Double = -2.0, private val rain: Int = 10) : WeatherProvider {
    val calls = mutableListOf<Pair<String, Int>>()
    override fun forecast(city: String, daysAhead: Int): WeatherInfo {
        calls += city to daysAhead
        return WeatherRules.build(city, "2026-12-10", max, min, rain, 1)
    }
}

class FakeShopping : ProductSearch {
    val queries = mutableListOf<Pair<String, Int?>>()
    override fun search(query: String, maxPrice: Int?, limit: Int): List<Product> {
        queries += query to maxPrice
        return listOf("A 로퍼" to 39_000, "B 로퍼" to 89_000, "C 로퍼" to 159_000)
            .filter { maxPrice == null || it.second <= maxPrice }
            .mapIndexed { i, (title, price) ->
                Product(title, "테스트몰", price.toDouble(), "₩%,d".format(price), "https://example.com/$i")
            }.take(limit)
    }
}

class FakeVision : VisionClient {
    override fun tagGarment(image: ByteArray) = GarmentDraft("네이비 니트", Category.TOP, colors = listOf("네이비"),
        seasons = listOf(Season.AUTUMN, Season.WINTER), formality = 3, tags = listOf("출근"), confidence = 0.8)

    override fun describe(image: ByteArray) = "사진 설명 테스트 응답"
}

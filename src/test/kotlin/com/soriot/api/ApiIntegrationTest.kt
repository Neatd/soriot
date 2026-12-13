package com.soriot.api

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.soriot.agent.ProviderUnavailableException
import com.soriot.agent.VisionClient
import com.soriot.agent.WeatherProvider
import com.soriot.support.FakeVision
import com.soriot.support.FakeWeather
import com.soriot.support.ScriptedLlm
import com.soriot.support.call
import com.soriot.support.turn
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.multipart
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.UUID
import javax.imageio.ImageIO

/** End-to-end HTTP tests: real Spring context, H2 database, fake AI/weather providers (no network, no cost). */
@SpringBootTest(properties = [
    "spring.datasource.url=jdbc:h2:mem:soriot-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
    "soriot.gemini.api-key=test-key",
    "soriot.limits.ai-calls-per-user-per-day=5",
])
@AutoConfigureMockMvc
@Import(ApiIntegrationTest.Fakes::class)
class ApiIntegrationTest {
    @TestConfiguration
    class Fakes {
        @Bean @Primary fun scriptedLlm() = ScriptedLlm()
        @Bean @Primary fun fakeVision(): VisionClient = FakeVision()
        @Bean @Primary fun fakeWeather(): WeatherProvider = FakeWeather()
    }

    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var llm: ScriptedLlm
    @Autowired lateinit var mapper: ObjectMapper

    private fun ResultActionsDsl.json(): Map<String, Any?> = mapper.readValue(andReturn().response.contentAsString)

    private fun account(): String {
        val name = "u" + UUID.randomUUID().toString().take(8)
        return mvc.post("/api/auth/register") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"username":"$name","password":"test-password-123"}"""
        }.andExpect { status { isCreated() } }.json()["token"] as String
    }

    private fun bearer(token: String) = "Bearer $token"

    @Suppress("UNCHECKED_CAST")
    private fun seedDemo(token: String): List<Map<String, Any?>> =
        mvc.post("/api/closet/demo") { header("Authorization", bearer(token)) }
            .andExpect { status { isCreated() } }.json()["items"] as List<Map<String, Any?>>

    private fun newConversation(token: String) =
        mvc.post("/api/conversations") { header("Authorization", bearer(token)) }.json()["id"] as String

    private fun chat(token: String, cid: String, message: String) = mvc.post("/api/chat") {
        header("Authorization", bearer(token))
        contentType = MediaType.APPLICATION_JSON
        content = mapper.writeValueAsString(mapOf("message" to message, "conversationId" to cid))
    }

    @Test
    fun `health is public and everything else requires a token`() {
        mvc.get("/api/health").andExpect { status { isOk() }; jsonPath("$.status") { value("ok") } }
        mvc.get("/api/closet").andExpect { status { isUnauthorized() } }
        mvc.post("/api/auth/login") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"username":"nobody_here","password":"wrong-password-1"}"""
        }.andExpect { status { isUnauthorized() } }
        val token = account()
        mvc.get("/api/closet") { header("Authorization", bearer(token)) }.andExpect { status { isOk() } }
        mvc.post("/api/auth/logout") { header("Authorization", bearer(token)) }.andExpect { status { isOk() } }
        mvc.get("/api/closet") { header("Authorization", bearer(token)) }.andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `demo closet, gap analysis, pairings, rule-based outfits and user isolation`() {
        val alice = account()
        val bob = account()
        val items = seedDemo(alice)
        assertEquals(14, items.size)
        mvc.post("/api/closet/demo") { header("Authorization", bearer(alice)) }.andExpect { status { isConflict() } }
        mvc.get("/api/closet") { header("Authorization", bearer(bob)) }.andExpect { jsonPath("$.totalCount") { value(0) } }
        mvc.get("/api/closet/gaps") { header("Authorization", bearer(alice)) }
            .andExpect { status { isOk() }; jsonPath("$.suggestions[0].newOutfits") { exists() } }
        val shirtId = items.first { it["title"] == "화이트 옥스포드 셔츠" }["id"]
        mvc.get("/api/closet/items/$shirtId/pairings") { header("Authorization", bearer(alice)) }.andExpect { status { isOk() } }
        mvc.get("/api/closet/items/$shirtId/pairings") { header("Authorization", bearer(bob)) }.andExpect { status { isNotFound() } }
        mvc.delete("/api/closet/items/$shirtId") { header("Authorization", bearer(bob)) }.andExpect { status { isNotFound() } }
        mvc.post("/api/recommend") {
            header("Authorization", bearer(alice)); contentType = MediaType.APPLICATION_JSON; content = """{"temperature":2}"""
        }.andExpect { status { isOk() }; jsonPath("$.outfits[0].score") { exists() } }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `chat runs the agent, persists the trace and keeps history`() {
        val alice = account()
        val items = seedDemo(alice)
        val shirt = items.first { it["title"] == "화이트 옥스포드 셔츠" }["id"] as String
        val slacks = items.first { it["title"] == "베이지 와이드 슬랙스" }["id"] as String
        val cid = newConversation(alice)
        llm.enqueue(turn(call("search_closet", "keyword" to "셔츠")),
            turn(call("final_answer", "reply" to "셔츠 코디예요.",
                "outfits" to listOf(mapOf("title" to "출근", "item_ids" to listOf(shirt, slacks), "reason" to "뉴트럴")))))
        val body = chat(alice, cid, "셔츠로 코디해줘").andExpect { status { isOk() } }.json()
        val outfit = (body["outfits"] as List<Map<String, Any?>>).single()
        assertEquals(listOf(shirt, slacks), outfit["itemIds"])
        assertEquals(1, (body["metrics"] as Map<String, Any?>)["tool_calls"])

        llm.enqueue(turn(call("final_answer", "reply" to "네")))
        chat(alice, cid, "그 셔츠 다른 조합은?").andExpect { status { isOk() } }
        assertTrue(shirt in llm.seen.last()[1].text) // previous outfit IDs are carried into the next turn
        val history: List<Map<String, Any?>> = mapper.readValue(
            mvc.get("/api/conversations/$cid/messages") { header("Authorization", bearer(alice)) }.andReturn().response.contentAsString)
        assertEquals(listOf("user", "assistant", "user", "assistant"), history.map { it["role"] })

        val bob = account()
        chat(bob, cid, "x").andExpect { status { isNotFound() } }
    }

    @Test
    fun `after the daily AI limit the chat falls back to the rule engine instead of failing`() {
        val token = account()
        seedDemo(token)
        val cid = newConversation(token)
        repeat(5) {
            llm.enqueue(turn(call("final_answer", "reply" to "ok")))
            chat(token, cid, "안녕").andExpect { status { isOk() } }
        }
        val calls = llm.seen.size
        chat(token, cid, "내일 출근룩 골라줘").andExpect {
            status { isOk() }
            jsonPath("$.metrics.mode") { value("rules-fallback") }
            jsonPath("$.outfits[0].itemIds") { exists() }
        }
        assertEquals(calls, llm.seen.size) // no LLM call once the quota is used up
        mvc.get("/api/me/usage") { header("Authorization", bearer(token)) }.andExpect { jsonPath("$.remaining") { value(0) } }
    }

    @Test
    fun `provider outage degrades to the rule engine`() {
        val token = account()
        seedDemo(token)
        val cid = newConversation(token)
        llm.enqueue({ _ -> throw ProviderUnavailableException("AI 사용 한도를 초과했습니다.") })
        chat(token, cid, "데이트 코디 추천해줘").andExpect {
            status { isOk() }
            jsonPath("$.metrics.mode") { value("rules-fallback") }
            jsonPath("$.trace[0].cause") { value("PROVIDER") }
        }
    }

    @Test
    fun `image upload is private and auto-tagging returns a draft`() {
        val alice = account()
        val bob = account()
        val png = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB), "png", it) }.toByteArray()
        val imageId = mvc.multipart("/api/images") {
            file(MockMultipartFile("file", "a.png", "image/png", png))
            header("Authorization", bearer(alice))
        }.andExpect { status { isCreated() } }.json()["imageId"] as String
        mvc.get("/api/images/$imageId") { header("Authorization", bearer(bob)) }.andExpect { status { isNotFound() } }
        mvc.get("/api/images/$imageId") { header("Authorization", bearer(alice)) }
            .andExpect { status { isOk() }; content { contentType(MediaType.IMAGE_JPEG) } }
        mvc.post("/api/images/$imageId/autotag") { header("Authorization", bearer(alice)) }
            .andExpect { status { isOk() }; jsonPath("$.category") { value("TOP") } }
        mvc.post("/api/closet/items") {
            header("Authorization", bearer(bob)); contentType = MediaType.APPLICATION_JSON
            content = """{"title":"x","category":"TOP","imageId":"$imageId"}"""
        }.andExpect { status { isNotFound() } }
        mvc.multipart("/api/images") {
            file(MockMultipartFile("file", "a.txt", "text/plain", "not an image".toByteArray()))
            header("Authorization", bearer(alice))
        }.andExpect { status { isUnprocessableEntity() } }
    }

    @Test
    fun `invalid input is rejected with 422`() {
        val token = account()
        fun postItem(json: String) = mvc.post("/api/closet/items") {
            header("Authorization", bearer(token)); contentType = MediaType.APPLICATION_JSON; content = json
        }
        postItem("""{"title":" ","category":"TOP"}""").andExpect { status { isUnprocessableEntity() } }
        postItem("""{"title":"x","category":"INVALID"}""").andExpect { status { isUnprocessableEntity() } }
        postItem("""{"title":"x","category":"TOP","formality":9}""").andExpect { status { isUnprocessableEntity() } }
        postItem("""{"title":"네이비 니트","category":"TOP","colors":["네이비"]}""")
            .andExpect { status { isCreated() }; jsonPath("$.swatch") { value("#1f2a44") } }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `profile and feedback personalize recommendations and reach the agent prompt`() {
        val token = account()
        val items = seedDemo(token)
        mvc.put("/api/me/profile") {
            header("Authorization", bearer(token)); contentType = MediaType.APPLICATION_JSON
            content = """{"gender":"여성","styleKeywords":["미니멀"],"avoidColors":["레드"],"notes":"키 160"}"""
        }.andExpect { status { isOk() }; jsonPath("$.avoidColors[0]") { value("레드") } }
        mvc.put("/api/me/profile") {
            header("Authorization", bearer(token)); contentType = MediaType.APPLICATION_JSON; content = """{"gender":"기타"}"""
        }.andExpect { status { isUnprocessableEntity() } }

        val recommended = mvc.post("/api/recommend") {
            header("Authorization", bearer(token)); contentType = MediaType.APPLICATION_JSON; content = """{"season":"WINTER","count":5}"""
        }.json()["outfits"] as List<Map<String, Any?>>
        val titles = recommended.flatMap { o -> (o["items"] as List<Map<String, Any?>>).map { it["title"] } }
        assertTrue(titles.none { it == "레드 체크 플리츠 스커트" })

        val pair = listOf(items.first { it["title"] == "화이트 옥스포드 셔츠" }["id"], items.first { it["title"] == "베이지 와이드 슬랙스" }["id"])
        mvc.post("/api/feedback") {
            header("Authorization", bearer(token)); contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(mapOf("itemIds" to pair, "rating" to 1))
        }.andExpect { status { isCreated() } }
        mvc.post("/api/feedback") {
            header("Authorization", bearer(account())); contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(mapOf("itemIds" to pair, "rating" to 1))
        }.andExpect { status { isNotFound() } } // someone else's garments

        val cid = newConversation(token)
        llm.enqueue(turn(call("final_answer", "reply" to "ok")))
        chat(token, cid, "오늘 뭐 입지?").andExpect { status { isOk() } }
        val prompt = llm.systems.last()
        assertTrue("피하는 색: 레드" in prompt && "좋아요한 코디: 화이트 옥스포드 셔츠 + 베이지 와이드 슬랙스" in prompt)
    }
}

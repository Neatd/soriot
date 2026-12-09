package com.soriot.infra

import com.fasterxml.jackson.databind.JsonNode
import com.soriot.agent.Product
import com.soriot.agent.ProductSearch
import com.soriot.agent.ProviderUnavailableException
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.RestClient
import org.springframework.web.client.body
import java.net.http.HttpClient
import java.time.Duration

/** Google Shopping results via SerpAPI, normalized and budget-filtered. Only created when SERPAPI_KEY is set. */
class SerpApiShopping(private val apiKey: String) : ProductSearch {
    private val http = RestClient.builder()
        .requestFactory(JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build())
            .apply { setReadTimeout(Duration.ofSeconds(20)) })
        .build()

    override fun search(query: String, maxPrice: Int?, limit: Int): List<Product> {
        val results = try {
            http.get().uri { b ->
                b.scheme("https").host("serpapi.com").path("/search.json")
                    .queryParam("engine", "google_shopping").queryParam("q", query)
                    .queryParam("gl", "kr").queryParam("hl", "ko").queryParam("api_key", apiKey).build()
            }.retrieve().body<JsonNode>()?.path("shopping_results")
        } catch (e: Exception) {
            throw ProviderUnavailableException("상품 검색 서비스에 연결하지 못했습니다.", e)
        }
        return normalize(results?.toList().orEmpty(), maxPrice).take(limit)
    }

    companion object {
        /**
         * Keeps only safe https links, de-duplicates, and when a budget is set drops items whose price is unknown
         * or not clearly in KRW (a "$20" item must not pass a 50,000원 ceiling).
         */
        fun normalize(raw: List<JsonNode>, maxPrice: Int?): List<Product> {
            val seen = mutableSetOf<String>()
            return raw.mapNotNull { r ->
                val link = r.path("product_link").asText(null) ?: r.path("link").asText(null) ?: return@mapNotNull null
                if (!link.startsWith("https://") || !seen.add(link)) return@mapNotNull null
                val priceText = r.path("price").asText("")
                val krw = "₩" in priceText || "원" in priceText
                val price = r.path("extracted_price").takeIf { it.isNumber }?.asDouble()
                if (maxPrice != null && (price == null || !krw || price > maxPrice)) return@mapNotNull null
                Product(
                    title = r.path("title").asText("상품명 없음"), merchant = r.path("source").asText(""),
                    price = if (krw) price else null, priceText = priceText.ifBlank { "가격 정보 없음" },
                    link = link, image = r.path("thumbnail").asText(null),
                )
            }
        }
    }
}

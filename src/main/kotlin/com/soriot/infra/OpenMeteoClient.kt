package com.soriot.infra

import com.fasterxml.jackson.databind.JsonNode
import com.soriot.agent.LocationNotFoundException
import com.soriot.agent.ProviderUnavailableException
import com.soriot.agent.WeatherProvider
import com.soriot.domain.WeatherInfo
import com.soriot.domain.WeatherRules
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.RestClient
import org.springframework.web.client.body
import java.net.http.HttpClient
import java.time.Duration

/** Real forecasts from Open-Meteo (free, no API key). Common Korean cities skip the geocoding call. */
class OpenMeteoClient : WeatherProvider {
    private val http = RestClient.builder()
        .requestFactory(JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build())
            .apply { setReadTimeout(Duration.ofSeconds(10)) })
        .build()

    override fun forecast(city: String, daysAhead: Int): WeatherInfo {
        val (name, lat, lon) = locate(city.ifBlank { "서울" })
        val daily = try {
            http.get().uri { b ->
                b.scheme("https").host("api.open-meteo.com").path("/v1/forecast")
                    .queryParam("latitude", lat).queryParam("longitude", lon)
                    .queryParam("timezone", "Asia/Seoul").queryParam("forecast_days", 7)
                    .queryParam("daily", "weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max")
                    .build()
            }.retrieve().body<JsonNode>()?.path("daily") ?: throw IllegalStateException("empty forecast")
        } catch (e: Exception) {
            throw ProviderUnavailableException("날씨 정보를 가져오지 못했습니다.", e)
        }
        val i = daysAhead.coerceIn(0, daily.path("time").size() - 1)
        return WeatherRules.build(
            city = name, date = daily.path("time").path(i).asText(),
            tempMax = daily.path("temperature_2m_max").path(i).asDouble(),
            tempMin = daily.path("temperature_2m_min").path(i).asDouble(),
            rain = daily.path("precipitation_probability_max").path(i).asInt(0),
            code = daily.path("weather_code").path(i).asInt(0),
        )
    }

    private fun locate(city: String): Triple<String, Double, Double> {
        var name = city.trim()
        if (name.endsWith("특별시") || name.endsWith("광역시")) name = name.dropLast(3)
        else if (name.endsWith("시") && name.dropLast(1) in KOREAN_CITIES) name = name.dropLast(1)
        KOREAN_CITIES[name]?.let { return Triple(name, it.first, it.second) }
        val result = try {
            http.get().uri { b ->
                b.scheme("https").host("geocoding-api.open-meteo.com").path("/v1/search")
                    .queryParam("name", city).queryParam("count", 1).queryParam("language", "ko").build()
            }.retrieve().body<JsonNode>()?.path("results")?.path(0)
        } catch (e: Exception) {
            throw ProviderUnavailableException("날씨 정보를 가져오지 못했습니다.", e)
        }
        if (result == null || result.isMissingNode) throw LocationNotFoundException("'$city' 위치를 찾지 못했습니다.")
        return Triple(result.path("name").asText(city), result.path("latitude").asDouble(), result.path("longitude").asDouble())
    }

    companion object {
        val KOREAN_CITIES = mapOf(
            "서울" to (37.5665 to 126.9780), "부산" to (35.1796 to 129.0756), "인천" to (37.4563 to 126.7052),
            "대구" to (35.8714 to 128.6014), "대전" to (36.3504 to 127.3845), "광주" to (35.1595 to 126.8526),
            "울산" to (35.5384 to 129.3114), "세종" to (36.4800 to 127.2890), "수원" to (37.2636 to 127.0286),
            "성남" to (37.4200 to 127.1267), "고양" to (37.6584 to 126.8320), "용인" to (37.2411 to 127.1776),
            "청주" to (36.6424 to 127.4890), "전주" to (35.8242 to 127.1480), "춘천" to (37.8813 to 127.7298),
            "강릉" to (37.7519 to 128.8761), "제주" to (33.4996 to 126.5312), "포항" to (36.0190 to 129.3435),
        )
    }
}

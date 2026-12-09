package com.soriot.domain

data class WeatherInfo(
    val city: String,
    val date: String,
    val summary: String,
    val tempMax: Double,
    val tempMin: Double,
    val feelsLikeAvg: Double,
    val rainProbability: Int,
    val advice: String,
    val source: String = "open-meteo.com",
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "city" to city, "date" to date, "summary" to summary, "temp_max" to tempMax, "temp_min" to tempMin,
        "feels_like_avg" to feelsLikeAvg, "rain_probability" to rainProbability, "advice" to advice, "source" to source,
    )
}

object WeatherRules {
    private val CODES = mapOf(
        0 to "맑음", 1 to "대체로 맑음", 2 to "구름 조금", 3 to "흐림", 45 to "안개", 48 to "안개",
        51 to "이슬비", 53 to "이슬비", 55 to "이슬비", 61 to "비", 63 to "비", 65 to "강한 비",
        71 to "눈", 73 to "눈", 75 to "많은 눈", 80 to "소나기", 81 to "소나기", 82 to "강한 소나기",
        95 to "뇌우", 96 to "뇌우", 99 to "뇌우",
    )

    fun describe(code: Int): String = CODES[code] ?: "정보 없음"

    fun layeringAdvice(tempMax: Double, tempMin: Double, rainProbability: Int): String {
        val feel = (tempMax + tempMin) / 2
        var tip = when {
            feel >= 23 -> "반팔·린넨 등 가벼운 옷, 아우터 불필요"
            feel >= 17 -> "긴팔 셔츠·얇은 니트, 아침저녁용 가벼운 겉옷"
            feel >= 12 -> "니트·맨투맨에 재킷이나 트렌치코트"
            feel >= 5 -> "니트에 울 코트, 두꺼운 하의"
            else -> "패딩·두꺼운 코트와 보온 이너 필수"
        }
        if (tempMax - tempMin >= 10) tip += " · 일교차가 커서 벗고 입기 쉬운 레이어드 추천"
        if (rainProbability >= 50) tip += " · 비 소식: 젖어도 되는 신발, 밝은 스웨이드·롱 기장 하의 피하기"
        return tip
    }

    fun build(city: String, date: String, tempMax: Double, tempMin: Double, rain: Int, code: Int) = WeatherInfo(
        city = city, date = date, summary = describe(code), tempMax = tempMax, tempMin = tempMin,
        feelsLikeAvg = Math.round((tempMax + tempMin) / 2 * 10) / 10.0, rainProbability = rain,
        advice = layeringAdvice(tempMax, tempMin, rain),
    )
}

package com.soriot.agent

/*
 * Which model answers a turn, and what happens when it can't.
 *
 *  - ModelRouter: small talk and off-topic turns go to a lighter (cheaper, faster) model; anything about
 *    clothes, weather, plans or shopping goes to the standard model. Misrouting is cheap either way:
 *    the same prompt, tools and guardrail apply to both.
 *  - FailoverLlmClient: when the primary provider fails (quota, outage, bad key), switch to the secondary
 *    provider and keep using it for a cooldown period, so every request doesn't wait on a dead provider.
 *  - CircuitBreakerLlmClient: once every provider has failed, fail fast for a while so the caller
 *    (StylistService) answers with the rule engine in about a second instead of waiting on retries again.
 */

enum class ModelTier { LIGHT, STANDARD }

/** The clients a chat turn can use. `light` is optional; without it every turn uses `standard`. */
data class LlmRoutes(val standard: LlmClient, val light: LlmClient? = null) {
    fun forTier(tier: ModelTier): LlmClient = if (tier == ModelTier.LIGHT) light ?: standard else standard
}

object ModelRouter {
    /** Words that signal a styling task. Kept specific so greetings like "감사합니다" don't match "사". */
    private val CUES = listOf(
        "옷", "코디", "입을", "입고", "입기", "입어", "입으", "입지", "신을", "신고", "걸칠", "패션", "스타일", "룩", "착장",
        "날씨", "기온", "추워", "추운", "춥", "더워", "더운", "덥", "쌀쌀", "비가", "비 오", "비와", "눈 오", "눈이", "장마", "바람",
        "출근", "회사", "면접", "미팅", "데이트", "소개팅", "하객", "결혼식", "여행", "캠핑", "운동", "등산", "파티", "모임", "약속", "외출", "나가",
        "사려", "살까", "사고 싶", "사야", "구매", "쇼핑", "가격", "만원", "예산", "추천", "골라", "어울", "매치", "색깔", "컬러",
        "상의", "하의", "아우터", "셔츠", "니트", "티셔츠", "맨투맨", "후드", "바지", "슬랙스", "청바지", "데님", "스커트", "치마", "원피스",
        "코트", "패딩", "재킷", "자켓", "가디건", "점퍼", "신발", "운동화", "스니커즈", "구두", "로퍼", "부츠", "가방", "모자", "액세서리", "옷장",
    )

    fun hasStylingCue(message: String): Boolean = CUES.any { it in message }

    fun route(message: String, history: List<PastTurn>, referencedItems: Int): ModelTier {
        val text = message.trim()
        val followUpOnOutfits = history.lastOrNull { !it.fromUser }?.outfits?.isNotEmpty() == true && text.length <= 40
        return when {
            referencedItems > 0 -> ModelTier.STANDARD // names a garment in the closet
            hasStylingCue(text) -> ModelTier.STANDARD
            followUpOnOutfits -> ModelTier.STANDARD    // "다른 거는?" right after outfits
            text.length > 120 -> ModelTier.STANDARD
            else -> ModelTier.LIGHT
        }
    }
}

/**
 * Primary → secondary failover with a simple circuit breaker. Only [ProviderUnavailableException]
 * triggers a switch; the secondary's own failure is reported to the caller as is.
 */
class FailoverLlmClient(
    private val primary: LlmClient,
    private val secondary: LlmClient,
    private val cooldownMs: Long = 60_000,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onFailover: (ProviderUnavailableException) -> Unit = {},
) : LlmClient {
    override val model: String get() = primary.model

    @Volatile private var primaryBlockedUntil = 0L

    override fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): LlmTurn {
        if (clock() >= primaryBlockedUntil) {
            try {
                return primary.complete(system, messages, tools)
            } catch (e: ProviderUnavailableException) {
                primaryBlockedUntil = clock() + cooldownMs
                onFailover(e)
            }
        }
        return secondary.complete(system, messages, tools)
    }
}

/**
 * Fails fast for [openMs] after the wrapped client fails, instead of letting each request wait through
 * retries and timeouts again. The next call after the window tries the provider once more.
 */
class CircuitBreakerLlmClient(
    private val delegate: LlmClient,
    private val openMs: Long = 120_000,
    private val clock: () -> Long = System::currentTimeMillis,
) : LlmClient {
    override val model: String get() = delegate.model

    @Volatile private var openUntil = 0L
    @Volatile private var lastError = ""

    val isOpen: Boolean get() = clock() < openUntil

    override fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): LlmTurn {
        if (isOpen) throw ProviderUnavailableException(lastError.ifBlank { "AI 연결이 잠시 원활하지 않습니다." })
        try {
            return delegate.complete(system, messages, tools)
        } catch (e: ProviderUnavailableException) {
            lastError = e.message.orEmpty()
            openUntil = clock() + openMs
            throw e
        }
    }
}

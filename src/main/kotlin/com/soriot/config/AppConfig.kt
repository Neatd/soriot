package com.soriot.config

import com.soriot.application.AuthService
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.stereotype.Component
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import java.time.Duration

@ConfigurationProperties(prefix = "soriot")
data class SoriotProperties(
    val gemini: Gemini = Gemini(),
    val openai: OpenAi = OpenAi(),
    val serpapiKey: String = "",
    val agent: Agent = Agent(),
    val limits: Limits = Limits(),
    val auth: Auth = Auth(),
) {
    data class Gemini(
        val apiKey: String = "",
        val model: String = "gemini-3.6-flash",
        /** Used when the primary model is rate-limited, overloaded or unavailable. Empty = no fallback. */
        val fallbackModel: String = "",
        /** Cheaper model for small talk and off-topic turns (see ModelRouter). Empty = always use `model`. */
        val lightModel: String = "",
        /** Optional generationConfig.thinkingConfig.thinkingLevel (e.g. "low", "high"). Empty = model default. */
        val thinkingLevel: String = "",
        val timeout: Duration = Duration.ofSeconds(60),
    )
    /** Secondary provider over the Chat Completions API, used when Gemini fails. Empty key or model = disabled. */
    data class OpenAi(
        val apiKey: String = "",
        val baseUrl: String = "https://api.openai.com/v1",
        val model: String = "",
        val timeout: Duration = Duration.ofSeconds(60),
    ) {
        val enabled get() = apiKey.isNotBlank() && model.isNotBlank()
    }
    data class Agent(val maxSteps: Int = 8)
    data class Limits(val aiCallsPerUserPerDay: Int = 30, val aiCallsTotalPerDay: Int = 500)
    data class Auth(val tokenTtl: Duration = Duration.ofDays(14))
}

@Configuration
@EnableScheduling
@EnableConfigurationProperties(SoriotProperties::class)
class WebConfig(private val authInterceptor: AuthInterceptor) : WebMvcConfigurer {
    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(authInterceptor)
            .addPathPatterns("/api/**")
            .excludePathPatterns("/api/auth/register", "/api/auth/login", "/api/health")
    }
}

/** Resolves `Authorization: Bearer <token>` to a user id and exposes it as the `userId` request attribute. */
@Component
class AuthInterceptor(private val auth: AuthService) : HandlerInterceptor {
    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        val header = request.getHeader("Authorization").orEmpty()
        val userId = header.removePrefix("Bearer ").takeIf { header.startsWith("Bearer ") }?.let(auth::authenticate)
        if (userId == null) {
            response.status = HttpStatus.UNAUTHORIZED.value()
            response.contentType = MediaType.APPLICATION_JSON_VALUE
            response.characterEncoding = "UTF-8"
            response.writer.write("""{"detail":"로그인이 필요합니다."}""")
            return false
        }
        request.setAttribute(USER_ID, userId)
        return true
    }

    companion object {
        const val USER_ID = "userId"
    }
}

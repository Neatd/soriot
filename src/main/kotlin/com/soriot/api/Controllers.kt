package com.soriot.api

import com.soriot.agent.WeatherProvider
import com.soriot.application.AuthService
import com.soriot.application.ClosetService
import com.soriot.application.ImageService
import com.soriot.application.NotFoundException
import com.soriot.application.ProfileService
import com.soriot.application.StylistService
import com.soriot.application.UsageLimiter
import com.soriot.config.AuthInterceptor.Companion.USER_ID
import com.soriot.config.SoriotProperties
import com.soriot.domain.Styling
import jakarta.validation.Valid
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestAttribute
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import com.soriot.agent.ProductSearch

/* Thin HTTP layer: validate input, resolve the user, delegate to application services. */

@RestController
@RequestMapping("/api")
class HealthController(private val props: SoriotProperties, private val shopping: ObjectProvider<ProductSearch>) {
    @GetMapping("/health")
    fun health() = mapOf(
        "status" to "ok", "version" to "1.2.0", "model" to props.gemini.model,
        "fallbackModel" to props.gemini.fallbackModel, "lightModel" to props.gemini.lightModel,
        "secondaryModel" to props.openai.model.takeIf { props.openai.enabled }.orEmpty(), "promptVersion" to com.soriot.agent.Prompts.VERSION,
        "llmEnabled" to (props.gemini.apiKey.isNotBlank() || props.openai.enabled), "shoppingEnabled" to (shopping.ifAvailable != null),
        "dailyAiLimitPerUser" to props.limits.aiCallsPerUserPerDay,
    )
}

@RestController
@RequestMapping("/api/auth")
class AuthController(private val auth: AuthService) {
    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    fun register(@Valid @RequestBody body: CredentialsRequest) = TokenResponse(auth.register(body.username, body.password))

    @PostMapping("/login")
    fun login(@Valid @RequestBody body: CredentialsRequest) = TokenResponse(auth.login(body.username, body.password))

    @PostMapping("/logout")
    fun logout(@RequestHeader("Authorization") header: String): Map<String, Boolean> {
        auth.logout(header.removePrefix("Bearer "))
        return mapOf("ok" to true)
    }
}

@RestController
@RequestMapping("/api/closet")
class ClosetController(private val closet: ClosetService) {
    @GetMapping
    fun list(@RequestAttribute(USER_ID) userId: String) = closet.list(userId).let { mapOf("items" to it, "totalCount" to it.size) }

    @PostMapping("/items")
    @ResponseStatus(HttpStatus.CREATED)
    fun create(@RequestAttribute(USER_ID) userId: String, @Valid @RequestBody body: GarmentRequest) = closet.create(userId, body.toInput())

    @PutMapping("/items/{id}")
    fun update(@RequestAttribute(USER_ID) userId: String, @PathVariable id: String, @Valid @RequestBody body: GarmentRequest) =
        closet.update(userId, id, body.toInput())

    @DeleteMapping("/items/{id}")
    fun delete(@RequestAttribute(USER_ID) userId: String, @PathVariable id: String): Map<String, Boolean> {
        closet.delete(userId, id)
        return mapOf("ok" to true)
    }

    @PostMapping("/demo")
    @ResponseStatus(HttpStatus.CREATED)
    fun demo(@RequestAttribute(USER_ID) userId: String) = mapOf("items" to closet.seedDemo(userId))

    /** "What should I buy next?" — no LLM, deterministic. */
    @GetMapping("/gaps")
    fun gaps(@RequestAttribute(USER_ID) userId: String) = Styling.closetGaps(closet.list(userId))

    @GetMapping("/items/{id}/pairings")
    fun pairings(@RequestAttribute(USER_ID) userId: String, @PathVariable id: String) =
        Styling.pairings(closet.list(userId), id) ?: throw NotFoundException("의류를 찾을 수 없습니다.")
}

@RestController
@RequestMapping("/api")
class RecommendController(
    private val closet: ClosetService,
    private val weather: WeatherProvider,
    private val profiles: ProfileService,
) {
    /** Rule-based outfits without the LLM (works without any API key), personalized by profile + feedback. */
    @PostMapping("/recommend")
    fun recommend(@RequestAttribute(USER_ID) userId: String, @Valid @RequestBody body: RecommendBody) =
        Styling.recommendOutfits(closet.list(userId), body.toRequest(), profiles.preferences(userId))

    @GetMapping("/weather")
    fun weather(@RequestParam(defaultValue = "서울") city: String, @RequestParam(defaultValue = "0") daysAhead: Int) =
        weather.forecast(city, daysAhead.coerceIn(0, 6))
}

@RestController
@RequestMapping("/api/images")
class ImageController(private val images: ImageService, private val stylist: StylistService) {
    @PostMapping(consumes = [MediaType.MULTIPART_FORM_DATA_VALUE])
    @ResponseStatus(HttpStatus.CREATED)
    fun upload(@RequestAttribute(USER_ID) userId: String, @RequestPart("file") file: MultipartFile) =
        mapOf("imageId" to images.upload(userId, file.bytes))

    @GetMapping("/{id}")
    fun get(@RequestAttribute(USER_ID) userId: String, @PathVariable id: String): ResponseEntity<ByteArray> {
        val data = images.load(userId, id) ?: throw NotFoundException("사진을 찾을 수 없습니다.")
        return ResponseEntity.ok().contentType(MediaType.IMAGE_JPEG).cacheControl(CacheControl.noStore()).body(data)
    }

    /** Photo → structured garment attributes (Gemini vision + JSON schema). The user confirms before saving. */
    @PostMapping("/{id}/autotag")
    fun autotag(@RequestAttribute(USER_ID) userId: String, @PathVariable id: String) = stylist.autotag(userId, id)
}

@RestController
@RequestMapping("/api")
class ChatController(private val stylist: StylistService, private val limiter: UsageLimiter) {
    @GetMapping("/conversations")
    fun conversations(@RequestAttribute(USER_ID) userId: String) = stylist.listConversations(userId)

    @PostMapping("/conversations")
    @ResponseStatus(HttpStatus.CREATED)
    fun create(@RequestAttribute(USER_ID) userId: String) = mapOf("id" to stylist.createConversation(userId))

    @GetMapping("/conversations/{id}/messages")
    fun history(@RequestAttribute(USER_ID) userId: String, @PathVariable id: String) = stylist.history(userId, id)

    @PostMapping("/chat")
    fun chat(@RequestAttribute(USER_ID) userId: String, @Valid @RequestBody body: ChatRequest) =
        stylist.chat(userId, body.conversationId, body.message)

    @GetMapping("/me/usage")
    fun usage(@RequestAttribute(USER_ID) userId: String) = limiter.status(userId)
}

@RestController
@RequestMapping("/api")
class ProfileController(private val profiles: ProfileService) {
    @GetMapping("/me/profile")
    fun profile(@RequestAttribute(USER_ID) userId: String) = profiles.profile(userId)

    @PutMapping("/me/profile")
    fun update(@RequestAttribute(USER_ID) userId: String, @Valid @RequestBody body: ProfileRequest) =
        profiles.update(userId, body.toProfile())

    /** Like (+1) / dislike (-1) on an outfit; feeds item affinity, the recommender and the agent prompt. */
    @PostMapping("/feedback")
    @ResponseStatus(HttpStatus.CREATED)
    fun feedback(@RequestAttribute(USER_ID) userId: String, @Valid @RequestBody body: FeedbackRequest): Map<String, Boolean> {
        if (body.rating == 0) throw com.soriot.application.InvalidInputException("rating은 1 또는 -1이어야 합니다.")
        profiles.addFeedback(userId, body.itemIds, body.rating)
        return mapOf("ok" to true)
    }
}

package com.soriot.api

import com.soriot.application.GarmentInput
import com.soriot.domain.UserProfile
import com.soriot.domain.Category
import com.soriot.domain.RecommendRequest
import com.soriot.domain.Season
import jakarta.validation.constraints.DecimalMax
import jakarta.validation.constraints.DecimalMin
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size

data class CredentialsRequest(
    @field:Pattern(regexp = "^[a-zA-Z0-9_-]{3,40}$", message = "아이디는 영문·숫자·_- 3~40자입니다.")
    val username: String,
    @field:Size(min = 10, max = 128, message = "비밀번호는 10자 이상입니다.")
    val password: String,
)

data class TokenResponse(val token: String)

data class GarmentRequest(
    @field:NotBlank(message = "옷 이름을 입력해 주세요.") @field:Size(max = 120) val title: String,
    val category: Category,
    @field:Size(max = 80) val subcategory: String = "",
    @field:Size(max = 80) val brand: String = "",
    @field:Size(max = 8) val colors: List<@Size(max = 40) String> = emptyList(),
    @field:Size(max = 40) val pattern: String = "",
    @field:Size(max = 4) val seasons: List<Season> = emptyList(),
    @field:Min(1) @field:Max(5) val formality: Int? = null,
    @field:Size(max = 20) val tags: List<@Size(max = 30) String> = emptyList(),
    @field:Size(max = 2000) val description: String = "",
    val imageId: String? = null,
) {
    fun toInput() = GarmentInput(title, category, subcategory, brand, colors, pattern, seasons, formality, tags, description, imageId)
}

data class RecommendBody(
    val season: Season? = null,
    @field:DecimalMin("-30") @field:DecimalMax("45") val temperature: Double? = null,
    @field:Size(max = 10) val occasionTags: List<String> = emptyList(),
    @field:Min(1) @field:Max(5) val targetFormality: Int? = null,
    val anchorId: String? = null,
    @field:Min(1) @field:Max(5) val count: Int = 3,
) {
    fun toRequest() = RecommendRequest(season, temperature, occasionTags, targetFormality, anchorId, count)
}

data class ChatRequest(
    @field:NotBlank @field:Size(max = 2000, message = "메시지는 2000자 이하로 입력해 주세요.") val message: String,
    @field:NotBlank val conversationId: String,
)

data class ProfileRequest(
    @field:Pattern(regexp = "^(|여성|남성)$", message = "성별은 '여성', '남성' 또는 빈 값입니다.") val gender: String = "",
    @field:Size(max = 10) val styleKeywords: List<@Size(max = 20) String> = emptyList(),
    @field:Size(max = 10) val avoidColors: List<@Size(max = 20) String> = emptyList(),
    @field:Size(max = 200) val notes: String = "",
) {
    fun toProfile() = UserProfile(gender, styleKeywords, avoidColors, notes)
}

data class FeedbackRequest(
    @field:Size(min = 1, max = 6) val itemIds: List<String>,
    @field:Min(-1) @field:Max(1) val rating: Int,
)

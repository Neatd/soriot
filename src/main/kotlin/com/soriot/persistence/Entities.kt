package com.soriot.persistence

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.soriot.domain.Category
import com.soriot.domain.Garment
import com.soriot.domain.Season
import jakarta.persistence.AttributeConverter
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Converter
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.time.LocalDate

/** Small JSON arrays (colors, tags, seasons) stored in one column: portable across H2 and PostgreSQL. */
@Converter
class StringListConverter : AttributeConverter<List<String>, String> {
    private val mapper = jacksonObjectMapper()
    override fun convertToDatabaseColumn(attribute: List<String>?): String = mapper.writeValueAsString(attribute ?: emptyList<String>())
    override fun convertToEntityAttribute(dbData: String?): List<String> =
        if (dbData.isNullOrBlank()) emptyList() else mapper.readValue(dbData)
}

@Entity
@Table(name = "users")
class UserEntity(
    @Id val id: String,
    @Column(nullable = false, unique = true) val username: String,
    @Column(nullable = false) val passwordHash: String,
    @Column(nullable = false) val createdAt: Instant = Instant.now(),
)

@Entity
@Table(name = "auth_tokens")
class AuthTokenEntity(
    @Id val tokenHash: String,
    @Column(nullable = false) val userId: String,
    @Column(nullable = false) val expiresAt: Instant,
)

@Entity
@Table(name = "images")
class ImageEntity(
    @Id val id: String,
    @Column(nullable = false) val userId: String,
    @Column(nullable = false) val contentType: String,
    @Column(nullable = false) val data: ByteArray,
    @Column(nullable = false) val createdAt: Instant = Instant.now(),
)

@Entity
@Table(name = "garments")
class GarmentEntity(
    @Id val id: String,
    @Column(nullable = false) val userId: String,
    var title: String,
    @Enumerated(EnumType.STRING) var category: Category,
    var subcategory: String = "",
    var brand: String = "",
    @Convert(converter = StringListConverter::class) var colors: List<String> = emptyList(),
    var pattern: String = "",
    @Convert(converter = StringListConverter::class) var seasons: List<String> = emptyList(),
    var formality: Int? = null,
    @Convert(converter = StringListConverter::class) var tags: List<String> = emptyList(),
    var description: String = "",
    var imageId: String? = null,
    @Column(nullable = false) val createdAt: Instant = Instant.now(),
) {
    fun toDomain() = Garment(
        id = id, title = title, category = category, subcategory = subcategory, brand = brand, colors = colors,
        pattern = pattern, seasons = seasons.mapNotNull { s -> Season.entries.firstOrNull { it.name == s } },
        formality = formality, tags = tags, description = description, imageId = imageId,
    )
}

@Entity
@Table(name = "conversations")
class ConversationEntity(
    @Id val id: String,
    @Column(nullable = false) val userId: String,
    @Column(nullable = false) var title: String,
    @Column(nullable = false) val createdAt: Instant = Instant.now(),
)

@Entity
@Table(name = "messages")
class MessageEntity(
    @Column(nullable = false) val conversationId: String,
    @Column(nullable = false) val role: String,
    @Column(nullable = false) val body: String,
    @Column(nullable = false) val createdAt: Instant = Instant.now(),
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long? = null,
)

@Entity
@Table(name = "ai_usage")
class AiUsageEntity(
    @Id val id: String,
    @Column(nullable = false) val userId: String,
    @Column(nullable = false) val usageDate: LocalDate,
    @Column(nullable = false) var calls: Int = 0,
)

@Entity
@Table(name = "user_profiles")
class UserProfileEntity(
    @Id val userId: String,
    var gender: String = "",
    @Convert(converter = StringListConverter::class) var styleKeywords: List<String> = emptyList(),
    @Convert(converter = StringListConverter::class) var avoidColors: List<String> = emptyList(),
    var notes: String = "",
    @Column(nullable = false) var updatedAt: Instant = Instant.now(),
)

@Entity
@Table(name = "outfit_feedback")
class OutfitFeedbackEntity(
    @Column(nullable = false) val userId: String,
    @Convert(converter = StringListConverter::class) @Column(nullable = false) val itemIds: List<String>,
    @Column(nullable = false) val rating: Int,
    @Column(nullable = false) val createdAt: Instant = Instant.now(),
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) val id: Long? = null,
)

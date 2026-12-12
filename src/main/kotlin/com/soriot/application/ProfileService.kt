package com.soriot.application

import com.soriot.domain.OutfitFeedback
import com.soriot.domain.Preferences
import com.soriot.domain.UserProfile
import com.soriot.persistence.GarmentRepository
import com.soriot.persistence.OutfitFeedbackEntity
import com.soriot.persistence.OutfitFeedbackRepository
import com.soriot.persistence.UserProfileEntity
import com.soriot.persistence.UserProfileRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/** Profile + like/dislike feedback → [Preferences] used by the recommender and the agent prompt. */
@Service
class ProfileService(
    private val profiles: UserProfileRepository,
    private val feedback: OutfitFeedbackRepository,
    private val garments: GarmentRepository,
) {
    @Transactional(readOnly = true)
    fun profile(userId: String): UserProfile = profiles.findById(userId).map {
        UserProfile(it.gender, it.styleKeywords, it.avoidColors, it.notes)
    }.orElse(UserProfile())

    @Transactional
    fun update(userId: String, profile: UserProfile): UserProfile {
        val entity = profiles.findById(userId).orElseGet { UserProfileEntity(userId) }
        entity.gender = profile.gender.trim()
        entity.styleKeywords = profile.styleKeywords.map(String::trim).filter(String::isNotEmpty).distinct()
        entity.avoidColors = profile.avoidColors.map(String::trim).filter(String::isNotEmpty).distinct()
        entity.notes = profile.notes.trim()
        entity.updatedAt = Instant.now()
        profiles.save(entity)
        return profile(userId)
    }

    @Transactional
    fun addFeedback(userId: String, itemIds: List<String>, rating: Int) {
        if (rating != 1 && rating != -1) throw InvalidInputException("rating은 1 또는 -1이어야 합니다.")
        val ids = itemIds.distinct()
        // Feedback may only reference the user's own garments.
        if (ids.isEmpty() || ids.any { garments.findByIdAndUserId(it, userId) == null }) {
            throw NotFoundException("옷장에서 찾을 수 없는 옷이 포함되어 있습니다.")
        }
        feedback.save(OutfitFeedbackEntity(userId, ids, rating))
    }

    @Transactional(readOnly = true)
    fun preferences(userId: String): Preferences = Preferences.from(
        profile(userId),
        feedback.findTop50ByUserIdOrderByIdDesc(userId).asReversed().map { OutfitFeedback(it.itemIds, it.rating) },
    )
}

package com.soriot.persistence

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant
import java.time.LocalDate

interface UserRepository : JpaRepository<UserEntity, String> {
    fun findByUsername(username: String): UserEntity?
    fun existsByUsername(username: String): Boolean
}

interface AuthTokenRepository : JpaRepository<AuthTokenEntity, String> {
    @Modifying
    @Query("delete from AuthTokenEntity t where t.expiresAt < :now")
    fun deleteExpired(now: Instant): Int
}

interface ImageRepository : JpaRepository<ImageEntity, String> {
    fun findByIdAndUserId(id: String, userId: String): ImageEntity?
    fun existsByIdAndUserId(id: String, userId: String): Boolean
}

interface GarmentRepository : JpaRepository<GarmentEntity, String> {
    fun findByUserIdOrderByCreatedAtDesc(userId: String): List<GarmentEntity>
    fun findByIdAndUserId(id: String, userId: String): GarmentEntity?
    fun countByUserId(userId: String): Long
}

interface ConversationRepository : JpaRepository<ConversationEntity, String> {
    fun findByUserIdOrderByCreatedAtDesc(userId: String): List<ConversationEntity>
    fun findByIdAndUserId(id: String, userId: String): ConversationEntity?
}

interface MessageRepository : JpaRepository<MessageEntity, Long> {
    fun findByConversationIdOrderByIdAsc(conversationId: String): List<MessageEntity>
}

interface AiUsageRepository : JpaRepository<AiUsageEntity, String> {
    @Query("select coalesce(sum(u.calls), 0) from AiUsageEntity u where u.usageDate = :date")
    fun totalCalls(date: LocalDate): Long
}

interface UserProfileRepository : JpaRepository<UserProfileEntity, String>

interface OutfitFeedbackRepository : JpaRepository<OutfitFeedbackEntity, Long> {
    fun findTop50ByUserIdOrderByIdDesc(userId: String): List<OutfitFeedbackEntity>
}

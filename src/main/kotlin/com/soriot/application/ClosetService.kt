package com.soriot.application

import com.soriot.domain.Category
import com.soriot.domain.DemoCloset
import com.soriot.domain.Garment
import com.soriot.domain.Season
import com.soriot.persistence.GarmentEntity
import com.soriot.persistence.GarmentRepository
import com.soriot.persistence.ImageRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Validated input for creating/updating a garment (the HTTP DTO maps onto this). */
data class GarmentInput(
    val title: String,
    val category: Category,
    val subcategory: String = "",
    val brand: String = "",
    val colors: List<String> = emptyList(),
    val pattern: String = "",
    val seasons: List<Season> = emptyList(),
    val formality: Int? = null,
    val tags: List<String> = emptyList(),
    val description: String = "",
    val imageId: String? = null,
)

@Service
class ClosetService(private val garments: GarmentRepository, private val images: ImageRepository) {

    @Transactional(readOnly = true)
    fun list(userId: String): List<Garment> = garments.findByUserIdOrderByCreatedAtDesc(userId).map { it.toDomain() }

    @Transactional
    fun create(userId: String, input: GarmentInput): Garment {
        checkImage(userId, input.imageId)
        val entity = GarmentEntity(UUID.randomUUID().toString(), userId, input.title.trim(), input.category)
        entity.assign(input)
        return garments.save(entity).toDomain()
    }

    @Transactional
    fun update(userId: String, id: String, input: GarmentInput): Garment {
        checkImage(userId, input.imageId)
        val entity = garments.findByIdAndUserId(id, userId) ?: throw NotFoundException("의류를 찾을 수 없습니다.")
        entity.assign(input)
        return entity.toDomain()
    }

    @Transactional
    fun delete(userId: String, id: String) {
        val entity = garments.findByIdAndUserId(id, userId) ?: throw NotFoundException("의류를 찾을 수 없습니다.")
        garments.delete(entity)
    }

    @Transactional
    fun seedDemo(userId: String): List<Garment> {
        if (garments.countByUserId(userId) > 0) throw ConflictException("옷장이 비어 있을 때만 데모 옷장을 불러올 수 있습니다.")
        return DemoCloset.items.asReversed().map { g ->
            create(userId, GarmentInput(g.title, g.category, g.subcategory, g.brand, g.colors, g.pattern, g.seasons,
                g.formality, g.tags, g.description))
        }.asReversed()
    }

    private fun checkImage(userId: String, imageId: String?) {
        // An image id must belong to the same user: prevents attaching someone else's photo.
        if (imageId != null && !images.existsByIdAndUserId(imageId, userId)) throw NotFoundException("사진을 찾을 수 없습니다.")
    }

    private fun GarmentEntity.assign(input: GarmentInput) {
        title = input.title.trim()
        category = input.category
        subcategory = input.subcategory.trim()
        brand = input.brand.trim()
        colors = input.colors.map(String::trim).filter(String::isNotEmpty).distinct()
        pattern = input.pattern.trim()
        seasons = input.seasons.distinct().map { it.name }
        formality = input.formality
        tags = input.tags.map(String::trim).filter(String::isNotEmpty).distinct()
        description = input.description.trim()
        imageId = input.imageId
    }
}

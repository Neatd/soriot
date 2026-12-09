package com.soriot.application

import com.soriot.persistence.ImageEntity
import com.soriot.persistence.ImageRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import javax.imageio.ImageIO

/**
 * Accepts an uploaded photo, verifies it really is an image, and re-encodes it as a ≤1280px JPEG.
 * Re-encoding also strips metadata (EXIF location etc.) and keeps vision API payloads small.
 */
@Service
class ImageService(private val images: ImageRepository) {

    @Transactional
    fun upload(userId: String, bytes: ByteArray): String {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) throw InvalidInputException("5MB 이하의 이미지 파일을 선택해 주세요.")
        val source = runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull()
            ?: throw InvalidInputException("이미지 파일(JPG·PNG)을 선택해 주세요.")
        if (source.width.toLong() * source.height > MAX_PIXELS) throw InvalidInputException("이미지 해상도가 너무 큽니다.")
        val id = UUID.randomUUID().toString()
        images.save(ImageEntity(id, userId, "image/jpeg", toJpeg(source)))
        return id
    }

    @Transactional(readOnly = true)
    fun load(userId: String, imageId: String): ByteArray? = images.findByIdAndUserId(imageId, userId)?.data

    private fun toJpeg(source: BufferedImage): ByteArray {
        val scale = minOf(1.0, MAX_SIDE.toDouble() / maxOf(source.width, source.height))
        val w = maxOf(1, (source.width * scale).toInt())
        val h = maxOf(1, (source.height * scale).toInt())
        val target = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        target.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            color = java.awt.Color.WHITE // transparent PNG backgrounds become white, not black
            fillRect(0, 0, w, h)
            drawImage(source, 0, 0, w, h, null)
            dispose()
        }
        return ByteArrayOutputStream().also { ImageIO.write(target, "jpg", it) }.toByteArray()
    }

    companion object {
        const val MAX_BYTES = 5_000_000
        const val MAX_PIXELS = 25_000_000L
        const val MAX_SIDE = 1280
    }
}

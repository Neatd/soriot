package com.soriot.application

import com.soriot.config.SoriotProperties
import com.soriot.persistence.AuthTokenEntity
import com.soriot.persistence.AuthTokenRepository
import com.soriot.persistence.UserEntity
import com.soriot.persistence.UserRepository
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * Username/password auth with opaque bearer tokens.
 * Passwords: BCrypt. Tokens: 256-bit random, only the SHA-256 hash is stored (a DB leak does not leak sessions).
 */
@Service
class AuthService(
    private val users: UserRepository,
    private val tokens: AuthTokenRepository,
    private val props: SoriotProperties,
) {
    private val encoder = BCryptPasswordEncoder()
    private val random = SecureRandom()

    @Transactional
    fun register(username: String, password: String): String {
        if (users.existsByUsername(username)) throw ConflictException("사용할 수 없는 사용자 이름입니다.")
        val user = users.save(UserEntity(UUID.randomUUID().toString(), username, encoder.encode(password)))
        return issueToken(user.id)
    }

    @Transactional
    fun login(username: String, password: String): String {
        val user = users.findByUsername(username)
        // Always run a BCrypt comparison so response time does not reveal whether the user exists.
        val ok = encoder.matches(password, user?.passwordHash ?: DUMMY_HASH)
        if (user == null || !ok) throw UnauthorizedException("아이디 또는 비밀번호가 올바르지 않습니다.")
        return issueToken(user.id)
    }

    @Transactional(readOnly = true)
    fun authenticate(token: String): String? =
        tokens.findById(hash(token)).orElse(null)?.takeIf { it.expiresAt.isAfter(Instant.now()) }?.userId

    @Transactional
    fun logout(token: String) = tokens.deleteById(hash(token))

    @Scheduled(fixedDelayString = "PT1H")
    @Transactional
    fun purgeExpiredTokens() {
        tokens.deleteExpired(Instant.now())
    }

    private fun issueToken(userId: String): String {
        val bytes = ByteArray(32).also(random::nextBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        tokens.save(AuthTokenEntity(hash(token), userId, Instant.now().plus(props.auth.tokenTtl)))
        return token
    }

    private fun hash(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object {
        private val DUMMY_HASH = BCryptPasswordEncoder().encode("timing-equalizer")
    }
}

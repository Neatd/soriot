package com.soriot.application

import com.soriot.config.SoriotProperties
import com.soriot.persistence.AiUsageEntity
import com.soriot.persistence.AiUsageRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.time.ZoneId

/**
 * Caps LLM spend on the public demo: N AI calls per user per day, plus a global daily ceiling.
 * Stored in the database so the limits survive restarts and redeploys.
 */
@Service
class UsageLimiter(private val usage: AiUsageRepository, private val props: SoriotProperties) {
    data class Status(val used: Int, val limit: Int, val remaining: Int)

    private fun today(): LocalDate = LocalDate.now(ZoneId.of("Asia/Seoul"))
    private fun key(userId: String, date: LocalDate) = "$userId:$date"

    @Transactional
    fun consume(userId: String) {
        val date = today()
        if (usage.totalCalls(date) >= props.limits.aiCallsTotalPerDay) {
            throw UsageLimitExceededException("오늘 데모 전체 AI 사용량이 소진되었습니다. 내일 다시 시도해 주세요.")
        }
        val row = usage.findById(key(userId, date)).orElseGet { AiUsageEntity(key(userId, date), userId, date, 0) }
        if (row.calls >= props.limits.aiCallsPerUserPerDay) {
            throw UsageLimitExceededException("오늘 AI 사용 한도(${props.limits.aiCallsPerUserPerDay}회)를 모두 사용했습니다. 내일 다시 시도해 주세요.")
        }
        row.calls += 1
        usage.save(row)
    }

    @Transactional(readOnly = true)
    fun status(userId: String): Status {
        val used = usage.findById(key(userId, today())).map { it.calls }.orElse(0)
        val limit = props.limits.aiCallsPerUserPerDay
        return Status(used, limit, maxOf(0, limit - used))
    }
}

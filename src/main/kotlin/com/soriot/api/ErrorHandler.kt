package com.soriot.api

import com.soriot.agent.LocationNotFoundException
import com.soriot.agent.ProviderUnavailableException
import com.soriot.application.ConflictException
import com.soriot.application.InvalidInputException
import com.soriot.application.NotFoundException
import com.soriot.application.UnauthorizedException
import com.soriot.application.UsageLimitExceededException
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.method.annotation.HandlerMethodValidationException
import org.springframework.web.multipart.MaxUploadSizeExceededException

/** One place that turns failures into `{"detail": "..."}` responses with the right status code. */
@RestControllerAdvice
class ErrorHandler {
    private val log = LoggerFactory.getLogger(javaClass)

    private fun error(status: HttpStatus, detail: String?) =
        ResponseEntity.status(status).body(mapOf("detail" to (detail ?: status.reasonPhrase)))

    @ExceptionHandler(NotFoundException::class, LocationNotFoundException::class)
    fun notFound(e: RuntimeException) = error(HttpStatus.NOT_FOUND, e.message)

    @ExceptionHandler(ConflictException::class)
    fun conflict(e: ConflictException) = error(HttpStatus.CONFLICT, e.message)

    @ExceptionHandler(UnauthorizedException::class)
    fun unauthorized(e: UnauthorizedException) = error(HttpStatus.UNAUTHORIZED, e.message)

    @ExceptionHandler(InvalidInputException::class)
    fun invalid(e: InvalidInputException) = error(HttpStatus.UNPROCESSABLE_ENTITY, e.message)

    @ExceptionHandler(UsageLimitExceededException::class)
    fun limited(e: UsageLimitExceededException) = error(HttpStatus.TOO_MANY_REQUESTS, e.message)

    @ExceptionHandler(ProviderUnavailableException::class)
    fun provider(e: ProviderUnavailableException): ResponseEntity<Map<String, String>> {
        log.warn("provider_unavailable message={} cause={}", e.message, e.cause?.javaClass?.simpleName)
        return error(HttpStatus.SERVICE_UNAVAILABLE, e.message)
    }

    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun validation(e: MethodArgumentNotValidException) = error(HttpStatus.UNPROCESSABLE_ENTITY,
        e.bindingResult.fieldErrors.joinToString("\n") { "${it.field}: ${it.defaultMessage}" })

    @ExceptionHandler(HandlerMethodValidationException::class)
    fun methodValidation(e: HandlerMethodValidationException) = error(HttpStatus.UNPROCESSABLE_ENTITY, "입력값을 확인해 주세요.")

    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun unreadable(e: HttpMessageNotReadableException) = error(HttpStatus.UNPROCESSABLE_ENTITY, "요청 형식이 올바르지 않습니다.")

    @ExceptionHandler(MaxUploadSizeExceededException::class)
    fun tooLarge(e: MaxUploadSizeExceededException) = error(HttpStatus.UNPROCESSABLE_ENTITY, "5MB 이하의 이미지 파일을 선택해 주세요.")
}

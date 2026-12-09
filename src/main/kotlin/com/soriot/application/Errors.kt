package com.soriot.application

/** Application-level failures, mapped to HTTP status codes in one place (api/ErrorHandler). */
class NotFoundException(message: String) : RuntimeException(message)
class ConflictException(message: String) : RuntimeException(message)
class UnauthorizedException(message: String) : RuntimeException(message)
class InvalidInputException(message: String) : RuntimeException(message)
class UsageLimitExceededException(message: String) : RuntimeException(message)

package com.soriot

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class SoriotApplication

fun main(args: Array<String>) {
    runApplication<SoriotApplication>(*args)
}

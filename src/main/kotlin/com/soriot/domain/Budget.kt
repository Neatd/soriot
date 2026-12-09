package com.soriot.domain

/**
 * Extracts an explicit price ceiling from the user's own words ("5만원 이하", "49,000원 미만").
 * The agent's product search is clamped to this value in code, whatever the model asks for.
 * Ranges like "5만원대" are intentionally *not* treated as a ceiling.
 */
object Budget {
    private val PATTERN = Regex("""(\d[\d,]*(?:\.\d+)?)\s*(만\s*원?|천\s*원?|원)\s*(이하|이내|까지|미만|안쪽|아래|밑)""")

    fun explicitCeiling(text: String): Int? {
        val match = PATTERN.find(text) ?: return null
        val (number, unit, bound) = match.destructured
        val value = number.replace(",", "").toDoubleOrNull() ?: return null
        val won = when {
            unit.startsWith("만") -> value * 10_000
            unit.startsWith("천") -> value * 1_000
            else -> value
        }.toInt()
        return if (bound == "미만") won - 1 else won
    }
}

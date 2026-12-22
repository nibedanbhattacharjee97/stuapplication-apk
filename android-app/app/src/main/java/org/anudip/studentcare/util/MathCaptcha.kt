package org.anudip.studentcare.util

import kotlin.random.Random

/**
 * Randomized arithmetic challenge (addition, subtraction, multiplication,
 * or exact integer division) used to verify student submissions.
 */
data class MathCaptcha(
    val expression: String,
    val expectedAnswer: Int
) {
    fun matches(rawInput: String): Boolean {
        val parsed = rawInput.trim().toIntOrNull() ?: return false
        return parsed == expectedAnswer
    }

    companion object {
        private enum class Operation { ADD, SUBTRACT, MULTIPLY, DIVIDE }

        fun generate(random: Random = Random.Default): MathCaptcha {
            val ops = Operation.entries
            return when (ops[random.nextInt(ops.size)]) {
                Operation.ADD -> {
                    val a = random.nextInt(10, 36)
                    val b = random.nextInt(5, 26)
                    MathCaptcha(expression = "($a + $b) = ?", expectedAnswer = a + b)
                }
                Operation.SUBTRACT -> {
                    val a = random.nextInt(15, 46)
                    val b = random.nextInt(3, a)
                    MathCaptcha(expression = "($a - $b) = ?", expectedAnswer = a - b)
                }
                Operation.MULTIPLY -> {
                    val a = random.nextInt(2, 13)
                    val b = random.nextInt(2, 10)
                    MathCaptcha(expression = "$a * $b = ?", expectedAnswer = a * b)
                }
                Operation.DIVIDE -> {
                    val divisor = random.nextInt(2, 10)
                    val quotient = random.nextInt(2, 13)
                    val dividend = divisor * quotient
                    MathCaptcha(expression = "$dividend / $divisor = ?", expectedAnswer = quotient)
                }
            }
        }
    }
}

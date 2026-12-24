package org.anudip.studentcare

import org.anudip.studentcare.data.local.FaqCatalog
import org.anudip.studentcare.data.repository.StudentCareRepository
import org.anudip.studentcare.util.MathCaptcha
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ValidationTest {

    @Test
    fun catalogHasAll41OfficialQuestions() {
        assertEquals(41, FaqCatalog.defaultFaqs.size)
        assertEquals(11, FaqCatalog.supportedLanguages.size)
    }

    @Test
    fun pinPrefixMapsExpectedStates() {
        assertEquals("Tamil Nadu", FaqCatalog.inferStateFromPinPrefix("600001"))
        assertEquals("West Bengal", FaqCatalog.inferStateFromPinPrefix("700001"))
        assertEquals("Delhi", FaqCatalog.inferStateFromPinPrefix("110001"))
        assertNull(FaqCatalog.inferStateFromPinPrefix("1"))
    }

    @Test
    fun mathCaptchaGeneratesValidArithmeticChallenges() {
        val rng = Random(42)
        val seenOps = mutableSetOf<Char>()
        repeat(60) {
            val challenge = MathCaptcha.generate(rng)
            val rawExpr = challenge.expression.removeSuffix(" = ?").removePrefix("(").replace(")", "")
            val parts = rawExpr.split(" ")
            assertEquals(3, parts.size)
            val left = parts[0].toInt()
            val op = parts[1].single()
            val right = parts[2].toInt()
            seenOps.add(op)

            val expected = when (op) {
                '+' -> left + right
                '-' -> left - right
                '*' -> left * right
                '/' -> {
                    assertEquals(0, left % right)
                    left / right
                }
                else -> error("Unexpected operator $op")
            }
            assertEquals(expected, challenge.expectedAnswer)
            assertTrue(challenge.matches(" $expected "))
            assertFalse(challenge.matches("${expected + 1}"))
            assertFalse(challenge.matches(""))
        }
        assertEquals(setOf('+', '-', '*', '/'), seenOps)
    }

    @Test
    fun spreadsheetSanitizerNeutralizesFormulaPrefixes() {
        assertEquals("'=HYPERLINK(\"http://evil\")", StudentCareRepository.sanitizeForSpreadsheet("=HYPERLINK(\"http://evil\")"))
        assertEquals("'+1+1", StudentCareRepository.sanitizeForSpreadsheet("+1+1"))
        assertEquals("'-cmd", StudentCareRepository.sanitizeForSpreadsheet("-cmd"))
        assertEquals("'@SUM(A1:A2)", StudentCareRepository.sanitizeForSpreadsheet("@SUM(A1:A2)"))
        assertEquals("Priya Sharma", StudentCareRepository.sanitizeForSpreadsheet("  Priya Sharma\u0000  "))
    }
}

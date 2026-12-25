package app.axiko

import app.axiko.agent.forLiteRt
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class LocalLlmTextTest {
    @Test fun validTextPassesThroughUnchanged() {
        for (text in listOf("", "Обычный текст\n", "🙂👩🏽‍💻🇧🇷 𐐷", "\uD800\uDC00\uDBFF\uDFFF", "\\ud83d")) {
            assertSame(text, text.forLiteRt())
        }
    }

    @Test fun repairsBothEndsOfAnEmojiClippedByAModule() {
        val prefix = "а".repeat(198)
        val source = prefix + "🙂!"
        val clipped = source.take(199) + "…"
        assertEquals(prefix + "\uFFFD…", clipped.forLiteRt())
        assertEquals("\uFFFD!", source.drop(199).forLiteRt())
        assertEquals('\uD83D', clipped[198])
        assertEquals(prefix + "🙂!", source)
    }

    @Test fun replacesOnlyUnpairedUnitsEvenNextToValidPairs() {
        val bad = "\uDC00\uD800🙂\uDFFF\uDC00a\uD800\uD800"
        val fixed = bad.forLiteRt()
        assertEquals("\uFFFD\uFFFD🙂\uFFFD\uFFFDa\uFFFD\uFFFD", fixed)
        assertSame(fixed, fixed.forLiteRt())
    }

    @Test fun repairsEscapesAfterDecodingNestedArguments() {
        val args = JSONObject("""{"city":"\ud800 Berlin \ud83c\udde9\ud83c\uddea"}""")
        assertEquals("\uFFFD Berlin 🇩🇪", args.getString("city").forLiteRt())
    }
}

package app.axiko

import app.axiko.core.ScreenMerge
import app.axiko.core.ThreeWayMerge
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenMergeTest {
    @Test fun appliesDisjointEditsToOriginalWhileKeepingLocalCustomization() {
        val local = """
            <main class="my-layout">
              <div class="my-widget">Custom widget</div>
              <!-- actions -->
              <!-- handlers -->
            </main>
        """.trimIndent()
        val withButton = "<button>Check for updates</button>"
        val withHandler = "<script>wireUpdateCheck()</script>"
        val candidate = ScreenMerge.candidate(local, proposal(
            "<!-- handlers -->" to withHandler,
            "<!-- actions -->" to withButton,
        ))
        assertEquals(local.replace("<!-- actions -->", withButton).replace("<!-- handlers -->", withHandler), candidate.text)
        assertTrue(candidate.diff.contains("+  $withButton"))
        assertTrue(candidate.diff.contains("+  $withHandler"))
    }

    @Test fun lineEndingNormalizationPreservesTheLocalFile() {
        val local = "<main>\r\n  <div>My layout</div>\r\n  old action\r\n  old handler\r\n</main>\r\n"
        val result = ScreenMerge.candidate(local, proposal("old action\n  old handler" to "new action\n  new handler"))
        assertEquals("<main>\r\n  <div>My layout</div>\r\n  new action\r\n  new handler\r\n</main>\r\n", result.text)
    }

    @Test fun rejectsAmbiguousMissingAndOverlappingAnchors() {
        assertThrows(IllegalArgumentException::class.java) {
            ScreenMerge.candidate("a\nb\na\r\nb", proposal("a\nb" to "replacement"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScreenMerge.candidate("one", proposal("one" to "two", "two" to "three"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ScreenMerge.candidate("alpha beta gamma", proposal("alpha beta" to "one", "beta gamma" to "two"))
        }
    }

    @Test fun rejectsInvalidAndExcessiveModelResponses() {
        val cases = listOf(
            "{}",
            """{"edits":[]}""",
            """{"edits":[{"find":"old","replace":true}]}""",
            """{"edits":[{"find":"old","replace":"new","path":"other"}]}""",
            proposal("old" to "new") + "extra content",
            proposal("old" to "x".repeat(16_001)),
            proposal("old" to "old"),
        )
        cases.forEach { response ->
            assertThrows(IllegalArgumentException::class.java) {
                ScreenMerge.candidate("old", response)
            }
        }
    }

    @Test fun dropsEditsThatChangeNothingAndStripsCopiedDiffMarks() {
        val local = "a {\n  gap: 12px;\n}\nb {\n  color: red;\n}\n"
        val response = JSONObject().put("edits", JSONArray()
            .put(JSONObject().put("find", "b {").put("replace", "b {"))
            .put(JSONObject().put("find", "-  gap: 12px;").put("replace", "+  gap: var(--space-6);"))).toString()
        assertEquals(local.replace("12px", "var(--space-6)"), ScreenMerge.candidate(local, response).text)
    }

    @Test fun threeWayMergeKeepsTheOwnersChangesAndTheFactorysChanges() {
        val base = "<title>Settings</title>\n.row {\n  gap: 8px;\n  padding: 4px;\n}\n.footer {}\n"
        val local = "<title>My settings</title>\n.row {\n  gap: 8px;\n  padding: 4px;\n}\n.footer {}\n.mine {}\n"
        val factory = "<title>Settings</title>\n.row {\n  gap: var(--space-4);\n  padding: 4px;\n}\n.footer { margin: 0; }\n"
        val merge = ThreeWayMerge.merge(base, local, factory)
        assertTrue(merge.conflicts.isEmpty())
        assertEquals(
            "<title>My settings</title>\n.row {\n  gap: var(--space-4);\n  padding: 4px;\n}\n.footer { margin: 0; }\n.mine {}\n",
            merge.text { _, _ -> error("no conflicts") },
        )
    }

    @Test fun threeWayMergeHandsOnlyStretchesBothChangedToTheModel() {
        val base = "a\nb\nc\nd\ne"
        val merge = ThreeWayMerge.merge(base, "a\nB-local\nc\nd\ne", "a\nB-factory\nc\nd\nE")
        assertEquals(listOf(ThreeWayMerge.Conflict("b", "B-local", "B-factory")), merge.conflicts)
        assertEquals("a\nB-both\nc\nd\nE", merge.text { _, _ -> "B-both" })
        assertEquals("a\nc\nd\nE", merge.text { _, _ -> "" })
        // The same change on both sides is no conflict.
        assertTrue(ThreeWayMerge.merge(base, "a\nX\nc\nd\ne", "a\nX\nc\nd\ne").conflicts.isEmpty())
        // Insertions at one place clash; changes that only meet at an edge do not.
        assertEquals(1, ThreeWayMerge.merge(base, "a\nlocal\nb\nc\nd\ne", "a\nfactory\nb\nc\nd\ne").conflicts.size)
        assertEquals("a\nB\nC\nd\ne", ThreeWayMerge.merge(base, "a\nB\nc\nd\ne", "a\nb\nC\nd\ne").text { _, _ -> "" })
    }

    @Test fun conflictResolutionsMustMatchTheConflicts() {
        assertEquals(listOf("one", "two\nlines"), ScreenMerge.resolutions("""{"resolved":["one","two\r\nlines"]}""", 2))
        listOf("{}", """{"resolved":["one"]}""", """{"resolved":["one",2]}""", """{"resolved":["a","b"],"x":1}""").forEach {
            assertThrows(IllegalArgumentException::class.java) { ScreenMerge.resolutions(it, 2) }
        }
    }

    @Test fun rejectsReplacementOfTheEntireScreen() {
        assertThrows(IllegalArgumentException::class.java) {
            ScreenMerge.candidate("\n<main>Owner layout</main>\n", proposal("<main>Owner layout</main>" to "<main>Replacement</main>"))
        }
    }

    @Test fun rejectsInvalidUnicodeIntroducedByTheModel() {
        assertThrows(IllegalArgumentException::class.java) {
            ScreenMerge.candidate("<main>old</main>", """{"edits":[{"find":"old","replace":"\uD800"}]}""")
        }
    }

    @Test fun rejectsEditsThatWouldTouchAStoredSecret() {
        assertThrows(IllegalArgumentException::class.java) {
            ScreenMerge.candidate("secret-value", proposal("secret-value" to "new")) { "secret-value" !in it }
        }
    }

    @Test fun showsBothChangedFragmentsWhenWholeFileDiffExceedsItsBudget() {
        val middle = List(2_100) { "unchanged line $it" }.joinToString("\n")
        val local = "start marker\n$middle\nend marker"
        val result = ScreenMerge.candidate(local, proposal("start marker" to "start action", "end marker" to "end handler"))
        assertEquals("start action\n$middle\nend handler", result.text)
        assertTrue(result.diff.contains("@@ -1,1 +1,1 @@\n-start marker\n+start action"))
        assertTrue(result.diff.contains("@@ -2102,1 +2102,1 @@\n-end marker\n+end handler"))
    }

    @Test fun dictionaryGetsTheMissingFactoryWordsAndKeepsLocalTranslations() {
        val local = "{\r\n  \"Привет\": \"Hi there\",\r\n  \"Свой\": \"Mine\"\r\n}\r\n"
        val factory = "{\n  \"Привет\": \"Hello\",\n  \"Новое\": \"New \\\"one\\\"\",\n  \"Новое\": \"New\",\n  \"Ещё\": \"More\"\n}\n"
        val result = ScreenMerge.dictionary(local, factory)
        assertEquals(
            "{\r\n  \"Привет\": \"Hi there\",\r\n  \"Свой\": \"Mine\",\r\n  \"Новое\": \"New \\\"one\\\"\",\r\n  \"Ещё\": \"More\"\r\n}\r\n",
            result.text,
        )
        assertTrue(result.diff.contains("+  \"Ещё\": \"More\""))
        assertThrows(IllegalArgumentException::class.java) { ScreenMerge.dictionary(result.text, factory) }
        assertThrows(IllegalArgumentException::class.java) { ScreenMerge.dictionary("{\"a\": ", factory) }
    }

    @Test fun dictionaryMergesTheShippedEnglishTable() {
        val factory = java.io.File("src/main/assets/factory/ui/i18n/en.json").readText()
        val lines = factory.trimEnd().lines()
        val local = (lines.take(lines.size - 400).joinToString("\n").trimEnd(',') + "\n}\n")
            .replace("\"Suspicion\"", "\"Doubt\"")
        val merged = ScreenMerge.dictionary(local, factory).text
        assertEquals(keys(factory), keys(merged))
        val added = merged.lines().count { line -> KEY.containsMatchIn(line) } - local.lines().count { line -> KEY.containsMatchIn(line) }
        assertEquals(keys(factory).size - keys(local).size, added)
        assertTrue(merged.contains("\"Подозрение\": \"Doubt\""))
        assertTrue(merged.startsWith(local.trimEnd().dropLast(1).trimEnd()))
    }

    private val KEY = Regex("^\\s*\"((?:[^\"\\\\]|\\\\.)*)\"\\s*:")
    private fun keys(text: String): Set<String> = text.lines().mapNotNull { KEY.find(it)?.groupValues?.get(1) }.toSet()

    private fun proposal(vararg edits: Pair<String, String>): String = JSONObject()
        .put("edits", JSONArray(edits.map { (find, replace) -> JSONObject().put("find", find).put("replace", replace) }))
        .toString()
}

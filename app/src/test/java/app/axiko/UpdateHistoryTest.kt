package app.axiko

import app.axiko.update.UpdateHistory
import app.axiko.update.UpdateRelease
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class UpdateHistoryTest {
    private fun latest(version: String) = UpdateRelease(version, "Verified latest", "https://github.com/Billerens/axiko/releases/tag/v$version")

    private fun release(version: String) = JSONObject().put("tag_name", "v$version").put("body", "Notes $version")
        .put("assets", JSONArray().put(JSONObject().put("name", "axiko-$version-arm64-v8a.apk")))

    private fun versions(rows: JSONArray) = List(rows.length()) { rows.getJSONObject(it).getString("version") }

    @Test fun adjacentPatchAndCurrentVersionDoNotFetchTheList() {
        val latest = latest("0.3.45")
        val adjacent = UpdateHistory.collect("0.3.44", latest) { throw AssertionError("Unexpected fetch") }
        assertEquals(listOf("0.3.45"), versions(adjacent))
        assertEquals("Verified latest", adjacent.getJSONObject(0).getString("notes"))
        for (installed in listOf("0.3.45", "0.3.47")) {
            assertEquals(0, UpdateHistory.collect(installed, latest) { throw AssertionError("Unexpected fetch") }.length())
        }
    }

    @Test fun onlySkippedStableAxikoVersionsAreIncludedInNumericOrder() {
        val rows = JSONArray()
            .put(release("0.3.10"))
            .put(release("0.3.9").put("html_url", "https://example.org/other"))
            .put(release("0.3.8"))
            .put(release("0.3.12").put("draft", true))
            .put(release("0.3.13").put("prerelease", true))
            .put(release("0.3.14").put("assets", JSONArray().put(JSONObject().put("name", "other.apk"))))
            .put(release("0.3.15").put("tag_name", "0.3.15"))
            .put(release("0.3.11-rc.2"))
            .put(release("0.4.0"))
            .put(release("0.4.1"))
            .put(release("0.3.10"))
        val result = UpdateHistory.collect("0.3.8", latest("0.4.0")) { rows }
        assertEquals(listOf("0.4.0", "0.3.10", "0.3.9"), versions(result))
        assertEquals("Verified latest", result.getJSONObject(0).getString("notes"))
        assertEquals("https://github.com/Billerens/axiko/releases/tag/v0.3.9", result.getJSONObject(2).getString("url"))
    }

    @Test fun aMissingLatestOrNetworkFailureCannotEraseTheVerifiedNotes() {
        val latest = latest("0.3.46")
        val noNetwork = UpdateHistory.collect("0.3.10", latest) { throw IOException() }
        assertEquals(listOf("0.3.46"), versions(noNetwork))
        val firstPage = JSONArray((16..45).map { release("0.3.$it") })
        val partial = UpdateHistory.collect("0.3.10", latest) { if (it == 1) firstPage else throw IOException() }
        assertEquals((46 downTo 16).map { "0.3.$it" }, versions(partial))
        val full = UpdateHistory.collect("0.3.10", latest) {
            if (it == 1) firstPage else JSONArray((10..16).map { patch -> release("0.3.$patch") })
        }
        assertEquals((46 downTo 11).map { "0.3.$it" }, versions(full))
    }

    @Test fun anEndlessFeedIsBounded() {
        var requests = 0
        val rows = JSONArray((1..30).map { release("0.3.$it").put("body", "x".repeat(12_000)) })
        val result = UpdateHistory.collect("0.3.0", latest("0.4.0")) {
            requests++
            rows
        }
        assertEquals(4, requests)
        assertEquals(16, result.length())
    }

    @Test fun localizedNotesSupportEarlierHeadingsSubsectionsAndLanguageFallback() {
        val text = "# Axiko 0.3.17\r\n## English\r\n- English text\r\n## Русский\r\n### Чат\r\n* Ответ"
        assertEquals("### Чат\r\n• Ответ", UpdateHistory.localized(text, "ru-RU"))
        assertEquals("• English text", UpdateHistory.localized(text, "en"))
        assertEquals("• English text", UpdateHistory.localized(text, "fr"))
        assertEquals("Ответ", UpdateHistory.localized("# English\nHello\n# Русский\nОтвет", "ru"))
        assertEquals("Ответ", UpdateHistory.localized("## Russian\nОтвет", "en"))
        assertEquals("Unsectioned text", UpdateHistory.localized("Unsectioned text", "ru"))
    }
}

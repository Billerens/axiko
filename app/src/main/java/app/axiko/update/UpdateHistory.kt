package app.axiko.update

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Optional release notes. The releases list never supplies the APK or changes the install offer. */
internal object UpdateHistory {
    private const val PAGE_SIZE = 30
    private const val MAX_PAGES = 4
    private const val MAX_PAGE_BYTES = 1024L * 1024
    private const val MAX_NOTES_CHARS = 192_000
    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    fun load(installed: String, latest: UpdateRelease): JSONArray = collect(installed, latest, ::page)

    private fun page(number: Int): JSONArray {
        val request = Request.Builder()
            .url("https://api.github.com/repos/Billerens/axiko/releases?per_page=$PAGE_SIZE&page=$number")
            .header("User-Agent", "Axiko-Update")
            .header("Accept", "application/vnd.github+json")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return JSONArray()
            val source = response.body?.source() ?: return JSONArray()
            if (source.request(MAX_PAGE_BYTES + 1)) return JSONArray()
            return JSONArray(source.readUtf8())
        }
    }

    internal fun collect(installed: String, latest: UpdateRelease, fetch: (Int) -> JSONArray): JSONArray {
        val lower = UpdateVersion.parse(installed) ?: return JSONArray()
        val upper = UpdateVersion.parse(latest.version) ?: return JSONArray()
        if (upper <= lower) return JSONArray()
        val notes = sortedMapOf<UpdateVersion, String>(reverseOrder())
        notes[upper] = latest.notes.take(96_000)
        var remaining = MAX_NOTES_CHARS - notes.getValue(upper).length
        // Adjacent patch releases need no extra request. A tag can move between pages during publication.
        val sameMinor = lower.major == upper.major && lower.minor == upper.minor
        for (page in 1..MAX_PAGES) {
            if (sameMinor && notes.size.toLong() == upper.patch - lower.patch) break
            val rows = try {
                fetch(page)
            } catch (_: Exception) {
                break
            }
            for (index in 0 until minOf(rows.length(), PAGE_SIZE)) {
                val release = rows.optJSONObject(index) ?: continue
                if (release.optBoolean("draft") || release.optBoolean("prerelease")) continue
                val tag = release.optString("tag_name")
                val version = UpdateVersion.parse(tag.removePrefix("v")) ?: continue
                if (tag != "v$version" || version <= lower || version >= upper || version in notes) continue
                val assets = release.optJSONArray("assets") ?: continue
                if ((0 until assets.length()).none { i ->
                    val name = assets.optJSONObject(i)?.optString("name").orEmpty()
                    name.startsWith("axiko-$version-") && name.endsWith(".apk")
                }) continue
                val body = (release.opt("body") as? String).orEmpty().take(96_000)
                if (body.length > remaining) continue
                notes[version] = body
                remaining -= body.length
            }
            if (rows.length() < PAGE_SIZE || remaining == 0) break
        }
        return JSONArray(notes.map { (version, body) ->
            JSONObject().put("version", version.toString()).put("notes", body)
                .put("url", "https://github.com/Billerens/axiko/releases/tag/v$version")
        })
    }

    // Older releases used level-one language headings. Other headings belong to the notes.
    private val heading = Regex("(?im)^[ \\t]*#{1,2}[ \\t]+(English|Русский|Russian)[ \\t]*#*[ \\t]*\\r?$")
    private val bullet = Regex("(?m)^[ \\t]*[-*][ \\t]+")

    fun localized(notes: String, language: String): String {
        val headings = heading.findAll(notes).toList()
        val sections = headings.mapIndexed { index, match ->
            val code = if (match.groupValues[1].equals("English", ignoreCase = true)) "en" else "ru"
            val end = headings.getOrNull(index + 1)?.range?.first ?: notes.length
            code to notes.substring(match.range.last + 1, end).trim()
        }.toMap().filterValues { it.isNotBlank() }
        val code = language.substringBefore('-').substringBefore('_').lowercase()
        return (sections[code] ?: sections["en"] ?: sections["ru"] ?: notes)
            .trim().take(12_000).replace(bullet, "• ")
    }
}

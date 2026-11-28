package app.axiko.agent

import org.json.JSONArray
import org.json.JSONObject

/** Searches owner-visible conversation text and returns the positions used in the transcript. */
internal object ChatSearch {
    fun search(chat: Conversation, query: String): JSONObject = search(chat.display(searchOnly = true), query)

    internal fun search(history: JSONArray, input: String): JSONObject {
        val query = input.trim().take(160).replace('ё', 'е').replace('Ё', 'Е')
        val items = JSONArray()
        var total = 0
        var messageIndex = 0
        if (query.isNotEmpty()) for (i in 0 until history.length()) {
            val item = history.optJSONObject(i) ?: continue
            val role = item.optString("type")
            if (role != "user" && role != "assistant") continue
            val index = messageIndex++
            val text = item.optString("text")
            val offset = text.replace('ё', 'е').replace('Ё', 'Е').indexOf(query, ignoreCase = true)
            if (offset < 0) continue
            total++
            if (items.length() == 200) continue
            val start = maxOf(0, offset - 64)
            val end = minOf(text.length, offset + query.length + 104)
            val excerpt = (if (start > 0) "…" else "") + text.substring(start, end) +
                (if (end < text.length) "…" else "")
            items.put(JSONObject().put("index", index).put("role", role)
                .put("text", text.take(8_000)).put("excerpt", excerpt)
                .also { result -> if (item.has("sourceIndex")) result.put("sourceIndex", item.getInt("sourceIndex")) })
        }
        return JSONObject().put("items", items).put("total", total)
    }
}

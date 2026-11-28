package app.axiko.agent

import org.json.JSONObject

/** An owner message that arrived after an existing turn began. */
internal const val STEER_NOTE = "\n\n[Владелец написал это, пока вы работали. Учтите сказанное и продолжайте работу.]"

/** A saved checkpoint for model requests. The original transcript stays in messages. */
internal data class TranscriptFold(val cut: Int, val summary: String) {
    init {
        require(cut > 0 && summary.isNotBlank())
    }

    fun json(): JSONObject = JSONObject().put("cut", cut).put("summary", summary)

    fun modelMessages(transcript: List<JSONObject>): List<JSONObject> =
        listOf(JSONObject().put("role", "user").put("content", "$NOTE\n$summary")) + transcript.subList(cut, transcript.size)

    companion object {
        const val NOTE = "[Сводка более ранней части этого разговора]"

        fun read(value: JSONObject?, transcript: List<JSONObject>): TranscriptFold? {
            val cut = value?.optInt("cut") ?: return null
            val summary = value.optString("summary")
            return if (cut in 1 until transcript.size && startsTurn(transcript[cut]) && summary.isNotBlank()) {
                TranscriptFold(cut, summary)
            } else null
        }

        fun startsTurn(message: JSONObject): Boolean =
            message.optString("role") == "user" && message.opt("content") is String &&
                message.getString("content").let { !it.startsWith(NOTE) && STEER_NOTE !in it }

        /** The newest turn always remains intact. Automatic folding keeps extra recent turns when they fit. */
        fun boundary(transcript: List<JSONObject>, first: Int, manual: Boolean, keepWeight: Int, weight: (JSONObject) -> Int): Int? {
            val starts = (first until transcript.size).filter { startsTurn(transcript[it]) }
            if (starts.size < 2) return null
            val last = starts.last()
            if (manual) return last
            var cut = last
            var retained = transcript.subList(last, transcript.size).sumOf(weight)
            for (index in starts.lastIndex - 1 downTo maxOf(0, starts.lastIndex - 2)) {
                val previous = starts[index]
                retained += transcript.subList(previous, cut).sumOf(weight)
                if (retained > keepWeight) break
                cut = previous
            }
            return cut.takeIf { it > starts.first() }
        }
    }
}

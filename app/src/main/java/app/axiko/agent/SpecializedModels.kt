package app.axiko.agent

import android.util.Base64
import android.os.SystemClock
import app.axiko.App
import app.axiko.core.Pages
import app.axiko.core.Workspace
import com.google.android.gms.tasks.Tasks as GoogleTasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/** Catalogue, owner-controlled installation and provider selection, and scoped inference jobs. */
object SpecializedModels {
    private const val PREF = "models.specialized.bindings"
    private const val OUTPUTS = "data/specialized-models/outputs"
    private const val MAX_AUDIO = 32L * 1024 * 1024
    private const val MAX_JOB_COUNT = 32
    private val localQueue = Executors.newSingleThreadExecutor()
    private val networkQueue = Executors.newFixedThreadPool(2)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val downloads = ConcurrentHashMap.newKeySet<String>()
    private val stateLock = Any()
    private val fileHandlers = setOf("magenta", "gguf", "bergamot", "tinyaudio", "opus")
    private val network = Llm.client.newBuilder().readTimeout(12, TimeUnit.MINUTES)
        .callTimeout(15, TimeUnit.MINUTES).retryOnConnectionFailure(false)
        .followRedirects(false).followSslRedirects(false).build()
    private val catalogue by lazy {
        val json = App.instance.assets.open("specialized/catalog.json").bufferedReader().use { it.readText() }
        val entries = JSONArray(json)
        (0 until entries.length()).map(entries::getJSONObject).associateBy { it.getString("id") }
    }
    private val root: File get() = File(App.instance.filesDir, "models/specialized")
    private val languages by lazy {
        JSONArray(TranslateLanguage.getAllLanguages().sorted().map { code ->
            val locale = Locale.forLanguageTag(code)
            JSONObject().put("code", code).put("name", JSONObject()
                .put("en", locale.getDisplayLanguage(Locale.ENGLISH))
                .put("ru", locale.getDisplayLanguage(Locale.forLanguageTag("ru"))))
        })
    }

    private class Job(val model: String, val kind: String, val owner: String, val execution: String) {
        val id: String = UUID.randomUUID().toString()
        val created = SystemClock.elapsedRealtime()
        private var started = 0L
        private var finished = 0L
        val done = CountDownLatch(1)
        private var state = "queued"
        private var result = JSONObject()
        private var call: Call? = null
        @Volatile var executing = false
            private set

        @Synchronized
        fun response(): JSONObject = JSONObject(result.toString()).put("jobId", id).put("id", model)
            .put("kind", kind).put("state", state).put("execution", execution).apply {
                val now = SystemClock.elapsedRealtime()
                put("queuedMs", (if (started > 0) started else if (finished > 0) finished else now) - created)
                if (started > 0) put("elapsedMs", (if (finished > 0) finished else now) - started)
            }

        @Synchronized
        fun start(): Boolean {
            if (state != "queued") return false
            state = "running"
            started = SystemClock.elapsedRealtime()
            executing = true
            return true
        }

        @Synchronized
        fun attach(request: Call) {
            check(state == "running") { "Задание остановлено." }
            call = request
        }

        @Synchronized
        fun cancelled(): Boolean = state == "cancelled"

        @Synchronized
        fun finish(next: String, value: JSONObject) {
            executing = false
            call = null
            if (state == "cancelled") {
                value.optString("file").takeIf { it.startsWith("$OUTPUTS/") }
                    ?.let { Workspace.resolve(it).delete() }
                return
            }
            state = next
            finished = SystemClock.elapsedRealtime()
            result = value
            done.countDown()
        }

        @Synchronized
        fun cancel() {
            if (done.count == 0L) return
            state = "cancelled"
            finished = SystemClock.elapsedRealtime()
            call?.cancel()
            done.countDown()
        }
    }

    private fun entry(id: String): JSONObject = catalogue[id] ?: throw LlmError("Нет модели $id.")
    private fun translating(kind: String) = kind == "translate" || kind == "translate-context"
    private fun bindings(): JSONObject =
        runCatching { JSONObject(App.prefs.getString(PREF, "{}").orEmpty()) }.getOrDefault(JSONObject())
    private fun modelDir(id: String) = File(root, id)
    private fun hasFiles(id: String) = File(modelDir(id), ".installed").isFile

    private fun downloadedLanguages(): Set<String> = runCatching {
        GoogleTasks.await(RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel::class.java),
            5, TimeUnit.SECONDS).map { it.language }.toSet()
    }.getOrDefault(emptySet())

    private fun mlkitLanguage(code: String) =
        TranslateLanguage.fromLanguageTag(code) ?: throw LlmError("ML Kit не поддерживает язык $code.")

    private fun translator(from: String, to: String) = Translation.getClient(
        TranslatorOptions.Builder().setSourceLanguage(from).setTargetLanguage(to).build(),
    )

    fun list(kind: String? = null): JSONArray {
        val downloaded = if (kind == null || kind == "translate") downloadedLanguages() else emptySet()
        val configured = bindings()
        val providers = Models.providers()
        val ids = (0 until providers.length()).mapNotNull(providers::optJSONObject).map { it.optString("id") }.toSet()
        return JSONArray(catalogue.values.mapNotNull { spec ->
            if (kind != null && spec.optString("kind") != kind) return@mapNotNull null
            val id = spec.getString("id")
            val installed = when (spec.optString("local")) {
                "mlkit" -> downloaded.any { it != TranslateLanguage.ENGLISH }
                else -> spec.optString("local") in fileHandlers && hasFiles(id)
            }
            val binding = configured.optJSONObject(id)
            val providerReady = binding != null && binding.optString("id") in ids
            JSONObject(spec.toString()).put("installed", installed).put("downloading", id in downloads)
                .put("providerReady", providerReady).apply {
                    binding?.let { put("provider", it) }
                    if (spec.optString("local") == "mlkit") {
                        put("languages", JSONArray(downloaded.sorted()))
                        put("supportedLanguages", languages)
                    }
                }
        })
    }

    fun config(id: String, options: JSONObject): Boolean = synchronized(stateLock) {
        val kind = entry(id).getString("kind")
        val all = bindings()
        val provider = options.optString("id").trim()
        if (provider.isEmpty()) {
            all.remove(id)
        } else {
            val model = options.optString("model").trim()
            val protocol = options.optString("protocol")
            require(model.isNotEmpty() && model.length <= 300) { "Укажите модель провайдера." }
            require(protocol == "axiko" || protocol == if (translating(kind)) "openai" else "soundbox") {
                "Выберите подходящий протокол."
            }
            require(Models.toolTarget(provider, model).baseUrl.toHttpUrlOrNull() != null) { "Укажите HTTP-адрес провайдера." }
            all.put(id, JSONObject().put("id", provider).put("model", model).put("protocol", protocol))
        }
        check(App.prefs.edit().putString(PREF, all.toString()).commit()) { "Не удалось сохранить провайдера." }
        true
    }

    private fun progress(id: String, percent: Int? = null, ready: Boolean? = null, error: String? = null) {
        Pages.broadcast("specialized.download", JSONObject().put("id", id)
            .putOpt("percent", percent).putOpt("installed", ready).putOpt("error", error).toString())
    }

    fun install(id: String, options: JSONObject): Boolean {
        val spec = entry(id)
        val handler = spec.optString("local")
        require(handler == "mlkit" || handler in fileHandlers) {
            "Установка этой модели на устройство пока недоступна."
        }
        check(downloads.add(id)) { "Загрузка уже выполняется." }
        var failure: String? = null
        try {
            progress(id, 0)
            if (handler == "mlkit") {
                val from = mlkitLanguage(options.optString("from", "ru"))
                val to = mlkitLanguage(options.optString("to", "en"))
                require(from != to) { "Выберите два разных языка." }
                translator(from, to).use { model ->
                    GoogleTasks.await(model.downloadModelIfNeeded(DownloadConditions.Builder().build()),
                        10, TimeUnit.MINUTES)
                }
            } else if (!hasFiles(id)) {
                installFiles(id, spec.getJSONArray("assets"))
            }
            return true
        } catch (error: Exception) {
            failure = error.message ?: "Не удалось скачать модель."
            throw LlmError(failure)
        } finally {
            downloads.remove(id)
            progress(id, if (failure == null) 100 else null, if (failure == null) true else null, failure)
        }
    }

    private fun installFiles(id: String, assets: JSONArray) {
        check(assets.length() > 0)
        val stage = File(root, "$id.partial")
        if (stage.exists()) check(stage.deleteRecursively())
        check(stage.mkdirs()) { "Хранилище моделей недоступно." }
        try {
            val required = (0 until assets.length()).sumOf { assets.getJSONObject(it).getLong("bytes") }
            check(stage.usableSpace >= required) { "Недостаточно места для файлов модели." }
            var finishedBytes = 0L
            var reported = 0
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                downloadAsset(stage, asset) { copied ->
                    val percent = ((finishedBytes + copied) * 99 / required).toInt()
                    if (percent > reported) {
                        progress(id, percent)
                        reported = percent
                    }
                }
                finishedBytes += asset.getLong("bytes")
            }
            File(stage, ".installed").writeText("1")
            val final = modelDir(id)
            if (final.exists()) check(final.deleteRecursively())
            check(stage.renameTo(final)) { "Не удалось завершить установку." }
        } finally {
            if (stage.exists()) stage.deleteRecursively()
        }
    }

    private fun downloadAsset(directory: File, asset: JSONObject, progress: (Long) -> Unit) {
        val name = asset.getString("name")
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*"))) { "Недопустимое имя файла модели." }
        val url = asset.getString("url").toHttpUrlOrNull()
        require(url?.isHttps == true) { "Файлы моделей загружаются по HTTPS." }
        Llm.client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            check(response.isSuccessful) { "Ошибка загрузки $name: HTTP " + response.code }
            val body = response.body ?: throw LlmError("Пустой файл $name.")
            val expected = asset.getLong("bytes")
            var copied = 0L
            val digest = MessageDigest.getInstance("SHA-256")
            val stream = body.byteStream().buffered()
            // Servers can decompress a gzip-encoded response in transit.
            stream.mark(2)
            val gzipped = stream.read() == 0x1f && stream.read() == 0x8b
            stream.reset()
            val incoming = if (asset.optBoolean("gzip") && gzipped) GZIPInputStream(stream) else stream
            DigestInputStream(incoming, digest).use { input ->
                File(directory, name).outputStream().use { output ->
                    val buffer = ByteArray(65_536)
                    while (true) {
                        val size = input.read(buffer)
                        if (size < 0) break
                        copied += size
                        check(copied <= expected) { "Файл $name превышает заявленный размер." }
                        output.write(buffer, 0, size)
                        progress(copied)
                    }
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            check(expected == copied && hash == asset.getString("sha256")) { "Не удалось проверить файл $name." }
        }
    }

    fun remove(id: String): Boolean {
        val spec = entry(id)
        check(downloads.add(id)) { "Сначала дождитесь завершения загрузки." }
        try {
            synchronized(stateLock) {
                check(jobs.values.none { it.model == id && it.execution == "local" && (it.done.count != 0L || it.executing) }) {
                    "Сначала дождитесь завершения задачи этой модели."
                }
                when (spec.optString("local")) {
                    "mlkit" -> {
                        val manager = RemoteModelManager.getInstance()
                        downloadedLanguages().forEach { code ->
                            GoogleTasks.await(manager.deleteDownloadedModel(TranslateRemoteModel.Builder(code).build()),
                                30, TimeUnit.SECONDS)
                        }
                    }
                    in fileHandlers -> check(modelDir(id).deleteRecursively()) { "Не удалось удалить модель." }
                    else -> throw LlmError("Для этой модели нет файлов на устройстве.")
                }
            }
            return true
        } finally {
            downloads.remove(id)
        }
    }

    private fun validateInput(kind: String, args: JSONObject): JSONObject {
        val payload = JSONObject(args.toString()).apply { remove("execution") }
        require(payload.toString().length <= 64_000) { "Входные данные задачи слишком большие." }
        if (translating(kind)) {
            val text = payload.optString("text")
            require(text.isNotBlank() && text.length <= 24_000) { "Укажите текст длиной до 24000 символов." }
            for (key in listOf("from", "to")) {
                val code = payload.optString(key).trim().lowercase(Locale.ROOT)
                require(code.matches(Regex("[a-z]{2,3}(-[a-z0-9]{2,8}){0,3}"))) { "Укажите язык $key." }
                payload.put(key, code)
            }
        } else {
            val prompt = payload.optString("prompt")
            require(prompt.isNotBlank() && prompt.length <= 4000) { "Укажите описание длиной до 4000 символов." }
            require(!payload.has("seconds") || payload.optDouble("seconds") in 0.25..300.0) { "Недопустимая длительность." }
        }
        return payload
    }

    fun run(id: String, args: JSONObject, owner: String): JSONObject {
        val spec = entry(id)
        val kind = spec.getString("kind")
        val payload = validateInput(kind, args)
        val requested = args.optString("execution", "local")
        require(requested in setOf("local", "provider", "auto")) { "Неизвестный режим выполнения." }
        val handler = spec.optString("local")
        val pair = if (handler == "mlkit" && requested != "provider") {
            listOf(payload.getString("from"), payload.getString("to")).map(TranslateLanguage::fromLanguageTag)
        } else emptyList()
        val supported = when (handler) {
            "mlkit" -> pair.size == 2 && pair.all { it != null }
            "bergamot" -> SpecializedBergamot.supports(payload.getString("from"), payload.getString("to"))
            "opus" -> SpecializedOpus.supports(payload.getString("from"), payload.getString("to"))
            else -> true
        }
        val installed = when (handler) {
            "mlkit" -> supported &&
                downloadedLanguages().containsAll(pair.filterNotNull().filterNot { it == TranslateLanguage.ENGLISH })
            else -> supported && handler in fileHandlers && hasFiles(id)
        }
        val execution = if (requested == "local" || requested == "auto" && installed) "local" else "provider"
        val binding = bindings().optJSONObject(id)
        if (execution == "local") {
            check(handler.isNotEmpty()) { "У этой модели пока нет встроенного движка для запуска на устройстве." }
            check(supported) { "Эта модель на устройстве не поддерживает выбранную пару языков." }
            check(installed) { "Скачайте модель или нужную пару языков в разделе «Настройки → Модели»." }
        }
        val target = if (execution == "provider") {
            check(binding != null) { "Сначала выберите сервер для этой модели в разделе «Через сервер»." }
            Models.toolTarget(binding.getString("id"), binding.getString("model"))
        } else null
        val job = Job(id, kind, owner, execution)
        synchronized(stateLock) {
            check(execution != "local" || id !in downloads) { "Дождитесь окончания изменения файлов модели." }
            val old = jobs.values.filter { it.done.count == 0L && !it.executing }.sortedBy { it.created }
            old.take((jobs.size - MAX_JOB_COUNT + 1).coerceAtLeast(0)).forEach { jobs.remove(it.id, it) }
            check(jobs.size < MAX_JOB_COUNT) { "Слишком много задач моделей." }
            jobs[job.id] = job
        }
        val queue = if (execution == "local") localQueue else networkQueue
        val queued = job.response()
        queue.execute {
            if (!job.start()) return@execute
            try {
                val result = when {
                    target != null -> viaProvider(job, target, binding!!.getString("protocol"), payload)
                    handler == "mlkit" -> translate(pair[0]!!, pair[1]!!, payload.getString("text"))
                    handler == "magenta" -> save(job, "audio/midi",
                        SpecializedMusic.generate(id, modelDir(id), payload, job::cancelled))
                    handler == "gguf" -> SpecializedGguf.translate(id, modelDir(id), payload, job::cancelled)
                    handler == "bergamot" -> SpecializedBergamot.translate(modelDir(id), payload)
                    handler == "opus" -> SpecializedOpus.translate(modelDir(id), payload, job::cancelled)
                    handler == "tinyaudio" -> save(job, "audio/wav",
                        SpecializedTinyAudio.generate(modelDir(id), payload, job::cancelled))
                    else -> throw LlmError("Рантайм модели недоступен.")
                }
                job.finish("succeeded", result)
            } catch (error: Exception) {
                job.finish("failed", JSONObject().put("error", error.message ?: "Ошибка выполнения модели."))
            } catch (error: LinkageError) {
                job.finish("failed", JSONObject().put("error", "Рантайм модели несовместим с устройством."))
            }
        }
        return queued
    }

    private fun authorized(jobId: String, owner: String): Job =
        jobs[jobId]?.takeIf { it.owner == owner } ?: throw LlmError("Задание модели не найдено.")

    fun status(jobId: String, owner: String, waitMs: Long = 0): JSONObject =
        authorized(jobId, owner).let {
            if (waitMs > 0) it.done.await(waitMs.coerceAtMost(15_000), TimeUnit.MILLISECONDS)
            it.response()
        }

    fun cancel(jobId: String, owner: String): JSONObject = authorized(jobId, owner).let {
        it.cancel()
        it.response()
    }

    private fun translate(from: String, to: String, text: String): JSONObject {
        val translated = if (from == to) text else translator(from, to).use {
            GoogleTasks.await(it.translate(text), 2, TimeUnit.MINUTES)
        }
        return JSONObject().put("text", translated).put("credit", "Translations by Google")
    }

    private fun viaProvider(job: Job, target: Models.Target, protocol: String, payload: JSONObject): JSONObject {
        val call = network.newCall(if (protocol == "soundbox") SpecializedSoundbox.request(target, payload)
            else providerRequest(job, target, protocol, payload))
        job.attach(call)
        call.execute().use { response ->
            if (!response.isSuccessful) throw LlmError("Провайдер вернул HTTP " + response.code)
            val reply = response.body ?: throw LlmError("Провайдер вернул пустой результат.")
            val mime = reply.contentType()?.let { it.type + "/" + it.subtype }.orEmpty().lowercase(Locale.ROOT)
            val translation = translating(job.kind)
            if (!translation && mime.startsWith("audio/")) return save(job, mime, bounded(reply.source(), MAX_AUDIO))
            val limit = if (translation) 256_000L else MAX_AUDIO * 4 / 3 + 65_536
            val json = runCatching { JSONObject(bounded(reply.source(), limit).decodeToString()) }.getOrNull()
                ?: throw LlmError("Провайдер вернул неизвестный формат.")
            if (translation) {
                val text = if (protocol == "openai") json.optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content") else json.optString("text")
                require(!text.isNullOrBlank()) { "Провайдер не вернул перевод." }
                return JSONObject().put("text", text)
            }
            val audio = json.optString("audioBase64")
            require(audio.isNotEmpty()) { "Провайдер не вернул аудиофайл." }
            return save(job, json.optString("mime"), Base64.decode(audio, Base64.DEFAULT))
        }
    }

    private fun providerRequest(job: Job, target: Models.Target, protocol: String, payload: JSONObject): Request {
        val openai = protocol == "openai"
        val path = if (openai) "/chat/completions" else "/specialized/run"
        val body = if (openai) {
            val instructions = "Translate from " + payload.getString("from") + " to " + payload.getString("to") +
                ". Return only the translation. Preserve placeholders and markup. Use context and glossary as reference."
            JSONObject().put("stream", false).put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", instructions))
                .put(JSONObject().put("role", "user").put("content", payload.toString())))
        } else payload.put("kind", job.kind)
        body.put("model", target.model)
        return Request.Builder().url(target.baseUrl + path)
            .post(body.toString().toRequestBody("application/json".toMediaType())).apply {
                if (target.key.isNotEmpty()) header("Authorization", "Bearer " + target.key)
            }.build()
    }

    private fun bounded(source: BufferedSource, limit: Long): ByteArray {
        require(!source.request(limit + 1)) { "Результат провайдера слишком большой." }
        return source.readByteArray()
    }

    private fun save(job: Job, mime: String, bytes: ByteArray): JSONObject {
        val extension = when (mime) {
            "audio/wav", "audio/x-wav", "audio/wave" -> "wav"
            "audio/midi", "audio/x-midi" -> "mid"
            "audio/mpeg", "audio/mp3" -> "mp3"
            "audio/ogg", "audio/opus" -> "ogg"
            "audio/flac", "audio/x-flac" -> "flac"
            "audio/mp4" -> "m4a"
            "audio/aac" -> "aac"
            else -> throw LlmError("Неподдерживаемый формат аудио.")
        }
        require(bytes.isNotEmpty() && bytes.size <= MAX_AUDIO) { "Недопустимый размер аудиофайла." }
        val relative = "$OUTPUTS/" + job.id + ".$extension"
        val file = Workspace.resolve(relative)
        file.parentFile?.mkdirs()
        try {
            file.writeBytes(bytes)
        } catch (error: Exception) {
            file.delete()
            throw error
        }
        return JSONObject().put("file", relative).put("mime", mime)
    }
}

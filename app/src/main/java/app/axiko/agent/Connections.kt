package app.axiko.agent

import app.axiko.App
import app.axiko.core.Secrets
import app.axiko.core.Vault
import app.axiko.core.Workspace
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder

/**
 * What the owner connected the agents to: MCP servers ([Mcp]) and plain web APIs. Both have a
 * name, what they are for (`about`) and a memo the agent keeps (`note`); an API also has its
 * address, the way its key goes into a request and, when given, an OpenAPI description.
 *
 * The key of a connection is a secret of the shell, entered in the system dialog, and it is
 * bound to the address it was entered for: once the address of a connection changes, the key
 * is not sent until the owner enters it again. So a connection cannot be turned to carry its
 * key to another site.
 */
object Connections {
    private const val PREF = "api.connections"
    private const val BOUND = "connections.keyHosts"
    const val NOTE_MAX = 4000
    private const val TEXT_MAX = 60_000
    private const val READ_MAX = 32L * 1024 * 1024

    private val KINDS = setOf("none", "bearer", "header", "query", "basic")
    private val METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")

    // ---- the list ------------------------------------------------------------------------------

    /** `[{id, name, about, url, auth: {kind, name?}, spec?, docs?, note?}]` */
    fun apis(): JSONArray = runCatching { JSONArray(App.prefs.getString(PREF, "[]")) }.getOrElse { JSONArray() }

    fun api(id: String): JSONObject {
        val all = apis()
        for (i in 0 until all.length()) if (all.getJSONObject(i).getString("id") == id) return all.getJSONObject(i)
        throw IllegalArgumentException("Нет подключения «$id»")
    }

    private fun valid(id: String) = Regex("[A-Za-z0-9_-]{1,40}").matches(id)

    /** Saves the list as given; keys and descriptions of the ones no longer in it go with them. */
    @Synchronized
    fun setApis(list: JSONArray) {
        val clean = JSONArray()
        val kept = HashSet<String>()
        val before = apis()
        for (i in 0 until list.length()) {
            val item = list.getJSONObject(i)
            val id = item.getString("id")
            require(valid(id)) { "Неверный идентификатор подключения «$id»" }
            require(kept.add(id)) { "Подключение «$id» указано дважды" }
            val url = item.optString("url").trim().trimEnd('/')
            require(url.isEmpty() || url.toHttpUrlOrNull() != null) { "Неверный адрес API: $url" }
            val auth = item.optJSONObject("auth") ?: JSONObject().put("kind", "none")
            val kind = auth.optString("kind").ifBlank { "none" }
            require(kind in KINDS) { "Неизвестный способ передать ключ: $kind" }
            if (kind == "header" || kind == "query") require(auth.optString("name").isNotBlank()) { "Укажите имя заголовка или параметра для ключа" }
            val stored = (0 until before.length()).map { before.getJSONObject(it) }.firstOrNull { it.getString("id") == id }
            val note = if (item.has("note")) item.optString("note") else stored?.optString("note").orEmpty()
            require(note.length <= NOTE_MAX) { "Памятка длиннее $NOTE_MAX знаков" }
            clean.put(
                JSONObject().put("id", id).put("name", item.optString("name").trim().ifBlank { url.toHttpUrlOrNull()?.host ?: id })
                    .put("about", item.optString("about").trim()).put("url", url)
                    .put("auth", JSONObject().put("kind", kind).apply { if (kind == "header" || kind == "query") put("name", auth.optString("name").trim()) })
                    .put("spec", item.optString("spec").trim()).put("docs", item.optString("docs").trim()).put("note", note),
            )
        }
        Vault.names().filter { it.startsWith("api.") && it.removePrefix("api.") !in kept }.forEach { forgetKey(it) }
        specDir().listFiles().orEmpty().filter { it.nameWithoutExtension !in kept }.forEach { it.delete() }
        App.prefs.edit().putString(PREF, clean.toString()).apply()
        synchronized(specs) { specs.keys.retainAll(kept) }
    }

    /** The memo an agent keeps about a connection (an API or an MCP server); empty text clears it. */
    @Synchronized
    fun note(id: String, text: String) {
        require(text.length <= NOTE_MAX) { "Памятка длиннее $NOTE_MAX знаков: оставьте главное" }
        val all = apis()
        for (i in 0 until all.length()) {
            val item = all.getJSONObject(i)
            if (item.getString("id") == id) {
                item.put("note", text.trim())
                App.prefs.edit().putString(PREF, all.toString()).apply()
                return
            }
        }
        Mcp.note(id, text.trim())
    }

    // ---- keys ----------------------------------------------------------------------------------

    /** `scheme://host:port` of an address, or null. */
    fun origin(url: String?): String? = url?.trim()?.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}:${it.port}" }

    private fun bound(): JSONObject = runCatching { JSONObject(App.prefs.getString(BOUND, "{}")) }.getOrElse { JSONObject() }

    @Synchronized
    private fun bind(name: String, origin: String?) {
        val all = bound()
        if (origin == null) all.remove(name) else all.put(name, origin)
        App.prefs.edit().putString(BOUND, all.toString()).apply()
    }

    /** Keeps a key for the address [url]. */
    fun setKey(name: String, value: String, url: String) {
        require(name.startsWith("api.") || name.startsWith("mcp.")) { "Это не ключ подключения" }
        if (value.isBlank()) { forgetKey(name); return }
        val origin = origin(url) ?: throw IllegalArgumentException("Сначала укажите адрес")
        Vault.set(name, value)
        bind(name, origin)
    }

    /** Asks the owner to type the key in the system dialog, which names the site it is for; true when saved. */
    fun askKey(name: String, url: String, basic: Boolean = false): Boolean {
        require(name.startsWith("api.") || name.startsWith("mcp.")) { "Это не ключ подключения" }
        val address = url.trim().toHttpUrlOrNull() ?: throw IllegalArgumentException("Сначала укажите адрес")
        val saved = Vault.ask(name, (if (basic) "Логин и пароль для " else "Ключ для ") + address.host, if (basic) "логин:пароль" else "Ключ доступа")
        if (saved) bind(name, origin(url))
        return saved
    }

    fun forgetKey(name: String) {
        Vault.remove(name)
        bind(name, null)
    }

    /**
     * The key to send to [url], or null when there is none or it was entered for another address.
     * A key kept before keys were bound (an MCP server's token) is bound to the address it has now.
     */
    fun keyFor(name: String, url: String): String? {
        if (!Vault.has(name)) return null
        val origin = origin(url) ?: return null
        val was = bound().optString(name).ifBlank { null }
        if (was == null && name.startsWith("mcp.")) bind(name, origin) else if (was != origin) return null
        return Vault.get(name)
    }

    /** `set` — kept for this address; `moved` — kept for another one; `none`. */
    fun keyState(name: String, url: String): String = when {
        !Vault.has(name) -> "none"
        bound().optString(name).ifBlank { null }.let { it == null && name.startsWith("mcp.") || it == origin(url) } -> "set"
        else -> "moved"
    }

    // ---- OpenAPI -------------------------------------------------------------------------------

    private fun specDir() = File(Workspace.state, "openapi").apply { mkdirs() }
    private val specs = HashMap<String, Pair<Long, JSONObject>>()

    /** The connection's description, or null when it has none. */
    fun spec(id: String): JSONObject? {
        val file = File(specDir(), "$id.json").takeIf { it.isFile } ?: return null
        synchronized(specs) {
            specs[id]?.takeIf { it.first == file.lastModified() }?.let { return it.second }
            val spec = JSONObject(file.readText())
            specs[id] = file.lastModified() to spec
            return spec
        }
    }

    /**
     * Reads a description from an address or from its text, keeps it for the connection [id] and
     * says what it found: `{title, about, url, auth, operations}`. The connection itself is not
     * changed: whoever imported it decides what to take.
     */
    fun importSpec(id: String, source: String): JSONObject {
        require(valid(id)) { "Неверный идентификатор подключения «$id»" }
        val from = source.trim()
        val isUrl = from.startsWith("https://") || from.startsWith("http://")
        val text = if (isUrl) fetch(id, from) else from
        val spec = OpenApi.parse(text)
        val file = File(specDir(), "$id.json")
        file.writeText(spec.toString())
        synchronized(specs) { specs.remove(id) }
        if (isUrl) recordSpec(id, from)
        val info = spec.optJSONObject("info")
        return JSONObject().put("title", info?.optString("title").orEmpty())
            .put("about", info?.optString("description").orEmpty().lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim())
            .put("url", OpenApi.baseUrl(spec, if (isUrl) from else null) ?: JSONObject.NULL)
            .put("auth", OpenApi.auth(spec) ?: JSONObject.NULL)
            .put("operations", OpenApi.operations(spec).size)
    }

    /** A kept API remembers where its description came from, to read it again later. */
    @Synchronized
    private fun recordSpec(id: String, source: String) {
        val all = apis()
        for (i in 0 until all.length()) {
            val item = all.getJSONObject(i)
            if (item.getString("id") != id) continue
            if (item.optString("spec") == source) return
            item.put("spec", source)
            App.prefs.edit().putString(PREF, all.toString()).apply()
            return
        }
    }

    fun dropSpec(id: String) {
        File(specDir(), "$id.json").delete()
        synchronized(specs) { specs.remove(id) }
    }

    /** The description as text; the API's own key goes with it when it lives at the API's address. */
    private fun fetch(id: String, url: String): String {
        val builder = Request.Builder().url(url).header("Accept", "application/json, application/yaml, text/yaml, */*")
        runCatching { api(id) }.getOrNull()?.let { api ->
            if (origin(url) == origin(api.optString("url"))) authorize(builder, null, api, url)
        }
        Llm.client.newCall(builder.build()).execute().use { response ->
            check(response.isSuccessful) { "Описание не загрузилось: ответ ${response.code}" }
            return response.body?.string().orEmpty()
        }
    }

    fun operations(id: String, query: String?): JSONArray {
        val spec = spec(id) ?: throw IllegalArgumentException("У подключения «$id» нет описания OpenAPI")
        return OpenApi.listing(spec, query)
    }

    fun operation(id: String, operation: String): JSONObject {
        val spec = spec(id) ?: throw IllegalArgumentException("У подключения «$id» нет описания OpenAPI")
        val found = OpenApi.find(spec, operation) ?: throw IllegalArgumentException("Нет операции «$operation». Найдите её через api_operations.")
        return OpenApi.describe(spec, found)
    }

    // ---- calling -------------------------------------------------------------------------------

    private fun local(url: HttpUrl): Boolean {
        val host = url.host
        return host == "localhost" || host.startsWith("127.") || host.startsWith("10.") || host.startsWith("192.168.") ||
            Regex("172\\.(1[6-9]|2\\d|3[01])\\..*").matches(host) || host.endsWith(".local")
    }

    /** Puts the key into the request the way the connection says; returns the key put in, if any. */
    private fun authorize(builder: Request.Builder, query: HttpUrl.Builder?, api: JSONObject, url: String): String? {
        val auth = api.optJSONObject("auth") ?: return null
        val kind = auth.optString("kind", "none")
        if (kind == "none") return null
        val name = "api." + api.getString("id")
        val key = keyFor(name, url) ?: throw IllegalArgumentException(
            if (keyState(name, url) == "moved") "Адрес подключения «${api.optString("name")}» изменился после того, как ввели ключ. Владелец вводит ключ заново в Настройках → Подключения."
            else "У подключения «${api.optString("name")}» не введён ключ. Владелец вводит его в Настройках → Подключения.",
        )
        when (kind) {
            "bearer" -> builder.header("Authorization", "Bearer $key")
            "header" -> builder.header(auth.getString("name"), key)
            "basic" -> builder.header("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString(key.toByteArray()))
            "query" -> (query ?: throw IllegalArgumentException("Ключ в адресе здесь не передаётся")).setQueryParameter(auth.getString("name"), key)
        }
        return key
    }

    private fun textual(type: String?): Boolean {
        val t = type.orEmpty().lowercase()
        return t.isEmpty() || t.startsWith("text/") || listOf("json", "xml", "yaml", "javascript", "x-www-form-urlencoded", "graphql").any { it in t }
    }

    /**
     * One request to the API [id]:
     * `{operation?, params?, method?, path?, query?, headers?, json?, body?, form?, save?}`.
     * With `operation` the method and path come from the description and `params` go where it says
     * (path, query, header); without it `{name}` in the path is filled from `params`. The key goes in
     * by the shell and is taken out of the answer: `{status, ok, contentType, headers, text?, json?, size, saved?}`.
     */
    fun call(id: String, request: JSONObject): JSONObject {
        val api = api(id)
        val base = api.optString("url").trimEnd('/')
        require(base.isNotEmpty()) { "У подключения «${api.optString("name")}» не указан адрес" }
        val baseUrl = base.toHttpUrlOrNull() ?: throw IllegalArgumentException("Неверный адрес подключения: $base")
        var method = request.optString("method").uppercase()
        var path = request.optString("path")
        val query = LinkedHashMap<String, String>()
        val headers = LinkedHashMap<String, String>()
        request.optJSONObject("query")?.let { q -> q.keys().forEach { query[it] = value(q.get(it)) } }
        request.optJSONObject("headers")?.let { h -> h.keys().forEach { headers[it] = h.get(it).toString() } }
        val params = request.optJSONObject("params") ?: JSONObject()
        var bodyType: String? = null

        val operationId = request.optString("operation").trim()
        if (operationId.isNotEmpty()) {
            val spec = spec(id) ?: throw IllegalArgumentException("У подключения «${api.optString("name")}» нет описания OpenAPI: укажите method и path")
            val operation = OpenApi.find(spec, operationId) ?: throw IllegalArgumentException("Нет операции «$operationId». Найдите её через api_operations.")
            method = operation.method
            path = operation.path
            val known = OpenApi.parameters(spec, operation).filter { it.optString("in") != "body" }
            val names = known.map { it.optString("name") }.toSet()
            val unknown = params.keys().asSequence().filter { it !in names }.toList()
            require(unknown.isEmpty()) {
                "У операции нет параметров ${unknown.joinToString()}. Её параметры: ${names.joinToString().ifEmpty { "нет" }}; тело передают в json."
            }
            for (parameter in known) {
                val name = parameter.optString("name")
                val place = parameter.optString("in")
                if (!params.has(name)) {
                    require(!(parameter.optBoolean("required") || place == "path")) { "Не указан обязательный параметр «$name»" }
                    continue
                }
                when (place) {
                    "path" -> path = path.replace("{$name}", URLEncoder.encode(value(params.get(name)), "UTF-8").replace("+", "%20"))
                    "query" -> query[name] = value(params.get(name))
                    "header" -> headers[name] = value(params.get(name))
                }
            }
            bodyType = OpenApi.body(spec, operation)?.first
        } else {
            params.keys().forEach { name ->
                val mark = "{$name}"
                require(mark in path) { "В пути нет места {$name}: без operation параметры адреса передают в query" }
                path = path.replace(mark, URLEncoder.encode(value(params.get(name)), "UTF-8").replace("+", "%20"))
            }
        }
        require(!Regex("\\{[A-Za-z0-9_.-]+\\}").containsMatchIn(path)) { "В пути остались незаполненные места: $path" }
        require("://" !in path && !path.startsWith("//")) { "Путь указывают от адреса подключения, без сайта" }
        require(path.split('/').none { it == ".." }) { "Путь не может выходить за адрес подключения" }

        val hasBody = request.has("json") && !request.isNull("json") || request.has("body") && !request.isNull("body") ||
            request.has("form") && !request.isNull("form")
        if (method.isEmpty()) method = if (hasBody) "POST" else "GET"
        require(method in METHODS) { "Неизвестный метод $method" }

        val full = (base + (if (path.isEmpty() || path.startsWith("?")) path else "/" + path.trimStart('/'))).toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Не получился адрес из пути «$path»")
        check(origin(full.toString()) == origin(base) && full.encodedPath.startsWith(baseUrl.encodedPath.trimEnd('/'))) {
            "Запрос ушёл бы за адрес подключения"
        }
        val url = full.newBuilder()
        query.forEach { (name, value) -> url.addQueryParameter(name, value) }
        val builder = Request.Builder()
        headers.forEach { (name, value) -> builder.header(name, value) }
        val key = authorize(builder, url, api, base)
        val built = url.build()
        if (key != null) require(built.isHttps || local(built)) { "Ключ отправляется только по HTTPS" }

        val type = headers.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value
        val body = when {
            request.has("form") && !request.isNull("form") -> FormBody.Builder().apply {
                val form = request.getJSONObject("form")
                form.keys().forEach { add(it, value(form.get(it))) }
            }.build()
            request.has("json") && !request.isNull("json") -> if (bodyType == "application/x-www-form-urlencoded" && request.get("json") is JSONObject) {
                FormBody.Builder().apply { val form = request.getJSONObject("json"); form.keys().forEach { add(it, value(form.get(it))) } }.build()
            } else request.get("json").let { raw ->
                // A model sometimes passes the JSON as its text: taken as it is when it reads as JSON.
                if (raw is String) raw.trim().takeIf { text -> runCatching { org.json.JSONTokener(text).nextValue() }.isSuccess && (text.startsWith("{") || text.startsWith("[")) }
                    ?: JSONObject.quote(raw)
                else raw.toString()
            }
                .toRequestBody((type ?: "application/json; charset=utf-8").toMediaType())
            request.has("body") && !request.isNull("body") -> request.get("body").toString()
                .toRequestBody((type ?: bodyType ?: "text/plain; charset=utf-8").toMediaTypeOrNull())
            else -> null
        }
        builder.url(built).method(method, body ?: if (method in setOf("POST", "PUT", "PATCH")) ByteArray(0).toRequestBody(null) else null)

        Llm.client.newCall(builder.build()).execute().use { response ->
            val known = listOfNotNull(key?.let { "api.$id" to it })
            fun clean(text: String) = if (known.isEmpty()) text else Secrets.scrub(text, known)
            val contentType = response.header("Content-Type").orEmpty()
            val out = JSONObject().put("status", response.code).put("ok", response.isSuccessful).put("contentType", contentType)
            val heads = JSONObject()
            response.headers.names().forEach { heads.put(it.lowercase(), clean(response.header(it).orEmpty())) }
            out.put("headers", heads)
            val source = response.body ?: return out.put("size", 0)
            val save = request.optString("save").trim()
            if (save.isNotEmpty()) {
                val file = Workspace.resolve(save, write = true)
                file.parentFile?.mkdirs()
                file.outputStream().use { stream -> source.byteStream().copyTo(stream) }
                return out.put("size", file.length()).put("saved", Workspace.display(file))
            }
            val bytes = source.byteStream().use { stream ->
                val buffer = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(64 * 1024)
                while (buffer.size() < READ_MAX) {
                    val read = stream.read(chunk)
                    if (read < 0) break
                    buffer.write(chunk, 0, read)
                }
                check(buffer.size() < READ_MAX) { "Ответ больше 32 МБ: сохраните его в файл через save" }
                buffer.toByteArray()
            }
            out.put("size", bytes.size)
            if (textual(contentType)) {
                val text = clean(String(bytes, Charsets.UTF_8))
                out.put("text", text)
                if ("json" in contentType.lowercase()) runCatching {
                    val trimmed = text.trim()
                    out.put("json", if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed))
                }
            }
            return out
        }
    }

    private fun value(raw: Any?): String = when (raw) {
        null, JSONObject.NULL -> ""
        is JSONArray -> (0 until raw.length()).joinToString(",") { raw.get(it).toString() }
        else -> raw.toString()
    }

    /** The answer as a model reads it: the status, the type and the text, or what was saved. */
    fun forModel(answer: JSONObject): String = buildString {
        append("HTTP ").append(answer.getInt("status"))
        answer.optString("contentType").takeIf { it.isNotBlank() }?.let { append(", ").append(it) }
        append('\n')
        answer.optJSONObject("headers")?.let { heads ->
            listOf("location", "retry-after", "x-ratelimit-remaining", "link").forEach { name ->
                heads.optString(name).takeIf { it.isNotBlank() }?.let { append(name).append(": ").append(it).append('\n') }
            }
        }
        when {
            answer.has("saved") -> append("Сохранено: ").append(answer.getString("saved")).append(" (").append(answer.getLong("size")).append(" байт)")
            answer.has("text") -> {
                val text = answer.getString("text")
                append('\n')
                if (text.length > TEXT_MAX) {
                    append(text, 0, TEXT_MAX)
                    append("\n\n[Ответ длиннее: ${text.length} знаков, здесь первые $TEXT_MAX. Сузьте запрос или сохраните ответ в файл через save.]")
                } else append(text)
            }
            answer.optLong("size") > 0 -> append("Ответ не текстовый (").append(answer.getLong("size")).append(" байт): сохраните его в файл через save.")
        }
    }.trim()

    // ---- added by an agent ---------------------------------------------------------------------

    private fun slug(text: String) = text.lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-').take(32).trim('-')

    private fun ids(): Set<String> {
        val out = HashSet<String>()
        val apis = apis()
        for (i in 0 until apis.length()) out.add(apis.getJSONObject(i).getString("id"))
        val servers = Mcp.servers()
        for (i in 0 until servers.length()) out.add(servers.getJSONObject(i).getString("id"))
        return out
    }

    /**
     * Adds one connection and leaves the others as they are:
     * `{type: 'api'|'mcp', id?, name?, about?, url?, auth?, spec?, docs?}`. An API given `spec` (the
     * address or the text of an OpenAPI description) takes from it what was not given. No key comes
     * with it: the owner types it in the system dialog ([askKey]) or later in the settings. An agent
     * adds, only the owner changes and removes: an id that is taken is refused.
     */
    @Synchronized
    fun add(item: JSONObject): JSONObject {
        val type = item.optString("type").trim().lowercase()
        require(type == "api" || type == "mcp") { "Укажите type: api или mcp" }
        val url = item.optString("url").trim()
        val taken = ids()
        val given = item.optString("id").trim()
        val id = if (given.isNotEmpty()) {
            require(valid(given)) { "Неверный идентификатор подключения «$given»: латиница, цифры, - и _" }
            require(given !in taken) { "Подключение «$given» уже есть. Менять и удалять подключения может только владелец, в Настройках → Подключения." }
            given
        } else {
            // The site's own name: "example" of api.example.com; an address made of numbers gives none.
            val host = url.toHttpUrlOrNull()?.host.orEmpty().split('.').let { parts -> parts.getOrNull(parts.size - 2).orEmpty() }
                .takeIf { label -> label.any { it.isLetter() } }.orEmpty()
            val base = slug(item.optString("name")).ifBlank { slug(host) }.ifBlank { type }
            generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base-$it" }.first { it !in taken }
        }
        val name = item.optString("name").trim()
        val about = item.optString("about").trim()
        if (type == "mcp") {
            val address = url.toHttpUrlOrNull() ?: throw IllegalArgumentException("Укажите адрес сервера MCP")
            val servers = Mcp.servers()
            servers.put(JSONObject().put("id", id).put("name", name.ifBlank { address.host }).put("url", url).put("about", about))
            Mcp.setServers(servers)
            return JSONObject().put("type", "mcp").put("id", id).put("name", name.ifBlank { address.host }).put("url", url)
                .put("about", about).put("key", keyState("mcp.$id", url))
        }
        val entry = JSONObject().put("id", id).put("name", name).put("about", about).put("url", url).put("docs", item.optString("docs").trim())
        item.optJSONObject("auth")?.let { entry.put("auth", it) }
        val source = item.optString("spec").trim()
        if (source.isNotEmpty()) {
            val found = importSpec(id, source)
            if (name.isEmpty()) entry.put("name", found.optString("title"))
            if (about.isEmpty()) entry.put("about", found.optString("about"))
            if (url.isEmpty()) (found.opt("url") as? String)?.let { entry.put("url", it) }
            if (!entry.has("auth")) found.optJSONObject("auth")?.let { entry.put("auth", it) }
            if (source.startsWith("https://") || source.startsWith("http://")) entry.put("spec", source)
        }
        val all = apis()
        all.put(entry)
        try {
            setApis(all)
        } catch (error: Exception) {
            dropSpec(id)
            throw error
        }
        val listed = list()
        for (i in 0 until listed.length()) if (listed.getJSONObject(i).getString("id") == id) return listed.getJSONObject(i)
        return entry
    }

    /** Asks the owner for the key of the connection [id] in the system dialog; true when saved. */
    fun askKey(id: String): Boolean {
        val api = runCatching { api(id) }.getOrNull()
        if (api != null) {
            val kind = api.optJSONObject("auth")?.optString("kind") ?: "none"
            require(kind != "none") { "Подключению «$id» ключ не нужен: способ передачи ключа не указан" }
            return askKey("api.$id", api.optString("url"), kind == "basic")
        }
        val servers = Mcp.servers()
        for (i in 0 until servers.length()) {
            val server = servers.getJSONObject(i)
            if (server.getString("id") == id) return askKey("mcp.$id", server.optString("url"))
        }
        throw IllegalArgumentException("Нет подключения «$id»")
    }

    /** Every connection, APIs and MCP servers, with the state of its key; nothing is asked of the servers. */
    fun all(): JSONArray {
        val out = list()
        val servers = Mcp.servers()
        for (i in 0 until servers.length()) {
            val server = JSONObject(servers.getJSONObject(i).toString())
            out.put(server.put("type", "mcp").put("key", keyState("mcp." + server.getString("id"), server.optString("url"))))
        }
        return out
    }

    // ---- what the agents are told --------------------------------------------------------------

    /** Every connection for the settings and for scripts, with the state of its key. */
    fun list(): JSONArray {
        val out = JSONArray()
        val all = apis()
        for (i in 0 until all.length()) {
            val api = JSONObject(all.getJSONObject(i).toString())
            val kind = api.optJSONObject("auth")?.optString("kind") ?: "none"
            api.put("type", "api").put("key", if (kind == "none") "none" else keyState("api." + api.getString("id"), api.optString("url")))
                .put("operations", runCatching { spec(api.getString("id"))?.let { OpenApi.operations(it).size } }.getOrNull() ?: 0)
            out.put(api)
        }
        return out
    }

    /** The lines about the connections for an agent's prompt; empty when there are none. */
    fun prompt(): String {
        val lines = ArrayList<String>()
        val servers = Mcp.servers()
        for (i in 0 until servers.length()) {
            val server = servers.getJSONObject(i)
            val about = sentence(server.optString("about").ifBlank { server.optString("told") })
            lines.add(
                "- MCP `${server.getString("id")}` «${server.optString("name")}»" + (if (about.isNotBlank()) " — $about" else "") +
                    ". Инструменты: ${Mcp.prefix(server)}*." + memo(server),
            )
        }
        val apis = apis()
        for (i in 0 until apis.length()) {
            val api = apis.getJSONObject(i)
            val id = api.getString("id")
            val kind = api.optJSONObject("auth")?.optString("kind") ?: "none"
            val count = runCatching { spec(id)?.let { OpenApi.operations(it).size } }.getOrNull()
            lines.add(
                "- API `$id` «${api.optString("name")}»" + (sentence(api.optString("about")).takeIf { it.isNotBlank() }?.let { " — $it" } ?: "") +
                    ". Адрес: ${api.optString("url").ifBlank { "не указан" }}" +
                    (if (count != null) ". OpenAPI: операций $count (api_operations)" else ". Описания OpenAPI нет") +
                    (if (kind == "none") "" else if (keyState("api.$id", api.optString("url")) == "set") ". Ключ введён" else ". Ключ не введён") +
                    (api.optString("docs").takeIf { it.isNotBlank() }?.let { ". Документация: $it" } ?: "") + memo(api),
            )
        }
        return lines.joinToString("\n")
    }

    /** A text that the line goes on after: without the full stop it ends with. */
    private fun sentence(text: String): String = text.trim().trimEnd('.', ';', ' ')

    private fun memo(item: JSONObject): String =
        item.optString("note").takeIf { it.isNotBlank() }?.let { "\n  Памятка: " + it.trim().replace("\n", "\n  ") }.orEmpty()

    fun any(): Boolean = apis().length() > 0 || Mcp.servers().length() > 0
    fun anyApi(): Boolean = apis().length() > 0
}

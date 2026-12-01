package app.axiko.agent

import org.json.JSONArray
import org.json.JSONObject
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.net.URI

/**
 * Reading an OpenAPI description (3.x, or Swagger 2.0) of an API the owner connected: what
 * operations it has, what each one takes, where the API lives and how it wants its key.
 * Pure functions over JSON: the description is kept as JSON whatever it was written in.
 */
object OpenApi {
    private val METHODS = listOf("get", "put", "post", "delete", "patch", "head", "options")

    /** The description as JSON, from its text in JSON or YAML. */
    fun parse(text: String): JSONObject {
        val trimmed = text.trim()
        val spec = if (trimmed.startsWith("{")) JSONObject(trimmed) else {
            val loaded = Load(LoadSettings.builder().setAllowDuplicateKeys(true).setCodePointLimit(64 * 1024 * 1024).build())
                .loadFromString(trimmed)
            toJson(loaded) as? JSONObject ?: throw IllegalArgumentException("Это не описание OpenAPI")
        }
        require(spec.has("openapi") || spec.has("swagger")) { "Это не описание OpenAPI: нет поля openapi" }
        require(spec.optJSONObject("paths") != null) { "В описании нет ни одной операции" }
        return spec
    }

    private fun toJson(value: Any?): Any = when (value) {
        null -> JSONObject.NULL
        is Map<*, *> -> JSONObject().also { out -> value.forEach { (key, item) -> out.put(key.toString(), toJson(item)) } }
        is List<*> -> JSONArray().also { out -> value.forEach { out.put(toJson(it)) } }
        is Number, is Boolean, is String -> value
        else -> value.toString()
    }

    /** Where the API lives, by the description, read against the address it came from; null when it does not say. */
    fun baseUrl(spec: JSONObject, from: String?): String? {
        val raw = if (spec.has("swagger")) {
            val host = spec.optString("host").ifBlank { null }
            val scheme = spec.optJSONArray("schemes")?.let { list -> (0 until list.length()).map { list.optString(it) } }
                ?.let { if ("https" in it) "https" else it.firstOrNull() } ?: "https"
            when {
                host != null -> "$scheme://$host" + spec.optString("basePath")
                spec.optString("basePath").isNotBlank() -> spec.optString("basePath")
                else -> null
            }
        } else {
            spec.optJSONArray("servers")?.optJSONObject(0)?.let { server ->
                var url = server.optString("url")
                // {variables} take their defaults.
                server.optJSONObject("variables")?.let { vars ->
                    vars.keys().forEach { name -> url = url.replace("{$name}", vars.optJSONObject(name)?.optString("default").orEmpty()) }
                }
                url.ifBlank { null }
            }
        } ?: return null
        val absolute = if (raw.startsWith("http://") || raw.startsWith("https://")) raw
        else from?.let { runCatching { URI(it).resolve(raw).toString() }.getOrNull() } ?: return null
        return absolute.trimEnd('/')
    }

    /** How the description says the key goes: `{kind: bearer|header|query|basic, name?}`, or null. */
    fun auth(spec: JSONObject): JSONObject? {
        val schemes = spec.optJSONObject("components")?.optJSONObject("securitySchemes")
            ?: spec.optJSONObject("securityDefinitions") ?: return null
        val order = ArrayList<String>()
        // The schemes the API asks for first, then the rest.
        spec.optJSONArray("security")?.let { list -> for (i in 0 until list.length()) list.optJSONObject(i)?.keys()?.forEach { order.add(it) } }
        schemes.keys().forEach { if (it !in order) order.add(it) }
        for (name in order) {
            val scheme = schemes.optJSONObject(name) ?: continue
            when (scheme.optString("type")) {
                "http" -> when (scheme.optString("scheme").lowercase()) {
                    "bearer" -> return JSONObject().put("kind", "bearer")
                    "basic" -> return JSONObject().put("kind", "basic")
                }
                "basic" -> return JSONObject().put("kind", "basic")
                "apiKey" -> when (scheme.optString("in")) {
                    "header" -> return if (scheme.optString("name").equals("Authorization", ignoreCase = true)) JSONObject().put("kind", "bearer")
                    else JSONObject().put("kind", "header").put("name", scheme.optString("name"))
                    "query" -> return JSONObject().put("kind", "query").put("name", scheme.optString("name"))
                }
                "oauth2", "openIdConnect" -> return JSONObject().put("kind", "bearer")
            }
        }
        return null
    }

    /** One operation as it is called: method, path and the parameters of the path and of the operation itself. */
    class Operation(val id: String, val method: String, val path: String, val node: JSONObject, val shared: JSONArray?)

    fun operations(spec: JSONObject): List<Operation> {
        val out = ArrayList<Operation>()
        val paths = spec.optJSONObject("paths") ?: return out
        for (path in paths.keys().asSequence().sorted()) {
            val item = paths.optJSONObject(path) ?: continue
            for (method in METHODS) {
                val node = item.optJSONObject(method) ?: continue
                val id = node.optString("operationId").ifBlank { method.uppercase() + " " + path }
                out.add(Operation(id, method.uppercase(), path, node, item.optJSONArray("parameters")))
            }
        }
        return out
    }

    fun find(spec: JSONObject, id: String): Operation? {
        val all = operations(spec)
        return all.firstOrNull { it.id == id }
            ?: all.firstOrNull { it.id.equals(id, ignoreCase = true) }
            ?: all.firstOrNull { (it.method + " " + it.path).equals(id.trim(), ignoreCase = true) }
    }

    private fun summary(operation: Operation): String =
        operation.node.optString("summary").ifBlank { operation.node.optString("description").lineSequence().firstOrNull().orEmpty() }.trim()

    /** `[{id, method, path, summary}]`, narrowed to the ones whose words contain every word of [query]. */
    fun listing(spec: JSONObject, query: String?): JSONArray {
        val words = query.orEmpty().lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        val out = JSONArray()
        for (operation in operations(spec)) {
            val about = summary(operation)
            val text = (operation.id + " " + operation.method + " " + operation.path + " " + about + " " +
                operation.node.optJSONArray("tags")?.join(" ").orEmpty()).lowercase()
            if (words.any { it !in text }) continue
            out.put(JSONObject().put("id", operation.id).put("method", operation.method).put("path", operation.path).put("summary", about))
        }
        return out
    }

    /** What an operation takes and returns, with the schemas it refers to put in place (to a limited depth). */
    fun describe(spec: JSONObject, operation: Operation): JSONObject {
        val out = JSONObject().put("id", operation.id).put("method", operation.method).put("path", operation.path)
        operation.node.optString("summary").takeIf { it.isNotBlank() }?.let { out.put("summary", it) }
        operation.node.optString("description").takeIf { it.isNotBlank() }?.let { out.put("description", it) }
        val params = JSONArray()
        for (parameter in parameters(spec, operation)) {
            if (parameter.optString("in") == "body") continue
            val row = JSONObject().put("name", parameter.optString("name")).put("in", parameter.optString("in"))
            if (parameter.optBoolean("required") || parameter.optString("in") == "path") row.put("required", true)
            parameter.optString("description").takeIf { it.isNotBlank() }?.let { row.put("description", it) }
            val schema = parameter.optJSONObject("schema") ?: JSONObject().apply {
                // Swagger 2.0 keeps the type on the parameter itself.
                listOf("type", "format", "enum", "items", "default").forEach { key -> parameter.opt(key)?.let { put(key, it) } }
            }
            row.put("schema", inline(spec, schema, 0, HashSet()))
            params.put(row)
        }
        if (params.length() > 0) out.put("parameters", params)
        body(spec, operation)?.let { (type, schema) ->
            out.put("body", JSONObject().put("contentType", type).put("schema", inline(spec, schema, 0, HashSet())))
        }
        operation.node.optJSONObject("responses")?.let { responses ->
            val brief = JSONObject()
            responses.keys().asSequence().sorted().forEach { code ->
                val response = resolve(spec, responses.optJSONObject(code)) ?: return@forEach
                val row = JSONObject().put("description", response.optString("description"))
                (response.optJSONObject("content")?.let { content -> content.optJSONObject("application/json") ?: content.keys().asSequence().firstOrNull()?.let { content.optJSONObject(it) } }
                    ?.optJSONObject("schema") ?: response.optJSONObject("schema"))
                    ?.takeIf { code.startsWith("2") }
                    ?.let { row.put("schema", inline(spec, it, 0, HashSet(), RESPONSE_DEPTH)) }
                brief.put(code, row)
            }
            if (brief.length() > 0) out.put("responses", brief)
        }
        return out
    }

    /** The parameters of the operation over the ones of its path (the operation's win by name and place). */
    fun parameters(spec: JSONObject, operation: Operation): List<JSONObject> {
        val byKey = LinkedHashMap<String, JSONObject>()
        fun take(list: JSONArray?) {
            for (i in 0 until (list?.length() ?: 0)) {
                val parameter = resolve(spec, list!!.optJSONObject(i)) ?: continue
                byKey[parameter.optString("in") + ":" + parameter.optString("name")] = parameter
            }
        }
        take(operation.shared)
        take(operation.node.optJSONArray("parameters"))
        return byKey.values.toList()
    }

    /** The type and schema of the operation's body: JSON first, a form next, else whatever comes first. */
    fun body(spec: JSONObject, operation: Operation): Pair<String, JSONObject>? {
        resolve(spec, operation.node.optJSONObject("requestBody"))?.optJSONObject("content")?.let { content ->
            val type = listOf("application/json", "application/x-www-form-urlencoded", "multipart/form-data").firstOrNull { content.has(it) }
                ?: content.keys().asSequence().firstOrNull { it.contains("json") } ?: content.keys().asSequence().firstOrNull() ?: return null
            return type to (content.optJSONObject(type)?.optJSONObject("schema") ?: JSONObject())
        }
        val swaggerBody = parameters(spec, operation).firstOrNull { it.optString("in") == "body" } ?: return null
        return "application/json" to (swaggerBody.optJSONObject("schema") ?: JSONObject())
    }

    private const val DEPTH = 6
    private const val RESPONSE_DEPTH = 3

    private fun resolve(spec: JSONObject, node: JSONObject?): JSONObject? {
        var current = node ?: return null
        var hops = 0
        while (current.has("\$ref") && hops++ < 10) current = pointer(spec, current.getString("\$ref")) ?: return current
        return current
    }

    private fun pointer(spec: JSONObject, ref: String): JSONObject? {
        if (!ref.startsWith("#/")) return null
        var node: Any? = spec
        for (raw in ref.removePrefix("#/").split('/')) {
            val key = raw.replace("~1", "/").replace("~0", "~")
            node = (node as? JSONObject)?.opt(key) ?: return null
        }
        return node as? JSONObject
    }

    /** [schema] with its references put in place; a schema met again on the way, or deeper than [limit], stays a name. */
    private fun inline(spec: JSONObject, schema: JSONObject, depth: Int, seen: HashSet<String>, limit: Int = DEPTH): JSONObject {
        val ref = schema.optString("\$ref").ifBlank { null }
        if (ref != null) {
            val name = ref.substringAfterLast('/')
            if (ref in seen || depth >= limit) return JSONObject().put("\$ref", name)
            val target = pointer(spec, ref) ?: return JSONObject().put("\$ref", name)
            return inline(spec, target, depth + 1, HashSet(seen).apply { add(ref) }, limit)
        }
        val out = JSONObject()
        for (key in schema.keys()) {
            if (key in SKIPPED) continue
            when (val value = schema.get(key)) {
                is JSONObject -> out.put(key, if (key == "properties" || key == "patternProperties") {
                    JSONObject().also { props -> value.keys().forEach { name -> value.optJSONObject(name)?.let { props.put(name, inline(spec, it, depth + 1, seen, limit)) } } }
                } else inline(spec, value, depth + 1, seen, limit))
                is JSONArray -> out.put(key, JSONArray().also { list ->
                    for (i in 0 until value.length()) {
                        val item = value.get(i)
                        list.put(if (item is JSONObject) inline(spec, item, depth + 1, seen, limit) else item)
                    }
                })
                else -> out.put(key, value)
            }
        }
        return out
    }

    private val SKIPPED = setOf("example", "examples", "xml", "externalDocs")
}

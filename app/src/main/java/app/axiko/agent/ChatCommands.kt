package app.axiko.agent

import app.axiko.core.I18n
import app.axiko.core.Workspace
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Locale

/** A shared registry for slash commands in both chat surfaces. User commands expand plain-text prompts. */
internal object ChatCommands {
    private val registry = ChatCommandRegistry(
        settings = { File(Workspace.state, "chat-commands.json") },
        modules = { if (Workspace.safeMode) null else File(Workspace.root, "modules") },
    )

    fun register(args: JSONObject, agentId: String): JSONObject = registry.register(args, agentId)

    fun list(): JSONArray = registry.list()

    fun manage(args: JSONArray): JSONObject = registry.manage(
        args.getString(0), args.getBoolean(1), if (args.isNull(2)) null else args.optString(2).takeIf { it.isNotBlank() },
        args.opt(3) as? String,
    )

    fun call(operation: String, args: JSONArray, chat: Conversation): Any? {
        val name = args.optString(0)
        val argument = args.optString(1)
        return when (operation.substringAfterLast('.')) {
            "list" -> list()
            "suggest" -> suggest(name, argument, chat)
            "manage" -> manage(args)
            "resolve" -> registry.resolve(name, argument)
            "prompt" -> registry.resolve(name, argument).optString("prompt").takeIf { it.isNotBlank() }
            "tools" -> tools(chat, name)
            "context" -> chat.commandContext()
            "usage" -> Usage.session(chat)
            else -> throw IllegalArgumentException("Команда не найдена")
        }
    }

    private fun suggest(name: String, query: String, chat: Conversation): JSONArray {
        if (!registry.available(name)) return JSONArray()
        val term = query.take(160).trim()
        if (!registry.factoryEnabled(name)) return registry.suggest(name, term)
        val items = when (name) {
            "help" -> objects(registry.list()).filter {
                it.optBoolean("enabled") && it.optBoolean("available", true) &&
                    it.getString("name").contains(term.removePrefix("/"), ignoreCase = true)
            }.map {
                CommandSuggestion(it.getString("name"), "/" + it.getString("name"), it.getString("description")).json()
            }
            "agent" -> Agent.ids().asSequence().map { id -> id to Agent.spec(id).title }.filter { (id, title) ->
                id.contains(term, ignoreCase = true) || title.contains(term, ignoreCase = true)
            }.map { (id, title) -> CommandSuggestion(id, title).json() }
            "tools" -> objects(tools(chat, term)).map {
                CommandSuggestion(it.getString("name"), it.getString("name"), it.getString("description")).json()
            }
            "chats" -> chats(term)
            "note" -> sequenceOf("Итоги этой сессии", "План следующих шагов", "Список задач")
                .map(I18n::t).filter { it.contains(term, ignoreCase = true) }.map { CommandSuggestion(it, it).json() }
            "summarize" -> sequenceOf("Решения и договорённости", "Открытые вопросы", "Следующие шаги")
                .map(I18n::t).filter { it.contains(term, ignoreCase = true) }.map { CommandSuggestion(it, it).json() }
            "goal" -> sequenceOf("status" to "Посмотреть цель", "pause" to "Поставить работу на паузу",
                "resume" to "Продолжить работу", "clear" to "Убрать цель")
                .filter { (action, description) -> action.startsWith(term, true) || I18n.t(description).contains(term, true) }
                .map { (action, description) -> CommandSuggestion(action, action, description).json() }
            else -> return registry.suggest(name, term)
        }
        return JSONArray(items.take(12).toList())
    }

    private fun chats(query: String): Sequence<JSONObject> {
        val matches = if (query.length >= 2) {
            objects(ChatNavigation.search(query))
        } else {
            Agent.ids().asSequence().flatMap { agent ->
                objects(Threads.list(agent)).filter {
                    it.optString("title").contains(query, ignoreCase = true)
                }.map {
                    it.put("agent", agent).put("agentTitle", Agent.spec(agent).title)
                }
            }.sortedByDescending { it.optLong("time") }
        }
        return matches.filter {
            ChatNavigation.roomExists(it.getString("agent"), it.getString("id"))
        }.map {
            val title = it.optString("title").ifBlank { it.getString("id") }
            CommandSuggestion(title, title, it.optString("agentTitle")).json()
                .put("agent", it.getString("agent")).put("thread", it.getString("id"))
        }
    }

    private fun tools(chat: Conversation, query: String): JSONArray {
        val term = query.take(160).trim()
        return JSONArray(objects(chat.commandTools()).mapNotNull { schema ->
            val function = schema.optJSONObject("function") ?: return@mapNotNull null
            val name = function.optString("name")
            val description = function.optString("description")
            if (!name.contains(term, ignoreCase = true) && !description.contains(term, ignoreCase = true)) {
                return@mapNotNull null
            }
            JSONObject().put("name", name).put("description", description)
                .put("parameters", function.optJSONObject("parameters") ?: JSONObject())
        }.toList())
    }
}

internal class ChatCommandRegistry(
    private val settings: () -> File,
    private val modules: () -> File?,
) {
    private enum class Source(val key: String) {
        BUILTIN("builtin"), AGENT("agent"), MODULE("module")
    }

    private data class Entry(
        val name: String,
        val description: String,
        val argument: String? = null,
        val suggests: Boolean = false,
        val enabled: Boolean = true,
        val source: Source = Source.BUILTIN,
        val agent: String? = null,
        val module: String? = null,
        val moduleTitle: String? = null,
        val prompt: String? = null,
        val path: String? = null,
        val choices: List<CommandSuggestion> = emptyList(),
        val reason: String? = null,
    ) {
        val action: String
            get() = when {
                source == Source.BUILTIN -> "builtin"
                path != null -> "open"
                else -> "prompt"
            }

        val model: Boolean
            get() = prompt != null || name in setOf("note", "summarize", "compact", "goal")

        fun metadata(): JSONObject = JSONObject()
            .put("name", name).put("description", description).put("argument", argument)
            .put("suggestions", suggests || choices.isNotEmpty()).put("builtin", source == Source.BUILTIN)
            .put("enabled", enabled).put("available", reason == null).put("reason", reason)
            .put("model", model).put("source", source.key).put("action", action)
            .put("agent", agent).put("module", module).put("moduleTitle", moduleTitle)

        fun stored(): JSONObject = JSONObject()
            .put("name", name).put("description", description).put("argument", argument)
            .put("enabled", enabled).put("agent", agent).put("prompt", prompt)
            .put("suggestions", JSONArray(choices.map(CommandSuggestion::json)))
    }

    @Synchronized
    fun list(): JSONArray = JSONArray(entries(readable()).map(Entry::metadata))

    @Synchronized
    fun available(name: String): Boolean {
        val state = readable()
        if (name in RESERVED && state.optJSONObject("disabledBuiltins")?.optBoolean(name) != true) return true
        return entries(state).any { it.name == name && it.enabled && it.reason == null }
    }

    @Synchronized
    fun factoryEnabled(name: String): Boolean =
        name in RESERVED && readable().optJSONObject("disabledBuiltins")?.optBoolean(name) != true

    @Synchronized
    fun suggest(name: String, query: String): JSONArray {
        val entry = entries(readable()).firstOrNull { it.name == name && it.enabled && it.reason == null }
            ?: return JSONArray()
        return JSONArray(entry.choices.filter {
            it.value.contains(query, ignoreCase = true) || it.label.contains(query, ignoreCase = true)
        }.take(12).map(CommandSuggestion::json))
    }

    @Synchronized
    fun register(args: JSONObject, agentId: String): JSONObject {
        val entry = promptEntry(args, Source.AGENT, agent = agentId)
        require(entry.name !in RESERVED) { "Это имя зарезервировано заводской командой" }
        val state = read()
        val custom = customEntries(state)
        val existing = custom.firstOrNull { it.name == entry.name }
        if (existing != null && existing.copy(enabled = true) == entry) return existing.metadata()
        require(existing == null || existing.agent == agentId) { "Команда с таким именем уже существует" }
        require(existing != null || moduleEntries().none { it.name == entry.name }) { "Команда с таким именем уже существует" }
        require(existing != null || custom.size < MAX_CUSTOM) { "Достигнут лимит пользовательских команд" }
        val saved = entry.copy(enabled = existing?.enabled ?: true)
        writeCustom(state, custom.filterNot { it.name == saved.name } + saved)
        return saved.metadata()
    }

    @Synchronized
    fun manage(name: String, enabled: Boolean, module: String? = null, source: String? = null): JSONObject {
        val state = read()
        val matching = entries(state).filter { it.name == normalizeName(name) }
        val entry = if (source != null) matching.firstOrNull { it.source.key == source && it.module == module }
        else if (module == null) matching.firstOrNull { it.module == null } ?: matching.singleOrNull()
        else matching.firstOrNull { it.module == module }
        requireNotNull(entry) { "Команда не найдена" }
        when (entry.source) {
            Source.BUILTIN -> configure(state, "disabledBuiltins", entry.name, enabled)
            Source.AGENT -> writeCustom(state, customEntries(state).map {
                if (it.name == entry.name) it.copy(enabled = enabled) else it
            })
            Source.MODULE -> configure(state, "disabledModules", entry.module + "/" + entry.name, enabled)
        }
        return entries(state).first { it.name == entry.name && it.module == entry.module && it.source == entry.source }.metadata()
    }

    private fun configure(state: JSONObject, group: String, key: String, enabled: Boolean) {
        val disabled = state.optJSONObject(group) ?: JSONObject().also { state.put(group, it) }
        if (enabled) disabled.remove(key) else disabled.put(key, true)
        writeChatState(settings(), state)
    }

    @Synchronized
    fun resolve(name: String, argument: String): JSONObject {
        val matching = entries(readable()).filter { it.name == normalizeName(name) }
        require(matching.isNotEmpty()) { "Команда не найдена" }
        val entry = matching.firstOrNull { it.enabled && it.reason == null }
            ?: throw IllegalArgumentException(matching.firstNotNullOfOrNull { it.reason } ?: "Команда отключена")
        val result = JSONObject().put("name", entry.name).put("action", entry.action).put("path", entry.path)
        entry.prompt?.let { template ->
            val replaced = template.length - template.replace(INPUT, "").length
            val size = template.length - replaced + (replaced / INPUT.length).toLong() * argument.length
            require(size <= MAX_EXPANDED) { "Аргумент команды слишком длинный" }
            result.put("prompt", template.replace(INPUT, argument))
        }
        return result
    }

    private fun entries(state: JSONObject): List<Entry> {
        val disabledBuiltins = state.optJSONObject("disabledBuiltins")
        val builtins = BUILTINS.map { it.copy(enabled = disabledBuiltins?.optBoolean(it.name) != true) }
        val factoryNames = builtins.filter { it.enabled }.mapTo(HashSet()) { it.name }
        val custom = customEntries(state).map {
            it.copy(reason = FACTORY_CONFLICT.takeIf { _ -> it.enabled && it.name in factoryNames })
        }
        val customNames = custom.filter { it.enabled && it.reason == null }.mapTo(HashSet()) { it.name }
        val disabled = state.optJSONObject("disabledModules")
        val installed = moduleEntries().map {
            it.copy(enabled = disabled?.optBoolean(it.module + "/" + it.name) != true)
        }
        val countByName = installed.filter { it.enabled }.groupingBy { it.name }.eachCount()
        val checked = installed.map {
            val reason = when {
                !it.enabled -> null
                it.name in factoryNames -> FACTORY_CONFLICT
                it.name in customNames -> "Это имя уже занято локальной командой"
                (countByName[it.name] ?: 0) > 1 -> "Эту команду объявили несколько модулей"
                else -> null
            }
            it.copy(reason = reason)
        }
        return builtins + (custom + checked).sortedBy { it.name }
    }

    private fun read(): JSONObject {
        val file = settings()
        return if (file.exists()) JSONObject(file.readText()) else JSONObject()
    }

    private fun readable(): JSONObject = runCatching { read() }.getOrElse { JSONObject() }

    private fun writeCustom(state: JSONObject, entries: List<Entry>) =
        writeChatState(settings(), state.put("custom", JSONArray(entries.map(Entry::stored))))

    private fun customEntries(state: JSONObject): List<Entry> = objects(state.optJSONArray("custom")).mapNotNull {
        runCatching {
            val agent = it.getString("agent")
            require(agent.isNotBlank())
            promptEntry(it, Source.AGENT, agent = agent).copy(enabled = it.optBoolean("enabled", true))
        }.getOrNull()
    }.take(MAX_CUSTOM).toList()

    private fun moduleEntries(): List<Entry> {
        val base = modules()?.canonicalFile ?: return emptyList()
        return base.listFiles().orEmpty().sortedBy(File::getName).flatMap { directory ->
            runCatching {
                val id = directory.name
                require(MODULE_NAME.matches(id) && directory.canonicalFile == directory && directory.isDirectory)
                val file = File(directory, "module.json")
                require(file.canonicalFile == file && file.isFile && file.length() <= MAX_MANIFEST)
                val manifest = JSONObject(file.readText())
                require(manifest.optString("id") == id)
                val title = manifest.optString("title").trim().take(160).ifBlank { id }
                objects(manifest.optJSONArray("chatCommands")).take(MAX_MODULE_COMMANDS).mapNotNull { command ->
                    runCatching { moduleEntry(command, id, directory, manifest).copy(moduleTitle = title) }.getOrNull()
                }.groupBy { it.name }.values.mapNotNull { it.singleOrNull() }
            }.getOrDefault(emptyList())
        }
    }

    private fun moduleEntry(value: JSONObject, id: String, directory: File, manifest: JSONObject): Entry =
        when (value.optString("action")) {
            "open" -> {
                val ownPrefix = "modules/" + id + "/"
                val path = (string(value, "path", 240) ?: string(manifest, "entry", 240))?.removePrefix(ownPrefix)
                require(path != null && path.substringAfterLast('.', "").lowercase(Locale.ROOT) in HTML_EXTENSIONS)
                require(path.split('/').all { it.isNotBlank() && it != "." && it != ".." && PATH_COMPONENT.matches(it) })
                val screen = File(directory, path)
                require(screen.canonicalFile == screen && screen.isFile)
                Entry(commandName(value), description(value), source = Source.MODULE, module = id,
                    path = ownPrefix + path)
            }
            "prompt" -> promptEntry(value, Source.MODULE, module = id)
            else -> throw IllegalArgumentException("Неизвестное действие команды")
        }

    private fun promptEntry(value: JSONObject, source: Source, agent: String? = null, module: String? = null): Entry {
        val name = commandName(value)
        val description = description(value)
        val prompt = requireNotNull(string(value, "prompt", MAX_TEMPLATE)) { "Нужен текст команды" }
        val takesInput = prompt.contains(INPUT)
        val argument = string(value, "argument", 100)
        val suggestions = value.optJSONArray("suggestions")
        require(!value.has("suggestions") || suggestions != null) { "Некорректные подсказки команды" }
        require((suggestions?.length() ?: 0) <= MAX_CHOICES) { "Слишком много подсказок команды" }
        val choices = if (suggestions == null) emptyList() else (0 until suggestions.length()).map { position ->
            val item = suggestions.getJSONObject(position)
            val input = requireNotNull(string(item, "value", 160)) { "Подсказке нужно значение" }
            require('\n' !in input && '\r' !in input) { "Значение подсказки должно быть одной строкой" }
            CommandSuggestion(input, string(item, "label", 100) ?: input, string(item, "description", 160))
        }.distinctBy { it.value }
        require(takesInput || (argument == null && choices.isEmpty())) { "Для параметра нужен шаблон {{input}}" }
        return Entry(name, description, if (takesInput) argument ?: "<текст>" else null,
            source = source, agent = agent, module = module, prompt = prompt, choices = choices)
    }

    private fun description(value: JSONObject): String =
        requireNotNull(string(value, "description", 160)) { "Нужно описание команды" }

    private fun commandName(value: JSONObject): String {
        val name = normalizeName(string(value, "name", 33).orEmpty())
        require(NAME.matches(name)) { "Имя команды должно содержать латинские буквы, цифры или дефис" }
        return name
    }

    private fun string(value: JSONObject, key: String, limit: Int): String? {
        if (!value.has(key) || value.isNull(key)) return null
        val text = (value.opt(key) as? String)?.trim()
        require(text != null && text.length <= limit && '\u0000' !in text) { "Некорректное поле команды: " + key }
        return text.takeIf { it.isNotEmpty() }
    }

    companion object {
        private const val INPUT = "{{input}}"
        private const val MAX_CUSTOM = 64
        private const val MAX_MODULE_COMMANDS = 16
        private const val MAX_MANIFEST = 128L * 1024
        private const val MAX_TEMPLATE = 4_000
        private const val MAX_EXPANDED = 12_000
        private const val MAX_CHOICES = 16
        private const val FACTORY_CONFLICT = "Это имя занято включённой заводской командой"
        private val NAME = Regex("[a-z][a-z0-9-]{0,31}")
        private val MODULE_NAME = Regex("[a-z0-9][a-z0-9._-]{0,127}")
        private val HTML_EXTENSIONS = setOf("html", "htm")
        private val PATH_COMPONENT = Regex("[\\p{L}\\p{N}_. -]+")

        private val BUILTINS = listOf(
            Entry("help", "Справка по командам", "[команда]", suggests = true),
            Entry("new", "Начать новую сессию"),
            Entry("chats", "Найти или открыть сохранённую сессию", "[поиск]", suggests = true),
            Entry("find", "Найти текст в текущей сессии", "[текст]"),
            Entry("agent", "Выбрать агента для чата", "[агент]", suggests = true),
            Entry("model", "Посмотреть или сменить модель"),
            Entry("stop", "Остановить текущий ответ"),
            Entry("retry", "Повторить последний неудачный запрос"),
            Entry("queue", "Посмотреть очередь сообщений"),
            Entry("attach", "Прикрепить файл, фото или снимок с камеры"),
            Entry("changes", "Посмотреть изменения агента"),
            Entry("tools", "Посмотреть инструменты чата", "[инструмент]", suggests = true),
            Entry("context", "Посмотреть размер контекста и историю сжатия"),
            Entry("usage", "Посмотреть расход токенов и стоимость этой сессии"),
            Entry("summarize", "Собрать сводку разговора", "[акцент]", suggests = true),
            Entry("compact", "Сжать контекст модели, сохранив историю"),
            Entry("goal", "Управлять закреплённой целью", "[цель или действие]", suggests = true),
            Entry("plan", "Посмотреть план работы"),
            Entry("tasks", "Посмотреть работу агента и субагентов"),
            Entry("note", "Создать заметку с помощью агента", "[тема]", suggests = true),
            Entry("links", "Собрать ссылки из текущей сессии"),
            Entry("files", "Посмотреть файлы из текущей сессии"),
        )
        private val RESERVED = BUILTINS.mapTo(HashSet()) { it.name }

        private fun normalizeName(name: String): String = name.trim().removePrefix("/").lowercase(Locale.ROOT)
    }
}

private data class CommandSuggestion(val value: String, val label: String, val description: String? = null) {
    fun json(): JSONObject = JSONObject().put("value", value).put("label", label).put("description", description)
}

private fun objects(array: JSONArray?): Sequence<JSONObject> =
    if (array == null) emptySequence() else (0 until array.length()).asSequence().mapNotNull(array::optJSONObject)

internal fun writeChatState(file: File, json: JSONObject) = writeChatState(file, json.toString())

internal fun writeChatState(file: File, json: String, sync: Boolean = true) {
    val dir = requireNotNull(file.parentFile)
    require(dir.isDirectory || dir.mkdirs())
    val temporary = File.createTempFile(file.name, ".tmp", dir)
    try {
        FileOutputStream(temporary).use { output ->
            output.write(json.toByteArray(Charsets.UTF_8))
            if (sync) output.fd.sync()
        }
        try {
            Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary.toPath(), file.toPath(), REPLACE_EXISTING)
        }
    } finally {
        temporary.delete()
    }
}

package app.axiko.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.UUID

internal object ScreenSuspicions {
    internal data class FactoryObservation(
        val path: String,
        val previous: String?,
        val incoming: String,
        val preservedLocalEdit: Boolean,
    )

    /** [base] is the factory version the local copy last matched, when the app kept it. */
    internal data class MergeInput(val local: String, val factory: String, val diff: String, val base: String? = null)

    /** The screens this feature began with: an install that has no record of what it has seen has seen these. */
    internal val firstScreens = setOf(
        "ui/settings/index.html", "ui/home/index.html", "ui/chat/index.html", "ui/nav/index.html", "ui/assistant/index.html",
    )

    // Only these system files can be compared or restored through this feature: the screens, the
    // interface kit, what the agent reads about the app, the library and the tools. A copy of one
    // that the owner or the agent has changed is kept through updates, so what a new version adds
    // to it would be lost without a word. The menu (ui/nav.json) is not here: Workspace merges it.
    // The agent's own memory (agent/memory.md) is not a system file.
    internal val titles = linkedMapOf(
        "ui/settings/index.html" to "Настройки",
        "ui/home/index.html" to "Главная",
        "ui/chat/index.html" to "Чат",
        "ui/nav/index.html" to "Навигация",
        "ui/assistant/index.html" to "Экран ассистента",
        "ui/tasks/index.html" to "Задачи",
        "ui/routines/index.html" to "Рутины",
        "ui/history/index.html" to "История",
        "ui/artifacts/index.html" to "Артефакты",
        "ui/store/index.html" to "Магазин",
        "ui/kit/kit.js" to "Набор интерфейса: скрипт",
        "ui/kit/kit.css" to "Набор интерфейса: стили",
        "ui/kit/chat-rich.js" to "Карточки чата",
        "ui/kit/chat-commands.js" to "Команды чата",
        "ui/kit/chat-work.js" to "Ход работы в чате",
        "ui/i18n/en.json" to "Английский перевод интерфейса",
        "agent/system.md" to "Инструкция агента",
        "agent/handbook.md" to "Справочник агента",
        "agent/api.md" to "Справка агента по API",
        "lib/axiko.js" to "Библиотека Axiko",
        "lib/boot.js" to "Запуск рабочей папки",
        "lib/routines.js" to "Логика рутин",
        "lib/ai.js" to "Библиотека моделей",
        "lib/base.js" to "Библиотека базы знаний",
        "lib/memory.js" to "Библиотека памяти",
        "tools/routine_set.js" to "Инструмент routine_set",
        "tools/routine_list.js" to "Инструмент routine_list",
        "tools/web_read.js" to "Инструмент web_read",
        "tools/web_search.js" to "Инструмент web_search",
        "tools/memory_save.js" to "Инструмент memory_save",
        "tools/memory_search.js" to "Инструмент memory_search",
        "tools/memory_forget.js" to "Инструмент memory_forget",
        "tools/base_add.js" to "Инструмент base_add",
        "tools/base_find.js" to "Инструмент base_find",
        "tools/module_check.js" to "Инструмент module_check",
    )

    internal fun workingFile(root: File, path: String): File {
        require(path in titles) { "Неизвестный системный экран." }
        val base = File(root.absoluteFile.parentFile!!.canonicalFile, root.name)
        val file = File(base, path)
        require(root.canonicalFile == base && file.canonicalFile == file &&
            (!Files.exists(file.toPath(), NOFOLLOW_LINKS) || Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))) {
            "Экран должен быть файлом в рабочей папке."
        }
        return file
    }

    private fun store(context: Context) = ScreenSuspicionStore(
        Workspace.root,
        File(Workspace.state, "screen-suspicions.json"),
        { path -> Workspace.factoryBytes(context, path) },
        { title -> Workspace.snapshot("Перед восстановлением экрана «$title»") },
        bases(),
    )

    /** The factory version of every system file its local copy last matched: the base a later merge starts from. */
    fun bases() = File(Workspace.state, "factory-base")

    /** Keeps [bytes] as the base of [path] after the local copy has taken this factory version. */
    fun keepBase(path: String, bytes: ByteArray) = ScreenSuspicionStore.keepBase(bases(), path, bytes)

    fun observe(context: Context, observations: List<FactoryObservation>, hasLegacyManifest: Boolean) =
        synchronized(Workspace) { store(context).observe(observations, hasLegacyManifest) }

    fun state(context: Context): JSONObject =
        synchronized(Workspace) { store(context).state() }

    fun compare(context: Context, path: String): JSONObject =
        synchronized(Workspace) { store(context).compare(path) }

    fun dismiss(context: Context, path: String, revision: String): JSONObject =
        synchronized(Workspace) { store(context).dismiss(path, revision) }

    fun restore(context: Context, path: String, revision: String): JSONObject =
        synchronized(Workspace) { store(context).restore(path, revision) }

    fun mergeInput(context: Context, path: String, revision: String): MergeInput =
        synchronized(Workspace) { store(context).mergeInput(path, revision) }

    fun applyMerged(context: Context, path: String, revision: String, merged: String): JSONObject =
        synchronized(Workspace) { store(context).applyMerged(path, revision, merged) }
}

/** Stored independently of the editable workspace and its code-only history. */
internal class ScreenSuspicionStore(
    private val root: File,
    private val metadata: File,
    private val factory: (String) -> ByteArray,
    private val beforeWrite: (String) -> Unit,
    private val bases: File? = null,
) {
    private data class Records(
        val findings: MutableMap<String, String> = linkedMapOf(),
        val dismissed: MutableMap<String, String> = linkedMapOf(),
        var generation: String = "",
        /** The files this install has been watched for: one marked later is compared the first time it is met. */
        val seen: MutableSet<String> = linkedSetOf(),
    )

    private data class Screen(
        val path: String,
        val title: String,
        val file: File,
        val localSha: String?,
        val factoryBytes: ByteArray,
        val factoryVersion: String,
    ) {
        val revision: String get() = "$factoryVersion:" + (localSha ?: "missing")
        val matchesFactory: Boolean get() = localSha == digest(factoryBytes, "SHA-256")

        fun json() = JSONObject().put("path", path).put("title", title).put("revision", revision)

        fun texts(): Pair<String?, String> {
            val localBytes = if (localSha == null) null else {
                require(file.length() <= DeskFiles.MAX_BYTES) { "Файл слишком большой для сравнения." }
                file.inputStream().use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        require(output.size() + count <= DeskFiles.MAX_BYTES) { "Файл слишком большой для сравнения." }
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }.also { require(digest(it, "SHA-256") == localSha) { STALE } }
            }
            return localBytes?.decodeToString() to factoryBytes.decodeToString()
        }
    }

    fun observe(observations: List<ScreenSuspicions.FactoryObservation>, hasLegacyManifest: Boolean) {
        val stored = read()
        val previous = stored ?: Records()
        val next = Records(previous.findings.toMutableMap(), previous.dismissed.toMutableMap(), previous.generation, previous.seen.toMutableSet())
        val firstAdoption = stored == null && hasLegacyManifest
        var added = false
        for (observation in observations) {
            val (path, oldFactory, newFactory, differs) = observation
            require(path in ScreenSuspicions.titles)
            if (next.dismissed[path] != newFactory) next.dismissed.remove(path)
            val factoryChanged = oldFactory != null && oldFactory != newFactory
            // A file marked since this install was last looked at: updates may have passed over its local edit already.
            val firstSight = hasLegacyManifest && next.seen.add(path)
            if (!differs || next.dismissed[path] == newFactory) {
                next.findings.remove(path)
            } else if (firstAdoption || factoryChanged || firstSight) {
                if (next.findings.put(path, newFactory) != newFactory) added = true
            }
            next.seen.add(path)
        }
        if (added) next.generation = UUID.randomUUID().toString()
        if (next != stored) write(next)
    }

    fun state(): JSONObject {
        val records = read() ?: Records()
        val entries = JSONArray()
        var resolved = false
        for (path in ScreenSuspicions.titles.keys) {
            val known = records.findings[path] ?: continue
            val screen = runCatching { screen(path) }.getOrNull() ?: continue
            if (screen.matchesFactory || screen.factoryVersion != known) {
                records.findings.remove(path)
                resolved = true
            } else entries.put(screen.json())
        }
        if (resolved) write(records)
        return JSONObject().put("entries", entries).put("generation", records.generation)
    }

    fun compare(path: String): JSONObject {
        val screen = pending(path)
        val diff = if (screen.file.length() > DeskFiles.MAX_BYTES) "Файл слишком большой для сравнения."
        else screen.texts().let { (local, factory) -> Workspace.unified(local, factory) }
        return screen.json().put("diff", diff)
    }

    fun dismiss(path: String, revision: String): JSONObject {
        val records = read() ?: Records()
        val screen = pending(path, records).also { require(it.revision == revision) { STALE } }
        resolve(records, screen)
        return state()
    }

    fun restore(path: String, revision: String): JSONObject = replace(path, revision) { it.factoryBytes }

    fun mergeInput(path: String, revision: String): ScreenSuspicions.MergeInput {
        val screen = pending(path).also { require(it.revision == revision) { STALE } }
        val (local, factory) = screen.texts()
        val base = bases?.let { File(it, path) }?.takeIf { it.isFile && it.length() <= DeskFiles.MAX_BYTES }
            ?.let { runCatching { it.readText() }.getOrNull() }
            ?.takeIf { it != factory }
        return ScreenSuspicions.MergeInput(local.orEmpty(), factory, Workspace.unified(local, factory), base)
    }

    fun applyMerged(path: String, revision: String, merged: String): JSONObject {
        val bytes = merged.toByteArray(Charsets.UTF_8)
        require(merged.isNotBlank() && '\u0000' !in merged && bytes.size <= DeskFiles.MAX_BYTES) {
            "Проверьте размер и текст восстановленного экрана."
        }
        return replace(path, revision) { bytes }
    }

    private fun replace(path: String, revision: String, replacement: (Screen) -> ByteArray): JSONObject {
        val records = read() ?: Records()
        val screen = pending(path, records).also { require(it.revision == revision) { STALE } }
        beforeWrite(screen.title)
        writeAtomically(screen.file, replacement(screen)) {
            require(screen(path).revision == revision) { STALE }
        }
        resolve(records, screen)
        return state()
    }

    /** Restored, merged or dismissed: the local copy now answers this factory version, which a later merge starts from. */
    private fun resolve(records: Records, screen: Screen) {
        records.findings.remove(screen.path)
        records.dismissed[screen.path] = screen.factoryVersion
        write(records)
        bases?.let { runCatching { keepBase(it, screen.path, screen.factoryBytes) } }
    }

    private fun pending(path: String, records: Records = read() ?: Records()): Screen {
        val screen = screen(path)
        require(records.findings[path] == screen.factoryVersion && !screen.matchesFactory) {
            "Подозрение больше не актуально."
        }
        return screen
    }

    private fun screen(path: String): Screen {
        val title = requireNotNull(ScreenSuspicions.titles[path]) { "Неизвестный системный экран." }
        val local = ScreenSuspicions.workingFile(root, path)
        val localSha = local.takeIf { it.isFile }?.let { file ->
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(65_536)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            hex(digest.digest())
        }
        val incoming = factory(path)
        require(incoming.size <= DeskFiles.MAX_BYTES) { "Заводской экран слишком большой для сравнения." }
        return Screen(path, title, local, localSha, incoming, digest(incoming, "SHA-1"))
    }

    private fun read(): Records? {
        if (!metadata.isFile) return null
        val json = runCatching { JSONObject(metadata.readText()) }.getOrNull() ?: return null
        fun map(key: String): MutableMap<String, String> {
            val values = json.optJSONObject(key) ?: return linkedMapOf()
            return ScreenSuspicions.titles.keys.mapNotNull { path ->
                values.optString(path).takeIf { it.isNotBlank() }?.let { path to it }
            }.toMap(linkedMapOf())
        }
        val seen = json.optJSONArray("seen")?.let { list -> (0 until list.length()).map { list.optString(it) } }
            ?: ScreenSuspicions.firstScreens
        return Records(map("findings"), map("dismissed"), json.optString("generation"), seen.filterTo(linkedSetOf()) { it in ScreenSuspicions.titles })
    }

    private fun write(records: Records) = writeAtomically(
        metadata,
        JSONObject().put("findings", JSONObject(records.findings))
            .put("dismissed", JSONObject(records.dismissed))
            .put("seen", JSONArray(records.seen))
            .put("generation", records.generation).toString().toByteArray(Charsets.UTF_8),
    )

    private fun writeAtomically(target: File, bytes: ByteArray, beforeMove: () -> Unit = {}) {
        val parent = target.absoluteFile.parentFile!!
        require(parent.mkdirs() || parent.isDirectory) { "Не удалось подготовить папку экрана." }
        val temporary = File.createTempFile(".axiko-screen-", ".tmp", parent)
        try {
            FileOutputStream(temporary).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            beforeMove()
            try {
                Files.move(temporary.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (unsupported: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), target.toPath(), REPLACE_EXISTING)
            }
        } finally {
            temporary.delete()
        }
    }

    companion object {
        fun keepBase(bases: File, path: String, bytes: ByteArray) {
            require(path in ScreenSuspicions.titles)
            val file = File(bases, path)
            if (file.isFile && file.length() == bytes.size.toLong() && file.readBytes().contentEquals(bytes)) return
            file.parentFile?.mkdirs()
            val temporary = File(file.parentFile, file.name + ".tmp")
            temporary.writeBytes(bytes)
            require(temporary.renameTo(file) || (file.delete() && temporary.renameTo(file))) { "Не удалось сохранить базу экрана." }
        }

        private const val STALE = "Экран изменился после сравнения. Сравните версии заново."

        private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
        private fun digest(bytes: ByteArray, algorithm: String): String =
            hex(MessageDigest.getInstance(algorithm).digest(bytes))
    }
}

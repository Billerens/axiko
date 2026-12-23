package app.axiko.core

import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.provider.Settings
import app.axiko.App
import app.axiko.MainActivity
import app.axiko.R
import android.util.Base64
import app.axiko.agent.Agent
import app.axiko.agent.ChatCommands
import app.axiko.agent.ChatParticipants
import app.axiko.agent.ChatSearch
import app.axiko.agent.ChatWork
import app.axiko.agent.Inbox
import app.axiko.agent.Usage
import app.axiko.agent.Llm
import app.axiko.agent.LocalLlm
import app.axiko.agent.Mcp
import app.axiko.agent.Connections
import app.axiko.agent.Models
import app.axiko.agent.RoutineRequests
import app.axiko.agent.SpecializedModels
import app.axiko.agent.Tasks
import app.axiko.agent.Threads
import app.axiko.sense.Bubble
import app.axiko.sense.Dnd
import app.axiko.sense.Notices
import app.axiko.sense.OnScreenAssistant
import app.axiko.sense.Recorder
import app.axiko.sense.Screen
import app.axiko.sense.Widgets
import app.axiko.voice.Live
import app.axiko.voice.LocalTts
import app.axiko.voice.Stream
import app.axiko.voice.Stt
import app.axiko.voice.Tts
import app.axiko.voice.Wake
import app.axiko.store.StoreAgent
import app.axiko.update.AppUpdates
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Operations of the shell itself, reachable from pages (`axiko.native(...)`) and from scripts
 * (`host.native(...)`). They do not pass through workspace code, so the factory chat and the
 * recovery screens keep working whatever the agent did to the workspace.
 */
object Native {
    /**
     * What this shell can do beyond its first version, by the names modules ask for
     * (`native('shell.features')`, see docs/native-contracts.md): a module checks before it relies on one.
     */
    val FEATURES = listOf(
        "notice.full", "notice.removed", "notice.open", "notify.actions", "dnd", "off", "job.once",
        "vibrate.pattern", "app.visible", "speech.stream", "speech.partial", "transcribe.segments", "speech.render",
        "theme.decor", "widget.image", "home.cards", "usage", "store.v1", "button.face", "launcher.icon",
        "launcher.icons", "ui.scale", "store.adopt", "ui.probe", "bubble.looks", "store.pages", "store.kinds", "store.mods", "store.carry", "store.share", "secrets.sealed",
        "assistant.panel", "app.update", "app.update.controls", "screen.suspicions", "chat.commands", "chat.cards", "chat.search", "chat.work",
        "models.specialized", "widget.faces", "widget.live", "widget.zones", "widget.pin", "widget.notes", "artifacts.live", "share.in", "outside.calls", "emit.scripts",
        "artifacts", "location", "places", "ble", "nfc", "calendar", "triggers.battery", "triggers.bluetooth",
        "phone", "notice.actions", "screen.cast", "phone.files", "phone.messages", "phone.media", "phone.camera",
    )

    fun call(method: String, args: JSONArray): Any? = when (method) {
        "shell.features" -> JSONArray(FEATURES)
        "assistant.pref.get", "assistant.pref.set", "assistant.preview", "assistant.settings" -> OnScreenAssistant.call(method, args)
        "store.sources", "store.source.add", "store.source.refresh", "store.source.remove", "store.source.enable",
        "store.catalog", "store.kinds", "store.mod.remove", "store.mod.again", "store.mod.draft", "store.mod.draftBrief", "store.mod.carryStart", "store.mod.carry", "store.details", "store.media", "store.installed", "store.prepare", "store.plans", "store.plan", "store.read", "store.resolve",
        "store.apply", "store.rollback", "store.review", "store.reviewStart", "store.rules", "store.bans", "store.discard",
        // The owner's own decisions: each is answered in a dialog of the shell (StoreOwner), not by the caller.
        "store.acceptWarnings", "store.unban" -> StoreAgent.native(method, args)
        // The owner's backup (see backup/Backup.kt, docs/backup.md). The password is asked for in a
        // dialog of the shell and is never an argument.
        "backup.status", "backup.save", "backup.cancel", "backup.open", "backup.apply", "backup.discard", "backup.undo",
        "backup.folder", "backup.password", "backup.set", "backup.now" -> app.axiko.backup.Backup.native(method, args)
        // Agents: the first argument is the agent's id ("axiko" is the main one).
        "agent.list" -> Agent.list()
        // A chat is named by (agent, thread); without the thread it is the chat open now.
        // The fourth argument takes along whatever waits in the inbox: a captured screen, pictures, files.
        // The fifth says what becomes of a message sent while the agent works: "steer" puts it into
        // the work in hand, "after" keeps it until the work ends; without it the owner's setting decides.
        "agent.send" -> Agent.chat(args.getString(0), text(args, 2))
            .send(args.getString(1), if (args.optBoolean(3, false)) Inbox.take() else emptyList(), where(), steer(args, 4))
        // Messages that wait while the agent works: the list, taking one back, changing how it is delivered.
        "agent.queue" -> Agent.chat(args.getString(0), text(args, 1)).waiting()
        "agent.queue.move" -> Agent.chat(args.getString(0), text(args, 1)).moveWaiting(args.getString(2), args.getInt(3))
        "agent.unqueue" -> Agent.chat(args.getString(0), text(args, 1)).unqueue(args.getString(2))
        "agent.requeue" -> Agent.chat(args.getString(0), text(args, 1)).requeue(args.getString(2), args.optString(3) != "after")
        // The model of one chat: what it runs on, and the owner's choice for it ({provider, model, effort…} or null).
        "agent.model" -> Agent.chat(args.getString(0), text(args, 1)).model()
        "agent.setModel" -> Agent.chat(args.getString(0), text(args, 1)).setModel(args.optJSONObject(2))
        "agent.stop" -> Agent.chat(args.getString(0), text(args, 1)).stop()
        "agent.history" -> Agent.chat(args.getString(0), text(args, 1)).display()
        "chat.search" -> ChatSearch.search(Agent.chat(args.getString(0), text(args, 1)), args.optString(2))
        "chat.commands.list", "chat.commands.suggest", "chat.commands.resolve", "chat.commands.tools",
        "chat.commands.context", "chat.commands.usage" ->
            ChatCommands.call(method.removePrefix("chat.commands."), tail(args, 2), Agent.chat(args.getString(0), text(args, 1)))
        "chat.commands.registry" -> ChatCommands.list()
        "chat.commands.manageGlobal" -> ChatCommands.manage(args).also {
            Pages.broadcast("chat.commands.changed", it.toString())
        }
        "chat.work.state", "chat.work.goal", "chat.work.summarize", "chat.work.compact", "chat.work.tasks", "chat.work.task.retry" ->
            ChatWork.call(method.removePrefix("chat.work."), tail(args, 2), Agent.chat(args.getString(0), text(args, 1)))
        "chat.cards.list" -> Agent.chat(args.getString(0), text(args, 1)).cards(text(args, 2))
        "chat.cards.action" -> Agent.chat(args.getString(0), text(args, 1))
            .cardAction(args.getString(2), args.optJSONObject(3) ?: JSONObject())
        // (agent, thread, ask, text) — the owner's answers to a form the agent showed.
        "agent.answer" -> Agent.chat(args.getString(0), text(args, 1)).answer(args.getString(2), args.getString(3))
        "agent.plan" -> Agent.chat(args.getString(0), text(args, 1)).plan()
        // Everything the agents are doing and did lately; a task cut short by the app's death can be taken up again.
        "tasks.list" -> Tasks.list()
        "tasks.forget" -> {
            Tasks.forget(args.optString(0, "*"))
            true
        }
        "tasks.resume" -> {
            Threads.select(args.getString(0), args.getString(1))
            Agent.chat(args.getString(0), args.getString(1)).send("Работа была прервана: приложение закрылось. Посмотрите, что уже сделано, и продолжайте с того места.")
        }
        "agent.busy" -> Agent.chat(args.getString(0), text(args, 1)).busy
        // What the work in hand is at right now, for a chat opened in the middle of it.
        "agent.live" -> Agent.chat(args.getString(0), text(args, 1)).liveState()
        // (agent, thread, key) — a piece of work the chat handed out, as a conversation to read.
        "agent.subsession" -> Agent.chat(args.getString(0), text(args, 1)).subsession(args.getString(2)) ?: JSONObject.NULL
        "agent.retry" -> Agent.chat(args.getString(0), text(args, 1)).retry(text(args, 2), text(args, 3))
        "agent.retryStatus" -> Agent.chat(args.getString(0), text(args, 1)).retryStatus()
        "agent.participants" -> ChatParticipants.view(Agent.chat(args.getString(0), text(args, 1)))
        "agent.participant" -> ChatParticipants.set(Agent.chat(args.getString(0), text(args, 1)), args.getString(2), args.getBoolean(3))
        // The agent's separate chats: list, start a new one, switch, forget.
        "agent.threads" -> Threads.list(args.getString(0))
        "agent.thread" -> Threads.current(args.getString(0))
        "agent.newThread" -> Threads.create(args.getString(0))
        "agent.openThread" -> {
            Threads.select(args.getString(0), args.getString(1))
            true
        }
        "agent.deleteThread" -> Agent.forget(args.getString(0), args.getString(1))
        // One task in a fresh conversation; blocks until the agent's final answer.
        "agent.run" -> Agent.run(args.getString(0), args.getString(1))

        // Models: providers are any OpenAI-compatible endpoints, roles say who uses which model.
        "models.providers" -> Models.providers()
        "models.setProviders" -> {
            Models.setProviders(args.getJSONArray(0))
            true
        }
        "models.roles" -> Models.roles()
        "models.setRoles" -> {
            Models.setRoles(args.getJSONObject(0))
            true
        }
        "models.list" -> Models.list(args.getString(0))
        "models.resolve" -> Models.resolve(args.getString(0), args.optBoolean(1, true)).let {
            // Where the role's requests go, not what they are signed with: the key stays with the shell.
            JSONObject().put("provider", it.provider).put("baseUrl", it.baseUrl).put("hasKey", it.key.isNotEmpty())
                .put("model", it.model).put("options", it.options)
        }
        // A plain completion for a role: (role, {messages, ...}) → the provider's response.
        "models.complete" -> {
            val role = args.getString(0)
            val target = Models.resolve(role)
            val body = args.getJSONObject(1)
            val request = {
                Usage.guard()
                Llm.complete(target, body).also { Usage.record(role, target.model, it.optJSONObject("usage")) }
            }
            RoutineRequests.active()?.complete(request) ?: request()
        }

        // Modules: every folder modules/<id>/ with its module.json.
        "modules.list" -> JSONArray().apply {
            File(Workspace.root, "modules").listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }.forEach { dir ->
                val meta = runCatching { JSONObject(File(dir, "module.json").readText()) }.getOrElse { JSONObject() }
                val own = "modules/${dir.name}/"
                val path = meta.optString("entry").ifBlank { "ui/index.html" }.removePrefix(own)
                val screen = path.takeIf { meta.optBoolean("launcher", true) && it.substringAfterLast('.').lowercase() in setOf("html", "htm") &&
                    runCatching {
                        val file = File(dir, it).canonicalFile
                        file.toPath().startsWith(dir.canonicalFile.toPath()) && file.isFile
                    }.getOrDefault(false)
                }
                val entry = JSONObject().put("id", dir.name)
                    .put("title", meta.optString("title").ifBlank { dir.name })
                    .put("description", meta.optString("description"))
                    .put("entry", screen?.let { own + it })
                    .put("headless", screen == null)
                    .put("background", meta.optBoolean("autostart"))
                    .put("models", meta.optJSONArray("models") ?: JSONArray())
                // A small page of its own on the home screen: a widget of "homeSize" cells (columns x rows),
                // resizable by the owner to one of "homeSizes"; old cards give only "homeHeight".
                meta.optString("home").takeIf { it.isNotBlank() }?.let { home ->
                    entry.put("home", "modules/${dir.name}/" + home.trimStart('/')).put("homeHeight", meta.optInt("homeHeight", 120))
                    meta.optString("homeSize").takeIf { it.isNotBlank() }?.let { entry.put("homeSize", it) }
                    meta.optJSONArray("homeSizes")?.let { entry.put("homeSizes", it) }
                }
                Icons.describe(entry, "module", dir.name, dir, meta.optString("icon"), "box")
                put(entry)
            }
        }

        // (id) — removes the module's code; what it stored in data/ stays.
        "modules.remove" -> {
            val dir = File(Workspace.root, "modules/" + args.getString(0))
            require(dir.isDirectory && dir.parentFile?.name == "modules") { "Нет такого модуля" }
            Workspace.snapshot("Перед удалением модуля ${args.getString(0)}")
            dir.deleteRecursively()
        }
        // ("module" | "agent", id, {icon: name} | {image: dataUrl} | {}) — the owner's choice of icon.
        "icon.set" -> {
            Icons.choose(args.getString(0), args.getString(1), args.optJSONObject(2) ?: JSONObject())
            true
        }

        // Scheduled jobs (see job() in the engine) and shortcuts on the phone's home screen.
        "job.set" -> {
            Jobs.set(args.getString(0), args.getJSONObject(1))
            true
        }
        "job.remove" -> {
            Jobs.remove(args.getString(0))
            true
        }
        "job.list" -> Jobs.list()
        "shortcut.pin" -> {
            val app = App.instance
            val path = args.getString(1)
            val open = Intent(app, MainActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra("open", path)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val shortcut = ShortcutInfo.Builder(app, "open:$path")
                .setShortLabel(args.getString(0))
                .setIcon(Icon.createWithResource(app, R.mipmap.ic_launcher))
                .setIntent(open)
                .build()
            app.getSystemService(ShortcutManager::class.java).requestPinShortcut(shortcut, null)
        }

        // Models on the phone: the catalogue, downloading, removal.
        "local.status" -> LocalLlm.status()
        "local.download" -> {
            LocalLlm.download(args.getString(0))
            true
        }
        // (url, embedding?) — any model in the .litertlm format, by the address of its file.
        "local.add" -> LocalLlm.add(args.getString(0), args.optBoolean(1, false)).also { id ->
            Engine.pool.execute { runCatching { LocalLlm.download(id) } }
        }
        "local.remove" -> {
            LocalLlm.remove(args.getString(0))
            true
        }
        "specialized.list" -> SpecializedModels.list()
        "specialized.probe" -> JSONObject().put("ready", SpecializedModels.probe(args.getString(0)))
        "specialized.install" -> SpecializedModels.install(args.getString(0), args.optJSONObject(1) ?: JSONObject())
        "specialized.remove" -> SpecializedModels.remove(args.getString(0))
        "specialized.config" -> SpecializedModels.config(args.getString(0), args.getJSONObject(1))
        "specialized.run" -> SpecializedModels.run(args.getString(0), args.getJSONObject(1), "workspace")
        "specialized.status" -> SpecializedModels.status(args.getString(0), "workspace")
        "specialized.cancel" -> SpecializedModels.cancel(args.getString(0), "workspace")

        // The Linux environment: install it, run a command, keep a program running under a name.
        "linux.status" -> Linux.status()
        "linux.install" -> {
            Linux.install()
            true
        }
        "linux.remove" -> {
            Linux.remove()
            true
        }
        "linux.run" -> Linux.run(args.getString(0), args.optLong(1, 120) * 1000)
            .let { JSONObject().put("code", it.code).put("out", it.out) }
        "linux.spawn" -> {
            Linux.spawn(args.getString(0), args.getString(1))
            true
        }
        "linux.stop" -> {
            Linux.stop(args.getString(0))
            true
        }
        "linux.alive" -> Linux.alive(args.getString(0))
        "linux.log" -> Linux.log(args.getString(0), args.optInt(1, 40))

        // Terminals of the Linux environment for pages (see Terminal): open, type, read by waiting.
        "linux.term.list" -> Terminal.list()
        "linux.term.open" -> Terminal.open(args.optInt(0, 80), args.optInt(1, 24))
        "linux.term.write" -> {
            Terminal.write(args.getString(0), args.getString(1))
            true
        }
        "linux.term.read" -> Terminal.read(args.getString(0), args.optLong(1, 0), args.optLong(2, 20_000))
        "linux.term.resize" -> {
            Terminal.resize(args.getString(0), args.getInt(1), args.getInt(2))
            true
        }
        "linux.term.close" -> {
            Terminal.close(args.getString(0))
            true
        }

        // The Linux desktop (see Desktop): XFCE on a virtual screen, shown in the hub.
        "linux.desktop.status" -> Desktop.status()
        "linux.desktop.install" -> {
            // Minutes of apt: the answer comes now, the progress and the end as "linux.desktop" events.
            Thread({ runCatching { Desktop.install() } }, "desktop-install").start()
            true
        }
        "linux.desktop.start" -> Desktop.start(args.optInt(0, 1600), args.optInt(1, 900))
        "linux.desktop.stop" -> {
            Desktop.stop()
            true
        }
        "linux.desktop.log" -> Desktop.log()

        // The app in a browser on the same network: {on, running, port, addresses}.
        "lan.status" -> Lan.status()
        "lan.set" -> {
            Lan.set(args.getBoolean(0))
            Lan.status()
        }
        // The owner's own name on the network, key, port and ways in: ({name?, code?, port?, pair?, forget?}) → the new state.
        "lan.setup" -> Lan.setup(args.getJSONObject(0))
        // A new root certificate for the hub's HTTPS in place of the old one → the new state.
        "lan.root.renew" -> Lan.renewRoot()
        // The browsers that are in: [{id, label, address, how, created, seen}]; (id?) shows one out, or all of them.
        "lan.sessions" -> Lan.sessions()
        "lan.revoke" -> Lan.revoke(if (args.isNull(0)) null else args.getString(0))

        // The command line: (command, privileged?, timeoutSeconds?) → {code, out}. Privileged means
        // the rights of ADB through Shizuku.
        "shell.run" -> Shell.run(args.getString(0), args.optLong(2, 60) * 1000, args.optBoolean(1, false))
            .let { JSONObject().put("code", it.code).put("out", it.out) }
        "shizuku.status" -> Shell.status()
        "shizuku.request" -> Shell.request()
        // The app gives itself every permission and sense it can, with the rights of ADB.
        "shizuku.empower" -> {
            Shell.request()
            Shell.empower()
        }

        // Senses: which are switched on, and the system screens where the owner switches them.
        "sense.status" -> JSONObject().put("screen", Screen.on).put("notices", Notices.on)
            .put("assistant", isAssistant()).put("overlay", Bubble.allowed).put("bubble", Bubble.wanted)
        "sense.open" -> openSystemSettings(args.getString(0))
        "bubble.set" -> {
            Bubble.set(args.getBoolean(0))
            true
        }
        // The look of the button over other apps (ui/bubble/, see BubbleLook): {now, looks: [{id, title, on, image}]}.
        "bubble.looks" -> app.axiko.sense.BubbleLook.list()
        "bubble.look.set" -> {
            app.axiko.sense.BubbleLook.choose(args.getString(0))
            Bubble.refresh()
            app.axiko.sense.BubbleLook.list()
        }
        "bubble.refresh" -> {
            Bubble.refresh()
            true
        }
        // The screen of whatever app is in front (needs the accessibility service).
        // "Show it once": the screen service watches what the owner does in another app.
        "record.start" -> Recorder.start()
        "record.stop" -> Recorder.stop()
        "record.status" -> Recorder.status()
        "screen.read" -> Screen.read(args.optInt(0, 350))
        "screen.shot" -> Screen.shot()
        "screen.click" -> Screen.click(args.getInt(0))
        "screen.type" -> Screen.type(args.getString(0), if (args.isNull(1)) null else args.getInt(1))
        "screen.scroll" -> Screen.scroll(args.getInt(0), args.optBoolean(1, true))
        "screen.tap" -> Screen.tap(args.getDouble(0).toFloat(), args.getDouble(1).toFloat())
        "screen.swipe" -> Screen.swipe(
            args.getDouble(0).toFloat(), args.getDouble(1).toFloat(), args.getDouble(2).toFloat(),
            args.getDouble(3).toFloat(), args.optLong(4, 300),
        )
        "screen.global" -> Screen.global(args.getString(0))
        // ([[x, y, ms from the start], …]) — a touch traced elsewhere, played back with its pauses and speed.
        "screen.stroke" -> Screen.stroke(args.getJSONArray(0))
        // Typing into the focused field at its caret; (name) — enter, backspace, delete, left, right, start, end.
        "screen.input" -> Screen.input(args.getString(0))
        "screen.key" -> Screen.key(args.getString(0))
        "screen.wake" -> app.axiko.sense.Cast.wake()
        // The screen for a browser of the hub: its state, the owner's settings, asking for the smooth capture.
        "screen.cast.status" -> app.axiko.sense.Cast.status()
        "screen.cast.setup" -> app.axiko.sense.Cast.setup(args.optJSONObject(0) ?: JSONObject())
        "screen.cast.ask" -> app.axiko.sense.Cast.ask()
        "screen.cast.stop" -> app.axiko.sense.Cast.stop()
        "screen.cast.open" -> app.axiko.sense.Cast.open()
        "screen.openApp" -> Screen.openApp(args.getString(0))
        // Notifications of all apps (needs notification access).
        "notices.recent" -> Notices.recent(args.optInt(0, 30))
        "notices.active" -> Notices.active()
        "notices.dismiss" -> Notices.dismiss(args.getString(0))
        // (key, text) — answers through the notification's own "Reply" action.
        "notices.reply" -> Notices.reply(args.getString(0), args.getString(1))
        // (key) — what a tap on it opens, a messenger's chat; also after it is gone.
        "notices.open" -> Notices.open(args.getString(0))
        // (key, index) — presses the notification's own button, by its place in `actions`.
        "notices.act" -> Notices.act(args.getString(0), args.getInt(1))
        // (package) — the app's icon as a PNG data URL, or null.
        "notices.icon" -> Notices.icon(args.getString(0)) ?: JSONObject.NULL
        // The phone itself, for the panel in the browser (sense/Phone.kt): battery, network, storage, sound,
        // screen. `phone.watch({seconds, sensors})` is asked while a page looks: it returns the state with the
        // sensors' readings and keeps the events `phone` and `phone.sensors` coming until the time is up.
        "phone.status" -> app.axiko.sense.Phone.status()
        "phone.watch" -> app.axiko.sense.Phone.watch(args.optJSONObject(0))
        "phone.sensors" -> app.axiko.sense.Phone.sensorList()
        // (stream, value) — "media", "ring", "notification", "alarm", "call".
        "phone.volume" -> app.axiko.sense.Phone.volume(args.getString(0), args.getInt(1))
        "phone.torch" -> app.axiko.sense.Phone.torch(args.getBoolean(0))
        // (on, seconds?) — rings at full volume to be found; true while it rings.
        "phone.ring" -> app.axiko.sense.Phone.ring(args.optBoolean(0, true), args.optInt(1, 60))
        // (text) — a text or a link from the computer, as a notification on the phone.
        "phone.send" -> app.axiko.sense.Phone.send(args.getString(0))
        "phone.clip.get" -> app.axiko.sense.Phone.clipGet()
        "phone.clip.set" -> app.axiko.sense.Phone.clipSet(args.getString(0))
        // The phone's shared storage, texts, calls, media and camera for the panel in the browser
        // (sense/PhoneFiles.kt, Messages.kt, Media.kt, PhoneCamera.kt). Files go down and up by the LAN
        // route /__axiko/phone-file, the camera's picture comes by /__axiko/camera.
        "phone.files.list" -> app.axiko.sense.PhoneFiles.list(args.optString(0), args.optBoolean(1, false))
        "phone.files.mkdir" -> app.axiko.sense.PhoneFiles.mkdir(args.getString(0))
        "phone.files.remove" -> app.axiko.sense.PhoneFiles.remove(args.getString(0))
        "phone.files.rename" -> app.axiko.sense.PhoneFiles.rename(args.getString(0), args.getString(1))
        "phone.sms.threads" -> app.axiko.sense.Messages.threads(args.optInt(0, 30))
        "phone.sms.thread" -> app.axiko.sense.Messages.thread(args.getLong(0), args.optInt(1, 80))
        "phone.sms.send" -> app.axiko.sense.Messages.send(args.getString(0), args.getString(1))
        "phone.calls.recent" -> app.axiko.sense.Messages.calls(args.optInt(0, 30))
        "phone.calls.now" -> app.axiko.sense.Messages.call()
        "phone.calls.answer" -> app.axiko.sense.Messages.answer()
        "phone.calls.end" -> app.axiko.sense.Messages.end()
        "phone.media.now" -> app.axiko.sense.Media.now()
        // ("toggle" | "play" | "pause" | "next" | "previous" | "stop")
        "phone.media.act" -> app.axiko.sense.Media.act(args.getString(0))
        "phone.media.seek" -> app.axiko.sense.Media.seek(args.getLong(0))
        "phone.camera.status" -> app.axiko.sense.PhoneCamera.status()
        // The app's own notifications (axiko.notify): options in, the id out.
        "notify" -> Notify.post(args.optJSONObject(0) ?: JSONObject().put("text", args.optString(0)))
        "notify.cancel" -> {
            Notify.cancel(args.getString(0))
            true
        }
        // "Do not disturb": {filter, access}; switching it; the system screen of access to it.
        "dnd.get" -> Dnd.get()
        "dnd.set" -> Dnd.set(args.getString(0))
        "dnd.request" -> Dnd.request()
        // (module?) — redraws the home-screen widgets of a module, or all of them.
        "widget.refresh" -> {
            Widgets.refresh(text(args, 0))
            true
        }
        // What a widget can show: [{id, title}] — modules with widget(), each of their widgets, the notes.
        "widget.sources" -> JSONArray().apply { Widgets.sources().forEach { put(JSONObject().put("id", it.id).put("title", it.title)) } }
        // (source) — asks the launcher to place a widget for `module`, `module#which` or `note:name`; false when it cannot.
        "widget.pin" -> Widgets.pin(args.getString(0))
        // (name, {title, text, image, open} | null) — a note for a widget with no module behind it; null takes it away.
        "widget.note" -> {
            Widgets.note(args.getString(0), args.optJSONObject(1))
            true
        }
        // (mode?) — live widgets (a page kept open, a new frame every so often): "off", "on" (frames are spared
        // while nobody can see the home screen) or "always"; with an argument, sets it.
        "widget.live" -> {
            if (!args.isNull(0)) Widgets.liveMode = args.getString(0)
            Widgets.liveMode
        }
        // The microphone widget was tapped: true once, for the chat to start listening.
        "voice.wanted" -> Widgets.takeListen()
        // (on) — listening all the time for the name "Axiko".
        "wake.set" -> {
            Wake.set(args.getBoolean(0))
            true
        }
        // The name, the way of listening, the small model that keeps watch for the name.
        "wake.status" -> Wake.status()
        "wake.aliases.get" -> Wake.aliases()
        "wake.aliases.set" -> Wake.setAliases(args.getString(0), args.getJSONArray(1))
        "wake.name" -> {
            Wake.rename(args.getString(0))
            Wake.status()
        }
        "wake.mode" -> {
            App.prefs.edit().putString("wake.mode", if (args.getString(0) == "full") "full" else "light").apply()
            Wake.restart()
            Wake.status()
        }
        "wake.download" -> {
            Wake.download()
            true
        }
        // The voice on the phone: its state, downloading, removal, a phrase in one of its voices.
        "tts.local.status" -> LocalTts.status()
        "tts.local.download" -> {
            LocalTts.download()
            true
        }
        "tts.local.remove" -> {
            LocalTts.remove()
            true
        }
        // The language of the interface: dictionaries in ui/i18n/, "auto" follows the phone.
        "lang.status" -> I18n.status()
        "lang.set" -> {
            I18n.set(args.optString(0, "auto"))
            I18n.status()
        }
        // Themes: files in themes/, one of them worn by every screen.
        "theme.list" -> Themes.list()
        "theme.set" -> {
            Themes.set(args.optString(0))
            true
        }
        "theme.save" -> {
            Themes.save(args.getString(0), args.getJSONObject(1))
            true
        }
        "theme.remove" -> {
            Themes.remove(args.getString(0))
            true
        }
        // (css) — a layer over whatever theme is worn (a holiday); '' takes it away.
        "theme.decor" -> {
            Themes.decor(text(args, 0).orEmpty())
            true
        }
        // (on) — the menu of screens: a bar below, a rail at the side when the screen is wide.
        "nav.show" -> {
            App.prefs.edit().putString("nav.on", if (args.getBoolean(0)) "on" else "off").apply()
            MainActivity.current?.rearrange()
            true
        }
        "nav.changed" -> {
            Pages.broadcast("nav", "null")
            true
        }
        // The mascot's files changed (ui/mascot/, ui/button/): screens draw it anew. After fs_write
        // this happens by itself.
        "mascot.changed" -> {
            Pages.broadcast("mascot", "null")
            true
        }
        // Artifacts — pages made for one occasion (agent/Artifacts.kt).
        "artifacts.list", "artifacts.get", "artifacts.save", "artifacts.remove", "artifacts.open", "artifacts.share", "artifacts.preview" ->
            app.axiko.agent.Artifacts.native(method, args)
        // Calls from other apps (sense/Outside.kt): the switch and the key.
        "outside.status", "outside.set", "outside.rekey" -> app.axiko.sense.Outside.native(method, args)
        // Attachments waiting to go with the next message.
        "inbox.peek" -> Inbox.peek()
        "inbox.drop" -> {
            Inbox.drop()
            true
        }
        // ({name, data}) — a file picked in the chat, as a data: URL.
        "inbox.add" -> {
            val item = args.getJSONObject(0)
            val data = item.getString("data")
            Inbox.addFile(
                item.optString("name", "file"),
                Base64.decode(data.substringAfter("base64,"), Base64.DEFAULT),
                data.substringAfter("data:").substringBefore(';'),
            )
            Inbox.peek()
        }

        // Place, calendar, NFC and Bluetooth LE: sense/Senses.kt.
        "location.get", "location.last", "places.list", "places.set", "places.remove", "places.status", "calendar.upcoming",
        "nfc.read", "nfc.write", "nfc.any", "ble.scan", "ble.connect", "ble.read", "ble.write", "ble.subscribe", "ble.unsubscribe",
        "ble.disconnect", "ble.connected" -> app.axiko.sense.Senses.call(method, args)

        // Speech: one utterance from the microphone → text; text → voice.
        "speech.status" -> Stt.status().put("tts", Tts.enabled)
        "speech.download" -> {
            Stt.download()
            true
        }
        "speech.listen" -> Stt.listen(args.optInt(0, 45), speechRequestId(args.optJSONObject(1)))
        // (agent, thread) — a live conversation: the microphone stays open and the owner can speak over the answer.
        "live.start" -> Live.start(args.optString(0, Agent.MAIN), text(args, 1))
        "live.stop" -> {
            Live.stop()
            true
        }
        "live.status" -> Live.status()
        "speech.stopListening" -> {
            Stt.stop()
            true
        }
        // (path, {segments: true}?) — the text of a file, or its phrases with their time.
        "speech.transcribe" -> Workspace.resolve(args.getString(0)).path.let { path ->
            if (args.optJSONObject(1)?.optBoolean("segments") == true) Stt.segmentFile(path) else Stt.transcribeFile(path)
        }
        // The microphone stays open across phrases; a caller can opt into provisional text.
        "speech.stream.start" -> args.optJSONObject(0).let { options ->
            Stream.start(options?.optDouble("maxMinutes", 10.0) ?: 10.0, speechRequestId(options),
                options?.optBoolean("previewText", false) == true)
        }
        "speech.stream.stop" -> {
            Stream.stop(speechRequestId(args.optJSONObject(0)))
            true
        }
        // (text, path, 'cloud'|'local'?) — the text spoken into an audio file; the path written comes back.
        "speech.render" -> Tts.render(args.getString(0), args.getString(1), text(args, 2))
        "speech.say" -> {
            // (text, "local"?, id?) — the second argument asks for the voice on the phone; with an id
            // the "tts" event says {say: id, state: "start" | "end"} as it sounds and when it is said.
            Tts.say(args.getString(0), args.optString(1) == "local", text(args, 2).orEmpty())
            true
        }
        "speech.stop" -> {
            Tts.stop()
            true
        }

        // MCP servers: the owner's list, each one's state, a direct call of a tool.
        "mcp.servers" -> Mcp.servers()
        "mcp.setServers" -> {
            Mcp.setServers(args.getJSONArray(0))
            true
        }
        "mcp.status" -> Mcp.status()
        "mcp.tools" -> Mcp.tools(args.getString(0))
        "mcp.call" -> Mcp.call(args.getString(0), args.getString(1), args.optJSONObject(2) ?: JSONObject())
        // Web APIs the owner connected: the list, a request with the key put in by the shell, the OpenAPI description.
        "api.list" -> Connections.list()
        "api.set" -> {
            Connections.setApis(args.getJSONArray(0))
            true
        }
        "api.call" -> Connections.call(args.getString(0), args.optJSONObject(1) ?: JSONObject())
        "api.operations" -> Connections.operations(args.getString(0), args.optString(1))
        "api.operation" -> Connections.operation(args.getString(0), args.getString(1))
        "api.spec.import" -> Connections.importSpec(args.getString(0), args.getString(1))
        "api.spec.drop" -> {
            Connections.dropSpec(args.getString(0))
            true
        }
        // Of any connection: the agent's memo; the key, typed by the owner in the system dialog for the given address.
        "connections.note" -> {
            Connections.note(args.getString(0), args.optString(1))
            true
        }
        "connections.key" -> Connections.askKey(args.getString(0), args.getString(1), args.optBoolean(2))
        // Every connection with its key state; one more added beside them (no key: the owner types it); the key asked for by the connection's id.
        "connections.list" -> Connections.all()
        "connections.add" -> Connections.add(args.getJSONObject(0))
        "connections.askKey" -> Connections.askKey(args.getString(0))
        "connections.forgetKey" -> {
            require(args.getString(0).let { it.startsWith("api.") || it.startsWith("mcp.") }) { "Это не ключ подключения" }
            Connections.forgetKey(args.getString(0))
            true
        }
        // Signing in to a service: (name, {authUrl, tokenUrl, clientId, clientSecret?, scope, extra?}).
        "oauth.connect" -> OAuth.connect(args.getString(0), args.getJSONObject(1))
        "oauth.start" -> OAuth.start(args.getString(0), args.getJSONObject(1))
        "oauth.await" -> OAuth.await(args.getString(0), args.optLong(1, 600))
        "oauth.token" -> OAuth.token(args.getString(0))
        "oauth.names" -> JSONArray(OAuth.names())

        // Secrets the owner typed into the system dialog (see Vault): passwords, API keys.
        // The shell's own secrets (provider keys, tokens of servers and sign-ins) are not a script's to read or change.
        "secret.get" -> Vault.get(own(args.getString(0)))
        "secret.has" -> Vault.has(args.getString(0))
        "secret.set" -> {
            Vault.set(own(args.getString(0)), args.getString(1))
            true
        }
        "secret.remove" -> {
            Vault.remove(own(args.getString(0)))
            true
        }
        "secret.names" -> JSONArray(Vault.names().filterNot { Secrets.shell(it) })
        // (options) — a request that names its secrets as {{secret:name}}; the shell puts them in and takes them out of the answer.
        "http.secret" -> Secrets.request(args.getJSONObject(0))
        // (name, title, hint) — asks the owner to type it; true when saved.
        "secret.ask" -> Vault.ask(args.getString(0), args.optString(1, "Введите значение"), args.optString(2))
        // (texts) — vectors of meaning from the model of the "embed" role.
        "models.embed.profile" -> Llm.embeddingProfile(Models.resolve("embed", inherit = false))
        "models.embed" -> Models.resolve("embed", inherit = false).let { target ->
            val purpose = args.optString(1, "document")
            require(purpose in setOf("query", "document")) { "Неизвестное назначение эмбеддингов." }
            val expected = args.optString(2)
            check(expected.isEmpty() || Llm.embeddingProfile(target).getString("key") == expected) {
                "Модель поиска по смыслу изменилась. Повторите запрос."
            }
            Llm.embed(target, args.getJSONArray(0), purpose)
        }

        // What a turn changed, file by file, against the snapshot taken before it.
        "snap.changes" -> Workspace.changes(args.getString(0))
        "snap.diff" -> Workspace.diff(args.getString(0), args.getString(1))
        // One file through time, for the studio: its states in the snapshots and as the app shipped it.
        "snap.versions" -> Workspace.versions(args.getString(0), args.optInt(1, 60))
        "snap.file" -> Workspace.versionText(args.getString(0), args.getString(1))
        "files.factory" -> Workspace.factoryText(App.instance, args.getString(0))
        // Tokens and money by day and by agent; the daily limit lives in the "budget.daily" setting.
        "usage.summary" -> Usage.summary(args.optInt(0, 7))

        "snap.list" -> Workspace.snapshots()
        "snap.storage" -> Workspace.historyStats()
        "snap.migrate" -> Workspace.migrateHistory()
        "snap.restore" -> {
            Workspace.restore(args.getString(0))
            MainActivity.current?.reloadPages()
            true
        }

        // (agent) — the whole prompt the agent's model gets, as it is assembled right now.
        "agent.prompt" -> {
            val id = args.optString(0, Agent.MAIN)
            val chat = Agent.chat(id)
            val lean = runCatching { chat.lean(Agent.spec(id), chat.target()) }.getOrDefault(false)
            chat.systemPrompt(Agent.spec(id), lean)
        }
        "pref.get" -> App.prefs.getString(args.getString(0), null) ?: args.opt(1)?.takeIf { it != JSONObject.NULL }
        "pref.set" -> {
            val value = args.opt(1)
            App.prefs.edit().apply {
                if (value == null || value == JSONObject.NULL) remove(args.getString(0))
                else putString(args.getString(0), value.toString())
            }.apply()
            true
        }
        "pref.all" -> JSONObject().apply {
            App.prefs.all.forEach { (key, value) -> put(key, value?.toString()) }
        }

        // A draft's screen opens the draft's other screens.
        "ui.open" -> MainActivity.current?.open((Drafts.active?.let { "~$it/" } ?: "") + args.getString(0).trimStart('/')) != null
        // Drafts: reworks that wait for the owner's decision. (agent, thread) lists a chat's; the rest take the draft's id.
        "draft.list" -> Drafts.list(text(args, 0), text(args, 1))
        "draft.diff" -> Drafts.diff(args.getString(0), args.getString(1))
        "draft.open" -> {
            val draft = args.getString(0)
            val path = text(args, 1) ?: Drafts.meta(draft).optString("open").ifBlank {
                val files = Drafts.changes(draft)
                (0 until files.length()).map { files.getJSONObject(it).getString("path") }.firstOrNull { it.endsWith(".html") } ?: "ui/home/index.html"
            }
            MainActivity.current?.open("~$draft/" + path.trimStart('/')) != null
        }
        "draft.accept", "draft.discard" -> {
            val draft = args.getString(0)
            val meta = Drafts.meta(draft)
            val taken = method == "draft.accept"
            if (taken) Drafts.accept(draft) else Drafts.discard(draft)
            // Whoever built it learns what became of it with the owner's next message.
            runCatching { Agent.chat(meta.optString("agent", Agent.MAIN), meta.optString("thread")).drafted(draft, meta.optString("title"), taken) }
            // A screen of the draft that is still shown: the draft is gone, so it becomes the app's own
            // screen at the same place when taken, the home screen when thrown away.
            val shown = where().orEmpty()
            val inDraft = shown.startsWith("~$draft/")
            when {
                taken && inDraft -> MainActivity.current?.open(shown.removePrefix("~$draft/"))
                taken -> MainActivity.current?.reloadPages()
                inDraft -> MainActivity.current?.open(MainActivity.HOME)
            }
            true
        }
        "ui.back" -> MainActivity.current?.goBack() != null
        "ui.reload" -> MainActivity.current?.reloadPages() != null
        // (open, agent?) — shows or hides the chat, optionally switching it to an agent.
        "ui.chat" -> {
            text(args, 1)?.let { Pages.broadcast("chat.agent", JSONObject.quote(it)) }
            MainActivity.current?.showChat(args.optBoolean(0, true)) != null
        }
        // Which screen the owner is looking at: {path, title}.
        "ui.where" -> JSONObject().put("path", where().orEmpty()).put("title", whereTitle())
        // (path, errors) — a broken screen asks the main agent to mend it, in a chat of its own.
        "ui.fix" -> {
            Threads.create(Agent.MAIN)
            Pages.broadcast("chat.agent", JSONObject.quote(Agent.MAIN))
            MainActivity.current?.showChat(true)
            Agent.chat(Agent.MAIN).send(
                "Экран `${args.getString(0)}` работает с ошибкой:\n${args.optString(1).take(3000)}\n\nНайдите причину и исправьте.",
                where = args.getString(0),
            )
        }
        "ui.ready" -> MainActivity.current?.pageReady() != null
        // For checks written in the engine: open a screen and wait for it; run code in it and wait for its promise.
        // They act on the agent's own screen (Probe): the owner's stays where it is, and a check
        // runs with the app out of sight. (path, waitMs, width) and (code, waitMs, owner).
        "ui.openWait" -> {
            val page = Probe.at(args.optInt(2, 0))
            val mark = page.console.mark()
            // Within a draft it is the draft's screen that is opened, as ui.open does: a module's
            // checks run in a draft must look at the draft.
            val loaded = Probe.open(page, (Drafts.active?.let { "~$it/" } ?: "") + args.getString(0).trimStart('/'))
            Thread.sleep(args.optLong(1, 600).coerceIn(0, 10_000))
            JSONObject().put("loaded", loaded).put("errors", JSONArray(page.console.since(mark).filter { it.startsWith("[error]") }))
        }
        "ui.eval" -> if (args.optBoolean(2)) {
            app.axiko.agent.Tools.pageEval(args.getString(0), args.optLong(1, 400), (MainActivity.current ?: error("Приложение не открыто")).page)
        } else {
            app.axiko.agent.Tools.pageEval(args.getString(0), args.optLong(1, 400))
        }
        // (selector?, owner?) → a JPEG in base64: the agent's own screen, or the owner's.
        "ui.shot" -> Probe.shot(
            if (args.optBoolean(1)) (MainActivity.current ?: error("Приложение не открыто")).page else Probe.bridge(),
            text(args, 0),
        )
        "ui.probe.release" -> Probe.release()
        // (on) — the whole display for the current screen: a game, a scene, a presentation.
        "ui.stage" -> MainActivity.current?.setStage(args.optBoolean(0, true)) != null

        // (on) — the chat button's page (ui/button/) says whether it has drawn a look for the
        // button; without one the native round button shows. Answers {bar}: whether the edge
        // under the button is the menu bar (the page also hears "button.edge" when that changes).
        "button.face" -> MainActivity.current?.setFace(args.optBoolean(0, false)) ?: JSONObject().put("bar", false)
        // The icon on the phone's home screen, one of the looks in Launcher. (Not "icon.set": that one gives
        // a module or an agent its icon.)
        "launcher.icon" -> Launcher.icon()
        "launcher.icon.set" -> Launcher.setIcon(args.getString(0))
        "launcher.icons" -> Launcher.icons()
        // The owner's scale of the whole interface, per cent; kept apart for a narrow and a wide screen.
        "ui.scale" -> MainActivity.current?.scaleInfo() ?: UiScale.info(false)
        "ui.scale.set" -> MainActivity.current?.setScale(args.getInt(0)) ?: UiScale.info(false).also { UiScale.set(false, args.getInt(0)) }

        "safe.set" -> MainActivity.current?.setSafeMode(args.getBoolean(0)) != null
        "safe.resetUi" -> {
            Workspace.snapshot("Перед сбросом интерфейса")
            Workspace.installFactory(App.instance, reset = args.optString(0, "ui/"))
            MainActivity.current?.reloadPages()
            true
        }

        "suspicions.state" -> ScreenSuspicions.state(App.instance)
        "suspicions.compare" -> ScreenSuspicions.compare(App.instance, args.getString(0)).apply {
            ScreenMerge.status(getString("path"), getString("revision"))?.let { put("merge", it) }
        }
        "update.state" -> AppUpdates.get(App.instance).state()
        "update.history" -> AppUpdates.get(App.instance).history(args.getString(0))
        "update.check" -> AppUpdates.get(App.instance).let { updates ->
            updates.check(manual = true)
            updates.state()
        }
        "sys.info" -> JSONObject()
            .put("safeMode", Workspace.safeMode)
            .put("language", I18n.language)
            .put("engineError", Engine.bootError)
            .put("android", Build.VERSION.RELEASE)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("version", App.instance.packageManager.getPackageInfo(App.instance.packageName, 0).versionName)

        // Static web files pages loaded (CDN libraries, fonts, images), kept for offline use.
        "webcache.info" -> WebCache.info()
        "webcache.clear" -> {
            WebCache.clear()
            true
        }

        "log.engine" ->JSONArray(Engine.host.console.tail(args.optInt(0, 100)))

        else -> throw IllegalArgumentException("Нет операции $method")
    }

    /** The workspace path of the screen in front of the owner; null on the home screen. */
    private fun where(): String? =
        MainActivity.current?.page?.location?.removePrefix(Pages.ORIGIN + "/")?.substringBefore('?')?.substringBefore('#')
            ?.takeIf { it.isNotBlank() && !it.startsWith("ui/home/") }

    private fun whereTitle(): String {
        val path = where() ?: return ""
        if (!path.startsWith("modules/")) return ""
        val id = path.removePrefix("modules/").substringBefore('/')
        return runCatching { JSONObject(File(Workspace.root, "modules/$id/module.json").readText()).optString("title") }
            .getOrDefault("").ifBlank { id }
    }

    private fun isAssistant(): Boolean {
        val resolver = App.instance.contentResolver
        return listOf("assistant", "voice_interaction_service").any {
            Settings.Secure.getString(resolver, it).orEmpty().contains(App.instance.packageName)
        }
    }

    /** Opens the system screen where a sense is granted: the app cannot grant these to itself. */
    private fun openSystemSettings(which: String): Boolean {
        val intent = when (which) {
            "screen" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "notices" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            "assistant" -> Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)
            "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + App.instance.packageName))
            "app" -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + App.instance.packageName))
            "files" -> Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + App.instance.packageName))
            else -> throw IllegalArgumentException("Нет такого раздела: $which")
        }
        App.instance.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }

    /** An optional text argument: absent, null and empty all mean "not given". */
    private fun own(name: String): String {
        require(!Secrets.shell(name)) { "Секрет «$name» принадлежит оболочке: скрипты его не читают и не меняют." }
        return name
    }

    private fun speechRequestId(options: JSONObject?): String? = options?.opt("id") as? String

    private fun tail(args: JSONArray, from: Int): JSONArray = JSONArray().apply {
        for (i in from until args.length()) put(args.get(i))
    }

    private fun text(args: JSONArray, index: Int): String? =
        if (args.isNull(index)) null else args.optString(index).takeIf { it.isNotBlank() }

    /** How a message sent while the agent works is to reach it: "steer", "after", or null for the owner's setting. */
    fun steer(args: JSONArray, index: Int): Boolean? = when (text(args, index)) {
        "steer" -> true
        "after" -> false
        else -> null
    }

    /** The result as the JSON text a page parses; null for "nothing". */
    fun encode(value: Any?): String? = when (value) {
        null, Unit, JSONObject.NULL -> null
        is String -> JSONObject.quote(value)
        is Number, is Boolean, is JSONObject, is JSONArray -> value.toString()
        else -> JSONObject.quote(value.toString())
    }
}

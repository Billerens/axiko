package app.axiko.update

import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import app.axiko.App
import app.axiko.MainActivity
import app.axiko.agent.SpecializedModels
import app.axiko.agent.Tasks
import app.axiko.core.I18n
import java.io.File
import java.util.concurrent.Executors

/** Owner-initiated download followed by the system's confirmation for an in-place update. */
internal object UpdateInstaller {
    const val ACTION = "app.axiko.update.INSTALL_RESULT"
    private const val SESSION = "update.installSession"
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var requestedVersion: String? = null
    private var permissionRequested = false
    private var dialog: AlertDialog? = null
    private var waiting = false
    private var sessionId: Int? = null
    private var confirmation: Intent? = null
    private val updates get() = AppUpdates.get(App.instance)
    private val checkIdle = Runnable { present() }

    fun agentBusy() = Tasks.running() || SpecializedModels.running()

    fun request(activity: MainActivity, version: String): Boolean {
        if (!MainActivity.visible || MainActivity.current !== activity || requestedVersion != null || sessionId != null) return false
        val state = updates.state()
        if (version.isBlank() || version != state.optString("version") || !state.optBoolean("canInstall")) return false
        requestedVersion = version
        if (agentBusy()) {
            error("Обновление отложено до завершения задач агента.")
            waitForIdle()
        } else begin(activity, version)
        return true
    }

    private fun begin(activity: MainActivity, version: String) {
        waiting = false
        if (activity.packageManager.canRequestPackageInstalls()) {
            updates.installStage("verifying")
            if (!updates.prepare(version) { result ->
                main.post {
                    if (requestedVersion != version) return@post
                    result.onSuccess { apk -> review(version, apk) }.onFailure { failure ->
                        clear()
                        if ((failure as? UpdateFailure)?.code != "cancelled") {
                            error("Не удалось подготовить обновление Axiko. Повторите попытку в настройках.")
                        }
                    }
                }
            }) clear()
        } else {
            updates.installStage("permission")
            dialog = AlertDialog.Builder(activity)
                .setTitle(I18n.t("Разрешите Axiko устанавливать обновления"))
                .setMessage(I18n.t("Android просит разрешить установку из этого источника. Затем вернитесь в Axiko."))
                .setOnCancelListener { clear() }
                .setNegativeButton(android.R.string.cancel) { _, _ -> clear() }
                .setPositiveButton(I18n.t("Открыть настройки Android")) { _, _ ->
                    val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", activity.packageName, null))
                    dialog = null
                    permissionRequested = true
                    runCatching { activity.startActivity(settings) }.onFailure {
                        clear()
                        error("Не удалось открыть установщик Android.")
                    }
                }.show().also { it.setOwnerActivity(activity) }
        }
    }

    fun resumed(activity: MainActivity) {
        if (permissionRequested) {
            permissionRequested = false
            if (activity.packageManager.canRequestPackageInstalls()) waitForIdle() else clear()
        } else if (waiting || confirmation != null) present()
    }

    fun activityDestroyed(activity: MainActivity) {
        if (dialog?.ownerActivity === activity) {
            dialog?.dismiss()
            dialog = null
            waitForIdle()
        }
    }

    private fun waitForIdle() {
        waiting = true
        updates.installStage("waiting")
        main.removeCallbacks(checkIdle)
        if (MainActivity.visible) main.postDelayed(checkIdle, 1_500L)
    }

    fun cancelWaiting(version: String): Boolean {
        if (!waiting || version != requestedVersion) return false
        sessionId?.let { id -> runCatching { App.instance.packageManager.packageInstaller.abandonSession(id) } }
        clear()
        return true
    }

    private fun review(version: String, apk: File) {
        val activity = MainActivity.current
        if (activity == null || !MainActivity.visible || !activity.hasWindowFocus() || agentBusy()) {
            waitForIdle()
            return
        }
        val state = updates.state()
        if (state.optString("version") != version) return clear()
        val affected = state.optJSONArray("affected")
        if (affected != null && affected.length() == 0) return stageWhenIdle(apk)
        val message = if (affected == null) I18n.t("Не удалось сравнить локальные файлы. Продолжить установку?")
            else I18n.t("В новой версии изменились файлы с вашими правками. Axiko сохранит локальные копии. Проверьте их после обновления.") +
                "\n\n" + (0 until affected.length()).joinToString("\n") { i ->
                    val row = affected.getJSONObject(i)
                    val path = row.getString("path")
                    val title = I18n.t(row.getString("title"))
                    if (title == path) path else "$title · $path"
                }
        updates.installStage("review")
        dialog = AlertDialog.Builder(activity)
            .setTitle(I18n.t("Проверка локальных изменений"))
            .setMessage(message)
            .setOnCancelListener { clear() }
            .setNegativeButton(android.R.string.cancel) { _, _ -> clear() }
            .setPositiveButton(I18n.t("Продолжить установку")) { _, _ ->
                dialog = null
                stageWhenIdle(apk)
            }.show().also { it.setOwnerActivity(activity) }
    }

    private fun stageWhenIdle(apk: File) {
        if (agentBusy() || !MainActivity.visible) return waitForIdle()
        updates.installStage("staging")
        worker.execute {
            val context = App.instance
            val installer = context.packageManager.packageInstaller
            val previous = App.prefs.getInt(SESSION, -1)
            if (previous >= 0) runCatching { installer.abandonSession(previous) }
            val staged = runCatching { stage(context, installer, apk) }
            main.post {
                staged.onSuccess { id ->
                    if (agentBusy()) {
                        runCatching { installer.abandonSession(id) }
                        waitForIdle()
                        return@post
                    }
                    sessionId = id
                    App.prefs.edit().putInt(SESSION, id).apply()
                    worker.execute {
                        runCatching { commit(context, installer, id) }.onFailure { failure ->
                            runCatching { installer.abandonSession(id) }
                            main.post {
                                clear()
                                Log.w("AxikoUpdate", "Could not commit the update session", failure)
                                error("Не удалось открыть установщик Android.")
                            }
                        }
                    }
                }.onFailure {
                    clear()
                    Log.w("AxikoUpdate", "Could not stage the verified update", it)
                    error("Не удалось открыть установщик Android.")
                }
            }
        }
    }

    private fun stage(context: Context, installer: PackageInstaller, apk: File): Int {
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            if (Build.VERSION.SDK_INT >= 33) setPackageSource(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { output ->
                    apk.inputStream().use { input -> input.copyTo(output) }
                    session.fsync(output)
                }
            }
            return id
        } catch (failure: Exception) {
            runCatching { installer.abandonSession(id) }
            throw failure
        }
    }

    private fun commit(context: Context, installer: PackageInstaller, id: Int) {
        val result = Intent(context, UpdateInstallReceiver::class.java).setAction(ACTION)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val callback = PendingIntent.getBroadcast(context, id, result, flags)
        installer.openSession(id).use { it.commit(callback.intentSender) }
    }

    fun result(context: Context, intent: Intent) {
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (id < 0 || id != App.prefs.getInt(SESSION, -1)) return
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                confirmation = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    else intent.getParcelableExtra(Intent.EXTRA_INTENT)
                sessionId = id
                if (requestedVersion == null) requestedVersion = updates.state().optString("version")
                updates.installStage("confirmation")
                if (confirmation != null) present()
                else {
                    runCatching { context.packageManager.packageInstaller.abandonSession(id) }
                    clear()
                    error("Не удалось открыть установщик Android.")
                }
            }
            PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> clear()
            else -> {
                clear()
                Log.w("AxikoUpdate", "Android refused the update, status $status")
                error("Android отклонил обновление Axiko.")
            }
        }
    }

    // Keep the system dialog waiting if Axiko was put in the background during download.
    fun present() {
        if (!waiting && confirmation == null) return
        val activity = MainActivity.current ?: return
        if (!MainActivity.visible || !activity.hasWindowFocus()) return
        if (agentBusy()) return waitForIdle()
        main.removeCallbacks(checkIdle)
        waiting = false
        val intent = confirmation ?: return begin(activity, requestedVersion ?: return clear())
        updates.installStage("confirmation")
        confirmation = null
        runCatching { activity.startActivity(intent) }.onFailure {
            sessionId?.let { id -> runCatching { activity.packageManager.packageInstaller.abandonSession(id) } }
            clear()
            error("Не удалось открыть установщик Android.")
        }
    }

    private fun clear() {
        main.removeCallbacks(checkIdle)
        sessionId = null
        dialog = null
        requestedVersion = null
        permissionRequested = false
        waiting = false
        confirmation = null
        App.prefs.edit().remove(SESSION).apply()
        updates.installStage(null)
    }

    private fun error(text: String) {
        val activity = MainActivity.current ?: return
        if (MainActivity.visible) Toast.makeText(activity, I18n.t(text), Toast.LENGTH_LONG).show()
    }
}

class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == UpdateInstaller.ACTION) UpdateInstaller.result(context, intent)
    }
}

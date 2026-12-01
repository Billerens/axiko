package app.axiko.core

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import app.axiko.App
import app.axiko.MainActivity
import app.axiko.R

/**
 * The owner's say on a browser that asks to be let into the hub ([LanAccess.ask]). With the app
 * on screen it is a dialog; otherwise a notification with both answers, and the dialog once the
 * app is opened. Both name the browser, its address and the code the browser shows, so the owner
 * allows the browser in front of them and not another one asking at the same moment.
 */
object LanPrompt {
    private const val CHANNEL = "axiko-access"
    private val main = Handler(Looper.getMainLooper())
    private val dialogs = HashMap<String, AlertDialog>()
    private var access: LanAccess? = null

    fun attach(access: LanAccess) {
        this.access = access
        access.onAsk = { ask -> main.post { show(ask) } }
        access.onSettled = { ask -> main.post { clear(ask.ref) } }
        App.instance.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                // After the activity's own onResume, which is where it says it is on screen.
                if (activity is MainActivity) main.post { access.waiting().forEach { show(it) } }
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) {
                if (activity is MainActivity) dialogs.clear()
            }
        })
    }

    private fun lines(ask: LanAccess.Ask): List<String> = listOf(
        ask.label.ifEmpty { I18n.t("Браузер") },
        ask.address,
        I18n.t("Код в браузере: ${ask.code}"),
    )

    private fun show(ask: LanAccess.Ask) {
        if (ask.state != LanAccess.WAITING) return
        val activity = MainActivity.current?.takeIf { MainActivity.visible && !it.isFinishing }
        if (activity == null) {
            notify(ask)
        } else {
            manager().cancel(ask.ref, 0)
            if (dialogs[ask.ref]?.isShowing == true) return
            dialogs[ask.ref] = AlertDialog.Builder(activity)
                .setTitle(I18n.t("Впустить браузер?"))
                .setMessage(lines(ask).joinToString("\n"))
                .setCancelable(false)
                .setPositiveButton(I18n.t("Впустить")) { _, _ -> access?.answer(ask.ref, true) }
                .setNegativeButton(I18n.t("Отклонить")) { _, _ -> access?.answer(ask.ref, false) }
                .show()
        }
        // An ask nobody answered goes away by itself: looking at the list settles the ones whose time is up.
        main.postDelayed({ access?.waiting() }, LanAccess.ASK_TTL + 1_000)
    }

    private fun clear(ref: String) {
        manager().cancel(ref, 0)
        dialogs.remove(ref)?.takeIf { it.isShowing }?.let { runCatching { it.dismiss() } }
    }

    private fun manager() = App.instance.getSystemService(NotificationManager::class.java)

    private fun notify(ask: LanAccess.Ask) {
        val app = App.instance
        manager().createNotificationChannel(NotificationChannel(CHANNEL, I18n.t("Axiko: вход с компьютера"), NotificationManager.IMPORTANCE_HIGH))
        fun answer(allow: Boolean) = PendingIntent.getBroadcast(
            app, (ask.ref + allow).hashCode(),
            Intent(app, Answer::class.java).putExtra("ref", ask.ref).putExtra("allow", allow),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val open = PendingIntent.getActivity(
            app, ask.ref.hashCode(), Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = lines(ask).joinToString(" · ")
        manager().notify(
            ask.ref, 0,
            Notification.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_spark)
                .setContentTitle(I18n.t("Впустить браузер?"))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setCategory(Notification.CATEGORY_STATUS)
                .setTimeoutAfter(LanAccess.ASK_TTL)
                .setAutoCancel(true)
                // Letting a browser in from a locked phone takes unlocking it.
                .addAction(
                    Notification.Action.Builder(null, I18n.t("Впустить"), answer(true))
                        .apply { if (Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true) }.build(),
                )
                .addAction(Notification.Action.Builder(null, I18n.t("Отклонить"), answer(false)).build())
                .build(),
        )
    }

    class Answer : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val ref = intent.getStringExtra("ref") ?: return
            Lan.access.answer(ref, intent.getBooleanExtra("allow", false))
            context.getSystemService(NotificationManager::class.java).cancel(ref, 0)
        }
    }
}

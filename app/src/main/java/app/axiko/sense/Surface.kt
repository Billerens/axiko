package app.axiko.sense

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.TileService
import app.axiko.MainActivity
import app.axiko.core.Engine

/** The tile in the quick settings shade: one tap to ask Axiko about whatever is on the screen. */
class AskTile : TileService() {
    override fun onClick() {
        val open = Intent(this, MainActivity::class.java).putExtra("assist", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        Engine.pool.execute { Assist.captureNow() }
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 7, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(open)
        }
    }
}

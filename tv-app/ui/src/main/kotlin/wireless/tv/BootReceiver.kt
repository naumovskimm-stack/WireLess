package wireless.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Starts sharing after a TV restart or an update of this app, once a PC is paired. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (Settings(context.applicationContext).paired != null) ShareService.start(context)
    }
}

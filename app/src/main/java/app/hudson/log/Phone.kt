package app.hudson.log

import android.app.ActivityManager
import android.app.NotificationManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import app.hudson.widget.Widgets

/** What decides whether the app can do its job right now, and cannot be worked out afterwards. */
internal object Phone {
    fun state(context: Context): Map<String, Any?> {
        fun <T> ask(block: () -> T): T? = runCatching(block).getOrNull()
        val network = ask {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val caps = manager.getNetworkCapabilities(manager.activeNetwork)
            when {
                caps == null -> "none"
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> "no internet"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
                else -> "other"
            }
        }
        val power = context.getSystemService(PowerManager::class.java)
        return mapOf(
            "network" to network,
            "saver" to ask { power.isPowerSaveMode },
            "restricted" to ask { context.getSystemService(ActivityManager::class.java).isBackgroundRestricted },
            "bucket" to ask { context.getSystemService(UsageStatsManager::class.java).appStandbyBucket },
            "notifications" to ask { context.getSystemService(NotificationManager::class.java).areNotificationsEnabled() },
            "widgets" to ask { Widgets.ids(context).size },
        )
    }
}

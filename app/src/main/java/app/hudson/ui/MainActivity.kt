package app.hudson.ui

import android.Manifest
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import app.hudson.data.Graph
import app.hudson.log.Log
import app.hudson.update.RescueActivity
import app.hudson.update.StartGuard
import app.hudson.update.UpdateState
import app.hudson.work.Scheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!StartGuard.mayOpen(this)) {
            Log.error("rescue")
            startActivity(Intent(this, RescueActivity::class.java))
            finish()
            return
        }
        enableEdgeToEdge()
        Graph.init(applicationContext)
        if (savedInstanceState == null) showFavoriteFrom(intent)
        val ask = intent?.getBooleanExtra(EXTRA_ASK_NOTIFICATIONS, false) == true
        setContent {
            val settings by Graph.settings.flow.collectAsStateWithLifecycle(initialValue = null)
            HudsonTheme(matchPhone = settings?.matchPhone == true) {
                HudsonRoot(askNotificationsOnStart = ask)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        onScreen = true
        Log.info("open")
        // Not at process start: a tap on the widget must not wait for WorkManager.
        lifecycleScope.launch(Dispatchers.Default) {
            Scheduler.ensureUpkeep(applicationContext)
            if (Log.crashedBefore()) {
                Graph.logUpload.hurry()
                Scheduler.upkeepSoon(applicationContext)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        onScreen = false
        StartGuard.left(this)
        Log.info("close")
        if (isChangingConfigurations || Graph.updates.flow.value !is UpdateState.Available) return
        val app = applicationContext
        // Not this screen's own scope, which may be gone before the job is booked.
        CoroutineScope(Dispatchers.Default).launch { if (Graph.settings.current().autoUpdate) Scheduler.upkeepSoon(app, delayMinutes = 15) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        showFavoriteFrom(intent)
    }

    /** Opened from a widget: show the station that widget was showing. */
    private fun showFavoriteFrom(intent: Intent?) {
        val index = intent?.getIntExtra(EXTRA_FAVORITE, -1) ?: -1
        if (index < 0) return
        lifecycleScope.launch {
            Graph.init(applicationContext)
            Graph.settings.update { it.copy(appFavorite = index) }
        }
    }

    companion object {
        /** The app is being looked at: not the moment to replace it. */
        @Volatile var onScreen = false
            private set

        const val EXTRA_FAVORITE = "favorite_index"
        const val EXTRA_ASK_NOTIFICATIONS = "ask_notifications"
        val NOTIFICATION_PERMISSION = Manifest.permission.POST_NOTIFICATIONS
    }
}

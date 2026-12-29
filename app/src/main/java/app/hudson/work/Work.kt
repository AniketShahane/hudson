package app.hudson.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.hudson.data.Graph
import app.hudson.domain.Boards
import app.hudson.domain.LivePlan
import app.hudson.domain.RefreshPlan
import app.hudson.domain.at
import app.hudson.log.Log
import app.hudson.notify.LiveNotifier
import app.hudson.widget.MinuteTicker
import app.hudson.widget.Widgets
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/** Fetches the feed and redraws every widget, then books the next fetch. */
class RefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = logged("refresh") {
        Graph.init(applicationContext)
        val fetched = Graph.feed.refresh(maxAgeMs = 20_000)
        Widgets.repaintAll(applicationContext)
        MinuteTicker.plan(applicationContext)
        Scheduler.ensureUpkeep(applicationContext)
        Scheduler.planNext(applicationContext)
        if (fetched.isSuccess || runAttemptCount >= 2) Result.success() else Result.retry()
    }
}

/** Twice a day: a look for a new version, and the day's log on its way. */
class UpkeepWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = logged("upkeep") {
        Graph.init(applicationContext)
        val settings = Graph.settings.current()
        // The log first: an update that installs itself ends this process.
        val sent = Graph.logUpload.send(settings.sendLog)
        Graph.updates.inBackground(settings.autoUpdate, tracking = LivePlan.active(settings.liveUntilMs, System.currentTimeMillis()))
        if (sent || runAttemptCount >= 3) Result.success() else Result.retry()
    }
}

/** Writes down how a job went, above all when Android stopped it or it broke. */
private suspend fun CoroutineWorker.logged(name: String, block: suspend () -> ListenableWorker.Result): ListenableWorker.Result {
    val began = System.currentTimeMillis()
    try {
        return block().also { Log.info("job", "name" to name, "ms" to System.currentTimeMillis() - began, "result" to it.javaClass.simpleName, "try" to runAttemptCount) }
    } catch (e: CancellationException) {
        Log.warn("job.stopped", "name" to name, "ms" to System.currentTimeMillis() - began, "reason" to stopReason)
        throw e
    } catch (e: Exception) {
        Log.error("job.failed", "name" to name, error = e)
        throw e
    }
}

/** One beat of a Live Update the user started: refresh, repost, book the next beat. */
class LiveWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = logged("live") { beat() }

    private suspend fun beat(): Result {
        Graph.init(applicationContext)
        val now = System.currentTimeMillis()
        val settings = Graph.settings.current()
        if (!LivePlan.active(settings.liveUntilMs, now)) {
            LiveNotifier.cancel(applicationContext)
            return Result.success()
        }
        Graph.feed.refresh(maxAgeMs = 15_000)
        val feed = Graph.feed.cached()
        val favorite = settings.favorites.at(settings.liveFavorite)
        // The time after the fetch, not before it: a slow network must not put a departed train back on the card.
        val painted = System.currentTimeMillis()
        val board = Boards.build(favorite, feed, painted)
        LiveNotifier.post(applicationContext, LivePlan.card(board, painted, settings.liveUntilMs))
        Widgets.repaintAll(applicationContext)
        // A last beat at the end tidies the card away even if the system has not timed it out.
        val next = LivePlan.nextTick(System.currentTimeMillis(), settings.liveUntilMs, board.next?.atMs) ?: settings.liveUntilMs
        Scheduler.liveAt(applicationContext, next)
        return Result.success()
    }
}

object Scheduler {
    private const val PERIODIC = "refresh-periodic"
    private const val NEXT = "refresh-next"
    private const val NOW = "refresh-now"
    private const val LIVE = "live"
    private const val UPKEEP = "upkeep"

    private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** The 15-minute floor (WorkManager's minimum) while any widget exists. */
    fun ensurePeriodic(context: Context) {
        val request = PeriodicWorkRequestBuilder<RefreshWorker>(15, TimeUnit.MINUTES).setConstraints(network).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /** Unlike the rest, not tied to a widget: the app keeps itself current and says when it is unwell. */
    fun ensureUpkeep(context: Context) {
        val terms = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build()
        val request = PeriodicWorkRequestBuilder<UpkeepWorker>(12, TimeUnit.HOURS).setInitialDelay(1, TimeUnit.HOURS).setConstraints(terms).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(UPKEEP, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /**
     * Not at the next half day but in [delayMinutes]: the app crashed since it last ran, so its log goes
     * now; or it was just left with an update waiting, which goes in once it is clear nobody is coming back.
     */
    fun upkeepSoon(context: Context, delayMinutes: Long = 0) {
        val request = OneTimeWorkRequestBuilder<UpkeepWorker>().setInitialDelay(delayMinutes, TimeUnit.MINUTES).setConstraints(network).build()
        WorkManager.getInstance(context).enqueueUniqueWork("$UPKEEP-soon", ExistingWorkPolicy.REPLACE, request)
    }

    fun stopAll(context: Context) {
        val wm = WorkManager.getInstance(context)
        listOf(PERIODIC, NEXT, NOW).forEach { wm.cancelUniqueWork(it) }
    }

    /** A fetch as soon as possible, e.g. after a tap on the widget. */
    fun refreshNow(context: Context) {
        val request = OneTimeWorkRequestBuilder<RefreshWorker>()
            .setConstraints(network)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        // KEEP: a second request while one is running must not cancel it and start over.
        WorkManager.getInstance(context).enqueueUniqueWork(NOW, ExistingWorkPolicy.KEEP, request)
    }

    /** Books a fetch just after the first train on any widget leaves. */
    suspend fun planNext(context: Context) {
        if (Widgets.ids(context).isEmpty()) return
        val now = System.currentTimeMillis()
        val settings = Graph.settings.current()
        val feed = Graph.feed.cached()
        val boards = settings.favorites.map { Boards.build(it, feed, now) }
        val delay = RefreshPlan.nextAt(boards, now) - now
        val request = OneTimeWorkRequestBuilder<RefreshWorker>()
            .setConstraints(network)
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .build()
        // Called last by the worker that may itself be NEXT: replacing it then cancels nothing that matters.
        WorkManager.getInstance(context).enqueueUniqueWork(NEXT, ExistingWorkPolicy.REPLACE, request)
    }

    fun liveAt(context: Context, atMs: Long) {
        val delay = (atMs - System.currentTimeMillis()).coerceAtLeast(0)
        val request = OneTimeWorkRequestBuilder<LiveWorker>().setInitialDelay(delay, TimeUnit.MILLISECONDS).build()
        WorkManager.getInstance(context).enqueueUniqueWork(LIVE, ExistingWorkPolicy.REPLACE, request)
    }

    fun cancelLive(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(LIVE)
    }
}

/** Starting, switching and stopping the commute Live Update. */
object LiveSession {
    /**
     * Shows the card at once from the trains already known, so the tap has an answer straight away,
     * then hands over to the worker that keeps it fresh. A card that could not be shown leaves no
     * session behind, so the app never claims to be tracking when nothing is on the lock screen.
     */
    suspend fun start(context: Context, favoriteIndex: Int): LiveNotifier.Result {
        Graph.init(context)
        val now = System.currentTimeMillis()
        Graph.settings.update { it.copy(liveFavorite = favoriteIndex, liveUntilMs = now + it.liveMinutes * 60_000L) }
        val settings = Graph.settings.current()
        val card = LivePlan.card(Boards.build(settings.favorites.at(settings.liveFavorite), Graph.feed.cached(), now), now, settings.liveUntilMs)
        val result = LiveNotifier.post(context, card)
        if (result == LiveNotifier.Result.FAILED) Log.error("track.failed") else Log.info("track", "result" to result.name)
        if (result == LiveNotifier.Result.BLOCKED || result == LiveNotifier.Result.FAILED) {
            Graph.settings.update { it.copy(liveUntilMs = 0) }
            return result
        }
        Scheduler.liveAt(context, now)
        return result
    }

    suspend fun next(context: Context) {
        Graph.init(context)
        Graph.settings.update { it.copy(liveFavorite = it.liveFavorite + 1) }
        Scheduler.liveAt(context, System.currentTimeMillis())
    }

    suspend fun stop(context: Context) {
        Graph.init(context)
        Graph.settings.update { it.copy(liveUntilMs = 0) }
        Scheduler.cancelLive(context)
        LiveNotifier.cancel(context)
        Widgets.repaintAll(context)
    }
}

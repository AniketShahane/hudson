package app.hudson.update

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.provider.Settings
import app.hudson.BuildConfig
import app.hudson.R
import app.hudson.domain.Release
import app.hudson.log.Log
import app.hudson.ui.MainActivity
import app.hudson.widget.Widgets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** What the app knows about a newer version of itself. */
sealed interface UpdateState {
    data object None : UpdateState
    data class Available(val release: Release) : UpdateState
    data class Downloading(val release: Release, val percent: Int) : UpdateState
    data class Installing(val release: Release) : UpdateState

    /** Android has not been told yet that Hudson may install its own updates. */
    data class NeedsPermission(val release: Release) : UpdateState
    data class Failed(val release: Release, val reason: String) : UpdateState
}

/**
 * Updates the sideloaded app from its GitHub releases. It looks once an hour at most, when the app
 * opens, and twice a day in the background; it installs when asked, or by itself when the app is not in use. The APK must match the published
 * hash, be this app, be newer, and be signed with the key of the copy already installed. The
 * Google Play build never does any of this: Play updates it.
 */
class Updater(
    context: Context,
    private val client: OkHttpClient,
    private val enabled: Boolean = BuildConfig.SELF_UPDATE,
    private val home: String = BuildConfig.UPDATES_HOME,
) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = Mutex()
    private val state = MutableStateFlow<UpdateState>(remembered())
    val flow: StateFlow<UpdateState> = state

    val installedCode: Long get() = app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode

    /** The release found last time, so the offer is there at once and without a network. */
    private fun remembered(): UpdateState {
        if (!enabled) return UpdateState.None
        val release = prefs.getString(KEY_RELEASE, null)?.let { runCatching { Release.parse(it, home) }.getOrNull() }
        return if (release != null && release.newerThan(installedCode)) UpdateState.Available(release) else UpdateState.None
    }

    /** Looks for a newer release, unless one was looked for recently. Returns whether the look succeeded or was not needed. */
    suspend fun check(force: Boolean = false): Boolean {
        if (!enabled) return true
        val now = System.currentTimeMillis()
        if (!force && !Release.due(prefs.getLong(KEY_CHECKED, 0), now, BuildConfig.UPDATE_CHECK_MS)) return true
        if (state.value is UpdateState.Downloading || state.value is UpdateState.Installing) return true
        return try {
            val body = withContext(Dispatchers.IO) {
                client.newCall(Request.Builder().url(Release.latest(home)).header("Cache-Control", "no-cache").build()).execute().use {
                    if (!it.isSuccessful) throw IOException("Releases answered ${it.code}")
                    it.body.string()
                }
            }
            val release = Release.parse(body, home)
            prefs.edit().putLong(KEY_CHECKED, now).putString(KEY_RELEASE, body).apply()
            val newer = release.newerThan(installedCode)
            Log.info("update.checked", "installed" to installedCode, "latest" to release.versionCode)
            state.value = if (newer) UpdateState.Available(release) else UpdateState.None
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.warn("update.check.failed", error = e)
            false
        }
    }

    /** The one button: allow, download and install, whichever is needed next. */
    fun install() {
        val release = when (val now = state.value) {
            is UpdateState.Available -> now.release
            is UpdateState.Failed -> now.release
            is UpdateState.NeedsPermission -> now.release
            else -> return
        }
        if (!app.packageManager.canRequestPackageInstalls()) {
            state.value = UpdateState.NeedsPermission(release)
            runCatching {
                app.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", app.packageName, null))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            return
        }
        scope.launch { fetchAndInstall(release) }
    }

    /**
     * From a background job: look, and either install (when that is switched on, this is a good moment
     * and the network is free) or say once that there is something to install. Each version is tried
     * unasked only once, so one that will not install does not keep trying.
     */
    suspend fun inBackground(automatic: Boolean, tracking: Boolean) {
        if (!enabled) return
        check()
        val release = (state.value as? UpdateState.Available ?: return).release
        val good = Release.mayInstallUnasked(automatic, MainActivity.onScreen, tracking)
        val allowed = app.packageManager.canRequestPackageInstalls() && prefs.getLong(KEY_TRIED, 0) < release.versionCode
        when {
            MainActivity.onScreen -> Unit
            automatic && allowed && (!good || !unmetered()) -> Log.info("update.waits", "latest" to release.versionCode, "tracking" to tracking)
            automatic && allowed -> {
                prefs.edit().putLong(KEY_TRIED, release.versionCode).commit()
                withContext(Dispatchers.IO) { fetchAndInstall(release) }
            }
            else -> tell(release)
        }
    }

    private fun unmetered(): Boolean =
        app.getSystemService(ConnectivityManager::class.java).let { it.activeNetwork != null && !it.isActiveNetworkMetered }

    private fun fetchAndInstall(release: Release) {
        if (!busy.tryLock()) return
        try {
            Log.info("update.starts", "from" to installedCode, "to" to release.versionCode)
            state.value = UpdateState.Downloading(release, 0)
            val apk = download(release)
            verify(apk, release)
            state.value = UpdateState.Installing(release)
            commit(apk, release)
        } catch (e: Exception) {
            Log.error("update.failed", "to" to release.versionCode, error = e)
            // Android's own words help nobody here; the log has them.
            failed(if (e is IOException) "The download did not work" else "Android could not install it")
        } finally {
            busy.unlock()
        }
    }

    internal fun download(release: Release): File {
        val dir = File(app.cacheDir, "updates").apply { deleteRecursively(); mkdirs() }
        val file = File(dir, "hudson.apk")
        val digest = MessageDigest.getInstance("SHA-256")
        // An APK takes longer than a feed: the shared client's 15-second limit is lifted for this one call.
        val slow = client.newBuilder().callTimeout(5, TimeUnit.MINUTES).readTimeout(30, TimeUnit.SECONDS).build()
        slow.newCall(Request.Builder().url(release.apkUrl).build()).execute().use { response ->
            if (!response.isSuccessful) throw IOException("The download answered ${response.code}")
            var done = 0L
            file.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                val input = response.body.byteStream()
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    done += n
                    if (done > release.size) throw IOException("The download is larger than published")
                    out.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                    state.value = UpdateState.Downloading(release, (done * 100 / release.size).toInt())
                }
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        if (hash != release.sha256) throw IOException("The download does not match the published file")
        return file
    }

    private fun verify(apk: File, release: Release) {
        val pm = app.packageManager
        val theirs = pm.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES) ?: throw IOException("The download is not an app")
        val ours = pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        if (theirs.packageName != app.packageName) throw IOException("The download is another app")
        if (theirs.longVersionCode != release.versionCode || theirs.longVersionCode <= ours.longVersionCode) throw IOException("The download is not a newer version")
        if (signers(theirs).isEmpty() || signers(theirs) != signers(ours)) throw IOException("The download is signed by someone else")
    }

    private fun signers(info: PackageInfo): Set<String> =
        info.signingInfo?.apkContentsSigners.orEmpty().map { it.toCharsString() }.toSet()

    private fun commit(apk: File, release: Release) {
        val installer = app.packageManager.packageInstaller
        // One left from a try that was never answered would only take up space.
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setSize(apk.length())
            // An app updating itself may skip Android's question; where it may not, Android asks as usual.
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("hudson.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val answer = Intent(app, UpdateReceiver::class.java).setAction(ACTION_STATUS)
            // Mutable: Android adds the outcome to it. The intent names its receiver, so nobody else can get it.
            val pending = PendingIntent.getBroadcast(app, id, answer, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            session.commit(pending.intentSender)
        }
    }

    internal fun failed(reason: String) {
        val release = when (val now = state.value) {
            is UpdateState.Downloading -> now.release
            is UpdateState.Installing -> now.release
            is UpdateState.Available -> now.release
            else -> return
        }
        state.value = UpdateState.Failed(release, reason)
    }

    /** Android wants a person's yes. Ask if the app is on screen; otherwise leave a note that leads there. */
    internal fun ask(question: Intent?) {
        val release = (state.value as? UpdateState.Installing)?.release
        Log.info("update.asks", "onScreen" to MainActivity.onScreen)
        if (MainActivity.onScreen && question != null) {
            if (runCatching { app.startActivity(question.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isFailure) failed("Android could not ask to install it")
            // Some phones say nothing when the question is waved away, so the button must not be lost.
            else release?.let { state.value = UpdateState.Available(it) }
        } else if (release != null) {
            state.value = UpdateState.Available(release)
            tell(release)
        }
    }

    /** The person said no to Android's question: the offer simply stays. */
    internal fun declined() {
        (state.value as? UpdateState.Installing)?.let { state.value = UpdateState.Available(it.release) }
    }

    /** One quiet notification per version, for someone who only ever sees the widget. */
    private fun tell(release: Release) {
        if (prefs.getLong(KEY_TOLD, 0) >= release.versionCode) return
        val nm = app.getSystemService(NotificationManager::class.java)
        if (!nm.areNotificationsEnabled()) return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, app.getString(R.string.channel_updates), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        nm.notify(
            NOTIFICATION,
            Notification.Builder(app, CHANNEL).setSmallIcon(R.drawable.ic_stat_train)
                .setContentTitle(app.getString(R.string.update_ready, release.versionName))
                .setContentText(release.notes.ifEmpty { app.getString(R.string.update_open) })
                .setContentIntent(open).setAutoCancel(true).build(),
        )
        prefs.edit().putLong(KEY_TOLD, release.versionCode).apply()
    }

    /** For the screenshot walkthrough. */
    @androidx.annotation.VisibleForTesting
    internal fun show(now: UpdateState) { state.value = now }

    companion object {
        const val ACTION_STATUS = "app.hudson.UPDATE_STATUS"
        const val CHANNEL = "updates"
        const val NOTIFICATION = 77
        private const val KEY_RELEASE = "release"
        private const val KEY_CHECKED = "checked_at"
        private const val KEY_TOLD = "told"
        private const val KEY_TRIED = "tried"
    }
}

/** Hears how an install went, and tidies up once a new version is in place. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        app.hudson.data.Graph.init(context)
        val updates = app.hudson.data.Graph.updates
        when (intent.action) {
            Updater.ACTION_STATUS -> when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> updates.ask(intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
                PackageInstaller.STATUS_SUCCESS -> Unit
                PackageInstaller.STATUS_FAILURE_ABORTED -> updates.declined()
                else -> {
                    val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    Log.error("update.refused", "status" to status, "message" to message)
                    updates.failed(Release.refusal(status, message))
                }
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Log.info("update.done", "code" to BuildConfig.VERSION_CODE)
                context.getSystemService(NotificationManager::class.java).cancel(Updater.NOTIFICATION)
                File(context.cacheDir, "updates").deleteRecursively()
                val done = goAsync()
                CoroutineScope(Dispatchers.Default).launch {
                    try { runCatching { Widgets.repaintAll(context) } } finally { done.finish() }
                }
            }
        }
    }
}

package app.hudson.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.hudson.BuildConfig
import app.hudson.core.Network
import app.hudson.core.Station
import app.hudson.data.feed.AlertsSnapshot
import app.hudson.data.feed.FeedSnapshot
import app.hudson.data.feed.PathAlerts
import app.hudson.data.feed.PathTimetable
import app.hudson.data.feed.RidePathFeed
import app.hudson.data.feed.Timetable
import app.hudson.domain.Favorite
import app.hudson.log.Log
import app.hudson.log.LogUpload
import app.hudson.update.Updater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Where a raw feed comes from. Swapped for a fixed sample in tests. */
fun interface FeedSource {
    suspend fun fetch(): String
}

class HttpFeedSource(private val client: OkHttpClient, private val url: String = RidePathFeed.URL) : FeedSource {
    override suspend fun fetch(): String = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("PATH feed answered ${response.code}")
            response.body.string()
        }
    }

    companion object {
        fun client(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * The last good copy of the feed, kept on disk so a widget redraw, a reboot or a dead zone
 * underground still has trains to show. One fetch serves every station.
 */
class FeedRepository(context: Context, @Volatile var source: FeedSource) {
    private val file = File(context.filesDir, "ridepath.json")
    private val state = MutableStateFlow<FeedSnapshot?>(null)

    /** The copy in memory, for screens and widgets that should redraw the moment a fetch lands. */
    val flow: StateFlow<FeedSnapshot?> = state

    suspend fun cached(): FeedSnapshot? = state.value ?: withContext(Dispatchers.IO) {
        if (!file.exists()) null
        else runCatching { RidePathFeed.parse(file.readText(), file.lastModified()) }.getOrNull()?.also { state.value = it }
    }

    /** Fetches unless the copy we have is younger than [maxAgeMs]. */
    suspend fun refresh(maxAgeMs: Long = 0): Result<FeedSnapshot> {
        val now = System.currentTimeMillis()
        cached()?.let { if (now - it.fetchedAtMs < maxAgeMs) return Result.success(it) }
        return runCatching {
            val body = source.fetch()
            val snapshot = RidePathFeed.parse(body, now) // throws on a broken body, so a bad answer never replaces a good copy
            withContext(Dispatchers.IO) {
                val tmp = File(file.parentFile, "ridepath.tmp")
                tmp.writeText(body)
                tmp.setLastModified(now)
                if (!tmp.renameTo(file)) { file.writeText(body); file.setLastModified(now) }
            }
            state.value = snapshot
            snapshot
        }.onSuccess { s ->
            // Which platforms the feed leaves empty: at night some are, by day none should be.
            val seen = s.arrivals.mapTo(HashSet()) { it.station to it.direction }
            val empty = Station.entries.flatMap { st -> Network.directions(st).filter { st to it !in seen }.map { "${st.code}:${it.feedLabel}" } }
            Log.info(
                "feed", "ms" to System.currentTimeMillis() - now, "trains" to s.arrivals.size, "past" to s.arrivals.count { it.atMs < now },
                "unknownTo" to s.arrivals.count { it.target == null }, "empty" to empty.joinToString(" ").ifEmpty { null },
            )
        }.onFailure { failure("feed.failed", now, it) }
    }
}

/** A fetch that was only cut short, because the screen closed or the job was stopped, is not a fault. */
private fun failure(event: String, sinceMs: Long, error: Throwable) {
    if (error !is kotlinx.coroutines.CancellationException) Log.warn(event, "ms" to System.currentTimeMillis() - sinceMs, error = error)
}

/**
 * PATH's alerts, kept the same way as the trains: the last good copy on disk, shown at once and
 * refreshed while the app is open. Nothing fetches alerts in the background.
 */
class AlertsRepository(context: Context, @Volatile var source: FeedSource) {
    private val file = File(context.filesDir, "alerts.json")
    private val state = MutableStateFlow<AlertsSnapshot?>(null)
    val flow: StateFlow<AlertsSnapshot?> = state

    suspend fun cached(): AlertsSnapshot? = state.value ?: withContext(Dispatchers.IO) {
        if (!file.exists()) null
        else runCatching { PathAlerts.parse(file.readText(), file.lastModified()) }.getOrNull()?.also { state.value = it }
    }

    suspend fun refresh(maxAgeMs: Long = 0): Result<AlertsSnapshot> {
        val now = System.currentTimeMillis()
        cached()?.let { if (now - it.fetchedAtMs < maxAgeMs) return Result.success(it) }
        return runCatching {
            val body = source.fetch()
            val snapshot = PathAlerts.parse(body, now)
            withContext(Dispatchers.IO) {
                file.writeText(body)
                file.setLastModified(now)
            }
            state.value = snapshot
            snapshot
        }.onSuccess { Log.info("alerts", "ms" to System.currentTimeMillis() - now, "count" to it.messages.size) }
            .onFailure { failure("alerts.failed", now, it) }
    }
}

/** Where PATH's timetable zip comes from. Swapped for a fixed sample in tests. */
fun interface BytesSource {
    suspend fun fetch(): ByteArray
}

class HttpBytesSource(private val client: OkHttpClient, private val url: String = PathTimetable.URL) : BytesSource {
    override suspend fun fetch(): ByteArray = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("PATH timetable answered ${response.code}")
            if (response.body.contentLength() > MAX_BYTES) throw IOException("PATH timetable is unexpectedly large")
            response.body.bytes()
        }
    }

    private companion object {
        const val MAX_BYTES = 20L * 1024 * 1024
    }
}

/**
 * PATH's published timetable, for the planned trains listed after the live ones. Downloaded by
 * the phone (about 120 kB) at most once a week while it is current, once a day once it has run
 * out (PATH posts the next one late), and never in the background: only when the app is open.
 * Kept on disk in [Timetable]'s own small shape, so the zip is read once per download.
 */
class TimetableRepository(context: Context, @Volatile var source: BytesSource) {
    private val file = File(context.filesDir, "timetable.json")
    private val state = MutableStateFlow<Timetable?>(null)
    val flow: StateFlow<Timetable?> = state

    /** A failed download is not retried every time the app comes to the front. */
    @Volatile private var lastTryMs = 0L

    suspend fun cached(): Timetable? = state.value ?: withContext(Dispatchers.IO) {
        if (!file.exists()) null
        else runCatching { PathTimetable.decode(file.readText()) }.getOrNull()?.also { state.value = it }
    }

    /** Whether [have] (null: nothing yet) should be fetched again at [nowMs]. */
    fun due(have: Timetable?, nowMs: Long): Boolean {
        if (nowMs - lastTryMs < RETRY_MS) return false
        if (have == null) return true
        val age = nowMs - have.fetchedAtMs
        val runningOut = !have.current(nowMs + 2 * DAY_MS)
        return age > WEEK_MS || (runningOut && age > DAY_MS)
    }

    suspend fun refresh(nowMs: Long = System.currentTimeMillis()): Result<Timetable?> {
        val have = cached()
        if (!due(have, nowMs)) return Result.success(have)
        lastTryMs = nowMs
        return runCatching {
            val zip = source.fetch()
            val fresh = withContext(Dispatchers.Default) { PathTimetable.read(zip, nowMs) } // throws on a bad file, so it never replaces a good copy
            // A download that has run out never replaces a copy that is still good.
            val keep = if (have != null && have.current(nowMs) && !fresh.current(nowMs)) have.copy(fetchedAtMs = nowMs) else fresh
            withContext(Dispatchers.IO) {
                val tmp = File(file.parentFile, "timetable.tmp")
                tmp.writeText(PathTimetable.encode(keep))
                if (!tmp.renameTo(file)) file.writeText(tmp.readText())
            }
            state.value = keep
            Log.info("timetable", "ms" to System.currentTimeMillis() - nowMs, "bytes" to zip.size, "current" to fresh.current(nowMs), "kept" to (keep !== fresh))
            keep
        }.onFailure { failure("timetable.failed", nowMs, it) }
    }

    private companion object {
        const val DAY_MS = 24 * 3_600_000L
        const val WEEK_MS = 7 * DAY_MS
        const val RETRY_MS = 3_600_000L
    }
}

data class Settings(
    val favorites: List<Favorite> = Favorite.defaults,
    /** Which favorite the app shows. Each widget keeps its own. */
    val appFavorite: Int = 0,
    val liveMinutes: Int = 30,
    val liveUntilMs: Long = 0,
    val liveFavorite: Int = 0,
    /** Draw the app and widget in the phone's Material You colours rather than the line colours. */
    val matchPhone: Boolean = false,
    /** Install new versions by itself, when the app is not in use. */
    val autoUpdate: Boolean = true,
    /** Send the app's log once a day, so faults can be found. */
    val sendLog: Boolean = true,
)

private val Context.store by preferencesDataStore(name = "settings")

class SettingsStore(private val context: Context) {
    private object Keys {
        val favorites = stringPreferencesKey("favorites")
        val appFavorite = intPreferencesKey("app_favorite")
        val liveMinutes = intPreferencesKey("live_minutes")
        val liveUntil = longPreferencesKey("live_until")
        val liveFavorite = intPreferencesKey("live_favorite")
        val matchPhone = booleanPreferencesKey("match_phone")
        val autoUpdate = booleanPreferencesKey("auto_update")
        val sendLog = booleanPreferencesKey("send_log")
    }

    private fun Preferences.toSettings() = Settings(
        favorites = Favorite.decode(this[Keys.favorites]),
        appFavorite = this[Keys.appFavorite] ?: 0,
        liveMinutes = this[Keys.liveMinutes] ?: 30,
        liveUntilMs = this[Keys.liveUntil] ?: 0,
        liveFavorite = this[Keys.liveFavorite] ?: 0,
        matchPhone = this[Keys.matchPhone] ?: false,
        autoUpdate = this[Keys.autoUpdate] ?: true,
        sendLog = this[Keys.sendLog] ?: true,
    )

    val flow: Flow<Settings> = context.store.data.map { it.toSettings() }

    suspend fun current(): Settings = flow.first()

    suspend fun update(transform: (Settings) -> Settings) {
        context.store.edit { prefs ->
            val next = transform(prefs.toSettings())
            prefs[Keys.favorites] = Favorite.encode(next.favorites)
            prefs[Keys.appFavorite] = next.appFavorite
            prefs[Keys.liveMinutes] = next.liveMinutes
            prefs[Keys.liveUntil] = next.liveUntilMs
            prefs[Keys.liveFavorite] = next.liveFavorite
            prefs[Keys.matchPhone] = next.matchPhone
            prefs[Keys.autoUpdate] = next.autoUpdate
            prefs[Keys.sendLog] = next.sendLog
        }
    }
}

/** The app's few long-lived objects. */
object Graph {
    lateinit var settings: SettingsStore
        private set
    lateinit var feed: FeedRepository
        private set
    lateinit var alerts: AlertsRepository
        private set
    lateinit var timetable: TimetableRepository
        private set

    /** Made on first use: a widget tap must not wait for it. */
    val updates: Updater by lazy { Updater(app, client, home = updatesHome) }
    val logUpload: LogUpload by lazy { LogUpload(app, client) }
    private var updatesHome = BuildConfig.UPDATES_HOME
    private lateinit var app: Context
    private val client by lazy { HttpFeedSource.client() }

    fun init(context: Context, source: FeedSource? = null, alertSource: FeedSource? = null, timetableSource: BytesSource? = null, updatesHome: String = BuildConfig.UPDATES_HOME) {
        if (::settings.isInitialized) return
        app = context.applicationContext
        this.updatesHome = updatesHome
        settings = SettingsStore(app)
        feed = FeedRepository(app, source ?: HttpFeedSource(client))
        alerts = AlertsRepository(app, alertSource ?: HttpFeedSource(client, PathAlerts.URL))
        timetable = TimetableRepository(app, timetableSource ?: HttpBytesSource(client))
    }
}

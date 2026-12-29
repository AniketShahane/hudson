package app.hudson.log

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import app.hudson.BuildConfig
import app.hudson.domain.Level
import app.hudson.domain.LogLine
import app.hudson.update.StartGuard
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The app's diary: what it fetched, what failed, how it was closed. One JSON line per event, in
 * two files on the phone that take turns, so it can never grow past [MAX_BYTES] twice over.
 * Writing happens on its own thread; a crash is written before the app dies.
 *
 * Never put here: location, saved stations, or anything typed.
 */
object Log {
    private const val MAX_BYTES = 256 * 1024L
    private const val KEY_EXIT = "last_exit"

    private val writer = Executors.newSingleThreadExecutor { Thread(it, "log").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val lock = Any()
    @Volatile private var dir: File? = null

    fun info(event: String, vararg fields: Pair<String, Any?>) = add(Level.INFO, event, fields.toMap())
    fun warn(event: String, vararg fields: Pair<String, Any?>, error: Throwable? = null) = add(Level.WARN, event, fields.toMap(), error)
    fun error(event: String, vararg fields: Pair<String, Any?>, error: Throwable? = null) = add(Level.ERROR, event, fields.toMap(), error)

    /** Cheap enough for every process start: files and system calls happen on the log's own thread. */
    fun start(context: Context) {
        if (dir != null) return
        val app = context.applicationContext
        dir = File(app.filesDir, "log")
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { StartGuard.crashed(app) }
            runCatching { write(LogLine.of(System.currentTimeMillis(), Level.ERROR, "crash", mapOf("thread" to thread.name), error)) }
            before?.uncaughtException(thread, error)
        }
        writer.execute {
            runCatching {
                write(LogLine.of(System.currentTimeMillis(), Level.INFO, "start", mapOf("version" to BuildConfig.VERSION_CODE, "phone" to Build.MODEL, "android" to Build.VERSION.SDK_INT) + Phone.state(app)))
                exits(app)
            }
        }
    }

    private fun add(level: Level, event: String, fields: Map<String, Any?>, error: Throwable? = null) {
        val now = System.currentTimeMillis()
        if (level != Level.INFO) android.util.Log.w("Hudson", "$event $fields", error)
        if (dir == null) return
        writer.execute { runCatching { write(LogLine.of(now, level, event, fields, error)) } }
    }

    private fun write(line: String) = synchronized(lock) {
        val home = dir ?: return
        home.mkdirs()
        val file = File(home, "now.jsonl")
        if (file.length() > MAX_BYTES) file.renameTo(File(home, "before.jsonl"))
        file.appendText(line + "\n")
    }

    /** How earlier runs of the app ended, as Android saw it: this is where freezes and native crashes show. */
    private fun exits(context: Context) {
        val prefs = context.getSharedPreferences("log", Context.MODE_PRIVATE)
        val since = prefs.getLong(KEY_EXIT, 0)
        val all = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 16)
        val fresh = all.filter { it.timestamp > since }.sortedBy { it.timestamp }
        for (exit in fresh) {
            val name = REASONS[exit.reason] ?: continue // ordinary endings are not news
            if (exit.reason in CRASHES) crashed = true
            // What the app was stuck on, as Android wrote it down: a freeze leaves no error of its own.
            val trace = if (exit.reason == ApplicationExitInfo.REASON_ANR) {
                runCatching { exit.traceInputStream?.bufferedReader()?.use { LogLine.mainThread(it.lineSequence()) } }.getOrNull()
            } else null
            write(
                LogLine.of(
                    exit.timestamp, Level.ERROR, "exit",
                    mapOf("reason" to name, "about" to exit.description, "importance" to exit.importance, "rssKb" to exit.rss, "trace" to trace),
                ),
            )
        }
        fresh.lastOrNull()?.let { prefs.edit().putLong(KEY_EXIT, it.timestamp).apply() }
    }

    private val REASONS = mapOf(
        ApplicationExitInfo.REASON_ANR to "froze",
        ApplicationExitInfo.REASON_CRASH to "crashed",
        ApplicationExitInfo.REASON_CRASH_NATIVE to "crashed in native code",
        ApplicationExitInfo.REASON_LOW_MEMORY to "out of memory",
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE to "used too much",
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE to "did not start",
    )

    private val CRASHES = setOf(ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE)

    @Volatile private var crashed = false

    /** Whether the app went down since it last ran. True once, then forgotten. Not for the main thread. */
    fun crashedBefore(): Boolean {
        drain()
        return crashed.also { crashed = false }
    }

    /** Everything written so far, oldest first. */
    fun read(): String {
        drain()
        return synchronized(lock) { listOf("before.jsonl", "now.jsonl").mapNotNull { n -> dir?.let { File(it, n) }?.takeIf(File::exists)?.readText() }.joinToString("") }
    }

    /** Waits for what has been said so far to be on disk. */
    fun drain() { runCatching { writer.submit {}.get(2, TimeUnit.SECONDS) } }
}

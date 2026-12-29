package app.hudson.update

import android.content.Context
import android.os.SystemClock
import app.hudson.BuildConfig

/**
 * Notices a build that cannot stay open. The app replaces itself, so a build that crashes as it
 * opens would also take away the way to replace it. After [LOOP] crashes in a row while opening,
 * [RescueActivity] opens instead, and only fetches a newer build. Twenty seconds on screen, leaving
 * by choice, or another build clears the count.
 */
object StartGuard {
    const val LOOP = 2
    const val STEADY_MS = 20_000L
    private const val CODE = "code"
    private const val CRASHES = "crashes"

    @Volatile private var openedAt = 0L

    private fun prefs(context: Context) = context.getSharedPreferences("start_guard", Context.MODE_PRIVATE)

    private fun crashes(context: Context, code: Int) = prefs(context).let { if (it.getInt(CODE, 0) == code) it.getInt(CRASHES, 0) else 0 }

    /** A screen is about to be made. False: do not make it, open the rescue instead. */
    fun mayOpen(context: Context, code: Int = BuildConfig.VERSION_CODE): Boolean {
        if (crashes(context, code) >= LOOP) return false
        openedAt = SystemClock.elapsedRealtime()
        return true
    }

    /** The app was left by choice, so it opens well. */
    fun left(context: Context) {
        openedAt = 0
        if (prefs(context).getInt(CRASHES, 0) != 0) prefs(context).edit().putInt(CRASHES, 0).apply()
    }

    /** From the crash handler: on disk before the process is gone. */
    fun crashed(context: Context, code: Int = BuildConfig.VERSION_CODE) {
        if (openedAt == 0L) return
        val opening = SystemClock.elapsedRealtime() - openedAt < STEADY_MS
        prefs(context).edit().putInt(CODE, code).putInt(CRASHES, if (opening) crashes(context, code) + 1 else 0).commit()
    }

    /** "Open Hudson anyway": one more try; if that crashes too, the rescue is back. */
    fun tryAgain(context: Context) {
        prefs(context).edit().putInt(CRASHES, LOOP - 1).commit()
    }
}

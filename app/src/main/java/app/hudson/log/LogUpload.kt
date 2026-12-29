package app.hudson.log

import android.content.Context
import app.hudson.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/**
 * Sends the log to Hudson's own small server once a day, which can only be written to and deletes
 * it after about a month. Always the whole log: a day that was missed is simply in the next one.
 */
class LogUpload(
    context: Context,
    private val client: OkHttpClient,
    private val url: String = BuildConfig.LOG_URL,
    private val text: () -> String = Log::read,
) {
    private val prefs = context.applicationContext.getSharedPreferences("log", Context.MODE_PRIVATE)
    val available: Boolean get() = url.isNotEmpty()

    /** False only when it is worth trying again soon. */
    suspend fun send(allowed: Boolean, nowMs: Long = System.currentTimeMillis()): Boolean = withContext(Dispatchers.IO) {
        if (!available || !allowed || nowMs - prefs.getLong(SENT, 0) in 0 until SOONEST_MS) return@withContext true
        val packed = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text().toByteArray()) } }.toByteArray()
        val request = Request.Builder().url("$url/log/${BuildConfig.VERSION_CODE}").put(packed.toRequestBody("application/gzip".toMediaType())).build()
        runCatching { client.newCall(request).execute().use { it.code } }.fold(
            onSuccess = { code ->
                if (code in 200..299) prefs.edit().putLong(SENT, nowMs).apply() else Log.warn("log.refused", "code" to code)
                code < 500 && code != 429
            },
            onFailure = { Log.warn("log.unsent", error = it); false },
        )
    }

    /** After a crash the next log should not wait for tomorrow. */
    fun hurry() = prefs.edit().remove(SENT).apply()

    private companion object {
        const val SENT = "sent_at"
        const val SOONEST_MS = 20 * 3_600_000L
    }
}

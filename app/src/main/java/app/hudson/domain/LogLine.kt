package app.hudson.domain

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

enum class Level { INFO, WARN, ERROR }

/** One log entry as one line of JSON. Pure, so its shape and its limits can be tested without a phone. */
object LogLine {
    const val MAX_TEXT = 6_000

    fun of(atMs: Long, level: Level, event: String, fields: Map<String, Any?> = emptyMap(), error: Throwable? = null): String =
        buildJsonObject {
            put("t", JsonPrimitive(atMs))
            put("l", JsonPrimitive(level.name.first().toString()))
            put("e", JsonPrimitive(event))
            for ((key, value) in fields) when (value) {
                null -> Unit
                is Number -> put(key, JsonPrimitive(value))
                is Boolean -> put(key, JsonPrimitive(value))
                else -> put(key, JsonPrimitive(value.toString().take(MAX_TEXT)))
            }
            if (error != null) {
                put("error", JsonPrimitive(brief(error)))
                put("stack", JsonPrimitive(error.stackTraceToString().take(MAX_TEXT)))
            }
        }.toString()

    /** The main thread's own frames out of Android's dump of every thread, or null if it is not there. */
    fun mainThread(dump: Sequence<String>): String? = dump.dropWhile { !it.startsWith("\"main\"") }.takeWhile { it.isNotBlank() }
        .map { it.trim() }.filter { it.startsWith("at ") || it.startsWith("- wait") || it.startsWith("native: ") }.take(40).toList()
        .takeIf { it.isNotEmpty() }?.joinToString(" < ") { it.removePrefix("at ") }

    /** "UnknownHostException: no address", and the cause behind it when there is one. */
    fun brief(error: Throwable): String = generateSequence(error) { it.cause }.take(3)
        .joinToString(" < ") { it.javaClass.simpleName + (it.message?.let { m -> ": " + m.take(200) } ?: "") }
}

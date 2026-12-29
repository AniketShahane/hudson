package app.hudson.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A published version of the app, as CI describes it in the release's `update.json`
 * (see .github/workflows/build.yml): what it is, where its APK is, and what that file must hash to.
 */
@Serializable
data class Release(
    val versionCode: Long,
    val versionName: String,
    val apkUrl: String,
    val sha256: String,
    val size: Long,
    val notes: String = "",
) {
    /** Only a release made by this project's own CI is ever downloaded: one kept under [home]. */
    fun trusted(home: String): Boolean =
        apkUrl.startsWith("$home/download/") && ".." !in apkUrl && sha256.matches(Regex("[0-9a-f]{64}")) && size in 1..MAX_BYTES

    fun newerThan(installed: Long): Boolean = versionCode > installed

    companion object {
        /** Where the newest release's description is, among the releases kept at [home]. */
        fun latest(home: String) = "$home/latest/download/update.json"

        /**
         * Whether an update may install itself now. It closes the app for some seconds and takes the
         * lock-screen card with it, so: only when that is switched on, never while the app is being
         * looked at, and never while a train is being tracked.
         */
        fun mayInstallUnasked(automatic: Boolean, onScreen: Boolean, tracking: Boolean) = automatic && !onScreen && !tracking

        /** Android's reason for not installing, in words that say what to do. [status] is a PackageInstaller.STATUS_ value. */
        fun refusal(status: Int, message: String?): String {
            val said = message.orEmpty().uppercase()
            return when {
                // Google's check that an app's developer is registered, spreading during 2027.
                "VERIFICATION" in said || "UNVERIFIED" in said -> "Android's developer check stopped it"
                status == 2 -> "Your phone blocked it. On a Galaxy, turn off Auto Blocker"
                status == 5 || status == 7 -> "It does not fit over the copy you have"
                status == 6 -> "There is not enough free space"
                else -> "Android could not install it"
            }
        }

        const val MAX_BYTES = 100L * 1024 * 1024
        private val json = Json { ignoreUnknownKeys = true }

        /** Throws on anything that is not a complete, trusted description. */
        fun parse(body: String, home: String): Release =
            json.decodeFromString(serializer(), body).also { require(it.trusted(home)) { "Release description is not acceptable" } }

        /** Whether it is time to look again. A clock set back counts as due. */
        fun due(lastCheckMs: Long, nowMs: Long, everyMs: Long): Boolean = nowMs - lastCheckMs !in 0 until everyMs
    }
}

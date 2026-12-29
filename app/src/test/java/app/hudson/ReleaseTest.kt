package app.hudson

import app.hudson.domain.Level
import app.hudson.domain.LogLine
import app.hudson.domain.Release
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ReleaseTest {
    private val home = "https://github.com/AniketShahane/hudson/releases"
    private fun json(url: String = "$home/download/v2.4.0/hudson.apk", sha: String = "a".repeat(64), size: Long = 5) =
        """{"versionCode":27,"versionName":"2.4.0","apkUrl":"$url","sha256":"$sha","size":$size,"later":1}"""

    @Test fun readsWhatCiPublishes() {
        val r = Release.parse(json(), home)
        assertEquals(27, r.versionCode)
        assertTrue(r.newerThan(26))
        assertFalse(r.newerThan(27))
        assertFalse(r.newerThan(28))
    }

    @Test fun refusesAnythingFromElsewhereOrIncomplete() {
        listOf(
            json(url = "https://example.com/hudson.apk"),
            json(url = "$home/download/../../../someone/else/hudson.apk"),
            json(url = "http://github.com/AniketShahane/hudson/releases/download/v1/hudson.apk"),
            json(sha = "abc"), json(size = 0), json(size = Release.MAX_BYTES + 1), "{}", "<html>",
        ).forEach { assertTrue(it, runCatching { Release.parse(it, home) }.isFailure) }
    }

    @Test fun looksOnceAnHour() {
        val hour = 3_600_000L
        val now = 1_800_000_000_000
        assertTrue(Release.due(0, now, hour))
        assertFalse(Release.due(now - 60_000, now, hour))
        assertTrue(Release.due(now - 2 * hour, now, hour))
        assertTrue("a clock set back does not stop updates", Release.due(now + hour, now, hour))
    }

    @Test fun neverInstallsItselfUnderYourThumb() {
        assertTrue(Release.mayInstallUnasked(automatic = true, onScreen = false, tracking = false))
        assertFalse(Release.mayInstallUnasked(automatic = false, onScreen = false, tracking = false))
        assertFalse(Release.mayInstallUnasked(automatic = true, onScreen = true, tracking = false))
        assertFalse(Release.mayInstallUnasked(automatic = true, onScreen = false, tracking = true))
    }

    @Test fun logLineIsOneLineOfJson() {
        val line = LogLine.of(5, Level.WARN, "feed.failed", mapOf("ms" to 12, "none" to null, "text" to "a\nb"), IOException("no \"route\"", RuntimeException("why")))
        assertFalse(line.contains('\n'))
        val o = Json.parseToJsonElement(line).jsonObject
        assertEquals("W", o["l"]!!.jsonPrimitive.content)
        assertEquals("a\nb", o["text"]!!.jsonPrimitive.content)
        assertEquals("IOException: no \"route\" < RuntimeException: why", o["error"]!!.jsonPrimitive.content)
        assertTrue(o["stack"]!!.jsonPrimitive.content.contains("ReleaseTest"))
        assertNull(o["none"])
    }

    @Test fun findsWhatAFrozenAppWasStuckOn() {
        val dump = "DALVIK\n\"worker\" prio=5\n  at a.B.c(B.kt:1)\n\n\"main\" prio=5 tid=1\n  | group=\"main\"\n  at x.Y.z(Y.kt:2)\n  - waiting on <0x1>\n\n\"other\"\n  at no.No.no(N.kt:3)"
        assertEquals("x.Y.z(Y.kt:2) < - waiting on <0x1>", LogLine.mainThread(dump.lineSequence()))
        assertNull(LogLine.mainThread("nothing".lineSequence()))
    }
}

package app.hudson.update

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.hudson.log.Log
import app.hudson.log.LogUpload
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class UpdaterTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val home = "https://github.com/AniketShahane/hudson/releases"
    private val apk = ByteArray(200_000) { (it % 251).toByte() }
    private var code = 99_999L
    private var sha = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }
    private var status = 200
    private val asked = mutableListOf<String>()
    private var sent: ByteArray? = null

    private val client = OkHttpClient.Builder().addInterceptor(
        Interceptor { chain ->
            val url = chain.request().url.toString()
            asked += url
            chain.request().body?.let { body -> sent = Buffer().also(body::writeTo).readByteArray() }
            val bytes = if (url.endsWith(".json")) {
                """{"versionCode":$code,"versionName":"9.9","apkUrl":"$home/download/v9.9/hudson.apk","sha256":"$sha","size":${apk.size}}""".toByteArray()
            } else apk
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status).message("").body(bytes.toResponseBody()).build()
        },
    ).build()

    private fun updater(enabled: Boolean = true) = Updater(context, client, enabled, home)

    @Test fun offersANewerVersionAndRemembersIt() = runBlocking {
        val u = updater()
        assertTrue(u.check())
        assertEquals("9.9", (u.flow.value as UpdateState.Available).release.versionName)
        assertTrue("asked again within the day: no second look", u.check())
        assertEquals(1, asked.size)
        assertTrue("known at once at the next start", updater().flow.value is UpdateState.Available)
    }

    @Test fun saysNothingWhenCurrentAndSaysSoWhenItCannotLook() = runBlocking {
        code = 0
        assertTrue(updater().run { check() && flow.value == UpdateState.None })
        status = 503
        val u = updater()
        assertFalse(u.check(force = true))
        assertEquals(UpdateState.None, u.flow.value)
    }

    @Test fun theStoreBuildNeverLooks() = runBlocking {
        val u = updater(enabled = false)
        u.check(force = true)
        u.inBackground(automatic = true, tracking = false)
        assertEquals(UpdateState.None, u.flow.value)
        assertTrue(asked.isEmpty())
    }

    @Test fun keepsOnlyADownloadThatMatches() = runBlocking {
        val u = updater()
        u.check()
        val release = (u.flow.value as UpdateState.Available).release
        assertEquals(apk.size.toLong(), u.download(release).length())
        assertTrue(runCatching { u.download(release.copy(sha256 = "0".repeat(64))) }.exceptionOrNull() is IOException)
        assertTrue("longer than published", runCatching { u.download(release.copy(size = 10)) }.exceptionOrNull() is IOException)
    }

    @Test fun asksForPermissionFirst() = runBlocking {
        shadowOf(context.packageManager).setCanRequestPackageInstalls(false)
        val u = updater()
        u.check()
        u.install()
        assertTrue(u.flow.value is UpdateState.NeedsPermission)
        assertEquals(1, asked.size)
    }

    @Test fun aFileThatIsNoAppIsNeverInstalled() = runBlocking {
        shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
        val u = updater()
        u.check()
        u.install()
        val until = System.currentTimeMillis() + 10_000
        while (u.flow.value !is UpdateState.Failed && System.currentTimeMillis() < until) Thread.sleep(20)
        assertTrue(u.flow.value.toString(), u.flow.value is UpdateState.Failed)
        assertTrue(context.packageManager.packageInstaller.mySessions.isEmpty())
    }

    @Test fun twoCrashesWhileOpeningBringTheRescue() {
        assertTrue(StartGuard.mayOpen(context, 5))
        StartGuard.crashed(context, 5)
        assertTrue(StartGuard.mayOpen(context, 5))
        StartGuard.crashed(context, 5)
        assertFalse(StartGuard.mayOpen(context, 5))
        assertTrue("another build starts clean", StartGuard.mayOpen(context, 6))
        StartGuard.tryAgain(context)
        assertTrue(StartGuard.mayOpen(context, 5))
        StartGuard.left(context)
        StartGuard.crashed(context, 5)
        assertTrue("a crash after leaving is not a crash while opening", StartGuard.mayOpen(context, 5))
    }

    @Test fun aTimetableAskedForWithoutASignalIsAskedForAgain() = runBlocking {
        var tries = 0
        var error: Exception = java.net.UnknownHostException("no signal")
        val repo = app.hudson.data.TimetableRepository(context) { tries++; throw error }
        val now = System.currentTimeMillis()
        assertTrue(repo.refresh(now).isFailure)
        assertTrue(repo.refresh(now + 60_000).isFailure)
        assertEquals(2, tries)
        error = IOException("PATH timetable answered 503")
        repo.refresh(now + 120_000)
        repo.refresh(now + 180_000)
        assertEquals("PATH itself is not pestered", 3, tries)
    }

    @Test fun theLogIsSentOnceADayAndOnlyWhenAllowed() = runBlocking {
        fun upload(url: String = "https://log.example") = LogUpload(context, client, url) { "one\ntwo\n" }
        assertTrue(upload(url = "").send(allowed = true))
        assertTrue(upload().send(allowed = false))
        assertTrue(asked.isEmpty())
        val now = 1_800_000_000_000
        status = 503
        assertFalse("tried again later", upload().send(true, now))
        status = 201
        assertTrue(upload().send(true, now))
        assertEquals("one\ntwo\n", GZIPInputStream(sent!!.inputStream()).reader().readText())
        upload().send(true, now + 3_600_000)
        assertEquals(2, asked.size)
        upload().send(true, now + 21 * 3_600_000L)
        assertEquals(3, asked.size)
    }

    @Test fun theLogIsKeptOnThePhoneAndStaysSmall() {
        Log.start(context)
        repeat(4_000) { Log.info("fill", "n" to it, "text" to "x".repeat(200)) }
        Log.error("last", error = IllegalStateException("why"))
        Thread.sleep(500)
        val text = Log.read()
        assertTrue(text.trimEnd().lines().last().contains("IllegalStateException: why"))
        assertTrue("${text.length}", text.length < 600_000)
    }
}

package app.iduanju.novel

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.TimeUnit

/** U3: font download tries each mirror in turn (bad source -> next mirror), same rule as
 * iOS NovelFonts.download. Tests run on the JVM against MockWebServer; the Android-only
 * part (Typeface validation, file install) stays in ReaderFontDownload.fetch and is not
 * covered here. */
class ReaderFontDownloadTest {

    private val licenseText = "SIL OPEN FONT LICENSE Version 1.1 — test fixture"
    private val fontBytes = byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05)

    @Test
    fun mirrorBasesMatchIosOrder() {
        assertEquals(
            listOf(
                "https://fastly.jsdelivr.net/gh/lxgw/LxgwWenKai-Lite@v1.530/",
                "https://cdn.jsdelivr.net/gh/lxgw/LxgwWenKai-Lite@v1.530/",
                "https://raw.githubusercontent.com/lxgw/LxgwWenKai-Lite/v1.530/"
            ),
            ReaderFontDownload.mirrorBases("lxgw/LxgwWenKai-Lite/v1.530")
        )
    }

    @Test
    fun fallsBackToNextMirrorWhenFirstReturns500() = runBlocking {
        val bad = MockWebServer().apply {
            enqueue(MockResponse().setResponseCode(500))
            start()
        }
        val good = MockWebServer().apply {
            enqueue(MockResponse().setBody(licenseText))
            enqueue(MockResponse().setBody(Buffer().write(fontBytes)))
            start()
        }
        try {
            val result = ReaderFontDownload.downloadFromMirrors(
                listOf(bad.url("/").toString(), good.url("/").toString()),
                "OFL.txt", "LXGWWenKaiLite-Regular.ttf"
            )
            assertEquals(licenseText, result.license)
            assertArrayEquals(fontBytes, result.bytes)
            assertEquals(1, bad.requestCount)
            assertEquals(2, good.requestCount)
        } finally {
            bad.shutdown()
            good.shutdown()
        }
    }

    @Test
    fun fallsBackWhenFirstMirrorStalls() = runBlocking {
        val slow = MockWebServer().apply {
            enqueue(MockResponse().setBody(licenseText).setBodyDelay(2, TimeUnit.SECONDS))
            start()
        }
        val good = MockWebServer().apply {
            enqueue(MockResponse().setBody(licenseText))
            enqueue(MockResponse().setBody(Buffer().write(fontBytes)))
            start()
        }
        // Short timeouts stand in for the production 20 s read timeout so the test stays fast.
        val fastClient = {
            OkHttpClient.Builder()
                .connectTimeout(300, TimeUnit.MILLISECONDS)
                .readTimeout(300, TimeUnit.MILLISECONDS)
                .callTimeout(5, TimeUnit.SECONDS)
                .build()
        }
        try {
            val result = ReaderFontDownload.downloadFromMirrors(
                listOf(slow.url("/").toString(), good.url("/").toString()),
                "OFL.txt", "LXGWWenKaiLite-Regular.ttf", fastClient
            )
            assertEquals(licenseText, result.license)
            assertArrayEquals(fontBytes, result.bytes)
            assertEquals(1, slow.requestCount)
            assertEquals(2, good.requestCount)
        } finally {
            slow.shutdown()
            good.shutdown()
        }
    }

    @Test
    fun throwsLastErrorWhenAllMirrorsFail() = runBlocking {
        val bad1 = MockWebServer().apply {
            enqueue(MockResponse().setResponseCode(500))
            start()
        }
        val bad2 = MockWebServer().apply {
            enqueue(MockResponse().setResponseCode(503))
            start()
        }
        try {
            ReaderFontDownload.downloadFromMirrors(
                listOf(bad1.url("/").toString(), bad2.url("/").toString()),
                "OFL.txt", "LXGWWenKaiLite-Regular.ttf"
            )
            fail("expected download to fail when every mirror fails")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("503"))
        } finally {
            bad1.shutdown()
            bad2.shutdown()
        }
    }
}

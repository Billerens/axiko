package app.axiko

import app.axiko.store.StoreFormat
import app.axiko.update.GitHubUpdateSource
import app.axiko.update.UpdateAsset
import app.axiko.update.UpdateDownload
import app.axiko.update.UpdateFailure
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class UpdateDownloadTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = MockWebServer()
    private val content = "abcdefgh"
    private lateinit var asset: UpdateAsset
    private lateinit var partial: File

    @Before fun start() {
        server.start()
        val hash = StoreFormat.sha256(content.encodeToByteArray())
        asset = UpdateAsset(server.url("/update.apk"), content.length.toLong(), hash, "arm64-v8a")
        partial = File(folder.root, "$hash.part")
    }

    @After fun stop() = server.shutdown()

    private fun fetch(download: UpdateDownload = UpdateDownload(GitHubUpdateSource())) {
        download.fetch(asset, partial, { _, _ -> }, {})
    }

    @Test fun aShortResponseIsResumedAndAllBytesAreVerified() {
        server.enqueue(MockResponse().setChunkedBody("abc", 3))
        assertEquals("network", assertThrows(UpdateFailure::class.java) { fetch() }.code)
        assertEquals("abc", partial.readText())
        assertNull(server.takeRequest().getHeader("Range"))

        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 3-7/8").setBody("defgh"))
        val reports = mutableListOf<Pair<Long, Long>>()
        var verifying = false
        UpdateDownload(GitHubUpdateSource()).fetch(asset, partial, { bytes, speed ->
            reports.add(bytes to speed)
        }, { verifying = true })
        assertEquals("bytes=3-", server.takeRequest().getHeader("Range"))
        assertEquals(3L to 0L, reports.first())
        assertEquals(asset.bytes, reports.last().first)
        assertTrue(reports.last().second > 0)
        assertTrue(verifying)
        assertArrayEquals(content.encodeToByteArray(), partial.readBytes())
    }

    @Test fun fullResponseToARangeReplacesTheOldPrefix() {
        partial.writeText("xyz")
        server.enqueue(MockResponse().setBody(content))
        fetch()
        assertEquals("bytes=3-", server.takeRequest().getHeader("Range"))
        assertEquals(content, partial.readText())
    }

    @Test fun rangeRejectedByServerFallsBackToOneFullRequest() {
        partial.writeText("abc")
        server.enqueue(MockResponse().setResponseCode(416))
        server.enqueue(MockResponse().setBody(content))
        fetch()
        assertEquals("bytes=3-", server.takeRequest().getHeader("Range"))
        assertNull(server.takeRequest().getHeader("Range"))
        assertEquals(content, partial.readText())
    }

    @Test fun wrongRangeAndCorruptPrefixCannotPassVerification() {
        for (range in listOf("bytes 2-6/8", "bytes 3-7/9", "bytes 3-7/8")) {
            partial.writeText(if (range == "bytes 3-7/8") "bad" else "abc")
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", range).setBody("defgh"))
            assertEquals("hash", assertThrows(UpdateFailure::class.java) { fetch() }.code)
            assertFalse(partial.exists())
        }
    }

    @Test fun completeFileIsRecheckedEvenWithoutNetwork() {
        partial.writeText(content)
        fetch()
        partial.writeText("abcdefgh".reversed())
        assertEquals("hash", assertThrows(UpdateFailure::class.java) { fetch() }.code)
        assertFalse(partial.exists())
        assertEquals(0, server.requestCount)
    }

    @Test fun cancellingAnUnresponsiveProviderUnblocksTheWorkerAndPreservesSavedBytes() {
        partial.writeText("abc")
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val download = UpdateDownload(GitHubUpdateSource())
        val worker = Executors.newSingleThreadExecutor()
        try {
            val result = worker.submit<String> { assertThrows(UpdateFailure::class.java) { fetch(download) }.code }
            assertEquals("bytes=3-", server.takeRequest(5, TimeUnit.SECONDS)?.getHeader("Range"))
            download.cancel()
            assertEquals("cancelled", result.get(5, TimeUnit.SECONDS))
            assertEquals("abc", partial.readText())
        } finally {
            download.cancel()
            worker.shutdownNow()
        }
    }
}

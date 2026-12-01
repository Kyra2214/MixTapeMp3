package com.cdvirtual.app.feature.youtube

import com.cdvirtual.app.core.storage.VideoCacheTransferFileStore
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class VideoCacheTransferIntegrationTest {
    private lateinit var server: MockWebServer
    private lateinit var directory: File
    private lateinit var client: OkHttpClient

    private class TemporaryFileStore(private val directory: File) : VideoCacheTransferFileStore {
        override fun getOrCreatePartialFile(cacheId: String): File =
            File(directory, "$cacheId.part")
    }

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("video-transfer-it").toFile()
        val heldCertificate = HeldCertificate.Builder()
            .addSubjectAlternativeName("localhost")
            .build()
        val serverCertificates = HandshakeCertificates.Builder()
            .heldCertificate(heldCertificate)
            .build()
        val clientCertificates = HandshakeCertificates.Builder()
            .addTrustedCertificate(heldCertificate.certificate)
            .build()
        server = MockWebServer().apply {
            useHttps(serverCertificates.sslSocketFactory(), false)
            start()
        }
        client = OkHttpClient.Builder()
            .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)
            .hostnameVerifier { _, _ -> true }
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
        directory.deleteRecursively()
    }

    private fun request(expectedBytes: Long = 8L) = VideoCacheTransferRequest(
        mediaUrl = server.url("/authorized-video").toString(),
        mimeType = "video/mp4",
        extension = "mp4",
        expectedBytes = expectedBytes
    )

    @Test
    fun realTransferAppendsOnlyTheRequestedContentRange() = runBlocking {
        val partial = File(directory, "resume.part").apply { writeText("abcd") }
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 4-7/8")
                .setHeader("Content-Type", "video/mp4")
                .setBody("efgh")
        )

        val result = VideoCacheTransfer(TemporaryFileStore(directory), client)
            .download("resume", request())

        assertEquals("abcdefgh", result.readText())
        assertEquals("bytes=4-", server.takeRequest().getHeader("Range"))
    }

    @Test
    fun realTransferRejectsMismatchedContentRangeAndPreservesPartial() = runBlocking {
        val partial = File(directory, "mismatch.part").apply { writeText("keep-me") }
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-3/8")
                .setHeader("Content-Type", "video/mp4")
                .setBody("xxxx")
        )

        val failure = runCatching {
            VideoCacheTransfer(TemporaryFileStore(directory), client)
                .download("mismatch", request())
        }.exceptionOrNull()

        assertTrue(failure is java.io.IOException)
        assertEquals("keep-me", partial.readText())
        assertEquals("bytes=7-", server.takeRequest().getHeader("Range"))
    }
    @Test
    fun segmentedTransferDownloadsRangesInParallelAndAssemblesInOrder() = runBlocking {
        val segmentSize = 1024 * 1024
        val total = segmentSize * 2
        val first = ByteArray(segmentSize) { 0x31 }
        val second = ByteArray(segmentSize) { 0x72 }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.getHeader("Range")) {
                    "bytes=0-0" -> MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-0/$total")
                        .setBody(Buffer().write(byteArrayOf(0x31)))
                    "bytes=0-${segmentSize - 1}" -> MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-${segmentSize - 1}/$total")
                        .setBody(Buffer().write(first))
                    "bytes=$segmentSize-${total - 1}" -> MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes $segmentSize-${total - 1}/$total")
                        .setBody(Buffer().write(second))
                    else -> MockResponse().setResponseCode(416)
                }
            }
        }

        val destination = File(directory, "segmented.part")
        val completed = VideoCacheSegmentedTransfer(
            client = client,
            workers = 2,
            segmentBytes = segmentSize.toLong()
        ).download(
            url = server.url("/large-video").toString(),
            headers = emptyMap(),
            expectedMimeType = "video/mp4",
            destination = destination,
            expectedBytes = total.toLong(),
            onProgress = {}
        )

        assertTrue(completed)
        assertEquals(total.toLong(), destination.length())
        val assembled = destination.readBytes()
        assertTrue(assembled.copyOfRange(0, segmentSize).contentEquals(first))
        assertTrue(assembled.copyOfRange(segmentSize, total).contentEquals(second))
        assertFalse(File(directory, "segmented.part.segments").exists())
    }

    @Test
    fun segmentedTransferResumesCompletedSegmentsAfterInterruption() = runBlocking {
        val segmentSize = 1024 * 1024
        val total = segmentSize * 2
        val first = ByteArray(segmentSize) { 0x21 }
        val second = ByteArray(segmentSize) { 0x42 }
        val failSecondSegment = AtomicBoolean(true)
        val firstSegmentRequests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.getHeader("Range")) {
                    "bytes=0-0" -> MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-0/$total")
                        .setBody(Buffer().write(byteArrayOf(0x21)))
                    "bytes=0-${segmentSize - 1}" -> {
                        firstSegmentRequests.incrementAndGet()
                        MockResponse()
                            .setResponseCode(206)
                            .setHeader("Content-Range", "bytes 0-${segmentSize - 1}/$total")
                            .setBody(Buffer().write(first))
                    }
                    "bytes=$segmentSize-${total - 1}" -> {
                        if (failSecondSegment.get()) {
                            MockResponse().setResponseCode(503)
                        } else {
                            MockResponse()
                                .setResponseCode(206)
                                .setHeader("Content-Range", "bytes $segmentSize-${total - 1}/$total")
                                .setBody(Buffer().write(second))
                        }
                    }
                    else -> MockResponse().setResponseCode(416)
                }
            }
        }

        val destination = File(directory, "resume-segments.part")
        val transfer = VideoCacheSegmentedTransfer(
            client = client,
            workers = 1,
            segmentBytes = segmentSize.toLong()
        )
        val firstAttempt = runCatching {
            transfer.download(
                server.url("/interrupted-video").toString(),
                emptyMap(),
                "video/mp4",
                destination,
                total.toLong(),
                {}
            )
        }
        assertTrue(firstAttempt.isFailure)
        assertEquals(1, firstSegmentRequests.get())

        failSecondSegment.set(false)
        assertTrue(
            transfer.download(
                server.url("/interrupted-video").toString(),
                emptyMap(),
                "video/mp4",
                destination,
                total.toLong(),
                {}
            )
        )
        assertEquals("A primeira faixa de bytes deveria ter sido reutilizada.", 1, firstSegmentRequests.get())
        val assembled = destination.readBytes()
        assertTrue(assembled.copyOfRange(0, segmentSize).contentEquals(first))
        assertTrue(assembled.copyOfRange(segmentSize, total).contentEquals(second))
    }

}

package com.zxhhyj.starmusic.storage

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondOk
import io.ktor.client.engine.mock.respondRedirect
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readFully
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CosObjectWriterTest {
    private val config = CosConfig("fake-bucket", "ap-guangzhou", "example-id", "example-key")
    private val objectKey = "u/example/upload-id"
    private val clock = { 1_800_000_000L }

    @Test
    fun streamsToFixedHostAndChecksSizeBeforeFinalChunk() = runBlocking<Unit> {
        val firstReceived = CompletableDeferred<Unit>()
        val engine = MockEngine { request ->
            assertEquals(HttpMethod.Put, request.method)
            assertEquals(config.host, request.url.host)
            assertTrue(request.url.toString().startsWith("https://${config.host}/$objectKey?"))
            assertNotNull(request.url.parameters["q-signature"])
            assertEquals(2L, request.body.contentLength)
            assertEquals(ContentType.Application.OctetStream, request.body.contentType)
            val content = assertIs<OutgoingContent.ReadChannelContent>(request.body).readFrom()
            val bytes = ByteArray(2)
            content.readFully(bytes, 0, 1)
            firstReceived.complete(Unit)
            content.readFully(bytes, 1, 2)
            assertContentEquals(byteArrayOf(1, 2), bytes)
            respondOk()
        }
        withWriter(engine) { writer ->
            val source = ByteChannel()
            var read = 0L
            val upload = async {
                writer.put(objectKey, 2, source) { read += it }
            }
            try {
                source.writeFully(byteArrayOf(1))
                source.flush()
                withTimeout(5_000) { firstReceived.await() }
                source.writeFully(byteArrayOf(2))
                source.flushAndClose()
                upload.await()
                assertEquals(2L, read)
            } finally {
                source.cancel(null)
                upload.cancel()
            }
        }
    }

    @Test
    fun rejectsShortAndOversizedPayloads() = runBlocking<Unit> {
        for (bytes in listOf(byteArrayOf(1), byteArrayOf(1, 2, 3))) {
            val engine = MockEngine { request ->
                request.body.toByteArray()
                respondOk()
            }
            withWriter(engine) { writer ->
                var read = 0L
                assertFailsWith<ObjectWriteSizeMismatch> {
                    writer.put(objectKey, 2, ByteReadChannel(bytes)) { read += it }
                }
                assertEquals(minOf(bytes.size, 2).toLong(), read)
            }
        }
    }

    @Test
    fun refusesRedirectAndDoesNotForwardUpstreamErrors() = runBlocking<Unit> {
        val redirect = MockEngine { request ->
            assertEquals(config.host, request.url.host)
            respondRedirect("https://other.example/path")
        }
        withWriter(redirect) { writer ->
            assertFailsWith<ObjectWriteFailed> { writer.put(objectKey, 1, ByteReadChannel(byteArrayOf(1))) }
            assertFalse(writer.delete(objectKey))
            assertEquals(2, redirect.requestHistory.size)
        }

        val broken = MockEngine { request ->
            throw IllegalStateException(request.url.toString())
        }
        withWriter(broken) { writer ->
            val error = assertFailsWith<ObjectWriteFailed> {
                writer.put(objectKey, 1, ByteReadChannel(byteArrayOf(1)))
            }
            assertEquals("object storage operation failed", error.message)
            assertTrue(generateSequence<Throwable>(error) { it.cause }.all { it is ObjectWriteFailed })
        }
    }

    @Test
    fun deleteIsIdempotentAndUsesOnlyFixedHost() = runBlocking<Unit> {
        val engine = MockEngine { request ->
            assertEquals(HttpMethod.Delete, request.method)
            assertEquals(config.host, request.url.host)
            assertTrue(request.url.toString().startsWith("https://${config.host}/$objectKey?"))
            respond("", HttpStatusCode.NotFound)
        }
        withWriter(engine) { writer ->
            assertTrue(writer.delete(objectKey))
            assertFalse(writer.delete("../other"))
            assertFailsWith<ObjectWriteFailed> {
                writer.put("u/example/invalid?other=1", 1, ByteReadChannel(byteArrayOf(1)))
            }
            assertEquals(1, engine.requestHistory.size)
        }
    }

    @Test
    fun statDistinguishesMissingObjectsFromUpstreamFailure() = runBlocking<Unit> {
        for (status in listOf(HttpStatusCode.OK, HttpStatusCode.NotFound, HttpStatusCode.ServiceUnavailable)) {
            val engine = MockEngine { request ->
                assertEquals(HttpMethod.Head, request.method)
                respond("", status, headersOf(HttpHeaders.ContentLength, "7"))
            }
            val client = HttpClient(engine) { followRedirects = false }
            try {
                val catalog = CosObjectCatalog(config, client, clock)
                when (status) {
                    HttpStatusCode.OK -> assertEquals(7L, catalog.stat(objectKey))
                    HttpStatusCode.NotFound -> assertNull(catalog.stat(objectKey))
                    else -> assertFailsWith<ObjectWriteFailed> { catalog.stat(objectKey) }
                }
            } finally {
                client.close()
                engine.close()
            }
        }
    }

    @Test
    fun readerReturnsPayloadBeforeFullResponseArrives() = runBlocking<Unit> {
        val incoming = ByteChannel()
        val engine = MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("bytes=0-1", request.headers[HttpHeaders.Range])
            respond(incoming, HttpStatusCode.PartialContent, Headers.build {
                append(HttpHeaders.ContentLength, "2")
                append(HttpHeaders.ContentRange, "bytes 0-1/3")
            })
        }
        val client = HttpClient(engine) { followRedirects = false }
        try {
            val reader = CosObjectReader(config, client, clock)
            val payload = assertNotNull(withTimeout(5_000) { reader.open(objectKey, "bytes=0-1") })
            assertEquals(206, payload.status)
            assertEquals(2L, payload.contentLength)
            assertEquals("bytes 0-1/3", payload.contentRange)
            incoming.writeFully(byteArrayOf(1, 2))
            incoming.flushAndClose()
            val bytes = ByteArray(2)
            payload.channel.readFully(bytes)
            assertContentEquals(byteArrayOf(1, 2), bytes)
            payload.channel.cancel(null)
        } finally {
            incoming.cancel(null)
            client.close()
            engine.close()
        }
    }

    private suspend fun withWriter(engine: MockEngine, block: suspend (CosObjectWriter) -> Unit) {
        val writer = CosObjectWriter(config, engine, clock)
        try {
            block(writer)
        } finally {
            writer.close()
            engine.close()
        }
    }
}

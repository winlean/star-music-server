package com.zxhhyj.starmusic.library

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MediaNodesTest {
    private val root = "https://api.example.test"

    private fun node(id: String, capacity: Long = 25_000_000L): MediaNode =
        mediaNode(id, "https://media-$id.api.example.test", capacity, root)

    @Test
    fun canonicalizesExactConfiguredOrigin() {
        assertEquals("https://media-m1.api.example.test", mediaNode("m1", "https://media-m1.api.example.test/", 25_000_000L, "$root/").origin)
        assertEquals("http://127.0.0.1:8080", mediaNode("local", "http://127.0.0.1:8080", 25_000_000L, "http://127.0.0.1:8080/").origin)
    }

    @Test
    fun rejectsUntrustedAndAmbiguousOrigins() {
        listOf(
            "http://media-m1.api.example.test",
            "https://media-m2.api.example.test",
            "https://media-m1.api.example.test.other.test",
            "https://media-m1.api.example.test@other.test",
            "https://media-m1.api.example.test:443",
            "https://media-m1.api.example.test/path",
            "https://media-m1.api.example.test?query=1",
            "https://media-m1.api.example.test#fragment",
            "https://media-m1.api.example.test//",
            "https://127.0.0.1",
        ).forEach { origin ->
            assertFailsWith<IllegalArgumentException> { mediaNode("m1", origin, 25_000_000L, root) }
        }
        assertFailsWith<IllegalArgumentException> { mediaNode("local", "http://127.0.0.1:8081", 25_000_000L, "http://127.0.0.1:8080") }
        assertFailsWith<IllegalArgumentException> { mediaNode("m1", "https://media-m1.api.example.test", 25_000_000L, "$root/path") }
        listOf("", "M1", "-node", "node-", "a.b", "x".repeat(58)).forEach { id ->
            assertFailsWith<IllegalArgumentException> { node(id) }
        }
        assertFailsWith<IllegalArgumentException> { node("m1", 0L) }
    }

    @Test
    fun choosesCapacityNormalizedDirectionalLoad() {
        val first = MediaNodeCandidate(node("m1"), MediaNodeLoad(uploadBytesPerSecond = 1_000_000L, downloadBytesPerSecond = 20_000_000L))
        val second = MediaNodeCandidate(node("m2"), MediaNodeLoad(uploadBytesPerSecond = 20_000_000L, downloadBytesPerSecond = 1_000_000L))
        assertEquals(first, selectMediaNode(listOf(second, first), MediaDirection.IN))
        assertEquals(second, selectMediaNode(listOf(first, second), MediaDirection.OUT))
        val larger = MediaNodeCandidate(node("m3", 50_000_000L), MediaNodeLoad(downloadBytesPerSecond = 1_500_000L))
        assertEquals(larger, selectMediaNode(listOf(second, larger), MediaDirection.OUT))
    }

    @Test
    fun activeTransfersAndRecentReservationsCountBeforeRateSamples() {
        val first = MediaNodeCandidate(node("m1"), MediaNodeLoad(activeStreams = 2))
        val second = MediaNodeCandidate(node("m2"), MediaNodeLoad(), reservedStreams = 1)
        assertEquals(second, selectMediaNode(listOf(first, second), MediaDirection.OUT))
    }

    @Test
    fun equalCapacityNodesStayBalancedDuringBurst() {
        val candidates = mutableListOf(
            MediaNodeCandidate(node("m1"), MediaNodeLoad()),
            MediaNodeCandidate(node("m2"), MediaNodeLoad()),
        )
        repeat(20) {
            val selected = requireNotNull(selectMediaNode(candidates, MediaDirection.OUT))
            val index = candidates.indexOf(selected)
            candidates[index] = selected.copy(reservedStreams = selected.reservedStreams + 1)
        }
        assertEquals(listOf(10, 10), candidates.map { it.reservedStreams })
    }

    @Test
    fun busyUploadSlotsDoNotBlockDownlinkSelection() {
        val busy = MediaNodeCandidate(node("m1"), MediaNodeLoad(activeUploads = 7), reservedUploads = 1)
        assertNull(selectMediaNode(listOf(busy), MediaDirection.IN))
        assertEquals(busy, selectMediaNode(listOf(busy), MediaDirection.OUT))
        assertNull(selectMediaNode(emptyList(), MediaDirection.OUT))
    }
}

package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.api.MEDIA_HEALTH_PATH
import com.zxhhyj.starmusic.api.MediaLoadMeter
import com.zxhhyj.starmusic.library.MEDIA_NODE_HEARTBEAT_MILLIS
import com.zxhhyj.starmusic.library.MediaNode
import com.zxhhyj.starmusic.library.MediaNodeRegistry
import io.ktor.client.HttpClient
import io.ktor.client.engine.curl.Curl
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal suspend fun maintainMediaRegistration(node: MediaNode, registry: MediaNodeRegistry, load: MediaLoadMeter) {
    val http = HttpClient(Curl) { followRedirects = false; expectSuccess = false }
    var registered = false
    try {
        while (true) {
            val healthy = try {
                withTimeoutOrNull(2_500L) {
                    http.prepareGet(node.origin + MEDIA_HEALTH_PATH).execute { response ->
                        response.status == HttpStatusCode.OK && response.bodyAsText() == node.id
                    }
                } == true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            val snapshot = load.sample(epochMillis())
            try {
                withTimeoutOrNull(3_000L) {
                    if (healthy) {
                        registry.heartbeat(node, snapshot)
                        if (!registered) println("[media] ${node.id} registered")
                        registered = true
                    } else {
                        registry.withdraw(node.id)
                        if (registered) println("[media] ${node.id} withdrawn")
                        registered = false
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                println("[media] node registration unavailable")
            }
            delay(MEDIA_NODE_HEARTBEAT_MILLIS)
        }
    } finally {
        http.close()
    }
}

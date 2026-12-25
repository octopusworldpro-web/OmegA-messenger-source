package com.omega.messenger

import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import android.os.SystemClock

object FcaBridgeClient {
    private val requestIds = AtomicLong(0)
    // Activity and the background service can overlap briefly during lifecycle
    // transitions. Only one long-poll may own the MQTT event stream at a time.
    private val eventPollInFlight = AtomicBoolean(false)
    @Volatile private var bridgePort: Int = 0
    @Volatile private var bridgeToken: String = ""

    fun configure(port: Int, token: String) {
        require(port in 1..65535) { "Invalid FCA bridge port" }
        require(token.length >= 32) { "Invalid FCA bridge authentication token" }
        bridgePort = port
        bridgeToken = token
    }

    /** Clear stale loopback credentials after the embedded Node bridge exits. */
    fun reset() {
        bridgePort = 0
        bridgeToken = ""
        eventPollInFlight.set(false)
    }

    fun call(
        method: String,
        payload: JSONObject = JSONObject(),
        timeoutMillis: Int = 30_000,
        onRequestWriteProgress: ((loadedBytes: Long, totalBytes: Long) -> Unit)? = null
    ): JSONObject {
        val port = bridgePort
        val token = bridgeToken
        if (port == 0 || token.isBlank()) throw IOException("FCA runtime bridge is not ready")
        val ownsEventPoll = method == "events" && eventPollInFlight.compareAndSet(false, true)
        if (method == "events" && !ownsEventPoll) {
            return JSONObject()
                .put("_pollSkipped", true)
                .put("latestId", payload.optLong("after"))
                .put("events", JSONArray())
        }
        val startedAt = SystemClock.elapsedRealtime()
        AppDebugLog.record("INFO", "FCA", "Request started: $method")
        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 5_000)
            socket.soTimeout = timeoutMillis
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
            val request = JSONObject()
                .put("id", requestIds.incrementAndGet())
                .put("token", token)
                .put("method", method)
                .put("payload", payload)
            val requestBytes = (request.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
            val output = socket.getOutputStream()
            if (onRequestWriteProgress == null) {
                output.write(requestBytes)
                output.flush()
            } else {
                val chunkSize = 64 * 1024
                var offset = 0
                while (offset < requestBytes.size) {
                    val count = minOf(chunkSize, requestBytes.size - offset)
                    output.write(requestBytes, offset, count)
                    output.flush()
                    offset += count
                    onRequestWriteProgress.invoke(offset.toLong(), requestBytes.size.toLong())
                }
            }

            val line = reader.readLine() ?: throw IOException("FCA runtime closed the bridge connection")
            val envelope = JSONObject(line)
            if (!envelope.optBoolean("ok", false)) {
                throw IOException(envelope.optString("error", "FCA request failed"))
            }
            AppDebugLog.record("INFO", "FCA", "Request succeeded: $method (${SystemClock.elapsedRealtime() - startedAt} ms)")
            return envelope.optJSONObject("result") ?: JSONObject()
        } catch (error: Exception) {
            AppDebugLog.recordException("ERROR", "BRIDGE", "Request failed: " + method, error)
            throw error
        } finally {
            try { socket.close() } catch (_: Exception) { }
            if (ownsEventPoll) eventPollInFlight.set(false)
        }
    }
}

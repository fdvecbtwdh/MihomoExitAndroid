package com.github.kr328.clash.service.exitip

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Tests the HTTP-over-local-proxy probing logic against a tiny in-process fake HTTP proxy. */
class ExitIpProberTest {
    private val proxies = ArrayList<FakeProxy>()

    @After
    fun tearDown() {
        proxies.forEach { it.close() }
        proxies.clear()
    }

    private fun fakeProxy(handler: (String) -> ByteArray?): FakeProxy {
        val proxy = FakeProxy(handler)
        proxies.add(proxy)
        return proxy
    }

    private fun httpResponse(
        code: Int,
        reason: String,
        headers: Map<String, String>,
        body: String,
    ): ByteArray {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val head = StringBuilder("HTTP/1.1 $code $reason\r\n")
        for ((key, value) in headers) head.append(key).append(": ").append(value).append("\r\n")
        head.append("Content-Length: ").append(bodyBytes.size).append("\r\n")
        head.append("Connection: close\r\n\r\n")
        return head.toString().toByteArray(Charsets.US_ASCII) + bodyBytes
    }

    private fun target(url: String = "http://example.test/", ok: List<String>? = null): ExitIpProbeTarget =
        normalizeExitIpTarget(ExitIpTargetInput(url = url, okKeywords = ok))

    @Test
    fun probesThroughLocalProxyAndClassifiesOk() {
        val proxy = fakeProxy { httpResponse(200, "OK", mapOf("Server" to "nginx"), "<html>welcome to example</html>") }
        val result = ExitIpProber.probeUrl(proxy.port, target(), 3000)
        assertEquals(ExitIpProbeState.Ok, result.state)
        assertTrue(result.ok)
        assertEquals(200, result.status)
        assertTrue(result.delayMs >= 0)
        assertEquals(1, proxy.requests.size)
        assertTrue(proxy.requests[0].startsWith("GET http://example.test/ HTTP/1.1"))
    }

    @Test
    fun classifiesBannedPageEvenWithStatus200() {
        val proxy = fakeProxy {
            httpResponse(
                200, "OK", emptyMap(),
                "<html>example temporarily banned due to excessive request rate. The ban expires in 2 hours and 10 minutes</html>"
            )
        }
        val result = ExitIpProber.probeUrl(proxy.port, target(), 3000)
        assertEquals(ExitIpProbeState.Banned, result.state)
        assertFalse(result.ok)
        assertEquals(200, result.status)
        assertEquals("IP rate-limited", result.error)
        assertTrue(result.detail.contains("The ban expires in 2 hours and 10 minutes"))
    }

    @Test
    fun classifiesBlockedResponses() {
        val forbidden = fakeProxy { httpResponse(403, "Forbidden", emptyMap(), "denied") }
        assertEquals(ExitIpProbeState.Blocked, ExitIpProber.probeUrl(forbidden.port, target(), 3000).state)

        val challenge = fakeProxy {
            httpResponse(
                200, "OK",
                mapOf("Server" to "cloudflare", "CF-Mitigated" to "challenge"),
                "example"
            )
        }
        val challengeResult = ExitIpProber.probeUrl(challenge.port, target(), 3000)
        assertEquals(ExitIpProbeState.Blocked, challengeResult.state)
        assertEquals("Cloudflare challenge", challengeResult.error)
    }

    @Test
    fun followsRedirects() {
        val proxy = fakeProxy { requestLine ->
            if (requestLine.contains("/final")) {
                httpResponse(200, "OK", emptyMap(), "example final")
            } else {
                httpResponse(302, "Found", mapOf("Location" to "http://example.test/final"), "")
            }
        }
        val result = ExitIpProber.probeUrl(proxy.port, target(), 3000)
        assertEquals(ExitIpProbeState.Ok, result.state)
        assertEquals(2, proxy.requests.size)
        assertTrue(proxy.requests[1].startsWith("GET http://example.test/final HTTP/1.1"))
    }

    @Test
    fun reportsTimeoutWhenProxyDoesNotAnswer() {
        val proxy = fakeProxy { null }
        val started = System.currentTimeMillis()
        val result = ExitIpProber.probeUrl(proxy.port, target(), 400)
        val elapsed = System.currentTimeMillis() - started
        assertEquals(ExitIpProbeState.Timeout, result.state)
        assertEquals("Timeout", result.error)
        assertTrue("elapsed=$elapsed", elapsed < 3000)
    }

    @Test
    fun reportsFailureWhenNothingListens() {
        // bind then close to obtain a port nobody listens on
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val result = ExitIpProber.probeUrl(port, target(), 800)
        assertEquals(ExitIpProbeState.Failed, result.state)
        assertFalse(result.ok)
    }

    @Test
    fun fetchesEgressIpAndValidatesCandidate() {
        val proxy = fakeProxy { requestLine ->
            if (requestLine.contains("ipify")) {
                httpResponse(200, "OK", mapOf("Content-Type" to "application/json"), """{"ip":"85.211.240.74"}""")
            } else {
                httpResponse(200, "OK", emptyMap(), "example page")
            }
        }
        // Production uses https://api.ipify.org (CONNECT tunnel); the plain http check URL exercises
        // the same proxy request/parse path against the in-process fake proxy.
        val checkUrl = java.net.URL("http://example.test/ipify")
        assertEquals("85.211.240.74", ExitIpProber.fetchEgressViaProxy(proxy.port, 2000, checkUrl))

        val match = ExitIpProber.probeCandidate(proxy.port, "85.211.240.74", target(), 2000, checkUrl)
        assertEquals(ExitIpProbeState.Ok, match.state)
        assertTrue(match.egressOk)
        assertEquals("85.211.240.74", match.egressIp)

        val mismatch = ExitIpProber.probeCandidate(proxy.port, "48.198.74.45", target(), 2000, checkUrl)
        assertEquals(ExitIpProbeState.Ok, mismatch.state)
        assertFalse(mismatch.egressOk)
        assertEquals("85.211.240.74", mismatch.egressIp)
    }

    @Test
    fun fetchesEgressPlainTextBody() {
        val proxy = fakeProxy { httpResponse(200, "OK", emptyMap(), "85.211.240.74") }
        val checkUrl = java.net.URL("http://example.test/ipify")
        assertEquals("85.211.240.74", ExitIpProber.fetchEgressViaProxy(proxy.port, 2000, checkUrl))
    }

    private class FakeProxy(private val handler: (String) -> ByteArray?) : Closeable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort
        val requests = CopyOnWriteArrayList<String>()
        private val running = AtomicBoolean(true)
        private val executor = Executors.newCachedThreadPool()

        init {
            executor.execute {
                while (running.get()) {
                    val socket = try {
                        server.accept()
                    } catch (e: Exception) {
                        break
                    }
                    executor.execute { handle(socket) }
                }
            }
        }

        private fun handle(socket: Socket) {
            try {
                socket.use { s ->
                    s.soTimeout = 5000
                    val input = BufferedInputStream(s.getInputStream())
                    val header = readHeaders(input) ?: return
                    val requestLine = header.lineSequence().firstOrNull().orEmpty()
                    requests.add(requestLine)
                    val response = handler(requestLine)
                    if (response == null) {
                        Thread.sleep(1500)
                        return
                    }
                    s.getOutputStream().write(response)
                    s.getOutputStream().flush()
                }
            } catch (e: Exception) {
                // client disconnected
            }
        }

        private fun readHeaders(input: BufferedInputStream): String? {
            val out = java.io.ByteArrayOutputStream()
            var matched = 0
            while (out.size() < 64 * 1024) {
                val b = input.read()
                if (b < 0) return null
                out.write(b)
                matched = when {
                    (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                    (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                    b == '\r'.code -> 1
                    else -> 0
                }
                if (matched == 4) break
            }
            return out.toString("ISO-8859-1")
        }

        override fun close() {
            running.set(false)
            try {
                server.close()
            } catch (e: Exception) {
                // ignore
            }
            executor.shutdownNow()
        }
    }
}

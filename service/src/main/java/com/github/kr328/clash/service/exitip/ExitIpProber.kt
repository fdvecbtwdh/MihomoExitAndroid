package com.github.kr328.clash.service.exitip

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URL

// Exit IP probing through a local mixed/HTTP listener of the core: every candidate clone is
// exposed on 127.0.0.1:<port>, so a plain HTTP proxy request reaches the internet through that
// specific exit IP. Classification rules mirror the Windows client (probe.ts).

const val EXIT_IP_CHECK_URL = "https://api.ipify.org?format=json"
const val EXIT_IP_MAX_BODY_BYTES = 32 * 1024
const val EXIT_IP_BROWSER_UA =
    "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

data class ExitIpUrlResult(
    val state: ExitIpProbeState,
    val ok: Boolean,
    val status: Int?,
    val delayMs: Long,
    val error: String,
    val detail: String,
)

object ExitIpProber {
    fun probeUrl(
        proxyPort: Int,
        target: ExitIpProbeTarget,
        timeoutMs: Int,
        proxyHost: String = "127.0.0.1",
    ): ExitIpUrlResult {
        val started = System.currentTimeMillis()
        var currentUrl = try {
            URL(target.url)
        } catch (e: Exception) {
            return ExitIpUrlResult(ExitIpProbeState.Failed, false, null, 0, "Invalid URL: ${target.url}", "")
        }
        var redirects = 0
        while (true) {
            val connection = try {
                openGet(currentUrl, proxyHost, proxyPort, timeoutMs)
            } catch (e: Exception) {
                val (state, error) = classifyException(e)
                return ExitIpUrlResult(state, false, null, System.currentTimeMillis() - started, error, "")
            }
            try {
                val code = connection.responseCode
                val headers = readHeaders(connection)
                val body = readLimited(if (code in 200..299) connection.inputStream else connection.errorStream)
                if (code in 300..399 && redirects < 3 && target.followRedirects) {
                    val location = headers["location"]
                    if (!location.isNullOrBlank()) {
                        try {
                            currentUrl = URL(currentUrl, location)
                            redirects += 1
                            continue
                        } catch (e: Exception) {
                            // fall through and classify the redirect response
                        }
                    }
                }
                val classified = classifyExitIpResponse(target, code, headers, body)
                return ExitIpUrlResult(
                    classified.state,
                    classified.ok,
                    classified.status,
                    System.currentTimeMillis() - started,
                    classified.error,
                    classified.detail
                )
            } catch (e: Exception) {
                val (state, error) = classifyException(e)
                return ExitIpUrlResult(state, false, null, System.currentTimeMillis() - started, error, "")
            } finally {
                try {
                    connection.disconnect()
                } catch (ignored: Exception) {
                }
            }
        }
    }

    /** Requests api.ipify.org through the local proxy port, returns the egress IP or "". */
    fun fetchEgressViaProxy(
        proxyPort: Int,
        timeoutMs: Int,
        checkUrl: URL = URL(EXIT_IP_CHECK_URL),
        proxyHost: String = "127.0.0.1",
    ): String {
        val connection = try {
            openGet(checkUrl, proxyHost, proxyPort, timeoutMs)
        } catch (e: Exception) {
            return ""
        }
        try {
            if (connection.responseCode != 200) return ""
            val body = readLimited(connection.inputStream, 4096)
            return parseIpifyIp(body)
        } catch (e: Exception) {
            return ""
        } finally {
            try {
                connection.disconnect()
            } catch (ignored: Exception) {
            }
        }
    }

    fun probeCandidate(
        proxyPort: Int,
        expectedIp: String,
        target: ExitIpProbeTarget,
        timeoutMs: Int,
        checkUrl: URL = URL(EXIT_IP_CHECK_URL),
        proxyHost: String = "127.0.0.1",
    ): ExitIpProbeResult {
        val urlResult = probeUrl(proxyPort, target, timeoutMs, proxyHost)
        val egressIp = fetchEgressViaProxy(proxyPort, timeoutMs, checkUrl, proxyHost)
        return ExitIpProbeResult(
            state = urlResult.state,
            ok = urlResult.ok,
            status = urlResult.status,
            delayMs = urlResult.delayMs,
            error = urlResult.error,
            detail = urlResult.detail,
            egressIp = egressIp,
            egressOk = egressIp.isNotEmpty() && egressIp == expectedIp,
        )
    }

    /**
     * Fetches [url] once (following up to 3 redirects) through the core's local HTTP listener when
     * [proxyPort] > 0, otherwise directly; classifies status / title / Cloudflare markers and
     * builds a preset suggestion. Never throws.
     */
    fun inspectUrl(
        proxyPort: Int,
        url: String,
        timeoutMs: Int,
        proxyHost: String = "127.0.0.1",
    ): ExitIpTargetInspectResult {
        val via = if (proxyPort > 0) "proxy" else "direct"
        val started = System.currentTimeMillis()
        var currentUrl = try {
            URL(url)
        } catch (e: Exception) {
            return buildExitIpInspectResult(url, null, emptyMap(), "", via, 0, "Invalid URL: $url")
        }
        var redirects = 0
        while (true) {
            val connection = try {
                if (proxyPort > 0) {
                    openGet(currentUrl, proxyHost, proxyPort, timeoutMs)
                } else {
                    openGetDirect(currentUrl, timeoutMs)
                }
            } catch (e: Exception) {
                val (_, error) = classifyException(e)
                return buildExitIpInspectResult(
                    url, null, emptyMap(), "", via, System.currentTimeMillis() - started, error
                )
            }
            try {
                val code = connection.responseCode
                val headers = readHeaders(connection)
                val body = readLimited(
                    if (code in 200..299) connection.inputStream else connection.errorStream,
                    EXIT_IP_INSPECT_MAX_BODY_BYTES
                )
                if (code in 300..399 && redirects < 3) {
                    val location = headers["location"]
                    if (!location.isNullOrBlank()) {
                        try {
                            currentUrl = URL(currentUrl, location)
                            redirects += 1
                            continue
                        } catch (e: Exception) {
                            // classify the redirect response as-is
                        }
                    }
                }
                return buildExitIpInspectResult(
                    url = url,
                    status = code,
                    headers = headers,
                    body = body,
                    via = via,
                    delayMs = System.currentTimeMillis() - started,
                )
            } catch (e: Exception) {
                val (_, error) = classifyException(e)
                return buildExitIpInspectResult(
                    url, null, emptyMap(), "", via, System.currentTimeMillis() - started, error
                )
            } finally {
                try {
                    connection.disconnect()
                } catch (ignored: Exception) {
                }
            }
        }
    }

    private fun openGet(url: URL, proxyHost: String, proxyPort: Int, timeoutMs: Int): HttpURLConnection {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(proxyHost, proxyPort))
        return configureGet(url.openConnection(proxy) as HttpURLConnection, timeoutMs)
    }

    private fun openGetDirect(url: URL, timeoutMs: Int): HttpURLConnection =
        configureGet(url.openConnection(Proxy.NO_PROXY) as HttpURLConnection, timeoutMs)

    private fun configureGet(connection: HttpURLConnection, timeoutMs: Int): HttpURLConnection {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = timeoutMs
        connection.readTimeout = timeoutMs
        connection.requestMethod = "GET"
        connection.useCaches = false
        connection.setRequestProperty("User-Agent", EXIT_IP_BROWSER_UA)
        connection.setRequestProperty(
            "Accept",
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        )
        connection.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
        connection.setRequestProperty("Accept-Encoding", "identity")
        connection.setRequestProperty("Connection", "close")
        return connection
    }

    private fun readHeaders(connection: HttpURLConnection): Map<String, String> {
        val result = HashMap<String, String>()
        val fields = connection.headerFields ?: return result
        for ((key, value) in fields) {
            if (key.isNullOrEmpty() || value == null) continue
            result[key.lowercase()] = value.joinToString(", ")
        }
        return result
    }

    private fun readLimited(input: InputStream?, limit: Int = EXIT_IP_MAX_BODY_BYTES): String {
        if (input == null) return ""
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        try {
            while (out.size() < limit) {
                val read = input.read(buffer, 0, minOf(buffer.size, limit - out.size()))
                if (read <= 0) break
                out.write(buffer, 0, read)
            }
        } catch (e: Exception) {
            // keep whatever was read so far
        } finally {
            try {
                input.close()
            } catch (ignored: Exception) {
            }
        }
        return out.toString("UTF-8")
    }

    private fun classifyException(error: Exception): Pair<ExitIpProbeState, String> {
        val timeout = error is SocketTimeoutException ||
            (error.cause is SocketTimeoutException) ||
            error.message?.contains("timed out", ignoreCase = true) == true
        return classifyExitIpError(error.javaClass.simpleName ?: "Error", error.message ?: "", timeout)
    }
}

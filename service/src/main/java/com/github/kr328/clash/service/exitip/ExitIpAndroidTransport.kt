package com.github.kr328.clash.service.exitip

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import com.github.kr328.clash.service.clash.module.TunModule
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Runtime transport for DNS pool discovery on Android.
 *
 * When the VPN (TUN) of this app is active, plain sockets would be routed back into our own
 * tunnel (and hostname lookups would hit the tunnel's fake-ip DNS). To stay direct we bind
 * sockets to an underlying non-VPN network and resolve names through that network.
 */
class ExitIpAndroidTransport(context: Context) : ExitIpDnsTransport {
    private val appContext = context.applicationContext
    private val connectivity: ConnectivityManager? =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private fun findUnderlyingNetwork(): Network? {
        val cm = connectivity ?: return null
        val networks = try {
            cm.allNetworks
        } catch (e: Exception) {
            return null
        }
        var fallback: Network? = null
        for (network in networks) {
            val caps = try {
                cm.getNetworkCapabilities(network)
            } catch (e: Exception) {
                null
            } ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return network
            if (fallback == null) fallback = network
        }
        return fallback
    }

    private fun resolve(host: String, network: Network?): Array<InetAddress> {
        if (network != null) {
            try {
                val resolved = network.getAllByName(host)
                if (resolved.isNotEmpty()) return resolved
            } catch (e: Exception) {
                // fall through to the default resolver
            }
        }
        return InetAddress.getAllByName(host)
    }

    private fun openTcp(host: String, port: Int, timeoutMs: Int): Socket {
        val network = findUnderlyingNetwork()
        val addresses = resolve(host, network)
        var last: Exception? = null
        for (address in addresses) {
            val socket = Socket()
            try {
                if (network != null) {
                    try {
                        network.bindSocket(socket)
                    } catch (e: Exception) {
                        // binding is best-effort
                    }
                }
                if (network == null) {
                    TunModule.protectSocket(socket)
                }
                socket.connect(InetSocketAddress(address, port), timeoutMs)
                socket.soTimeout = timeoutMs
                return socket
            } catch (e: Exception) {
                last = e
                try {
                    socket.close()
                } catch (ignored: Exception) {
                }
            }
        }
        throw last ?: IOException("Cannot connect to $host:$port")
    }

    override fun udpQuery(server: String, port: Int, packet: ByteArray, timeoutMs: Int): ByteArray? {
        val socket = try {
            DatagramSocket()
        } catch (e: Exception) {
            return null
        }
        try {
            val network = findUnderlyingNetwork()
            if (network != null) {
                try {
                    network.bindSocket(socket)
                } catch (e: Exception) {
                    // best-effort
                }
            } else {
                TunModule.protectSocket(socket)
            }
            socket.soTimeout = timeoutMs.coerceAtLeast(1)
            val address = InetAddress.getByName(server)
            socket.send(DatagramPacket(packet, packet.size, address, port))
            if (packet.size < 2) return null
            val expectedId = ((packet[0].toInt() and 0xff) shl 8) or (packet[1].toInt() and 0xff)
            val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(1)
            val buffer = ByteArray(4096)
            while (true) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) return null
                socket.soTimeout = remaining.toInt().coerceAtLeast(1)
                val response = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(response)
                } catch (e: Exception) {
                    return null
                }
                if (response.length >= 2) {
                    val id = ((buffer[0].toInt() and 0xff) shl 8) or (buffer[1].toInt() and 0xff)
                    if (id == expectedId) return buffer.copyOf(response.length)
                }
            }
        } catch (e: Exception) {
            return null
        } finally {
            try {
                socket.close()
            } catch (ignored: Exception) {
            }
        }
    }

    override fun dohGet(url: String, timeoutMs: Int): String? {
        val parsed = try {
            URL(url)
        } catch (e: Exception) {
            return null
        }
        val host = parsed.host
        val port = if (parsed.port > 0) parsed.port else if (parsed.protocol.equals("https", true)) 443 else 80
        val path = buildString {
            append(parsed.path.ifEmpty { "/" })
            if (!parsed.query.isNullOrEmpty()) append('?').append(parsed.query)
        }
        var raw: Socket? = null
        try {
            raw = openTcp(host, port, timeoutMs)
            val socket: Socket = if (parsed.protocol.equals("https", true)) {
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val ssl = factory.createSocket(raw, host, port, true) as SSLSocket
                ssl.soTimeout = timeoutMs.coerceAtLeast(1)
                if (Build.VERSION.SDK_INT >= 24) {
                    val params = ssl.sslParameters
                    params.endpointIdentificationAlgorithm = "HTTPS"
                    ssl.sslParameters = params
                }
                ssl.startHandshake()
                if (Build.VERSION.SDK_INT < 24) {
                    if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
                        throw SSLPeerUnverifiedException("Hostname $host not verified")
                    }
                }
                ssl
            } else {
                raw
            }
            val request = buildString {
                append("GET ").append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(host).append("\r\n")
                append("User-Agent: ").append(EXIT_IP_BROWSER_UA).append("\r\n")
                append("Accept: application/dns-json, application/json\r\n")
                append("Connection: close\r\n\r\n")
            }
            socket.getOutputStream().apply {
                write(request.toByteArray(Charsets.US_ASCII))
                flush()
            }
            val response = readHttpResponse(socket.getInputStream()) ?: return null
            return if (response.first in 200..299) response.second else null
        } catch (e: Exception) {
            return null
        } finally {
            try {
                raw?.close()
            } catch (ignored: Exception) {
            }
        }
    }

    companion object {
        const val EXIT_IP_BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        private const val MAX_HEADER_BYTES = 64 * 1024
        private const val MAX_BODY_BYTES = 512 * 1024

        internal fun readHttpResponse(input: InputStream): Pair<Int, String>? {
            val headerBytes = ByteArrayOutputStream()
            var matched = 0
            while (true) {
                val b = input.read()
                if (b < 0) return null
                headerBytes.write(b)
                if (headerBytes.size() > MAX_HEADER_BYTES) return null
                matched = when {
                    (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                    (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                    b == '\r'.code -> 1
                    else -> 0
                }
                if (matched == 4) break
            }
            val headerText = headerBytes.toString("ISO-8859-1")
            val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
            val statusLine = lines.firstOrNull() ?: return null
            val parts = statusLine.split(' ')
            val code = parts.getOrNull(1)?.toIntOrNull() ?: return null
            val headers = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val index = line.indexOf(':')
                if (index <= 0) continue
                headers[line.substring(0, index).trim().lowercase()] = line.substring(index + 1).trim()
            }
            val chunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
            val body = if (chunked) {
                readChunkedBody(input, MAX_BODY_BYTES)
            } else {
                val length = headers["content-length"]?.toLongOrNull()
                if (length != null) readExactOrLess(input, length.coerceAtMost(MAX_BODY_BYTES.toLong()).toInt()) else readAllLimited(input, MAX_BODY_BYTES)
            }
            return code to String(body, Charsets.UTF_8)
        }

        private fun readExactOrLess(input: InputStream, length: Int): ByteArray {
            val out = ByteArray(length)
            var offset = 0
            while (offset < length) {
                val read = try {
                    input.read(out, offset, length - offset)
                } catch (e: Exception) {
                    -1
                }
                if (read <= 0) break
                offset += read
            }
            return if (offset == length) out else out.copyOf(offset)
        }

        private fun readAllLimited(input: InputStream, limit: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (out.size() < limit) {
                val read = try {
                    input.read(buffer, 0, minOf(buffer.size, limit - out.size()))
                } catch (e: Exception) {
                    -1
                }
                if (read <= 0) break
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }

        private fun readAsciiLine(input: InputStream, limit: Int = 1024): String? {
            val out = ByteArrayOutputStream()
            while (out.size() < limit) {
                val b = input.read()
                if (b < 0) return if (out.size() == 0) null else out.toString("ISO-8859-1")
                if (b == '\n'.code) return out.toString("ISO-8859-1").trimEnd('\r')
                out.write(b)
            }
            return null
        }

        private fun readChunkedBody(input: InputStream, limit: Int): ByteArray {
            val out = ByteArrayOutputStream()
            while (out.size() < limit) {
                val line = readAsciiLine(input) ?: break
                val size = line.substringBefore(';').trim().toIntOrNull(16) ?: break
                if (size <= 0) break
                val chunk = readExactOrLess(input, minOf(size, limit - out.size()))
                out.write(chunk)
                readAsciiLine(input) // trailing CRLF of the chunk
                if (chunk.size < size) break
            }
            return out.toByteArray()
        }
    }
}

package com.github.kr328.clash.service.exitip

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.Random

// Exit IP pool discovery, ported from the Windows client's src/main/exitIp/dns.ts:
//   1. DoH (dns.alidns.com) resolves vip7/vip8.alidns.com to the authoritative NS IPs
//   2. UDP DNS A queries straight to those NS (up to 80 queries / ~10s) collect the rotating pool
//   3. when fewer than 2 IPs show up, fall back to recursive DoH queries (up to 3 attempts)
// Packet encoding/decoding and the pool enumeration loops are pure and unit-testable; the actual
// sockets are provided by ExitIpDnsTransport.

const val EXIT_IP_DOH_URL = "https://dns.alidns.com/resolve"
val EXIT_IP_NS_BOOTSTRAP_NAMES = listOf("vip7.alidns.com", "vip8.alidns.com")

const val DNS_TYPE_A = 1
const val DNS_TYPE_NS = 2
const val DNS_TYPE_CNAME = 5
const val EXIT_IP_DNS_QUERY_COUNT = 80
const val EXIT_IP_DNS_TOTAL_TIMEOUT_MS = 10_000L
const val EXIT_IP_DNS_PER_QUERY_TIMEOUT_MS = 500
const val EXIT_IP_DOH_TIMEOUT_MS = 4_000
const val EXIT_IP_DOH_FALLBACK_ATTEMPTS = 3

data class DnsQuestion(val name: String, val type: Int, val cls: Int)

data class DnsAnswer(val name: String, val type: Int, val cls: Int, val ttl: Long, val data: String)

data class DnsResponse(
    val id: Int,
    val flags: Int,
    val questions: List<DnsQuestion>,
    val answers: List<DnsAnswer>,
)

interface ExitIpDnsTransport {
    /** Sends one UDP packet to server:port and returns the raw reply, or null on timeout/error. */
    fun udpQuery(server: String, port: Int, packet: ByteArray, timeoutMs: Int): ByteArray?

    /** GET a DoH JSON URL, returns the body when HTTP 2xx, else null. */
    fun dohGet(url: String, timeoutMs: Int): String?
}

private fun ByteArray.u16(offset: Int): Int =
    ((this[offset].toInt() and 0xff) shl 8) or (this[offset + 1].toInt() and 0xff)

private fun ByteArray.u32(offset: Int): Long =
    ((this[offset].toLong() and 0xff) shl 24) or
        ((this[offset + 1].toLong() and 0xff) shl 16) or
        ((this[offset + 2].toLong() and 0xff) shl 8) or
        (this[offset + 3].toLong() and 0xff)

fun encodeDnsName(name: String): ByteArray {
    val host = name.trim().trimEnd('.')
    if (host.isEmpty()) throw IllegalArgumentException("empty dns name")
    val out = ByteArrayOutputStream()
    for (label in host.split('.')) {
        if (label.isEmpty()) throw IllegalArgumentException("empty dns label")
        val raw = label.toByteArray(Charsets.US_ASCII)
        if (raw.size > 63) throw IllegalArgumentException("dns label too long")
        out.write(raw.size)
        out.write(raw)
    }
    out.write(0)
    return out.toByteArray()
}

fun buildDnsQuery(name: String, qtype: Int = DNS_TYPE_A, qid: Int = 0): ByteArray {
    val nameBytes = encodeDnsName(name)
    val out = ByteArray(12 + nameBytes.size + 4)
    out[0] = ((qid shr 8) and 0xff).toByte()
    out[1] = (qid and 0xff).toByte()
    out[2] = 0x01 // RD
    out[3] = 0x00
    out[5] = 0x01 // QDCOUNT = 1
    System.arraycopy(nameBytes, 0, out, 12, nameBytes.size)
    var offset = 12 + nameBytes.size
    out[offset] = ((qtype shr 8) and 0xff).toByte()
    out[offset + 1] = (qtype and 0xff).toByte()
    out[offset + 2] = 0x00
    out[offset + 3] = 0x01 // QCLASS = IN
    return out
}

fun decodeDnsName(data: ByteArray, start: Int): Pair<String, Int> {
    val labels = ArrayList<String>()
    var offset = start
    var endOffset = -1
    var jumped = false
    val seen = HashSet<Int>()
    while (true) {
        if (offset >= data.size) throw IllegalArgumentException("dns name truncated")
        val length = data[offset].toInt() and 0xff
        if (length == 0) {
            offset += 1
            break
        }
        if ((length and 0xc0) == 0xc0) {
            if (offset + 1 >= data.size) throw IllegalArgumentException("dns pointer truncated")
            val pointer = ((length and 0x3f) shl 8) or (data[offset + 1].toInt() and 0xff)
            if (!jumped) endOffset = offset + 2
            if (pointer >= data.size || !seen.add(pointer)) throw IllegalArgumentException("dns pointer invalid")
            offset = pointer
            jumped = true
            continue
        }
        if ((length and 0xc0) != 0) throw IllegalArgumentException("dns label invalid")
        offset += 1
        if (offset + length > data.size) throw IllegalArgumentException("dns label truncated")
        labels.add(String(data, offset, length, Charsets.ISO_8859_1))
        offset += length
    }
    return labels.joinToString(".") to (if (endOffset >= 0) endOffset else offset)
}

fun parseDnsResponse(data: ByteArray): DnsResponse {
    if (data.size < 12) throw IllegalArgumentException("dns response too short")
    val id = data.u16(0)
    val flags = data.u16(2)
    val qdCount = data.u16(4)
    val anCount = data.u16(6)
    var offset = 12
    val questions = ArrayList<DnsQuestion>()
    for (i in 0 until qdCount) {
        val (name, next) = decodeDnsName(data, offset)
        offset = next
        if (offset + 4 > data.size) throw IllegalArgumentException("dns question truncated")
        questions.add(DnsQuestion(name, data.u16(offset), data.u16(offset + 2)))
        offset += 4
    }
    val answers = ArrayList<DnsAnswer>()
    for (i in 0 until anCount) {
        val (name, next) = decodeDnsName(data, offset)
        offset = next
        if (offset + 10 > data.size) throw IllegalArgumentException("dns answer truncated")
        val type = data.u16(offset)
        val cls = data.u16(offset + 2)
        val ttl = data.u32(offset + 4)
        val rdLength = data.u16(offset + 8)
        offset += 10
        if (offset + rdLength > data.size) throw IllegalArgumentException("dns rdata truncated")
        val value = when {
            type == DNS_TYPE_A && rdLength == 4 ->
                "${data[offset].toInt() and 0xff}.${data[offset + 1].toInt() and 0xff}." +
                    "${data[offset + 2].toInt() and 0xff}.${data[offset + 3].toInt() and 0xff}"
            type == DNS_TYPE_NS || type == DNS_TYPE_CNAME -> decodeDnsName(data, offset).first
            else -> data.copyOfRange(offset, offset + rdLength).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
        answers.add(DnsAnswer(name, type, cls, ttl, value))
        offset += rdLength
    }
    return DnsResponse(id, flags, questions, answers)
}

fun parseDnsARecords(data: ByteArray): List<String> {
    val parsed = parseDnsResponse(data)
    return parsed.answers
        .filter { it.type == DNS_TYPE_A && isIpv4(it.data) }
        .map { it.data }
        .distinct()
}

fun dedupeStrings(items: List<String>): List<String> {
    val out = ArrayList<String>(items.size)
    val seen = HashSet<String>()
    for (item in items) {
        if (seen.add(item)) out.add(item)
    }
    return out
}

private fun recordType(kind: String): Int? = when (kind.trim().uppercase()) {
    "A", "1" -> DNS_TYPE_A
    "NS", "2" -> DNS_TYPE_NS
    "CNAME", "5" -> DNS_TYPE_CNAME
    else -> null
}

fun parseDohAnswers(payload: String, rrType: String = "A"): List<String> {
    val wanted = recordType(rrType) ?: return emptyList()
    val root = try {
        Json.parseToJsonElement(payload)
    } catch (e: Exception) {
        return emptyList()
    }
    if (root !is JsonObject) return emptyList()
    val answers: JsonArray = when (val a = root["Answer"] ?: root["answers"]) {
        is JsonArray -> a
        else -> return emptyList()
    }
    val out = ArrayList<String>()
    for (item in answers) {
        if (item !is JsonObject) continue
        val typeElement: JsonElement? = item["type"]
        val kind: Int? = when (typeElement) {
            is JsonPrimitive -> if (typeElement.isString) recordType(typeElement.content) else typeElement.intOrNull
            else -> null
        }
        if (kind != wanted) continue
        val dataElement = item["data"]
        if (dataElement !is JsonPrimitive || !dataElement.isString) continue
        val value = dataElement.content.trim()
        if (wanted == DNS_TYPE_A) {
            if (!isIpv4(value)) continue
            out.add(value)
        } else {
            val name = value.trimEnd('.')
            if (name.isNotEmpty()) out.add(name)
        }
    }
    return out.distinct()
}

fun dohUrl(name: String, rrType: String = "A"): String =
    "$EXIT_IP_DOH_URL?name=${URLEncoder.encode(name, "UTF-8")}&type=$rrType"

data class ExitIpUdpCollectOptions(
    val maxQueries: Int = EXIT_IP_DNS_QUERY_COUNT,
    val totalTimeoutMs: Long = EXIT_IP_DNS_TOTAL_TIMEOUT_MS,
    val perQueryTimeoutMs: Int = EXIT_IP_DNS_PER_QUERY_TIMEOUT_MS,
    val shouldStop: () -> Boolean = { false },
    val random: Random = Random(),
    val now: () -> Long = { System.currentTimeMillis() },
)

fun udpCollectExitIps(
    transport: ExitIpDnsTransport,
    servers: List<String>,
    host: String,
    options: ExitIpUdpCollectOptions = ExitIpUdpCollectOptions(),
): List<String> {
    val nsIps = servers.map { it.trim() }.filter { isIpv4(it) }.distinct()
    if (nsIps.isEmpty() || options.maxQueries <= 0) return emptyList()
    val results = ArrayList<String>()
    val seen = HashSet<String>()
    val failures = HashMap<String, Int>().apply { nsIps.forEach { put(it, 0) } }
    val deadline = options.now() + options.totalTimeoutMs.coerceAtLeast(100)
    var stagnant = 0
    for (index in 0 until options.maxQueries) {
        if (options.now() >= deadline) break
        if (options.shouldStop()) break
        val alive = nsIps.filter { (failures[it] ?: 0) < 3 }
        if (alive.isEmpty()) break
        val server = alive[index % alive.size]
        val qid = options.random.nextInt(0x10000)
        val raw = try {
            transport.udpQuery(server, 53, buildDnsQuery(host, DNS_TYPE_A, qid), options.perQueryTimeoutMs)
        } catch (e: Exception) {
            null
        }
        if (raw != null) {
            failures[server] = 0
            var added = false
            try {
                for (ip in parseDnsARecords(raw)) {
                    if (seen.add(ip)) {
                        results.add(ip)
                        added = true
                    }
                }
            } catch (e: Exception) {
                failures[server] = (failures[server] ?: 0) + 1
                continue
            }
            stagnant = if (added) 0 else stagnant + 1
        } else {
            failures[server] = (failures[server] ?: 0) + 1
        }
        if (results.size >= 2 && stagnant >= 30) break
    }
    return results
}

data class DiscoverExitIpPoolOptions(
    val maxQueries: Int = EXIT_IP_DNS_QUERY_COUNT,
    val totalTimeoutMs: Long = EXIT_IP_DNS_TOTAL_TIMEOUT_MS,
    val perQueryTimeoutMs: Int = EXIT_IP_DNS_PER_QUERY_TIMEOUT_MS,
    val dohAttempts: Int = EXIT_IP_DOH_FALLBACK_ATTEMPTS,
    val dohTimeoutMs: Int = EXIT_IP_DOH_TIMEOUT_MS,
    val shouldStop: () -> Boolean = { false },
    val random: Random = Random(),
    val now: () -> Long = { System.currentTimeMillis() },
)

/** Discovers the exit IP pool of a node domain (deduplicated, discovery order). */
fun discoverExitIpPool(
    transport: ExitIpDnsTransport,
    host: String,
    options: DiscoverExitIpPoolOptions = DiscoverExitIpPoolOptions(),
): List<String> {
    val targetHost = normalizeHost(host)
    val results = ArrayList<String>()
    val seen = HashSet<String>()
    fun merge(ips: List<String>) {
        for (ip in ips) if (seen.add(ip)) results.add(ip)
    }

    val nsIps = ArrayList<String>()
    for (name in EXIT_IP_NS_BOOTSTRAP_NAMES) {
        if (options.shouldStop()) break
        try {
            val body = transport.dohGet(dohUrl(name, "A"), options.dohTimeoutMs) ?: continue
            for (ip in parseDohAnswers(body, "A")) {
                if (!nsIps.contains(ip)) nsIps.add(ip)
            }
        } catch (e: Exception) {
            // single bootstrap failure does not block the other
        }
    }

    if (nsIps.isNotEmpty() && !options.shouldStop()) {
        try {
            merge(
                udpCollectExitIps(
                    transport,
                    nsIps,
                    targetHost,
                    ExitIpUdpCollectOptions(
                        maxQueries = options.maxQueries,
                        totalTimeoutMs = options.totalTimeoutMs,
                        perQueryTimeoutMs = options.perQueryTimeoutMs,
                        shouldStop = options.shouldStop,
                        random = options.random,
                        now = options.now,
                    )
                )
            )
        } catch (e: Exception) {
            // fall through to DoH fallback
        }
    }

    if (results.size < 2 && !options.shouldStop()) {
        for (i in 0 until options.dohAttempts.coerceAtLeast(0)) {
            if (options.shouldStop()) break
            try {
                val body = transport.dohGet(dohUrl(targetHost, "A"), options.dohTimeoutMs)
                if (body != null) merge(parseDohAnswers(body, "A"))
            } catch (e: Exception) {
                // ignore single failure
            }
            if (results.size >= 2) break
        }
    }
    return results
}

package com.github.kr328.clash.service.exitip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Random

class ExitIpDnsTest {
    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun u16(value: Int): ByteArray = byteArrayOf(((value shr 8) and 0xff).toByte(), (value and 0xff).toByte())

    private fun u32(value: Long): ByteArray = byteArrayOf(
        ((value shr 24) and 0xff).toByte(),
        ((value shr 16) and 0xff).toByte(),
        ((value shr 8) and 0xff).toByte(),
        (value and 0xff).toByte(),
    )

    /** Builds a DNS A response: question at 12, answers with name pointer 0xC00C. */
    private fun dnsAResponse(qid: Int, name: String, ips: List<String>, ttl: Long = 60): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(u16(qid))
        out.write(u16(0x8180))
        out.write(u16(1))
        out.write(u16(ips.size))
        out.write(u16(0))
        out.write(u16(0))
        out.write(encodeDnsName(name))
        out.write(u16(DNS_TYPE_A))
        out.write(u16(1))
        for (ip in ips) {
            out.write(u16(0xc00c))
            out.write(u16(DNS_TYPE_A))
            out.write(u16(1))
            out.write(u32(ttl))
            out.write(u16(4))
            val parts = ip.split('.').map { it.toInt() }
            out.write(byteArrayOf(parts[0].toByte(), parts[1].toByte(), parts[2].toByte(), parts[3].toByte()))
        }
        return out.toByteArray()
    }

    private fun qidOf(packet: ByteArray): Int =
        ((packet[0].toInt() and 0xff) shl 8) or (packet[1].toInt() and 0xff)

    @Test
    fun buildsDnsQueryPacket() {
        val packet = buildDnsQuery("example.com", DNS_TYPE_A, 0x1234)
        assertEquals(
            "123401000001000000000000" +
                "076578616d706c6503636f6d00" +
                "00010001",
            hex(packet)
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsEmptyDnsName() {
        encodeDnsName("")
    }

    @Test
    fun decodesCompressedNames() {
        val response = dnsAResponse(0xbeef, "node.example.com", listOf("1.2.3.4", "5.6.7.8"))
        val parsed = parseDnsResponse(response)
        assertEquals(0xbeef, parsed.id)
        assertEquals(1, parsed.questions.size)
        assertEquals("node.example.com", parsed.questions[0].name)
        assertEquals(DNS_TYPE_A, parsed.questions[0].type)
        assertEquals(2, parsed.answers.size)
        assertEquals("node.example.com", parsed.answers[0].name)
        assertEquals(60L, parsed.answers[0].ttl)
        assertEquals("1.2.3.4", parsed.answers[0].data)
        assertEquals("5.6.7.8", parsed.answers[1].data)
        assertEquals(listOf("1.2.3.4", "5.6.7.8"), parseDnsARecords(response))
    }

    @Test
    fun parsesNsAndCnameFromRdata() {
        val out = ByteArrayOutputStream()
        out.write(u16(1))
        out.write(u16(0x8180))
        out.write(u16(1))
        out.write(u16(2))
        out.write(u16(0))
        out.write(u16(0))
        out.write(encodeDnsName("vip7.alidns.com"))
        out.write(u16(DNS_TYPE_A))
        out.write(u16(1))
        // CNAME answer: name pointer to 12, rdata = encoded name
        out.write(u16(0xc00c))
        out.write(u16(DNS_TYPE_CNAME))
        out.write(u16(1))
        out.write(u32(30))
        val target = encodeDnsName("vip7.alidns.com.gds.alibabadns.com")
        out.write(u16(target.size))
        out.write(target)
        // NS answer
        out.write(u16(0xc00c))
        out.write(u16(DNS_TYPE_NS))
        out.write(u16(1))
        out.write(u32(30))
        val ns = encodeDnsName("ns1.alidns.com")
        out.write(u16(ns.size))
        out.write(ns)

        val parsed = parseDnsResponse(out.toByteArray())
        assertEquals(2, parsed.answers.size)
        assertEquals("vip7.alidns.com.gds.alibabadns.com", parsed.answers[0].data)
        assertEquals(DNS_TYPE_NS, parsed.answers[1].type)
        assertEquals("ns1.alidns.com", parsed.answers[1].data)
        assertTrue(parseDnsARecords(out.toByteArray()).isEmpty())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsTruncatedResponse() {
        parseDnsResponse(byteArrayOf(0, 1, 2))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsTruncatedAnswer() {
        val response = dnsAResponse(1, "example.com", listOf("1.2.3.4"))
        parseDnsResponse(response.copyOf(response.size - 2))
    }

    @Test
    fun parsesDohAnswers() {
        val payload = """
            {"Status":0,"TC":false,"Answer":[
              {"name":"vip7.alidns.com.","type":1,"TTL":60,"data":"223.5.5.5"},
              {"name":"vip7.alidns.com.","type":1,"TTL":60,"data":"223.5.5.5"},
              {"name":"vip7.alidns.com.","type":1,"TTL":60,"data":"not-an-ip"},
              {"name":"vip7.alidns.com.","type":5,"TTL":60,"data":"vip7.alidns.com.gds.alibabadns.com."},
              {"name":"vip7.alidns.com.","type":2,"TTL":60,"data":"ns1.alidns.com."}
            ]}
        """.trimIndent()
        assertEquals(listOf("223.5.5.5"), parseDohAnswers(payload, "A"))
        assertEquals(listOf("vip7.alidns.com.gds.alibabadns.com"), parseDohAnswers(payload, "CNAME"))
        assertEquals(listOf("ns1.alidns.com"), parseDohAnswers(payload, "NS"))
        assertEquals(emptyList<String>(), parseDohAnswers("not json", "A"))

        val lowercase = """{"answers":[{"type":"1","data":"1.2.3.4"},{"type":"A","data":"5.6.7.8"}]}"""
        assertEquals(listOf("1.2.3.4", "5.6.7.8"), parseDohAnswers(lowercase, "A"))
    }

    @Test
    fun buildsDohUrl() {
        assertEquals(
            "https://dns.alidns.com/resolve?name=vip7.alidns.com&type=A",
            dohUrl("vip7.alidns.com", "A")
        )
    }

    private class FakeTransport(
        val doh: (String) -> String? = { null },
        val udp: (String, ByteArray) -> ByteArray? = { _, _ -> null },
    ) : ExitIpDnsTransport {
        val udpCalls = ArrayList<Pair<String, ByteArray>>()
        val dohCalls = ArrayList<String>()
        override fun udpQuery(server: String, port: Int, packet: ByteArray, timeoutMs: Int): ByteArray? {
            udpCalls.add(server to packet)
            return udp(server, packet)
        }

        override fun dohGet(url: String, timeoutMs: Int): String? {
            dohCalls.add(url)
            return doh(url)
        }
    }

    @Test
    fun udpCollectCollectsAndDedupesPool() {
        val ips = listOf("172.197.201.219", "172.197.203.152", "85.211.196.0")
        var call = 0
        val transport = FakeTransport(udp = { _, packet ->
            val ip = ips[call % ips.size]
            call += 1
            dnsAResponse(qidOf(packet), "node.example.com", listOf(ip))
        })
        val result = udpCollectExitIps(
            transport,
            listOf("10.0.0.1", "10.0.0.2"),
            "node.example.com",
            ExitIpUdpCollectOptions(maxQueries = 6, random = Random(7), now = { 1000L })
        )
        assertEquals(listOf("172.197.201.219", "172.197.203.152", "85.211.196.0"), result)
        assertEquals(6, transport.udpCalls.size)
        // round-robin across both NS
        assertEquals(listOf("10.0.0.1", "10.0.0.2", "10.0.0.1", "10.0.0.2"), transport.udpCalls.take(4).map { it.first })
        // query carries the requested host
        assertEquals("node.example.com", decodeDnsName(transport.udpCalls[0].second, 12).first)
    }

    @Test
    fun udpCollectSkipsDeadNameserver() {
        val transport = FakeTransport(udp = { server, packet ->
            if (server == "10.0.0.1") null else dnsAResponse(qidOf(packet), "node.example.com", listOf("1.1.1.1"))
        })
        val result = udpCollectExitIps(
            transport,
            listOf("10.0.0.1", "10.0.0.2"),
            "node.example.com",
            ExitIpUdpCollectOptions(maxQueries = 8, random = Random(1), now = { 1000L })
        )
        assertEquals(listOf("1.1.1.1"), result)
        assertEquals(3, transport.udpCalls.count { it.first == "10.0.0.1" })
        assertEquals(5, transport.udpCalls.count { it.first == "10.0.0.2" })
    }

    @Test
    fun udpCollectStopsWhenStagnant() {
        val transport = FakeTransport(udp = { _, packet ->
            dnsAResponse(qidOf(packet), "node.example.com", listOf("1.1.1.1", "2.2.2.2"))
        })
        val result = udpCollectExitIps(
            transport,
            listOf("10.0.0.1"),
            "node.example.com",
            ExitIpUdpCollectOptions(maxQueries = 80, random = Random(1), now = { 1000L })
        )
        assertEquals(listOf("1.1.1.1", "2.2.2.2"), result)
        // 1 query to find both + 30 stagnant queries
        assertEquals(31, transport.udpCalls.size)
    }

    @Test
    fun udpCollectHonoursTotalTimeoutAndStopFlag() {
        var clock = 0L
        val transport = FakeTransport(udp = { _, packet ->
            clock += 400
            dnsAResponse(qidOf(packet), "node.example.com", listOf("1.1.1.1"))
        })
        val result = udpCollectExitIps(
            transport,
            listOf("10.0.0.1"),
            "node.example.com",
            ExitIpUdpCollectOptions(maxQueries = 80, totalTimeoutMs = 1000, random = Random(1), now = { clock })
        )
        assertEquals(listOf("1.1.1.1"), result)
        assertTrue(transport.udpCalls.size <= 3)

        val stopped = FakeTransport(udp = { _, packet ->
            dnsAResponse(qidOf(packet), "node.example.com", listOf("1.1.1.1"))
        })
        val stoppedResult = udpCollectExitIps(
            stopped,
            listOf("10.0.0.1"),
            "node.example.com",
            ExitIpUdpCollectOptions(maxQueries = 80, shouldStop = { true }, now = { 1L })
        )
        assertTrue(stoppedResult.isEmpty())
        assertEquals(0, stopped.udpCalls.size)
    }

    @Test
    fun discoverUsesDohBootstrapThenUdp() {
        val pool = listOf("172.197.201.219", "172.197.203.152")
        var udpIndex = 0
        val transport = FakeTransport(
            doh = { url ->
                when {
                    url.contains("name=vip7.alidns.com") ->
                        """{"Answer":[{"type":1,"data":"10.0.0.1"}]}"""
                    url.contains("name=vip8.alidns.com") ->
                        """{"Answer":[{"type":1,"data":"10.0.0.2"}]}"""
                    else -> null
                }
            },
            udp = { _, packet ->
                val ip = pool[udpIndex % pool.size]
                udpIndex += 1
                dnsAResponse(qidOf(packet), "node.example.com", listOf(ip))
            }
        )
        val result = discoverExitIpPool(
            transport,
            "Node.Example.com.",
            DiscoverExitIpPoolOptions(maxQueries = 10, random = Random(3), now = { 1000L })
        )
        assertEquals(pool, result)
        assertEquals(2, transport.dohCalls.size)
        assertEquals(setOf("10.0.0.1", "10.0.0.2"), transport.udpCalls.map { it.first }.toSet())
        assertEquals("node.example.com", decodeDnsName(transport.udpCalls[0].second, 12).first)
    }

    @Test
    fun discoverFallsBackToRecursiveDohWhenUdpFails() {
        var poolAttempt = 0
        val transport = FakeTransport(
            doh = { url ->
                when {
                    url.contains("vip7.alidns.com") || url.contains("vip8.alidns.com") ->
                        """{"Answer":[]}"""
                    else -> {
                        poolAttempt += 1
                        if (poolAttempt == 1) """{"Answer":[{"type":1,"data":"1.1.1.1"}]}"""
                        else """{"Answer":[{"type":1,"data":"2.2.2.2"}]}"""
                    }
                }
            },
            udp = { _, _ -> null }
        )
        val result = discoverExitIpPool(
            transport,
            "node.example.com",
            DiscoverExitIpPoolOptions(maxQueries = 5, random = Random(3), now = { 1000L })
        )
        assertEquals(listOf("1.1.1.1", "2.2.2.2"), result)
        assertEquals(0, transport.udpCalls.size)
        // bootstrap vip7/vip8 + 2 recursive attempts
        assertEquals(4, transport.dohCalls.size)
        assertTrue(transport.dohCalls.count { it.contains("name=node.example.com&type=A") } == 2)
    }

    @Test
    fun discoverStopsWhenStopRequested() {
        val transport = FakeTransport(doh = { """{"Answer":[{"type":1,"data":"223.5.5.5"}]}""" })
        val result = discoverExitIpPool(
            transport,
            "node.example.com",
            DiscoverExitIpPoolOptions(shouldStop = { true })
        )
        assertTrue(result.isEmpty())
        assertEquals(0, transport.dohCalls.size)
    }

    @Test
    fun normalizeHostRejectsInvalid() {
        try {
            normalizeHost("not a host")
            throw AssertionError("expected failure")
        } catch (e: IllegalArgumentException) {
            assertNotNull(e.message)
        }
    }
}

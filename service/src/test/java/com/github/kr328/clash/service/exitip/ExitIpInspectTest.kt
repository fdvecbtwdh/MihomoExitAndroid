package com.github.kr328.clash.service.exitip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExitIpInspectTest {
    @Test
    fun decodesHtmlEntitiesAndExtractsTitle() {
        assertEquals("A & B <c> \"d\" 'e'", decodeExitIpHtmlEntities("A &amp; B &lt;c&gt; &quot;d&quot; &#39;e&#39;"))
        assertEquals("中", decodeExitIpHtmlEntities("&#20013;"))
        assertEquals("A", decodeExitIpHtmlEntities("&#x41;"))
        assertEquals(
            "Example Site — Home",
            extractExitIpHtmlTitle("<html><head><title>Example Site &#8212; Home</title></head></html>")
        )
        assertEquals("", extractExitIpHtmlTitle("<html><body>no title</body></html>"))
        assertEquals("Plain", extractExitIpHtmlTitle("<TITLE>Plain</TITLE>"))
    }

    @Test
    fun buildsSuggestionForJsonApiWithoutGuessingKeywords() {
        val result = buildExitIpInspectResult(
            url = "https://api.ipify.org?format=json",
            status = 200,
            headers = mapOf("server" to "cloudflare", "cf-ray" to "abc123"),
            body = """{"ip":"1.2.3.4"}""",
            via = "proxy",
            delayMs = 321,
        )
        assertEquals(200, result.status)
        assertEquals("cloudflare", result.server)
        assertEquals("proxy", result.via)
        assertEquals(321L, result.delayMs)
        assertFalse(result.blocked)
        assertEquals("", result.blockedReason)
        assertEquals("", result.title)
        assertTrue(result.keywords.isEmpty())
        val suggested = result.suggested!!
        assertEquals("ipify", suggested.name)
        assertTrue(suggested.okKeywords.isNullOrEmpty())
        assertTrue(suggested.okStatuses.isNullOrEmpty())
        assertEquals(true, suggested.followRedirects)
        assertEquals(true, suggested.cfChallengeDetection)
        // cf-ray alone must not be treated as a challenge.
        assertTrue(suggested.blockedKeywords.isNullOrEmpty())
        assertEquals("", result.error)
    }

    @Test
    fun buildsSuggestionForCloudflareChallengePage() {
        val body = """
            <html><head><title>Just a moment...</title></head>
            <body><div id="challenge-platform">Checking your browser. hanime1</div></body></html>
        """.trimIndent()
        val result = buildExitIpInspectResult(
            url = "https://hanime1.me/",
            status = 403,
            headers = mapOf("server" to "cloudflare", "cf-mitigated" to "challenge"),
            body = body,
            via = "direct",
            delayMs = 800,
        )
        assertTrue(result.blocked)
        assertTrue(result.blockedReason.contains("cf-mitigated"))
        assertEquals("Just a moment...", result.title)
        assertTrue(result.keywords.contains("hanime1"))
        val suggested = result.suggested!!
        // Challenge page: blocked marker pre-filled; ok keywords stay minimal (blocked pages skip title tokens).
        assertEquals(listOf("cf-mitigated"), suggested.blockedKeywords)
        assertTrue(suggested.cfChallengeDetection == true)
    }

    @Test
    fun buildsSuggestionForNormalHtmlPage() {
        val body = "<html><head><title>Example Domain – Welcome to the official page</title></head><body>hello</body></html>"
        val result = buildExitIpInspectResult(
            url = "https://sub.example.com/path",
            status = 200,
            headers = mapOf("server" to "nginx"),
            body = body,
            via = "proxy",
            delayMs = 100,
        )
        assertFalse(result.blocked)
        assertTrue(result.keywords.contains("example"))
        // Stop words / Cloudflare / generic words are filtered out.
        assertFalse(result.keywords.contains("welcome"))
        assertFalse(result.keywords.contains("official"))
        assertFalse(result.keywords.contains("the"))
        val suggested = result.suggested!!
        assertEquals("example", suggested.name)
        assertEquals(result.keywords, suggested.okKeywords)
        assertTrue(suggested.blockedKeywords.isNullOrEmpty())
    }

    @Test
    fun buildsFallbackSuggestionOnError() {
        val result = buildExitIpInspectResult(
            url = "https://down.example.com/",
            status = null,
            headers = emptyMap(),
            body = "",
            via = "direct",
            delayMs = 1500,
            error = "UnknownHostException: down.example.com",
        )
        assertEquals("UnknownHostException: down.example.com", result.error)
        assertFalse(result.blocked)
        val suggested = result.suggested
        assertNotNull(suggested)
        assertEquals("example", suggested!!.name)
        assertEquals("https://down.example.com/", suggested.url)
        assertTrue(suggested.okKeywords.isNullOrEmpty())
    }

    @Test
    fun genericAndHanime1TargetClassification() {
        // hanime1.me: CF challenge page still contains "hanime1" but must be blocked (before ok).
        val challenge = classifyExitIpResponse(
            EXIT_IP_HANIME1_TARGET, 403,
            mapOf("server" to "cloudflare", "cf-mitigated" to "challenge"),
            "<title>Just a moment...</title> hanime1",
        )
        assertEquals(ExitIpProbeState.Blocked, challenge.state)
        assertEquals("Cloudflare challenge", challenge.error)
        assertTrue(challenge.detail.contains("cf-mitigated"))

        val normal = classifyExitIpResponse(EXIT_IP_HANIME1_TARGET, 200, mapOf("server" to "cloudflare"), "<html>hanime1</html>")
        assertEquals(ExitIpProbeState.Ok, normal.state)
        assertTrue(normal.ok)

        // hanime1 has no banned keywords: a ban page text is just a normal page for this preset.
        val notBanned = classifyExitIpResponse(EXIT_IP_HANIME1_TARGET, 200, emptyMap(), "hanime1 temporarily banned")
        assertEquals(ExitIpProbeState.Ok, notBanned.state)

        // Generic: status only (empty okKeywords) + CF rules.
        val genericTarget = normalizeExitIpTarget(ExitIpTargetInput(id = "generic", url = EXIT_IP_GENERIC_TARGET.url))
        assertEquals("generic", genericTarget.id)
        assertEquals(ExitIpProbeState.Ok, classifyExitIpResponse(genericTarget, 200, emptyMap(), """{"ip":"1.2.3.4"}""").state)
        assertEquals(ExitIpProbeState.Ok, classifyExitIpResponse(genericTarget, 204, emptyMap(), "").state)
        assertEquals(ExitIpProbeState.Failed, classifyExitIpResponse(genericTarget, 404, emptyMap(), "nope").state)
        val genericChallenge = classifyExitIpResponse(genericTarget, 200, emptyMap(), "<title>Just a moment...</title>")
        assertEquals(ExitIpProbeState.Blocked, genericChallenge.state)
        // cf-mitigated without 403 on any target.
        val mitigated = classifyExitIpResponse(genericTarget, 200, mapOf("cf-mitigated" to "challenge"), "")
        assertEquals(ExitIpProbeState.Blocked, mitigated.state)
        // 503 + cloudflare server header.
        val cf503 = classifyExitIpResponse(genericTarget, 503, mapOf("server" to "cloudflare"), "")
        assertEquals(ExitIpProbeState.Blocked, cf503.state)
        assertEquals("503", detectExitIpCloudflareChallenge(503, "cloudflare", "", "").marker)
    }

    @Test
    fun cloudflareKeywordsAndOptionsBehave() {
        for (keyword in listOf(
            "Just a moment", "Attention Required", "Checking your browser", "Verify you are human",
            "cf-chl-xyz", "challenge-platform", "__cf_chl_tk",
        )) {
            val info = detectExitIpCloudflareChallenge(200, "nginx", "", "<html>$keyword</html>")
            assertTrue("keyword=$keyword", info.detected)
        }
        // Normal Cloudflare headers alone are not a challenge.
        assertFalse(detectExitIpCloudflareChallenge(200, "cloudflare", "", "<html>ok</html>", ).detected)
        assertFalse(detectExitIpCloudflareChallenge(403, "nginx", "", "blocked by waf").detected)
        // Disabled detection: cf-mitigated/body keywords ignored, plain 403 still blocked by status.
        val off = EXIT_IP_GENERIC_TARGET.copy(cfChallengeDetection = false)
        val res = classifyExitIpResponse(off, 200, mapOf("cf-mitigated" to "challenge"), "Just a moment")
        assertEquals(ExitIpProbeState.Ok, res.state)
        assertEquals(ExitIpProbeState.Blocked, classifyExitIpResponse(off, 403, emptyMap(), "").state)
    }

    @Test
    fun statusOptionsAndRedirectHandling() {
        val custom = normalizeExitIpTarget(
            ExitIpTargetInput(
                url = "https://example.com/",
                okKeywords = listOf("hello"),
                okStatuses = listOf(200, 204),
                followRedirects = false,
                cfChallengeDetection = true,
            )
        )
        // Explicit okStatuses: only listed codes count.
        assertEquals(ExitIpProbeState.Ok, classifyExitIpResponse(custom, 200, emptyMap(), "hello").state)
        assertEquals(ExitIpProbeState.Ok, classifyExitIpResponse(custom, 204, emptyMap(), "hello").state)
        assertEquals(ExitIpProbeState.Failed, classifyExitIpResponse(custom, 201, emptyMap(), "hello").state)

        // followRedirects=false (and no explicit statuses): 3xx is not usable.
        val noRedirect = normalizeExitIpTarget(
            ExitIpTargetInput(url = "https://example.com/", okKeywords = listOf("hello"), followRedirects = false)
        )
        assertEquals(ExitIpProbeState.Failed, classifyExitIpResponse(noRedirect, 302, emptyMap(), "hello").state)
        // followRedirects=true (default): 3xx with the keyword counts as ok.
        val follow = normalizeExitIpTarget(
            ExitIpTargetInput(url = "https://example.com/", okKeywords = listOf("hello"))
        )
        assertEquals(ExitIpProbeState.Ok, classifyExitIpResponse(follow, 302, emptyMap(), "hello").state)
        // Explicit okStatuses containing 302 overrides followRedirects=false.
        val explicit302 = normalizeExitIpTarget(
            ExitIpTargetInput(url = "https://example.com/", okKeywords = listOf("hello"), okStatuses = listOf(302), followRedirects = false)
        )
        assertEquals(ExitIpProbeState.Ok, classifyExitIpResponse(explicit302, 302, emptyMap(), "hello").state)

        // Custom blocked keywords still work.
        val blockedKw = normalizeExitIpTarget(
            ExitIpTargetInput(url = "https://example.com/", okKeywords = listOf("hello"), blockedKeywords = listOf("access denied"))
        )
        val r = classifyExitIpResponse(blockedKw, 200, emptyMap(), "hello access denied")
        assertEquals(ExitIpProbeState.Blocked, r.state)
        assertEquals("HTTP 200", r.error)
    }

    @Test
    fun explicitEmptyKeywordListsAreHonored() {
        val custom = normalizeExitIpTarget(
            ExitIpTargetInput(
                url = "https://example.com/",
                bannedKeywords = emptyList(),
                okKeywords = emptyList(),
                blockedKeywords = emptyList(),
            )
        )
        assertEquals("custom", custom.id)
        assertTrue(custom.bannedKeywords.isEmpty())
        assertTrue(custom.okKeywords.isEmpty())
        assertTrue(custom.blockedKeywords.isEmpty())
        // Empty okKeywords -> status only.
        assertEquals(ExitIpProbeState.Ok, classifyExitIpResponse(custom, 200, emptyMap(), "anything").state)
        // Empty bannedKeywords -> E-Hentai's ban text is a normal page here.
        assertEquals(ExitIpProbeState.Ok, classifyExitIpResponse(custom, 200, emptyMap(), "temporarily banned").state)
        // But Cloudflare challenge detection is still on by default.
        assertEquals(
            ExitIpProbeState.Blocked,
            classifyExitIpResponse(custom, 200, emptyMap(), "Just a moment...").state
        )
    }

    @Test
    fun builtinTargetsNormalizeByIdAndUrl() {
        assertEquals(
            EXIT_IP_HANIME1_TARGET,
            normalizeExitIpTarget(ExitIpTargetInput(id = "hanime1", url = EXIT_IP_HANIME1_TARGET.url))
        )
        assertEquals(
            EXIT_IP_HANIME1_TARGET,
            normalizeExitIpTarget(ExitIpTargetInput(url = EXIT_IP_HANIME1_TARGET.url))
        )
        // Builtin ids win over a mismatched URL when no explicit overrides are given (same as Windows).
        assertEquals(
            EXIT_IP_EHENTAI_TARGET,
            normalizeExitIpTarget(ExitIpTargetInput(id = "e-hentai", url = "https://example.com/"))
        )
        assertEquals(
            EXIT_IP_HANIME1_TARGET,
            normalizeExitIpTarget(ExitIpTargetInput(id = "hanime1", url = "https://example.com/"))
        )
        val generic = normalizeExitIpTarget(
            ExitIpTargetInput(id = "generic", url = "", name = "My generic", okStatuses = listOf(200))
        )
        assertEquals("generic", generic.id)
        assertEquals(EXIT_IP_GENERIC_TARGET.url, generic.url)
        assertEquals("My generic", generic.name)
        assertEquals(listOf(200), generic.okStatuses)
        // E-Hentai with explicit overrides becomes a custom target.
        val overridden = normalizeExitIpTarget(
            ExitIpTargetInput(id = "e-hentai", url = EXIT_IP_EHENTAI_TARGET.url, okStatuses = listOf(200))
        )
        assertEquals("custom", overridden.id)
        assertEquals(listOf(200), overridden.okStatuses)
    }
}

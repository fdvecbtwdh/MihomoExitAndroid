package com.github.kr328.clash.service.exitip

import java.net.URI

// Pure helpers for "quick generate preset": turn one fetched response into a pre-filled
// preset suggestion + diagnostics. Ported from the Windows client's probe.ts.

const val EXIT_IP_INSPECT_MAX_BODY_BYTES = 64 * 1024

private val INSPECT_STOP_WORDS = setOf(
    "the", "and", "for", "you", "your", "with", "this", "that", "are", "from", "have", "has",
    "was", "were", "can", "will", "not", "but", "all", "any", "our", "its", "page", "home",
    "site", "website", "official", "welcome", "just", "moment", "attention", "required",
    "checking", "browser", "verify", "human", "cloudflare", "http",
)

private val HTML_ENTITY_HEX = Regex("&#x([0-9a-fA-F]+);")
private val HTML_ENTITY_DEC = Regex("&#(\\d+);")
private val TITLE_REGEX = Regex("<title[^>]*>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE)
private val HTML_LIKE_REGEX = Regex("<html|<head|<body|<title", RegexOption.IGNORE_CASE)
private val TOKEN_SPLIT_REGEX = Regex("[^a-z0-9\\u4e00-\\u9fff]+")

fun decodeExitIpHtmlEntities(text: String): String {
    var out = text
    out = HTML_ENTITY_HEX.replace(out) { match ->
        val code = match.groupValues[1].toIntOrNull(16)
        if (code != null && code in 1..0x10ffff) String(Character.toChars(code)) else ""
    }
    out = HTML_ENTITY_DEC.replace(out) { match ->
        val code = match.groupValues[1].toIntOrNull(10)
        if (code != null && code in 1..0x10ffff) String(Character.toChars(code)) else ""
    }
    out = out.replace(Regex("&nbsp;", RegexOption.IGNORE_CASE), " ")
    out = out.replace(Regex("&amp;", RegexOption.IGNORE_CASE), "&")
    out = out.replace(Regex("&lt;", RegexOption.IGNORE_CASE), "<")
    out = out.replace(Regex("&gt;", RegexOption.IGNORE_CASE), ">")
    out = out.replace(Regex("&quot;", RegexOption.IGNORE_CASE), "\"")
    out = out.replace(Regex("&#39;|&apos;", RegexOption.IGNORE_CASE), "'")
    return out
}

fun extractExitIpHtmlTitle(text: String): String {
    val match = TITLE_REGEX.find(text) ?: return ""
    val inner = match.groupValues[1].replace(Regex("<[^>]*>"), " ")
    return decodeExitIpHtmlEntities(inner).replace(Regex("\\s+"), " ").trim().take(120)
}

private fun hostKeywordOf(url: String): String {
    val hostname = try {
        URI(url).host?.lowercase().orEmpty()
    } catch (e: Exception) {
        ""
    }
    val labels = hostname.split('.').filter { it.isNotEmpty() }
    return when {
        labels.size >= 2 -> labels[labels.size - 2]
        labels.size == 1 -> labels[0]
        else -> url.lowercase()
    }
}

private fun collectInspectKeywords(url: String, title: String, blocked: Boolean): List<String> {
    val out = ArrayList<String>()
    fun push(value: String) {
        val text = value.trim().lowercase()
        if (text.length < 2 || text.length > 40) return
        if (out.contains(text)) return
        out.add(text)
    }
    push(hostKeywordOf(url))
    if (!blocked) {
        for (token in title.lowercase().split(TOKEN_SPLIT_REGEX)) {
            if (token.length < 3 || token.length > 24) continue
            if (token in INSPECT_STOP_WORDS) continue
            push(token)
            if (out.size >= 5) break
        }
    }
    return out
}

/**
 * Turns one fetched response (headers keyed case-insensitively by the caller) into the pre-filled
 * preset suggestion + diagnostics shown by the "quick generate" flow.
 */
fun buildExitIpInspectResult(
    url: String,
    status: Int?,
    headers: Map<String, String>,
    body: String,
    via: String,
    delayMs: Long?,
    error: String = "",
): ExitIpTargetInspectResult {
    val cleanUrl = url.trim()
    val server = headers["server"].orEmpty()
    val cfMitigated = headers["cf-mitigated"].orEmpty()
    val title = extractExitIpHtmlTitle(body)
    val hostKeyword = hostKeywordOf(cleanUrl)
    if (error.isNotBlank() || status == null) {
        return ExitIpTargetInspectResult(
            url = cleanUrl,
            status = status,
            title = title,
            server = server,
            cfMitigated = cfMitigated,
            blocked = false,
            blockedReason = "",
            via = via,
            delayMs = delayMs,
            keywords = emptyList(),
            suggested = ExitIpPresetInput(
                name = hostKeyword,
                url = cleanUrl,
                okKeywords = emptyList(),
                bannedKeywords = emptyList(),
                blockedKeywords = emptyList(),
                okStatuses = emptyList(),
                followRedirects = true,
                cfChallengeDetection = true,
            ),
            error = error.ifBlank { "No response" },
        )
    }
    val cf = detectExitIpCloudflareChallenge(
        status = status,
        server = server,
        cfMitigated = cfMitigated,
        body = body,
        enabled = true,
    )
    val statusBlocked = status == 403 || status == 429
    val blocked = statusBlocked || cf.detected
    val blockedReason = when {
        cf.detected -> cf.reason
        statusBlocked -> "HTTP $status"
        else -> ""
    }
    // JSON / plain text APIs have no title: do not guess keywords (status + CF rules only).
    val htmlLike = HTML_LIKE_REGEX.containsMatchIn(body)
    val keywords = if (htmlLike || title.isNotEmpty()) collectInspectKeywords(cleanUrl, title, blocked) else emptyList()
    val suggested = ExitIpPresetInput(
        name = hostKeyword,
        url = cleanUrl,
        okKeywords = keywords,
        bannedKeywords = emptyList(),
        blockedKeywords = if (cf.detected && cf.marker.isNotEmpty() && cf.marker != "503") listOf(cf.marker) else emptyList(),
        okStatuses = emptyList(),
        followRedirects = true,
        cfChallengeDetection = true,
    )
    return ExitIpTargetInspectResult(
        url = cleanUrl,
        status = status,
        title = title,
        server = server,
        cfMitigated = cfMitigated,
        blocked = blocked,
        blockedReason = blockedReason,
        via = via,
        delayMs = delayMs,
        keywords = keywords,
        suggested = suggested,
        error = "",
    )
}

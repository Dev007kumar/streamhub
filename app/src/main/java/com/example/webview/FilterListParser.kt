package com.example.webview

/**
 * Pure Kotlin parser for uBlock Origin / Adblock Plus (`||domain^`, `@@||domain^`),
 * hosts-file (`0.0.0.0 domain`), and plain domain filter lists.
 */
object FilterListParser {

    data class ParsedRules(
        val blockedDomains: Set<String>,
        val allowedDomains: Set<String>
    )

    private val DOMAIN_REGEX = Regex(
        """^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,}$"""
    )

    private val IGNORED_HOSTS = setOf(
        "localhost",
        "localhost.localdomain",
        "local",
        "broadcasthost",
        "ip6-localhost",
        "ip6-loopback"
    )

    fun parse(rawLists: Iterable<String>): ParsedRules {
        val blocked = LinkedHashSet<String>()
        val allowed = LinkedHashSet<String>()
        for (raw in rawLists) {
            parseInto(raw, blocked, allowed)
        }
        return ParsedRules(blockedDomains = blocked, allowedDomains = allowed)
    }

    fun parseInto(
        rawText: String,
        blockedOut: MutableSet<String>,
        allowedOut: MutableSet<String>
    ) {
        rawText.lineSequence().forEach { original ->
            val line = original.trim()
            if (line.isEmpty() ||
                line.startsWith('!') ||
                line.startsWith('#') ||
                line.startsWith('[') ||
                line.contains("##") ||
                line.contains("#@#") ||
                line.contains("#?#")
            ) {
                return@forEach
            }

            // Adblock / uBlock allowlist rule: @@||example.com^
            if (line.startsWith("@@||")) {
                extractAbpDomain(line.removePrefix("@@||"))?.let { allowedOut.add(it) }
                return@forEach
            }

            // Adblock / uBlock block rule: ||example.com^ (optionally with $document, $third-party, etc.)
            if (line.startsWith("||")) {
                extractAbpDomain(line.removePrefix("||"))?.let { blockedOut.add(it) }
                return@forEach
            }

            // Hosts-file rule: 0.0.0.0 bad.com or 127.0.0.1 bad.com # comment
            val withoutComment = line.substringBefore('#').trim()
            if (withoutComment.isEmpty()) return@forEach
            val tokens = withoutComment.split(WHITESPACE_REGEX)
            if (tokens.size >= 2 && (tokens[0] == "0.0.0.0" || tokens[0] == "127.0.0.1" || tokens[0] == "::1")) {
                val candidate = normalizeDomain(tokens[1])
                if (candidate != null) {
                    blockedOut.add(candidate)
                }
                return@forEach
            }

            // Plain single-domain rule
            if (tokens.size == 1 && !tokens[0].contains('/') && !tokens[0].contains('*') && !tokens[0].contains('$')) {
                val candidate = normalizeDomain(tokens[0])
                if (candidate != null) {
                    blockedOut.add(candidate)
                }
            }
        }
    }

    private fun extractAbpDomain(afterDoublePipe: String): String? {
        // Ignore path-specific or regex rules (keep clean host-level rules for fast O(1) matching)
        val beforeModifiers = afterDoublePipe.substringBefore('$')
        val endIdx = beforeModifiers.indexOfAny(charArrayOf('^', '/'))
        val hostPart = if (endIdx >= 0) {
            if (endIdx < beforeModifiers.length && beforeModifiers[endIdx] == '/') {
                // Rule targets a specific subpath, not the whole domain
                return null
            }
            beforeModifiers.substring(0, endIdx)
        } else {
            beforeModifiers
        }
        return normalizeDomain(hostPart)
    }

    internal fun normalizeDomain(raw: String): String? {
        val clean = raw.trim().lowercase().removePrefix("www.").trimEnd('.')
        if (clean.isEmpty() || clean in IGNORED_HOSTS || clean.length > 253) return null
        if (!DOMAIN_REGEX.matches(clean)) return null
        return clean
    }

    private val WHITESPACE_REGEX = Regex("""\s+""")
}
